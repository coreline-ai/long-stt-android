package com.stt.benchmark.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveAccountBindingTest {
    @Test
    fun accountBecomesDeterministicNonPiiBinding() {
        val first = DriveAccountBinding.fromAccount("USER@example.com", "com.google")
        val same = DriveAccountBinding.fromAccount("user@example.com", "COM.GOOGLE")
        val other = DriveAccountBinding.fromAccount("other@example.com", "com.google")

        assertEquals(first, same)
        assertNotEquals(first, other)
        assertTrue(first.matches(DriveUploadSettings.ACCOUNT_BINDING_PATTERN))
        assertFalse(first.contains("user@example.com"))
    }

    @Test
    fun matchingFailsClosedForMissingOrDifferentBinding() {
        val first = DriveAccountBinding.fromAccount("user@example.com", "com.google")
        val other = DriveAccountBinding.fromAccount("other@example.com", "com.google")

        assertTrue(DriveAccountBinding.matches(first, first))
        assertFalse(DriveAccountBinding.matches(first, other))
        assertFalse(DriveAccountBinding.matches("", first))
    }
}
