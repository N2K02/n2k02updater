package dev.n2k02.updater

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Exactly one digest-scoped private directory may survive between accelerated attempts. */
internal object ArneCacheScope {
    const val MAX_APK_BYTES = 512L * 1024 * 1024
    const val FREE_MARGIN = 5L * 1024 * 1024
    private const val JOURNAL_MARGIN = 1024L * 1024
    private const val MAX_ENTRIES = 1024
    private val namePattern = Regex("arne-v1-[0-9]+-[a-f0-9]{64}")

    fun name(release: UpdateRelease): String? = release.sha256?.lowercase()
        ?.takeIf { release.versionCode > 0L && it.matches(Regex("[a-f0-9]{64}")) }
        ?.let { "arne-v1-${release.versionCode}-$it" }

    fun scope(directory: File, release: UpdateRelease): File? =
        name(release)?.let { File(directory.canonicalFile, it) }

    fun completed(scope: File): File = File(scope, "complete.part")
    fun cap(size: Long): Long = 3 * size + JOURNAL_MARGIN
    fun exists(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    fun requireDirectory(scope: File) {
        val p = scope.toPath()
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) || scope.canonicalFile != scope)
            throw ArneTerminalTransfer()
    }

    fun create(scope: File) {
        if (!exists(scope)) Files.createDirectory(scope.toPath())
        requireDirectory(scope)
    }

    /** No symlink, arbitrary depth, special nodes, or unbounded manifest of partial files. */
    fun retainedBytes(scope: File, limit: Long): Long {
        if (!exists(scope)) return 0L
        requireDirectory(scope)
        var entries = 0
        var bytes = 0L
        Files.walkFileTree(scope.toPath(), object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (++entries > MAX_ENTRIES || scope.toPath().relativize(dir).nameCount > 8)
                    throw ArneTerminalTransfer()
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (++entries > MAX_ENTRIES || !attrs.isRegularFile || attrs.isSymbolicLink ||
                    attrs.size() < 0L || attrs.size() > limit - bytes) throw ArneTerminalTransfer()
                bytes += attrs.size()
                return FileVisitResult.CONTINUE
            }
        })
        return bytes
    }

    /** Need an entirely empty scope, not merely zero byte files, for pre-payload decline. */
    fun empty(scope: File): Boolean = !exists(scope) || run {
        requireDirectory(scope)
        Files.newDirectoryStream(scope.toPath()).use { !it.iterator().hasNext() }
    }

    fun isCompleteFile(scope: File, file: File): Boolean {
        requireDirectory(scope)
        return file == completed(scope) && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            file.canonicalFile == file
    }

    /** Deletion uses NIO's default non-following walk: even a symlink is removed, not its target. */
    fun discard(scope: File) {
        if (!namePattern.matches(scope.name)) throw IOException("Invalid ARNE stage")
        if (!exists(scope)) return
        Files.walkFileTree(scope.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    /** Failure to prune is a blocker for acceleration, so no unbounded retained paths accumulate. */
    fun prune(directory: File, keep: UpdateRelease?): Int {
        val keepName = keep?.let(::name)
        var removed = 0
        directory.listFiles().orEmpty().filter {
            namePattern.matches(it.name) && it.name != keepName
        }.forEach {
            discard(it)
            removed++
        }
        return removed
    }
}
