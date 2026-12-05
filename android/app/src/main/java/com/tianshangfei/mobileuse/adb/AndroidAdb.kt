/*
 * Android Keystore 身份包装与 TLS exporter 改编自 Mika ebb0e44。
 * Copyright 2026 wangzan101. Licensed under Apache License 2.0.
 */
package com.tianshangfei.mobileuse.adb

import android.content.Context
import android.net.ssl.SSLSockets
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.net.ssl.SSLException

/** 本进程唯一的 ADB 身份；只给本机 ADB TLS 创建独立 SSLContext，不影响 Relay。 */
object AndroidAdb {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val WRAP_ALIAS = "tianshangfei_adb_key_wrap"
    private const val TAG = "天上飞AdbKey"

    val exporter = KeyingMaterialExporter { socket, label, length ->
        SSLSockets.exportKeyingMaterial(socket, label, ByteArray(0), length)
            ?: throw SSLException("keying material export failed")
    }

    @Volatile
    private var source: AdbIdentitySource? = null

    fun identities(context: Context): AdbIdentitySource = source ?: synchronized(this) {
        source ?: AdbIdentitySource(keyStore(context), { "tianshangfei@${Build.MODEL}" }) { message, error ->
            Log.w(TAG, message, error)
        }.also { source = it }
    }

    fun identity(context: Context): AdbIdentity = identities(context).forConnect()
    fun pairingIdentity(context: Context): AdbIdentity = identities(context).forPairing()
    fun tls(identity: AdbIdentity) = AdbTls(identity, exporter)

    fun hasStoredIdentity(context: Context): Boolean =
        File(context.applicationContext.noBackupFilesDir, "adb/adbkey.bin").isFile

    fun forget(context: Context) = identities(context).forget()

    private fun keyStore(context: Context): AdbKeyStore {
        val file = WrappedKeyFile(File(context.applicationContext.noBackupFilesDir, "adb/adbkey.bin")) {
            wrappingKey()
        }
        return object : AdbKeyStore by file {
            override fun clear() {
                file.clear()
                runCatching {
                    KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(WRAP_ALIAS)
                }
            }
        }
    }

    private fun wrappingKey(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    WRAP_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }
}
