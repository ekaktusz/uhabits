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

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder

class DropboxApiTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val calls = mutableListOf<FakeRequest>()
    private val responses = ArrayDeque<FakeResponse>()
    private val api = DropboxApi(
        "test-app-key",
        openConnection = {
            FakeRequest(it, responses.removeFirst()).also(calls::add)
        },
        now = { 100_000 }
    )
    private val fresh = DropboxTokens("current", "persistent-refresh-token", 500_000)
    private val expectedRefresh = DropboxTokens("renewed", fresh.refreshToken, 3_700_000)

    @Test
    fun exchangesAuthorizationCodeWithPkceAndWithoutAClientSecret() {
        respond(200, """{"access_token":"initial","refresh_token":"keep","expires_in":3600}""")
        val callback = "org.isoron.uhabits.dropbox:/oauth2redirect"
        assertEquals(DropboxTokens("initial", "keep", 3_700_000), api.exchange("code+#", "proof", callback))
        assertEquals(DropboxApi.TOKEN_ENDPOINT, calls.single().url.toString())
        assertEquals(
            mapOf(
                "grant_type" to "authorization_code",
                "client_id" to "test-app-key",
                "code" to "code+#",
                "code_verifier" to "proof",
                "redirect_uri" to callback
            ),
            calls.single().form()
        )
    }

    @Test
    fun uploadsTheSnapshotBytesToTheSamePathWithOverwrite() {
        val snapshot = temp.newFile().apply { writeBytes(byteArrayOf(3, 0, 8, -1)) }
        respond(200, "{}")
        api.upload(fresh, snapshot)
        val call = calls.single()
        assertEquals("https://content.dropboxapi.com/2/files/upload", call.url.toString())
        assertEquals("Bearer current", call.headers["Authorization"])
        assertEquals("application/octet-stream", call.headers["Content-Type"])
        assertEquals("""{"path":"/backup.db","mode":"overwrite","autorename":false}""", call.headers["Dropbox-API-Arg"])
        assertArrayEquals(snapshot.readBytes(), call.body.toByteArray())
    }

    @Test
    fun refreshesAnExpiringTokenBeforeUploadingAndRetainsTheRefreshToken() {
        val snapshot = temp.newFile()
        respond(200, tokenResponse)
        respond(200, "{}")
        val saved = mutableListOf<DropboxTokens>()
        api.withFreshTokens(fresh.copy(expiresAt = 120_000), saved::add) { api.upload(it, snapshot) }
        assertEquals(listOf(expectedRefresh), saved)
        assertEquals(
            mapOf(
                "grant_type" to "refresh_token",
                "refresh_token" to fresh.refreshToken,
                "client_id" to "test-app-key"
            ),
            calls.first().form()
        )
        assertEquals("Bearer renewed", calls.last().headers["Authorization"])
    }

    @Test
    fun refreshesAndRetriesOnceIfDropboxRejectsAnAccessTokenAsExpired() {
        val snapshot = temp.newFile()
        respond(401, """{"error":{".tag":"expired_access_token"}}""")
        respond(200, tokenResponse)
        respond(200, "{}")
        val saved = mutableListOf<DropboxTokens>()
        api.withFreshTokens(fresh, saved::add) { api.upload(it, snapshot) }
        assertEquals(listOf(expectedRefresh), saved)
        assertEquals(listOf("Bearer current", null, "Bearer renewed"), calls.map { it.headers["Authorization"] })
    }

    @Test
    fun classifiesRevokedRefreshTokenAsNeedingReauthorization() {
        respond(400, """{"error":"invalid_grant"}""")
        val error = assertThrows(DropboxApiException::class.java) { api.refresh(fresh) }
        assertTrue(error.needsAuthorization)
    }

    @Test
    fun retriesAnInterruptedUploadBySendingTheCompleteSnapshotAgain() {
        val snapshot = temp.newFile().apply { writeBytes(byteArrayOf(0, 1, 2, 3, 4)) }
        responses.add(FakeResponse(200, "{}", interrupt = true))
        respond(200, "{}")
        assertThrows(IOException::class.java) { api.upload(fresh, snapshot) }
        api.withFreshTokens(fresh, {}) { api.upload(it, snapshot) }
        assertArrayEquals(snapshot.readBytes(), calls.last().body.toByteArray())
        assertTrue(calls.all { it.disconnected })
    }

    @Test
    fun reportsAnOfflineConnectionAndSucceedsWhenRetriedOnline() {
        val snapshot = temp.newFile()
        var offline = true
        val client = DropboxApi("test-app-key", openConnection = {
            if (offline) throw IOException("No route")
            FakeRequest(it, FakeResponse(200, "{}")).also(calls::add)
        })
        assertThrows(IOException::class.java) { client.upload(fresh, snapshot) }
        offline = false
        client.upload(fresh, snapshot)
        assertEquals(1, calls.size)
    }

    @Test
    fun recognizesDropboxRateLimiting() {
        val snapshot = temp.newFile()
        responses.add(FakeResponse(429, """{"error":{".tag":"too_many_requests"}}""", retryAfter = "120"))
        val error = assertThrows(DropboxApiException::class.java) { api.upload(fresh, snapshot) }
        assertEquals(120L, error.retryAfterSeconds)
    }

    private fun respond(status: Int, text: String) {
        responses.add(FakeResponse(status, text))
    }

    private data class FakeResponse(
        val status: Int,
        val text: String,
        val interrupt: Boolean = false,
        val retryAfter: String? = null
    )

    private class FakeRequest(endpoint: String, private val response: FakeResponse) :
        HttpURLConnection(URI(endpoint).toURL()) {
        val headers = mutableMapOf<String, String>()
        val body = ByteArrayOutputStream()
        var disconnected = false

        fun form(): Map<String, String> = body.toString(Charsets.UTF_8).split("&").associate {
            val (key, value) = it.split("=", limit = 2)
            key to URLDecoder.decode(value, Charsets.UTF_8)
        }

        override fun setRequestProperty(key: String, value: String) {
            headers[key] = value
        }

        override fun getHeaderField(name: String): String? = response.retryAfter
        override fun getResponseCode(): Int = response.status
        override fun getInputStream() = response.text.byteInputStream()
        override fun getErrorStream() = response.text.byteInputStream()

        override fun getOutputStream(): OutputStream = if (response.interrupt) {
            object : OutputStream() {
                override fun write(value: Int) {
                    if (body.size() >= 2) throw IOException("Connection dropped mid-upload")
                    body.write(value)
                }
            }
        } else {
            body
        }

        override fun disconnect() {
            disconnected = true
        }

        override fun connect() = Unit
        override fun usingProxy() = false
    }

    private companion object {
        const val tokenResponse = """{"access_token":"renewed","expires_in":3600}"""
    }
}
