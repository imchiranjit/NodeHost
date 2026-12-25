package com.nodehost

import android.content.Intent
import android.app.Activity
import android.net.Uri
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    private val manager by lazy { Manager.get(this) }
    private var picker: MethodChannel.Result? = null
    override fun configureFlutterEngine(engine: FlutterEngine) {
        super.configureFlutterEngine(engine)
        MethodChannel(engine.dartExecutor.binaryMessenger,"nodehost/control/v1").setMethodCallHandler { call, result ->
            if (call.method == "project.pick") {
                if (picker != null) { result.error("BUSY","Picker already open",null); return@setMethodCallHandler }
                picker = result
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "application/zip"; addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                }, 41)
                return@setMethodCallHandler
            }
            val args = call.arguments as? Map<*, *> ?: emptyMap<String,Any>()
            if (call.method == "project.exportDestination") {
                if (picker != null) { result.error("BUSY","Picker already open",null); return@setMethodCallHandler }
                picker = result
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    type = "application/zip"; addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_TITLE, "nodehost-project.zip")
                }, 41)
                return@setMethodCallHandler
            }
            val id = args["id"]?.toString().orEmpty()
            if (call.method in listOf("server.start","server.restart","deps.install")) {
                try { startForegroundService(Intent(this,HostingService::class.java)) }
                catch(e: Exception) { result.error("SERVICE",e.message,null); return@setMethodCallHandler }
            }
            manager.work.execute {
                try {
                    val value: Any? = when (call.method) {
                        "runtime.info" -> manager.info()
                        "project.inspect" -> manager.inspect(args["uri"].toString())
                        "project.discard" -> manager.discard(args["inspectionId"].toString())
                        "project.commit" -> manager.commit(args["inspectionId"].toString(), args["config"] as Map<*, *>)
                        "project.list", "server.snapshot" -> manager.list()
                        "project.update" -> manager.update(id,args["config"] as Map<*, *>)
                        "project.delete" -> manager.remove(id)
                        "project.export" -> manager.export(id,args["uri"].toString())
                        "server.start" -> manager.start(id)
                        "server.stop", "job.cancel" -> manager.stop(id)
                        "server.restart" -> manager.stop(id,true)
                        "server.stopAll" -> manager.stopAll()
                        "deps.install" -> manager.install(id)
                        "logs.read" -> manager.readLogs(id)
                        "tunnel.runtimeInfo" -> manager.tunnels.runtimeInfo()
                        "tunnel.configure" -> manager.tunnels.configure(id, args)
                        "tunnel.start" -> manager.tunnels.start(id, args["confirmed"] == true)
                        "tunnel.stop" -> { manager.tunnels.snapshot(id); manager.tunnels.stop(id) }
                        "tunnel.restart" -> manager.tunnels.restart(id, args["confirmed"] == true)
                        "tunnel.stopAll" -> manager.tunnels.stopAll()
                        "tunnel.snapshot" -> manager.tunnels.snapshot(id)
                        "tunnel.list" -> manager.list().map { manager.tunnels.snapshot(it.getValue("id") as String) }
                        "tunnel.logs.read" -> manager.tunnels.readLogs(id)
                        "tunnel.remove" -> manager.tunnels.remove(id)
                        "tunnel.open", "tunnel.share" -> {
                            val url = requireNotNull(manager.tunnels.snapshot(id)["publicUrl"] as? String) {
                                "Tunnel URL is no longer available."
                            }
                            runOnUiThread {
                                try {
                                    val intent = if (call.method == "tunnel.open") {
                                        Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                    } else {
                                        Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_TEXT, url)
                                        }, null)
                                    }
                                    startActivity(intent)
                                    result.success(null)
                                } catch (e: Exception) {
                                    result.error("NODEHOST", "No app could handle the tunnel URL.", null)
                                }
                            }
                            return@execute
                        }
                        else -> { runOnUiThread { result.notImplemented() }; return@execute }
                    }
                    runOnUiThread { result.success(if (value is Unit) null else value) }
                } catch(e: Exception) { runOnUiThread { result.error("NODEHOST",e.message ?: "Operation failed",null) } }
            }
        }
    }
    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode == 41) {
            picker?.success(if (resultCode == Activity.RESULT_OK) data?.data?.toString() else null)
            picker = null
        }
    }
}
