package com.noveltts.reader

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

enum class ReaderTheme(val label: String, val bg: Color, val text: Color, val highlight: Color, val bar: Color) {
    AMOLED("절전 블랙", Color(0xFF000000), Color(0xFFD8D8D8), Color(0xFF1F2B3A), Color(0xFF101010)),
    DARK("다크", Color(0xFF1A1B1E), Color(0xFFE2E2E6), Color(0xFF2C3545), Color(0xFF24262B)),
    SEPIA("세피아", Color(0xFFF5ECD7), Color(0xFF3E3122), Color(0xFFE6D4B0), Color(0xFFEBE0C7)),
    LIGHT("화이트", Color(0xFFFFFFFF), Color(0xFF1F1F1F), Color(0xFFDCEBFF), Color(0xFFF2F2F5))
}

class MainActivity : ComponentActivity() {

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        restoreLastBookIfPresent(this)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                NovelReaderApp()
            }
        }
    }

    private fun restoreLastBookIfPresent(context: Context) {
        if (TtsService.state.value.paragraphs.isNotEmpty()) return
        val cacheFile = File(context.filesDir, "last_book.txt")
        if (!cacheFile.exists()) return
        val prefs = context.getSharedPreferences(TtsService.PREFS_NAME, Context.MODE_PRIVATE)
        val title = prefs.getString("last_title", "최근 소설") ?: "최근 소설"
        val lastIdx = prefs.getInt(TtsService.KEY_LAST_INDEX, 0)
        val text = cacheFile.readText(Charsets.UTF_8)
        val paragraphs = splitParagraphs(text)
        if (paragraphs.isNotEmpty()) {
            TtsService.updateBook(title, paragraphs, lastIdx)
        }
    }
}

