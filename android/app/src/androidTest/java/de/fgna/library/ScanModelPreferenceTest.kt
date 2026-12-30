package de.fgna.library

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import android.content.Context

class ScanModelPreferenceTest {
    @Test fun selectedIdPersistsWithNewPreferenceReader() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("scan-model-test", Context.MODE_PRIVATE)
        try {
            val first = ScanModelPreferences(prefs)
            assertEquals("", first.read().id)
            assertTrue(first.save("model-id"))
            val snapshot = first.read()
            val reopened = ScanModelPreferences(context.getSharedPreferences("scan-model-test", Context.MODE_PRIVATE))
            assertEquals("model-id", reopened.read().id)
            assertTrue(reopened.save(""))
            assertEquals("", first.read().id)
            assertEquals("model-id", snapshot.id)
            assertTrue(first.save("", "lan-123"))
            assertTrue(first.saveText("agent-1"))
            assertEquals(ScanModelSelection("", "lan-123", "agent-1"), reopened.read())
            assertEquals("model-id", snapshot.id)
        } finally {
            prefs.edit().clear().commit()
        }
    }
}
