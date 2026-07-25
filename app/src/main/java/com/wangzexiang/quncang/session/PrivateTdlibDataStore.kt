package com.wangzexiang.quncang.session

import android.content.Context
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Deletes only the direct app-private files/tdlib tree and refuses every symbolic link. */
internal class PrivateTdlibDataStore(context: Context) {
    private val files = context.applicationContext.filesDir.toPath().toAbsolutePath().normalize()
    private val target = files.resolve("tdlib").normalize()

    fun deleteAll(): Boolean {
        check(target.parent == files)
        if (!Files.exists(target)) return true
        check(!Files.isSymbolicLink(files) && !Files.isSymbolicLink(target))
        check(target.toFile().canonicalFile.parentFile == files.toFile().canonicalFile)
        Files.walkFileTree(target, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                check(!attrs.isSymbolicLink && !Files.isSymbolicLink(dir))
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                check(!attrs.isSymbolicLink && !Files.isSymbolicLink(file))
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
        return !Files.exists(target)
    }
}
