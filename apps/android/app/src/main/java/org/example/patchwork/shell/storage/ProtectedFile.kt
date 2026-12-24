package org.example.patchwork.shell.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One small private record kept on this phone. */
interface ProtectedBytes {
    /** Null when nothing is saved. Throws when what is saved cannot be trusted or read. */
    fun read(): ByteArray?
    fun write(content: ByteArray)
    fun delete()
}

/**
 * AES-GCM under a non-exportable Android Keystore key, written atomically and left out of
 * backups. [name] names both the file and the key, so each record can be cleared on its own.
 */
class ProtectedFile(context: Context, name: String, private val maxBytes: Int) : ProtectedBytes {
    private val file = AtomicFile(File(context.noBackupFilesDir, name))
    private val alias = context.packageName + "." + name

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }

    override fun read(): ByteArray? {
        if (!file.baseFile.exists()) return null
        check(file.baseFile.length() in 29..maxBytes) { "Invalid protected record" }
        val bytes = file.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return cipher.doFinal(bytes.copyOfRange(12, bytes.size))
    }

    override fun write(content: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val output = file.startWrite()
        try {
            output.write(cipher.iv + cipher.doFinal(content))
            file.finishWrite(output)
        } catch (error: Exception) { file.failWrite(output); throw error }
    }

    override fun delete() { file.delete() }
}
