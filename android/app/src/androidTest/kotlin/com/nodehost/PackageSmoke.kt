package com.nodehost

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import com.nodehost.packages.*
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal class PackageSmoke(private val runner: Instrumentation, private val manager: Manager, private val id: String) {
    private val folder = File(runner.targetContext.filesDir, "nodehost/projects/$id").canonicalFile
    private val root = File(folder, "source")
    private val manifest = File(root, "package.json")
    private val lock = File(root, "package-lock.json")

    @Suppress("UNCHECKED_CAST")
    private fun data(value: Any?) = value as Map<String, Any?>

    private fun call(method: String, args: Map<String, Any?> = emptyMap()): Any? {
        val future = CompletableFuture<Any?>()
        manager.work.execute {
            try {
                manager.packageCommand(method, id, args) { result ->
                    result.fold(future::complete, future::completeExceptionally)
                }
            } catch (error: Throwable) {
                future.completeExceptionally(error)
            }
        }
        return future.get(80, TimeUnit.SECONDS)
    }

    private fun file(method: String, args: Map<String, Any?>): Any? {
        val future = CompletableFuture<Any?>()
        manager.work.execute {
            try {
                manager.fileCommand(method, id, args) { result ->
                    result.fold(future::complete, future::completeExceptionally)
                }
            } catch (error: Throwable) {
                future.completeExceptionally(error)
            }
        }
        return future.get(15, TimeUnit.SECONDS)
    }

    private fun start(method: String, args: Map<String, Any?> = emptyMap()) =
        data(call(method, args)).getValue("jobId") as String

    private fun wait(job: String, expected: String, errorCode: String? = null): Map<String, Any?> {
        repeat(400) {
            val row = data(call("job.status", mapOf("jobId" to job)))
            if (row["state"] in setOf("COMPLETED", "CANCELLED", "FAILED")) {
                check(row["state"] == expected && (errorCode == null || errorCode == row["errorCode"])) {
                    "Expected $expected $errorCode but got ${call("historyDetails", mapOf("jobId" to job))}"
                }
                return row
            }
            SystemClock.sleep(150)
        }
        error("Package operation timed out")
    }

    private fun args(
        name: String, version: String? = null, category: String = "PRODUCTION", save: String = "EXACT",
        extra: Map<String, Any?> = emptyMap(),
    ): Map<String, Any?> = mapOf("packages" to listOf(mapOf("name" to name, "version" to version,
        "dependencyType" to category, "saveStrategy" to save))) + extra

    fun run() {
        localContracts()
        val original = manifest.readText()
        try {
            discoveryAndCredentials()
            onlineAndOffline()
            lifecycleAndLiveCancellation()
            serverAndDraft()
            signal("package_manager_smoke_complete")
        } finally {
            runCatching {
                (call("job.active") as List<*>).forEach { job ->
                    val jobId = data(job)["jobId"] as String
                    call("job.cancel", mapOf("jobId" to jobId))
                    runCatching { wait(jobId, "CANCELLED") }
                }
            }
            manager.work.submit { manager.stop(id) }.get(10, TimeUnit.SECONDS)
            manifest.writeText(original)
        }
    }

    private fun localContracts() {
        check(PackageSpec.name("@types/node") == "@types/node")
        for (bad in listOf("../foo", "--global", "@a/b/c", "file:x", "foo@2")) {
            check(runCatching { PackageSpec.name(bad) }.exceptionOrNull() is PackageFailure)
        }
        for (bad in listOf("http://example.com/", "https://a:b@example.com", "https://example.com/a/../b",
            "https://example.com/a?token=123", "https://example.com/a#x")) {
            check(runCatching { RegistryUrl.parse(bad) }.exceptionOrNull() is PackageFailure)
        }
        check(RegistryUrl.parse("https://EXAMPLE.com:443/path").url == "https://example.com/path/")
        val request = OperationRequest.parse(PackageAction.INSTALL, args("@types/node", "^24.0.0", "DEVELOPMENT", "TILDE"))
        check(request.arguments() == listOf("install", "--save-dev", "--save-prefix=~", "--", "@types/node@^24.0.0"))
        check(!request.scripts && !request.stop && !request.restart)
        check(NpmCommandExecutor.redact("Authorization: Bearer synthetic-marker", listOf("synthetic-marker")) ==
            "Authorization: Bearer [REDACTED]")
        val vulnerable = NpmResult(1, """{"vulnerabilities":{"fixture":{"severity":"high","range":"<2","isDirect":false}},"metadata":{"vulnerabilities":{"high":1,"total":1}}}""", "", false)
        check(PackageInspection.audit(vulnerable)["status"] == "VULNERABLE")
        check(PackageInspection.audit(NpmResult(1, """{"error":{"code":"E404"}}""", "", false))["status"] == "UNAVAILABLE")
        check(PackageInspection.audit(NpmResult(0, """{"vulnerabilities":{},"metadata":{"vulnerabilities":{"total":0}}}""", "", false))["status"] == "CLEAR")
        val installed = data(call("listInstalled"))
        check(installed["directCount"] == 0 && installed["nodeModulesPresent"] == false)
        File(root, ".npmrc").writeText("strict-ssl=false\nignore-scripts=false\n")
        check(data(call("registry.list"))["importedConfig"] == "BLOCKED")
        val blocked = start("installAll")
        wait(blocked, "FAILED", "REGISTRY_CONFIG_INVALID")
        File(root, ".npmrc").delete()
        val original = manifest.readText()
        manifest.writeText("{ invalid")
        check(runCatching { call("listInstalled") }.exceptionOrNull()?.cause is PackageFailure)
        manifest.writeText(JSONObject(original).put("workspaces", org.json.JSONArray(listOf("packages/*"))).toString())
        check(data(call("listInstalled"))["workspaces"] == true)
        wait(start("installAll"), "FAILED", "PACKAGE_WORKSPACE_UNSUPPORTED")
        manifest.writeText(original)
        signal("package_policy_validation_workspace_and_audit_contracts")
    }

    private fun discoveryAndCredentials() {
        val search = data(call("search", mapOf("query" to "express", "offset" to 0)))
        check((search["items"] as List<*>).any { data(it)["name"] == "express" })
        val metadata = data(call("metadata", mapOf("name" to "@types/node", "version" to "24.0.0")))
        check(metadata["version"] == "24.0.0")
        val ranged = data(call("metadata", mapOf("name" to "express", "version" to "~4.21.0")))
        check((ranged["version"] as String).startsWith("4.21."))
        val engine = data(call("compatibility", mapOf("name" to "fsevents", "version" to "2.3.3")))
        check("PLATFORM_MISMATCH" in (engine["warnings"] as List<*>))
        signal("real_scoped_metadata_search_semver_platform_advisory")

        val scope = "@test-private"
        val secret = "synthetic-nh-registry-token-5413"
        val route = mapOf("scope" to scope, "url" to "https://packages.example.invalid/npm/")
        call("registry.configure", route)
        call("registry.setCredential", route + ("token" to secret))
        check(!call("registry.list").toString().contains(secret))
        check(data(call("registry.revealCredential", mapOf("scope" to scope, "confirmed" to true)))["token"] == secret)
        val store = Store.open(runner.targetContext)
        try {
            val stored = checkNotNull(store.packages().setting(id, "token:$scope"))
            check(stored.iv?.size == 12 && stored.ciphertext?.decodeToString()?.contains(secret) == false)
            check(!stored.value.contains(secret))
        } finally { store.close() }
        call("registry.configure", route + ("url" to "https://replacement.example.invalid/npm/"))
        check(data(call("registry.revealCredential", mapOf("scope" to scope, "confirmed" to true)))["token"] == null)
        call("registry.remove", mapOf("scope" to scope))
        check(!call("history").toString().contains(secret))
        check(!manager.work.submit<String> { manager.readLogs(id) }.get().contains(secret))
        signal("synthetic_registry_token_ciphertext_masking_and_origin_replacement")
    }

    private fun onlineAndOffline() {
        wait(start("install", args("picocolors", "1.0.0")), "COMPLETED")
        check(JSONObject(manifest.readText()).getJSONObject("dependencies").getString("picocolors") == "1.0.0")
        check(lock.isFile && File(root, "node_modules/picocolors/package.json").isFile)

        wait(start("install", args("@types/node", "24.0.0", "DEVELOPMENT")), "COMPLETED")
        wait(start("install", args("is-number", "7.0.0", "OPTIONAL")), "COMPLETED")
        wait(start("install", args("is-odd", "3.0.1", "PEER")), "COMPLETED")
        val installed = data(call("listInstalled"))
        check(installed["directCount"] == 4 && installed["installedCount"] == 4 && installed["missingCount"] == 0) { installed }
        check((data(call("dependencyTree"))["nodes"] as List<*>).any { data(it)["name"] == "@types/node" })
        check((call("explain", mapOf("name" to "picocolors")) as List<*>).isNotEmpty())
        signal("real_exact_development_scoped_optional_peer_ls_tree_explain")

        file("files.writeText", mapOf("relativePath" to "package.json", "content" to
            JSONObject(manifest.readText()).apply { getJSONObject("dependencies").put("picocolors", "^1.0.0") }.toString(),
            "expectedRevision" to file("files.revision", mapOf("relativePath" to "package.json"))))
        val updates = call("listOutdated") as List<*>
        check(updates.any { data(it)["name"] == "picocolors" && data(it)["wanted"] != data(it)["installed"] }) { updates }
        wait(start("update", args("picocolors")), "COMPLETED")
        val updated = PackageManifest(root)
        check(updated.installedVersion("picocolors") != "1.0.0")
        check(updated.lockedVersion("picocolors") == updated.installedVersion("picocolors"))
        check(updated.declared.first { it.name == "picocolors" }.range == "^1.0.0")
        val offline = wait(start("cleanInstall", mapOf("networkMode" to "OFFLINE")), "COMPLETED")
        check(offline["fingerprintAfter"] is String)
        val audit = wait(start("audit", mapOf("confirmed" to true, "auditRegistry" to RegistryUrl.PUBLIC)), "COMPLETED")
        check(data(audit["result"])["status"] in setOf("CLEAR", "VULNERABLE", "UNAVAILABLE"))
        signal("live_audit_${data(audit["result"])["status"]}")
        wait(start("uninstall", args("is-number")), "COMPLETED")
        check(!JSONObject(manifest.readText()).optJSONObject("optionalDependencies").let { it?.has("is-number") == true })
        wait(start("cache.verify"), "COMPLETED")
        check(data(call("cache.info"))["lastVerifiedAt"] is Long)
        wait(start("cache.clear", mapOf("confirmed" to true)), "COMPLETED")
        val miss = wait(start("cleanInstall", mapOf("networkMode" to "OFFLINE")), "FAILED", "PACKAGE_CACHE_MISS")
        check(manager.work.submit<String> { manager.dependency(id).status }.get() == "FAILED")
        wait(start("recover", mapOf("confirmed" to true, "recoveryId" to miss["jobId"])), "COMPLETED")
        check(manager.work.submit<String> { manager.dependency(id).status }.get() == "STALE")
        wait(start("cleanInstall"), "COMPLETED")
        val cancelling = start("cleanInstall")
        check(call("job.cancel", mapOf("jobId" to cancelling)) == true)
        wait(cancelling, "CANCELLED")
        wait(start("cleanInstall"), "COMPLETED")
        signal("update_uninstall_offline_cache_miss_manifest_recovery_cancellation")
    }

    private fun lifecycleAndLiveCancellation() {
        val previous = manifest.readText()
        val packageJson = JSONObject(previous)
        packageJson.getJSONObject("scripts").put("preinstall", "node nodehost-test-wait.cjs")
        manifest.writeText(packageJson.toString())
        val script = File(root, "nodehost-test-wait.cjs")
        val marker = File(root, "nodehost-test-wait.pid")
        script.writeText("require('node:fs').writeFileSync('nodehost-test-wait.pid', String(process.pid)); setInterval(() => {}, 1000)")
        try {
            wait(start("installAll"), "COMPLETED")
            check(!marker.exists())
            check(runCatching { start("installAll", mapOf("allowLifecycleScripts" to true)) }.exceptionOrNull()?.cause is PackageFailure)
            call("registry.lifecycle", mapOf("trusted" to true, "confirmed" to true))
            val job = start("installAll", mapOf("allowLifecycleScripts" to true))
            for (attempt in 0 until 150) {
                if (marker.isFile && marker.length() > 0) break
                SystemClock.sleep(100)
            }
            check(marker.isFile) { call("historyDetails", mapOf("jobId" to job)).toString() }
            val pid = marker.readText().toInt()
            check(call("job.cancel", mapOf("jobId" to job)) == true)
            wait(job, "CANCELLED")
            check(!File("/proc/$pid").exists()) { "Lifecycle child survived cancellation" }
        } finally {
            manifest.writeText(previous)
            marker.delete()
            script.delete()
            call("registry.lifecycle", mapOf("trusted" to false))
        }
        wait(start("cleanInstall"), "COMPLETED")
        signal("lifecycle_default_disabled_explicit_android_opt_in_live_group_cancellation")
    }

    private fun serverAndDraft() {
        val revision = file("files.revision", mapOf("relativePath" to "package.json"))
        val draft = mapOf("relativePath" to "package.json", "content" to "{ \"draft\": true }",
            "expectedRevision" to revision)
        file("editor.draft.write", draft)
        manager.work.submit { manager.start(id) }.get(10, TimeUnit.SECONDS)
        fun state() = manager.work.submit<Any?> { manager.list().first { it["id"] == id }["state"] }.get()
        repeat(80) {
            if (state() != "RUNNING") SystemClock.sleep(150)
        }
        check(state() == "RUNNING")
        val refused = runCatching { start("uninstall", args("is-odd")) }.exceptionOrNull()?.cause as? PackageFailure
        check(refused?.code == "PACKAGE_SERVER_RUNNING")
        val operation = start("uninstall", args("is-odd", extra = mapOf("stopRunningServer" to true)))
        wait(operation, "COMPLETED")
        check(state() == "STOPPED")
        val saved = data(file("editor.draft.read", mapOf("relativePath" to "package.json")))
        check(saved["content"] == draft["content"])
        val write = runCatching { file("files.writeText", draft) }
        check(write.isFailure)
        signal("running_server_consent_drafts_conflict_and_fingerprint")
    }

    private fun signal(value: String) = runner.sendStatus(1, Bundle().apply { putString("stage", value) })
}
