package com.stt.benchmark.drive

import com.google.android.gms.common.api.CommonStatusCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveAuthorizationFailureTest {
    @Test
    fun developerErrorBecomesActionableConfigurationMessage() {
        val code = DriveAuthorizationFailure.fromStatusCode(CommonStatusCodes.DEVELOPER_ERROR)
        val message = DriveAuthorizationFailure.userMessage(code)

        assertEquals(DriveAuthorizationFailure.DEVELOPER_CONFIGURATION, code)
        assertTrue(message.contains("Google Cloud OAuth"))
        assertTrue(message.contains("Debug 서명 SHA-1"))
        assertFalse(message.contains("token", ignoreCase = true))
        assertFalse(message.contains("account", ignoreCase = true))
    }

    @Test
    fun cancellationAndUnknownApiStatusStayNonSensitive() {
        assertEquals(
            DriveAuthorizationFailure.USER_CANCELLED,
            DriveAuthorizationFailure.fromStatusCode(CommonStatusCodes.CANCELED),
        )
        val message = DriveAuthorizationFailure.userMessage(
            DriveAuthorizationFailure.fromStatusCode(9_999),
        )
        assertTrue(message.contains("다시 시도"))
        assertFalse(message.contains("9999"))
    }
}
