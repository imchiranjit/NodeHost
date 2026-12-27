package com.nodehost

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject
import com.nodehost.git.GitDao
import com.nodehost.git.GitOperationRow
import com.nodehost.git.GitCredentialRow
import com.nodehost.monitoring.MetricPoint
import com.nodehost.monitoring.MonitoringDao
import com.nodehost.monitoring.ResourceAlert
import com.nodehost.packages.PackageDao
import com.nodehost.packages.PackageHistoryRow
import com.nodehost.packages.PackageSettingRow
import com.nodehost.media.MediaDao
import com.nodehost.media.MediaInputRow
import com.nodehost.media.MediaJobRow

@Entity(tableName = "projects")
data class ProjectRow(@PrimaryKey val id: String, val configuration: String)
@Dao interface ProjectDao {
    @Query("SELECT * FROM projects ORDER BY rowid DESC") fun all(): List<ProjectRow>
    @Query("SELECT * FROM projects WHERE id = :id") fun get(id: String): ProjectRow?
    @Upsert fun put(row: ProjectRow)
    @Query("DELETE FROM projects WHERE id = :id") fun remove(id: String)
}
@Database(entities = [ProjectRow::class, TunnelRow::class, ServerRunRow::class, ServerIntentRow::class, EnvironmentProfileRow::class, EnvironmentVariableRow::class, DependencyRow::class, PackageHistoryRow::class, PackageSettingRow::class, MetricPoint::class, ResourceAlert::class, GitOperationRow::class, GitCredentialRow::class, MediaJobRow::class, MediaInputRow::class], version = 10, exportSchema = false)
abstract class Store : RoomDatabase() {
    abstract fun projects(): ProjectDao
    abstract fun tunnels(): TunnelDao
    abstract fun executions(): ExecutionDao
    abstract fun environment(): EnvironmentDao
    abstract fun dependencies(): DependencyDao
    abstract fun packages(): PackageDao
    abstract fun monitoring(): MonitoringDao
    abstract fun git(): GitDao
    abstract fun media(): MediaDao

    companion object {
        private val addTunnels = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS tunnels (
                        projectId TEXT NOT NULL PRIMARY KEY,
                        enabled INTEGER NOT NULL,
                        mode TEXT NOT NULL,
                        hostname TEXT,
                        accessProtected INTEGER NOT NULL,
                        tokenCiphertext BLOB,
                        tokenIv BLOB,
                        FOREIGN KEY(projectId) REFERENCES projects(id) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                """.trimIndent())
            }
        }

        val advancedManagement = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) = createExecutionTables(db)
        }

        val encryptedEnvironments = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) = EnvironmentManager.migrate(db)
        }

        val dependencyStates = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) = DependencyManager.migrate(db)
        }

        val diagnosticPid = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE server_runs ADD COLUMN launcherPid INTEGER")
                db.execSQL("ALTER TABLE server_runs ADD COLUMN launcherStartTicks INTEGER")
            }
        }

        val packageManagement = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) = PackageDao.migrate(db)
        }

        val resourceMonitoring = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) = MonitoringDao.migrate(db)
        }

        private fun createExecutionTables(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE server_runs (
                    id TEXT NOT NULL PRIMARY KEY, projectId TEXT NOT NULL, generation INTEGER NOT NULL,
                    startedAt INTEGER NOT NULL, endedAt INTEGER, uptimeMs INTEGER, port INTEGER NOT NULL,
                    exitCode INTEGER, reason TEXT, restartCount INTEGER NOT NULL, health TEXT, status TEXT NOT NULL,
                    FOREIGN KEY(projectId) REFERENCES projects(id) ON UPDATE NO ACTION ON DELETE CASCADE
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX index_server_runs_projectId_startedAt ON server_runs(projectId, startedAt)")
            db.execSQL("""
                CREATE TABLE server_intent (
                    projectId TEXT NOT NULL PRIMARY KEY, shouldRun INTEGER NOT NULL,
                    FOREIGN KEY(projectId) REFERENCES projects(id) ON UPDATE NO ACTION ON DELETE CASCADE
                )
            """.trimIndent())
        }

        val sourceControl = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) = GitDao.migrate(db)
        }

        val nativeMedia = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) = MediaDao.migrate(db)
        }

        fun open(context: Context) = Room.databaseBuilder(context, Store::class.java, "nodehost.db").addMigrations(addTunnels, advancedManagement, encryptedEnvironments, dependencyStates, diagnosticPid, packageManagement, resourceMonitoring, sourceControl, nativeMedia).build()
    }
}

fun JSONObject.toMap(): Map<String, Any?> = keys().asSequence().associateWith { jsonValue(get(it)) }

private fun jsonValue(value: Any): Any? = when (value) {
        JSONObject.NULL -> null
        is JSONObject -> value.toMap()
        is org.json.JSONArray -> (0 until value.length()).map { jsonValue(value.get(it)) }
        else -> value
}
