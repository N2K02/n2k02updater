package dev.n2k02.updater

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Only the official Shizuku v13+ APIs; host must register a compatible provider and idle guard. */
internal object ShizukuAutoInstaller {
    fun available(): Boolean = runCatching { Shizuku.pingBinder() && Shizuku.getVersion() >= 13 }.getOrDefault(false)
    fun authorized(): Boolean = available() && runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED && Shizuku.getUid() == 2000
    }.getOrDefault(false)

    /** The observer is owned by the visible update screen, not by a permanent background controller. */
    fun observeAvailability(onChange: () -> Unit): AutoCloseable {
        val received = Shizuku.OnBinderReceivedListener { onChange() }
        val dead = Shizuku.OnBinderDeadListener { onChange() }
        runCatching { Shizuku.addBinderReceivedListenerSticky(received) }
        runCatching { Shizuku.addBinderDeadListener(dead) }
        onChange()
        return AutoCloseable {
            runCatching { Shizuku.removeBinderReceivedListener(received) }
            runCatching { Shizuku.removeBinderDeadListener(dead) }
        }
    }

    /** Only called from a user's explicit opt-in toggle. Never requests root or an implicit grant. */
    suspend fun requestAuthorization(): Boolean = withContext(Dispatchers.Main) {
        if (!available()) return@withContext false
        if (authorized()) return@withContext true
        if (runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)) {
            return@withContext false // e.g. root backend is outside this feature.
        }
        try {
            withTimeout(60_000L) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    val code = SecureRandom().nextInt(1 shl 24) + 1
                    val completed = AtomicBoolean(false)
                    lateinit var listener: Shizuku.OnRequestPermissionResultListener
                    listener = Shizuku.OnRequestPermissionResultListener { request, result ->
                        if (request == code && completed.compareAndSet(false, true)) {
                            Shizuku.removeRequestPermissionResultListener(listener)
                            cont.resume(result == PackageManager.PERMISSION_GRANTED && authorized())
                        }
                    }
                    cont.invokeOnCancellation {
                        if (completed.compareAndSet(false, true)) Shizuku.removeRequestPermissionResultListener(listener)
                    }
                    try {
                        Shizuku.addRequestPermissionResultListener(listener)
                        Shizuku.requestPermission(code)
                    } catch (e: Exception) {
                        if (completed.compareAndSet(false, true)) {
                            Shizuku.removeRequestPermissionResultListener(listener)
                            cont.resume(false)
                        }
                    }
                }
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) { false }
    }

    @Suppress("DEPRECATION")
    private fun serviceVersion(context: Context): Int =
        context.packageManager.getPackageInfo(context.packageName, 0).let {
            val code = if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong()
            (code.coerceIn(1L, Int.MAX_VALUE.toLong())).toInt()
        }

    /** Stage/verify first, so the host can re-check session safety immediately before commit. */
    private fun requireInstallSession(session: IBinder) {
        check(authorized() && NativeMetadataScanner.installReady(
            Shizuku.getUid(), Shizuku.getVersion(),
            Shizuku.checkRemotePermission("android.permission.INSTALL_PACKAGES"),
            Shizuku.getBinder() === session && session.pingBinder()
        )) { "Shizuku install access unavailable or session changed. Use manual installation." }
    }

    suspend fun prepare(context: Context, file: File, release: UpdateRelease): Prepared {
        val session = withContext(Dispatchers.IO) {
            requireNotNull(Shizuku.getBinder()).also { requireInstallSession(it) }
        }
        val app = context.applicationContext
        val dir = File(app.cacheDir, "n2k02-updates").canonicalFile
        require(file.isFile && file.canonicalFile.parentFile == dir &&
            file.name == UpdateCacheFiles.verifiedName(release) &&
            file.length() in 1..UpdateCacheFiles.MAX_BYTES &&
            release.sha256?.matches(Regex("[a-fA-F0-9]{64}")) == true) { "Unverified update file" }
        val args = Shizuku.UserServiceArgs(ComponentName(app.packageName, SelfUpdateUserService::class.java.name))
            .processNameSuffix("n2k02_self_update").tag("n2k02_self_update")
            .version(serviceVersion(app)).daemon(false)
        var boundConnection: ServiceConnection? = null
        val service = try { withContext(Dispatchers.Main) {
            withTimeout(20_000L) {
                suspendCancellableCoroutine<ISelfUpdateService> { cont ->
                    val completed = AtomicBoolean(false)
                    val connection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                            if (completed.compareAndSet(false, true)) {
                                val found = ISelfUpdateService.Stub.asInterface(binder)
                                if (found == null) cont.resumeWithException(IOException("No Shizuku update service"))
                                else cont.resume(found)
                            }
                        }
                        override fun onServiceDisconnected(name: ComponentName?) {
                            if (completed.compareAndSet(false, true)) {
                                cont.resumeWithException(IOException("Shizuku service disconnected"))
                            }
                        }
                    }
                    boundConnection = connection
                    cont.invokeOnCancellation {
                        completed.set(true)
                        runCatching { Shizuku.unbindUserService(args, connection, true) }
                    }
                    try { Shizuku.bindUserService(args, connection) }
                    catch (e: Exception) {
                        if (completed.compareAndSet(false, true)) cont.resumeWithException(e)
                    }
                }
            }
        } } catch (e: Throwable) {
            withContext(NonCancellable + Dispatchers.Main) {
                boundConnection?.let { runCatching { Shizuku.unbindUserService(args, it, true) } }
            }
            throw e
        }
        val connection = requireNotNull(boundConnection)
        try {
            val token = withContext(Dispatchers.IO) {
                requireInstallSession(session)
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    service.stage(fd, file.length(), release.sha256, release.versionCode)
                }
            }
            return Prepared(service, args, connection, token, session)
        } catch (e: Throwable) {
            withContext(NonCancellable + Dispatchers.Main) {
                runCatching { Shizuku.unbindUserService(args, connection, true) }
            }
            throw e
        }
    }

    internal class Prepared(
        private val service: ISelfUpdateService, private val args: Shizuku.UserServiceArgs,
        private val connection: ServiceConnection, private val token: String, private val session: IBinder,
    ) {
        private var committed = false
        suspend fun commit() = withContext(Dispatchers.IO) {
            requireInstallSession(session)
            service.commit(token)
            committed = true
        }
        suspend fun close() = withContext(NonCancellable) {
            if (!committed) withContext(Dispatchers.IO) { runCatching { service.abandon(token) } }
            withContext(Dispatchers.Main) { runCatching { Shizuku.unbindUserService(args, connection, true) } }
            Unit
        }
    }
}
