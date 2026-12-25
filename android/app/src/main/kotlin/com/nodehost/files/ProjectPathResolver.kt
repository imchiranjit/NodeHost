package com.nodehost.files

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.*
import android.system.StructStat
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files

internal class FileFailure(val code: String, message: String) : Exception(message)
internal fun fail(code: String, message: String): Nothing = throw FileFailure(code, message)

internal class ProjectPathResolver(private val root: File) {
    companion object {
        private val reserved = setOf(".git", ".nodehost", ".package-lock.json")
        fun parts(path: String): List<String> {
            if (path.isEmpty()) return emptyList()
            if (path.length > 4096 || path.startsWith('/') || path.split('/').any { it == ".." || it == "." })
                fail("PATH_OUTSIDE_PROJECT", "Use a path relative to the project source.")
            return path.split('/').also { names ->
                if (names.size > 64) fail("INVALID_FILENAME", "Directory nesting exceeds 64 levels.")
                names.forEach(::name)
            }
        }

        fun name(name: String) {
            if (name.isBlank() || name == "." || name == ".." || name.toByteArray().size > 255 ||
                name.any { it == '/' || it == '\\' || it == ':' || it.isISOControl() })
                fail("INVALID_FILENAME", "Enter a valid file or folder name.")
        }

        fun protected(name: String) = name in reserved || name.startsWith(".nh-")
        fun dependency(path: String) = "node_modules" in path.split('/')
        fun sourceSecret(name: String) = name == ".env" || name.startsWith(".env.") || name == ".npmrc"
        fun join(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"
        fun stat(file: File): StructStat? = try {
            Os.lstat(file.path)
        } catch (error: ErrnoException) {
            if (error.errno == ENOENT) null else throw error
        }

        fun regular(stat: StructStat) = S_ISREG(stat.st_mode) && stat.st_nlink == 1L
        fun checkRegular(stat: StructStat?) {
            if (stat == null) fail("FILE_NOT_FOUND", "The file no longer exists.")
            if (!regular(stat)) fail("SYMLINK_UNSUPPORTED", "Links and special files cannot be opened.")
        }

        fun read(file: File): FileInputStream {
            checkRegular(stat(file))
            val fd = try {
                Os.open(file.path, O_RDONLY or O_NOFOLLOW or O_NONBLOCK or O_CLOEXEC, 0)
            } catch (error: ErrnoException) {
                if (error.errno == ELOOP) fail("SYMLINK_UNSUPPORTED", "Symbolic links cannot be opened.")
                throw error
            }
            val pfd = try {
                checkRegular(Os.fstat(fd))
                ParcelFileDescriptor.dup(fd)
            } finally {
                Os.close(fd)
            }
            return ParcelFileDescriptor.AutoCloseInputStream(pfd)
        }

        fun deleteTree(file: File) {
            // Used only for app-owned staging/recovery trees. Files.walk does not follow links.
            if (stat(file) == null) return
            Files.walk(file.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }

    private fun open(file: File): ParcelFileDescriptor {
        val info = stat(file) ?: fail("FILE_NOT_FOUND", "The directory no longer exists.")
        if (!S_ISDIR(info.st_mode)) fail("SYMLINK_UNSUPPORTED", "Only real directories can be traversed.")
        val fd = try {
            Os.open(file.path, O_RDONLY or O_NONBLOCK or O_NOFOLLOW or O_CLOEXEC, 0)
        } catch (error: ErrnoException) {
            if (error.errno == ELOOP || error.errno == ENOTDIR)
                fail("SYMLINK_UNSUPPORTED", "A directory was replaced or is a symbolic link.")
            throw error
        }
        return try {
            val opened = Os.fstat(fd)
            if (!S_ISDIR(opened.st_mode) || opened.st_ino != info.st_ino || opened.st_dev != info.st_dev)
                fail("FILE_CONFLICT", "The directory changed while it was being opened.")
            ParcelFileDescriptor.dup(fd)
        } finally { Os.close(fd) }
    }

    fun <T> directory(path: String, write: Boolean = false, block: (File) -> T): T {
        val names = validated(path, write)
        if (root.canonicalFile != root.absoluteFile)
            fail("PATH_OUTSIDE_PROJECT", "The project source root is no longer valid.")
        var fd = open(root)
        try {
            for (name in names) {
                val next = open(File("/proc/self/fd/${fd.fd}", name))
                fd.close()
                fd = next
            }
            return block(File("/proc/self/fd/${fd.fd}"))
        } finally {
            fd.close()
        }
    }

    fun <T> entry(path: String, write: Boolean = false, block: (File) -> T): T {
        val names = validated(path, write)
        if (names.isEmpty()) fail("FILE_PERMISSION_DENIED", "This operation requires a file or folder inside the project.")
        return directory(names.dropLast(1).joinToString("/"), write) { block(File(it, names.last())) }
    }

    fun validated(path: String, write: Boolean): List<String> = parts(path).also { names ->
        if (names.any(::protected) || write && "node_modules" in names)
            fail("FILE_PERMISSION_DENIED", "This path is protected.")
    }
}
