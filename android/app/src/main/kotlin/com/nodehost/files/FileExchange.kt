package com.nodehost.files

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.OsConstants.S_ISDIR
import org.apache.commons.compress.archivers.zip.ZipFile
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class FileExchange(private val context: Context, private val files: ProjectFiles) {
    private val resolver = context.contentResolver

    private fun uri(value: String): Uri = Uri.parse(value).also {
        if (it.scheme != "content") fail("FILE_PERMISSION_DENIED", "Choose files through Android Documents.")
    }

    private fun stageFile(input: InputStream, target: File, budget: FileBudget) {
        if (target.exists()) fail("FILE_ALREADY_EXISTS", "Import contains duplicate or conflicting paths.")
        val temp = FilePayload.stage(target.parentFile!!) { FilePayload.stream(input, it, budget::bytes) }
        try { FilePayload.publish(temp, target) } finally { temp.delete() }
    }

    fun import(directory: String, uris: List<String>, mode: String, choice: String, budget: FileBudget, completed: MutableList<String>) {
        if (uris.isEmpty() || uris.size > 200) fail("FILE_TOO_LARGE", "Select between 1 and 200 documents.")
        files.paths.directory(directory, true) { }
        val stage = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "nh-import-").toFile()
        try {
            val source = File(stage, "source").apply { mkdir() }
            for (value in uris) {
                val doc = uri(value)
                when (mode) {
                    "zip" -> {
                        val zip = File(stage, "archive")
                        requireNotNull(resolver.openInputStream(doc)).use { stageFile(it, zip, budget) }
                        unzip(zip, source, budget)
                        zip.delete()
                    }
                    "tree" -> {
                        val id = DocumentsContract.getTreeDocumentId(doc)
                        val root = DocumentsContract.buildDocumentUriUsingTree(doc, id)
                        val name = displayName(root)
                        files.paths.validated(name, true)
                        val target = File(source, name)
                        if (!target.mkdir()) fail("FILE_ALREADY_EXISTS", "Folder name conflicts with another import.")
                        readTree(doc, id, target, 1, budget, hashSetOf(id))
                    }
                    else -> {
                        val name = displayName(doc)
                        ProjectPathResolver.name(name)
                        files.paths.validated(name, true)
                        requireNotNull(resolver.openInputStream(doc)).use { stageFile(it, File(source, name), budget) }
                    }
                }
            }
            for (item in source.listFiles().orEmpty().sortedBy { it.name }) {
                budget.check()
                files.writeImported(directory, item.name, choice, budget, item)?.let(completed::add)
            }
        } finally { ProjectPathResolver.deleteTree(stage) }
    }

    private fun displayName(doc: Uri): String = resolver.query(doc, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: fail("FILE_NOT_FOUND", "The document provider did not supply a filename.")

    private fun readTree(tree: Uri, id: String, output: File, depth: Int, budget: FileBudget, active: MutableSet<String>) {
        if (depth > 64) fail("FILE_TOO_LARGE", "Folder nesting exceeds the supported limit.")
        val list = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE)
        val cursor = resolver.query(list, columns, null, null, null)
            ?: fail("FILE_PERMISSION_DENIED", "The document provider could not list the folder.")
        cursor.use {
            while (it.moveToNext()) {
                budget.entry()
                val childId = it.getString(0)
                val name = it.getString(1)
                ProjectPathResolver.name(name)
                files.paths.validated(name, true)
                val dest = File(output, name)
                if (it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (!active.add(childId)) fail("PATH_OUTSIDE_PROJECT", "The document provider returned a folder cycle.")
                    if (!dest.mkdir()) fail("FILE_ALREADY_EXISTS", "The selected tree contains duplicate names.")
                    readTree(tree, childId, dest, depth + 1, budget, active)
                    active.remove(childId)
                } else {
                    val child = DocumentsContract.buildDocumentUriUsingTree(tree, childId)
                    requireNotNull(resolver.openInputStream(child)).use { input -> stageFile(input, dest, budget) }
                }
            }
        }
    }

    fun unzip(zip: File, root: File, budget: FileBudget) {
        if (zip.length() > 250L * 1024 * 1024) fail("FILE_TOO_LARGE", "ZIP archive exceeds 250 MiB.")
        val seen = hashSetOf<String>()
        var expanded = 0L
        ZipFile.builder().setFile(zip).get().use { archive ->
            val entries = archive.entries
            while (entries.hasMoreElements()) {
                budget.entry()
                val entry = entries.nextElement()
                val relative = if (entry.isDirectory) entry.name.removeSuffix("/") else entry.name
                val components = files.paths.validated(relative, true)
                if (components.isEmpty() || !seen.add(relative))
                    fail("FILE_ALREADY_EXISTS", "ZIP contains duplicate or empty paths.")
                if (seen.size > 30000) fail("FILE_TOO_LARGE", "ZIP exceeds 30,000 entries.")
                if (entry.isUnixSymlink || (entry.unixMode and 0xf000) !in setOf(0, 0x4000, 0x8000) ||
                    !archive.canReadEntryData(entry))
                    fail("SYMLINK_UNSUPPORTED", "ZIP contains a link, special file, or unsupported entry.")
                val destination = File(root, relative)
                if (entry.isDirectory) {
                    if (!destination.isDirectory && !destination.mkdirs())
                        fail("FILE_ALREADY_EXISTS", "ZIP has conflicting file and directory paths.")
                } else {
                    if (entry.size < 0 || entry.size > 250L * 1024 * 1024 - expanded)
                        fail("FILE_TOO_LARGE", "Expanded ZIP exceeds 250 MiB.")
                    if (entry.size > root.usableSpace - 1024 * 1024)
                        fail("FILE_STORAGE_FULL", "Free some space before importing this archive.")
                    if (!destination.parentFile!!.isDirectory && !destination.parentFile!!.mkdirs())
                        fail("FILE_ALREADY_EXISTS", "ZIP has conflicting file and directory paths.")
                    if (destination.exists()) fail("FILE_ALREADY_EXISTS", "ZIP has conflicting file and directory paths.")
                    val crc = java.util.zip.CRC32()
                    var actual = 0L
                    val temp = FilePayload.stage(destination.parentFile!!) { out ->
                        archive.getInputStream(entry).use { input ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                actual += read
                                expanded += read
                                if (actual > entry.size || expanded > 250L * 1024 * 1024)
                                    fail("FILE_TOO_LARGE", "ZIP entry exceeds its declared size.")
                                budget.bytes(read)
                                crc.update(buffer, 0, read)
                                out.write(buffer, 0, read)
                            }
                            if (actual != entry.size || crc.value != entry.crc)
                                fail("FILE_OPERATION_FAILED", "ZIP entry failed its integrity check.")
                        }
                    }
                    try { FilePayload.publish(temp, destination) } finally { temp.delete() }
                }
            }
        }
    }

    fun export(selection: List<String>, zip: Boolean, includeSensitive: Boolean, config: JSONObject?, budget: FileBudget, output: java.io.OutputStream) {
        if (!zip) {
            val path = selection.single()
            if (!canExport(path, includeSensitive)) fail("FILE_PERMISSION_DENIED", "Confirm inclusion of sensitive or dependency source.")
            files.paths.entry(path) { file -> ProjectPathResolver.read(file).use { FilePayload.stream(it, output, budget::bytes) } }
            return
        }
        ZipOutputStream(output).use { archive ->
            val emitted = hashSetOf<String>()
            selection.distinct().forEach { path ->
                if (!canExport(path, includeSensitive)) return@forEach
                files.walk(path, budget, { canExport(it, includeSensitive) }) { relative, file, st ->
                    val directory = S_ISDIR(st.st_mode)
                    val name = if (directory) "$relative/" else relative
                    if (emitted.add(name)) {
                        archive.putNextEntry(ZipEntry(name))
                        if (!directory) ProjectPathResolver.read(file).use { FilePayload.stream(it, archive, budget::bytes) }
                        archive.closeEntry()
                    }
                }
            }
            if (config != null) {
                archive.putNextEntry(ZipEntry(".nodehost/export-config.json"))
                archive.write(config.toString(2).toByteArray())
                archive.closeEntry()
            }
        }
    }

    fun exportTo(uri: String, selection: List<String>, zip: Boolean, includeSensitive: Boolean, config: JSONObject?, budget: FileBudget) {
        // Stage before opening the destination, so cancellation and traversal errors leave it untouched.
        val temp = java.nio.file.Files.createTempFile(context.cacheDir.toPath(), "nh-export-", ".tmp").toFile()
        try {
            temp.outputStream().use { export(selection, zip, includeSensitive, config, budget, it) }
            requireNotNull(resolver.openOutputStream(uri(uri), "wt")).use { out ->
                temp.inputStream().use { FilePayload.stream(it, out, budget::bytes) }
            }
        } finally { temp.delete() }
    }

    private fun canExport(path: String, sensitive: Boolean) = path.split('/').none { name ->
        ProjectPathResolver.protected(name) || !sensitive && (name == "node_modules" || ProjectPathResolver.sourceSecret(name))
    }
}
