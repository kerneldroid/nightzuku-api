package rikka.shizuku.server.util

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.UserInfo
import android.os.Build
import android.os.IBinder
import android.os.ServiceManager
import java.lang.reflect.InvocationTargetException
import rikka.hidden.compat.PackageManagerApis
import rikka.hidden.compat.PermissionManagerApis
import rikka.hidden.compat.UserManagerApis

/**
 * Reflection fallbacks for Android 15–17 system-service AIDL signature drift where
 * `hidden:compat:4.4.0` throws `NoSuchMethodError` / `ClassCastException`:
 * - `IPackageManager.getInstalledPackages` returning `PackageInfoList` instead of `ParceledListSlice`
 * - `IUserManager.getUsers` narrowed to `getUsers(boolean excludeDying)` on Android 17
 * - `IPermissionManager.checkPermission` taking `persistentDeviceId = "default:0"` and
 *   `checkUidPermission(int uid, String perm, int deviceId)`
 */
internal object SystemApisCompat {

    private const val PERSISTENT_DEVICE_ID = "default:0"
    private const val DEVICE_ID_DEFAULT = 0
    private val LOGGER = Logger("SystemApisCompat")

    @Suppress("UNCHECKED_CAST")
    fun getInstalledPackages(flags: Long, userId: Int): List<PackageInfo> {
        try {
            return PackageManagerApis.getInstalledPackagesNoThrow(flags, userId)
        } catch (_: Throwable) {
            // Fall through to reflective invocation that accepts both ParceledListSlice and PackageInfoList.
        }

        val pm = getSystemServiceInterface("package", "android.content.pm.IPackageManager")
            ?: return emptyList()
        return getInstalledPackagesFromProxy(pm, flags, userId, Build.VERSION.SDK_INT)
    }

    @Suppress("UNCHECKED_CAST")
    internal fun getInstalledPackagesFromProxy(
        packageManager: Any,
        flags: Long,
        userId: Int,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): List<PackageInfo> {
        val result = if (sdkInt >= 33) {
            invokeMatching(
                packageManager,
                "getInstalledPackages",
                arrayOf(Long::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
                arrayOf(flags, userId)
            )
        } else {
            invokeMatching(
                packageManager,
                "getInstalledPackages",
                arrayOf(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
                arrayOf(flags.toInt(), userId)
            )
        } ?: return emptyList()

        if (result is List<*>) {
            return result as List<PackageInfo>
        }
        val getList = result.javaClass.getMethod("getList")
        val list = invokeUnwrapped(getList, result) as? List<PackageInfo>
        return list ?: emptyList()
    }

    fun getUserIdsOrNull(): List<Int>? {
        try {
            val ids = UserManagerApis.getUserIdsNoThrow()
            if (!ids.isNullOrEmpty()) {
                return ids.toList()
            }
        } catch (_: Throwable) {
            // Fall through to single-arg IUserManager.getUsers(boolean) on Android 17+.
        }

        val um = getSystemServiceInterface(Context.USER_SERVICE, "android.os.IUserManager")
            ?: return null
        return getUserIdsFromProxy(um)
    }

    @Suppress("UNCHECKED_CAST")
    internal fun getUserIdsFromProxy(userManager: Any): List<Int>? {
        val users = invokeMatching(
            userManager,
            "getUsers",
            arrayOf(Boolean::class.javaPrimitiveType!!),
            arrayOf(true)
        ) ?: invokeMatching(
            userManager,
            "getUsers",
            arrayOf(
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!
            ),
            arrayOf(true, true, true)
        ) ?: return null

        val list = users as? List<*> ?: return null
        val ids = LinkedHashSet<Int>(list.size)
        for (item in list) {
            when (item) {
                is UserInfo -> ids.add(item.id)
                else -> {
                    val id = runCatching { item?.javaClass?.getField("id")?.getInt(item) }.getOrNull()
                    if (id != null) ids.add(id)
                }
            }
        }
        return if (ids.isEmpty()) null else ids.toList()
    }

    fun checkPackagePermission(permission: String, packageName: String, uid: Int, userId: Int): Int {
        val permMgr = getSystemServiceInterface("permissionmgr", "android.permission.IPermissionManager")
        if (permMgr != null) {
            checkPackagePermissionFromProxy(permMgr, permission, packageName, userId)?.let { return it }
        }
        return checkUidPermission(permission, uid)
    }

    internal fun checkPackagePermissionFromProxy(
        permissionManager: Any,
        permission: String,
        packageName: String,
        userId: Int
    ): Int? {
        val str = String::class.java
        val intType = Int::class.javaPrimitiveType!!
        val candidates = listOf(
            arrayOf<Class<*>>(str, str, str, intType) to arrayOf<Any?>(packageName, permission, PERSISTENT_DEVICE_ID, userId),
            arrayOf<Class<*>>(str, str, intType, intType) to arrayOf<Any?>(packageName, permission, DEVICE_ID_DEFAULT, userId),
            arrayOf<Class<*>>(str, str, intType) to arrayOf<Any?>(permission, packageName, userId)
        )
        for ((types, args) in candidates) {
            val result = invokeMatching(permissionManager, "checkPermission", types, args)
            if (result is Int) {
                return result
            }
        }
        return null
    }

    fun checkUidPermission(permission: String, uid: Int): Int {
        try {
            return PermissionManagerApis.checkPermission(permission, uid)
        } catch (_: Throwable) {
            // Fall through to Android 15–17 reflective signatures.
        }

        val intType = Int::class.javaPrimitiveType!!
        val str = String::class.java

        val permMgr = getSystemServiceInterface("permissionmgr", "android.permission.IPermissionManager")
        if (permMgr != null) {
            val result = invokeMatching(
                permMgr,
                "checkUidPermission",
                arrayOf(intType, str, intType),
                arrayOf(uid, permission, DEVICE_ID_DEFAULT)
            )
            if (result is Int) return result
        }

        val pkgMgr = getSystemServiceInterface("package", "android.content.pm.IPackageManager")
        if (pkgMgr != null) {
            val result = invokeMatching(
                pkgMgr,
                "checkUidPermission",
                arrayOf(str, intType),
                arrayOf(permission, uid)
            )
            if (result is Int) return result
        }

        return PackageManager.PERMISSION_DENIED
    }

    private fun getSystemServiceInterface(serviceName: String, interfaceName: String): Any? {
        return try {
            val binder = ServiceManager.getService(serviceName) ?: return null
            val stub = Class.forName("$interfaceName\$Stub")
            val asInterface = stub.getDeclaredMethod("asInterface", IBinder::class.java)
            invokeUnwrapped(asInterface, null, binder)
        } catch (t: Throwable) {
            LOGGER.w(t, "Unable to resolve %s (%s)", serviceName, interfaceName)
            null
        }
    }

    private fun invokeMatching(
        target: Any,
        methodName: String,
        parameterTypes: Array<Class<*>>,
        args: Array<Any?>
    ): Any? {
        val method = try {
            target.javaClass.getMethod(methodName, *parameterTypes)
        } catch (_: NoSuchMethodException) {
            return null
        }
        return try {
            invokeUnwrapped(method, target, *args)
        } catch (_: Throwable) {
            null
        }
    }

    private fun invokeUnwrapped(method: java.lang.reflect.Method, receiver: Any?, vararg args: Any?): Any? {
        return try {
            method.invoke(receiver, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }
}
