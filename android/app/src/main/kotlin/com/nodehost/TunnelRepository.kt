package com.nodehost

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Entity(
    tableName = "tunnels",
    foreignKeys = [ForeignKey(
        entity = ProjectRow::class, parentColumns = ["id"], childColumns = ["projectId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class TunnelRow(
    @PrimaryKey val projectId: String,
    val enabled: Boolean,
    val mode: String,
    val hostname: String?,
    val accessProtected: Boolean,
    val tokenCiphertext: ByteArray?,
    val tokenIv: ByteArray?,
) {
    fun config() = TunnelConfig(enabled, mode, hostname, accessProtected)
}

@Dao interface TunnelDao {
    @Query("SELECT * FROM tunnels WHERE projectId = :id") fun get(id: String): TunnelRow?
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun put(row: TunnelRow)
    @Query("DELETE FROM tunnels WHERE projectId = :id") fun remove(id: String)
}

class TunnelRepository(private val dao: TunnelDao) {
    fun get(id: String) = dao.get(id)

    fun save(id: String, config: TunnelConfig, newToken: String?) {
        val old = dao.get(id)
        var ciphertext = old?.tokenCiphertext?.takeIf { config.mode == "named" }
        var iv = old?.tokenIv?.takeIf { config.mode == "named" }
        if (newToken != null) {
            require(config.mode == "named" && newToken.length in 32..8192 &&
                newToken.matches(Regex("[A-Za-z0-9_+/=-]+"))) { "Enter a valid connector token." }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
            cipher.updateAAD(id.toByteArray())
            ciphertext = cipher.doFinal(newToken.toByteArray())
            iv = cipher.iv
        }
        require(config.mode != "named" || ciphertext != null) { "Enter a connector token." }
        dao.put(TunnelRow(id, config.enabled, config.mode, config.hostname, config.accessProtected, ciphertext, iv))
    }

    fun token(row: TunnelRow): ByteArray {
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, requireNotNull(row.tokenIv)))
            cipher.updateAAD(row.projectId.toByteArray())
            cipher.doFinal(requireNotNull(row.tokenCiphertext))
        }.getOrElse { throw IllegalStateException("Connector token unavailable. Enter the token again.") }
    }

    fun remove(id: String) = dao.remove(id)

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "Missing connector token key" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    private companion object {
        const val ALIAS = "nodehost-tunnel-tokens-v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
