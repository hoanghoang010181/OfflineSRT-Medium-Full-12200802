package com.offline.srt

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { OfflineSrtApp() } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OfflineSrtApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val serviceState by TranscribeService.state.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var audioUri by remember { mutableStateOf<Uri?>(null) }
    var audioName by remember { mutableStateOf("Chưa chọn file âm thanh / video") }
    var installedModels by remember { mutableStateOf(ModelManager.getInstalledModels(context)) }
    var selectedModelPath by remember { mutableStateOf("ASSET:ggml-medium.bin") }
    var selectedLang by remember { mutableStateOf("vi") }
    var translateToEn by remember { mutableStateOf(false) }
    var cpuThreads by remember { mutableIntStateOf(4) }
    var maxChars by remember { mutableIntStateOf(42) }
    var outputTreeUri by remember { mutableStateOf<Uri?>(null) }
    var editingIndex by remember { mutableIntStateOf(-1) }
    var pendingExportFormat by remember { mutableStateOf("srt") }
    var showBilingualDialog by remember { mutableStateOf(false) }

    val mediaPlayer = remember { MediaPlayer() }
    var isPlaying by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { try { mediaPlayer.release() } catch (_: Exception) {} } }

    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    LaunchedEffect(serviceState.segments, serviceState.isRunning, serviceState.activeTaskType) {
        if (!serviceState.isRunning && serviceState.activeTaskType == "TRANSCRIBE" &&
            serviceState.segments.isNotEmpty() && serviceState.completedMillis > 0
        ) selectedTab = 1
    }

    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            audioUri = uri; audioName = queryFileName(context, uri)
            try { mediaPlayer.reset(); mediaPlayer.setDataSource(context, uri); mediaPlayer.prepare(); isPlaying = false } catch (_: Exception) {}
        }
    }

    val srtPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                val parsed = SrtFormatter.parseSrt(raw)
                if (parsed.isEmpty()) Toast.makeText(context, "File SRT không hợp lệ hoặc rỗng.", Toast.LENGTH_LONG).show()
                else {
                    TranscribeService.updateSegments(parsed, alsoUpdateOriginal = true)
                    audioName = queryFileName(context, uri)
                    Toast.makeText(context, "Đã nạp ${parsed.size} đoạn phụ đề!", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) { Toast.makeText(context, "Lỗi đọc SRT: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Exception) {}
            outputTreeUri = uri; Toast.makeText(context, "Đã chọn thư mục lưu!", Toast.LENGTH_SHORT).show()
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        if (uri != null) {
            val content = when (pendingExportFormat) {
                "vtt" -> SrtFormatter.toVtt(serviceState.segments)
                "txt" -> SrtFormatter.toTxt(serviceState.segments)
                else -> SrtFormatter.toSrt(serviceState.segments)
            }
            context.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
            Toast.makeText(context, "Đã lưu file .$pendingExportFormat thành công!", Toast.LENGTH_LONG).show()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Offline SRT Studio", fontWeight = FontWeight.Bold) },
                actions = {
                    TextButton(onClick = {
                        try { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) {}
                    }) { Text("Chạy nền") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(selected = selectedTab == 0, onClick = { selectedTab = 0 }, icon = { Icon(Icons.Default.GraphicEq, null) }, label = { Text("Chép lời") })
                NavigationBarItem(selected = selectedTab == 1, onClick = { selectedTab = 1 }, icon = { Icon(Icons.Default.Subtitles, null) }, label = { Text("SRT & Dịch") })
                NavigationBarItem(selected = selectedTab == 2, onClick = { selectedTab = 2 }, icon = { Icon(Icons.Default.ContentCut, null) }, label = { Text("Cắt & Audio") })
                NavigationBarItem(selected = selectedTab == 3, onClick = { installedModels = ModelManager.getInstalledModels(context); selectedTab = 3 }, icon = { Icon(Icons.Default.Storage, null) }, label = { Text("Mô hình") })
            }
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            when (selectedTab) {
                0 -> TranscribeScreen(
                    audioUri, audioName, { audioPicker.launch(arrayOf("audio/*", "video/*")) }, isPlaying,
                    {
                        if (audioUri != null) {
                            if (mediaPlayer.isPlaying) { mediaPlayer.pause(); isPlaying = false }
                            else { mediaPlayer.start(); isPlaying = true }
                        }
                    },
                    installedModels, selectedModelPath, { selectedModelPath = it }, selectedLang, { selectedLang = it },
                    translateToEn, { translateToEn = it }, cpuThreads, { cpuThreads = it }, maxChars, { maxChars = it }, serviceState,
                    {
                        val u = audioUri
                        if (u == null) Toast.makeText(context, "Vui lòng chọn file MP3/Video!", Toast.LENGTH_SHORT).show()
                        else TranscribeService.startTranscribe(context, u, selectedModelPath, selectedLang, translateToEn, cpuThreads, maxChars)
                    },
                    { TranscribeService.cancelTask(context) }
                )
                1 -> SrtEditorScreen(
                    serviceState.segments, serviceState.originalSegments.isNotEmpty() && serviceState.originalSegments != serviceState.segments,
                    audioUri != null, serviceState.isRunning, serviceState.phaseText, serviceState.progress,
                    { srtPicker.launch(arrayOf("*/*")) }, { showBilingualDialog = true }, { TranscribeService.restoreOriginalSegments() },
                    { startMs -> if (audioUri != null) { mediaPlayer.seekTo(startMs.toInt()); mediaPlayer.start(); isPlaying = true } },
                    { if (mediaPlayer.isPlaying) { mediaPlayer.pause(); isPlaying = false } },
                    { editingIndex = it },
                    {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("SRT", SrtFormatter.toSrt(serviceState.segments)))
                        Toast.makeText(context, "Đã sao chép toàn bộ SRT!", Toast.LENGTH_SHORT).show()
                    },
                    { fmt -> pendingExportFormat = fmt; exportLauncher.launch("${audioName.substringBeforeLast('.')}.$fmt") },
                    {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, SrtFormatter.toSrt(serviceState.segments)) }
                        context.startActivity(Intent.createChooser(sendIntent, "Chia sẻ phụ đề SRT"))
                    }
                )
                2 -> MediaToolsScreen(
                    outputTreeUri, { folderPicker.launch(null) }, serviceState, { TranscribeService.cancelTask(context) },
                    { videoUri, fmt, baseName ->
                        val folder = outputTreeUri
                        if (folder == null) Toast.makeText(context, "Hãy chọn thư mục lưu trước!", Toast.LENGTH_SHORT).show()
                        else TranscribeService.startExtractAudio(context, videoUri, fmt, folder, baseName)
                    },
                    { mediaUri, intervalSec, baseName ->
                        val folder = outputTreeUri
                        if (folder == null) Toast.makeText(context, "Hãy chọn thư mục lưu trước!", Toast.LENGTH_SHORT).show()
                        else TranscribeService.startSplitMedia(context, mediaUri, intervalSec, folder, baseName)
                    }
                )
                3 -> ModelManagerScreen(installedModels, { installedModels = ModelManager.getInstalledModels(context) },
                    { file -> selectedModelPath = file.absolutePath; selectedTab = 0 }, scope)
            }

            if (editingIndex in serviceState.segments.indices) {
                EditSegmentDialog(serviceState.segments[editingIndex], { editingIndex = -1 }) { updated ->
                    val mutable = serviceState.segments.toMutableList(); mutable[editingIndex] = updated
                    TranscribeService.updateSegments(mutable); editingIndex = -1
                }
            }
            if (showBilingualDialog) {
                BilingualDialog(if (selectedLang == "auto") "auto" else selectedLang, { showBilingualDialog = false }) { src, dst, bi, origFirst ->
                    showBilingualDialog = false; TranscribeService.startTranslateSrt(context, src, dst, bi, origFirst)
                }
            }
            serviceState.toolSuccessMessage?.let { msg ->
                AlertDialog(onDismissRequest = { TranscribeService.clearToolMessage() }, title = { Text("Hoàn tất") }, text = { Text(msg) },
                    confirmButton = { TextButton(onClick = { TranscribeService.clearToolMessage() }) { Text("OK") } })
            }
            serviceState.error?.let { err ->
                AlertDialog(onDismissRequest = { TranscribeService.clearError() }, title = { Text("Thông báo lỗi") }, text = { Text(err) },
                    confirmButton = { TextButton(onClick = { TranscribeService.clearError() }) { Text("Đóng") } })
            }
        }
    }
}

