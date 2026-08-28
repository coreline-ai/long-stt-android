package com.stt.benchmark.data

/** User-selected documents stay in the audio boundary and can never become native model inputs. */
internal object AudioImportPolicy {
    private val supportedExtensions = setOf("mp3", "wav", "m4a", "aac", "mp4", "ogg", "flac")

    fun safeExtension(displayName: String): String? = displayName
        .substringAfterLast('.', "")
        .lowercase()
        .takeIf { it in supportedExtensions }

    fun isSupportedFileName(displayName: String): Boolean = safeExtension(displayName) != null
}
