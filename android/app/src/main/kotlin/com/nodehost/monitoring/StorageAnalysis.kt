package com.nodehost.monitoring

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal object StorageAnalysis {
    fun scan(base: File, projects: Set<String>, extra: Map<File, String>, cancelled: () -> Boolean,
             progress: (Int) -> Unit): Map<String, Any?> {
        val totals = mutableMapOf<String, Long>()
        val projectTotals = mutableMapOf<String, MutableMap<String, Long>>()
        val hardLinks = hashSetOf<Pair<Long, Long>>()
        var entries = 0
        var skipped = 0
        var truncated = false
        var lastProgress = 0L
        fun visit(root: File, fixedCategory: String? = null) {
            if (root.canonicalFile != root.absoluteFile || !root.exists()) return
            Files.walkFileTree(root.toPath(), emptySet(), 80, object : SimpleFileVisitor<Path>() {
                fun check(): FileVisitResult {
                    if (cancelled()) throw MonitoringFailure("STORAGE_SCAN_CANCELLED", "Storage scan cancelled.")
                    if (++entries > 200_000) {
                        truncated = true
                        return FileVisitResult.TERMINATE
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastProgress >= 1000) {
                        progress(entries)
                        lastProgress = now
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val result = check()
                    if (result != FileVisitResult.CONTINUE) return result
                    val relative = dir.toFile().relativeTo(root).invariantSeparatorsPath.split('/')
                    if (fixedCategory == null && relative.firstOrNull() == "projects" && relative.size >= 2 &&
                        relative[1] !in projects) return FileVisitResult.SKIP_SUBTREE
                    if (dir.toFile().canonicalFile != dir.toFile().absoluteFile) {
                        skipped++
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val result = check()
                    if (result != FileVisitResult.CONTINUE) return result
                    if (!attrs.isRegularFile || file.toFile().canonicalFile != file.toFile().absoluteFile) return FileVisitResult.CONTINUE
                    val stat = runCatching { Os.lstat(file.toString()) }.getOrNull()
                    if (stat == null || !OsConstants.S_ISREG(stat.st_mode)) {
                        skipped++
                        return FileVisitResult.CONTINUE
                    }
                    if (stat.st_nlink > 1 && !hardLinks.add(stat.st_dev to stat.st_ino)) return FileVisitResult.CONTINUE
                    val path = file.toFile().relativeTo(root).invariantSeparatorsPath
                    val parts = path.split('/')
                    val project = if (fixedCategory == null && parts.firstOrNull() == "projects") parts.getOrNull(1) else null
                    val category = fixedCategory ?: if (project in projects) category(parts.drop(2))
                        else when (parts.firstOrNull()) {
                            "runtime" -> "runtimeAssets"
                            "staging", "npm-sessions", "monitor-telemetry" -> "temporary"
                            else -> "managedMetadata"
                        }
                    totals.merge(category, stat.st_size, Long::plus)
                    if (project != null && project in projects)
                        projectTotals.getOrPut(project) { mutableMapOf() }.merge(category, stat.st_size, Long::plus)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                    skipped++
                    return check()
                }
            })
        }
        visit(base)
        for ((root, category) in extra) if (!truncated) visit(root, category)
        val time = System.currentTimeMillis()
        val complete = !truncated && skipped == 0
        fun summarized(categories: Map<String, Long>) = mapOf(
            "totalBytes" to categories.values.sum(), "categories" to categories,
            "recoverableBytes" to categories.filterKeys { it in setOf("npmCache", "serverLogs", "tunnelLogs", "fileVersions", "trash") }
                .values.sum(),
        )
        return summarized(totals) + mapOf(
            "projects" to projects.associateWith { summarized(projectTotals[it].orEmpty()) },
            "scannedAtMs" to time, "entries" to entries, "skippedEntries" to skipped, "truncated" to truncated,
            "quality" to if (complete) "MEASURED" else "ESTIMATED", "source" to "FILESYSTEM_APPARENT_BYTES",
            "allocatedBytes" to Metric(null, "bytes", "FILESYSTEM", reason = "ALLOCATED_SIZE_NOT_COLLECTED").wire(),
        )
    }

    internal fun category(parts: List<String>): String {
        val path = parts.joinToString("/")
        return when {
            parts.firstOrNull() == "source" && "node_modules" in parts -> "nodeModules"
            parts.firstOrNull() == "source" && parts.lastOrNull() in setOf("package-lock.json", "npm-shrinkwrap.json", "yarn.lock", "pnpm-lock.yaml") -> "lockfiles"
            parts.firstOrNull() == "source" -> "projectSource"
            path.startsWith("home/npm-cache/") -> "npmCache"
            path.startsWith("logs/") -> "serverLogs"
            path.startsWith("tunnel/") -> "tunnelLogs"
            path.startsWith("file-recovery/versions/") -> "fileVersions"
            path.startsWith("file-recovery/trash/") -> "trash"
            path.startsWith("file-recovery/editor/draft-") -> "editorDrafts"
            path.startsWith("tmp/") -> "temporary"
            else -> "managedMetadata"
        }
    }
}
