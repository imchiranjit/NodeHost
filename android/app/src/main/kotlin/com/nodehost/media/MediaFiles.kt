package com.nodehost.media

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.nodehost.files.ProjectPathResolver
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class MediaFiles(private val context: Context, private val root: File, private val dao: MediaDao) {
    val inputs get() = directory("inputs")
    val staging get() = directory("staging")
    val outputs get() = directory("outputs")

    fun directory(name: String): File = File(root, name).also {
        check(root.mkdirs() || root.isDirectory)
        check(root.canonicalFile == root.absoluteFile)
        check(it.mkdirs() || it.isDirectory)
        check(it.canonicalFile == it.absoluteFile)
    }

    fun import(uri: Uri, limit: Long): MediaInputRow {
        if (uri.scheme != "content") throw MediaFailure("MEDIA_INPUT_INVALID", "Select a file from Android Documents.")
        val id = UUID.randomUUID().toString()
        val resolver = context.contentResolver
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0)?.filterNot(Char::isISOControl)?.take(120) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Media input"
        val temporary = Files.createTempFile(staging.toPath(), "import-", ".part").toFile()
        try {
            val count = resolver.openInputStream(uri)?.use { copy(it, temporary, limit) }
                ?: throw MediaFailure("MEDIA_INPUT_NOT_FOUND", "Android Documents did not provide the selected file.")
            if (count == 0L) throw MediaFailure("MEDIA_INPUT_INVALID", "The selected file is empty.")
            val target = File(inputs, id)
            Files.move(temporary.toPath(), target.toPath(), ATOMIC_MOVE)
            val row = MediaInputRow(id, name, count, System.currentTimeMillis())
            try {
                dao.insertInput(row)
            } catch (failure: Exception) {
                Files.deleteIfExists(target.toPath())
                throw failure
            }
            return row
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
    }

    fun stageSource(root: File, path: String, output: File, limit: Long, control: MediaControl) {
        val names = ProjectPathResolver.parts(path)
        if (names.any { ProjectPathResolver.sourceSecret(it) || it.startsWith('.') } || ProjectPathResolver.dependency(path))
            throw MediaFailure("MEDIA_INPUT_INVALID", "Select a media file within the project source.")
        ProjectPathResolver(root).entry(path) { file ->
            ProjectPathResolver.read(file).use { copy(it, output, limit, control::check) }
        }
    }

    fun input(id: String): File {
        val file = safeFile(inputs, listOf(id))
        if (dao.input(id) == null || file == null)
            throw MediaFailure("MEDIA_INPUT_NOT_FOUND", "Import this media file again.")
        return file
    }

    fun publish(id: String, stage: File): File = File(outputs, id).also {
        Files.move(stage.toPath(), it.toPath(), ATOMIC_MOVE)
    }

    fun guard(limit: Long) {
        if (root.usableSpace < MIN_FREE || size(root, limit) > limit)
            throw MediaFailure("MEDIA_STORAGE_INSUFFICIENT", "The configured media storage limit or device reserve was reached.")
    }

    fun cacheInfo(): Map<String, Any?> = mapOf(
        "inputsBytes" to size(inputs), "outputsBytes" to size(outputs), "temporaryBytes" to size(staging),
        "usableDeviceBytes" to root.usableSpace,
    )

    private fun copy(input: InputStream, target: File, limit: Long, check: () -> Unit = {}): Long {
        check()
        guard(limit)
        val allowance = minOf(MAX_INPUT, limit - size(root, limit), root.usableSpace - MIN_FREE)
        if (allowance <= 0) throw MediaFailure("MEDIA_STORAGE_INSUFFICIENT", "Free device or media cache space before importing.")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        target.outputStream().use { output ->
            while (true) {
                check()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > allowance) throw MediaFailure("MEDIA_STORAGE_INSUFFICIENT", "The media input exceeds the available staging space.")
                output.write(buffer, 0, count)
            }
        }
        return total
    }

    fun export(id: String, output: String, uri: Uri) {
        require(uri.scheme == "content")
        val directory = File(outputs, id)
        val file = output.takeUnless { it == "DIRECTORY" }?.let { safeFile(directory, listOf(it)) }
        if (file == null && (output != "DIRECTORY" || !Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)))
            throw MediaFailure("MEDIA_OUTPUT_INVALID", "The output could not be found.")
        val stream = context.contentResolver.openOutputStream(uri, "wt")
            ?: throw MediaFailure("MEDIA_OUTPUT_INVALID", "Android Documents could not open the destination.")
        stream.use { target ->
            if (file != null) {
                ProjectPathResolver.read(file).use { it.copyTo(target) }
            } else {
                ZipOutputStream(target).use { zip ->
                    Files.walk(directory.toPath()).use { paths ->
                        paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.forEach { path ->
                            val name = directory.toPath().relativize(path).joinToString("/")
                            zip.putNextEntry(ZipEntry(name))
                            ProjectPathResolver.read(path.toFile()).use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val MAX_INPUT = 1024L * 1024 * 1024
        private const val MIN_FREE = 192L * 1024 * 1024

        fun size(root: File, limit: Long = Long.MAX_VALUE): Long {
            if (!root.exists()) return 0
            var count = 0
            var bytes = 0L
            Files.walk(root.toPath()).use { paths ->
                val iterator = paths.iterator()
                while (iterator.hasNext()) {
                    val path = iterator.next()
                    if (Files.isRegularFile(path, NOFOLLOW_LINKS)) bytes += Files.size(path)
                    if (++count > 20_000 || bytes > limit) return Long.MAX_VALUE
                }
            }
            return bytes
        }

        fun safeFile(root: File, parts: List<String>): File? {
            if (parts.isEmpty() || parts.any { it.isEmpty() || it == "." || it == ".." || it.any { c -> c in "/\\:\u0000" } })
                return null
            if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) || root.canonicalFile != root.absoluteFile) return null
            var current = root
            for (segment in parts) {
                current = File(current, segment)
                if (Files.isSymbolicLink(current.toPath())) return null
            }
            return current.takeIf { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
        }
    }
}