@Composable
fun TranscribeScreen(
    audioUri: Uri?, audioName: String, onPickAudio: () -> Unit, isPlaying: Boolean, onTogglePlay: () -> Unit,
    installedModels: List<File>, selectedModelPath: String, onSelectModelPath: (String) -> Unit,
    selectedLang: String, onSelectLang: (String) -> Unit, translateToEn: Boolean, onTranslateChange: (Boolean) -> Unit,
    cpuThreads: Int, onThreadsChange: (Int) -> Unit, maxChars: Int, onMaxCharsChange: (Int) -> Unit,
    state: TranscribeUiState, onStart: () -> Unit, onCancel: () -> Unit
) {
    val langs = listOf("vi" to "Tiếng Việt", "auto" to "Tự nhận diện", "en" to "Tiếng Anh", "zh" to "Tiếng Trung", "ja" to "Tiếng Nhật", "ko" to "Tiếng Hàn")
    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. Chọn file âm thanh / video", fontWeight = FontWeight.Bold)
                Text(audioName, style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onPickAudio, enabled = !state.isRunning) {
                        Icon(Icons.Default.AudioFile, null); Spacer(Modifier.width(6.dp)); Text("Chọn MP3 / Video")
                    }
                    if (audioUri != null) OutlinedButton(onClick = onTogglePlay) {
                        Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, null)
                        Spacer(Modifier.width(4.dp)); Text(if (isPlaying) "Tạm dừng" else "Nghe thử")
                    }
                }
            }
        }
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("2. Mô hình AI Offline (Chạy nền)", fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    RadioButton(selected = selectedModelPath == "ASSET:ggml-medium.bin", onClick = { onSelectModelPath("ASSET:ggml-medium.bin") }, enabled = !state.isRunning)
                    Text("Whisper Medium Gốc (Tích hợp sẵn - 1.53 GB)", fontWeight = FontWeight.Medium)
                }
                installedModels.forEach { file ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        RadioButton(selected = selectedModelPath == file.absolutePath, onClick = { onSelectModelPath(file.absolutePath) }, enabled = !state.isRunning)
                        Text("${file.name} (${file.length() / (1024 * 1024)} MB)")
                    }
                }
            }
        }
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("3. Tùy chỉnh phụ đề", fontWeight = FontWeight.Bold)
                Text("Ngôn ngữ nói trong file:")
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    langs.take(3).forEach { (code, label) -> FilterChip(selected = selectedLang == code, onClick = { onSelectLang(code) }, label = { Text(label) }) }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    langs.drop(3).forEach { (code, label) -> FilterChip(selected = selectedLang == code, onClick = { onSelectLang(code) }, label = { Text(label) }) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = translateToEn, onCheckedChange = onTranslateChange); Text("Dịch trực tiếp sang Tiếng Anh (Whisper)")
                }
                Text("Số ký tự tối đa mỗi dòng phụ đề: ${if (maxChars == 0) "Tự nhiên" else maxChars}")
                Slider(value = maxChars.toFloat(), onValueChange = { onMaxCharsChange(it.toInt()) }, valueRange = 0f..80f)
                Text("Số luồng CPU xử lý: $cpuThreads")
                Slider(value = cpuThreads.toFloat(), onValueChange = { onThreadsChange(it.toInt().coerceAtLeast(1)) }, valueRange = 1f..8f, steps = 6)
            }
        }
        if (state.isRunning) RunningProgressCard(state.phaseText, state.progress, onCancel)
        else Button(onClick = onStart, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Icon(Icons.Default.AutoAwesome, null); Spacer(Modifier.width(8.dp)); Text("Bắt đầu chép lời ra SRT", fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun SrtEditorScreen(
    segments: List<SrtSegment>, hasOriginalBackup: Boolean, hasAudio: Boolean, isRunning: Boolean,
    runningText: String, runningProgress: Int, onImportSrt: () -> Unit, onOpenBilingual: () -> Unit,
    onRestoreOriginal: () -> Unit, onPlaySegment: (Long) -> Unit, onPauseAudio: () -> Unit,
    onEditClick: (Int) -> Unit, onCopySrt: () -> Unit, onExport: (String) -> Unit, onShare: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = onImportSrt, enabled = !isRunning) {
                Icon(Icons.Default.FileOpen, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Mở .SRT")
            }
            Button(onClick = onOpenBilingual, enabled = segments.isNotEmpty() && !isRunning, modifier = Modifier.weight(1f)) {
                Icon(Icons.Default.Translate, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("SRT Song ngữ")
            }
            if (hasOriginalBackup) OutlinedButton(onClick = onRestoreOriginal, enabled = !isRunning) { Text("Bản gốc") }
        }
        if (isRunning) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { runningProgress / 100f }, modifier = Modifier.fillMaxWidth())
            Text("$runningText ($runningProgress%)", style = MaterialTheme.typography.bodySmall)
        }
        if (segments.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Chưa có phụ đề. Hãy chép lời ở tab đầu tiên hoặc bấm 'Mở .SRT' để dịch song ngữ.")
            }
            return
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(onClick = { onExport("srt") }, modifier = Modifier.weight(1f)) { Text("Lưu .SRT") }
            OutlinedButton(onClick = { onExport("vtt") }) { Text(".VTT") }
            OutlinedButton(onClick = { onExport("txt") }) { Text(".TXT") }
            IconButton(onClick = onCopySrt) { Icon(Icons.Default.ContentCopy, "Copy") }
            IconButton(onClick = onShare) { Icon(Icons.Default.Share, "Share") }
            if (hasAudio) IconButton(onClick = onPauseAudio) { Icon(Icons.Default.Stop, "Dừng nghe") }
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(segments) { index, seg ->
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("#${index + 1}  ${SrtFormatter.formatSrtTime(seg.startMs)} --> ${SrtFormatter.formatSrtTime(seg.endMs)}",
                                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            Row {
                                if (hasAudio) IconButton(onClick = { onPlaySegment(seg.startMs) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.PlayArrow, "Nghe") }
                                IconButton(onClick = { onEditClick(index) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.Edit, "Sửa") }
                            }
                        }
                        Spacer(Modifier.height(4.dp)); Text(seg.text, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }
}

@Composable
fun MediaToolsScreen(
    outputTreeUri: Uri?, onPickOutputFolder: () -> Unit, state: TranscribeUiState, onCancel: () -> Unit,
    onStartExtract: (Uri, String, String) -> Unit, onStartSplit: (Uri, Int, String) -> Unit
) {
    val context = LocalContext.current
    var videoUri by remember { mutableStateOf<Uri?>(null) }
    var videoName by remember { mutableStateOf("Chưa chọn video") }
    var extractFmt by remember { mutableStateOf("m4a") }
    var splitUri by remember { mutableStateOf<Uri?>(null) }
    var splitName by remember { mutableStateOf("Chưa chọn video / audio") }
    var minutesStr by remember { mutableStateOf("1") }
    var secondsStr by remember { mutableStateOf("0") }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { videoUri = uri; videoName = queryFileName(context, uri) }
    }
    val splitPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { splitUri = uri; splitName = queryFileName(context, uri) }
    }

    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Thư mục lưu file kết quả", fontWeight = FontWeight.Bold)
                Text(if (outputTreeUri == null) "Chưa chọn thư mục (hãy chọn Download hoặc thư mục bất kỳ)"
                    else "Đã chọn thư mục lưu: ${outputTreeUri.lastPathSegment ?: "Sẵn sàng"}", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onPickOutputFolder, enabled = !state.isRunning) {
                    Icon(Icons.Default.FolderOpen, null); Spacer(Modifier.width(6.dp)); Text("Chọn thư mục lưu")
                }
            }
        }
        if (state.isRunning) RunningProgressCard(state.phaseText, state.progress, onCancel)

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. Chuyển Video thành Audio (Chạy nền)", fontWeight = FontWeight.Bold)
                Text(videoName, style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { videoPicker.launch(arrayOf("video/*")) }, enabled = !state.isRunning) {
                    Icon(Icons.Default.VideoFile, null); Spacer(Modifier.width(6.dp)); Text("Chọn Video")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = extractFmt == "m4a", onClick = { extractFmt = "m4a" }, label = { Text(".M4A (Nhanh, nhẹ)") })
                    FilterChip(selected = extractFmt == "wav", onClick = { extractFmt = "wav" }, label = { Text(".WAV (Không nén)") })
                }
                Button(onClick = {
                    val u = videoUri
                    if (u == null) Toast.makeText(context, "Vui lòng chọn video!", Toast.LENGTH_SHORT).show()
                    else onStartExtract(u, extractFmt, videoName.substringBeforeLast('.'))
                }, enabled = !state.isRunning, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.Audiotrack, null); Spacer(Modifier.width(6.dp)); Text("Tách Audio ngay")
                }
            }
        }

        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("2. Cắt Video / Audio thành nhiều phần đều nhau", fontWeight = FontWeight.Bold)
                Text(splitName, style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { splitPicker.launch(arrayOf("video/*", "audio/*")) }, enabled = !state.isRunning) {
                    Icon(Icons.Default.ContentCut, null); Spacer(Modifier.width(6.dp)); Text("Chọn Video hoặc Audio")
                }
                Text("Chọn nhanh thời lượng mỗi phần:", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(15 to "15s", 30 to "30s", 60 to "1p", 180 to "3p", 300 to "5p").forEach { (sec, lbl) ->
                        FilterChip(selected = (minutesStr.toIntOrNull() ?: 0) * 60 + (secondsStr.toIntOrNull() ?: 0) == sec,
                            onClick = { minutesStr = (sec / 60).toString(); secondsStr = (sec % 60).toString() }, label = { Text(lbl) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = minutesStr, onValueChange = { minutesStr = it.filter { c -> c.isDigit() } }, label = { Text("Phút") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = secondsStr, onValueChange = { secondsStr = it.filter { c -> c.isDigit() } }, label = { Text("Giây") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f), singleLine = true)
                }
                Button(onClick = {
                    val u = splitUri; val totalSec = (minutesStr.toIntOrNull() ?: 0) * 60 + (secondsStr.toIntOrNull() ?: 0)
                    if (u == null) Toast.makeText(context, "Vui lòng chọn Video hoặc Audio!", Toast.LENGTH_SHORT).show()
                    else if (totalSec < 1) Toast.makeText(context, "Thời gian phải >= 1 giây!", Toast.LENGTH_SHORT).show()
                    else onStartSplit(u, totalSec, splitName.substringBeforeLast('.'))
                }, enabled = !state.isRunning, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.ContentCut, null); Spacer(Modifier.width(6.dp)); Text("Bắt đầu cắt đều các phần")
                }
            }
        }
    }
}

