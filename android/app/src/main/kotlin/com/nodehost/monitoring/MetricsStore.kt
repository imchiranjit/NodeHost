package com.nodehost.monitoring

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase
import com.nodehost.Store
import java.util.concurrent.TimeUnit

@Entity(tableName = "monitor_points", primaryKeys = ["tier", "project", "generation", "role", "metric", "time", "source", "quality"])
data class MetricPoint(
    val tier: Int, val project: String, val generation: Long, val role: String, val metric: String,
    val time: Long, val source: String, val quality: String, val unit: String,
    val minimum: Double?, val maximum: Double?, val total: Double, val count: Int, val missing: Int,
)

@Entity(tableName = "monitor_alerts")
data class ResourceAlert(
    @PrimaryKey val id: String, val project: String, val generation: Long?, val type: String,
    val severity: String, val value: Double?, val threshold: Double?, val durationMs: Long,
    val timestampMs: Long, val status: String, val recommendation: String, val action: String,
) {
    internal fun wire() = mapOf("id" to id, "projectId" to project.ifEmpty { null }, "processGeneration" to generation,
        "type" to type, "severity" to severity, "value" to value, "threshold" to threshold, "durationMs" to durationMs,
        "timestampMs" to timestampMs, "status" to status, "recommendation" to recommendation, "action" to action)
}

@Dao
interface MonitoringDao {
    @Upsert fun points(rows: List<MetricPoint>)
    @Query("""SELECT * FROM monitor_points WHERE tier = :tier AND project = :project AND generation = :generation
        AND role = :role AND metric = :metric AND time = :time AND source = :source AND quality = :quality""")
    fun point(tier: Int, project: String, generation: Long, role: String, metric: String, time: Long, source: String, quality: String): MetricPoint?
    @Query("""SELECT * FROM monitor_points WHERE tier = :tier AND time >= :since
        AND (:project IS NULL OR project = :project) AND (:metric IS NULL OR metric = :metric)
        AND (:includeDevice OR project != '') AND (:role IS NULL OR role = :role)
        ORDER BY time DESC, project, generation, role, metric, source, quality LIMIT :limit OFFSET :offset""")
    fun history(tier: Int, since: Long, project: String?, metric: String?, includeDevice: Boolean, role: String?,
                limit: Int, offset: Int = 0): List<MetricPoint>
    @Query("DELETE FROM monitor_points WHERE tier = :tier AND time < :before") fun prune(tier: Int, before: Long)
    @Query("""DELETE FROM monitor_points WHERE rowid IN
        (SELECT rowid FROM monitor_points WHERE tier = :tier ORDER BY time DESC LIMIT -1 OFFSET :cap)""")
    fun cap(tier: Int, cap: Int)
    @Query("DELETE FROM monitor_points") fun clear()
    @Query("DELETE FROM monitor_points WHERE project = :project") fun removeProject(project: String)
    @Insert fun alert(alert: ResourceAlert)
    @Query("SELECT * FROM monitor_alerts WHERE (:project IS NULL OR project = :project) ORDER BY timestampMs DESC LIMIT 200")
    fun alerts(project: String?): List<ResourceAlert>
    @Query("UPDATE monitor_alerts SET status = :status WHERE id = :id") fun alertStatus(id: String, status: String): Int
    @Query("DELETE FROM monitor_alerts WHERE rowid IN (SELECT rowid FROM monitor_alerts ORDER BY timestampMs DESC LIMIT -1 OFFSET 400)")
    fun capAlerts()
    @Query("DELETE FROM monitor_alerts WHERE (:project IS NULL OR project = :project)") fun clearAlerts(project: String?)
    @Query("SELECT EXISTS(SELECT 1 FROM projects WHERE id = :id)") fun projectExists(id: String): Boolean

