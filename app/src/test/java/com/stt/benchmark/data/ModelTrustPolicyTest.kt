package com.stt.benchmark.data

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelTrustPolicyTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun releaseRejectsUnknownBinButDebugMayUseIt() {
        val unknown = temporaryFolder.newFile("custom-model.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        assertFalse(ModelTrustPolicy.isSelectableName(unknown, allowCustomModels = false))
        assertFalse(ModelTrustPolicy.isTrusted(unknown, allowCustomModels = false))
        assertTrue(ModelTrustPolicy.isSelectableName(unknown, allowCustomModels = true))
        assertTrue(ModelTrustPolicy.isTrusted(unknown, allowCustomModels = true))
    }

    @Test
    fun corruptCatalogModelIsRejected() {
        val catalogName = ModelDownloader.MODELS.first().fileName
        val corrupt = temporaryFolder.newFile(catalogName).apply { writeText("not a model") }

        assertTrue(ModelTrustPolicy.isSelectableName(corrupt, allowCustomModels = false))
        assertFalse(ModelTrustPolicy.isTrusted(corrupt, allowCustomModels = false))
    }

    @Test
    fun nonBinFileIsNeverTrusted() {
        val text = File(temporaryFolder.root, "notes.txt").apply { writeText("hello") }

        assertFalse(ModelTrustPolicy.isTrusted(text, allowCustomModels = true))
    }
}
