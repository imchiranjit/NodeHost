package com.nodehost

import android.content.Intent
import android.app.Activity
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
