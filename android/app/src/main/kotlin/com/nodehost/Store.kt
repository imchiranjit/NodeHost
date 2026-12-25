package com.nodehost

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject

@Entity(tableName = "projects")
data class ProjectRow(@PrimaryKey val id: String, val configuration: String)
@Dao interface ProjectDao {
    @Query("SELECT * FROM projects ORDER BY rowid DESC") fun all(): List<ProjectRow>
    @Query("SELECT * FROM projects WHERE id = :id") fun get(id: String): ProjectRow?
    @Upsert fun put(row: ProjectRow)
    @Query("DELETE FROM projects WHERE id = :id") fun remove(id: String)
}
@Database(entities = [ProjectRow::class, TunnelRow::class], version = 2, exportSchema = false)
abstract class Store : RoomDatabase() {
    abstract fun projects(): ProjectDao
    abstract fun tunnels(): TunnelDao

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

        fun open(context: Context) = Room.databaseBuilder(context, Store::class.java, "nodehost.db").addMigrations(addTunnels).build()
    }
}

fun JSONObject.toMap(): Map<String, Any?> = keys().asSequence().associateWith { key ->
    when (val value = get(key)) {
        JSONObject.NULL -> null
        is JSONObject -> value.toMap()
        is org.json.JSONArray -> (0 until value.length()).map { value.get(it) }
        else -> value
    }
}
