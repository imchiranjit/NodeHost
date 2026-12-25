package com.nodehost.files

import android.system.Os
import android.system.OsConstants.*
import org.json.JSONObject
import com.nodehost.toMap
import java.io.File
import java.time.Instant
import java.util.UUID

internal class ProjectFiles(root: File, private val folder: File, private val versionCount: Int = 100,
                            private val trashLimit: Long = 256L * 1024 * 1024) {
    val paths = ProjectPathResolver(root)
    private val versions get() = privateDirectory("file-recovery/versions")
    private val trash get() = privateDirectory("file-recovery/trash")
    val changed = linkedSetOf<String>()

    private fun privateDirectory(path: String): File {
        var current = folder
        for (part in path.split('/')) {
            current = File(current, part)
            if (ProjectPathResolver.stat(current) == null) current.mkdir()
            if (current.canonicalFile != current.absoluteFile || ProjectPathResolver.stat(current)?.let { S_ISDIR(it.st_mode) } != true)
                fail("FILE_PERMISSION_DENIED", "Project recovery storage is unavailable.")
        }
        return current
    }

    fun privateState() = privateDirectory("file-recovery/editor")

    fun metadata(file: File, path: String): Map<String, Any?> {
        val st = ProjectPathResolver.stat(file) ?: fail("FILE_NOT_FOUND", "The entry no longer exists.")
        val type = when {
            S_ISDIR(st.st_mode) -> "directory"
            ProjectPathResolver.regular(st) -> "file"
            else -> "link"
        }
        return mapOf("name" to file.name, "relativePath" to path, "type" to type,
            "size" to st.st_size.takeIf { type == "file" },
            "modifiedAt" to Instant.ofEpochSecond(st.st_mtime).toString(),
            "editable" to (type == "file" && !ProjectPathResolver.dependency(path) && st.st_size <= FilePayload.MAX_EDIT_LIMIT))
    }

    fun list(path: String, args: Map<*, *>): Map<String, Any> = paths.directory(path) { dir ->
        val nameFilter = (args["query"] as? String).orEmpty().take(255)
        val rows = ArrayList<Map<String, Any?>>()
        java.nio.file.Files.newDirectoryStream(dir.toPath()).use { entries ->
            for (file in entries) {
                val name = file.fileName.toString()
                if (ProjectPathResolver.protected(name) ||
                    name.startsWith('.') && args["showHidden"] != true ||
                    name == "node_modules" && args["showDependencies"] != true ||
                    !name.contains(nameFilter, ignoreCase = true)) continue
                try {
                    rows.add(metadata(file.toFile(), ProjectPathResolver.join(path, name)))
                } catch (error: FileFailure) {
                    if (error.code != "FILE_NOT_FOUND") throw error
                }
                if (rows.size > 50000) fail("FILE_TOO_LARGE", "Use a filename filter for directories with over 50,000 matches.")
            }
        }
        val key = when (args["sortBy"]) {
            "size" -> compareBy<Map<String, Any?>> { it["size"] as? Long ?: -1 }
            "modified" -> compareBy { Instant.parse(it["modifiedAt"] as String) }
            "type" -> compareBy { (it["name"] as String).substringAfterLast('.', "").lowercase() }
            else -> compareBy { (it["name"] as String).lowercase() }
        }
        val order = if (args["ascending"] == false) key.reversed() else key
        rows.sortWith(compareBy<Map<String, Any?>> { it["type"] != "directory" }
            .then(order).thenBy { it["name"] as String })
        val offset = ((args["offset"] as? Number)?.toInt() ?: 0).coerceIn(0, rows.size)
        val end = minOf(rows.size, offset + ((args["limit"] as? Number)?.toInt() ?: 100).coerceIn(1, 250))
        mapOf("relativePath" to path, "entries" to rows.subList(offset, end), "hasMore" to (end < rows.size))
    }

    fun readText(path: String, limit: Int): Map<String, Any?> = paths.entry(path) { file ->
        val data = FilePayload.bytes(file, limit)
        val text = FilePayload.decode(data)
        mapOf("content" to text, "revision" to FilePayload.digest(data),
            "editable" to !ProjectPathResolver.dependency(path))
    }

    fun revision(path: String, limit: Int): String = paths.entry(path) { FilePayload.digest(FilePayload.bytes(it, limit)) }

    fun save(path: String, text: String, expected: String?, overwrite: Boolean, limit: Int, retain: Boolean, origin: String = "editor"): Map<String, Any> {
        if (text.length > limit) fail("FILE_TOO_LARGE", "The document exceeds the current editing limit.")
        val data = FilePayload.encode(text)
        if (data.size > limit) fail("FILE_TOO_LARGE", "The UTF-8 document exceeds the current editing limit.")
        FilePayload.decode(data)
        return paths.entry(path, true) { target ->
            val original = ProjectPathResolver.stat(target) ?: fail("FILE_NOT_FOUND", "The source disappeared. Use Save as to create a new file.")
            val old = FilePayload.bytes(target, limit)
            FilePayload.decode(old)
            val revision = FilePayload.digest(old)
            if (!overwrite && expected != revision) fail("FILE_CONFLICT", "The file changed on disk since it was opened.")
            val next = FilePayload.digest(data)
            if (next == revision) return@entry mapOf("revision" to next, "changed" to false)
            val temp = FilePayload.stage(target.parentFile!!) { it.write(data) }
            try {
                Os.chmod(temp.path, original.st_mode and 0x1ff)
                if (retain) recordVersion(path, old, origin)
                val current = ProjectPathResolver.stat(target)
                if (current?.st_ino != original.st_ino || FilePayload.digest(FilePayload.bytes(target, limit)) != revision)
                    fail("FILE_CONFLICT", "The file changed during save. Review the current disk version.")
                FilePayload.replace(temp, target)
                changed += path
            } finally {
                temp.delete()
            }
            mapOf("revision" to next, "changed" to true)
        }
    }

    fun create(path: String, directory: Boolean, content: String = "") {
        if (content.length > FilePayload.MAX_EDIT_LIMIT) fail("FILE_TOO_LARGE", "The document exceeds the editing limit.")
        val data = FilePayload.encode(content)
        if (data.size > FilePayload.MAX_EDIT_LIMIT) fail("FILE_TOO_LARGE", "The document exceeds the editing limit.")
        FilePayload.decode(data)
        paths.entry(path, true) { target ->
            if (directory) Os.mkdir(target.path, 0x1c0)
            else {
                val temp = FilePayload.stage(target.parentFile!!) { it.write(data) }
                try { FilePayload.publish(temp, target) } finally { temp.delete() }
            }
            changed += path
        }
    }

    fun target(directory: File, name: String, choice: String): File? {
        ProjectPathResolver.name(name)
        val desired = File(directory, name)
        if (ProjectPathResolver.stat(desired) == null) return desired
        when (choice) {
            "skip" -> return null
            "replace" -> return desired
            "keepBoth" -> {
                val ext = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
                val stem = name.substring(0, ext)
                val suffix = name.substring(ext)
                for (number in 2..10000) {
                    val candidate = "${stem.take(100)} ($number)$suffix"
                    val safeName = if (candidate.toByteArray().size <= 255) candidate else "Copy $number-${UUID.randomUUID()}"
                    val target = File(directory, safeName)
                    if (ProjectPathResolver.stat(target) == null) return target
                }
            }
        }
        fail("FILE_ALREADY_EXISTS", "${desired.name} already exists. Choose Replace, Keep both, Skip, or Cancel.")
    }

    fun transfer(from: String, to: String, choice: String, move: Boolean, budget: FileBudget): String? {
        paths.validated(from, move)
        paths.validated(to, true)
        if (from == to && choice != "keepBoth") {
            if (choice == "skip") return null
            fail("FILE_ALREADY_EXISTS", "Choose a different destination or Keep both.")
        }
        if (to.startsWith("$from/") || from.startsWith("$to/"))
            fail("PATH_OUTSIDE_PROJECT", "A folder cannot replace an ancestor or be placed inside itself.")
        return paths.entry(from, move) { source -> paths.entry(to, true) destination@{ desired ->
            val dest = target(desired.parentFile!!, desired.name, choice) ?: return@destination null
            val relative = ProjectPathResolver.join(to.substringBeforeLast('/', ""), dest.name)
            paths.validated(relative, true)
            audit(from, budget, allowDependencies = false)
            if (move) {
                val existing = ProjectPathResolver.stat(dest)
                if (existing != null && choice != "replace")
                    fail("FILE_ALREADY_EXISTS", "The destination appeared during the move.")
                if (existing != null) saveReplaced(relative, dest, budget, directorySource = ProjectPathResolver.stat(source)?.let { S_ISDIR(it.st_mode) } == true)
                install(source, dest, existing != null)
                changed += from
            } else {
                val stage = File(desired.parentFile, ".nh-${UUID.randomUUID()}")
                try {
                    copyTo(from, stage, budget)
                    val existing = ProjectPathResolver.stat(dest)
                    if (existing != null) {
                        if (choice != "replace") fail("FILE_ALREADY_EXISTS", "The destination appeared during the copy.")
                        saveReplaced(relative, dest, budget, directorySource = ProjectPathResolver.stat(stage)?.let { S_ISDIR(it.st_mode) } == true)
                    }
                    install(stage, dest, existing != null)
                } finally {
                    ProjectPathResolver.deleteTree(stage)
                }
            }
            changed += relative
            relative
        } }
    }

    private fun audit(path: String, budget: FileBudget, allowDependencies: Boolean = false): Long {
        var size = 0L
        walk(path, budget, { name -> allowDependencies || name != "node_modules" }, rejectExcluded = true) { _, _, st ->
            size += if (S_ISDIR(st.st_mode)) 0 else st.st_size
        }
        return size
    }

    fun walk(path: String, budget: FileBudget, include: (String) -> Boolean, rejectExcluded: Boolean = false,
             visit: (String, File, android.system.StructStat) -> Unit) {
        fun descend(relative: String) {
            if (relative.isEmpty()) {
                paths.directory("") { root -> children(root, relative, include, rejectExcluded, ::descend) }
                return
            }
            paths.entry(relative) { file ->
                budget.entry()
                val info = ProjectPathResolver.stat(file) ?: fail("FILE_NOT_FOUND", "An entry disappeared during the operation.")
                if (S_ISDIR(info.st_mode)) {
                    visit(relative, file, info)
                    paths.directory(relative) { children(it, relative, include, rejectExcluded, ::descend) }
                } else if (ProjectPathResolver.regular(info)) visit(relative, file, info)
                else if (rejectExcluded) fail("SYMLINK_UNSUPPORTED", "The selection contains a link or special file.")
            }
        }
        descend(path)
    }

    private fun children(dir: File, parent: String, include: (String) -> Boolean, reject: Boolean, visit: (String) -> Unit) {
        java.nio.file.Files.newDirectoryStream(dir.toPath()).use { entries ->
            for (child in entries) {
                val name = child.fileName.toString()
                if (!ProjectPathResolver.protected(name) && include(name)) visit(ProjectPathResolver.join(parent, name))
                else if (reject) fail("FILE_PERMISSION_DENIED", "The selection contains protected entries.")
            }
        }
    }

    private fun copyTo(path: String, destination: File, budget: FileBudget) {
        walk(path, budget, { it != "node_modules" }, rejectExcluded = true) { relative, file, st ->
            val target = if (relative == path) destination else File(destination, relative.removePrefix("$path/"))
            if (S_ISDIR(st.st_mode)) Os.mkdir(target.path, 0x1c0)
            else {
                val temp = FilePayload.stage(target.parentFile!!) { out ->
                    ProjectPathResolver.read(file).use { FilePayload.stream(it, out, budget::bytes) }
                }
                try { FilePayload.publish(temp, target) } finally { temp.delete() }
            }
        }
    }

    fun delete(path: String, budget: FileBudget) {
        val size = audit(path, budget)
        paths.entry(path, true) { file -> toTrash(path, file, size) }
        changed += path
    }

    private fun saveReplaced(relative: String, file: File, budget: FileBudget, directorySource: Boolean = false, exclude: File? = null) {
        val info = ProjectPathResolver.stat(file) ?: return
        if (!directorySource && ProjectPathResolver.regular(info) && info.st_size <= FilePayload.MAX_EDIT_LIMIT) {
            recordVersion(relative, FilePayload.bytes(file, FilePayload.MAX_EDIT_LIMIT), "replace", exclude)
        } else {
            toTrash(relative, file, audit(relative, budget), exclude)
            changed += relative
        }
    }

    private fun install(source: File, destination: File, replace: Boolean) {
        if (replace && ProjectPathResolver.stat(destination) != null) {
            FilePayload.replace(source, destination)
        } else if (ProjectPathResolver.stat(source)?.let { S_ISDIR(it.st_mode) } == true) {
            Os.mkdir(destination.path, 0x1c0)
            try { FilePayload.replace(source, destination) }
            catch (error: Exception) { runCatching { java.nio.file.Files.deleteIfExists(destination.toPath()) }; throw error }
        } else {
            FilePayload.publish(source, destination)
        }
    }

    private fun toTrash(path: String, file: File, size: Long, exclude: File? = null) {
        val store = trash
        if (size > trashLimit) fail("FILE_TOO_LARGE", "This selection exceeds the project trash limit.")
        val info = ProjectPathResolver.stat(file) ?: fail("FILE_NOT_FOUND", "The entry no longer exists.")
        if (!S_ISDIR(info.st_mode) && !ProjectPathResolver.regular(info))
            fail("SYMLINK_UNSUPPORTED", "Links and special files cannot be moved to trash.")
        prune(store, trashLimit - size, 99, exclude)
        val row = newRecord(store, path, size, "delete")
        try { FilePayload.replace(file, File(row, "data")) }
        catch (error: Exception) { ProjectPathResolver.deleteTree(row); throw error }
    }

    private fun recordVersion(path: String, data: ByteArray, origin: String, exclude: File? = null) {
        val store = versions
        prune(store, VERSION_LIMIT - data.size, versionCount - 1, exclude)
        val row = newRecord(store, path, data.size.toLong(), origin, FilePayload.digest(data))
        try { atomicPrivate(File(row, "data"), data) }
        catch (error: Exception) { ProjectPathResolver.deleteTree(row); throw error }
    }

    private fun newRecord(store: File, path: String, size: Long, origin: String, hash: String? = null): File {
        val id = UUID.randomUUID().toString()
        val row = File(store, id)
        Os.mkdir(row.path, 0x1c0)
        try {
            atomicPrivate(File(row, "metadata"), JSONObject().put("id", id).put("relativePath", path)
                .put("size", size).put("timestamp", System.currentTimeMillis()).put("origin", origin)
                .put("hash", hash).toString().toByteArray())
            return row
        } catch (error: Exception) {
            ProjectPathResolver.deleteTree(row)
            throw error
        }
    }

    private fun records(store: File): List<Pair<File, JSONObject>> = store.listFiles().orEmpty().mapNotNull { row ->
        if (ProjectPathResolver.stat(row)?.let { S_ISDIR(it.st_mode) } != true) return@mapNotNull null
        if (ProjectPathResolver.stat(File(row, "data")) == null) return@mapNotNull null
        runCatching { row to JSONObject(FilePayload.decode(FilePayload.bytes(File(row, "metadata"), 16384))) }.getOrNull()
    }.sortedByDescending { it.second.getLong("timestamp") }

    private fun prune(store: File, bytes: Long, count: Int, exclude: File? = null) {
        var total = 0L
        var retained = 0
        records(store).forEach { (row, meta) ->
            if (row == exclude) return@forEach
            val size = meta.getLong("size")
            if (retained >= count || total + size > bytes) ProjectPathResolver.deleteTree(row)
            else { total += size; retained++ }
        }
    }

    fun recoveryList(version: Boolean, path: String?): List<Map<String, Any?>> {
        path?.let { paths.validated(it, false) }
        return records(if (version) versions else trash).map { it.second }
            .filter { path == null || it.getString("relativePath") == path }
            .map { it.toMap() }
    }

    private fun record(version: Boolean, id: String): Pair<File, JSONObject> =
        records(if (version) versions else trash).firstOrNull { it.second.getString("id") == id }
            ?: fail("FILE_NOT_FOUND", "The recovery record is no longer available.")

    fun recoveryRead(id: String): String = FilePayload.decode(FilePayload.bytes(File(record(true, id).first, "data"), FilePayload.MAX_EDIT_LIMIT))

    fun recoveryDelete(version: Boolean, id: String, confirmed: Boolean) {
        if (!confirmed) fail("FILE_PERMISSION_DENIED", "Confirm permanent removal.")
        ProjectPathResolver.deleteTree(record(version, id).first)
    }

    fun restore(version: Boolean, id: String, choice: String, budget: FileBudget): String? {
        val (row, meta) = record(version, id)
        val path = meta.getString("relativePath")
        return paths.entry(path, true) { desired ->
            val target = target(desired.parentFile!!, desired.name, choice) ?: return@entry null
            val relative = ProjectPathResolver.join(path.substringBeforeLast('/', ""), target.name)
            paths.validated(relative, true)
            val data = File(row, "data")
            val exists = ProjectPathResolver.stat(target) != null
            if (exists) {
                if (choice != "replace") fail("FILE_ALREADY_EXISTS", "The destination appeared during restore.")
                saveReplaced(relative, target, budget, directorySource = ProjectPathResolver.stat(data)?.let { S_ISDIR(it.st_mode) } == true, exclude = row)
            }
            if (version) {
                val temp = FilePayload.stage(target.parentFile!!) { out -> ProjectPathResolver.read(data).use { FilePayload.stream(it, out, budget::bytes) } }
                try { install(temp, target, exists) } finally { temp.delete() }
            } else {
                install(data, target, exists)
                ProjectPathResolver.deleteTree(row)
            }
            changed += relative
            relative
        }
    }

    fun writeImported(directory: String, name: String, choice: String, budget: FileBudget, input: File): String? =
        paths.directory(directory, true) { dir ->
            val path = ProjectPathResolver.join(directory, name)
            paths.validated(path, true)
            val target = target(dir, name, choice) ?: return@directory null
            val relative = ProjectPathResolver.join(directory, target.name)
            val stage = File(dir, ".nh-${UUID.randomUUID()}")
            try {
                copyStaged(input, stage, budget)
                if (ProjectPathResolver.stat(target) != null) {
                    if (choice != "replace") fail("FILE_ALREADY_EXISTS", "The destination appeared during import.")
                    saveReplaced(relative, target, budget, directorySource = input.isDirectory)
                    install(stage, target, true)
                } else install(stage, target, false)
                changed += relative
                relative
            } finally { ProjectPathResolver.deleteTree(stage) }
        }

    private fun copyStaged(input: File, output: File, budget: FileBudget) {
        budget.entry()
        if (input.isDirectory) {
            Os.mkdir(output.path, 0x1c0)
            input.listFiles().orEmpty().forEach { copyStaged(it, File(output, it.name), budget) }
        } else {
            val temp = FilePayload.stage(output.parentFile!!) { out -> ProjectPathResolver.read(input).use { FilePayload.stream(it, out, budget::bytes) } }
            try { FilePayload.publish(temp, output) } finally { temp.delete() }
        }
    }

    companion object {
        private const val VERSION_LIMIT = 32L * 1024 * 1024

        fun atomicPrivate(file: File, data: ByteArray) {
            val temp = FilePayload.stage(file.parentFile!!) { it.write(data) }
            try { FilePayload.replace(temp, file) } finally { temp.delete() }
        }
    }
}

internal class FileBudget(private val cancelled: () -> Boolean = { false }, private val progress: (Long, Int) -> Unit = { _, _ -> },
                          private val byteLimit: Long = 512L * 1024 * 1024, seconds: Long = 120) {
    private var bytes = 0L
    private var entries = 0
    private var last = 0L
    private val deadline = android.os.SystemClock.elapsedRealtime() + seconds * 1000
    fun bytes(count: Int) { bytes += count; check() }
    fun entry() { entries++; check() }
    fun check() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (cancelled()) fail("FILE_CANCELLED", "Operation cancelled. Completed items were kept.")
        if (now > deadline || bytes > byteLimit || entries > 90000)
            fail("FILE_TOO_LARGE", "The operation reached its time, entry, or data limit.")
        if (now - last >= 250) { last = now; progress(bytes, entries) }
    }
}
