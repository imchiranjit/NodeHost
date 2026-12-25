package com.nodehost

import android.app.Instrumentation
import com.nodehost.files.*
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

internal class FileSmoke(private val instrumentation: Instrumentation, private val manager: Manager, private val project: String) {
    private val context = instrumentation.targetContext

    fun run() {
        val staging = Files.createTempDirectory(context.cacheDir.canonicalFile.toPath(), "file-smoke-").toFile()
        val root = File(staging, "source").apply { mkdir() }
        val files = ProjectFiles(root, staging)
        val outside = File(staging, "private.txt").apply { writeText("outside") }
        val budget = FileBudget()
        try {
            fails("PATH_OUTSIDE_PROJECT") { files.create("../private.txt", false) }
            fails("PATH_OUTSIDE_PROJECT") { files.readText(outside.absolutePath, 65536) }
            fails("INVALID_FILENAME") { files.create("a\\..\\private.txt", false) }
            fails("FILE_PERMISSION_DENIED") { files.create("node_modules/package.json", false) }
            fails("FILE_PERMISSION_DENIED") { files.create(".nodehost/private.txt", false) }
            Files.createSymbolicLink(File(root, "escape").toPath(), staging.toPath())
            Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())
            Files.createSymbolicLink(File(root, "linked.txt").toPath(), outside.toPath())
            val hardLink = try {
                Files.createLink(File(root, "hard.txt").toPath(), outside.toPath())
                true
            } catch (_: java.nio.file.AccessDeniedException) { false }
            fails("SYMLINK_UNSUPPORTED") { files.readText("escape/private.txt", 65536) }
            fails("SYMLINK_UNSUPPORTED") { files.readText("loop/loop/private.txt", 65536) }
            fails("SYMLINK_UNSUPPORTED") { files.readText("linked.txt", 65536) }
            if (hardLink) fails("SYMLINK_UNSUPPORTED") { files.readText("hard.txt", 65536) }
            fails("SYMLINK_UNSUPPORTED") { files.delete("escape", budget) }
            fails("SYMLINK_UNSUPPORTED") { files.create("escape/written", false) }
            check(outside.readText() == "outside" && !File(staging, "written").exists())
            files.create("nested", true)
            files.create("nested/文.txt", false, "Hello 🌱\r\nGrüße\r\n")
            val document = files.readText("nested/文.txt", 65536)
            check(document["content"] == "Hello 🌱\r\nGrüße\r\n")
            val revision = document["revision"] as String
            File(root, "nested/文.txt").writeText("External change")
            fails("FILE_CONFLICT") { files.save("nested/文.txt", "stale", revision, false, 65536, true) }
            check(File(root, "nested/文.txt").readText() == "External change")
            files.save("nested/文.txt", "committed 🌱", files.revision("nested/文.txt", 65536), false, 65536, true)
            val version = files.recoveryList(true, "nested/文.txt").single()["id"] as String
            check(files.recoveryRead(version) == "External change")
            files.restore(true, version, "replace", budget)
            check(File(root, "nested/文.txt").readText() == "External change")
            val copy = files.transfer("nested/文.txt", "nested/文.txt", "keepBoth", false, budget)!!
            check(copy != "nested/文.txt" && File(root, copy).readText() == "External change")
            check(files.transfer(copy, "nested/文.txt", "skip", true, budget) == null)
            fails("PATH_OUTSIDE_PROJECT") { files.transfer("nested", "nested/child", "cancel", true, budget) }
            files.transfer(copy, "moved.txt", "cancel", true, budget)
            check(!File(root, copy).exists())
            files.delete("moved.txt", budget)
            val trash = files.recoveryList(false, null).single()["id"] as String
            check(!File(root, "moved.txt").exists())
            files.restore(false, trash, "cancel", budget)
            check(File(root, "moved.txt").readText() == "External change")
            File(root, "binary.bin").writeBytes(byteArrayOf(0, 1, 2))
            fails("FILE_BINARY") { files.readText("binary.bin", 65536) }
            fails("FILE_BINARY") { files.save("binary.bin", "replacement", null, true, 65536, true) }
            File(root, "bad-encoding.txt").writeBytes(byteArrayOf(0xc3.toByte(), 0x28))
            fails("FILE_ENCODING_UNSUPPORTED") { files.readText("bad-encoding.txt", 65536) }
            File(root, "large.txt").writeText("x".repeat(65537))
            fails("FILE_TOO_LARGE") { files.readText("large.txt", 65536) }
            files.create(".env", false, "FIXTURE=synthetic")
            File(root, ".git").mkdir()
            File(root, ".git/config").writeText("fixture")
            val exchange = FileExchange(context, files)
            val output = ByteArrayOutputStream()
            exchange.export(listOf(""), true, false, null, budget, output)
            val exported = ZipInputStream(output.toByteArray().inputStream()).use { zip ->
                generateSequence { zip.nextEntry?.name }.toList()
            }
            check("nested/文.txt" in exported && exported.none { it.startsWith(".env") || it.startsWith(".git") || it.contains("escape") })
            val archive = File(staging, "malicious.zip")
            ZipArchiveOutputStream(archive).use { zip ->
                val entry = ZipArchiveEntry("../private.txt")
                zip.putArchiveEntry(entry); zip.write("bad".toByteArray()); zip.closeArchiveEntry()
            }
            val extracted = File(staging, "extracted").apply { mkdir() }
            fails("PATH_OUTSIDE_PROJECT") { exchange.unzip(archive, extracted, budget) }
            ZipArchiveOutputStream(archive).use { zip ->
                val entry = ZipArchiveEntry("link").apply { unixMode = 0xa1ff }
                zip.putArchiveEntry(entry); zip.write("../private.txt".toByteArray()); zip.closeArchiveEntry()
            }
            fails("SYMLINK_UNSUPPORTED") { exchange.unzip(archive, extracted, budget) }
            ZipArchiveOutputStream(archive).use { zip ->
                repeat(2) {
                    zip.putArchiveEntry(ZipArchiveEntry("same.txt")); zip.write("example".toByteArray()); zip.closeArchiveEntry()
                }
            }
            fails("FILE_ALREADY_EXISTS") { exchange.unzip(archive, extracted, budget) }
            check(outside.readText() == "outside")
            val drafts = EditorFiles(files)
            drafts.draftWrite("nested/文.txt", "unsaved", revision)
            check(EditorFiles(ProjectFiles(root, staging)).draftRead("nested/文.txt")?.get("content") == "unsaved")
            drafts.sessionSave(mapOf("tabs" to listOf(mapOf("path" to "nested/文.txt", "line" to 1))))
            check((drafts.session()["tabs"] as List<*>).size == 1)
            drafts.draftDelete("nested/文.txt")
            check(drafts.draftRead("nested/文.txt") == null)
            files.create("find.txt", false, "zero\nword at line 2\nword at line 3")
            val search = FileSearch(files)
            val matches = search.scan(mapOf("query" to "word", "extensions" to "txt"), budget, false)["results"] as List<*>
            check(matches.map { (it as Map<*, *>)["line"] } == listOf(2, 3)) { matches.toString() }
            val benchmark = File(root, "benchmark").apply { mkdir() }
            repeat(1200) { File(benchmark, "fixture-$it.txt").writeText("small fixture $it\n") }
            File(benchmark, "large.js").writeText("// synthetic function body\n".repeat(9500))
            val start = android.os.SystemClock.elapsedRealtime()
            val page = files.list("benchmark", mapOf("limit" to 100))
            val listing = android.os.SystemClock.elapsedRealtime() - start
            check(page["hasMore"] == true && (page["entries"] as List<*>).size == 100)
            val searchStarted = android.os.SystemClock.elapsedRealtime()
            val found = search.scan(mapOf("query" to "synthetic function", "extensions" to "js"), FileBudget(), false)
            val searching = android.os.SystemClock.elapsedRealtime() - searchStarted
            check(found["truncated"] == true)
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putString("file_timings", "1,201-entry directory first page: ${listing}ms; 250KiB text search with 500-result cap: ${searching}ms")
            })
        } finally {
            ProjectPathResolver.deleteTree(staging)
        }
        managerFlow()
    }

    private fun managerFlow() {
        val pkg = call("files.readText", "package.json") as Map<*, *>
        val modified = """{"name":"file-smoke","dependencies":{"example-package":"1.0.0"}}"""
        call("files.writeText", "package.json", mapOf("expectedRevision" to pkg["revision"], "content" to modified))
        check(manager.work.submit<String> { manager.dependency(project).status }.get(10, TimeUnit.SECONDS) in setOf("STALE", "NEEDS_INSTALL"))
        val changed = call("files.readText", "package.json") as Map<*, *>
        call("files.writeText", "package.json", mapOf("expectedRevision" to changed["revision"], "content" to pkg["content"]))
        check((call("editor.validate", "server.js", mapOf("content" to "const a = ;")) as Map<*, *>)["ok"] == false)
        check((call("editor.validate", "server.js", mapOf("content" to "throw new Error('must not execute');")) as Map<*, *>)["ok"] == true)
        check((call("editor.validate", "sample.json", mapOf("content" to """{"a":}""")) as Map<*, *>)["ok"] == false)
        check((call("editor.validate", "sample.json", mapOf("content" to """{"a":1}""")) as Map<*, *>)["ok"] == true)
        val formatted = call("editor.format", "sample.json", mapOf("content" to """{"n":123456789012345678901234567890,"items":[1,2]}""")) as String
        check("123456789012345678901234567890" in formatted && "\n  " in formatted)
        manager.work.submit { manager.start(project) }.get(15, TimeUnit.SECONDS)
        val first = awaitRunning()
        call("files.settings", "", mapOf("restartMode" to "ON_SAVE"))
        val server = call("files.readText", "server.js") as Map<*, *>
        val result = call("files.writeText", "server.js", mapOf("expectedRevision" to server["revision"],
            "content" to (server["content"] as String) + "\n// file smoke\n")) as Map<*, *>
        call("files.writeText", "server.js", mapOf("expectedRevision" to result["revision"],
            "content" to (server["content"] as String) + "\n// debounced file smoke\n"))
        val next = awaitRunning(first)
        Thread.sleep(2000)
        check(generation() == next && next != first)
        call("files.watch.start", "")
        Thread.sleep(2200)
        call("files.create", "watch-fixture.js", mapOf("content" to "// watched"))
        val watched = awaitRunning(next)
        Thread.sleep(1800)
        check(generation() == watched && watched != next)
        call("files.watch.stop", "")
    }

    private fun generation(): Long? = manager.work.submit<Long?> {
        manager.list().first { it["id"] == project }.takeIf { it["state"] == "RUNNING" }?.get("generation") as Long?
    }.get(10, TimeUnit.SECONDS)

    private fun awaitRunning(previous: Long? = null): Long {
        val deadline = android.os.SystemClock.elapsedRealtime() + 24000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val current = generation()
            if (current != null && current != previous) return current
            Thread.sleep(200)
        }
        error("Server did not reach a new RUNNING generation; previous=$previous")
    }

    private fun call(method: String, path: String, args: Map<String, Any?> = emptyMap()): Any? {
        val result = CompletableFuture<Any?>()
        manager.work.execute {
            try {
                manager.fileCommand(method, project, args + ("relativePath" to path)) { value ->
                    value.fold(result::complete, result::completeExceptionally)
                }
            } catch (error: Exception) {
                result.completeExceptionally(error)
            }
        }
        return result.get(20, TimeUnit.SECONDS)
    }

    private fun fails(code: String, action: () -> Unit) {
        val error = runCatching(action).exceptionOrNull()
        check(error is FileFailure && error.code == code) { "Expected $code, got $error" }
    }
}
