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
    private val cipher = PhoneCipher("phone.seeduplex.key.v1")
    val configured get() = prefs.contains("sealed")

    fun save(value: String) {
        require(DuplexProtocol.validKey(value))
        check(prefs.edit().putString("sealed", cipher.encrypt(value)).commit())
    }

    fun read() = cipher.decrypt(requireNotNull(prefs.getString("sealed", null)))

    val hasOwner get() = prefs.contains("owner")
    val defaultVoice get() = prefs.getString("voice", null) ?: "vivi"

    val speech: SpeechSettings get() {
        val defaults = SpeechSettings()
        return SpeechSettings(prefs.getInt("speedPct", defaults.speedPct), prefs.getInt("volumePct", defaults.volumePct))
    }

    fun select(voice: String, ownerId: String?, speech: SpeechSettings) {
        val edit = prefs.edit().putInt("speedPct", speech.speedPct).putInt("volumePct", speech.volumePct)
        if (ownerId != null) edit.putString("owner", cipher.encrypt(ownerId))
        check(edit.putString("voice", voice).commit())
    }

    fun resolve(voice: String): String = when (voice) {
        "owner" -> cipher.decrypt(requireNotNull(prefs.getString("owner", null)))
        "vivi" -> DuplexProtocol.VIVI
        else -> error("unknown_voice")
    }

    fun clear() {
        cipher.clear()
        check(prefs.edit().clear().commit())
    }
}

internal class PhoneCipher(private val alias: String) {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    fun clear() = store().deleteEntry(alias)
    @Synchronized fun encryptionKey(): SecretKey =
        store().getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    fun encrypt(value: String): String = encrypt(value, encryptionKey())

    internal fun encrypt(value: String, key: SecretKey): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        require(cipher.iv.size == 12)
        val sealed = cipher.iv + cipher.doFinal(value.toByteArray())
        return Base64.getEncoder().encodeToString(sealed)
    }

    fun decrypt(value: String) = decrypt(value, store().getKey(alias, null) as SecretKey)

    internal fun decrypt(value: String, key: SecretKey): String {
        val data = Base64.getDecoder().decode(value)
        require(data.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        return String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    }
}
