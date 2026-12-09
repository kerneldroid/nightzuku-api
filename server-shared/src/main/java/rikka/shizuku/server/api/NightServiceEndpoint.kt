package rikka.shizuku.server.api

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.RemoteException
import android.os.SystemProperties
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kerneldroid.nightzuku.api.LargeExecCodec
import kerneldroid.nightzuku.api.NightProtocol
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuServiceConnection
import rikka.hidden.compat.PackageManagerApis
import rikka.rish.RishHost
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.server.isAccessPaused
import rikka.shizuku.server.security.TransactGuard
import rikka.shizuku.server.util.ProcessCompat
import rikka.shizuku.server.util.Logger
import rikka.shizuku.server.util.OsUtils

/**
 * Flat-Parcel Night protocol endpoint.
 *
 * Serves the `kerneldroid.nightzuku.INightService` transactions from the same process as the
 * legacy [rikka.shizuku.server.Service] binder. All deployment-specific behaviour is delegated to
 * [NightServerHost]; this class only owns the wire format, bounds and in-flight exec bookkeeping.
 */
open class NightServiceEndpoint(
    private val service: NightServerHost
) : Binder() {

    private data class ExecCallKey(val uid: Int, val pid: Int, val callId: Long)

    private class ActiveExecHandle(
        val callId: Long,
        val callingUid: Int,
        val callingPid: Int
    ) {
        @Volatile
        var pid: Int = -1

        @Volatile
        var process: Process? = null

        val cancelled = AtomicBoolean(false)
        val clientDied = AtomicBoolean(false)
        val notified = AtomicBoolean(false)

        fun terminate(fromClientDeath: Boolean = false) {
            if (fromClientDeath) {
                clientDied.set(true)
            }
            if (!cancelled.compareAndSet(false, true)) return
            val targetPid = pid
            if (targetPid > 0) {
                RemoteProcessHolder.killProcessGroup(targetPid)
            }
            process?.let { ProcessCompat.destroyForcibly(it) }
        }
    }

    private val logger = Logger("NightEndpoint")
    private val nightCallbacks = ConcurrentHashMap<Int, IBinder>()
    private val nightCallbackDeaths = ConcurrentHashMap<Int, IBinder.DeathRecipient>()
    private val callbackUids = ConcurrentHashMap<Int, Int>()
    private val activeExecCalls = ConcurrentHashMap<ExecCallKey, ActiveExecHandle>()
    private val execDispatchThreadSeq = AtomicInteger(0)
    private val execIoThreadSeq = AtomicInteger(0)
    private val execFastSemaphore = Semaphore(EXEC_FAST_MAX_CONCURRENT, true)
    private val execDispatchPool = ThreadPoolExecutor(
        EXEC_DISPATCH_POOL_SIZE,
        EXEC_DISPATCH_POOL_SIZE,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(EXEC_QUEUE_CAPACITY),
        { r -> Thread(r, "night-exec-dispatch-${execDispatchThreadSeq.incrementAndGet()}").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }
    private val execIoPool = ThreadPoolExecutor(
        0,
        EXEC_IO_MAX_POOL_SIZE,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { r -> Thread(r, "night-exec-io-${execIoThreadSeq.incrementAndGet()}").apply { isDaemon = true } }
    )

    init {
        attachInterface(null, NightProtocol.DESCRIPTOR)
    }

    override fun getInterfaceDescriptor(): String = NightProtocol.DESCRIPTOR

    /**
     * Packages installed for [uid]. Overridable so embedding servers (and unit tests) can supply
     * their own package-manager lookup instead of the hidden API.
     */
    protected open fun packagesForUid(uid: Int): List<String> = try {
        PackageManagerApis.getPackagesForUidNoThrow(uid)
    } catch (t: Throwable) {
        logger.w(t, "getPackagesForUid(%d)", uid)
        emptyList()
    }

    fun hasNightCallback(pid: Int): Boolean = nightCallbacks.containsKey(pid)

    fun notifyPermissionChanged(
        uid: Int,
        pid: Int,
        allowed: Boolean,
        rationale: Boolean,
        capabilities: Int
    ): Boolean {
        val cb = nightCallbacks[pid] ?: return false
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(NightProtocol.CALLBACK_DESCRIPTOR)
            data.writeInt(if (allowed) 1 else 0)
            data.writeInt(if (rationale) 1 else 0)
            data.writeInt(capabilities)
            cb.transact(NightProtocol.CALLBACK_ON_PERMISSION_CHANGED, data, null, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            logger.w(t, "notifyPermissionChanged failed for uid=%d pid=%d", uid, pid)
            false
        } finally {
            data.recycle()
        }
    }

    fun notifyRequestPermissionResult(
        uid: Int,
        pid: Int,
        requestCode: Int,
        allowed: Boolean,
        capabilities: Int
    ): Boolean {
        val cb = nightCallbacks[pid] ?: return false
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(NightProtocol.CALLBACK_DESCRIPTOR)
            data.writeInt(requestCode)
            data.writeInt(if (allowed) 1 else 0)
            data.writeInt(capabilities)
            cb.transact(NightProtocol.CALLBACK_ON_REQUEST_PERMISSION_RESULT, data, null, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            logger.w(t, "notifyRequestPermissionResult failed for uid=%d pid=%d", uid, pid)
            false
        } finally {
            data.recycle()
        }
    }

    fun notifyExecResult(
        pid: Int,
        callId: Long,
        exitCode: Int,
        timedOut: Boolean,
        stdout: ByteArray,
        stderr: ByteArray
    ): Boolean {
        val cb = nightCallbacks[pid] ?: return false
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(NightProtocol.CALLBACK_DESCRIPTOR)
            data.writeLong(callId)
            data.writeInt(exitCode)
            data.writeInt(if (timedOut) 1 else 0)
            data.writeByteArray(stdout)
            data.writeByteArray(stderr)
            cb.transact(NightProtocol.CALLBACK_ON_EXEC_RESULT, data, null, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            logger.w(t, "notifyExecResult failed for pid=%d callId=%d", pid, callId)
            false
        } finally {
            data.recycle()
        }
    }

    private fun requireReply(reply: Parcel?, code: Int): Parcel =
        reply ?: throw IllegalArgumentException("Reply parcel is required for synchronous transaction $code")

    @Throws(RemoteException::class)
    public override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            INTERFACE_TRANSACTION -> {
                reply?.writeString(NightProtocol.DESCRIPTOR)
                return true
            }
            NightProtocol.TRANSACTION_ATTACH -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                handleAttach(data, requireReply(reply, code))
                return true
            }
            NightProtocol.TRANSACTION_TRANSACT_REMOTE -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                handleTransactRemote(data, reply, flags)
                return true
            }
            NightProtocol.TRANSACTION_EXEC_FAST -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                handleExecFast(data, requireReply(reply, code))
                return true
            }
            NightProtocol.TRANSACTION_EXEC_FAST_FD -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                handleExecFastFd(data, requireReply(reply, code))
                return true
            }
            NightProtocol.TRANSACTION_EXEC_ASYNC -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                handleExecAsync(data)
                return true
            }
            NightProtocol.TRANSACTION_EXEC_ASYNC_FD -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                handleExecAsyncFd(data)
                return true
            }
            NightProtocol.TRANSACTION_CANCEL_EXEC -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                handleCancelExec(data)
                return true
            }
            NightProtocol.TRANSACTION_CHECK_PERMISSION -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                handleCheckPermission(requireReply(reply, code))
                return true
            }
            NightProtocol.TRANSACTION_REQUEST_PERMISSION -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val requestCode = data.readInt()
                service.requestPermissionFromNightWire(
                    Binder.getCallingUid(),
                    Binder.getCallingPid(),
                    requestCode
                )
                reply?.writeNoException()
                return true
            }
            NightProtocol.TRANSACTION_GET_SYSTEM_PROPERTY -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val name = data.readString() ?: ""
                val defaultValue = data.readString()
                val callingUid = Binder.getCallingUid()
                val callingPid = Binder.getCallingPid()
                service.enforceCallingPermission("getSystemProperty")
                TransactGuard.enforceCapability(
                    service.configManager,
                    callingUid,
                    service.checkCallerManagerPermission("getSystemProperty", callingUid, callingPid),
                    NightProtocol.CAP_SYSTEM_PROPS,
                    "getSystemProperty",
                    service.clientManager.isOneTimeAccessGranted(callingUid)
                )
                val value = try {
                    SystemProperties.get(name, defaultValue)
                } catch (t: Throwable) {
                    throw IllegalStateException(t.message)
                }
                requireReply(reply, code).writeNoException()
                requireReply(reply, code).writeString(value)
                return true
            }
            NightProtocol.TRANSACTION_SET_SYSTEM_PROPERTY -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val name = data.readString() ?: ""
                val value = data.readString() ?: ""
                val callingUid = Binder.getCallingUid()
                val callingPid = Binder.getCallingPid()
                service.enforceCallingPermission("setSystemProperty")
                TransactGuard.enforceCapability(
                    service.configManager,
                    callingUid,
                    service.checkCallerManagerPermission("setSystemProperty", callingUid, callingPid),
                    NightProtocol.CAP_SYSTEM_PROPS,
                    "setSystemProperty",
                    service.clientManager.isOneTimeAccessGranted(callingUid)
                )
                try {
                    SystemProperties.set(name, value)
                } catch (t: Throwable) {
                    throw IllegalStateException(t.message)
                }
                requireReply(reply, code).writeNoException()
                return true
            }
            NightProtocol.TRANSACTION_CLAIM_USER_SERVICE -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val token = data.readString()
                val callingUid = Binder.getCallingUid()
                val callingPid = Binder.getCallingPid()
                if (callingUid != OsUtils.getUid()) {
                    throw SecurityException("claimUserServiceLaunch may only be invoked by the privileged starter uid")
                }
                val claimed = token != null &&
                    service.userServiceManager.claimUserServiceLaunch(token, callingPid)
                requireReply(reply, code).writeNoException()
                requireReply(reply, code).writeInt(if (claimed) 1 else 0)
                return true
            }
            NightProtocol.TRANSACTION_GET_UID_CAPABILITIES -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                service.enforceManagerPermission("getUidCapabilities")
                val targetUid = data.readInt()
                val entry = service.configManager.find(targetUid)
                val caps = TransactGuard.effectiveCapabilities(
                    entry,
                    service.configManager.isAccessPaused(),
                    service.clientManager.isOneTimeAccessGranted(targetUid)
                )
                requireReply(reply, code).writeNoException()
                requireReply(reply, code).writeInt(caps)
                return true
            }
            NightProtocol.TRANSACTION_SET_UID_CAPABILITIES -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                service.enforceManagerPermission("setUidCapabilities")
                val targetUid = data.readInt()
                val caps = data.readInt() and NightProtocol.MASK_CAPABILITIES
                val packages = packagesForUid(targetUid).toMutableList()
                service.configManager.update(targetUid, packages, NightProtocol.MASK_CAPABILITIES, caps)
                service.notifyCapabilitiesUpdated(targetUid)
                requireReply(reply, code).writeNoException()
                return true
            }
            NightProtocol.TRANSACTION_GET_ACCESS_PAUSED -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                service.enforceManagerPermission("getAccessPaused")
                requireReply(reply, code).writeNoException()
                requireReply(reply, code).writeInt(if (service.configManager.isAccessPaused()) 1 else 0)
                return true
            }
            NightProtocol.TRANSACTION_SET_ACCESS_PAUSED -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                service.enforceManagerPermission("setAccessPaused")
                val paused = data.readInt() != 0
                service.setAccessPaused(paused)
                requireReply(reply, code).writeNoException()
                return true
            }
            NightProtocol.TRANSACTION_GET_SERVER_DIAGNOSTICS -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                service.enforceCallingPermission("getServerDiagnostics")
                val diagnostics = Bundle().apply {
                    putInt("uid", OsUtils.getUid())
                    putInt("pid", OsUtils.getPid())
                    putInt("protocolVersion", NightProtocol.PROTOCOL_VERSION)
                    putInt("minProtocolVersion", NightProtocol.MIN_PROTOCOL_VERSION)
                    putString("seContext", OsUtils.getSELinuxContext())
                    putBoolean("accessPaused", service.configManager.isAccessPaused())
                    putBoolean("nightDogEnabled", service.getNightDogEnabled(false))
                    putInt("activeClientsCount", service.clientManager.allClients().size)
                    putBoolean(NightProtocol.DIAG_KEY_SUPPORTS_EXTENDED_CMDLINE, true)
                    putInt(NightProtocol.DIAG_KEY_MAX_CMDLINE_BYTES, NightProtocol.EXEC_MAX_CMDLINE_BYTES)
                    putInt(NightProtocol.DIAG_KEY_SAFE_INLINE_ARG_BYTES, NightProtocol.EXEC_INLINE_PARCEL_THRESHOLD_BYTES)
                    putString(NightProtocol.DIAG_KEY_EXTENDED_CMDLINE_TRANSPORT, "fd-pipe-v1")
                }
                requireReply(reply, code).writeNoException()
                requireReply(reply, code).writeBundle(diagnostics)
                return true
            }
            NightProtocol.TRANSACTION_ADD_USER_SERVICE -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val connBinder = data.readStrongBinder()
                val conn = IShizukuServiceConnection.Stub.asInterface(connBinder)
                val options = data.readBundle(Bundle::class.java.classLoader) ?: Bundle()
                val res = service.addUserService(conn, options)
                requireReply(reply, code).writeNoException()
                requireReply(reply, code).writeInt(res)
                return true
            }
            NightProtocol.TRANSACTION_REMOVE_USER_SERVICE -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val connBinder = data.readStrongBinder()
                val conn = IShizukuServiceConnection.Stub.asInterface(connBinder)
                val options = data.readBundle(Bundle::class.java.classLoader) ?: Bundle()
                val res = service.removeUserService(conn, options)
                requireReply(reply, code).writeNoException()
                requireReply(reply, code).writeInt(res)
                return true
            }
            NightProtocol.TRANSACTION_NEW_PROCESS -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val cmd = data.createStringArray()
                if (cmd.isNullOrEmpty()) {
                    throw IllegalArgumentException("Command array must not be empty")
                }
                val env = data.createStringArray()
                val dir = data.readString()
                replyNewProcess(cmd, env, dir, requireReply(reply, code))
                return true
            }
            NightProtocol.TRANSACTION_NEW_PROCESS_FD -> {
                data.enforceInterface(NightProtocol.DESCRIPTOR)
                val callingUid = Binder.getCallingUid()
                val callingPid = Binder.getCallingPid()
                enforceShellExecution("newProcess", callingUid, callingPid)
                val pfd = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                val decoded = try {
                    decodeCommandPipe(pfd)
                } catch (t: Throwable) {
                    runCatching { pfd.close() }
                    throw t
                }
                replyNewProcess(decoded.cmd, decoded.env, decoded.dir, requireReply(reply, code))
                return true
            }
        }
        if (service.onTransactRish(code, data, reply, flags)) {
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun cancelActiveExecCallsForPid(pid: Int) {
        for ((key, handle) in ArrayList(activeExecCalls.entries)) {
            if (handle.callingPid == pid) {
                activeExecCalls.remove(key, handle)
                handle.terminate(fromClientDeath = true)
            }
        }
    }

    private fun unlinkCallback(pid: Int) {
        callbackUids.remove(pid)
        val oldBinder = nightCallbacks.remove(pid)
        val oldDeath = nightCallbackDeaths.remove(pid)
        if (oldBinder != null && oldDeath != null) {
            try {
                oldBinder.unlinkToDeath(oldDeath, 0)
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleAttach(data: Parcel, reply: Parcel) {
        val callbackBinder = data.readStrongBinder()
        val clientProtocolVersion = data.readInt()
        val packageName = data.readString() ?: throw IllegalArgumentException("packageName is null")

        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()

        if (!packagesForUid(callingUid).contains(packageName)) {
            throw SecurityException("Package $packageName does not belong to calling uid $callingUid")
        }

        val handshakeStatus = when {
            clientProtocolVersion < NightProtocol.MIN_PROTOCOL_VERSION ->
                NightProtocol.ATTACH_STATUS_CLIENT_TOO_OLD
            clientProtocolVersion > NightProtocol.PROTOCOL_VERSION ->
                NightProtocol.ATTACH_STATUS_SERVER_TOO_OLD
            else -> NightProtocol.ATTACH_STATUS_OK
        }

        if (handshakeStatus != NightProtocol.ATTACH_STATUS_OK) {
            unlinkCallback(callingPid)
            reply.writeNoException()
            reply.writeInt(handshakeStatus)
            reply.writeInt(NightProtocol.PROTOCOL_VERSION)
            reply.writeInt(NightProtocol.MIN_PROTOCOL_VERSION)
            return
        }

        unlinkCallback(callingPid)
        if (callbackBinder != null) {
            val recipient = IBinder.DeathRecipient {
                if (nightCallbacks.remove(callingPid, callbackBinder)) {
                    nightCallbackDeaths.remove(callingPid)
                }
                callbackUids.remove(callingPid, callingUid)
                cancelActiveExecCallsForPid(callingPid)
                service.onClientProcessDied(callingUid, callingPid)
            }
            try {
                callbackBinder.linkToDeath(recipient, 0)
                nightCallbacks[callingPid] = callbackBinder
                nightCallbackDeaths[callingPid] = recipient
                callbackUids[callingPid] = callingUid
            } catch (_: RemoteException) {
                nightCallbacks.remove(callingPid, callbackBinder)
                nightCallbackDeaths.remove(callingPid, recipient)
                callbackUids.remove(callingPid, callingUid)
            }
        }

        val fallbackBinder = Binder()
        val bridgeApp = object : IShizukuApplication {
            override fun asBinder(): IBinder = callbackBinder ?: fallbackBinder

            override fun bindApplication(bundle: Bundle?) {
                if (bundle == null) return
                val allowed = bundle.getBoolean(
                    ShizukuApiConstants.BIND_APPLICATION_PERMISSION_GRANTED,
                    false
                )
                val rationale = bundle.getBoolean(
                    ShizukuApiConstants.BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE,
                    false
                )
                val caps = TransactGuard.effectiveCapabilities(
                    service.configManager.find(callingUid),
                    service.configManager.isAccessPaused(),
                    service.clientManager.isOneTimeAccessGranted(callingUid)
                )
                notifyPermissionChanged(callingUid, callingPid, allowed, rationale, caps)
            }

            override fun dispatchRequestPermissionResult(requestCode: Int, bundle: Bundle?) {
                val allowed = bundle?.getBoolean(
                    ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED,
                    false
                ) ?: false
                val caps = TransactGuard.effectiveCapabilities(
                    service.configManager.find(callingUid),
                    service.configManager.isAccessPaused(),
                    service.clientManager.isOneTimeAccessGranted(callingUid)
                )
                notifyRequestPermissionResult(callingUid, callingPid, requestCode, allowed, caps)
            }
        }

        val record = service.attachNightClient(
            callingUid,
            callingPid,
            bridgeApp,
            packageName,
            clientProtocolVersion
        )
        val entry = service.configManager.find(callingUid)
        val isManager = service.checkCallerManagerPermission("attach", callingUid, callingPid)
        val paused = service.configManager.isAccessPaused()
        val grantState = when {
            isManager || (!paused && record != null && record.allowed) -> NightProtocol.STATE_GRANTED
            entry?.isDenied() == true -> NightProtocol.STATE_DENIED_PERMANENT
            else -> NightProtocol.STATE_UNDETERMINED
        }
        val capabilities = if (isManager) {
            NightProtocol.MASK_CAPABILITIES
        } else {
            TransactGuard.effectiveCapabilities(
                entry,
                paused,
                service.clientManager.isOneTimeAccessGranted(callingUid)
            )
        }

        reply.writeNoException()
        reply.writeInt(NightProtocol.ATTACH_STATUS_OK)
        reply.writeInt(NightProtocol.PROTOCOL_VERSION)
        reply.writeInt(NightProtocol.MIN_PROTOCOL_VERSION)
        reply.writeInt(OsUtils.getUid())
        reply.writeInt(grantState)
        reply.writeInt(capabilities)
        reply.writeString(OsUtils.getSELinuxContext())
    }

    @Throws(RemoteException::class)
    private fun handleTransactRemote(data: Parcel, reply: Parcel?, flags: Int) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        service.enforceCallingPermission("transactRemote")
        TransactGuard.enforceCapability(
            service.configManager,
            callingUid,
            service.checkCallerManagerPermission("transactRemote", callingUid, callingPid),
            NightProtocol.CAP_BINDER_PROXY,
            "transactRemote",
            service.clientManager.isOneTimeAccessGranted(callingUid)
        )

        val targetBinder = data.readStrongBinder()
        val targetCode = data.readInt()
        val targetFlags = data.readInt()

        TransactGuard.verifyTargetBinder(targetBinder, service.serverBinder, this)

        val newData = Parcel.obtain()
        try {
            try {
                newData.appendFrom(data, data.dataPosition(), data.dataAvail())
            } catch (t: Throwable) {
                throw IllegalArgumentException("Failed to copy transaction payload", t)
            }
            val identity = Binder.clearCallingIdentity()
            try {
                targetBinder.transact(targetCode, newData, reply, targetFlags)
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        } finally {
            newData.recycle()
        }
    }

    private fun handleCheckPermission(reply: Parcel) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        val isManager = service.checkCallerManagerPermission("checkPermission", callingUid, callingPid)
        val paused = service.configManager.isAccessPaused()
        val record = service.clientManager.findClient(callingUid, callingPid)
        val oneTime = service.clientManager.isOneTimeAccessGranted(callingUid)
        val allowed = isManager || (!paused && ((record != null && record.allowed) || oneTime))
        val entry = service.configManager.find(callingUid)
        val rationale = !allowed && (entry?.isDenied() == true)
        val caps = if (isManager) {
            NightProtocol.MASK_CAPABILITIES
        } else {
            TransactGuard.effectiveCapabilities(
                entry,
                paused,
                oneTime
            )
        }

        reply.writeNoException()
        reply.writeInt(if (allowed) 1 else 0)
        reply.writeInt(if (rationale) 1 else 0)
        reply.writeInt(caps)
    }

    private data class CommandOutput(
        val exitCode: Int,
        val timedOut: Boolean,
        val stdout: ByteArray,
        val stderr: ByteArray
    )

    private fun executeCommandBounded(
        cmd: Array<String>,
        env: Array<String>?,
        dir: String?,
        timeoutMs: Long,
        handle: ActiveExecHandle? = null
    ): CommandOutput {
        val stdoutBuffer = BoundedBuffer(NightProtocol.EXEC_FAST_MAX_OUTPUT_BYTES)
        val stderrBuffer = BoundedBuffer(NightProtocol.EXEC_FAST_MAX_OUTPUT_BYTES)

        val spawned = RishHost.spawnProcessGroupOrNull(cmd, env, dir)
        if (spawned != null) {
            val pid = spawned.pid
            handle?.pid = pid
            if (handle?.cancelled?.get() == true) {
                RemoteProcessHolder.killProcessGroup(pid)
                runCatching { spawned.stdinPfd.close() }
                runCatching { spawned.stdoutPfd.close() }
                runCatching { spawned.stderrPfd.close() }
                runCatching { RishHost.waitForPid(pid) }
                return CommandOutput(137, false, ByteArray(0), ByteArray(0))
            }

            runCatching { spawned.stdinPfd.close() }

            val stdoutStream = ParcelFileDescriptor.AutoCloseInputStream(spawned.stdoutPfd)
            val stderrStream = ParcelFileDescriptor.AutoCloseInputStream(spawned.stderrPfd)

            var submittedStdout: Future<*>? = null
            var submittedStderr: Future<*>? = null
            val stdoutFuture: Future<*>
            val stderrFuture: Future<*>
            val waitFuture: Future<Int>
            try {
                submittedStdout = execIoPool.submit {
                    drainStreamIntoBuffer(stdoutStream, stdoutBuffer)
                }
                submittedStderr = execIoPool.submit {
                    drainStreamIntoBuffer(stderrStream, stderrBuffer)
                }
                waitFuture = execIoPool.submit<Int> {
                    RishHost.waitForPid(pid)
                }
                stdoutFuture = submittedStdout
                stderrFuture = submittedStderr
            } catch (t: Throwable) {
                RemoteProcessHolder.killProcessGroup(pid)
                runCatching { stdoutStream.close() }
                runCatching { stderrStream.close() }
                submittedStdout?.cancel(true)
                submittedStderr?.cancel(true)
                runCatching { RishHost.waitForPid(pid) }
                throw t
            }

            var timedOut = false
            val exitCode = try {
                waitFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                timedOut = true
                RemoteProcessHolder.killProcessGroup(pid)
                runCatching { stdoutStream.close() }
                runCatching { stderrStream.close() }
                runCatching { waitFuture.get(250, TimeUnit.MILLISECONDS) }
                124
            } catch (e: InterruptedException) {
                RemoteProcessHolder.killProcessGroup(pid)
                runCatching { stdoutStream.close() }
                runCatching { stderrStream.close() }
                stdoutFuture.cancel(true)
                stderrFuture.cancel(true)
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for process", e)
            } catch (e: Throwable) {
                RemoteProcessHolder.killProcessGroup(pid)
                runCatching { stdoutStream.close() }
                runCatching { stderrStream.close() }
                throw IllegalStateException("Process execution failed", e)
            }

            try {
                stdoutFuture.get(250, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                runCatching { stdoutStream.close() }
                stdoutFuture.cancel(true)
            }
            try {
                stderrFuture.get(250, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                runCatching { stderrStream.close() }
                stderrFuture.cancel(true)
            }

            return CommandOutput(
                exitCode = exitCode,
                timedOut = timedOut,
                stdout = stdoutBuffer.toByteArray(),
                stderr = stderrBuffer.toByteArray()
            )
        }

        val process = try {
            Runtime.getRuntime().exec(cmd, env, if (!dir.isNullOrEmpty()) File(dir) else null)
        } catch (e: Exception) {
            throw IllegalStateException("Failed to start process: ${e.message}", e)
        }

        handle?.process = process
        if (handle?.cancelled?.get() == true) {
            ProcessCompat.destroyForcibly(process)
            return CommandOutput(137, false, ByteArray(0), ByteArray(0))
        }

        try {
            process.outputStream.close()
        } catch (_: Throwable) {
        }

        var submittedStdout: Future<*>? = null
        var submittedStderr: Future<*>? = null
        val stdoutFuture: Future<*>
        val stderrFuture: Future<*>
        try {
            submittedStdout = execIoPool.submit {
                drainStreamIntoBuffer(process.inputStream, stdoutBuffer)
            }
            submittedStderr = execIoPool.submit {
                drainStreamIntoBuffer(process.errorStream, stderrBuffer)
            }
            stdoutFuture = submittedStdout
            stderrFuture = submittedStderr
        } catch (t: Throwable) {
            ProcessCompat.destroyForcibly(process)
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            submittedStdout?.cancel(true)
            submittedStderr?.cancel(true)
            throw t
        }

        var timedOut = false
        val exitCode = try {
            if (ProcessCompat.waitFor(process, timeoutMs, TimeUnit.MILLISECONDS)) {
                process.exitValue()
            } else {
                timedOut = true
                ProcessCompat.destroyForcibly(process)
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                124
            }
        } catch (e: InterruptedException) {
            ProcessCompat.destroyForcibly(process)
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            stdoutFuture.cancel(true)
            stderrFuture.cancel(true)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting for process", e)
        }

        try {
            stdoutFuture.get(250, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            runCatching { process.inputStream.close() }
            stdoutFuture.cancel(true)
        }
        try {
            stderrFuture.get(250, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            runCatching { process.errorStream.close() }
            stderrFuture.cancel(true)
        }

        return CommandOutput(
            exitCode = exitCode,
            timedOut = timedOut,
            stdout = stdoutBuffer.toByteArray(),
            stderr = stderrBuffer.toByteArray()
        )
    }

    private fun replyNewProcess(
        cmd: Array<String>,
        env: Array<String>?,
        dir: String?,
        reply: Parcel
    ) {
        val proc = service.newProcess(cmd, env, dir)
        val exitFd = runCatching { proc.exitFd }.getOrNull()
        reply.writeNoException()
        reply.writeStrongBinder(proc.asBinder())
        if (exitFd != null) {
            reply.writeInt(1)
            exitFd.use {
                it.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
            }
        } else {
            reply.writeInt(0)
        }
    }

    private fun enforceShellExecution(func: String, callingUid: Int, callingPid: Int) {
        service.enforceCallingPermission(func, callingUid, callingPid)
        TransactGuard.enforceCapability(
            service.configManager,
            callingUid,
            service.checkCallerManagerPermission(func, callingUid, callingPid),
            NightProtocol.CAP_SHELL_EXEC,
            func,
            service.clientManager.isOneTimeAccessGranted(callingUid)
        )
    }

    private fun decodeCommandPipe(pfd: ParcelFileDescriptor): LargeExecCodec.DecodedExecRequest = try {
        CommandPipe.decode(pfd)
    } catch (e: IOException) {
        throw IllegalArgumentException(e.message ?: "Invalid command payload", e)
    }

    private fun <T> withExecFastPermit(block: () -> T): T {
        val acquired = try {
            execFastSemaphore.tryAcquire(EXEC_FAST_ACQUIRE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting for execFast permit", e)
        }
        if (!acquired) {
            throw IllegalStateException("Too many concurrent execFast requests")
        }
        return try {
            block()
        } finally {
            execFastSemaphore.release()
        }
    }

    private fun handleExecFastFd(data: Parcel, reply: Parcel) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        enforceShellExecution("execFast", callingUid, callingPid)

        val pfd = ParcelFileDescriptor.CREATOR.createFromParcel(data)
        val timeoutMs: Long
        val decoded = try {
            timeoutMs = data.readLong().coerceIn(100L, 300_000L)
            decodeCommandPipe(pfd)
        } catch (t: Throwable) {
            runCatching { pfd.close() }
            throw t
        }
        enforceShellExecution("execFast", callingUid, callingPid)
        val out = withExecFastPermit {
            executeCommandBounded(decoded.cmd, decoded.env, decoded.dir, timeoutMs)
        }

        reply.writeNoException()
        reply.writeInt(out.exitCode)
        reply.writeInt(if (out.timedOut) 1 else 0)
        reply.writeByteArray(out.stdout)
        reply.writeByteArray(out.stderr)
    }

    private fun handleExecAsyncFd(data: Parcel) {
        val callingUid = Binder.getCallingUid()
        val callId = data.readLong()
        val pfd = ParcelFileDescriptor.CREATOR.createFromParcel(data)
        val timeoutMs: Long
        val callingPid: Int
        try {
            timeoutMs = data.readLong().coerceIn(100L, 300_000L)
            val reportedPid = if (data.dataAvail() >= 4) data.readInt() else 0
            callingPid = resolveOnewayCallingPid(reportedPid, callingUid)
        } catch (t: Throwable) {
            runCatching { pfd.close() }
            logger.w(t, "Failed to parse execAsyncFd parcel for uid=%d callId=%d", callingUid, callId)
            return
        }

        try {
            enforceShellExecution("execAsync", callingUid, callingPid)
        } catch (t: Throwable) {
            runCatching { pfd.close() }
            val errBytes = (t.message ?: "execAsync rejected").toByteArray(StandardCharsets.UTF_8)
            notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            return
        }

        val callKey = ExecCallKey(callingUid, callingPid, callId)
        val handle = ActiveExecHandle(callId, callingUid, callingPid)
        if (activeExecCalls.putIfAbsent(callKey, handle) != null) {
            runCatching { pfd.close() }
            val errBytes = "Duplicate in-flight callId=$callId".toByteArray(StandardCharsets.UTF_8)
            notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            return
        }

        try {
            execDispatchPool.execute {
                try {
                    if (handle.cancelled.get()) {
                        runCatching { pfd.close() }
                        return@execute
                    }
                    enforceShellExecution("execAsync", callingUid, callingPid)
                    val decoded = decodeCommandPipe(pfd)
                    if (handle.cancelled.get()) return@execute
                    enforceShellExecution("execAsync", callingUid, callingPid)
                    val out = executeCommandBounded(decoded.cmd, decoded.env, decoded.dir, timeoutMs, handle)
                    if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                        val exitCode = if (handle.cancelled.get() && out.exitCode == 0) 137 else out.exitCode
                        notifyExecResult(callingPid, callId, exitCode, out.timedOut, out.stdout, out.stderr)
                    }
                } catch (t: Throwable) {
                    runCatching { pfd.close() }
                    if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                        val exitCode = if (handle.cancelled.get()) 137 else -1
                        val errBytes = (t.message ?: "execAsync failed").toByteArray(StandardCharsets.UTF_8)
                        notifyExecResult(callingPid, callId, exitCode, false, ByteArray(0), errBytes)
                    }
                } finally {
                    activeExecCalls.remove(callKey, handle)
                }
            }
        } catch (e: RejectedExecutionException) {
            runCatching { pfd.close() }
            activeExecCalls.remove(callKey, handle)
            if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                val errBytes = (e.message ?: "execAsync queue is full").toByteArray(StandardCharsets.UTF_8)
                notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            }
        }
    }

    private fun handleExecFast(data: Parcel, reply: Parcel) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        enforceShellExecution("execFast", callingUid, callingPid)

        val cmd = data.createStringArray()
        if (cmd.isNullOrEmpty()) {
            throw IllegalArgumentException("Command array must not be empty")
        }
        val env = data.createStringArray()
        val dir = data.readString()
        val timeoutMs = data.readLong().coerceIn(100L, 300_000L)

        val out = withExecFastPermit {
            executeCommandBounded(cmd, env, dir, timeoutMs)
        }

        reply.writeNoException()
        reply.writeInt(out.exitCode)
        reply.writeInt(if (out.timedOut) 1 else 0)
        reply.writeByteArray(out.stdout)
        reply.writeByteArray(out.stderr)
    }


    /**
     * Oneway binder transactions report a sender PID of 0. Resolve the caller from the explicit
     * PID hint sent by newer clients, or fall back to the unique registered callback for the UID.
     * A PID hint is only honoured when it maps back to the calling UID.
     */
    private fun resolveOnewayCallingPid(reportedPid: Int, callingUid: Int): Int {
        val binderPid = Binder.getCallingPid()
        if (binderPid > 0) {
            return binderPid
        }
        if (reportedPid > 0 && callbackUids[reportedPid] == callingUid) {
            return reportedPid
        }
        var match = 0
        for ((pid, uid) in callbackUids) {
            if (uid == callingUid) {
                if (match != 0) {
                    return 0
                }
                match = pid
            }
        }
        return match
    }

    private fun handleExecAsync(data: Parcel) {
        val callingUid = Binder.getCallingUid()
        val callId = data.readLong()
        val cmd = data.createStringArray()
        val env = data.createStringArray()
        val dir = data.readString()
        val timeoutMs = data.readLong().coerceIn(100L, 300_000L)
        val reportedPid = if (data.dataAvail() >= 4) data.readInt() else 0
        val callingPid = resolveOnewayCallingPid(reportedPid, callingUid)

        try {
            enforceShellExecution("execAsync", callingUid, callingPid)
            if (cmd.isNullOrEmpty()) {
                throw IllegalArgumentException("Command array must not be empty")
            }
        } catch (t: Throwable) {
            val errBytes = (t.message ?: "execAsync rejected").toByteArray(StandardCharsets.UTF_8)
            notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            return
        }

        val callKey = ExecCallKey(callingUid, callingPid, callId)
        val handle = ActiveExecHandle(callId, callingUid, callingPid)
        if (activeExecCalls.putIfAbsent(callKey, handle) != null) {
            val errBytes = "Duplicate in-flight callId=$callId".toByteArray(StandardCharsets.UTF_8)
            notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            return
        }

        try {
            execDispatchPool.execute {
                try {
                    if (handle.cancelled.get()) return@execute
                    enforceShellExecution("execAsync", callingUid, callingPid)
                    val out = executeCommandBounded(cmd, env, dir, timeoutMs, handle)
                    if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                        val exitCode = if (handle.cancelled.get() && out.exitCode == 0) 137 else out.exitCode
                        notifyExecResult(callingPid, callId, exitCode, out.timedOut, out.stdout, out.stderr)
                    }
                } catch (t: Throwable) {
                    if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                        val exitCode = if (handle.cancelled.get()) 137 else -1
                        val errBytes = (t.message ?: "execAsync failed").toByteArray(StandardCharsets.UTF_8)
                        notifyExecResult(callingPid, callId, exitCode, false, ByteArray(0), errBytes)
                    }
                } finally {
                    activeExecCalls.remove(callKey, handle)
                }
            }
        } catch (e: RejectedExecutionException) {
            activeExecCalls.remove(callKey, handle)
            if (!handle.clientDied.get() && handle.notified.compareAndSet(false, true)) {
                val errBytes = (e.message ?: "execAsync queue is full").toByteArray(StandardCharsets.UTF_8)
                notifyExecResult(callingPid, callId, -1, false, ByteArray(0), errBytes)
            }
        }
    }

    /**
     * Finds an in-flight exec call scoped to the calling client. Call IDs are generated per
     * client process, so the same callId may exist concurrently for different clients.
     */
    private fun findExecCall(
        callingUid: Int,
        callingPid: Int,
        callId: Long,
        isManager: Boolean
    ): Pair<ExecCallKey, ActiveExecHandle>? {
        if (callingPid > 0) {
            val key = ExecCallKey(callingUid, callingPid, callId)
            activeExecCalls[key]?.let { return key to it }
        }
        val matches = activeExecCalls.entries.filter { entry ->
            entry.key.callId == callId && (isManager || entry.key.uid == callingUid)
        }
        return matches.singleOrNull()?.let { it.key to it.value }
    }

    private fun handleCancelExec(data: Parcel) {
        val callingUid = Binder.getCallingUid()
        val callId = data.readLong()
        val reportedPid = if (data.dataAvail() >= 4) data.readInt() else 0
        val callingPid = resolveOnewayCallingPid(reportedPid, callingUid)
        val isManager = service.checkCallerManagerPermission("cancelExec", callingUid, callingPid)
        val entry = findExecCall(callingUid, callingPid, callId, isManager) ?: return
        val (key, handle) = entry
        if (handle.callingUid != callingUid && !isManager) {
            throw SecurityException("Cannot cancel execAsync callId=$callId owned by uid=${handle.callingUid}")
        }
        activeExecCalls.remove(key, handle)
        handle.terminate(fromClientDeath = false)
        if (handle.notified.compareAndSet(false, true)) {
            val errBytes = "Command execution cancelled".toByteArray(StandardCharsets.UTF_8)
            notifyExecResult(handle.callingPid, callId, 137, false, ByteArray(0), errBytes)
        }
    }

    private class BoundedBuffer(private val maxBytes: Int) {
        private val out = ByteArrayOutputStream()

        @Synchronized
        fun append(buf: ByteArray, length: Int) {
            val remaining = maxBytes - out.size()
            if (remaining > 0) {
                out.write(buf, 0, minOf(length, remaining))
            }
        }

        @Synchronized
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private fun drainStreamIntoBuffer(input: InputStream, target: BoundedBuffer) {
        try {
            input.use { stream ->
                val buf = ByteArray(4096)
                while (true) {
                    val read = stream.read(buf)
                    if (read < 0) break
                    if (read > 0) {
                        target.append(buf, read)
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val EXEC_DISPATCH_POOL_SIZE = 4
        private const val EXEC_QUEUE_CAPACITY = 64
        private const val EXEC_IO_MAX_POOL_SIZE = 64
        private const val EXEC_FAST_MAX_CONCURRENT = 4
        private const val EXEC_FAST_ACQUIRE_TIMEOUT_MS = 250L
    }
}