@Composable
fun NovelReaderApp() {
    val context = LocalContext.current
    val state by TtsService.state.collectAsState()
    val prefs = remember { context.getSharedPreferences(TtsService.PREFS_NAME, Context.MODE_PRIVATE) }

    var fontSize by remember { mutableFloatStateOf(prefs.getFloat("font_size", 19f)) }
    var themeOrdinal by remember { mutableIntStateOf(prefs.getInt("theme_ord", 0)) }
    val currentTheme = ReaderTheme.entries.getOrElse(themeOrdinal) { ReaderTheme.AMOLED }

    var showSearch by remember { mutableStateOf(false) }
    var showTimer by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var remainingMinutes by remember { mutableIntStateOf(0) }

    val listState = rememberLazyListState()

    LaunchedEffect(state.currentIndex, state.paragraphs.size) {
        if (state.paragraphs.isNotEmpty() && state.currentIndex in state.paragraphs.indices) {
            listState.animateScrollToItem((state.currentIndex - 1).coerceAtLeast(0))
        }
    }

    LaunchedEffect(state.sleepTimerEndMs) {
        while (state.sleepTimerEndMs > 0L) {
            val left = ((state.sleepTimerEndMs - System.currentTimeMillis()) / 60_000L).toInt() + 1
            remainingMinutes = left.coerceAtLeast(0)
            if (System.currentTimeMillis() >= state.sleepTimerEndMs) break
            delay(15_000L)
        }
        if (state.sleepTimerEndMs == 0L) remainingMinutes = 0
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            loadTextFile(context, uri)
        }
    }

    fun sendServiceAction(action: String, extras: Intent.() -> Unit = {}) {
        val intent = Intent(context, TtsService::class.java).apply {
            this.action = action
            extras()
        }
        context.startService(intent)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(currentTheme.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // 상단 미니 상태바
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(currentTheme.bar)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = state.bookTitle,
                color = currentTheme.text,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            val total = state.paragraphs.size
            val pct = if (total > 0) ((state.currentIndex + 1) * 100f / total) else 0f
            Text(
                text = if (total > 0) "${state.currentIndex + 1}/$total (${String.format("%.1f", pct)}%)" else "파일 열기",
                color = currentTheme.text.copy(alpha = 0.7f),
                fontSize = 12.sp
            )
        }

        // 본문 영역
        if (state.paragraphs.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "소설 텍스트(.txt) 파일을 불러오세요",
                        color = currentTheme.text,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "UTF-8 / EUC-KR 자동 인식 · 화면 꺼짐 백그라운드 재생 지원",
                        color = currentTheme.text.copy(alpha = 0.65f),
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(24.dp))
                    Button(onClick = { filePicker.launch(arrayOf("text/plain", "*/*")) }) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("TXT 파일 선택")
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(state.paragraphs) { index, paragraph ->
                    val isCurrent = index == state.currentIndex
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isCurrent) currentTheme.highlight else Color.Transparent)
                            .clickable {
                                sendServiceAction(TtsService.ACTION_JUMP) {
                                    putExtra(TtsService.EXTRA_INDEX, index)
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = paragraph,
                            color = currentTheme.text,
                            fontSize = fontSize.sp,
                            lineHeight = (fontSize * 1.6f).sp
                        )
                    }
                }
            }
        }

        // 하단 한 손 조작(Thumb Zone) 컨트롤 패널
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(currentTheme.bar)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            // 유틸리티 행 (파일 / 검색 / 타이머 / 설정)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { filePicker.launch(arrayOf("text/plain", "*/*")) }) {
                    Icon(Icons.Default.FolderOpen, contentDescription = "열기", tint = currentTheme.text)
                }
                IconButton(onClick = { showSearch = true }) {
                    Icon(Icons.Default.Search, contentDescription = "검색", tint = currentTheme.text)
                }
                TextButton(onClick = { showTimer = true }) {
                    Icon(Icons.Default.Timer, contentDescription = "타이머", tint = if (remainingMinutes > 0) Color(0xFF64B5F6) else currentTheme.text)
                    if (remainingMinutes > 0) {
                        Spacer(Modifier.width(4.dp))
                        Text("${remainingMinutes}분", color = Color(0xFF64B5F6), fontSize = 12.sp)
                    }
                }
                IconButton(onClick = { showSettings = true }) {
                    Icon(Icons.Default.Settings, contentDescription = "설정", tint = currentTheme.text)
                }
            }

            // 재생 조작 행 (배속 / 이전 / 재생·정지 / 다음)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val speeds = listOf(0.8f, 1.0f, 1.1f, 1.3f, 1.5f, 1.8f, 2.0f)
                TextButton(onClick = {
                    val curIdx = speeds.indexOfFirst { kotlin.math.abs(it - state.speechRate) < 0.05f }
                    val nextRate = speeds[(curIdx + 1) % speeds.size]
                    sendServiceAction(TtsService.ACTION_SET_RATE) {
                        putExtra(TtsService.EXTRA_RATE, nextRate)
                    }
                }) {
                    Text(
                        text = "${String.format("%.1f", state.speechRate)}x",
                        color = currentTheme.text,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp
                    )
                }

                IconButton(onClick = { sendServiceAction(TtsService.ACTION_PREV) }) {
                    Icon(Icons.Default.SkipPrevious, contentDescription = "이전 문단", tint = currentTheme.text, modifier = Modifier.size(32.dp))
                }

                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF3B82F6))
                        .clickable { sendServiceAction(TtsService.ACTION_TOGGLE) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = "재생/일시정지",
                        tint = Color.White,
                        modifier = Modifier.size(32.dp)
                    )
                }

                IconButton(onClick = { sendServiceAction(TtsService.ACTION_NEXT) }) {
                    Icon(Icons.Default.SkipNext, contentDescription = "다음 문단", tint = currentTheme.text, modifier = Modifier.size(32.dp))
                }

                Spacer(Modifier.width(48.dp))
            }
        }
    }

    // 검색 다이얼로그
    if (showSearch) {
        var query by remember { mutableStateOf("") }
        val results = remember(query, state.paragraphs) {
            if (query.length < 2) emptyList()
            else state.paragraphs.mapIndexedNotNull { idx, text ->
                if (text.contains(query, ignoreCase = true)) idx to text else null
            }.take(40)
        }
        AlertDialog(
            onDismissRequest = { showSearch = false },
            title = { Text("본문 위치 찾기") },
            text = {
                Column {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text("검색어 (2글자 이상)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                        itemsIndexed(results) { _, (idx, snippet) ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        sendServiceAction(TtsService.ACTION_JUMP) {
                                            putExtra(TtsService.EXTRA_INDEX, idx)
                                        }
                                        showSearch = false
                                    }
                                    .padding(vertical = 8.dp)
                            ) {
                                Text("#${idx + 1} 문단", fontSize = 11.sp, color = Color(0xFF64B5F6))
                                Text(snippet, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSearch = false }) { Text("닫기") }
            }
        )
    }

    // 슬립 타이머 다이얼로그
    if (showTimer) {
        val options = listOf(0 to "타이머 끄기", 10 to "10분 후 정지", 20 to "20분 후 정지", 30 to "30분 후 정지", 60 to "60분 후 정지")
        AlertDialog(
            onDismissRequest = { showTimer = false },
            title = { Text("스마트 슬립 타이머") },
            text = {
                Column {
                    Text(
                        "설정한 시간이 지나면 읽고 있는 문단까지만 마치고 자동으로 정지합니다.",
                        fontSize = 12.sp,
                        color = Color.Gray
                    )
                    Spacer(Modifier.height(8.dp))
                    options.forEach { (mins, label) ->
                        TextButton(
                            onClick = {
                                sendServiceAction(TtsService.ACTION_SET_TIMER) {
                                    putExtra(TtsService.EXTRA_TIMER_MINUTES, mins)
                                }
                                showTimer = false
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(label, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTimer = false }) { Text("닫기") }
            }
        )
    }

    // 화면 설정 다이얼로그
    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("화면 및 글자 설정") },
            text = {
                Column {
                    Text("글자 크기: ${fontSize.toInt()}pt")
                    Slider(
                        value = fontSize,
                        onValueChange = {
                            fontSize = it
                            prefs.edit().putFloat("font_size", it).apply()
                        },
                        valueRange = 14f..30f
                    )
                    Spacer(Modifier.height(12.dp))
                    Text("배경 테마 (AMOLED 절전 블랙 추천)")
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ReaderTheme.entries.forEachIndexed { idx, theme ->
                            FilterChip(
                                selected = idx == themeOrdinal,
                                onClick = {
                                    themeOrdinal = idx
                                    prefs.edit().putInt("theme_ord", idx).apply()
                                },
                                label = { Text(theme.label, fontSize = 11.sp) }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSettings = false }) { Text("확인") }
            }
        )
    }
}

private fun loadTextFile(context: Context, uri: Uri) {
    try {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
        val decoded = decodeKoreanText(bytes)
        val title = getFileName(context, uri) ?: "소설.txt"
        val paragraphs = splitParagraphs(decoded)

        // 앱 내부 캐시에 UTF-8로 저장해 다음 실행 시 바로 복구
        File(context.filesDir, "last_book.txt").writeText(decoded, Charsets.UTF_8)
        context.getSharedPreferences(TtsService.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("last_title", title)
            .putInt(TtsService.KEY_LAST_INDEX, 0)
            .apply()

        TtsService.updateBook(title, paragraphs, 0)
    } catch (_: Exception) {
    }
}

private fun decodeKoreanText(bytes: ByteArray): String {
    return try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString().removePrefix("﻿")
    } catch (_: Exception) {
        String(bytes, Charset.forName("MS949"))
    }
}

private fun splitParagraphs(text: String): List<String> {
    return text.replace("\r\n", "\n")
        .replace("\r", "\n")
        .split("\n")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
}

private fun getFileName(context: Context, uri: Uri): String? {
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (nameIdx >= 0 && cursor.moveToFirst()) {
            return cursor.getString(nameIdx)
        }
    }
    return uri.lastPathSegment
}
