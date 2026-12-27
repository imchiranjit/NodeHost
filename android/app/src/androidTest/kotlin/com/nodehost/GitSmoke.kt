package com.nodehost

import android.content.Context
import android.os.SystemClock
import com.nodehost.git.GitFailure
import com.nodehost.git.GitCredentials
import com.nodehost.git.GitExecutor
import com.nodehost.git.GitJobControl
import com.nodehost.git.GitRuntime
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal class GitSmoke(private val context: Context, private val manager: Manager, private val project: String) {
    private val root = File(context.filesDir, "nodehost/projects/$project/source").canonicalFile
    private val proof = mutableListOf<String>()

    fun run(network: Boolean, cancelUrl: String? = null): String {
        check(map(query("runtimeInfo"))["available"] == true)
        val old = root.resolve("server.js").readBytes()
        val author = mapOf("name" to "NodeHost Git Fixture", "email" to "fixture@example.invalid")
        check(status()["initialized"] == false)
        runJob("init", author + ("branch" to "main"))
        val unusual = "CJK 中 space\ttab\nline.txt"
        root.resolve(unusual).writeText("one\n")
        root.resolve(".env.synthetic").writeText("SYNTHETIC=fixture\n")
        val before = status()
        check(rows(before["changes"]).any { it["path"] == unusual })
        runJob("stage", mapOf("all" to true, "token" to before["token"]))
        check(rows(status()["changes"]).single { it["path"] == unusual }["index"] == "A")
        check(rows(status()["changes"]).single { it["path"] == ".env.synthetic" }["kind"] == "untracked")
        runJob("unstage", mapOf("paths" to listOf(unusual), "token" to status()["token"]))
        check(rows(status()["changes"]).single { it["path"] == unusual }["kind"] == "untracked")
        runJob("stage", mapOf("all" to true, "token" to status()["token"]))
        val staged = map(query("diff", mapOf("mode" to "staged", "path" to unusual)))
        check("+one" in staged["text"].toString())
        runJob("commit", mapOf("message" to "Initial fixture", "confirmed" to true, "token" to status()["token"]))
        root.resolve(".env.synthetic").delete()
        val initial = status()["head"]
        check(rows(map(query("history"))["commits"]).first()["author"] == author["name"])
        check(rows(map(query("commitDetails", mapOf("revision" to initial)))["changes"]).any { it["path"] == unusual })
        check(map(query("fileRevision", mapOf("revision" to initial, "path" to unusual)))["text"] == "one\n")
        proof += "init/status/Unicode/stage/unstage/commit/diff/history"

        runJob("branches.create", mapOf("branch" to "feature"))
        switch("feature")
        root.resolve(unusual).writeText("incoming\n")
        val dirty = status()
        val rejected = runJob("branches.switch", mapOf("branch" to "main", "confirmed" to true, "token" to dirty["token"]), "FAILED")
        check(rejected["errorCode"] == "GIT_WORKTREE_DIRTY")
        commitFile(unusual, "Incoming change")
        val settings = task { manager.list().single { it["id"] == project } }
        val draftKey = "server.js"
        val doc = files("files.readText", mapOf("relativePath" to draftKey))
        files("editor.draft.write", mapOf("relativePath" to draftKey, "content" to "// draft must survive\n",
            "expectedRevision" to map(doc)["revision"]))
        switch("main")
        check(map(files("editor.draft.read", mapOf("relativePath" to draftKey)))["content"] == "// draft must survive\n")
        root.resolve(unusual).writeText("current\n")
        commitFile(unusual, "Current change")
        val merge = map(query("merge.preview", mapOf("branch" to "feature")))
        check(merge["fastForward"] == false)
        runJob("merge", mapOf("branch" to "feature", "target" to merge["target"],
            "token" to merge["token"], "confirmed" to true), "CONFLICT")
        val conflict = map(query("conflict.read", mapOf("path" to unusual)))
        check(map(conflict["current"])["text"] == "current\n")
        check(map(conflict["incoming"])["text"] == "incoming\n")
        runJob("conflict.resolve", mapOf("path" to unusual, "resolution" to "incoming",
            "confirmed" to true, "token" to status()["token"]))
        runJob("mergeContinue", mapOf("message" to "Resolve fixture merge", "confirmed" to true, "token" to status()["token"]))
        check(root.resolve(unusual).readText() == "incoming\n")
        check(map(query("mergeStatus"))["merging"] == false)
        check(root.resolve("server.js").readBytes().contentEquals(old))
        proof += "branch/dirty refusal/draft/conflict/resolve/merge"

        root.resolve(unusual).writeText("stashed\n")
        check("-incoming" in map(query("diff", mapOf("path" to unusual)))["text"].toString())
        runJob("stash.create", mapOf("message" to "Fixture stash", "confirmed" to true, "token" to status()["token"]))
        val stash = rows(query("stash.list")).single()
        check(root.resolve(unusual).readText() == "incoming\n")
        runJob("stash.pop", mapOf("index" to stash["index"], "hash" to stash["hash"],
            "confirmed" to true, "token" to status()["token"]))
        check(root.resolve(unusual).readText() == "stashed\n")
        commitFile(unusual, "Restore stash fixture")
        proof += "stash/pop"

        task { manager.start(project) }
        await { task { manager.list().single { it["id"] == project }["state"] } == "RUNNING" }
        val refused = runCatching { query("branches.switch", mapOf("branch" to "feature",
            "confirmed" to true, "token" to status()["token"])) }.exceptionOrNull()
        check(refused is GitFailure && refused.code == "GIT_SERVER_RUNNING")
        runJob("branches.switch", mapOf("branch" to "feature", "confirmed" to true,
            "token" to status()["token"], "stopServer" to true))
        check(task { manager.list().single { it["id"] == project }["state"] } == "STOPPED")
        check(task { manager.list().single { it["id"] == project }["port"] } == settings["port"])
        proof += "server stop consent"
        deployment()
        if (cancelUrl != null) cancellation(cancelUrl)

        val token = "synthetic_fixture_credential_v08"
        val scope = "https://github.com/disposable/nodehost-test.git"
        val credential = map(query("credentials.configure", mapOf("url" to scope, "username" to "fixture", "token" to token)))
        try {
            val ref = credential["credentialRef"] as String
            val store = Store.open(context)
            try {
                val row = requireNotNull(store.git().credential(ref))
                check(row.ciphertext.toString(Charsets.UTF_8) != token && row.iv.size >= 12)
                val provider = GitCredentials(store.git())
                check(provider.header(scope, ref).keys.single() == "http.$scope.extraHeader")
                val denied = runCatching { provider.header("https://example.invalid/other.git", ref) }.exceptionOrNull()
                check(denied is GitFailure && denied.code == "GIT_AUTH_REQUIRED")
            } finally { store.close() }
            check(rows(query("credentials.list", mapOf("url" to scope))).single()["token"] == "••••••••")
            check(rows(query("credentials.list", mapOf("url" to "https://example.invalid/other.git"))).isEmpty())
            proof += "encrypted/scoped credential"
        } finally {
            query("credentials.remove", mapOf("credentialRef" to credential["credentialRef"], "confirmed" to true))
        }
        val invalid = runCatching { query("clone", mapOf("url" to "ssh://example.invalid/repo")) }.exceptionOrNull()
        check(invalid is GitFailure && invalid.code == "GIT_UNSUPPORTED_PROTOCOL")
        if (network) {
            val shallow = runJob("clone", mapOf("url" to "https://github.com/expressjs/express.git", "depth" to 1))
            val inspection = map(shallow["result"])
            check(rows(query("clone.pending", projectId = null)).any { it["inspectionId"] == inspection["inspectionId"] })
            val import = query("clone.commit", mapOf("inspectionId" to inspection["inspectionId"],
                "config" to mapOf("name" to "Disposable GitHub Express test", "port" to 19503,
                    "entryPath" to "index.js", "host" to "127.0.0.1")), null) as String
            try {
                val imported = File(context.filesDir, "nodehost/projects/$import/source")
                check(imported.resolve(".git/shallow").isFile)
                check(rows(query("clone.pending", projectId = null)).none { it["inspectionId"] == inspection["inspectionId"] })
                check(map(query("status", emptyMap(), import))["dirty"] == false)
                runJob("fetch", mapOf("remote" to "origin"), "COMPLETED", import)
                proof += "managed clone/import/fetch"
            } finally { task { manager.remove(import) } }
        }
        if (network) {
            val result = map(query("github.repositories.search", mapOf("query" to "repo:expressjs/express")))
            check(rows(result["items"]).any { it["fullName"] == "expressjs/express" })
            proof += "anonymous GitHub API"
        }
        val started = SystemClock.elapsedRealtime()
        check(status()["initialized"] == true)
        proof += "status ${SystemClock.elapsedRealtime() - started} ms"
        return proof.joinToString(" | ")
    }

    fun cancelClone(url: String): String {
        val session = map(query("clone", mapOf("url" to url, "depth" to 1), projectId = null))
        val id = session["jobId"] as String
        val stage = File(context.filesDir.canonicalFile, "nodehost/git-staging/$id")
        await { stage.resolve("source/.git").isDirectory }
        query("jobs.cancel", mapOf("jobId" to id), projectId = null)
        await { map(query("jobs.status", mapOf("jobId" to id), projectId = null))["state"] == "CANCELLED" }
        check(!stage.exists())
        check(rows(query("clone.pending", projectId = null)).none { it["inspectionId"] == id })
        return "partial clone cancelled and deleted before registration"
    }

    fun prepareUi() {
        runJob("init", mapOf("branch" to "main", "name" to "NodeHost UI Fixture", "email" to "fixture@example.invalid"))
        runJob("stage", mapOf("all" to true, "token" to status()["token"]))
        runJob("commit", mapOf("message" to "Initial fixture", "confirmed" to true, "token" to status()["token"]))
        root.resolve("server.js").appendText("\n// Staged Git fixture\n")
        runJob("stage", mapOf("paths" to listOf("server.js"), "token" to status()["token"]))
        root.resolve("server.js").appendText("\n// Additional saved Git fixture\n")
        root.resolve("client 中.txt").writeText("untracked file\n")
    }

    private fun deployment() {
        val executor = GitExecutor(GitRuntime(context), manager.runtimeManager.launcher,
            File(context.cacheDir.canonicalFile, "git-deploy-fixture"))
        fun native(vararg args: String) =
            executor.run(root, args.toList(), GitJobControl()).require().text().trim()
        runJob("remotes.add", mapOf("remote" to "origin", "url" to "https://example.invalid/nodehost-fixture.git"))
        runJob("branches.create", mapOf("branch" to "deploy-next"))
        switch("deploy-next")
        root.resolve("server.js").appendText("\n// Approved update fixture\n")
        commitFile("server.js", "Harmless server update")
        val healthy = status()["head"] as String
        native("update-ref", "refs/remotes/origin/main", healthy)
        switch("feature")
        runJob("branches.upstream", mapOf("branch" to "feature", "remote" to "origin", "upstreamBranch" to "main"))

        fun deploy(expected: String): Map<*, *> {
            val preview = map(query("deploy.preview"))
            return runJob("deploy.execute", mapOf("remote" to preview["remote"], "branch" to preview["branch"],
                "token" to preview["token"], "approvedTarget" to preview["to"], "confirmed" to true,
                "stopServer" to true, "restartAfterSuccess" to true), expected)
        }

        val success = deploy("COMPLETED")
        check(success["head"] == healthy)
        check(task { manager.list().single { it["id"] == project }["state"] } == "RUNNING")
        task { manager.stop(project) }
        await { task { manager.list().single { it["id"] == project }["state"] } == "STOPPED" }

        switch("deploy-next")
        val manifest = root.resolve("package.json")
        val current = JSONObject(manifest.readText())
        current.put("dependencies", JSONObject().put("synthetic-missing-fixture", "1.0.0"))
        manifest.writeText(current.toString())
        commitFile("package.json", "Change dependency manifest")
        check(root.resolve("server.js").delete())
        commitFile("server.js", "Remove configured entrypoint")
        val invalid = status()["head"] as String
        native("update-ref", "refs/remotes/origin/main", invalid)
        switch("feature")
        val failure = deploy("FAILED")
        check(failure["errorCode"] == "DEPLOYMENT_VALIDATION_FAILED" && failure["head"] == invalid)
        check(task { manager.list().single { it["id"] == project }["state"] } == "STOPPED")
        val store = Store.open(context)
        try {
            check(store.dependencies().get(project)?.status == "STALE")
        } finally { store.close() }
        proof += "pinned deployment/readiness/failure/manifest invalidation"
    }

    private fun cancellation(url: String) {
        runJob("remotes.add", mapOf("remote" to "held-tls", "url" to url))
        val started = map(query("fetch", mapOf("remote" to "held-tls")))["jobId"]
        var pid: Int? = null
        await {
            pid = task { manager.git.targets().firstOrNull { it.owned.operationId == started }
                ?.owned?.identity?.child?.pid }
            pid != null
        }
        query("jobs.cancel", mapOf("jobId" to started))
        await { map(query("jobs.status", mapOf("jobId" to started)))["state"] == "CANCELLED" }
        check(task { manager.git.targets().none { it.owned.operationId == started } })
        check(!File("/proc/$pid").exists())
        proof += "cancelled in-flight TLS / observed native process cleanup"
    }

    private fun status() = map(query("status"))

    private fun switch(branch: String) {
        runJob("branches.switch", mapOf("branch" to branch, "confirmed" to true, "token" to status()["token"]))
        check(status()["branch"] == branch)
    }

    private fun commitFile(path: String, message: String) {
        runJob("stage", mapOf("paths" to listOf(path), "token" to status()["token"]))
        runJob("commit", mapOf("message" to message, "confirmed" to true, "token" to status()["token"]))
    }

    private fun runJob(method: String, values: Map<String, Any?> = emptyMap(), state: String = "COMPLETED",
                       projectId: String? = project): Map<*, *> {
        val id = map(query(method, values, projectId))["jobId"]
        var job = emptyMap<Any, Any?>()
        await {
            @Suppress("UNCHECKED_CAST")
            job = map(query("jobs.status", mapOf("jobId" to id), projectId)) as Map<Any, Any?>
            job["completedAt"] != null
        }
        check(job["state"] == state) { "$method expected $state, received $job" }
        return job
    }

    private fun files(method: String, args: Map<String, Any?>): Any? {
        val result = CompletableFuture<Result<Any?>>()
        manager.work.execute { runCatching { manager.fileCommand(method, project, args, result::complete) }
            .exceptionOrNull()?.let { result.complete(Result.failure(it)) } }
        return result.get(8, TimeUnit.SECONDS).getOrThrow()
    }

    private fun query(method: String, args: Map<String, Any?> = emptyMap(), projectId: String? = project): Any? {
        val result = CompletableFuture<Result<Any?>>()
        manager.work.execute {
            runCatching { manager.gitCommand(method, args + ("projectId" to projectId), result::complete) }
                .exceptionOrNull()?.let { result.complete(Result.failure(it)) }
        }
        return result.get(30, TimeUnit.SECONDS).getOrThrow()
    }

    private fun <T> task(block: () -> T): T = manager.work.submit<T>(block).get(10, TimeUnit.SECONDS)

    private fun await(predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 110_000
        do {
            if (predicate()) return
            Thread.sleep(100)
        } while (SystemClock.elapsedRealtime() < end)
        error("Timed out waiting for Git fixture")
    }

    private fun map(value: Any?) = value as Map<*, *>
    private fun rows(value: Any?) = (value as List<*>).map(::map)
}
