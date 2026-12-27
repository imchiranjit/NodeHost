package com.nodehost.media

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "media_jobs")
data class MediaJobRow(
    @PrimaryKey val id: String,
    val projectId: String?,
    val operation: String,
    val request: String,
    val state: String,
    val createdAt: Long,
    val startedAt: Long? = null,
    val endedAt: Long? = null,
    val exitCode: Int? = null,
    val errorCode: String? = null,
    val message: String? = null,
    val output: String? = null,
)

@Entity(tableName = "media_inputs")
data class MediaInputRow(
    @PrimaryKey val id: String,
    val name: String,
    val bytes: Long,
    val createdAt: Long,
) {
    fun wire() = mapOf("id" to id, "name" to name, "bytes" to bytes, "createdAt" to createdAt)
}

@Dao
interface MediaDao {
    @Insert fun insertJob(row: MediaJobRow)
    @Update fun updateJob(row: MediaJobRow)
    @Query("SELECT * FROM media_jobs WHERE id = :id") fun job(id: String): MediaJobRow?
    @Query("SELECT * FROM media_jobs ORDER BY createdAt DESC LIMIT 100") fun jobs(): List<MediaJobRow>
    @Query("SELECT * FROM media_jobs WHERE state = 'COMPLETED' AND output IS NOT NULL ORDER BY createdAt DESC LIMIT 100")
    fun outputs(): List<MediaJobRow>
    @Query("SELECT COUNT(*) FROM media_jobs WHERE state = 'COMPLETED' AND output IS NOT NULL")
    fun outputCount(): Int
    @Query("UPDATE media_jobs SET output = NULL WHERE id = :id") fun clearOutput(id: String)
    @Query("UPDATE media_jobs SET state = 'INTERRUPTED', endedAt = :now WHERE endedAt IS NULL")
    fun reconcile(now: Long)
    @Query("DELETE FROM media_jobs WHERE output IS NULL AND endedAt IS NOT NULL AND id NOT IN (SELECT id FROM media_jobs ORDER BY createdAt DESC LIMIT 100)")
    fun prune()
    @Insert fun insertInput(row: MediaInputRow)
    @Query("SELECT * FROM media_inputs WHERE id = :id") fun input(id: String): MediaInputRow?
    @Query("SELECT * FROM media_inputs ORDER BY createdAt DESC LIMIT 100") fun inputs(): List<MediaInputRow>
    @Query("DELETE FROM media_inputs WHERE id = :id") fun removeInput(id: String)

    companion object {
        fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE media_jobs (
                   id TEXT NOT NULL PRIMARY KEY, projectId TEXT, operation TEXT NOT NULL, request TEXT NOT NULL,
                   state TEXT NOT NULL, createdAt INTEGER NOT NULL, startedAt INTEGER, endedAt INTEGER,
                   exitCode INTEGER, errorCode TEXT, message TEXT, output TEXT
                )""",
            )
            db.execSQL(
                """CREATE TABLE media_inputs (
                   id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, bytes INTEGER NOT NULL, createdAt INTEGER NOT NULL
                )""",
            )
        }
    }
}
