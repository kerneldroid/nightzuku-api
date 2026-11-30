package kerneldroid.nightzuku.api

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuServiceConnections

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class NightClientTest {

    @Before
    fun setUp() {
        NightClient.onBinderReceived(null, null)
        Shizuku.onBinderReceived(null, null)
    }

    @After
    fun tearDown() {
        NightClient.onBinderReceived(null, null)
        Shizuku.onBinderReceived(null, null)
    }

    @Test
    fun `onBinderReceived with null packageName updates diagnostics and notifies listeners`() {
        val receivedLatch = CountDownLatch(1)
        val diagEvents = ArrayList<NightDiagnostics>()
        val recvListener = NightClient.OnBinderReceivedListener { receivedLatch.countDown() }
        val diagListener = NightClient.OnDiagnosticsListener { diagEvents.add(it) }

        NightClient.addBinderReceivedListener(recvListener)
        NightClient.addDiagnosticsListener(diagListener)
        try {
            NightClient.onBinderReceived(Binder(), null)
            ShadowLooper.idleMainLooper()

            assertTrue(receivedLatch.await(1, TimeUnit.SECONDS))
            assertTrue(NightClient.getDiagnostics() is NightDiagnostics.Connected)
            assertTrue(diagEvents.any { it is NightDiagnostics.Connected })
        } finally {
            NightClient.removeBinderReceivedListener(recvListener)
            NightClient.removeDiagnosticsListener(diagListener)
        }
    }

    @Test
    fun `checkSelfPermission returns DENIED when cached session binder dies`() {
        val fakeServer = MutableAliveBinder(granted = true)
        NightClient.onBinderReceived(fakeServer, "com.example.client")
        assertEquals(PackageManager.PERMISSION_GRANTED, NightClient.checkSelfPermission())

        fakeServer.alive = false
        assertEquals(PackageManager.PERMISSION_DENIED, NightClient.checkSelfPermission())
    }

    @Test
    fun `unbindUserService with remove clears client connection cache`() {
        val fakeServer = MutableAliveBinder(granted = true)
        NightClient.onBinderReceived(fakeServer, "com.example.client")

        val args = Shizuku.UserServiceArgs(ComponentName("com.example.client", "com.example.Svc"))
            .processNameSuffix("svc")
            .tag("t1")
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }

        val firstHolder = ShizukuServiceConnections.get(args)
        firstHolder.addConnection(conn)
        assertTrue(firstHolder.hasConnections())

        NightClient.unbindUserService(args, conn, remove = true)
        assertFalse(firstHolder.hasConnections())
        val secondHolder = ShizukuServiceConnections.get(args)
        assertTrue(firstHolder !== secondHolder)
        ShizukuServiceConnections.remove(secondHolder)
    }

    @Test
    fun `Shizuku checkSelfPermission returns DENIED when legacy binder dies`() {
        val dead = DeadBinder()
        Shizuku.onBinderReceived(dead, "com.example.client")
        assertFalse(Shizuku.pingBinder())
        assertEquals(PackageManager.PERMISSION_DENIED, Shizuku.checkSelfPermission())
    }

    private class MutableAliveBinder(private val granted: Boolean) : Binder() {
        @Volatile
        var alive: Boolean = true

        override fun pingBinder(): Boolean = alive

        override fun isBinderAlive(): Boolean = alive

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                NightProtocol.TRANSACTION_ATTACH -> {
                    data.enforceInterface(NightProtocol.DESCRIPTOR)
                    reply?.writeNoException()
                    reply?.writeInt(NightProtocol.ATTACH_STATUS_OK)
                    reply?.writeInt(NightProtocol.PROTOCOL_VERSION)
                    reply?.writeInt(NightProtocol.MIN_PROTOCOL_VERSION)
                    reply?.writeInt(2000)
                    reply?.writeInt(if (granted) NightProtocol.STATE_GRANTED else NightProtocol.STATE_DENIED_PERMANENT)
                    reply?.writeInt(NightProtocol.DEFAULT_CAPABILITIES)
                    reply?.writeString("u:r:shell:s0")
                    return true
                }
                NightProtocol.TRANSACTION_REMOVE_USER_SERVICE -> {
                    data.enforceInterface(NightProtocol.DESCRIPTOR)
                    reply?.writeNoException()
                    reply?.writeInt(0)
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private class DeadBinder : IBinder {
        override fun getInterfaceDescriptor(): String? = null
        override fun pingBinder(): Boolean = false
        override fun isBinderAlive(): Boolean = false
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = false
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = Unit
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = false
        override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
    }
}
