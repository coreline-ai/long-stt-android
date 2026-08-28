package com.stt.benchmark.ui

import android.app.Application
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import com.stt.benchmark.BuildConfig
import com.stt.benchmark.core.AppLog
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.stt.benchmark.data.BenchmarkRecorder
import com.stt.benchmark.data.AudioImportFileWriter
import com.stt.benchmark.data.AudioImportPolicy
import com.stt.benchmark.data.CompletedResultTargetStore
import com.stt.benchmark.data.MediaLibraryStore
import com.stt.benchmark.data.ModelDownloader
import com.stt.benchmark.data.ModelTrustPolicy
import com.stt.benchmark.data.RecordingTranscriptionGroupStore
import com.stt.benchmark.data.TranscriptionSessionStore
import com.stt.benchmark.data.TranscriptSourceRef
import com.stt.benchmark.data.TranscriptSourceType
import com.stt.benchmark.chat.TranscriptChatIndexStore
import com.stt.benchmark.chat.TranscriptChatSessionStore
import com.stt.benchmark.chat.TranscriptPreciseSearchStore
import com.stt.benchmark.recording.RecordingTranscriptionCoordinator
import com.stt.benchmark.drive.DriveUploadScheduler
import com.stt.benchmark.service.TranscriptionService
import com.stt.benchmark.summary.SummaryRequestPolicy
import com.stt.benchmark.summary.SummarySessionStore
import com.stt.benchmark.whisper.AudioDecoder
import com.stt.benchmark.whisper.TranscriptionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class SttViewModel(app: Application) : AndroidViewModel(app) {

    private val recorder = BenchmarkRecorder(app)
    private val modelDownloader = ModelDownloader(app)
    private val sessionStore = TranscriptionSessionStore(app)
    private val mediaLibraryStore = MediaLibraryStore(app)
    private val recordingGroupStore = RecordingTranscriptionGroupStore(app)
    private val recordingCoordinator = RecordingTranscriptionCoordinator(app)
    private val completedResultTargetStore = CompletedResultTargetStore(app)
    private val transcriptChatIndexStore = TranscriptChatIndexStore(app)
    private val transcriptChatSessionStore = TranscriptChatSessionStore(app)
    private val transcriptPreciseSearchStore = TranscriptPreciseSearchStore(app)
    private val summarySessionStore = SummarySessionStore(app)
    private val driveUploadScheduler by lazy { DriveUploadScheduler(app) }

    /** 사용 가능한 모델 목록 */
    val availableModels: List<ModelDownloader.ModelInfo> get() = ModelDownloader.MODELS

    enum class SttState { IDLE, LOADING_MODEL, READY, RUNNING, CANCELLING, DONE, ERROR }

    private data class MediaSnapshot(
        val audios: List<MediaLibraryStore.AudioEntry>,
        val models: List<MediaLibraryStore.ModelEntry>,
        val selectedAudioPath: String,
        val selectedModelPath: String,
        val hasIncompleteSession: Boolean
    )

    data class UiState(
        val state: SttState = SttState.IDLE,
        val modelLoaded: Boolean = false,
        val modelPath: String = "",
        val audioPath: String = "",
        val progress: Float = 0f,
        val result: TranscriptionResult? = null,
        val lastReport: String = "",
        val errorMessage: String = "",
        val deviceInfo: BenchmarkRecorder.DeviceInfo = BenchmarkRecorder.DeviceInfo(),
        val history: List<BenchmarkRecorder.BenchmarkRecord> = emptyList(),
        /** checkpoint 원본을 기준으로 한 전사 결과 보관함 */
        val resultSessions: List<TranscriptionSessionStore.Checkpoint> = emptyList(),
        /** 앱 내부로 가져온 오디오의 영구 목록 */
        val audioLibrary: List<MediaLibraryStore.AudioEntry> = emptyList(),
        /** 직접 녹음 한 세션과 ordered child STT 결과를 묶은 부모 보관함. */
        val recordingGroups: List<RecordingTranscriptionGroupStore.Group> = emptyList(),
        /** cold start에서 빈 목록을 누락 target으로 오판하지 않기 위한 첫 로딩 완료 표시. */
        val resultLibraryLoaded: Boolean = false,
        /** 새 models/ 폴더와 이전 루트 모델을 함께 보여주는 설치 목록 */
        val installedModels: List<MediaLibraryStore.ModelEntry> = emptyList(),
        val isDownloading: Boolean = false,
        val downloadProgress: Float = 0f,
        val downloadModelName: String = "",
        // 다중 파일 배치 전사
        val audioPaths: List<String> = emptyList(),
        val currentFileIndex: Int = 0,
        val totalFiles: Int = 0,
        val batchStatus: String = "",
        /** 방금 완료된 결과를 보관함 상세로 여는 원문 없는 일회성 UI target. */
        val completedResultTarget: CompletedResultTarget? = null,
    ) {
        /** 전체 진행률 (완료된 파일 + 현재 파일 부분 진행률) */
        val batchProgress: Float
            get() = if (totalFiles > 0) {
                (currentFileIndex.toFloat() + progress) / totalFiles.toFloat()
            } else 0f

        /** 새 입력 준비 시 이전 완료 화면의 상태와 결과 이동 target을 함께 폐기한다. */
        internal fun withPreparedAudio(paths: List<String>): UiState = copy(
            audioPath = paths.firstOrNull().orEmpty(),
            audioPaths = paths,
            totalFiles = paths.size,
            currentFileIndex = 0,
            state = if (modelLoaded) SttState.READY else SttState.IDLE,
            batchStatus = "",
            errorMessage = "",
            completedResultTarget = null,
        )
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** native context의 생성·전사·해제를 한 세션으로 직렬화한다. */
    private val sessionMutex = Mutex()
    private var activeSession: Job? = null

    private val serviceStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != TranscriptionService.ACTION_STATUS) return
            onServiceStatus(
                sessionId = intent.getStringExtra(TranscriptionService.EXTRA_SESSION_ID).orEmpty(),
                statusName = intent.getStringExtra(TranscriptionService.EXTRA_STATUS).orEmpty(),
                progress = intent.getFloatExtra(TranscriptionService.EXTRA_PROGRESS, 0f),
                currentChunk = intent.getIntExtra(TranscriptionService.EXTRA_CURRENT_CHUNK, 0),
                totalChunks = intent.getIntExtra(TranscriptionService.EXTRA_TOTAL_CHUNKS, 0),
                detail = intent.getStringExtra(TranscriptionService.EXTRA_DETAIL).orEmpty(),
                recordingGroupId = intent.getStringExtra(TranscriptionService.EXTRA_RECORDING_GROUP_ID).orEmpty(),
                mediaId = intent.getStringExtra(TranscriptionService.EXTRA_MEDIA_ID).orEmpty(),
            )
        }
    }

    init {
        ContextCompat.registerReceiver(
            app,
            serviceStatusReceiver,
            IntentFilter(TranscriptionService.ACTION_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        loadHistory()
        loadResultLibrary()
        loadMediaLibrary()
        restoreIncompleteServiceSession()
    }

    private fun loadHistory() {
        viewModelScope.launch {
            val records = withContext(Dispatchers.IO) { recorder.loadAll() }
            _uiState.update { it.copy(history = records) }
        }
    }

    private fun loadResultLibrary() {
        viewModelScope.launch {
            val (sessions, groups, storedTarget) = withContext(Dispatchers.IO) {
                Triple(
                    sessionStore.listAll(),
                    recordingGroupStore.listAll(),
                    completedResultTargetStore.load(),
                )
            }
            val restoredTarget = storedTarget
                ?.let(CompletedResultTarget::fromStoredTarget)
                ?.takeIf { it.isAvailable(sessions, groups) }
            if (storedTarget != null && restoredTarget == null) {
                withContext(Dispatchers.IO) { completedResultTargetStore.clear() }
                cancelCompletedResultNotification()
            }
            _uiState.update { current ->
                val currentTarget = current.completedResultTarget
                    ?.takeIf { it.isAvailable(sessions, groups) }
                current.copy(
                    resultSessions = sessions,
                    recordingGroups = groups,
                    resultLibraryLoaded = true,
                    completedResultTarget = currentTarget ?: restoredTarget,
                )
            }
        }
    }

    private fun loadMediaLibrary() {
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                val enrichedAudios = mediaLibraryStore.listAudios().map { audio ->
                    if (audio.durationMs > 0L) {
                        audio
                    } else {
                        val durationMs = AudioDecoder.durationMs(audio.path) ?: 0L
                        if (durationMs > 0L) {
                            mediaLibraryStore.registerAudio(File(audio.path), audio.displayName, durationMs)
                        } else {
                            audio
                        }
                    }
                }
                val installedModels = mediaLibraryStore.listInstalledModels()
                val storedModel = mediaLibraryStore.selectedModelPath()
                val recentModel = sessionStore.listAll()
                    .firstOrNull { File(it.modelPath).isFile }
                    ?.modelPath
                    .orEmpty()
                val selectedModel = storedModel.ifBlank {
                    recentModel.ifBlank { installedModels.singleOrNull()?.path.orEmpty() }
                }
                if (storedModel.isBlank() && selectedModel.isNotBlank()) {
                    mediaLibraryStore.selectModel(selectedModel)
                }
                MediaSnapshot(
                    audios = enrichedAudios,
                    models = installedModels,
                    selectedAudioPath = mediaLibraryStore.selectedAudioPath(),
                    selectedModelPath = selectedModel,
                    hasIncompleteSession = sessionStore.latestIncomplete() != null
                )
            }
            _uiState.update { current ->
                val restoreAudio = snapshot.selectedAudioPath.takeIf { current.audioPaths.isEmpty() }
                current.copy(
                    audioLibrary = snapshot.audios,
                    installedModels = snapshot.models,
                    audioPaths = restoreAudio?.let(::listOf) ?: current.audioPaths,
                    audioPath = restoreAudio ?: current.audioPath,
                    totalFiles = if (restoreAudio != null) 1 else current.totalFiles
                )
            }
            val current = _uiState.value
            if (
                !snapshot.hasIncompleteSession &&
                snapshot.selectedModelPath.isNotBlank() &&
                !current.modelLoaded &&
                current.modelPath.isBlank() &&
                current.state == SttState.IDLE
            ) {
                loadModel(snapshot.selectedModelPath, clearCompletedTarget = false)
            }
        }
    }

    /** route 재진입 시 다른 foreground service가 저장한 녹음/결과 인덱스를 다시 읽는다. */
    fun refreshLibraries() {
        loadMediaLibrary()
        loadResultLibrary()
    }

    /**
     * 미완료 checkpoint가 있으면 Service에 현재 실행 여부를 질의한다.
     * 살아 있는 Service는 snapshot을 회신하고, 새 Service는 RUNNING 계열을 INTERRUPTED로 조정한 뒤 종료한다.
     */
    private fun restoreIncompleteServiceSession() {
        viewModelScope.launch {
            val checkpoint = withContext(Dispatchers.IO) { sessionStore.latestIncomplete() } ?: return@launch
            val modelReadable = isManagedReadableFile(checkpoint.modelPath)
            val audioReadable = isManagedReadableFile(checkpoint.audioPath)
            _uiState.update {
                it.copy(
                    state = SttState.RUNNING,
                    modelLoaded = modelReadable,
                    modelPath = checkpoint.modelPath,
                    audioPath = checkpoint.audioPath,
                    progress = checkpoint.progress,
                    totalFiles = 1,
                    currentFileIndex = 0,
                    batchStatus = "이전 전사의 실행 상태를 확인하는 중...",
                    errorMessage = if (modelReadable && audioReadable) "" else "재개 입력 파일을 확인하세요"
                )
            }
            ContextCompat.startForegroundService(
                getApplication<Application>(),
                Intent(getApplication(), TranscriptionService::class.java).apply {
                    action = TranscriptionService.ACTION_QUERY
                }
            )
        }
    }

    private fun onServiceStatus(
        sessionId: String,
        statusName: String,
        progress: Float,
        currentChunk: Int,
        totalChunks: Int,
        detail: String,
        recordingGroupId: String,
        mediaId: String,
    ) {
        val status = runCatching { TranscriptionSessionStore.Status.valueOf(statusName) }.getOrNull() ?: return
        if (recordingGroupId.isNotBlank() && mediaId.isNotBlank()) {
            onRecordingGroupServiceStatus(
                sessionId = sessionId,
                recordingGroupId = recordingGroupId,
                mediaId = mediaId,
                status = status,
                childProgress = progress,
                detail = detail,
            )
            return
        }
        when (status) {
            TranscriptionSessionStore.Status.PREPARING,
            TranscriptionSessionStore.Status.RUNNING,
            TranscriptionSessionStore.Status.COOLING -> _uiState.update {
                it.copy(
                    state = SttState.RUNNING,
                    progress = progress.coerceIn(0f, 1f),
                    totalFiles = 1,
                    currentFileIndex = 0,
                    batchStatus = detail.ifBlank { "청크 $currentChunk/$totalChunks 처리 중" },
                    errorMessage = ""
                )
            }
            TranscriptionSessionStore.Status.COMPLETED -> viewModelScope.launch {
                val checkpoint = withContext(Dispatchers.IO) { sessionStore.load(sessionId) }
                val records = withContext(Dispatchers.IO) { recorder.loadAll() }
                val record = checkpoint?.let { completed ->
                    records.firstOrNull { it.sessionId == completed.sessionId } ?: records.firstOrNull {
                        it.sessionId.isBlank() &&
                            it.audioFile == File(completed.audioPath).name && it.note == completed.note
                    }
                }
                val completedTarget = checkpoint?.let(CompletedResultTarget::fromSession)
                _uiState.update {
                    it.copy(
                        state = SttState.DONE,
                        progress = 1f,
                        result = checkpoint?.toResult(
                            modelSize = checkpoint.modelPath.let { path -> "${File(path).length() / 1024 / 1024}MB" }
                        ),
                        lastReport = record?.let(recorder::formatReport).orEmpty(),
                        batchStatus = detail.ifBlank { "전사 완료" },
                        errorMessage = "",
                        completedResultTarget = completedTarget,
                        resultSessions = checkpoint?.let { completed ->
                            listOf(completed) + it.resultSessions.filterNot { old ->
                                old.sessionId == completed.sessionId
                            }
                        } ?: it.resultSessions,
                    )
                }
                _uiState.update { it.copy(history = records) }
                loadResultLibrary()
            }
            TranscriptionSessionStore.Status.CANCELLED,
            TranscriptionSessionStore.Status.INTERRUPTED -> {
                _uiState.update {
                    it.copy(
                        state = if (it.modelLoaded) SttState.READY else SttState.IDLE,
                        batchStatus = detail.ifBlank { "전사 중단" },
                        errorMessage = ""
                    )
                }
                loadResultLibrary()
            }
            TranscriptionSessionStore.Status.FAILED -> {
                _uiState.update {
                    it.copy(state = SttState.ERROR, batchStatus = "", errorMessage = detail.ifBlank { "전사 실패" })
                }
                loadResultLibrary()
            }
        }
    }

    private fun onRecordingGroupServiceStatus(
        sessionId: String,
        recordingGroupId: String,
        mediaId: String,
        status: TranscriptionSessionStore.Status,
        childProgress: Float,
        detail: String,
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                recordingCoordinator.onChildEvent(
                    RecordingTranscriptionCoordinator.ChildEvent(
                        groupId = recordingGroupId,
                        mediaId = mediaId,
                        sttSessionId = sessionId,
                        status = status,
                        detail = detail,
                    )
                )
            }
            if (result !is RecordingTranscriptionCoordinator.EventResult.Updated) return@launch
            var group = result.group
            if (result.launchNext) {
                // Android 14+에서는 background broadcast receiver/ViewModel이 새 microphone/dataSync
                // foreground service를 시작할 수 없다. The terminal service claims and launches the
                // next child before it publishes this event, so the UI only reloads that checkpoint.
                group = withContext(Dispatchers.IO) {
                    recordingGroupStore.load(group.groupId) ?: group
                }
            }
            val groups = withContext(Dispatchers.IO) { recordingGroupStore.listAll() }
            val completedTarget = if (group.isTerminal) CompletedResultTarget.fromGroup(group) else null
            val overallProgress = if (group.children.isEmpty()) {
                0f
            } else {
                ((group.completedChildren + if (!group.isTerminal) childProgress.coerceIn(0f, 1f) else 0f) /
                    group.children.size.toFloat()).coerceIn(0f, 1f)
            }
            _uiState.update { current ->
                current.copy(
                    state = when (group.status) {
                        RecordingTranscriptionGroupStore.GroupStatus.COMPLETED,
                        RecordingTranscriptionGroupStore.GroupStatus.PARTIAL_COMPLETED,
                        -> SttState.DONE
                        RecordingTranscriptionGroupStore.GroupStatus.FAILED,
                        RecordingTranscriptionGroupStore.GroupStatus.MODEL_REQUIRED,
                        -> SttState.ERROR
                        RecordingTranscriptionGroupStore.GroupStatus.CANCELLED,
                        RecordingTranscriptionGroupStore.GroupStatus.INTERRUPTED,
                        -> if (current.modelLoaded) SttState.READY else SttState.IDLE
                        else -> SttState.RUNNING
                    },
                    progress = overallProgress,
                    totalFiles = group.children.size,
                    currentFileIndex = group.currentChildIndex,
                    batchStatus = groupStatusText(group, detail),
                    errorMessage = if (group.status in setOf(
                            RecordingTranscriptionGroupStore.GroupStatus.FAILED,
                            RecordingTranscriptionGroupStore.GroupStatus.MODEL_REQUIRED,
                        )
                    ) group.errorMessage else "",
                    recordingGroups = groups,
                    completedResultTarget = completedTarget ?: current.completedResultTarget,
                )
            }
            if (group.isTerminal) {
                loadResultLibrary()
                loadHistory()
            }
        }
    }

    private fun groupStatusText(group: RecordingTranscriptionGroupStore.Group, detail: String): String = when (group.status) {
        RecordingTranscriptionGroupStore.GroupStatus.COMPLETED -> "녹음 전체 ${group.children.size}개 순차 전사 완료"
        RecordingTranscriptionGroupStore.GroupStatus.PARTIAL_COMPLETED ->
            "보존 청크 ${group.children.size}개 전사 완료 · 제외 ${group.excludedSequences.size}개"
        RecordingTranscriptionGroupStore.GroupStatus.FAILED -> group.errorMessage.ifBlank { "녹음 그룹 전사 실패" }
        RecordingTranscriptionGroupStore.GroupStatus.CANCELLED -> "녹음 그룹 전사 취소"
        RecordingTranscriptionGroupStore.GroupStatus.INTERRUPTED -> "녹음 그룹 전사 재개 확인 필요"
        RecordingTranscriptionGroupStore.GroupStatus.MODEL_REQUIRED -> "전사 모델 설치 또는 선택 필요"
        else -> "${group.currentChildIndex + 1}/${group.children.size} 녹음 청크 · ${detail.ifBlank { "전사 중" }}"
    }

    private fun clearCompletedResultPersistence() {
        completedResultTargetStore.clear()
        cancelCompletedResultNotification()
    }

    private fun cancelCompletedResultNotification() {
        getApplication<Application>()
            .getSystemService(NotificationManager::class.java)
            .cancel(TranscriptionService.COMPLETION_NOTIFICATION_ID)
    }

    private fun startForegroundTranscription(modelPath: String, audioPath: String, note: String) {
        if (!isManagedReadableFile(modelPath) || !isManagedReadableFile(audioPath)) {
            _uiState.update {
                it.copy(state = SttState.ERROR, errorMessage = "전사는 앱 내부에 stage된 모델·오디오 파일만 사용할 수 있습니다")
            }
            return
        }
        clearCompletedResultPersistence()
        _uiState.update {
            it.copy(
                state = SttState.RUNNING,
                progress = 0f,
                totalFiles = 1,
                currentFileIndex = 0,
                batchStatus = "Foreground 전사 서비스 시작 중...",
                errorMessage = "",
                completedResultTarget = null,
            )
        }
        viewModelScope.launch {
            ContextCompat.startForegroundService(
                getApplication<Application>(),
                Intent(getApplication(), TranscriptionService::class.java).apply {
                    action = TranscriptionService.ACTION_START
                    putExtra(TranscriptionService.EXTRA_MODEL_PATH, modelPath)
                    putExtra(TranscriptionService.EXTRA_AUDIO_PATH, audioPath)
                    putExtra(TranscriptionService.EXTRA_NOTE, note.take(MAX_AUTOMATION_NOTE_LENGTH))
                }
            )
        }
    }

    private fun isSessionBusy(): Boolean = activeSession?.isActive == true ||
        _uiState.value.state in setOf(
            SttState.LOADING_MODEL,
            SttState.RUNNING,
            SttState.CANCELLING
        )

    private fun rejectIfSessionBusy(action: String): Boolean {
        if (!isSessionBusy()) return false
        _uiState.update { it.copy(errorMessage = "실행 중에는 $action 할 수 없습니다") }
        return true
    }

    private fun launchExclusiveSession(name: String, block: suspend () -> Unit) {
        if (rejectIfSessionBusy(name)) return

        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                sessionMutex.withLock { block() }
            } catch (cancelled: CancellationException) {
                AppLog.i("SttViewModel", "세션 취소: $name")
                _uiState.update {
                    it.copy(
                        state = if (it.modelLoaded) SttState.READY else SttState.IDLE,
                        batchStatus = "전사 취소됨",
                        errorMessage = ""
                    )
                }
                throw cancelled
            } finally {
                if (activeSession === currentCoroutineContext()[Job]) {
                    activeSession = null
                }
            }
        }
        activeSession = job
        job.start()
    }

    /** 현재 청크가 끝나는 즉시 세션을 중지한다. 진행 중인 native 호출은 안전하게 반환된 뒤 종료된다. */
    fun cancelActiveSession() {
        val job = activeSession
        if (job == null || !job.isActive) {
            getApplication<Application>().startService(
                Intent(getApplication(), TranscriptionService::class.java)
                    .setAction(TranscriptionService.ACTION_CANCEL)
            )
            _uiState.update {
                it.copy(state = SttState.CANCELLING, batchStatus = "현재 작업을 안전하게 중지하는 중...", errorMessage = "")
            }
            return
        }
        _uiState.update {
            it.copy(
                state = SttState.CANCELLING,
                batchStatus = "현재 작업을 안전하게 중지하는 중...",
                errorMessage = ""
            )
        }
        job.cancel(CancellationException("사용자가 전사 세션을 취소함"))
    }

    fun loadModel(path: String) = loadModel(path, clearCompletedTarget = true)

    private fun loadModel(path: String, clearCompletedTarget: Boolean) {
        if (path.isBlank()) {
            _uiState.update { it.copy(state = SttState.ERROR, errorMessage = "모델 경로가 비어 있습니다") }
            return
        }
        launchExclusiveSession("모델을 변경") {
            if (clearCompletedTarget) clearCompletedResultPersistence()
            _uiState.update {
                it.copy(
                    state = SttState.LOADING_MODEL,
                    completedResultTarget = if (clearCompletedTarget) null else it.completedResultTarget,
                )
            }
            val verification = withContext(Dispatchers.IO) {
                val file = File(path)
                val readable = isManagedReadableFile(path) && file.extension.equals("bin", ignoreCase = true)
                readable && ModelTrustPolicy.isTrusted(file, allowCustomModels = BuildConfig.DEBUG)
            }
            val ok = verification
            if (ok) {
                withContext(Dispatchers.IO) { mediaLibraryStore.selectModel(path) }
            }
            _uiState.update {
                it.copy(
                    state = if (ok) SttState.READY else SttState.ERROR,
                    modelLoaded = ok,
                    modelPath = path,
                    errorMessage = if (!ok) {
                        "모델을 불러오지 못했습니다. 카탈로그 모델은 무결성 검증이 필요합니다."
                    } else {
                        ""
                    }
                )
            }
            if (ok) loadMediaLibrary()
        }
    }

    fun setAudioPath(path: String) {
        if (rejectIfSessionBusy("오디오를 변경")) return
        if (!isManagedReadableFile(path)) {
            _uiState.update { it.copy(errorMessage = "앱 내부 오디오 파일을 찾을 수 없습니다") }
            return
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { mediaLibraryStore.selectAudio(path) }
            clearCompletedResultPersistence()
            _uiState.update { it.withPreparedAudio(listOf(path)) }
            loadMediaLibrary()
        }
    }

    /** 자동 실행은 앱 내부에 stage된 읽기 가능한 파일만 허용한다. */
    private fun isManagedReadableFile(path: String): Boolean = try {
        val root = getApplication<Application>().filesDir.canonicalFile
        val candidate = File(path).canonicalFile
        candidate.isFile && candidate.canRead() &&
            candidate.path.startsWith(root.path + File.separator)
    } catch (_: Exception) {
        false
    }

    /**
     * SAF URI로 선택한 오디오 파일을 앱 내부로 복사.
     * 다운로드 폴더 등 외부 저장소에서 선택한 파일을 whisper.cpp가 읽을 수 있게 함.
     */
    fun copyAudioFromUri(uri: android.net.Uri) {
        launchExclusiveSession("오디오 파일을 가져오기") {
            clearCompletedResultPersistence()
            _uiState.update {
                it.copy(state = SttState.LOADING_MODEL, errorMessage = "", completedResultTarget = null)
            }
            val copied = withContext(Dispatchers.IO) { copyAudioUri(uri) }
            if (copied == null) {
                _uiState.update { it.copy(state = SttState.ERROR, errorMessage = "파일 복사 실패") }
                return@launchExclusiveSession
            }
            withContext(Dispatchers.IO) {
                val durationMs = AudioDecoder.durationMs(copied.path) ?: 0L
                mediaLibraryStore.registerAudio(File(copied.path), copied.displayName, durationMs)
                mediaLibraryStore.selectAudio(copied.path)
            }
            _uiState.update { current -> current.withPreparedAudio(listOf(copied.path)) }
            loadMediaLibrary()
        }
    }

    /** URI에서 파일명 추출 */
    private fun queryFileName(uri: android.net.Uri, resolver: android.content.ContentResolver): String {
        var name = "audio_${System.currentTimeMillis()}.wav"
        val cursor = resolver.query(uri, null, null, null, null)
        cursor?.use {
            val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && it.moveToFirst()) {
                it.getString(nameIndex)?.let { n -> name = n }
            }
        }
        return name
    }

    private data class CopiedAudio(val path: String, val displayName: String)

    /** 동일 표시명·복사 중 종료가 기존 장시간 원본을 덮어쓰지 않도록 UUID+part를 사용한다. */
    private fun copyAudioUri(uri: Uri): CopiedAudio? {
        return try {
            val app = getApplication<Application>()
            val resolver = app.contentResolver
            val sourceName = queryFileName(uri, resolver)
            val extension = AudioImportPolicy.safeExtension(sourceName)
                ?: throw IllegalArgumentException("unsupported audio extension")
            val importDirectory = File(app.filesDir, "imported_audio").apply { mkdirs() }
            val destFile = File(importDirectory, "audio_${UUID.randomUUID()}.$extension")
            val pendingFile = File(app.filesDir, ".${destFile.name}.part")
            resolver.openInputStream(uri)?.use { input ->
                AudioImportFileWriter.copy(input, pendingFile, destFile)
            } ?: throw IllegalStateException("파일 열기 실패")
            AppLog.i("SttViewModel", "오디오 가져오기 완료")
            CopiedAudio(destFile.absolutePath, sourceName)
        } catch (error: Exception) {
            AppLog.e("SttViewModel", "오디오 가져오기 실패", error)
            null
        }
    }

    /**
     * 다중 URI → 앱 내부로 복사 → audioPaths 설정.
     * 이미 선택된 목록이 있으면 뒤에 병합(중복 경로 제외).
     */
    fun copyAudioFromUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        launchExclusiveSession("오디오 목록을 변경") {
            clearCompletedResultPersistence()
            _uiState.update {
                it.copy(state = SttState.LOADING_MODEL, errorMessage = "", completedResultTarget = null)
            }
            val existing = _uiState.value.audioPaths.toMutableList()
            val added = mutableListOf<String>()

            uris.forEach { uri ->
                val copied = withContext(Dispatchers.IO) {
                    copyAudioUri(uri)
                }
                if (copied != null && copied.path !in existing && copied.path !in added) {
                    withContext(Dispatchers.IO) {
                        val durationMs = AudioDecoder.durationMs(copied.path) ?: 0L
                        mediaLibraryStore.registerAudio(File(copied.path), copied.displayName, durationMs)
                    }
                    added.add(copied.path)
                }
            }

            val merged = existing + added
            if (merged.isNotEmpty()) {
                _uiState.update {
                    it.withPreparedAudio(merged).copy(
                        errorMessage = if (added.isEmpty() && existing.isNotEmpty()) {
                            "새 파일이 추가되지 않았습니다"
                        } else {
                            ""
                        }
                    )
                }
                withContext(Dispatchers.IO) { mediaLibraryStore.selectAudio(merged.first()) }
                loadMediaLibrary()
            } else {
                _uiState.update {
                    it.copy(state = SttState.ERROR, errorMessage = "파일 복사 실패")
                }
            }
        }
    }

    /** 모든 생산 전사는 checkpoint를 갖는 Foreground Service 단일 경로로 실행한다. */
    fun runBatchBenchmark() {
        val current = _uiState.value
        if (rejectIfSessionBusy("새 전사를 시작")) return
        if (!current.modelLoaded) {
            _uiState.update { it.copy(state = SttState.ERROR, errorMessage = "모델을 먼저 로드하세요") }
            return
        }
        if (current.audioPaths.isEmpty()) {
            _uiState.update { it.copy(state = SttState.ERROR, errorMessage = "오디오 파일을 선택하세요") }
            return
        }

        batchInputError(current.audioPaths)?.let { message ->
            _uiState.update {
                it.copy(
                    state = SttState.ERROR,
                    errorMessage = message,
                )
            }
            return
        }
        startForegroundTranscription(current.modelPath, current.audioPaths.single(), "")
    }

    /** 최근 직접 녹음을 READY sequence 순서로 기존 단일 파일 Service에 전달한다. */
    fun startRecordingGroupTranscription(recordingSessionId: String, allowPartial: Boolean) {
        if (rejectIfSessionBusy("녹음 그룹 전사를 시작")) return
        val current = _uiState.value
        val modelPath = current.modelPath.ifBlank { mediaLibraryStore.selectedModelPath() }
        clearCompletedResultPersistence()
        _uiState.update {
            it.copy(
                state = SttState.RUNNING,
                progress = 0f,
                currentFileIndex = 0,
                batchStatus = "녹음 청크 무결성을 확인하는 중...",
                errorMessage = "",
                completedResultTarget = null,
            )
        }
        viewModelScope.launch {
            when (val result = withContext(Dispatchers.IO) {
                recordingCoordinator.start(recordingSessionId, modelPath, allowPartial)
            }) {
                is RecordingTranscriptionCoordinator.StartResult.Started -> {
                    val group = result.group
                    _uiState.update {
                        it.copy(
                            state = SttState.RUNNING,
                            modelLoaded = true,
                            modelPath = group.modelPath,
                            progress = 0f,
                            totalFiles = group.children.size,
                            currentFileIndex = 0,
                            batchStatus = "1/${group.children.size} 녹음 청크 전사 시작",
                            recordingGroups = listOf(group) + it.recordingGroups.filterNot { old -> old.groupId == group.groupId },
                            errorMessage = "",
                        )
                    }
                    loadMediaLibrary()
                }
                is RecordingTranscriptionCoordinator.StartResult.PartialConfirmationRequired -> {
                    _uiState.update {
                        it.copy(
                            state = if (it.modelLoaded) SttState.READY else SttState.IDLE,
                            batchStatus = "일부 보존 녹음은 범위 확인 뒤 시작할 수 있습니다.",
                            errorMessage = "전사 제외 청크: ${result.excludedSequences.joinToString()}",
                        )
                    }
                }
                is RecordingTranscriptionCoordinator.StartResult.ModelRequired -> {
                    loadResultLibrary()
                    _uiState.update {
                        it.copy(
                            state = SttState.ERROR,
                            modelLoaded = false,
                            batchStatus = "아래 모델 설치 또는 모델 변경에서 사용할 모델을 준비하세요.",
                            errorMessage = result.group.errorMessage,
                        )
                    }
                }
                is RecordingTranscriptionCoordinator.StartResult.Blocked -> {
                    _uiState.update {
                        it.copy(
                            state = if (it.modelLoaded) SttState.READY else SttState.IDLE,
                            batchStatus = "",
                            errorMessage = result.reason,
                        )
                    }
                }
            }
        }
    }

    /** 파일 1개 제거 */
    fun removeAudioFile(index: Int) {
        if (rejectIfSessionBusy("오디오 목록을 변경")) return
        val current = _uiState.value
        val newPaths = current.audioPaths.toMutableList()
        if (index in newPaths.indices) {
            newPaths.removeAt(index)
            clearCompletedResultPersistence()
            _uiState.update { it.withPreparedAudio(newPaths) }
        }
    }

    fun clearAudioSelection() {
        if (rejectIfSessionBusy("오디오 선택을 해제")) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { mediaLibraryStore.clearSelectedAudio() }
            clearCompletedResultPersistence()
            _uiState.update { it.withPreparedAudio(emptyList()) }
        }
    }

    /** 전사 결과와 모든 파생 데이터를 삭제한다. 원본 오디오는 유지한다. */
    fun deleteTranscriptionResult(sessionId: String) {
        viewModelScope.launch {
            val checkpoint = withContext(Dispatchers.IO) { sessionStore.load(sessionId) }
            if (checkpoint == null) {
                loadResultLibrary()
                return@launch
            }
            if (checkpoint.status in RESULT_DELETE_BLOCKED_STATUSES) {
                _uiState.update { it.copy(errorMessage = "진행 중이거나 재개 가능한 전사 결과는 삭제할 수 없습니다") }
                return@launch
            }
            val sessionResult = checkpoint.toResult()
            val source = TranscriptSourceRef(TranscriptSourceType.TRANSCRIPTION_SESSION, sessionId)
            val deleted = withContext(Dispatchers.IO) {
                val derivedDeleted = deleteDerivedData(source)
                val checkpointDeleted = derivedDeleted && sessionStore.delete(sessionId)
                if (checkpointDeleted && checkpoint.status == TranscriptionSessionStore.Status.COMPLETED) {
                    recorder.deleteMatchingResult(
                        sessionId = checkpoint.sessionId,
                        audioFile = checkpoint.audioPath,
                        modelName = File(checkpoint.modelPath).name,
                        note = checkpoint.note,
                        text = sessionResult.text
                    )
                }
                checkpointDeleted
            }
            if (!deleted) {
                _uiState.update { it.copy(errorMessage = "전사 결과를 삭제하지 못했습니다") }
                return@launch
            }
            val removedCompletedTarget = CompletedResultTargetStore.Target.create(
                CompletedResultTargetStore.Type.TRANSCRIPTION_SESSION,
                sessionId,
            )?.let(completedResultTargetStore::clearIfMatches) == true
            if (removedCompletedTarget) cancelCompletedResultNotification()
            _uiState.update { current ->
                current.copy(
                    resultSessions = current.resultSessions.filterNot { it.sessionId == sessionId },
                    result = current.result.takeUnless { sessionResult.text == it?.text },
                    lastReport = if (current.result?.text == sessionResult.text) "" else current.lastReport,
                    errorMessage = "",
                    completedResultTarget = current.completedResultTarget?.takeUnless { target ->
                        target.type == CompletedResultTarget.Type.TRANSCRIPTION_SESSION && target.id == sessionId
                    },
                )
            }
            loadHistory()
        }
    }

    /** 부모 그룹·child 전사·파생 데이터를 삭제한다. 직접 녹음 원본은 유지한다. */
    fun deleteRecordingGroupResult(groupId: String) {
        viewModelScope.launch {
            val group = withContext(Dispatchers.IO) { recordingGroupStore.load(groupId) }
            if (group == null) {
                loadResultLibrary()
                return@launch
            }
            if (!group.isTerminal || group.status == RecordingTranscriptionGroupStore.GroupStatus.INTERRUPTED) {
                _uiState.update { it.copy(errorMessage = "진행 중이거나 재개 가능한 그룹 결과는 삭제할 수 없습니다") }
                return@launch
            }
            val deleted = withContext(Dispatchers.IO) {
                val childSessionIds = group.children
                    .mapNotNull { child -> child.sttSessionId.takeIf { it.isNotBlank() } }
                    .distinct()
                val checkpoints = childSessionIds.mapNotNull(sessionStore::load)
                val sources = childSessionIds.map { sessionId ->
                    TranscriptSourceRef(TranscriptSourceType.TRANSCRIPTION_SESSION, sessionId)
                } + TranscriptSourceRef(TranscriptSourceType.RECORDING_GROUP, groupId)
                // map은 모든 정리를 끝까지 실행한다. 한 항목 실패가 뒤 child 정리를 건너뛰지 않는다.
                val derivedDeleted = sources.map(::deleteDerivedData).all { it }
                val checkpointsDeleted = checkpoints.map(::deleteSessionArtifacts).all { it }
                derivedDeleted && checkpointsDeleted && recordingGroupStore.delete(groupId)
            }
            if (!deleted) {
                _uiState.update { it.copy(errorMessage = "그룹 전사 결과를 모두 삭제하지 못했습니다") }
                return@launch
            }
            val removedCompletedTarget = CompletedResultTargetStore.Target.create(
                CompletedResultTargetStore.Type.RECORDING_GROUP,
                groupId,
            )?.let(completedResultTargetStore::clearIfMatches) == true
            if (removedCompletedTarget) cancelCompletedResultNotification()
            _uiState.update { current ->
                current.copy(
                    recordingGroups = current.recordingGroups.filterNot { it.groupId == groupId },
                    resultSessions = current.resultSessions.filterNot { session -> session.recordingGroupId == groupId },
                    errorMessage = "",
                    completedResultTarget = current.completedResultTarget?.takeUnless { target ->
                        target.type == CompletedResultTarget.Type.RECORDING_GROUP && target.id == groupId
                    },
                )
            }
            loadHistory()
        }
    }

    private fun deleteSessionArtifacts(checkpoint: TranscriptionSessionStore.Checkpoint): Boolean {
        val result = checkpoint.toResult()
        val deleted = sessionStore.delete(checkpoint.sessionId)
        if (deleted && checkpoint.status == TranscriptionSessionStore.Status.COMPLETED) {
            recorder.deleteMatchingResult(
                sessionId = checkpoint.sessionId,
                audioFile = checkpoint.audioPath,
                modelName = File(checkpoint.modelPath).name,
                note = checkpoint.note,
                text = result.text,
            )
        }
        return deleted
    }

    /** 결과 source의 로컬 파생 데이터와 아직 실행 가능한 Drive work를 함께 폐기한다. */
    private fun deleteDerivedData(source: TranscriptSourceRef): Boolean {
        val summarySource = SummaryRequestPolicy.Source(
            type = when (source.type) {
                TranscriptSourceType.TRANSCRIPTION_SESSION -> SummarySessionStore.SourceType.TRANSCRIPTION_SESSION
                TranscriptSourceType.RECORDING_GROUP -> SummarySessionStore.SourceType.RECORDING_GROUP
            },
            id = source.id,
        )
        val summaryDeleted = summarySessionStore.delete(summarySource)
        val chatDeleted = listOf(
            transcriptChatIndexStore.delete(source),
            transcriptChatSessionStore.delete(source),
            transcriptPreciseSearchStore.delete(source),
        ).all { it }
        val driveDeleted = driveUploadScheduler.removeSource(source)
        return summaryDeleted && chatDeleted && driveDeleted
    }

    /** 보관함 항목만 제거한다. 파일과 기존 전사 결과는 보존한다. */
    fun forgetAudioFromLibrary(path: String) {
        if (rejectIfSessionBusy("오디오 보관함을 변경")) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { mediaLibraryStore.forgetAudio(path) }
            _uiState.update { current ->
                val shouldClear = current.audioPath == path
                current.copy(
                    audioLibrary = current.audioLibrary.filterNot { it.path == path },
                    audioPaths = current.audioPaths.filterNot { it == path },
                    audioPath = if (shouldClear) current.audioPaths.firstOrNull { it != path }.orEmpty() else current.audioPath,
                    totalFiles = current.audioPaths.count { it != path }
                )
            }
        }
    }

    /** 실제 앱 내부 오디오 파일을 삭제한다. 재개 대상 세션의 입력 파일은 보호한다. */
    fun deleteAudioPermanently(path: String) {
        launchExclusiveSession("오디오 파일을 삭제") {
            val hasIncomplete = withContext(Dispatchers.IO) { sessionStore.hasIncompleteForAudio(path) }
            if (hasIncomplete) {
                _uiState.update { it.copy(errorMessage = "재개 가능한 전사에서 사용하는 오디오는 삭제할 수 없습니다") }
                return@launchExclusiveSession
            }
            val deleted = withContext(Dispatchers.IO) { mediaLibraryStore.deleteAudioFile(path) }
            if (!deleted) {
                _uiState.update { it.copy(errorMessage = "오디오 파일을 삭제하지 못했습니다") }
                return@launchExclusiveSession
            }
            _uiState.update { current ->
                val remainingPaths = current.audioPaths.filterNot { it == path }
                current.copy(
                    audioLibrary = current.audioLibrary.filterNot { it.path == path },
                    audioPaths = remainingPaths,
                    audioPath = if (current.audioPath == path) remainingPaths.firstOrNull().orEmpty() else current.audioPath,
                    totalFiles = remainingPaths.size,
                    currentFileIndex = 0,
                    batchStatus = "",
                    errorMessage = ""
                )
            }
        }
    }

    fun deleteInstalledModel(path: String) {
        val current = _uiState.value
        if (current.modelPath == path) {
            _uiState.update { it.copy(errorMessage = "현재 사용 중인 모델은 다른 모델로 변경한 뒤 삭제하세요") }
            return
        }
        launchExclusiveSession("모델 파일을 삭제") {
            val isResumeModel = withContext(Dispatchers.IO) {
                sessionStore.listAll().any {
                    it.modelPath == path && it.status in RESULT_DELETE_BLOCKED_STATUSES
                }
            }
            if (isResumeModel) {
                _uiState.update { it.copy(errorMessage = "재개 가능한 전사에서 사용하는 모델은 삭제할 수 없습니다") }
                return@launchExclusiveSession
            }
            val deleted = withContext(Dispatchers.IO) { mediaLibraryStore.deleteModelFile(path) }
            if (!deleted) {
                _uiState.update { it.copy(errorMessage = "모델 파일을 삭제하지 못했습니다") }
                return@launchExclusiveSession
            }
            loadMediaLibrary()
            _uiState.update { it.copy(errorMessage = "") }
        }
    }

    fun runBenchmark() = runBenchmarkInternal("")

    /**
     * 모델 로드 → 오디오 설정 → 전사를 하나의 코루틴에서 순차 보장.
     * broadcast/자동실행에서 사용.
     */
    fun loadAndTranscribe(modelPath: String, audioPath: String, note: String) {
        if (!isManagedReadableFile(modelPath) || !isManagedReadableFile(audioPath)) {
            _uiState.update {
                it.copy(
                    state = SttState.ERROR,
                    errorMessage = "자동 전사는 앱 내부에 stage된 모델·오디오 파일만 사용할 수 있습니다"
                )
            }
            return
        }
        if (rejectIfSessionBusy("새 전사를 시작")) return
        _uiState.update { it.copy(modelLoaded = true, modelPath = modelPath, audioPath = audioPath, state = SttState.READY) }
        startForegroundTranscription(modelPath, audioPath, note)
    }

    /** 모델 다운로드는 설치만 한다. 실제 전사 모델 전환은 사용자가 설치 목록에서 명시적으로 선택한다. */
    fun downloadModel(model: ModelDownloader.ModelInfo) {
        launchExclusiveSession("모델을 다운로드") {
            _uiState.update {
                it.copy(isDownloading = true, downloadProgress = 0f, downloadModelName = model.displayName,
                    errorMessage = "")
            }
            val file = modelDownloader.download(model) { prog ->
                _uiState.update { it.copy(downloadProgress = prog) }
            }
            if (file == null) {
                _uiState.update {
                    it.copy(isDownloading = false, state = SttState.ERROR,
                        errorMessage = "다운로드 실패: ${model.displayName}")
                }
                return@launchExclusiveSession
            }
            loadMediaLibrary()
            _uiState.update {
                it.copy(
                    isDownloading = false,
                    state = if (it.modelLoaded) SttState.READY else SttState.IDLE,
                    batchStatus = "다운로드 완료: ${file.name}. 모델 변경에서 '사용'을 선택하세요",
                    errorMessage = ""
                )
            }
        }
    }

    /**
     * 히스토리에서 특정 오디오 재전사.
     * 모델이 로드되어 있지 않으면 현재/기본 모델 경로로 자동 로드 후 전사.
     */
    fun retranscribe(audioFile: String) {
        val baseDir = getApplication<Application>().filesDir.absolutePath
        val fullPath = if (audioFile.startsWith("/")) audioFile else "$baseDir/$audioFile"
        val current = _uiState.value
        if (!isManagedReadableFile(fullPath)) {
            _uiState.update {
                it.copy(state = SttState.ERROR, errorMessage = "재전사할 앱 내부 오디오 파일을 찾을 수 없습니다")
            }
            return
        }
        if (rejectIfSessionBusy("재전사를 시작")) return
        val modelPath = current.modelPath.ifBlank {
            mediaLibraryStore.selectedModelPath().ifBlank {
                ModelDownloader.MODELS.firstOrNull { it.displayName == "base" }
                    ?.installedFile(getApplication<Application>().filesDir)
                    ?.absolutePath
                    .orEmpty()
            }
        }
        if (!isManagedReadableFile(modelPath)) {
            _uiState.update { it.copy(state = SttState.ERROR, errorMessage = "재전사에 사용할 설치 모델을 먼저 선택하세요") }
            return
        }
        _uiState.update {
            it.copy(modelLoaded = true, modelPath = modelPath, audioPath = fullPath, state = SttState.READY)
        }
        startForegroundTranscription(modelPath, fullPath, "재전사_$audioFile")
    }

    private fun runBenchmarkInternal(note: String) {
        val current = _uiState.value
        if (rejectIfSessionBusy("새 전사를 시작")) return
        if (!current.modelLoaded) {
            _uiState.update { it.copy(state = SttState.ERROR, errorMessage = "모델을 먼저 로드하세요") }
            return
        }
        if (current.audioPath.isBlank()) {
            _uiState.update { it.copy(state = SttState.ERROR, errorMessage = "오디오 파일을 선택하세요") }
            return
        }

        startForegroundTranscription(current.modelPath, current.audioPath, note)
    }

    companion object {
        private const val MAX_AUTOMATION_NOTE_LENGTH = 200
        internal fun batchInputError(audioPaths: List<String>): String? = when {
            audioPaths.isEmpty() -> "오디오 파일을 선택하세요"
            audioPaths.size != 1 -> "현재는 체크포인트 안전성을 위해 오디오를 한 개씩 전사합니다"
            else -> null
        }
        val RESULT_DELETE_BLOCKED_STATUSES = setOf(
            TranscriptionSessionStore.Status.PREPARING,
            TranscriptionSessionStore.Status.RUNNING,
            TranscriptionSessionStore.Status.COOLING,
            TranscriptionSessionStore.Status.INTERRUPTED
        )
    }

    override fun onCleared() {
        try {
            getApplication<Application>().unregisterReceiver(serviceStatusReceiver)
        } catch (_: Exception) {
            // 이미 해제된 receiver
        }
        val session = activeSession
        if (session?.isActive == true) {
            session.cancel(CancellationException("ViewModel이 해제됨"))
        }
        super.onCleared()
    }
}
