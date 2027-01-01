package dev.n2k02.updater

import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.system.Os
import android.system.OsConstants
import androidx.annotation.Keep
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.UUID
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shizuku v13 Context-constructor user service. Refuses root, non-owner Android
 * users, unrelated/shared calling UIDs and arbitrary packages/arguments.
 * The app first verifies its private APK; shell stages an independent verified
 * copy to Package Manager, returning one short-lived commit token. Android
 * always retains its own installer and signing/rollback enforcement.
 */
@Keep
class SelfUpdateUserService @Keep constructor(private val context: Context) : ISelfUpdateService.Stub() {
    private data class Stage(val session: Int, val token: String, val version: Long, val expires: Long)
    private var staged: Stage? = null

    private fun requireOwner() {
        check(Process.myUid() == 2000) { "Shizuku shell identity required" }
        val caller = Binder.getCallingUid()
        check(caller == context.applicationInfo.uid && caller >= 10000 &&
            UserHandle.getUserHandleForUid(caller) == Process.myUserHandle()) { "Caller is not the host owner" }
        val packages = context.packageManager.getPackagesForUid(caller)
        check(packages?.size == 1 && packages.single() == context.packageName) { "Caller package mismatch" }
        check(context.packageName.matches(Regex("[A-Za-z][A-Za-z0-9_.]*"))) { "Invalid host package" }
    }

    @Suppress("DEPRECATION")
    private fun installedVersion(): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).let {
            if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong()
        }

    @Synchronized
    override fun stage(apk: ParcelFileDescriptor?, length: Long, sha256: String?, versionCode: Long): String {
        requireOwner()
        requireNotNull(apk)
        apk.use { fd ->
            require(length in 1..UpdateCacheFiles.MAX_BYTES &&
                sha256?.matches(Regex("[a-fA-F0-9]{64}")) == true &&
                versionCode > installedVersion()) { "Invalid update metadata" }
            val stat = Os.fstat(fd.fileDescriptor)
            check(OsConstants.S_ISREG(stat.st_mode) && stat.st_size == length) { "APK descriptor changed" }
            clearStage()
            // Process owns this randomly generated file; no caller-selected path.
            val copy = File.createTempFile("n2k02-self-", ".apk", File("/data/local/tmp"))
            try {
                Os.chmod(copy.path, 0b110000000)
                ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd.fileDescriptor)).use { input ->
                    copy.outputStream().use { output ->
                        val buffer = ByteArray(UpdateCacheFiles.BUFFER_SIZE)
                        var remaining = length
                        while (remaining > 0) {
                            val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                            check(n > 0) { "APK truncated" }
                            output.write(buffer, 0, n)
                            remaining -= n
                        }
                        check(input.read() == -1) { "APK changed" }
                    }
                }
                check(UpdateCacheFiles.sha256(copy).equals(sha256, true)) { "APK digest mismatch" }
                val config = UpdateConfig("N2K02/self", context.packageName, installedVersion())
                VerifiedApkDownloader(context).verifyPackage(copy, config, versionCode, requireExactVersion = true)
                val created = command(listOf("install-create", "-r", "--user", "0", "--pkg",
                    context.packageName, "-S", length.toString()))
                val session = Regex("(?m)^Success: created install session \\[([0-9]+)\\]\\s*$")
                    .find(created)?.groupValues?.get(1)?.toIntOrNull()
                    ?: throw IOException("Could not create a package installer session")
                try {
                    val written = command(listOf("install-write", "-S", length.toString(),
                        session.toString(), "base.apk", "-"), copy, sha256, length)
                    check(written.lineSequence().any { it.startsWith("Success") }) { "APK staging failed" }
                    val token = UUID.randomUUID().toString()
                    staged = Stage(session, token, versionCode, SystemClock.elapsedRealtime() + 60_000L)
                    return token
                } catch (e: Exception) {
                    runCatching { command(listOf("install-abandon", session.toString())) }
                    throw e
                }
            } finally {
                copy.delete()
            }
        }
    }

    @Synchronized
    override fun commit(token: String?) {
        requireOwner()
        val pending = staged ?: throw IOException("No staged update")
        check(token == pending.token && SystemClock.elapsedRealtime() < pending.expires &&
            installedVersion() < pending.version) { "Update token expired or changed" }
        try {
            val result = command(listOf("install-commit", pending.session.toString()))
            check(result.lineSequence().any { it.trim() == "Success" }) { "Package manager did not confirm install" }
            staged = null
        } finally {
            clearStage()
        }
    }

    @Synchronized
    override fun abandon(token: String?) {
        requireOwner()
        if (staged?.token == token) clearStage()
    }

    @Synchronized
    override fun destroy() {
        // Shizuku server owns reserved lifecycle transaction; does not grant install authority.
        clearStage()
        kotlin.system.exitProcess(0)
    }

    private fun clearStage() {
        val pending = staged ?: return
        staged = null
        runCatching { command(listOf("install-abandon", pending.session.toString())) }
    }

    private fun command(args: List<String>, input: File? = null, expectedSha: String? = null, expectedLength: Long = 0L): String {
        // No shell interpolation, arbitrary command flags, grant, downgrade or installer attribution spoof.
        val process = ProcessBuilder(listOf("/system/bin/pm") + args).redirectErrorStream(true).start()
        val timedOut = AtomicBoolean(false)
        val out = ByteArrayOutputStream()
        val drain = Thread {
            runCatching {
                process.inputStream.use { stream ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val n = stream.read(buffer)
                        if (n < 0) break
                        val remaining = 8192 - out.size()
                        if (remaining > 0) out.write(buffer, 0, minOf(n, remaining))
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val timer = Executors.newSingleThreadScheduledExecutor()
        val deadline = timer.schedule({ timedOut.set(true); process.destroyForcibly() }, 180, TimeUnit.SECONDS)
        try {
            process.outputStream.use { output ->
                if (input != null) FileInputStream(input).use { source ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(UpdateCacheFiles.BUFFER_SIZE)
                    var count = 0L
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        count += n
                        check(count <= expectedLength) { "Staged APK changed" }
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                    check(count == expectedLength &&
                        UpdateCacheFiles.hex(digest.digest()).equals(expectedSha, true)) { "Staged APK digest changed" }
                }
            }
            check(process.waitFor(180, TimeUnit.SECONDS) && !timedOut.get()) { "Package manager timed out" }
            drain.join(2000)
            check(!drain.isAlive && process.exitValue() == 0) { "Package manager rejected update" }
            return out.toString(Charsets.UTF_8.name()).trim()
        } finally {
            deadline.cancel(false); timer.shutdownNow()
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.inputStream.close() }
        }
    }
}