    companion object {
        fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""CREATE TABLE monitor_points (
                tier INTEGER NOT NULL, project TEXT NOT NULL, generation INTEGER NOT NULL,
                role TEXT NOT NULL, metric TEXT NOT NULL, time INTEGER NOT NULL, source TEXT NOT NULL,
                quality TEXT NOT NULL, unit TEXT NOT NULL, minimum REAL, maximum REAL, total REAL NOT NULL,
                count INTEGER NOT NULL, missing INTEGER NOT NULL,
                PRIMARY KEY(tier, project, generation, role, metric, time, source, quality))""")
            db.execSQL("""CREATE TABLE monitor_alerts (
                id TEXT NOT NULL PRIMARY KEY, project TEXT NOT NULL, generation INTEGER, type TEXT NOT NULL,
                severity TEXT NOT NULL, value REAL, threshold REAL, durationMs INTEGER NOT NULL,
                timestampMs INTEGER NOT NULL, status TEXT NOT NULL, recommendation TEXT NOT NULL, action TEXT NOT NULL)""")
        }
    }
}

internal class MetricsRepository(private val store: Store) {
    val dao = store.monitoring()
    private val buffer = ArrayDeque<MetricPoint>()
    private var nextFlush = 0L
    private var nextPrune = 0L

    fun record(project: String, generation: Long, role: String, time: Long, values: Map<String, Metric>) {
        for ((name, metric) in values) {
            if (name !in historical) continue
            val value = (metric.value as? Number)?.toDouble()?.takeIf { it.isFinite() && metric.quality != "STALE" }
            if (buffer.size >= 1500) buffer.removeFirst()
            buffer.addLast(MetricPoint(0, project, generation, role, name, time, metric.source, metric.quality,
                metric.unit, value, value, value ?: 0.0, if (value == null) 0 else 1, if (value == null) 1 else 0))
        }
    }

    fun flush(elapsed: Long, wall: Long, days: Int, cap: Int, force: Boolean = false) {
        if (!force && elapsed < nextFlush && buffer.size < 750) return
        nextFlush = elapsed + 30_000
        if (buffer.isEmpty() && !force) return
        val raw = buffer.toList()
        store.runInTransaction {
            val live = raw.map { it.project }.distinct().filter { it.isEmpty() || dao.projectExists(it) }.toSet()
            val rows = raw.filter { it.project in live }
            dao.points(rows)
            for ((tier, width) in listOf(1 to 60_000L, 2 to 900_000L)) {
                val grouped = rows.groupBy { point ->
                    point.copy(tier = tier, time = point.time / width * width, minimum = null, maximum = null,
                        total = 0.0, count = 0, missing = 0)
                }
                dao.points(grouped.map { (key, values) ->
                    val old = dao.point(tier, key.project, key.generation, key.role, key.metric, key.time, key.source, key.quality)
                    (values + listOfNotNull(old)).fold(key, ::merge)
                })
            }
            if (elapsed >= nextPrune || force) {
                dao.prune(0, wall - 3_600_000)
                dao.prune(1, wall - TimeUnit.DAYS.toMillis(1))
                dao.prune(2, wall - TimeUnit.DAYS.toMillis(days.toLong()))
                dao.cap(0, cap * 55 / 100)
                dao.cap(1, cap * 30 / 100)
                dao.cap(2, cap * 15 / 100)
                nextPrune = elapsed + 60_000
            }
        }
        buffer.clear()
    }

    fun pending(since: Long, project: String?, metric: String?, includeDevice: Boolean, role: String?): List<MetricPoint> =
        buffer.filter { it.time >= since && (includeDevice || it.project.isNotEmpty()) &&
            (project == null || it.project == project) && (metric == null || it.metric == metric) &&
            (role == null || it.role == role) }

    fun clear() { buffer.clear(); dao.clear() }
    fun remove(project: String) {
        buffer.removeAll { it.project == project }
        dao.removeProject(project)
        dao.clearAlerts(project)
    }

    companion object {
        val historical = setOf("cpuPercent", "cpuCapacityPercent", "memoryRssBytes", "memoryPssBytes",
            "nodeHeapUsed", "nodeEventLoopP99Ms", "healthResponseMs", "uidDownloadRate", "uidUploadRate",
            "tunnelConnections", "tunnelReconnectEpisodes", "availableRamBytes", "availableDiskBytes", "batteryPercent")
        fun merge(a: MetricPoint, b: MetricPoint) = a.copy(
            minimum = listOfNotNull(a.minimum, b.minimum).minOrNull(),
            maximum = listOfNotNull(a.maximum, b.maximum).maxOrNull(),
            total = a.total + b.total, count = a.count + b.count, missing = a.missing + b.missing,
        )

        fun wire(point: MetricPoint, aggregation: String) = with(point) {
            mapOf("projectId" to project.ifEmpty { null }, "processGeneration" to generation.takeIf { project.isNotEmpty() },
                "processType" to role, "metric" to metric, "timestampMs" to time, "source" to source, "quality" to quality,
                "unit" to unit, "min" to minimum, "max" to maximum, "average" to (total / count).takeIf { count > 0 },
                "value" to when (aggregation) {
                    "MINIMUM" -> minimum
                    "MAXIMUM" -> maximum
                    else -> (total / count).takeIf { count > 0 }
                }, "validCount" to count, "missingCount" to missing)
        }
    }
}
