package com.nodehost.git

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase
import com.nodehost.EnvironmentSecrets
import com.nodehost.EnvironmentVariableRow
import com.nodehost.ProjectRow
import java.util.Base64
import java.util.UUID

@Entity(tableName = "git_operations",
    foreignKeys = [ForeignKey(entity = ProjectRow::class, parentColumns = ["id"], childColumns = ["projectId"],
        onDelete = ForeignKey.CASCADE)],
    indices = [Index("projectId", "startedAt")])
data class GitOperationRow(
    @PrimaryKey val id: String, val projectId: String?, val startedAt: Long,
    val state: String, val record: String,
)

@Entity(tableName = "git_credentials")
data class GitCredentialRow(@PrimaryKey val id: String, val scope: String, val username: String,
                            val ciphertext: ByteArray, val iv: ByteArray)

@Dao
interface GitDao {
    @Upsert fun save(row: GitOperationRow)
    @Upsert fun save(row: GitCredentialRow)
    @Query("SELECT * FROM git_operations WHERE projectId IS :project ORDER BY startedAt DESC LIMIT 100")
    fun history(project: String?): List<GitOperationRow>
    @Query("SELECT * FROM git_operations WHERE state IN ('QUEUED','RUNNING','STOPPING_SERVER','CANCELLING')")
    fun interrupted(): List<GitOperationRow>
    @Query("SELECT * FROM git_operations WHERE id = :id")
    fun job(id: String): GitOperationRow?
    @Query("DELETE FROM git_operations WHERE projectId IS :project AND id NOT IN (SELECT id FROM git_operations WHERE projectId IS :project ORDER BY startedAt DESC LIMIT 100)")
    fun prune(project: String?)
    @Query("SELECT * FROM git_credentials WHERE id = :id")
    fun credential(id: String): GitCredentialRow?
    @Query("SELECT * FROM git_credentials WHERE scope = :scope ORDER BY username LIMIT 100")
    fun credentials(scope: String): List<GitCredentialRow>
    @Query("DELETE FROM git_credentials WHERE id = :id")
    fun deleteCredential(id: String)

    companion object {
        fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE git_operations (
                    id TEXT NOT NULL PRIMARY KEY, projectId TEXT, startedAt INTEGER NOT NULL,
                    state TEXT NOT NULL, record TEXT NOT NULL,
                    FOREIGN KEY(projectId) REFERENCES projects(id) ON DELETE CASCADE ON UPDATE NO ACTION
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX index_git_operations_projectId_startedAt ON git_operations(projectId, startedAt)")
            db.execSQL("""
                CREATE TABLE git_credentials (
                    id TEXT NOT NULL PRIMARY KEY, scope TEXT NOT NULL, username TEXT NOT NULL,
                    ciphertext BLOB NOT NULL, iv BLOB NOT NULL
                )
            """.trimIndent())
        }
    }
}

internal class GitCredentials(private val dao: GitDao) {
    fun configure(args: Map<*, *>): Map<String, Any?> {
        val scope = GitPolicy.url(args["url"])
        val username = args.string("username", 128)
        if (!USER.matches(username)) gitError("GIT_AUTH_FAILED", "Enter a valid HTTPS username.")
        val id = if (args["credentialRef"] == null) UUID.randomUUID().toString() else
            find(args["credentialRef"])?.takeIf { it.scope == scope }?.id
                ?: gitError("GIT_AUTH_REQUIRED", "Replacement must match the original repository URL.")
        return view(save(id, scope, username, token(args["token"])))
    }

    fun list(url: Any?) = dao.credentials(GitPolicy.url(url)).map(::view)

    fun remove(args: Map<*, *>) {
        args.confirm()
        val row = find(args["credentialRef"]) ?: gitError("GIT_AUTH_REQUIRED", "Select an existing credential.")
        dao.deleteCredential(row.id)
    }

    fun account() = dao.credential(ACCOUNT)
    fun connect(login: String, token: String) = view(save(ACCOUNT, "https://api.github.com/", login, token))
    fun disconnect() = dao.deleteCredential(ACCOUNT)

    fun token(value: Any?): String = (value as? String)?.takeIf { TOKEN.matches(it) }
        ?: gitError("GIT_AUTH_FAILED", "Enter a supported personal access token or HTTPS password.")

    fun read(row: GitCredentialRow): String = runCatching {
        EnvironmentSecrets.decode(EnvironmentVariableRow("git:${row.id}", "${row.scope}:${row.username}", row.ciphertext, row.iv))
    }.getOrElse { gitError("GIT_AUTH_REQUIRED", "Unlock the device or replace the stored credential.") }

    fun header(url: String, reference: Any?): Map<String, String> {
        if (reference == null) return emptyMap()
        val ref = reference as? String ?: gitError("GIT_AUTH_REQUIRED", "Select a valid scoped credential.")
        val (username, password) = if (ref.startsWith("github:")) {
            val scope = url.removePrefix("https://github.com/").removeSuffix(".git").lowercase()
            if (!url.startsWith("https://github.com/") || ref != "github:$scope")
                gitError("GIT_AUTH_REQUIRED", "The GitHub credential selection does not match this repository.")
            "x-access-token" to read(account() ?: gitError("GITHUB_AUTH_REQUIRED", "Connect a GitHub account first."))
        } else {
            val row = find(ref)
            if (row == null || row.scope != url)
                gitError("GIT_AUTH_REQUIRED", "Select a credential scoped to this exact repository URL.")
            row.username to read(row)
        }
        val encoded = Base64.getEncoder().encodeToString("$username:$password".toByteArray())
        return mapOf("http.$url.extraHeader" to "Authorization: Basic $encoded")
    }

    private fun find(value: Any?): GitCredentialRow? = (value as? String)?.let {
        if (runCatching { UUID.fromString(it).toString() }.getOrNull() == it) dao.credential(it) else null
    }

    private fun save(id: String, scope: String, username: String, token: String): GitCredentialRow {
        val encrypted = EnvironmentSecrets.encode("git:$id", "$scope:$username", token, true)
        return GitCredentialRow(id, scope, username, encrypted.value, requireNotNull(encrypted.iv)).also(dao::save)
    }

    private fun view(row: GitCredentialRow) = mapOf("credentialRef" to row.id, "url" to row.scope,
        "username" to row.username, "token" to "••••••••")

    companion object {
        private const val ACCOUNT = "@github"
        private val USER = Regex("[A-Za-z0-9_.@-]{1,128}")
        private val TOKEN = Regex("[A-Za-z0-9._~+/=:-]{8,2048}")
    }
}
