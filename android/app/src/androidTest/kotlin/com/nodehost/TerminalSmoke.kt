package com.nodehost

import android.content.Context
import android.os.SystemClock
import com.nodehost.monitoring.ProcReader
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal class TerminalSmoke(
    private val context: Context, private val instrumentation: Context,
    private val manager: Manager, private val project: String,
) {
    private val started = mutableListOf<Session>()
    private val root = File(context.filesDir, "nodehost/projects/$project/source")
    private var owner = "instrumentation-first"
    private val terminal get() = manager.terminal

    fun run(): String {
        val settings = request("settings.get").asMap().filterKeys { it != "lastSessionId" }
        val verified = task { manager.runtimeManager.verify() }
        check(verified["ok"] == true) { verified }
        check(request("runtimeInfo").asMap()["available"] == true)
        request("settings.update", mapOf("maxSessions" to 3, "outputKiB" to 64,
            "historyMode" to "off", "persistOutput" to false))
        instrumentation.assets.open("terminal/probe.cjs").use { source ->
            File(root, "probe.cjs").outputStream().use { source.copyTo(it) }
        }
        val packageFile = File(root, "package.json")
        val pkg = JSONObject(packageFile.readText())
        val mediaAvailable = manager.runtimeManager.media.available
        val mediaScript = if (mediaAvailable) " && ffmpeg -version && ffprobe -version" else ""
        pkg.put("scripts", JSONObject().put("probe", "npm --version && node probe.cjs argv 'two words' 'a;b'$mediaScript"))
        packageFile.writeText(pkg.toString())
        val port = task { manager.list().single { it["id"] == project }["port"].toString().toInt() }
        val observations = JSONObject()
        val monitorSettings = manager.monitoring.settings.wire()
        try {
            monitor("configure", mapOf("mode" to "HIGH_REFRESH"))
            monitor("visible")
            check(runCatching { request("create", mapOf("sessionType" to "GENERAL_SHELL")) }.isFailure)
            check(runCatching { create("PROJECT_SHELL", project, extra = mapOf("workingDirectory" to "..")) }.isFailure)
            task { manager.start(project) }
            await("managed server") { runCatching { http(port) }.isSuccess }
            val baseline = latency(port)

            val first = create("PROJECT_SHELL", project)
            val second = create("GENERAL_SHELL")
            val repl = create("NODE_REPL")
            check(runCatching { create("GENERAL_SHELL") }.exceptionOrNull()?.message?.contains("LIMIT_REACHED") == true)
            check(runCatching { request("write", first.args + mapOf("generation" to 0, "bytes" to byteArrayOf(3))) }
                .exceptionOrNull()?.message?.contains("GENERATION_CHANGED") == true)
            first.send("pwd; node --version; npm --version; git --version\n")
            first.until("/source")
            first.until("v26.13.0")
            first.until("11.6.2")
            first.until("git version 2.56.1")
            if (mediaAvailable) {
                first.send("ffmpeg -version; ffprobe -version\n")
                first.until("ffmpeg version 8.0.3")
                first.until("ffprobe version 8.0.3")
                first.send("ffmpeg -hide_banner -re -f lavfi -i testsrc2=s=160x90:r=10 -f null -\n")
                first.until("Stream mapping:")
                first.send("\u0003")
                first.send("printf 'MEDIA_INTERRUPT_%s\\n' \"\$?\"\n")
                first.until("MEDIA_INTERRUPT_255")
            }
            first.send("test -x \"\$(command -v git-upload-pack)\" && test -x \"\$(command -v git-receive-pack)\" && printf 'GIT_FILE_%s\\n' ready\n")
            first.until("GIT_FILE_ready")
            first.send("for applet in ls cat mkdir rmdir cp mv rm head tail grep find wc sort sed awk ps date env stty; do command -v \"\$applet\" || break; done; printf 'TOOLS_%s\\n' checked\n")
            first.until("TOOLS_checked")
            for (tool in listOf("ls", "cat", "find", "sed", "awk", "stty")) first.until("/system/bin/$tool")
            first.send("stty size\n")
            first.until("24 80")
            first.call("resize", mapOf("columns" to 109, "rows" to 33))
            first.send("stty size\n")
            first.until("33 109")
            first.send("printf 'TTY_%s' ready; read who; printf 'UNICODE_%s\\n' \"\$who\"\n")
            first.until("TTY_ready")
            for (byte in "é 漢 🐈\n".toByteArray()) first.call("write", mapOf("bytes" to byteArrayOf(byte)))
            first.until("UNICODE_é 漢 🐈")
            first.send("printf '\\033[31mCOLOR\\033[0m\\033[?1049hALT\\033[?1049l\\n'\n")
            first.until("\u001b[31mCOLOR\u001b[0m\u001b[?1049hALT\u001b[?1049l")
            first.send("printf 'LONG_%s\\n' start; sleep 30\n")
            first.until("LONG_start")
            Thread.sleep(150)
            val interrupt = SystemClock.elapsedRealtime()
            first.send("\u0003")
            first.send("printf 'SIGINT_%s\\n' \"\$?\"\n")
            first.until("SIGINT_130")
            observations.put("interruptMs", SystemClock.elapsedRealtime() - interrupt)

            second.send("printf 'OTHER_%s\\n' alive\n")
            second.until("OTHER_alive")
            first.call("attach")
            val oldPid = first.snapshot()["pid"]
            task { terminal.detach(owner) }
            check(first.snapshot()["attachment"] == "DETACHED")
            owner = "instrumentation-recreated"
            check(first.call("attach").asMap()["pid"] == oldPid)
            check(first.snapshot()["attachment"] == "ATTACHED")

            repl.until("Welcome to Node.js")
            repl.send("console.log(process.version)\n")
            repl.until("v26.13.0")
            repl.send("({\n")
            repl.send("answer: 42\n")
            repl.send("})\n")
            repl.until("{ answer: \u001b[33m42\u001b[39m }")
            repl.send("\u0004")
            repl.exits()
            check(repl.snapshot()["exitCode"] == 0)

            var samples: Map<*, *> = emptyMap<String, Any?>()
            await("terminal process metrics", 45000) {
                monitor("visible")
                val values = monitor("snapshot").asMap()
                samples = (values["processes"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
                    .firstOrNull { it["operationId"] == first.args["sessionId"] }.orEmpty()
                val observed = samples["metrics"] as? Map<*, *>
                val cpu = observed?.get("cpuPercent") as? Map<*, *>
                samples["pid"] == oldPid && cpu?.get("value") != null
            }
            val readings = (samples["metrics"] as Map<*, *>)
            observations.put("terminalCpuIdlePercent", (readings["cpuPercent"] as Map<*, *>)["value"])
            observations.put("terminalRssBytes", (readings["memoryRssBytes"] as Map<*, *>)["value"])
            observations.put("httpBaselineMedianMs", baseline)
            val npmVersion = create("NPM_COMMAND", project, listOf("--version"))
            npmVersion.exits()
            npmVersion.until("11.6.2")
            check(npmVersion.snapshot()["exitCode"] == 0)

            val direct = create("DIRECT_PROCESS", project, listOf("argv", "two words", "a;b"),
                mapOf("entrypoint" to "probe.cjs"))
            direct.exits()
            direct.until("ARGV=[\"two words\",\"a;b\"]")
            check(direct.snapshot()["exitCode"] == 19)

            val hidden = create("DIRECT_PROCESS", project, listOf("hidden"), mapOf("entrypoint" to "probe.cjs"))
            hidden.until("SYNTHETIC_PROMPT:")
            hidden.send("test-secret-fixture")
            hidden.exits()
            hidden.until("INPUT_LENGTH=19")
            check(!hidden.output.toString(Charsets.UTF_8.name()).contains("test-secret-fixture"))
            check(request("history.list", hidden.args) == emptyList<String>())
            check(!File(context.filesDir, "nodehost/terminal/transcripts/${hidden.args["sessionId"]}.bin").exists())

            val startFlow = SystemClock.elapsedRealtime()
            val flow = create("DIRECT_PROCESS", project, listOf("output"), mapOf("entrypoint" to "probe.cjs"))
            val flowPid = flow.snapshot()["pid"] as? Int ?: error("Output fixture PID unavailable")
            val initialFlow = ProcReader.stat(flowPid) ?: error("Output fixture proc stat unavailable")
            val flowStarted = SystemClock.elapsedRealtime()
            Thread.sleep(260)
            val concurrent = latency(port)
            Thread.sleep(740)
            val sampledFlow = ProcReader.stat(flowPid) ?: error("Output fixture exited before CPU sample")
            check(sampledFlow.startTicks == initialFlow.startTicks)
            val hz = android.system.Os.sysconf(android.system.OsConstants._SC_CLK_TCK)
            observations.put("outputProcessCpuPercent",
                100_000.0 * (sampledFlow.userTicks + sampledFlow.systemTicks -
                    initialFlow.userTicks - initialFlow.systemTicks) / hz /
                    (SystemClock.elapsedRealtime() - flowStarted))
            flow.exits()
            observations.put("boundedOutputWallMs", SystemClock.elapsedRealtime() - startFlow)
            observations.put("httpDuringMedianMs", concurrent)
            flow.until("FLOW_COMPLETE")
            check(flow.dropped && flow.output.size() <= 65536)
            observations.put("outputStreamBytes", flow.snapshot()["outputEnd"])
            observations.put("retainedBytes", flow.output.size())
            first.send("printf 'AFTER_%s\\n' pressure\n")
            first.until("AFTER_pressure")

            val child = create("DIRECT_PROCESS", project, listOf("child"), mapOf("entrypoint" to "probe.cjs"))
            child.until("CHILD_PID=")
            await("child identity") {
                child.read()
                Regex("CHILD_PID=([0-9]+)").containsMatchIn(child.output.toString(Charsets.UTF_8.name()))
            }
            val childPid = Regex("CHILD_PID=([0-9]+)").find(child.output.toString(Charsets.UTF_8.name()))!!.groupValues[1].toInt()
            val childIdentity = ProcReader.stat(childPid) ?: error("Child exited before cleanup")
            child.call("close")
            child.exits()
            await("owned child reaped") { ProcReader.stat(childPid)?.startTicks != childIdentity.startTicks }
            first.send("printf 'SURVIVED_%s\\n' cleanup\n")
            first.until("SURVIVED_cleanup")
            check(http(port).isNotEmpty())
            check(runCatching { task { manager.remove(project) } }.exceptionOrNull()?.message?.contains("TERMINAL_PROJECT_BUSY") == true)

            // Run Android npm under the shell as well as the direct preset.
            first.send("npm run probe; printf 'NPM_EXIT_%s\\n' \"\$?\"\n")
            first.until("ARGV=[\"two words\",\"a;b\"]", 15000)
            first.until("NPM_EXIT_19")

            task { manager.stop(project) }
            await("managed shutdown") { task { manager.list().single { it["id"] == project }["state"] } == "STOPPED" }
            check(first.snapshot()["state"] == "RUNNING")
            val npmInstall = request("create", mapOf("sessionType" to "NPM_COMMAND", "confirmed" to true,
                "confirmMutation" to true, "projectId" to project, "arguments" to listOf("install", "--offline", "--no-audit"))).asMap()
            val installing = Session(mapOf("sessionId" to npmInstall["sessionId"], "generation" to npmInstall["generation"]))
            started.add(installing)
            check(runCatching { task { manager.install(project) } }.exceptionOrNull()?.message?.contains("Wait") == true)
            val deniedWrite = runCatching {
                task {
                    manager.fileCommand("files.create", project, mapOf("relativePath" to "should-not-write",
                        "content" to "fixture")) {}
                }
            }.exceptionOrNull()
            check(deniedWrite != null && !File(root, "should-not-write").exists())
            installing.exits()
            check(installing.snapshot()["exitCode"] == 0) { installing.read(); installing.output.toString(Charsets.UTF_8.name()) }
            val ci = create("NPM_COMMAND", project, listOf("ci", "--offline", "--no-audit"),
                mapOf("confirmMutation" to true))
            ci.exits()
            check(ci.snapshot()["exitCode"] == 0) { ci.read(); ci.output.toString(Charsets.UTF_8.name()) }
            task { manager.install(project) }
            await("managed dependencies", 25000) { task { manager.dependency(project).status } != "INSTALLING" }
            check(task { manager.dependency(project).status } in setOf("READY", "NOT_REQUIRED"))
            pkg.put("dependencies", JSONObject().put("nodehost-disposable-missing", "1.0.0"))
            first.send("printf '%s' '${pkg.toString()}' > package.json\n")
            await("terminal manifest change detected") {
                task { manager.dependency(project).status } in setOf("STALE", "NEEDS_INSTALL")
            }
            request("closeAll")
            first.exits()
            second.exits()
            observations.put("assertions", "PTY, SSH-free local broker, npm, REPL, signals, resize, retention, metrics, descendant cleanup")
            return observations.toString()
        } finally {
            started.forEach { runCatching { it.call("close") } }
            started.forEach { runCatching { it.exits() } }
            started.forEach { runCatching { it.call("forget") } }
            request("settings.update", settings)
            monitor("configure", monitorSettings)
        }
    }

    private fun create(type: String, project: String? = null, arguments: List<String> = emptyList(),
                       extra: Map<String, Any> = emptyMap()): Session {
        val map = request("create", mapOf("sessionType" to type, "confirmed" to true, "projectId" to project,
            "arguments" to arguments) + extra).asMap()
        val session = Session(mapOf("sessionId" to map["sessionId"], "generation" to map["generation"]))
        started.add(session)
        await("$type launch", 15000) { session.snapshot()["state"] !in setOf("CREATING", "STARTING") }
        check(session.snapshot()["state"] != "FAILED") { session.snapshot() }
        return session
    }

    private inner class Session(val args: Map<String, Any?>) {
        private var offset = 0L
        val output = ByteArrayOutputStream()
        var dropped = false
        fun call(method: String, more: Map<String, Any> = emptyMap()) = request(method, args + more)
        fun snapshot() = call("snapshot").asMap()
        fun send(text: String) { call("write", mapOf("bytes" to text.toByteArray())) }
        fun read() {
            val data = call("getScrollback", mapOf("offset" to offset)).asMap()
            val bytes = data["bytes"] as ByteArray
            offset = (data["offset"] as Long) + bytes.size
            dropped = dropped || data["dropped"] == true
            check(output.size() + bytes.size <= 1024 * 1024)
            output.write(bytes)
        }
        fun until(text: String, timeout: Long = 5000) {
            try {
                await(text, timeout) { read(); output.toString(Charsets.UTF_8.name()).contains(text) }
            } catch (error: Exception) {
                error("$text missing. State=${snapshot()} tail=${output.toString(Charsets.UTF_8.name()).takeLast(900)}: ${error.message}")
            }
        }
        fun exits() = await("session exit") { snapshot()["state"] in setOf("FAILED", "EXITED") }
    }

    private fun latency(port: Int) = (1..7).map {
        val start = SystemClock.elapsedRealtimeNanos()
        http(port)
        (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000.0
    }.sorted()[3]

    private fun http(port: Int): String {
        val conn = URL("http://127.0.0.1:$port/").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        return try {
            conn.connectTimeout = 1500
            conn.readTimeout = 1500
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }

    private fun monitor(method: String, args: Map<*, *> = emptyMap<String, Any>()): Any? {
        val reply = CompletableFuture<Any?>()
        manager.monitoring.request(method, args) { it.fold(reply::complete, reply::completeExceptionally) }
        return reply.get(5, TimeUnit.SECONDS)
    }

    private fun request(method: String, args: Map<String, Any?> = emptyMap()): Any? =
        task { terminal.request(method, args, owner) }
    private fun <T> task(block: () -> T): T = manager.work.submit(Callable { block() }).get(8, TimeUnit.SECONDS)
    @Suppress("UNCHECKED_CAST")
    private fun Any?.asMap() = this as Map<String, Any?>

    private fun await(name: String, timeout: Long = 7000, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ready()) return
            Thread.sleep(25)
        }
        error("Timed out: $name")
    }
}
