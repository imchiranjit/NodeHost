package com.nodehost.files

import android.system.OsConstants.S_ISDIR
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.TimeUnit

internal object SourceWatch {
    private val generated = setOf("node_modules", "logs", "cache", "caches", "tmp", "temp", "dist", "build", "coverage")
    private val source = setOf("js", "mjs", "cjs", "jsx", "ts", "tsx", "json", "html", "css", "scss",
        "md", "xml", "yaml", "yml", "toml", "ini", "sh", "sql", "txt")

    fun snapshot(root: File, folder: File): Map<String, Pair<Long, Long>> {
        val result = HashMap<String, Pair<Long, Long>>()
        ProjectFiles(root, folder).walk("", FileBudget(seconds = 3), { name ->
            name !in generated && !name.startsWith('.') && !name.endsWith('~')
        }) { path, file, info ->
            if (!S_ISDIR(info.st_mode) && file.extension.lowercase() in source) {
                if (result.size >= 4096) fail("FILE_TOO_LARGE", "Project watching exceeds 4,096 source files.")
                result[path] = info.st_size to Files.getLastModifiedTime(file.toPath(), LinkOption.NOFOLLOW_LINKS).to(TimeUnit.NANOSECONDS)
            }
        }
        return result
    }
}
