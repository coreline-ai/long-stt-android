package dev.alpine.llm

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OAuthBrowserTaskPolicyTest {
    @Test
    fun addsNewTaskToAnEmptyBrowserIntent() {
        assertEquals(
            Intent.FLAG_ACTIVITY_NEW_TASK,
            OAuthBrowserTaskPolicy.merge(0),
        )
    }

    @Test
    fun preservesExistingBrowserIntentFlags() {
        val existing = Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS

        val merged = OAuthBrowserTaskPolicy.merge(existing)

        assertTrue(merged and existing == existing)
        assertTrue(merged and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test
    fun mergingIsIdempotent() {
        val once = OAuthBrowserTaskPolicy.merge(Intent.FLAG_ACTIVITY_NO_HISTORY)

        assertEquals(once, OAuthBrowserTaskPolicy.merge(once))
    }
}