@Composable
fun BilingualDialog(defaultSource: String, onDismiss: () -> Unit, onConfirm: (String, String, Boolean, Boolean) -> Unit) {
    var sourceLang by remember { mutableStateOf(defaultSource) }
    var targetLang by remember { mutableStateOf("vi") }
    var bilingual by remember { mutableStateOf(true) }
    var originalFirst by remember { mutableStateOf(true) }
    var showTargetDropdown by remember { mutableStateOf(false) }
    var showSourceDropdown by remember { mutableStateOf(false) }

    val sourceOptions = listOf(TranslateLangOption("auto", "Tự nhận diện ngôn ngữ gốc")) + SrtTranslator.supportedLanguages
    val currentSourceLabel = sourceOptions.firstOrNull { it.code == sourceLang }?.label ?: sourceLang
    val currentTargetLabel = SrtTranslator.supportedLanguages.firstOrNull { it.code == targetLang }?.label ?: targetLang

    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("Tạo SRT Song ngữ (Offline)") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Chọn nhanh chế độ:", fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = targetLang == "vi" && bilingual, onClick = { targetLang = "vi"; bilingual = true }, label = { Text("Gốc + Tiếng Việt") })
                    FilterChip(selected = targetLang != "vi" && bilingual, onClick = { if (targetLang == "vi") targetLang = "en"; bilingual = true }, label = { Text("Gốc + Tiếng khác") })
                }
                Text("Ngôn ngữ gốc trong SRT:", style = MaterialTheme.typography.labelLarge)
                Box {
                    OutlinedButton(onClick = { showSourceDropdown = true }, modifier = Modifier.fillMaxWidth()) { Text(currentSourceLabel) }
                    DropdownMenu(expanded = showSourceDropdown, onDismissRequest = { showSourceDropdown = false }) {
                        sourceOptions.forEach { opt -> DropdownMenuItem(text = { Text(opt.label) }, onClick = { sourceLang = opt.code; showSourceDropdown = false }) }
                    }
                }
                Text("Ngôn ngữ dịch sang:", style = MaterialTheme.typography.labelLarge)
                Box {
                    OutlinedButton(onClick = { showTargetDropdown = true }, modifier = Modifier.fillMaxWidth()) { Text(currentTargetLabel) }
                    DropdownMenu(expanded = showTargetDropdown, onDismissRequest = { showTargetDropdown = false }) {
                        SrtTranslator.supportedLanguages.forEach { opt -> DropdownMenuItem(text = { Text(opt.label) }, onClick = { targetLang = opt.code; showTargetDropdown = false }) }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(checked = bilingual, onCheckedChange = { bilingual = it }); Text("Ghép song ngữ (giữ cả gốc + dịch)") }
                if (bilingual) Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(checked = originalFirst, onCheckedChange = { originalFirst = it }); Text("Dòng gốc ở trên, dòng dịch ở dưới") }
                Text("Lưu ý: Cặp ngôn ngữ mới cần tải gói ~30 MB lần đầu để dịch Offline mãi mãi.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { Button(onClick = { onConfirm(sourceLang, targetLang, bilingual, originalFirst) }) { Text("Thực hiện") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Hủy") } }
    )
}

