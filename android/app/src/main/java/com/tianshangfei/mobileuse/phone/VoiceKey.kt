package com.tianshangfei.mobileuse.phone

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One device only. Never pass credentials to the helper, logs, or Relay. */
internal class VoiceKey(context: Context) {
    private val prefs = context.getSharedPreferences("phone_private", Context.MODE_PRIVATE)
    private val alias = "phone.seeduplex.key.v1"
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val configured get() = prefs.contains("sealed")

    fun save(value: String) {
        require(DuplexProtocol.validKey(value))
        val key = store().getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        require(cipher.iv.size == 12)
        val sealed = cipher.iv + cipher.doFinal(value.toByteArray())
        check(prefs.edit().putString("sealed", Base64.getEncoder().encodeToString(sealed)).commit())
    }

    fun read(): String {
        val data = Base64.getDecoder().decode(requireNotNull(prefs.getString("sealed", null)))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, store().getKey(alias, null), GCMParameterSpec(128, data, 0, 12))
        return String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    }

    fun clear() {
        store().deleteEntry(alias)
        check(prefs.edit().clear().commit())
    }
}
