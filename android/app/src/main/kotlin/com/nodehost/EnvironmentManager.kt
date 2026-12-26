package com.nodehost

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Query
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Entity(
    tableName = "environment_profiles",
    foreignKeys = [ForeignKey(entity = ProjectRow::class, parentColumns = ["id"],
        childColumns = ["projectId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["projectId", "name"], unique = true)],
)
data class EnvironmentProfileRow(
    @androidx.room.PrimaryKey val id: String, val projectId: String, val name: String, val active: Boolean,
)

@Entity(
    tableName = "environment_variables",
    primaryKeys = ["profileId", "name"],
    foreignKeys = [ForeignKey(entity = EnvironmentProfileRow::class, parentColumns = ["id"],
        childColumns = ["profileId"], onDelete = ForeignKey.CASCADE)],
)
data class EnvironmentVariableRow(val profileId: String, val name: String, val value: ByteArray, val iv: ByteArray?)

@Dao
interface EnvironmentDao {
    @Query("SELECT * FROM environment_profiles WHERE projectId = :project ORDER BY name")
    fun profiles(project: String): List<EnvironmentProfileRow>
    @Query("SELECT * FROM environment_variables WHERE profileId = :profile ORDER BY name")
    fun variables(profile: String): List<EnvironmentVariableRow>
    @Upsert fun put(profile: EnvironmentProfileRow)
    @Upsert fun put(variable: EnvironmentVariableRow)
    @Query("DELETE FROM environment_profiles WHERE id = :profile") fun deleteProfile(profile: String)
    @Query("DELETE FROM environment_variables WHERE profileId = :profile AND name = :name")
    fun deleteVariable(profile: String, name: String)
    @Query("UPDATE environment_profiles SET active = id = :profile WHERE projectId = :project")
    fun activate(project: String, profile: String)
}

internal object EnvironmentSecrets {
    private const val alias = "nodehost-environment-v1"

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun aad(profile: String, name: String) = "$profile:$name".toByteArray()

    @Synchronized
    fun encode(profile: String, name: String, value: String, secret: Boolean): EnvironmentVariableRow {
        if (!secret) return EnvironmentVariableRow(profile, name, value.toByteArray(), null)
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            try {
                cipher.init(Cipher.ENCRYPT_MODE, key(true))
            } catch (_: KeyPermanentlyInvalidatedException) {
                // Old values already cannot be decrypted. Re-entering a value creates a usable key.
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
                cipher.init(Cipher.ENCRYPT_MODE, key(true))
            }
            cipher.updateAAD(aad(profile, name))
            EnvironmentVariableRow(profile, name, cipher.doFinal(value.toByteArray()), cipher.iv)
        }.getOrElse { throw IllegalStateException("KEYSTORE_UNAVAILABLE: Unlock the device and retry saving the value") }
    }

    fun decode(row: EnvironmentVariableRow): String {
        if (row.iv == null) return row.value.toString(Charsets.UTF_8)
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, row.iv))
            cipher.updateAAD(aad(row.profileId, row.name))
            cipher.doFinal(row.value).toString(Charsets.UTF_8)
        }.getOrElse { throw IllegalStateException("SECRET_UNAVAILABLE: Unlock the device or re-enter ${row.name} in Environment") }
    }
}

class EnvironmentManager(private val store: Store) {
    private val dao = store.environment()

    private fun profiles(project: String): List<EnvironmentProfileRow> {
        requireNotNull(store.projects().get(project)) { "PROJECT_NOT_FOUND: Project not found" }
        return dao.profiles(project).ifEmpty {
            listOf(EnvironmentProfileRow(UUID.randomUUID().toString(), project, "Default", true).also(dao::put))
        }
    }

    private fun profile(project: String, id: Any?) = requireNotNull(profiles(project).firstOrNull {
        if (id == null) it.active else it.id == id
    }) { "PROFILE_NOT_FOUND: Environment profile not found" }

    fun command(method: String, project: String, args: Map<*, *>): Any? {
        if (method == "listProfiles") return profiles(project).map { row ->
            mapOf("id" to row.id, "name" to row.name, "active" to row.active, "variables" to dao.variables(row.id).map {
                mapOf("name" to it.name, "secret" to (it.iv != null),
                    "value" to if (it.iv == null) EnvironmentSecrets.decode(it) else null)
            })
        }
        if (method == "createProfile") {
            val existing = profiles(project)
            require(existing.size < 20) { "INVALID_CONFIG: Environment profile limit reached" }
            val name = profileName(args)
            require(existing.none { it.name == name }) { "INVALID_CONFIG: Profile name is already used" }
            return UUID.randomUUID().toString().also { dao.put(EnvironmentProfileRow(it, project, name, false)) }
        }
        val p = profile(project, args["profileId"])
        return when (method) {
            "updateProfile" -> {
                val name = profileName(args)
                require(dao.profiles(project).none { it.id != p.id && it.name == name }) { "INVALID_CONFIG: Profile name is already used" }
                dao.put(p.copy(name = name))
            }
            "deleteProfile" -> {
                require(!p.active) { "INVALID_STATE: Select a different active profile before deleting this one" }
                dao.deleteProfile(p.id)
            }
            "setActiveProfile" -> dao.activate(project, p.id)
            "setVariable" -> {
                val name = args["name"] as? String ?: ""
                val value = args["value"] as? String ?: throw IllegalArgumentException("INVALID_CONFIG: Supply a value")
                save(p.id, mapOf(name to value), args["secret"] == true)
            }
            "deleteVariable" -> dao.deleteVariable(p.id, args["name"] as? String ?: "")
            "revealVariable" -> {
                require(args["confirmed"] == true) { "CONFIRMATION_REQUIRED: Confirm secret reveal" }
                EnvironmentSecrets.decode(requireNotNull(dao.variables(p.id).firstOrNull { it.name == args["name"] }))
            }
            "export" -> dao.variables(p.id).filter { it.iv == null }.associate { it.name to EnvironmentSecrets.decode(it) }
            "import" -> save(p.id, parseDotEnv(args["text"] as? String ?: ""), args["secret"] != false)
            else -> throw IllegalArgumentException("UNKNOWN_METHOD: Unknown environment method")
        }
    }

