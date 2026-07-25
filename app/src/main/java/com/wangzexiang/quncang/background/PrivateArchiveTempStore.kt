package com.wangzexiang.quncang.background

import android.content.Context
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object PrivateArchiveJobLocks {
    private val locks = Array(64) { Mutex() }
    suspend fun <T> withJob(jobId: String, block: suspend () -> T): T {
        require(PrivateArchiveTempStore.isSafeJobId(jobId))
        val mutex = locks[(jobId.hashCode() and Int.MAX_VALUE) % locks.size]
        return mutex.withLock { block() }
    }
}

/** The only production deletion boundary for files/archive-temp. */
class PrivateArchiveTempStore internal constructor(private val filesDirectory: File) {
    constructor(context: Context) : this(context.applicationContext.filesDir)

    private val privateRoot = File(filesDirectory, DIRECTORY_NAME)

    fun jobDirectory(jobId: String, create: Boolean = false): File {
        requireSafeJobId(jobId)
        val root = checkedRoot(create)
        val target = File(root, jobId).absoluteFile.normalizePath()
        check(target.parentFile == root.absoluteFile.normalizePath())
        check(!Files.isSymbolicLink(target.toPath())) { "Archive temp job directory is a symbolic link" }
        if (create) {
            check(target.isDirectory || target.mkdirs()) { "Unable to create private archive temp directory" }
            validateTree(target.toPath())
        }
        return target
    }

    fun deleteJob(jobId: String, leaseValid: () -> Boolean = { true }): Boolean =
        deleteValidated(jobDirectory(jobId), leaseValid)

    fun deleteAll(): Boolean {
        val root = checkedRoot(create = false)
        if (!root.exists()) return true
        validateTree(root.toPath())
        for (child in root.listFiles() ?: return false) {
            requireSafeJobId(child.name)
            if (!deleteValidated(child)) return false
        }
        return root.delete() || !root.exists()
    }

    fun listJobDirectories(): List<File> {
        val root = checkedRoot(create = false)
        if (!root.exists()) return emptyList()
        validateTree(root.toPath())
        return root.listFiles()?.filter { it.isDirectory && isSafeJobId(it.name) }.orEmpty()
    }

    private fun deleteValidated(target: File, leaseValid: () -> Boolean = { true }): Boolean {
        check(leaseValid()) { "Archive temp cleanup lease was lost" }
        val root = checkedRoot(create = false)
        if (!target.exists()) return true
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val targetPath = target.toPath().toAbsolutePath().normalize()
        check(targetPath.parent == rootPath) { "Refusing archive temp path outside private root" }
        validateTree(targetPath)
        check(target.canonicalFile.parentFile == root.canonicalFile) { "Refusing canonical path outside private root" }
        Files.walkFileTree(targetPath, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                check(leaseValid()) { "Archive temp cleanup lease was lost" }
                check(!attrs.isSymbolicLink && !Files.isSymbolicLink(file))
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                if (exc != null) throw exc
                check(leaseValid()) { "Archive temp cleanup lease was lost" }
                check(!Files.isSymbolicLink(dir))
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
        return !target.exists()
    }

    private fun checkedRoot(create: Boolean): File {
        val files = filesDirectory.absoluteFile.normalizePath()
        check(!Files.isSymbolicLink(files.toPath())) { "Application files directory is a symbolic link" }
        val root = privateRoot.absoluteFile.normalizePath()
        check(root.parentFile == files) { "Archive temp root escaped application files" }
        check(!Files.isSymbolicLink(root.toPath())) { "Archive temp root is a symbolic link" }
        if (create) check(root.isDirectory || root.mkdirs()) { "Unable to create archive temp root" }
        if (root.exists()) {
            check(root.isDirectory) { "Archive temp root is not a directory" }
            check(root.canonicalFile.parentFile == files.canonicalFile) { "Archive temp root escaped application files" }
        }
        return root
    }

    private fun validateTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                check(!attrs.isSymbolicLink && !Files.isSymbolicLink(dir)) { "Symbolic links are not allowed in archive temp" }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                check(!attrs.isSymbolicLink && !Files.isSymbolicLink(file)) { "Symbolic links are not allowed in archive temp" }
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun File.normalizePath(): File = toPath().normalize().toFile()

    companion object {
        const val DIRECTORY_NAME = "archive-temp"
        private val JOB_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        fun isSafeJobId(value: String): Boolean = value != "." && value != ".." && JOB_ID.matches(value)
        private fun requireSafeJobId(value: String) = require(isSafeJobId(value)) { "Invalid archive job id" }
    }
}
