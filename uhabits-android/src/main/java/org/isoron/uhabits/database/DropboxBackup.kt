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
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.isoron.platform.time.DateUtils
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal class DropboxBackup(context: Context, appKey: String) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private val loaded = CompletableDeferred<Unit>()
    private val api = DropboxApi(appKey)
    private val store = DropboxCredentialStore(context, appKey)
    private val autoBackup = AutoBackup(context)
    private var connection: DropboxConnection? = null
    private var allowAutomaticAfter = 0L
    private val mutableState = MutableStateFlow(State(Status.LOADING))
    val state = mutableState.asStateFlow()

    init {
        scope.launch {
            try {
                connection = store.read()
                show(if (connection == null) Status.DISCONNECTED else Status.CONNECTED)
            } catch (_: Exception) {
                show(Status.RECONNECT)
            } finally {
                loaded.complete(Unit)
            }
        }
    }

    fun connect(code: String, verifier: String, redirect: String) {
        enqueue {
            show(Status.CONNECTING)
            try {
                val newConnection = DropboxConnection(api.exchange(code, verifier, redirect))
                store.write(newConnection)
                connection = newConnection
                allowAutomaticAfter = 0
            } catch (_: Exception) {
                show(Status.CONNECTION_FAILED)
                return@enqueue
            }
            upload(null)
        }
    }

    fun disconnect() {
        enqueue {
            val previous = connection
            try {
                store.clear()
            } catch (_: Exception) {
                // The credential file is removed before the key is deleted.
                Log.w(TAG, "Could not completely clear Dropbox credential storage")
            }
            connection = null
            show(Status.DISCONNECTING)
            try {
                previous?.let { api.withFreshTokens(it.tokens, persist = {}, action = api::revoke) }
            } catch (_: Exception) {
                Log.w(TAG, "Could not revoke Dropbox authorization")
            }
            show(Status.DISCONNECTED)
        }
    }

    fun backUpNow() {
        enqueue { if (connection != null) upload(null) }
    }

    /** Takes ownership of the snapshot when it returns true. */
    fun enqueueAutomatic(snapshot: File?): Boolean {
        val current = state.value
        if (current.status != Status.LOADING && !isDue(current)) return false
        return enqueue {
            try {
                if (isDue(state.value) && SystemClock.elapsedRealtime() >= allowAutomaticAfter) upload(snapshot)
            } finally {
                snapshot?.delete()
            }
        }
    }

    private fun isDue(current: State): Boolean =
        (current.status == Status.CONNECTED || current.status == Status.BACKUP_FAILED) &&
            (current.lastSuccess == 0L || System.currentTimeMillis() - current.lastSuccess >= DateUtils.DAY_LENGTH)

    private fun upload(sharedSnapshot: File?) {
        val current = connection ?: return
        show(Status.UPLOADING)
        var ownSnapshot: File? = null
        try {
            val snapshot = sharedSnapshot ?: autoBackup.createSnapshot().also { ownSnapshot = it }
            api.withFreshTokens(
                current.tokens,
                persist = { updateConnection(current.copy(tokens = it)) },
                action = { api.upload(it, snapshot) }
            )
            updateConnection(checkNotNull(connection).copy(lastSuccess = System.currentTimeMillis()))
            allowAutomaticAfter = 0
            show(Status.CONNECTED)
        } catch (e: Exception) {
            if (e is DropboxApiException && e.needsAuthorization) {
                connection = null
                runCatching { store.clear() }
                show(Status.RECONNECT)
            } else {
                val seconds = (e as? DropboxApiException)?.retryAfterSeconds ?: 0
                allowAutomaticAfter = SystemClock.elapsedRealtime() + seconds.coerceIn(60, 86_400) * 1000
                show(Status.BACKUP_FAILED)
            }
        } finally {
            ownSnapshot?.delete()
        }
    }

    private fun updateConnection(updated: DropboxConnection) {
        store.write(updated)
        connection = updated
    }

    private fun show(status: Status) {
        mutableState.value = State(status, connection?.lastSuccess ?: 0)
    }

    private fun enqueue(block: () -> Unit): Boolean {
        if (!running.compareAndSet(false, true)) return false
        scope.launch {
            try {
                loaded.await()
                block()
            } finally {
                running.set(false)
            }
        }
        return true
    }

    data class State(val status: Status, val lastSuccess: Long = 0)

    enum class Status {
        LOADING, DISCONNECTED, CONNECTING, CONNECTED, DISCONNECTING, UPLOADING,
        CONNECTION_FAILED, BACKUP_FAILED, RECONNECT
    }

    companion object {
        private const val TAG = "DropboxBackup"
    }
}
