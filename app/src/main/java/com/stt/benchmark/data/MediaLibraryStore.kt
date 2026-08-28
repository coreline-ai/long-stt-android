package com.stt.benchmark.data

import android.content.Context
import android.util.AtomicFile
import com.stt.benchmark.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** All app components share one AtomicFile index; instance monitors alone cannot prevent lost updates. */
private val mediaLibraryIndexLock = Any()

/**
 * 사용자가 앱에 가져온 오디오와 설치된 모델의 선택 상태를 보관한다.
 * 실제 큰 파일은 개별 파일로 유지하고, 이 파일은 목록 메타데이터만 원자적으로 저장한다.
 */
class MediaLibraryStore(private val context: Context) {

    enum class AudioSource { IMPORTED, RECORDED }

    data class AudioEntry(
        val id: String,
        val path: String,
        val displayName: String,
        val sizeBytes: Long,
        val durationMs: Long,
        val importedAtMs: Long,
        val lastSelectedAtMs: Long = 0L,
        val source: AudioSource = AudioSource.IMPORTED,
        val recordingSessionId: String = "",
        val sequence: Int = -1,
        val codec: String = "",
        val sha256: String = "",
    )

    data class ModelEntry(
        val path: String,
        val displayName: String,
        val sizeBytes: Long,
        val installedAtMs: Long
    )

    private data class Index(
        val selectedAudioPath: String = "",
        val selectedModelPath: String = "",
        val audios: List<AudioEntry> = emptyList(),
        /** 실제 파일은 남기되 목록에서 숨긴 경로. 레거시 스캔으로 다시 나타나는 것을 막는다. */
        val hiddenAudioPaths: Set<String> = emptySet()
    )

    private val rootDir = context.filesDir.canonicalFile
    private val indexFile = File(rootDir, INDEX_FILENAME)
    private val modelsDir = File(rootDir, MODELS_DIR).apply { mkdirs() }

    @Synchronized
    fun listAudios(): List<AudioEntry> = synchronized(mediaLibraryIndexLock) {
        val index = loadIndex()
        val refreshed = index.audios
            .filter { File(it.path).isFile }
            .map { entry ->
                val file = File(entry.path)
                entry.copy(sizeBytes = file.length())
            }
        val knownPaths = refreshed.mapTo(mutableSetOf()) { it.path }
        val legacy = rootDir.listFiles()
            .orEmpty()
            .filter { file ->
                file.isFile && !file.name.startsWith('.') &&
                    AudioImportPolicy.isSupportedFileName(file.name) &&
                    file.absolutePath !in index.hiddenAudioPaths &&
                    knownPaths.add(file.absolutePath)
            }
            .map { file ->
                AudioEntry(
                    id = UUID.randomUUID().toString(),
                    path = file.absolutePath,
                    displayName = file.name,
                    sizeBytes = file.length(),
                    durationMs = 0L,
                    importedAtMs = file.lastModified()
                )
            }
        val merged = refreshed + legacy
        if (merged != index.audios) saveIndex(index.copy(audios = merged))
        merged.sortedWith(compareByDescending<AudioEntry> { it.lastSelectedAtMs }.thenByDescending { it.importedAtMs })
    }

    @Synchronized
    fun selectedAudioPath(): String = synchronized(mediaLibraryIndexLock) {
        loadIndex().selectedAudioPath
            .takeIf { File(it).isFile && isManagedFile(File(it)) }
            .orEmpty()
    }

    @Synchronized
    fun selectedModelPath(): String = synchronized(mediaLibraryIndexLock) {
        loadIndex().selectedModelPath
            .takeIf { File(it).isFile && isManagedFile(File(it)) }
            .orEmpty()
    }