@Composable
fun RunningProgressCard(phaseText: String, progress: Int, onCancel: () -> Unit) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(phaseText, fontWeight = FontWeight.Medium)
            LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
            Text("$progress% (Có thể ẩn app để chạy nền)", modifier = Modifier.align(Alignment.End))
            OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text("Hủy tiến trình") }
        }
    }
}

@Composable
fun EditSegmentDialog(segment: SrtSegment, onDismiss: () -> Unit, onSave: (SrtSegment) -> Unit) {
    var text by remember { mutableStateOf(segment.text) }
    var startStr by remember { mutableStateOf(SrtFormatter.formatSrtTime(segment.startMs)) }
    var endStr by remember { mutableStateOf(SrtFormatter.formatSrtTime(segment.endMs)) }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("Chỉnh sửa đoạn #${segment.id}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = startStr, onValueChange = { startStr = it }, label = { Text("Bắt đầu (HH:MM:SS,mmm)") }, singleLine = true)
                OutlinedTextField(value = endStr, onValueChange = { endStr = it }, label = { Text("Kết thúc (HH:MM:SS,mmm)") }, singleLine = true)
                OutlinedTextField(value = text, onValueChange = { text = it }, label = { Text("Nội dung phụ đề") }, minLines = 3)
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(segment.copy(startMs = SrtFormatter.parseSrtTime(startStr) ?: segment.startMs,
                    endMs = SrtFormatter.parseSrtTime(endStr) ?: segment.endMs, text = text.trim()))
            }) { Text("Lưu") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Hủy") } }
    )
}

