package com.stt.benchmark.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioImportPolicyTest {
    @Test
    fun supportedAudioExtensionsAreNormalized() {
        assertEquals("wav", AudioImportPolicy.safeExtension("meeting.WAV"))
        assertEquals("m4a", AudioImportPolicy.safeExtension("voice.m4a"))
        assertTrue(AudioImportPolicy.isSupportedFileName("archive.FLAC"))
    }

    @Test
    fun modelAndUnknownExtensionsAreRejected() {
        assertNull(AudioImportPolicy.safeExtension("ggml-small.bin"))
        assertNull(AudioImportPolicy.safeExtension("no_extension"))
        assertNull(AudioImportPolicy.safeExtension("recording.wav.exe"))
        assertFalse(AudioImportPolicy.isSupportedFileName("model.bin"))
    }
}
