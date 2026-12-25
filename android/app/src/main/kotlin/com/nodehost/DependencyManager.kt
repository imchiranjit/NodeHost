package com.nodehost

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject
import java.io.File

@Entity(
    tableName = "dependency_states",
    foreignKeys = [ForeignKey(entity = ProjectRow::class, parentColumns = ["id"],
        childColumns = ["projectId"], onDelete = ForeignKey.CASCADE)],
)
data class DependencyRow(
    @PrimaryKey val projectId: String, val status: String, val fingerprint: String?, val jobId: String?, val error: String?,
)

@Dao
interface DependencyDao {
    @Query("SELECT * FROM dependency_states WHERE projectId = :id") fun get(id: String): DependencyRow?
    @Upsert fun put(row: DependencyRow)
    @Query("UPDATE dependency_states SET status = 'CANCELLED', error = 'supervisor_terminated' WHERE status = 'INSTALLING'")
    fun interrupt()
}

class DependencyManager(
    private val dao: DependencyDao, private val runtime: RuntimeManager,
    private val registryIdentity: (String) -> String? = { null },
) {
    fun current(id: String, source: File, legacy: String): DependencyRow {
        val row = dao.get(id)
        if (row?.status in setOf("INSTALLING", "FAILED", "CANCELLED")) return requireNotNull(row)
        val pkg = File(source, "package.json")
        if (!pkg.isFile || pkg.length() > 1024 * 1024) return DependencyRow(id, "STALE", null, null, "Invalid package.json")
        val data = runCatching { JSONObject(pkg.readText()) }.getOrElse {
            return DependencyRow(id, "STALE", null, null, "Invalid package.json")
        }
        val needs = listOf("dependencies", "devDependencies", "optionalDependencies", "peerDependencies")
            .any { (data.optJSONObject(it)?.length() ?: 0) > 0 } || data.has("workspaces")
        if (!needs) return DependencyRow(id, "NOT_REQUIRED", null, row?.jobId, null)
        if (!File(source, "node_modules").isDirectory) {
            return DependencyRow(id, if (row?.status == "READY") "STALE" else "NEEDS_INSTALL", null, row?.jobId, "node_modules missing")
        }
        val registry = registryIdentity(id)
        val fingerprint = fingerprint(source, projectId = id)
        if (registry == null && runtime.identity() == legacyNode && runtime.npmIdentity() == legacyNpm &&
            File(source, "node_modules/.package-lock.json").isFile && !File(source, ".npmrc").exists() &&
            ((row == null && legacy == "READY") || row?.fingerprint == fingerprint(source, oldFormat = true))) {
            return DependencyRow(id, "READY", fingerprint, row?.jobId, null).also(dao::put)
        }
        return when {
            row == null -> DependencyRow(id, "NEEDS_INSTALL", null, null, null)
            row.fingerprint != fingerprint -> row.copy(status = "STALE", error = "Dependency inputs changed")
            else -> row
        }
    }

    fun fingerprint(source: File, oldFormat: Boolean = false, projectId: String? = null): String {
        val inputs = listOf("package.json", "package-lock.json", "npm-shrinkwrap.json", ".npmrc").map { name ->
            val file = File(source, name)
            if (file.isFile) file.inputStream().use(RuntimeManager::hash) else "-"
        } + listOf(runtime.identity()) + (if (oldFormat) emptyList() else listOf(runtime.npmIdentity())) +
            listOf("node=26.13.0", "npm=11.6.2", android.os.Build.SUPPORTED_ABIS.first(),
                if (oldFormat) "ignore-scripts,include=dev" else "ignore-scripts,include=dev,strict-ssl=true")
        val configuration = projectId?.let(registryIdentity)
        return RuntimeManager.hash((inputs + listOfNotNull(configuration)).joinToString("\n").byteInputStream())
    }

    fun invalidate(id: String) = dao.put(DependencyRow(id, "STALE", null, null, "Dependency inputs changed"))

    fun begin(id: String, job: String) = dao.put(DependencyRow(id, "INSTALLING", null, job, null))

    fun finish(id: String, job: String, source: File, code: Int?, cancelled: Boolean, verifiedFingerprint: String? = null) {
        val state = when {
            cancelled -> DependencyRow(id, "CANCELLED", null, job, "Installation cancelled")
            code == 0 -> DependencyRow(id, "READY", verifiedFingerprint ?: fingerprint(source, projectId = id), job, null)
            else -> DependencyRow(id, "FAILED", null, job, "npm exited with code ${code ?: "unavailable"}")
        }
        dao.put(state)
    }

    companion object {
        private const val legacyNpm = "e9bc55c3dcd91a4936fce0879fb5a43e47436b8d39574dc677afca3c4bfd293f"
        private const val legacyNode = "16daee8071e298829a2a8a131f6e5ce54c88acaa33d35026039f1056934f90b7"

        fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE dependency_states (
                    projectId TEXT NOT NULL PRIMARY KEY, status TEXT NOT NULL, fingerprint TEXT, jobId TEXT, error TEXT,
                    FOREIGN KEY(projectId) REFERENCES projects(id) ON UPDATE NO ACTION ON DELETE CASCADE
                )
            """.trimIndent())
        }
    }
}