    @Synchronized
    @JvmOverloads
    fun registerAudio(
        file: File,
        displayName: String,
        durationMs: Long = 0L,
        source: AudioSource = AudioSource.IMPORTED,
        recordingSessionId: String = "",
        sequence: Int = -1,
        codec: String = "",
        sha256: String = "",
    ): AudioEntry = synchronized(mediaLibraryIndexLock) {
        require(isManagedFile(file) && file.isFile) { "앱 내부 오디오 파일만 등록할 수 있습니다" }
        require(source != AudioSource.RECORDED || recordingSessionId.isNotBlank()) {
            "녹음 오디오에는 recordingSessionId가 필요합니다"
        }
        require(sequence >= -1) { "sequence는 -1 이상이어야 합니다" }
        require(sha256.isBlank() || sha256.matches(Regex("[a-fA-F0-9]{64}"))) { "잘못된 SHA-256" }
        val now = System.currentTimeMillis()
        val index = loadIndex()
        val existing = index.audios.firstOrNull { it.path == file.absolutePath }
        val entry = existing?.copy(
            displayName = displayName.ifBlank { existing.displayName },
            sizeBytes = file.length(),
            durationMs = durationMs.takeIf { it > 0L } ?: existing.durationMs,
            source = if (source == AudioSource.IMPORTED && existing.source == AudioSource.RECORDED) {
                existing.source
            } else {
                source
            },
            recordingSessionId = recordingSessionId.ifBlank { existing.recordingSessionId },
            sequence = sequence.takeIf { it >= 0 } ?: existing.sequence,
            codec = codec.ifBlank { existing.codec },
            sha256 = sha256.lowercase().ifBlank { existing.sha256 },
        ) ?: AudioEntry(
            id = UUID.randomUUID().toString(),
            path = file.absolutePath,
            displayName = displayName.ifBlank { file.name },
            sizeBytes = file.length(),
            durationMs = durationMs.coerceAtLeast(0L),
            importedAtMs = now,
            source = source,
            recordingSessionId = recordingSessionId,
            sequence = sequence,
            codec = codec,
            sha256 = sha256.lowercase(),
        )
        val next = index.audios.filterNot { it.path == file.absolutePath } + entry
        saveIndex(index.copy(audios = next, hiddenAudioPaths = index.hiddenAudioPaths - file.absolutePath))
        entry
    }

    @Synchronized
    fun selectAudio(path: String) = synchronized(mediaLibraryIndexLock) {
        val file = File(path)
        require(isManagedFile(file) && file.isFile) { "선택할 오디오 파일이 없습니다" }
        val now = System.currentTimeMillis()
        val index = loadIndex()
        val indexed = if (index.audios.any { it.path == file.absolutePath }) {
            index
        } else {
            index.copy(
                audios = index.audios + AudioEntry(
                    id = UUID.randomUUID().toString(),
                    path = file.absolutePath,
                    displayName = file.name,
                    sizeBytes = file.length(),
                    durationMs = 0L,
                    importedAtMs = now
                ),
                hiddenAudioPaths = index.hiddenAudioPaths - file.absolutePath
            )
        }
        val next = indexed.audios.map {
            if (it.path == file.absolutePath) it.copy(lastSelectedAtMs = now, sizeBytes = file.length()) else it
        }
        saveIndex(indexed.copy(selectedAudioPath = file.absolutePath, audios = next))
    }

    /** 목록에서만 숨기며 실제 오디오 파일과 전사 결과는 지우지 않는다. */
    @Synchronized
    fun forgetAudio(path: String) = synchronized(mediaLibraryIndexLock) {
        val index = loadIndex()
        saveIndex(
            index.copy(
                selectedAudioPath = index.selectedAudioPath.takeUnless { it == path }.orEmpty(),
                audios = index.audios.filterNot { it.path == path },
                hiddenAudioPaths = index.hiddenAudioPaths + path
            )
        )
    }

    @Synchronized
    fun clearSelectedAudio() = synchronized(mediaLibraryIndexLock) {
        val index = loadIndex()
        if (index.selectedAudioPath.isNotBlank()) saveIndex(index.copy(selectedAudioPath = ""))
    }

    /** 호출자는 활성 세션/연결 결과를 확인한 뒤 실제 삭제를 허용해야 한다. */
    @Synchronized
    fun deleteAudioFile(path: String): Boolean = synchronized(mediaLibraryIndexLock) {
        val file = File(path)
        if (!isManagedFile(file)) {
            false
        } else {
            val deleted = !file.exists() || file.delete()
            if (deleted) forgetAudio(path)
            deleted
        }
    }

    @Synchronized
    fun selectModel(path: String) = synchronized(mediaLibraryIndexLock) {
        val file = File(path)
        require(isManagedFile(file) && file.isFile) { "선택할 모델 파일이 없습니다" }
        val index = loadIndex()
        saveIndex(index.copy(selectedModelPath = file.absolutePath))
    }

