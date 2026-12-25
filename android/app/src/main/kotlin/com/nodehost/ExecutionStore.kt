package com.nodehost

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert

@Entity(
    tableName = "server_runs",
    foreignKeys = [ForeignKey(entity = ProjectRow::class, parentColumns = ["id"],
        childColumns = ["projectId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["projectId", "startedAt"])],
)
data class ServerRunRow(
    @PrimaryKey val id: String,
    val projectId: String,
    val generation: Long,
    val startedAt: Long,
    val endedAt: Long? = null,
    val uptimeMs: Long? = null,
    val port: Int,
    val exitCode: Int? = null,
    val reason: String? = null,
    val restartCount: Int,
    val health: String? = null,
    val status: String = "ACTIVE",
    val launcherPid: Int? = null,
    val launcherStartTicks: Long? = null,
) {
    fun snapshot() = mapOf(
        "id" to id, "projectId" to projectId, "generation" to generation, "startedAt" to startedAt,
        "endedAt" to endedAt, "uptimeMs" to uptimeMs, "port" to port, "exitCode" to exitCode,
        "reason" to reason, "restartCount" to restartCount, "health" to health, "status" to status,
        "launcherPid" to launcherPid, "launcherStartTicks" to launcherStartTicks,
    )
}

@Entity(
    tableName = "server_intent",
    foreignKeys = [ForeignKey(entity = ProjectRow::class, parentColumns = ["id"],
        childColumns = ["projectId"], onDelete = ForeignKey.CASCADE)],
)
data class ServerIntentRow(@PrimaryKey val projectId: String, val shouldRun: Boolean)

@Dao
interface ExecutionDao {
    @Insert fun begin(row: ServerRunRow)
    @Query("UPDATE server_runs SET endedAt = :ended, uptimeMs = :uptime, exitCode = :code, reason = :reason, status = :status WHERE id = :id")
    fun finish(id: String, ended: Long, uptime: Long, code: Int?, reason: String, status: String)
    @Query("UPDATE server_runs SET launcherPid = :pid, launcherStartTicks = :ticks WHERE id = :id")
    fun diagnosticPid(id: String, pid: Int, ticks: Long?)

    @Query("UPDATE server_runs SET health = :health WHERE id = :id")
    fun health(id: String, health: String)
    @Query("UPDATE server_runs SET endedAt = :now, status = 'INTERRUPTED', reason = 'supervisor_terminated' WHERE endedAt IS NULL")
    fun endInterrupted(now: Long)
    @Query("SELECT * FROM server_runs WHERE projectId = :id ORDER BY startedAt DESC LIMIT :limit")
    fun history(id: String, limit: Int): List<ServerRunRow>
    @Query("DELETE FROM server_runs WHERE projectId = :id AND endedAt IS NOT NULL AND endedAt < :before")
    fun clear(id: String, before: Long): Int
    @Query("DELETE FROM server_runs WHERE endedAt IS NOT NULL AND endedAt < :before")
    fun prune(before: Long)
    @Query("DELETE FROM server_runs WHERE id IN (SELECT id FROM server_runs WHERE projectId = :projectId AND endedAt IS NOT NULL ORDER BY startedAt DESC, id LIMIT -1 OFFSET 500)")
    fun capCompleted(projectId: String)
    @Upsert fun setIntent(row: ServerIntentRow)
    @Query("UPDATE server_intent SET shouldRun = 0")
    fun resetIntents()
}
