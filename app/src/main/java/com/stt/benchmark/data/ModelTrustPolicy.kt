package com.stt.benchmark.data

import java.io.File

/**
 * Release native parsing accepts only the immutable model catalog. A process-local stamp cache
 * avoids hashing the same large model twice; any length/mtime change invalidates the cached trust.
 */
internal object ModelTrustPolicy {
    private data class FileStamp(val length: Long, val lastModified: Long)

    private val verifiedStamps = mutableMapOf<String, FileStamp>()

    fun isSelectableName(file: File, allowCustomModels: Boolean): Boolean =
        file.isFile && file.extension.equals("bin", ignoreCase = true) &&
            (catalogModel(file) != null || allowCustomModels)

    fun isTrusted(file: File, allowCustomModels: Boolean): Boolean {
        if (!file.isFile || !file.extension.equals("bin", ignoreCase = true)) return false
        val catalog = catalogModel(file) ?: return allowCustomModels
        val canonicalPath = runCatching { file.canonicalPath }.getOrNull() ?: return false
        val stamp = FileStamp(file.length(), file.lastModified())
        synchronized(verifiedStamps) {
            if (verifiedStamps[canonicalPath] == stamp) return true
        }
        val verified = catalog.isVerified(file)
        synchronized(verifiedStamps) {
            if (verified) verifiedStamps[canonicalPath] = stamp else verifiedStamps.remove(canonicalPath)
        }
        return verified
    }

    fun invalidate(file: File) {
        val canonicalPath = runCatching { file.canonicalPath }.getOrNull() ?: return
        synchronized(verifiedStamps) { verifiedStamps.remove(canonicalPath) }
    }

    private fun catalogModel(file: File): ModelDownloader.ModelInfo? =
        ModelDownloader.MODELS.firstOrNull { it.fileName == file.name }
}
