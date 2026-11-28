/*
 * Copyright (C) 2016-2025 Álinson Santos Xavier <git@axavier.org>
 *
 * This file is part of Loop Habit Tracker.
 *
 * Loop Habit Tracker is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by the
 * Free Software Foundation, either version 3 of the License, or (at your
 * option) any later version.
 *
 * Loop Habit Tracker is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY
 * or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for
 * more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package org.isoron.uhabits.database

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class DropboxConnection(
    val tokens: DropboxTokens,
    val lastSuccess: Long = 0
)

internal class DropboxCredentialStore(context: Context, private val clientId: String) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "dropbox-credentials"))

    fun read(): DropboxConnection? {
        val payload = try {
            file.readFully()
        } catch (e: FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            return null
        }
        if (payload.size <= IV_SIZE || payload[0] != FORMAT_VERSION) {
            throw IOException("Invalid Dropbox credential file")
        }
        val key = keyStore().getKey(KEY_ALIAS, null) as? SecretKey
            ?: throw IOException("Missing Dropbox credential key")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, payload, 1, IV_SIZE))
        val cleartext = cipher.doFinal(payload, IV_SIZE + 1, payload.size - IV_SIZE - 1)
        return DataInputStream(ByteArrayInputStream(cleartext)).use { input ->
            if (input.readUTF() != clientId) return null
            val tokens = DropboxTokens(input.readUTF(), input.readUTF(), input.readLong())
            DropboxConnection(tokens, input.readLong())
        }
    }

    fun write(connection: DropboxConnection) {
        val cleartext = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { output ->
                output.writeUTF(clientId)
                output.writeUTF(connection.tokens.accessToken)
                output.writeUTF(connection.tokens.refreshToken)
                output.writeLong(connection.tokens.expiresAt)
                output.writeLong(connection.lastSuccess)
            }
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        check(cipher.iv.size == IV_SIZE)
        val payload = byteArrayOf(FORMAT_VERSION) + cipher.iv + cipher.doFinal(cleartext.toByteArray())
        val output = file.startWrite()
        try {
            output.write(payload)
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }

    fun clear() {
        file.delete()
        keyStore().deleteEntry(KEY_ALIAS)
    }

    private fun getOrCreateKey(): SecretKey {
        (keyStore().getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).run {
            init(spec)
            generateKey()
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }

    companion object {
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "loop-dropbox-credentials"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FORMAT_VERSION: Byte = 1
        private const val IV_SIZE = 12
    }
}
