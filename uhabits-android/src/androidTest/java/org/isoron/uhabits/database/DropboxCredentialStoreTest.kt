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

import androidx.test.filters.MediumTest
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

@MediumTest
class DropboxCredentialStoreTest {
    @Test
    fun persistsEncryptedCredentialsAndLastBackupUntilDisconnected() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = DropboxCredentialStore(context, "test-app-key")
        val saved = DropboxConnection(
            DropboxTokens("fake-access-token", "fake-refresh-token", 12_345),
            lastSuccess = 9_876
        )
        store.clear()
        try {
            store.write(saved)
            assertEquals(saved, DropboxCredentialStore(context, "test-app-key").read())
            assertNull(DropboxCredentialStore(context, "different-app-key").read())

            val encrypted = File(context.noBackupFilesDir, "dropbox-credentials").readText()
            assertFalse(encrypted.contains(saved.tokens.accessToken))
            assertFalse(encrypted.contains(saved.tokens.refreshToken))
        } finally {
            store.clear()
        }
        assertNull(store.read())
    }
}