    @Synchronized
    fun listInstalledModels(): List<ModelEntry> = synchronized(mediaLibraryIndexLock) {
        val indexedAudioPaths = loadIndex().audios.mapNotNullTo(mutableSetOf()) { entry ->
            runCatching { File(entry.path).canonicalPath }.getOrNull()
        }
        val files = buildList {
            modelsDir.listFiles()?.filterTo(this) {
                ModelTrustPolicy.isSelectableName(it, allowCustomModels = BuildConfig.DEBUG)
            }
            // 이전 버전이 filesDir 루트에 저장한 모델도 계속 사용할 수 있어야 한다.
            rootDir.listFiles()?.filterTo(this) {
                !it.name.startsWith('.') &&
                    runCatching { it.canonicalPath }.getOrNull() !in indexedAudioPaths &&
                    ModelTrustPolicy.isSelectableName(it, allowCustomModels = BuildConfig.DEBUG)
            }
        }.distinctBy { it.canonicalPath }

        files.map { file ->
            ModelEntry(
                path = file.absolutePath,
                displayName = file.name.removeSuffix(".bin"),
                sizeBytes = file.length(),
                installedAtMs = file.lastModified()
            )
        }.sortedBy { it.displayName.lowercase() }
    }

    @Synchronized
    fun deleteModelFile(path: String): Boolean = synchronized(mediaLibraryIndexLock) {
        val file = File(path)
        if (!isManagedFile(file) || !file.extension.equals("bin", true)) {
            false
        } else if (!file.exists() || file.delete()) {
            ModelTrustPolicy.invalidate(file)
            val index = loadIndex()
            if (index.selectedModelPath == path) saveIndex(index.copy(selectedModelPath = ""))
            true
        } else {
            false
        }
    }

    private fun isManagedFile(file: File): Boolean = try {
        val canonical = file.canonicalFile
        canonical.path.startsWith(rootDir.path + File.separator)
    } catch (_: Exception) {
        false
    }

    private fun loadIndex(): Index {
        return try {
            val jsonText = AtomicFile(indexFile).openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(jsonText)
            val array = json.optJSONArray("audios") ?: JSONArray()
            Index(
                selectedAudioPath = json.optString("selectedAudioPath"),
                selectedModelPath = json.optString("selectedModelPath"),
                audios = List(array.length()) { i ->
                    val item = array.getJSONObject(i)
                    AudioEntry(
                        id = item.optString("id", UUID.randomUUID().toString()),
                        path = item.getString("path"),
                        displayName = item.optString("displayName"),
                        sizeBytes = item.optLong("sizeBytes"),
                        durationMs = item.optLong("durationMs"),
                        importedAtMs = item.optLong("importedAtMs"),
                        lastSelectedAtMs = item.optLong("lastSelectedAtMs"),
                        source = runCatching {
                            AudioSource.valueOf(item.optString("source", AudioSource.IMPORTED.name))
                        }.getOrDefault(AudioSource.IMPORTED),
                        recordingSessionId = item.optString("recordingSessionId"),
                        sequence = item.optInt("sequence", -1),
                        codec = item.optString("codec"),
                        sha256 = item.optString("sha256"),
                    )
                },
                hiddenAudioPaths = (json.optJSONArray("hiddenAudioPaths") ?: JSONArray()).let { hidden ->
                    buildSet { repeat(hidden.length()) { add(hidden.optString(it)) } }.filter { it.isNotBlank() }.toSet()
                }
            )
        } catch (_: Exception) {
            // 보관함 인덱스 손상은 전사 파일을 삭제하지 않는다. 다음 등록부터 새 인덱스를 만든다.
            Index()
        }
    }

    private fun saveIndex(index: Index) {
        val json = JSONObject().apply {
            put("version", 2)
            put("selectedAudioPath", index.selectedAudioPath)
            put("selectedModelPath", index.selectedModelPath)
            put("hiddenAudioPaths", JSONArray(index.hiddenAudioPaths.toList()))
            put("audios", JSONArray().apply {
                index.audios.forEach { entry ->
                    put(JSONObject().apply {
                        put("id", entry.id)
                        put("path", entry.path)
                        put("displayName", entry.displayName)
                        put("sizeBytes", entry.sizeBytes)
                        put("durationMs", entry.durationMs)
                        put("importedAtMs", entry.importedAtMs)
                        put("lastSelectedAtMs", entry.lastSelectedAtMs)
                        put("source", entry.source.name)
                        put("recordingSessionId", entry.recordingSessionId)
                        put("sequence", entry.sequence)
                        put("codec", entry.codec)
                        put("sha256", entry.sha256)
                    })
                }
            })
        }
        val atomic = AtomicFile(indexFile)
        var stream: java.io.FileOutputStream? = null
        try {
            stream = atomic.startWrite()
            stream.write(json.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            stream?.let { atomic.failWrite(it) }
            throw error
        }
    }

    private companion object {
        const val INDEX_FILENAME = "media_library.json"
        const val MODELS_DIR = "models"
    }
}
