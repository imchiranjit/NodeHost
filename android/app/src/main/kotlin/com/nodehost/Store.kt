package com.nodehost

import android.content.Context
import androidx.room.*
import org.json.JSONObject

@Entity(tableName = "projects")
data class ProjectRow(@PrimaryKey val id: String, val configuration: String)
@Dao interface ProjectDao {
    @Query("SELECT * FROM projects ORDER BY rowid DESC") fun all(): List<ProjectRow>
    @Query("SELECT * FROM projects WHERE id = :id") fun get(id: String): ProjectRow?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(row: ProjectRow)
    @Query("DELETE FROM projects WHERE id = :id") fun remove(id: String)
}
@Database(entities = [ProjectRow::class], version = 1, exportSchema = false)
abstract class Store : RoomDatabase() {
    abstract fun projects(): ProjectDao
    companion object {
        fun open(context: Context) = Room.databaseBuilder(context, Store::class.java, "nodehost.db").build()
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
