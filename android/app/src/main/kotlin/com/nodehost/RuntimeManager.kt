package com.nodehost

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class RuntimeManager(private val context: Context, private val base: File) {
    private val native = File(context.applicationInfo.nativeLibraryDir)
    val node = File(native, "libnode_exec.so")
    val launcher = File(native, "libnh_launch.so")
    internal val media = com.nodehost.media.MediaRuntime(context)
    private val bundles = File(base, "runtime/bundles")
    private val manifest by lazy { context.assets.open("nodehost-runtime.json").bufferedReader().use { it.readText() } }
    private val files by lazy {
        val document = JSONObject(manifest)
        check(document.getInt("format") == 1)
        document.getJSONObject("files")
    }
    private val revision by lazy { hash(manifest.byteInputStream()) }
    private val npmIdentity by lazy {
        val sha = MessageDigest.getInstance("SHA-256")
        for (key in npmKeys().sorted()) {
            sha.update(("assets/" + key.removePrefix("asset/")).toByteArray())
            sha.update(0)
            sha.update(files.getString(key).chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        }
        hex(sha.digest())
    }
    private var checkedNative = false
    private var verifiedNpm: File? = null

    fun identity(): String = files.optString("native/libnode_exec.so", "missing")
    fun npmIdentity() = npmIdentity
    fun available() = node.canExecute() && launcher.canExecute()

    fun info() = mapOf(
        "available" to available(), "abi" to android.os.Build.SUPPORTED_ABIS.first(),
        "nodeVersion" to "26.13.0", "npmVersion" to "11.6.2",
        "npmAvailable" to files.has("asset/runtime/npm/bin/npm-cli.js"),
        "revision" to revision, "npmExtracted" to File(bundles, "$revision/.complete").isFile,
    )

    fun verify(): Map<String, Any?> {
        val failed = files.keys().asSequence().filter { key ->
            runCatching {
                val actual = if (key.startsWith("native/")) File(native, key.removePrefix("native/")).inputStream().use(::hash)
                else context.assets.open(key.removePrefix("asset/")).use(::hash)
                actual != files.getString(key)
            }.getOrDefault(true)
        }.toMutableList()
        if ("nodehost-git.json" in context.assets.list("").orEmpty()) {
            val hasGit = File(native, "libgit_exec.so").exists() || File(native, "libgit_remote_https.so").exists()
            if (hasGit) failed += runCatching { com.nodehost.git.GitRuntime(context).failures() }
                .getOrDefault(listOf("Git runtime manifest could not be verified"))
        }
        if (media.installed) failed += media.failures(recheck = true)
        val extracted = File(bundles, revision)
        if (extracted.exists()) failed += verifyExtracted(extracted)
        if (!available()) failed += "Android Node or launcher is missing"
        if (!files.has("asset/runtime/npm/bin/npm-cli.js")) failed += "Bundled npm is missing"
        return mapOf("ok" to failed.isEmpty(), "revision" to revision, "failed" to failed)
    }

    fun checkNode() {
        check(available()) { "RUNTIME_UNAVAILABLE: Package the Android Node executable and launcher" }
        if (checkedNative) return
        for (file in listOf(node, launcher)) {
            check(file.inputStream().use(::hash) == files.optString("native/${file.name}")) {
                "RUNTIME_CORRUPT: Reinstall a verified NodeHost APK in place"
            }
        }
        checkedNative = true
    }

    @Synchronized
    fun npm(repair: Boolean = false): File {
        checkNode()
        if (!repair) verifiedNpm?.let { if (it.isFile && File(it.parentFile!!.parentFile!!.parentFile!!, ".complete").isFile) return it }
        check(files.has("asset/runtime/npm/bin/npm-cli.js")) { "RUNTIME_UNAVAILABLE: Bundled npm is missing" }
        val target = File(bundles, revision)
        val cli = File(target, "npm/bin/npm-cli.js")
        if (!repair && File(target, ".complete").isFile && verifyExtracted(target).isEmpty()) {
            verifiedNpm = cli
            return cli
        }
        check(repair || !target.exists()) { "RUNTIME_CORRUPT: Stop active work and choose Repair runtime" }
        check(bundles.mkdirs() || bundles.isDirectory)
        val stage = Files.createTempDirectory(bundles.toPath(), ".extract-").toFile()
        try {
            for (key in npmKeys()) {
                val targetFile = File(stage, key.removePrefix("asset/runtime/"))
                targetFile.parentFile!!.mkdirs()
                context.assets.open(key.removePrefix("asset/")).use { input ->
                    targetFile.outputStream().use { input.copyTo(it) }
                }
                check(targetFile.inputStream().use(::hash) == files.getString(key)) { "RUNTIME_CORRUPT: Invalid npm asset $key" }
            }
            smoke(stage)
            File(stage, ".complete").writeText(revision)
            val previous = File(bundles, ".$revision-previous")
            if (target.exists()) {
                check(previous.deleteRecursively())
                Files.move(target.toPath(), previous.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            try {
                Files.move(stage.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (error: Exception) {
                if (previous.exists()) Files.move(previous.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                throw error
            }
            previous.deleteRecursively()
            verifiedNpm = cli
            return cli
        } finally {
            stage.deleteRecursively()
        }
    }

    @Synchronized
    fun telemetry(): File {
        val asset = "runtime/telemetry/nodehost-telemetry.cjs"
        val expected = files.getString("asset/$asset")
        val dir = File(base, "runtime/telemetry").apply { mkdirs() }
        check(dir.canonicalFile == dir.absoluteFile)
        val target = File(dir, "$expected.cjs")
        if (target.canonicalFile == target.absoluteFile && target.isFile && target.inputStream().use(::hash) == expected) return target
        val stage = Files.createTempFile(dir.toPath(), "preload-", ".cjs").toFile()
        try {
            context.assets.open(asset).use { source -> stage.outputStream().use { source.copyTo(it) } }
            check(stage.inputStream().use(::hash) == expected)
            Files.move(stage.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return target
        } finally {
            stage.delete()
        }
    }

    private fun npmKeys() = files.keys().asSequence().filter { it.startsWith("asset/runtime/npm/") }

    private fun verifyExtracted(root: File) = npmKeys().filter { key ->
        runCatching {
            val file = File(root, key.removePrefix("asset/runtime/"))
            !file.canonicalPath.startsWith(root.canonicalPath + File.separator) ||
                file.inputStream().use(::hash) != files.getString(key)
        }.getOrDefault(true)
    }.map { it.removePrefix("asset/runtime/") }.toList()

    private fun smoke(root: File) {
        val builder = ProcessBuilder(launcher.absolutePath, "--controlled", "1000", node.absolutePath,
            "-e", "require('./npm/node_modules/sigstore'); require('./npm/lib/npm.js')")
            .directory(root).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
        val process = builder.start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.outputStream.close()
            process.waitFor(3, TimeUnit.SECONDS)
            error("RUNTIME_CORRUPT: npm module smoke test timed out")
        }
        process.outputStream.close()
        check(process.exitValue() == 0) { "RUNTIME_CORRUPT: npm module smoke test failed. Rebuild the APK with all npm assets" }
    }

    companion object {
        fun hash(input: InputStream): String {
            val sha = MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(65536)
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                sha.update(bytes, 0, count)
            }
            return hex(sha.digest())
        }

        private fun hex(bytes: ByteArray) = buildString(64) {
                val digits = "0123456789abcdef"
                for (byte in bytes) {
                    val number = byte.toInt() and 255
                    append(digits[number shr 4])
                    append(digits[number and 15])
                }
        }
    }
}
