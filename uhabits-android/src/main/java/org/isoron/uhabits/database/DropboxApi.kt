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

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

internal data class DropboxTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long
)

internal class DropboxApi(
    private val clientId: String,
    private val openConnection: (String) -> HttpURLConnection = {
        URI(it).toURL().openConnection() as HttpURLConnection
    },
    private val now: () -> Long = System::currentTimeMillis
) {
    private val json = ObjectMapper()

    fun exchange(code: String, verifier: String, redirect: String): DropboxTokens =
        token(
            "grant_type" to "authorization_code",
            "code" to code,
            "code_verifier" to verifier,
            "redirect_uri" to redirect
        )

    fun refresh(tokens: DropboxTokens): DropboxTokens =
        token(
            "grant_type" to "refresh_token",
            "refresh_token" to tokens.refreshToken,
            existingRefreshToken = tokens.refreshToken
        )

    fun withFreshTokens(
        tokens: DropboxTokens,
        persist: (DropboxTokens) -> Unit,
        action: (DropboxTokens) -> Unit
    ) {
        val needsRefresh = tokens.expiresAt <= now() + 60_000
        val active = if (needsRefresh) refresh(tokens).also(persist) else tokens
        try {
            action(active)
        } catch (e: DropboxApiException) {
            if (needsRefresh || !e.expiredAccessToken) throw e
            action(refresh(active).also(persist))
        }
    }

    fun upload(tokens: DropboxTokens, snapshot: File) {
        val bytes = snapshot.length()
        if (bytes > 150_000_000) throw IOException("Snapshot exceeds Dropbox upload limit")
        request(
            url = "https://content.dropboxapi.com/2/files/upload",
            headers = mapOf(
                "Authorization" to "Bearer ${tokens.accessToken}",
                "Content-Type" to "application/octet-stream",
                "Dropbox-API-Arg" to """{"path":"/backup.db","mode":"overwrite","autorename":false}"""
            ),
            length = bytes
        ) { output -> snapshot.inputStream().use { it.copyTo(output) } }
    }

    fun revoke(tokens: DropboxTokens) {
        request(
            url = "https://api.dropboxapi.com/2/auth/token/revoke",
            headers = mapOf("Authorization" to "Bearer ${tokens.accessToken}"),
            length = 0
        ) {}
    }

    private fun token(
        vararg fields: Pair<String, String>,
        existingRefreshToken: String? = null
    ): DropboxTokens {
        val form = (fields.toList() + ("client_id" to clientId)).joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, "UTF-8")}"
        }.toByteArray()
        val body = request(
            url = TOKEN_ENDPOINT,
            headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
            length = form.size.toLong()
        ) { it.write(form) }
        val accessToken = body.path("access_token").asText()
        val refreshToken = body.path("refresh_token").asText().ifEmpty { existingRefreshToken }
        val lifetime = body.path("expires_in").asLong()
        if (accessToken.isBlank() || refreshToken.isNullOrBlank() || lifetime <= 0) {
            throw IOException("Incomplete Dropbox token response")
        }
        return DropboxTokens(accessToken, refreshToken, now() + lifetime * 1000)
    }

    private fun request(
        url: String,
        headers: Map<String, String>,
        length: Long,
        write: (OutputStream) -> Unit
    ): JsonNode {
        val connection = openConnection(url)
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            connection.setFixedLengthStreamingMode(length)
            connection.outputStream.use(write)
            val status = connection.responseCode
            if (status !in 200..299) {
                val error = connection.errorStream?.use { stream ->
                    try {
                        json.readTree(stream)?.path("error")
                    } catch (_: IOException) {
                        null
                    }
                }
                val tag = error?.takeIf { it.isTextual }?.asText() ?: error?.path(".tag")?.asText()
                val retryAfter = connection.getHeaderField("Retry-After")?.toLongOrNull()
                throw DropboxApiException(status, tag, retryAfter)
            }
            return connection.inputStream.use { stream ->
                if (url == TOKEN_ENDPOINT) json.readTree(stream) ?: json.createObjectNode() else json.createObjectNode()
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val AUTHORIZE_ENDPOINT = "https://www.dropbox.com/oauth2/authorize"
        const val TOKEN_ENDPOINT = "https://api.dropboxapi.com/oauth2/token"
        const val WRITE_SCOPE = "files.content.write"
    }
}

internal class DropboxApiException(
    val status: Int,
    val tag: String?,
    val retryAfterSeconds: Long?
) : IOException("Dropbox request failed (HTTP $status)") {
    val expiredAccessToken: Boolean
        get() = status == 401 && (tag == "expired_access_token" || tag == "invalid_access_token")
    val needsAuthorization: Boolean get() = tag == "invalid_grant" || status == 401
}
