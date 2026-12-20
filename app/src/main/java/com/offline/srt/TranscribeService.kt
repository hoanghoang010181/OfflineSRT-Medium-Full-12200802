package com.offline.srt

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TranscribeUiState(
    val isRunning: Boolean = false,
    val activeTaskType: String = "",
    val phaseText: String = "",
    val progress: Int = 0,
    val originalSegments: List<SrtSegment> = emptyList(),
    val segments: List<SrtSegment> = emptyList(),
    val error: String? = null,
    val toolSuccessMessage: String? = null,
    val completedMillis: Long = 0L
)

class TranscribeService : Service() {
    companion object {
        const val CHANNEL_ID = "offline_srt_channel"
        const val NOTIF_ID = 1001
        private val _state = MutableStateFlow(TranscribeUiState())
        val state: StateFlow<TranscribeUiState> = _state.asStateFlow()

        fun updateSegments(newSegments: List<SrtSegment>, alsoUpdateOriginal: Boolean = false) {
            _state.value = if (alsoUpdateOriginal) _state.value.copy(segments = newSegments, originalSegments = newSegments)
            else _state.value.copy(segments = newSegments)
        }
        fun restoreOriginalSegments() {
            val orig = _state.value.originalSegments
            if (orig.isNotEmpty()) _state.value = _state.value.copy(segments = orig)
        }
        fun clearError() { _state.value = _state.value.copy(error = null) }
        fun clearToolMessage() { _state.value = _state.value.copy(toolSuccessMessage = null) }

        fun startTranscribe(context: Context, audioUri: Uri, modelPath: String, language: String, translate: Boolean, threads: Int, maxChars: Int) {
            launchService(context, Intent(context, TranscribeService::class.java).apply {
                action = "TRANSCRIBE"; putExtra("audioUri", audioUri.toString()); putExtra("modelPath", modelPath)
                putExtra("language", language); putExtra("translate", translate); putExtra("threads", threads); putExtra("maxChars", maxChars)
            })
        }
        fun startExtractAudio(context: Context, videoUri: Uri, targetFormat: String, treeUri: Uri, baseName: String) {
            launchService(context, Intent(context, TranscribeService::class.java).apply {
                action = "EXTRACT_AUDIO"; putExtra("videoUri", videoUri.toString()); putExtra("targetFormat", targetFormat)
                putExtra("treeUri", treeUri.toString()); putExtra("baseName", baseName)
            })
        }
        fun startSplitMedia(context: Context, mediaUri: Uri, intervalSeconds: Int, treeUri: Uri, baseName: String) {
            launchService(context, Intent(context, TranscribeService::class.java).apply {
                action = "SPLIT_MEDIA"; putExtra("mediaUri", mediaUri.toString()); putExtra("intervalSeconds", intervalSeconds)
                putExtra("treeUri", treeUri.toString()); putExtra("baseName", baseName)
            })
        }
        fun startTranslateSrt(context: Context, sourceLang: String, targetLang: String, bilingual: Boolean, originalFirst: Boolean) {
            launchService(context, Intent(context, TranscribeService::class.java).apply {
                action = "TRANSLATE_SRT"; putExtra("sourceLang", sourceLang); putExtra("targetLang", targetLang)
                putExtra("bilingual", bilingual); putExtra("originalFirst", originalFirst)
            })
        }
        fun cancelTask(context: Context) {
            context.startService(Intent(context, TranscribeService::class.java).apply { action = "CANCEL" })
        }
        private fun launchService(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var currentJob: Job? = null
    @Volatile private var cancelled = false

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); createChannel() }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "CANCEL" -> {
                cancelled = true; WhisperBridge.nativeAbort(); currentJob?.cancel()
                _state.value = _state.value.copy(isRunning = false, phaseText = "Đã hủy tác vụ.", progress = 0)
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
            "TRANSCRIBE" -> {
                val uriStr = intent.getStringExtra("audioUri") ?: return START_NOT_STICKY
                val modelPath = intent.getStringExtra("modelPath") ?: return START_NOT_STICKY
                cancelled = false; startForeground(NOTIF_ID, buildNotif("Đang chạy nền: Chép lời Whisper Medium..."))
                runTranscription(Uri.parse(uriStr), modelPath, intent.getStringExtra("language") ?: "vi",
                    intent.getBooleanExtra("translate", false), intent.getIntExtra("threads", 4), intent.getIntExtra("maxChars", 42))
            }
            "EXTRACT_AUDIO" -> {
                val vUri = Uri.parse(intent.getStringExtra("videoUri") ?: return START_NOT_STICKY)
                val tUri = Uri.parse(intent.getStringExtra("treeUri") ?: return START_NOT_STICKY)
                cancelled = false; startForeground(NOTIF_ID, buildNotif("Đang chạy nền: Tách Audio từ Video..."))
                runExtractAudio(vUri, intent.getStringExtra("targetFormat") ?: "m4a", tUri, intent.getStringExtra("baseName") ?: "audio")
            }
            "SPLIT_MEDIA" -> {
                val mUri = Uri.parse(intent.getStringExtra("mediaUri") ?: return START_NOT_STICKY)
                val tUri = Uri.parse(intent.getStringExtra("treeUri") ?: return START_NOT_STICKY)
                cancelled = false; startForeground(NOTIF_ID, buildNotif("Đang chạy nền: Cắt file thành nhiều phần..."))
                runSplitMedia(mUri, intent.getIntExtra("intervalSeconds", 60), tUri, intent.getStringExtra("baseName") ?: "part")
            }
            "TRANSLATE_SRT" -> {
                cancelled = false; startForeground(NOTIF_ID, buildNotif("Đang chạy nền: Tạo phụ đề song ngữ..."))
                runTranslateSrt(intent.getStringExtra("sourceLang") ?: "auto", intent.getStringExtra("targetLang") ?: "vi",
                    intent.getBooleanExtra("bilingual", true), intent.getBooleanExtra("originalFirst", true))
            }
        }
        return START_NOT_STICKY
    }

    private fun runWithWakeLock(taskType: String, block: suspend () -> Unit) {
        currentJob?.cancel()
        currentJob = scope.launch {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OfflineSRT::WakeLock")
            wakeLock.acquire(120 * 60 * 1000L)
            try {
                _state.value = _state.value.copy(isRunning = true, activeTaskType = taskType, error = null, toolSuccessMessage = null, progress = 0)
                block()
            } catch (e: Exception) {
                if (!cancelled) _state.value = _state.value.copy(isRunning = false, error = e.message ?: "Đã xảy ra lỗi.")
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
        }
    }

    private fun runTranscription(audioUri: Uri, modelPath: String, language: String, translate: Boolean, threads: Int, maxChars: Int) =
        runWithWakeLock("TRANSCRIBE") {
            val startTs = System.currentTimeMillis(); var ctxPtr = 0L
            try {
                _state.value = _state.value.copy(phaseText = "Bước 1/3: Đang giải mã âm thanh sang 16kHz...", progress = 0)
                val pcm = AudioDecoder.decodeTo16kMonoFloat(applicationContext, audioUri, { cancelled }) {
                    _state.value = _state.value.copy(progress = it); updateNotif("Đang giải mã âm thanh: $it%")
                }
                if (cancelled) return@runWithWakeLock
                _state.value = _state.value.copy(phaseText = "Bước 2/3: Đang nạp mô hình AI Offline (Medium ~1.53 GB)...", progress = 0)
                updateNotif("Đang nạp mô hình Whisper Medium...")
                ctxPtr = if (modelPath.startsWith("ASSET:")) WhisperBridge.nativeInitFromAsset(applicationContext.assets, modelPath.removePrefix("ASSET:"))
                else WhisperBridge.nativeInit(modelPath)
                if (ctxPtr == 0L) throw RuntimeException("Không thể nạp mô hình AI (có thể thiếu RAM hoặc file hỏng).")

                _state.value = _state.value.copy(phaseText = "Bước 3/3: AI đang chép lời chạy nền...", progress = 0)
                val collected = mutableListOf<SrtSegment>(); var idx = 1
                val code = WhisperBridge.nativeTranscribe(ctxPtr, pcm, language, translate, threads, maxChars, object : TranscribeCallback {
                    override fun onProgress(progress: Int) { _state.value = _state.value.copy(progress = progress); updateNotif("AI đang chép lời: $progress%") }
                    override fun onSegment(startMs: Long, endMs: Long, text: String) {
                        val clean = text.trim(); if (clean.isNotEmpty()) collected.add(SrtSegment(idx++, startMs, endMs, clean))
                    }
                })
                if (cancelled || code == -2) return@runWithWakeLock
                if (code != 0) throw RuntimeException("Lỗi xử lý Whisper (mã $code)")
                _state.value = _state.value.copy(isRunning = false, phaseText = "Hoàn tất ${collected.size} đoạn phụ đề!", progress = 100,
                    originalSegments = collected, segments = collected, completedMillis = System.currentTimeMillis() - startTs)
                showDoneNotif("Đã chép lời xong ${collected.size} đoạn phụ đề!")
            } finally { if (ctxPtr != 0L) WhisperBridge.nativeFree(ctxPtr) }
        }

    private fun runExtractAudio(videoUri: Uri, targetFormat: String, treeUri: Uri, baseName: String) =
        runWithWakeLock("EXTRACT") {
            _state.value = _state.value.copy(phaseText = "Đang tách âm thanh từ video...")
            val outName = MediaTools.extractAudioFromVideo(applicationContext, videoUri, targetFormat, treeUri, baseName, { cancelled }) {
                _state.value = _state.value.copy(progress = it); updateNotif("Đang tách audio: $it%")
            }
            _state.value = _state.value.copy(isRunning = false, phaseText = "Hoàn tất tách Audio!", progress = 100,
                toolSuccessMessage = "Đã chuyển Video thành Audio thành công!\nFile đã lưu: $outName")
            showDoneNotif("Tách Audio xong: $outName")
        }

    private fun runSplitMedia(mediaUri: Uri, intervalSec: Int, treeUri: Uri, baseName: String) =
        runWithWakeLock("SPLIT") {
            _state.value = _state.value.copy(phaseText = "Đang cắt thành nhiều phần (${intervalSec}s/phần)...")
            val files = MediaTools.splitMediaEqualParts(applicationContext, mediaUri, intervalSec, treeUri, baseName, { cancelled }) {
                _state.value = _state.value.copy(progress = it); updateNotif("Đang cắt file: $it%")
            }
            val preview = files.take(5).joinToString("\n• ", prefix = "• ") + if (files.size > 5) "\n... và ${files.size - 5} file khác" else ""
            _state.value = _state.value.copy(isRunning = false, phaseText = "Hoàn tất cắt ${files.size} phần!", progress = 100,
                toolSuccessMessage = "Đã cắt xong thành ${files.size} phần bằng nhau:\n$preview")
            showDoneNotif("Đã cắt xong ${files.size} phần!")
        }

    private fun runTranslateSrt(sourceLang: String, targetLang: String, bilingual: Boolean, originalFirst: Boolean) =
        runWithWakeLock("TRANSLATE") {
            val baseSegments = _state.value.originalSegments.ifEmpty { _state.value.segments }
            require(baseSegments.isNotEmpty()) { "Chưa có phụ đề gốc để dịch." }
            val translated = SrtTranslator.translateSegmentsToBilingual(baseSegments, sourceLang, targetLang, bilingual, originalFirst, { cancelled }) { s, p ->
                _state.value = _state.value.copy(phaseText = s, progress = p); updateNotif(s)
            }
            _state.value = _state.value.copy(isRunning = false, phaseText = "Đã chuyển sang phụ đề song ngữ!", progress = 100,
                segments = translated, toolSuccessMessage = "Đã tạo xong phụ đề (${translated.size} đoạn)!")
            showDoneNotif("Đã chuyển SRT song ngữ xong!")
        }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Xử lý phụ đề & Media chạy nền", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }
    private fun buildNotif(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("Offline SRT Studio").setContentText(text).setSmallIcon(R.drawable.ic_launcher).setOngoing(true).build()
    private fun updateNotif(text: String) { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotif(text)) }
    private fun showDoneNotif(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID + 1,
            NotificationCompat.Builder(this, CHANNEL_ID).setContentTitle("Offline SRT Studio - Hoàn tất")
                .setContentText(text).setSmallIcon(R.drawable.ic_launcher).setAutoCancel(true).build())
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