@Composable
fun ModelManagerScreen(installedModels: List<File>, onRefresh: () -> Unit, onSelectAndBack: (File) -> Unit, scope: kotlinx.coroutines.CoroutineScope) {
    val context = LocalContext.current
    var downloadingId by remember { mutableStateOf<String?>(null) }; var progress by remember { mutableIntStateOf(0) }
    var downloadedLangs by remember { mutableStateOf<Set<String>>(emptySet()) }; var busyLang by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { try { downloadedLangs = SrtTranslator.getDownloadedLanguageCodes() } catch (_: Exception) {} }
    val binPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try { val name = queryFileName(context, uri); ModelManager.importLocalModel(context, uri, name); onRefresh()
                Toast.makeText(context, "Đã nạp model $name!", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) { Toast.makeText(context, "Lỗi nạp file: ${e.message}", Toast.LENGTH_LONG).show() }
        }
    }

    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("1. Mô hình chép lời AI Offline:", fontWeight = FontWeight.Bold)
        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("ggml-medium.bin (Gốc tích hợp sẵn - 1.53 GB)", fontWeight = FontWeight.Bold)
                Text("Luôn sẵn sàng Offline 100%.")
            }
        }
        installedModels.forEach { file ->
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.padding(12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) { Text(file.name, fontWeight = FontWeight.Bold); Text("${file.length() / (1024 * 1024)} MB") }
                    Row { TextButton(onClick = { onSelectAndBack(file) }) { Text("Dùng") }; IconButton(onClick = { file.delete(); onRefresh() }) { Icon(Icons.Default.Delete, "Xóa") } }
                }
            }
        }
        OutlinedButton(onClick = { binPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.FolderOpen, null); Spacer(Modifier.width(8.dp)); Text("Nạp thêm file .bin từ bộ nhớ máy")
        }
        HorizontalDivider()
        Text("2. Gói ngôn ngữ dịch Song ngữ Offline (~30 MB/gói):", fontWeight = FontWeight.Bold)
        SrtTranslator.supportedLanguages.forEach { opt ->
            val ok = opt.code in downloadedLangs
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.padding(12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column { Text(opt.label, fontWeight = FontWeight.Medium); Text(if (ok) "Đã tải sẵn (Offline)" else "Chưa tải", style = MaterialTheme.typography.bodySmall) }
                    if (busyLang == opt.code) CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    else if (ok) IconButton(onClick = { busyLang = opt.code; scope.launch { try { SrtTranslator.deleteLanguagePack(opt.code); downloadedLangs = SrtTranslator.getDownloadedLanguageCodes() } finally { busyLang = null } } }) { Icon(Icons.Default.Delete, "Xóa") }
                    else TextButton(onClick = { busyLang = opt.code; scope.launch { try { SrtTranslator.downloadLanguagePack(opt.code); downloadedLangs = SrtTranslator.getDownloadedLanguageCodes() } catch (e: Exception) { Toast.makeText(context, "Lỗi tải: ${e.message}", Toast.LENGTH_LONG).show() } finally { busyLang = null } } }) { Text("Tải sẵn") }
                }
            }
        }
        HorizontalDivider()
        Text("3. Tải thêm mô hình Whisper nhẹ dự phòng:", fontWeight = FontWeight.Bold)
        ModelManager.availableModels.forEach { model ->
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("${model.displayName} (${model.sizeLabel})", fontWeight = FontWeight.Bold)
                    Text(model.description, style = MaterialTheme.typography.bodySmall)
                    if (downloadingId == model.id) { LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth()); Text("Đang tải: $progress%") }
                    else Button(onClick = {
                        downloadingId = model.id; progress = 0
                        scope.launch {
                            try { ModelManager.downloadModel(context, model) { progress = it }; onRefresh(); Toast.makeText(context, "Tải xong ${model.fileName}!", Toast.LENGTH_SHORT).show() }
                            catch (e: Exception) { Toast.makeText(context, "Lỗi tải: ${e.message}", Toast.LENGTH_LONG).show() }
                            finally { downloadingId = null }
                        }
                    }, enabled = downloadingId == null) { Icon(Icons.Default.Download, null); Spacer(Modifier.width(6.dp)); Text("Tải về máy") }
                }
            }
        }
    }
}

fun queryFileName(context: Context, uri: Uri): String {
    var name = "media_file"
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) name = cursor.getString(idx)
    }
    return name
}
