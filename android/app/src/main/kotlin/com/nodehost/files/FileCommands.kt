package com.nodehost.files

import android.content.Context
import android.graphics.BitmapFactory
import android.system.ErrnoException
import android.system.OsConstants.*
import com.nodehost.EventStream
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class FileCommands(private val context: Context, private val events: EventStream, private val node: File) {
    private data class Job(val project: String, val cancelled: AtomicBoolean = AtomicBoolean(), @Volatile var result: Map<String, Any?>)
    private val jobs = ConcurrentHashMap<String, Job>()

    fun jobStatus(id: String) = jobs[id]?.result
    fun cancel(id: String): Boolean = jobs[id]?.let { it.cancelled.set(true); true } ?: false

    fun heavy(method: String) = method in setOf("files.copy", "files.move", "files.rename", "files.duplicate", "files.delete",
        "files.import", "files.export", "files.share", "files.search", "files.replacePreview", "files.replaceApply",
        "files.trash.restore", "files.trash.delete", "files.versions.restore", "files.versions.delete")

    fun sourceMutation(method: String) = method in setOf("files.writeText", "files.create", "files.createDirectory",
        "files.rename", "files.copy", "files.move", "files.duplicate", "files.delete", "files.import", "files.replaceApply",
        "files.trash.restore", "files.versions.restore")

    fun code(error: Exception): String = when (error) {
        is FileFailure -> error.code
        is ErrnoException -> when (error.errno) {
            ENOENT -> "FILE_NOT_FOUND"
            EEXIST, ENOTEMPTY -> "FILE_ALREADY_EXISTS"
            EACCES, EPERM, EROFS -> "FILE_PERMISSION_DENIED"
            ENOSPC, EDQUOT -> "FILE_STORAGE_FULL"
            ELOOP -> "SYMLINK_UNSUPPORTED"
            else -> "FILE_OPERATION_FAILED"
        }
        is java.nio.file.FileAlreadyExistsException -> "FILE_ALREADY_EXISTS"
        is java.io.FileNotFoundException -> "FILE_NOT_FOUND"
        is SecurityException -> "FILE_PERMISSION_DENIED"
        else -> "FILE_OPERATION_FAILED"
    }

    fun run(method: String, id: String, files: ProjectFiles, args: Map<*, *>, config: JSONObject): Any? {
        val path = args["relativePath"] as? String ?: ""
        val operation = heavy(method)
        val jobId = (args["jobId"] as? String)?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,80}")) } ?: UUID.randomUUID().toString()
        val job = Job(id, result = mapOf("jobId" to jobId, "state" to "RUNNING", "action" to method))
        val done = ArrayList<String>()
        var finished = false
        if (operation) {
            if (jobs.putIfAbsent(jobId, job) != null) fail("FILE_BUSY", "Operation ID is already in use.")
            trimJobs()
            events.emit("file.operationProgress", id, payload = job.result)
        }
        val budget = FileBudget({ job.cancelled.get() }, { bytes, entries ->
            if (operation) {
                job.result = mapOf("jobId" to jobId, "state" to "RUNNING", "action" to method,
                    "bytes" to bytes, "entries" to entries, "completedCount" to done.size)
                events.emit("file.operationProgress", id, payload = job.result)
            }
        }, seconds = if (method == "files.search" || method == "files.replacePreview") 8 else 120)
        try {
            val result = dispatch(method, files, path, args, config, budget, done)
            finished = true
            if (method == "editor.draft.read" && result != null)
                events.emit("editor.draftRecovered", id, payload = mapOf("relativePath" to path))
            return result
        } catch (error: Exception) {
            if (code(error) == "FILE_CONFLICT") events.emit("file.conflict", id, payload = mapOf("relativePath" to path))
            if (operation) job.result = job.result + ("errorCode" to code(error))
            throw error
        } finally {
            if (operation) {
                val status = when { finished -> "SUCCEEDED"; job.cancelled.get() -> "CANCELLED"; else -> "FAILED" }
                job.result = job.result + mapOf("state" to status, "completed" to done.toList(), "finishedAt" to System.currentTimeMillis())
                events.emit("file.operationFinished", id, payload = job.result - "completed")
            }
            if (files.changed.isNotEmpty()) {
                val type = when (method) {
                    "files.create", "files.createDirectory", "files.copy", "files.duplicate", "files.import" -> "file.created"
                    "files.rename" -> "file.renamed"
                    "files.move" -> "file.moved"
                    "files.delete" -> "file.deleted"
                    else -> "file.modified"
                }
                events.emit(type, id, payload = mapOf("paths" to files.changed.take(100), "truncated" to (files.changed.size > 100)))
            }
        }
    }

    private fun trimJobs() {
        jobs.entries.filter { it.value.result["finishedAt"] != null }
            .sortedByDescending { it.value.result["finishedAt"] as Long }.drop(63)
            .forEach { jobs.remove(it.key, it.value) }
    }

    private fun dispatch(method: String, files: ProjectFiles, path: String, args: Map<*, *>, config: JSONObject,
                         budget: FileBudget, done: MutableList<String>): Any? {
        val editor = EditorFiles(files)
        val search = FileSearch(files)
        val limit = ((args["editLimit"] as? Number)?.toInt() ?: FilePayload.EDIT_LIMIT).coerceIn(65536, FilePayload.MAX_EDIT_LIMIT)
        val choice = args["conflict"] as? String ?: "cancel"
        if (choice !in setOf("cancel", "replace", "keepBoth", "skip")) fail("INVALID_FILENAME", "Unknown conflict policy.")
        fun text(name: String) = args[name] as? String ?: fail("INVALID_FILENAME", "Missing $name.")
        fun list(name: String): List<String> {
            val values = args[name] as? List<*> ?: return listOf(path)
            if (values.size > 200) fail("FILE_TOO_LARGE", "Select at most 200 items per operation.")
            return values.map { it as? String ?: fail("INVALID_FILENAME", "Invalid path list.") }
        }
        return when (method) {
            "files.list" -> files.list(path, args)
            "files.stat" -> files.paths.entry(path) { files.metadata(it, path) }
            "files.readText" -> files.readText(path, limit)
            "files.revision" -> files.revision(path, limit)
            "files.preview" -> preview(files, path)
            "files.writeText" -> files.save(path, text("content"), args["expectedRevision"] as? String,
                args["overwrite"] == true, limit, args["retainVersions"] != false)
            "files.create", "files.createDirectory" -> files.create(path, method.endsWith("Directory"), (args["content"] as? String).orEmpty())
            "files.rename", "files.copy", "files.move", "files.duplicate" -> {
                val directory = args["destinationDirectory"] as? String
                val selection = list("paths")
                for (source in selection) {
                    budget.check()
                    val to = when (method) {
                        "files.rename" -> ProjectPathResolver.join(source.substringBeforeLast('/', ""), text("name").also(ProjectPathResolver::name))
                        "files.duplicate" -> source
                        else -> ProjectPathResolver.join(directory ?: fail("INVALID_FILENAME", "Choose a destination folder."), source.substringAfterLast('/'))
                    }
                    files.transfer(source, to, if (method == "files.duplicate") "keepBoth" else choice,
                        method in setOf("files.rename", "files.move"), budget)?.let(done::add)
                }
                mapOf("completed" to done)
            }
            "files.delete" -> {
                list("paths").forEach { budget.check(); files.delete(it, budget); done.add(it) }
                mapOf("completed" to done)
            }
            "files.import" -> {
                FileExchange(context, files).import(path, list("uris"), text("mode"), choice, budget, done)
                mapOf("completed" to done)
            }
            "files.export", "files.share" -> {
                val exchange = FileExchange(context, files)
                val selection = list("paths")
                val zip = args["zip"] != false
                val include = args["includeSensitive"] == true
                val exportedConfig = if (zip && args["includeConfig"] == true) JSONObject().apply {
                    for (key in listOf("name", "launchMode", "entryPoint", "entryPath", "workingDirectory", "scriptName", "port", "host"))
                        if (config.has(key)) put(key, config.get(key))
                } else null
                if (method == "files.export") {
                    exchange.exportTo(text("uri"), selection, zip, include, exportedConfig, budget)
                    null
                } else {
                    val root = File(context.cacheDir, "file-shares").apply { mkdirs() }
                    root.listFiles().orEmpty().filter { it.lastModified() < System.currentTimeMillis() - 3600000 }
                        .forEach(ProjectPathResolver::deleteTree)
                    if ((root.list()?.size ?: 0) >= 32) fail("FILE_STORAGE_FULL", "Too many recent shares. Try again later.")
                    val dir = java.nio.file.Files.createTempDirectory(root.toPath(), "share-").toFile()
                    val name = if (zip) "nodehost-source.zip" else selection.single().substringAfterLast('/').also(ProjectPathResolver::name)
                    val target = File(dir, name)
                    try {
                        target.outputStream().use { exchange.export(selection, zip, include, exportedConfig, budget, it) }
                        FileShareProvider.uri(context, target)
                    } catch (error: Exception) {
                        ProjectPathResolver.deleteTree(dir)
                        throw error
                    }
                }
            }
            "files.search", "files.replacePreview" -> search.scan(args, budget, method.endsWith("Preview"))
            "files.replaceApply" -> {
                if (args["confirmed"] != true) fail("FILE_PERMISSION_DENIED", "Confirm the preview before applying replacements.")
                val rows = args["preview"] as? List<*> ?: emptyList<Any>()
                if (rows.size > 100) fail("FILE_TOO_LARGE", "Apply replacements to at most 100 files.")
                rows.forEach { item ->
                    budget.check()
                    val row = item as? Map<*, *> ?: fail("INVALID_FILENAME", "Invalid replacement preview.")
                    val filePath = row["path"] as? String ?: fail("INVALID_FILENAME", "Missing preview path.")
                    val doc = files.readText(filePath, FilePayload.EDIT_LIMIT)
                    val current = doc.getValue("content") as String
                    budget.bytes(current.toByteArray().size)
                    val next = search.replace(current, text("query"), text("replacement"), args["caseSensitive"] == true, args["wholeWord"] == true)
                    files.save(filePath, next, row["revision"] as? String, false, FilePayload.EDIT_LIMIT, true, "project_replace")
                    done += filePath
                }
                mapOf("completed" to done)
            }
            "files.trash.list", "files.versions.list" -> files.recoveryList(method.contains("versions"), path.takeIf { it.isNotEmpty() })
            "files.versions.read" -> files.recoveryRead(text("recordId"))
            "files.trash.restore", "files.versions.restore" -> files.restore(method.contains("versions"), text("recordId"), choice, budget)
            "files.trash.delete", "files.versions.delete" -> files.recoveryDelete(method.contains("versions"), text("recordId"), args["confirmed"] == true)
            "editor.session.load" -> editor.session()
            "editor.session.save" -> editor.sessionSave(args)
            "editor.draft.read" -> editor.draftRead(path)
            "editor.draft.write" -> editor.draftWrite(path, text("content"), text("expectedRevision"))
            "editor.draft.delete" -> editor.draftDelete(path)
            "editor.validate" -> editor.validate(path, text("content"), node, context.cacheDir)
            "editor.format" -> editor.format(text("content"))
            else -> fail("FILE_OPERATION_FAILED", "Unknown file operation.")
        }
    }

    private fun preview(files: ProjectFiles, path: String): Map<String, Any?> = files.paths.entry(path) { file ->
        val metadata = files.metadata(file, path)
        if (metadata["type"] != "file") return@entry metadata
        if (file.extension.lowercase() in setOf("png", "jpg", "jpeg", "webp") && (metadata["size"] as Long) <= 4L * 1024 * 1024) {
            val data = FilePayload.bytes(file, 4 * 1024 * 1024)
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
            if (options.outWidth in 1..8192 && options.outHeight in 1..8192 && options.outWidth.toLong() * options.outHeight <= 16000000)
                return@entry metadata + ("image" to data)
        }
        val head = ProjectPathResolver.read(file).use { FilePayload.prefix(it, 4096) }
        val text = runCatching {
            // A truncated UTF-8 character at the preview boundary is not an encoding failure.
            if ((metadata["size"] as Long) <= head.size) FilePayload.decode(head)
            else (0..3).firstNotNullOfOrNull { trim -> runCatching { FilePayload.decode(head.copyOf(head.size - trim)) }.getOrNull() }
        }.getOrNull()
        metadata + if (text != null) mapOf("text" to text, "truncated" to ((metadata["size"] as Long) > head.size))
        else mapOf("hex" to head.take(256).joinToString(" ") { "%02x".format(it) })
    }
}
