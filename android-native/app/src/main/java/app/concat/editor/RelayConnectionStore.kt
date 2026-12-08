package app.concat.editor

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Opt-in device-only storage. Neither the raw token nor the key is in backups or logs. */
internal class RelayConnectionStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir,"concat-relay-v1"))
    private val alias = "concat-relay-connection-v1"
    private val aad = "Concat relay v1".toByteArray(Charsets.UTF_8)
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(create: Boolean): SecretKey {
        val ks = store()
        (ks.getKey(alias,null) as? SecretKey)?.let { return it }
        require(create) { "Saved connection key unavailable" }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return gen.generateKey()
    }
    fun exists() = file.baseFile.exists()
    fun save(endpoint: String, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key(true))
        cipher.updateAAD(aad)
        val encoded = cipher.doFinal(JSONObject().put("endpoint",endpoint).put("token",token).toString().toByteArray(Charsets.UTF_8))
        val record = JSONObject().put("iv",Base64.encodeToString(cipher.iv,Base64.NO_WRAP))
            .put("data",Base64.encodeToString(encoded,Base64.NO_WRAP)).toString().toByteArray(Charsets.UTF_8)
        val out = file.startWrite()
        try { out.write(record); file.finishWrite(out) }
        catch (e: Exception) { file.failWrite(out); throw e }
    }
    fun load(): Pair<String,String>? {
        if (!exists()) return null
        val bytes = file.readFully()
        require(bytes.size<=8192)
        val record = JSONObject(String(bytes,Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,Base64.decode(record.getString("iv"),Base64.NO_WRAP)))
        cipher.updateAAD(aad)
        val value = JSONObject(String(cipher.doFinal(Base64.decode(record.getString("data"),Base64.NO_WRAP)),Charsets.UTF_8))
        return value.getString("endpoint") to value.getString("token")
    }
    fun clear() {
        file.delete()
        runCatching { store().deleteEntry(alias) }
    }
}