    fun load(project: String): Map<String, String> = dao.variables(profile(project, null).id)
        .associate { it.name to EnvironmentSecrets.decode(it) }

    fun loadNamed(project: String): Pair<String, Map<String, String>> {
        val active = profile(project, null)
        return active.name to dao.variables(active.id).associate { it.name to EnvironmentSecrets.decode(it) }
    }

    fun saveLegacy(project: String, legacy: JSONObject?) {
        if (legacy == null || legacy.length() == 0) return
        save(profile(project, null).id, legacy.keys().asSequence().associateWith(legacy::getString), true)
    }

    private fun save(profile: String, values: Map<String, String>, secret: Boolean) {
        val old = dao.variables(profile).map { it.name }.toSet()
        require((old + values.keys).size <= 128)
        store.runInTransaction {
            values.forEach { (name, value) ->
                validateVariable(name, value)
                dao.put(EnvironmentSecrets.encode(profile, name, value, secret))
            }
        }
    }

    private fun profileName(args: Map<*, *>): String = (args["name"] as? String).orEmpty().trim().also {
        require(it.length in 1..60) { "INVALID_CONFIG: Supply a profile name" }
    }

    companion object {
        fun validateVariable(name: String, value: String) {
            require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")) &&
                name !in setOf("PORT", "HOST", "PATH", "HOME", "TMPDIR", "LD_PRELOAD", "LD_LIBRARY_PATH", "NODE_OPTIONS",
                    "NODE_PATH", "ENV", "BASH_ENV", "NODEHOST_REPORT_LAUNCHER_PID") && !name.startsWith("npm_config_", ignoreCase = true)) {
                "INVALID_CONFIG: Reserved or invalid environment key"
            }
            require(value.length <= 8192 && '\u0000' !in value) { "INVALID_CONFIG: Invalid environment value" }
        }

        fun parseDotEnv(text: String): Map<String, String> {
            require(text.length <= 262144) { "INVALID_CONFIG: Environment import is too large" }
            val result = linkedMapOf<String, String>()
            text.lineSequence().forEachIndexed { index, raw ->
                val line = raw.trim().removePrefix("export ")
                if (line.isBlank() || line.startsWith("#")) return@forEachIndexed
                val split = line.indexOf('=')
                require(split > 0) { "INVALID_CONFIG: Expected KEY=value on line ${index + 1}" }
                val name = line.substring(0, split).trim()
                val literal = line.substring(split + 1).trim()
                val value = if (literal.startsWith('"') || literal.startsWith('\'')) {
                    require(literal.length >= 2 && literal.last() == literal.first()) {
                        "INVALID_CONFIG: Unclosed quote on line ${index + 1}"
                    }
                    literal.substring(1, literal.length - 1)
                } else literal.substringBefore(" #").trimEnd()
                validateVariable(name, value)
                result[name] = value
            }
            return result
        }

        fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE environment_profiles (
                    id TEXT NOT NULL PRIMARY KEY, projectId TEXT NOT NULL, name TEXT NOT NULL, active INTEGER NOT NULL,
                    FOREIGN KEY(projectId) REFERENCES projects(id) ON UPDATE NO ACTION ON DELETE CASCADE
                )
            """.trimIndent())
            db.execSQL("CREATE UNIQUE INDEX index_environment_profiles_projectId_name ON environment_profiles(projectId, name)")
            db.execSQL("""
                CREATE TABLE environment_variables (
                    profileId TEXT NOT NULL, name TEXT NOT NULL, value BLOB NOT NULL, iv BLOB,
                    PRIMARY KEY(profileId, name),
                    FOREIGN KEY(profileId) REFERENCES environment_profiles(id) ON UPDATE NO ACTION ON DELETE CASCADE
                )
            """.trimIndent())
            db.query("PRAGMA secure_delete=ON").use { it.moveToFirst() }
            val projects = db.query("SELECT id FROM projects").use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            for (project in projects) {
                val config = db.query("SELECT configuration FROM projects WHERE id = ?", arrayOf(project)).use { cursor ->
                    check(cursor.moveToFirst())
                    JSONObject(cursor.getString(0))
                }
                val profile = UUID.randomUUID().toString()
                db.execSQL("INSERT INTO environment_profiles VALUES (?, ?, 'Default', 1)", arrayOf(profile, project))
                val legacy = config.optJSONObject("environment")
                legacy?.keys()?.forEach { name ->
                    val row = EnvironmentSecrets.encode(profile, name, legacy.getString(name), true)
                    db.execSQL("INSERT INTO environment_variables VALUES (?, ?, ?, ?)", arrayOf(profile, name, row.value, row.iv))
                }
                config.remove("environment")
                db.execSQL("UPDATE projects SET configuration = ? WHERE id = ?", arrayOf(config.toString(), project))
            }
        }
    }
}
