package com.shadow.media

import android.app.Application
import androidx.core.content.edit
import com.shadow.media.network.KeystoreIntegrationStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class IntegrationPreferencesTest {
    @Test fun unreadableConnectionsSurviveBothListingAndAnAttemptedRemoval() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("integration_connections", 0)
        val truncated = "AQID"
        preferences.edit { putString("connections_v1", truncated) }
        val store = KeystoreIntegrationStore(context)
        assertTrue(store.loadAll().isEmpty())
        assertEquals(truncated, preferences.getString("connections_v1", null))
        assertThrows(IllegalArgumentException::class.java) { store.remove("missing") }
        assertEquals(truncated, preferences.getString("connections_v1", null))
    }
}
