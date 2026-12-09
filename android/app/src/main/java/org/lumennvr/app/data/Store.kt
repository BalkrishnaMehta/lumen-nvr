package org.lumennvr.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Saves the workspace to app-private storage with an atomic rename, like the desktop app. */
class SettingsStore(context: Context) {
    private val file = File(context.filesDir, "workspace.json")

    fun load(): Settings = runCatching {
        if (file.exists()) Settings.fromJson(JSONObject(file.readText())) else Settings()
    }.getOrElse { Settings() }

    @Synchronized
    fun save(settings: Settings) {
        val temporary = File(file.parentFile, ".workspace.${System.nanoTime()}.tmp")
        temporary.writeText(settings.toJson().toString(2))
        if (!temporary.renameTo(file)) {
            file.delete()
            if (!temporary.renameTo(file)) {
                temporary.delete()
                error("Could not save the workspace")
            }
        }
    }
}

/**
 * Keeps device passwords encrypted with an AES-GCM key held in the Android Keystore.
 * This takes the place of Windows Credential Manager and Linux Secret Service.
 */
class CredentialStore(context: Context) {
    private val prefs = context.getSharedPreferences("credentials", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    fun setPassword(deviceId: String, password: String) {
        if (password.isEmpty()) return
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.iv + cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(deviceId, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    fun password(deviceId: String): String {
        val stored = prefs.getString(deviceId, null) ?: return ""
        return runCatching {
            val sealed = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, IV_SIZE))
            String(cipher.doFinal(sealed, IV_SIZE, sealed.size - IV_SIZE), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun remove(deviceId: String) {
        prefs.edit().remove(deviceId).apply()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "lumen-nvr-credentials"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
    }
}
