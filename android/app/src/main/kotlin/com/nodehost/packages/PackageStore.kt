package com.nodehost.packages

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase
import com.nodehost.ProjectRow

@Entity(tableName = "package_history",
    foreignKeys = [ForeignKey(entity = ProjectRow::class, parentColumns = ["id"], childColumns = ["projectId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("projectId", "startedAt")])
data class PackageHistoryRow(
    @PrimaryKey val id: String, val projectId: String, val startedAt: Long, val state: String, val record: String,
)

@Entity(tableName = "package_settings", primaryKeys = ["owner", "key"])
data class PackageSettingRow(val owner: String, val key: String, val value: String, val ciphertext: ByteArray? = null, val iv: ByteArray? = null)

@Dao
interface PackageDao {
    @Upsert fun put(row: PackageHistoryRow)
    @Upsert fun put(row: PackageSettingRow)
    @Query("SELECT * FROM package_history WHERE projectId = :project ORDER BY startedAt DESC LIMIT 100")
    fun history(project: String): List<PackageHistoryRow>
    @Query("SELECT * FROM package_history WHERE projectId = :project AND id = :id")
    fun history(project: String, id: String): PackageHistoryRow?
    @Query("DELETE FROM package_history WHERE projectId = :project AND id NOT IN (SELECT id FROM package_history WHERE projectId = :project ORDER BY startedAt DESC LIMIT 100)")
    fun cap(project: String)
    @Query("SELECT * FROM package_history WHERE state IN ('QUEUED','RUNNING','WAITING_FOR_SERVER_STOP','VALIDATING','VERIFYING','CANCELLING')")
    fun interrupted(): List<PackageHistoryRow>
    @Query("SELECT * FROM package_settings WHERE owner = :owner") fun settings(owner: String): List<PackageSettingRow>
    @Query("SELECT * FROM package_settings WHERE owner = :owner AND `key` = :key") fun setting(owner: String, key: String): PackageSettingRow?
    @Query("DELETE FROM package_settings WHERE owner = :owner AND `key` = :key") fun remove(owner: String, key: String)
    @Query("DELETE FROM package_settings WHERE owner = :owner") fun removeProject(owner: String)

    companion object {
        fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE package_history (
                    id TEXT NOT NULL PRIMARY KEY, projectId TEXT NOT NULL, startedAt INTEGER NOT NULL,
                    state TEXT NOT NULL, record TEXT NOT NULL,
                    FOREIGN KEY(projectId) REFERENCES projects(id) ON UPDATE NO ACTION ON DELETE CASCADE
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX index_package_history_projectId_startedAt ON package_history(projectId, startedAt)")
            db.execSQL("""
                CREATE TABLE package_settings (
                    owner TEXT NOT NULL, `key` TEXT NOT NULL, value TEXT NOT NULL, ciphertext BLOB, iv BLOB,
                    PRIMARY KEY(owner, `key`)
                )
            """.trimIndent())
        }
    }
}
