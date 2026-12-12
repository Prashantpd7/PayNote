package dev.quickupi

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotionTokenStoreTest {
    private val preferencesName = "notion_token_store_test"
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun encryptsNewTokensAndMigratesLegacyPlaintext() {
        val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
        val store = NotionTokenStore(context, preferencesName)
        try {
            preferences.edit().clear().commit()
            store.write("local-test-token")
            assertEquals("local-test-token", store.read())
            assertNotEquals("local-test-token", preferences.getString("key_encrypted", null))
            assertNull(preferences.getString("key", null))

            preferences.edit().clear().putString("key", "legacy-test-token").commit()
            assertEquals("legacy-test-token", store.read())
            assertNull(preferences.getString("key", null))
            assertNotEquals("legacy-test-token", preferences.getString("key_encrypted", null))
        } finally {
            store.clear()
        }
    }
}
