package com.noveltts.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import androidx.media.app.NotificationCompat.MediaStyle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class ReaderState(
    val bookTitle: String = "불러온 파일 없음",
    val paragraphs: List<String> = emptyList(),
    val currentIndex: Int = 0,
    val isPlaying: Boolean = false,
    val speechRate: Float = 1.1f,
    val sleepTimerEndMs: Long = 0L,
    val ttsReady: Boolean = false
)

class TtsService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val CHANNEL_ID = "novel_tts_channel"
        const val NOTIF_ID = 1001
        const val PREFS_NAME = "novel_tts_prefs"
        const val KEY_LAST_INDEX = "last_index"
        const val KEY_SPEECH_RATE = "speech_rate"

        const val ACTION_PLAY = "com.noveltts.reader.PLAY"
        const val ACTION_PAUSE = "com.noveltts.reader.PAUSE"
        const val ACTION_TOGGLE = "com.noveltts.reader.TOGGLE"
        const val ACTION_NEXT = "com.noveltts.reader.NEXT"
        const val ACTION_PREV = "com.noveltts.reader.PREV"
        const val ACTION_JUMP = "com.noveltts.reader.JUMP"
        const val ACTION_SET_RATE = "com.noveltts.reader.SET_RATE"
        const val ACTION_SET_TIMER = "com.noveltts.reader.SET_TIMER"
        const val ACTION_STOP_SERVICE = "com.noveltts.reader.STOP"

        const val EXTRA_INDEX = "extra_index"
        const val EXTRA_RATE = "extra_rate"
        const val EXTRA_TIMER_MINUTES = "extra_timer_minutes"

        private val _state = MutableStateFlow(ReaderState())
        val state: StateFlow<ReaderState> = _state.asStateFlow()

        fun updateBook(title: String, paragraphs: List<String>, startIndex: Int) {
            val safeIndex = startIndex.coerceIn(0, (paragraphs.size - 1).coerceAtLeast(0))
            _state.value = _state.value.copy(
                bookTitle = title,
                paragraphs = paragraphs,
                currentIndex = safeIndex,
                isPlaying = false
            )
        }
    }

    private var tts: TextToSpeech? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var noisyReceiverRegistered = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pauseReading()
            }
        }
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (_state.value.isPlaying) {
                    pauseReading()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedRate = prefs.getFloat(KEY_SPEECH_RATE, 1.1f)
        _state.value = _state.value.copy(speechRate = savedRate)

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovelTtsReader::TtsWakeLock")

        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.KOREAN
            tts?.setSpeechRate(_state.value.speechRate)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}

                override fun onDone(utteranceId: String?) {
                    handleUtteranceFinished()
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    handleUtteranceFinished()
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    handleUtteranceFinished()
                }
            })
            _state.value = _state.value.copy(ttsReady = true)
            if (_state.value.isPlaying) {
                speakCurrentParagraph()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> startReading()
            ACTION_PAUSE -> pauseReading()
            ACTION_TOGGLE -> if (_state.value.isPlaying) pauseReading() else startReading()
            ACTION_NEXT -> moveParagraph(1)
            ACTION_PREV -> moveParagraph(-1)
            ACTION_JUMP -> {
                val idx = intent.getIntExtra(EXTRA_INDEX, 0)
                jumpTo(idx)
            }
            ACTION_SET_RATE -> {
                val rate = intent.getFloatExtra(EXTRA_RATE, 1.1f).coerceIn(0.6f, 2.5f)
                setSpeechRate(rate)
            }
            ACTION_SET_TIMER -> {
                val mins = intent.getIntExtra(EXTRA_TIMER_MINUTES, 0)
                val endMs = if (mins > 0) System.currentTimeMillis() + mins * 60_000L else 0L
                _state.value = _state.value.copy(sleepTimerEndMs = endMs)
                updateNotification()
            }
            ACTION_STOP_SERVICE -> {
                pauseReading()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun startReading() {
        val st = _state.value
        if (st.paragraphs.isEmpty()) return

        if (!requestAudioFocus()) return
        registerNoisyReceiver()
        acquireWakeLock()

        _state.value = st.copy(isPlaying = true)
        startForegroundCompat(buildNotification())

        if (st.ttsReady) {
            speakCurrentParagraph()
        }
    }

    private fun pauseReading() {
        tts?.stop()
        abandonAudioFocus()
        unregisterNoisyReceiver()
        releaseWakeLock()
        _state.value = _state.value.copy(isPlaying = false)
        saveProgress(_state.value.currentIndex)
        updateNotification()
    }

    private fun moveParagraph(delta: Int) {
        val st = _state.value
        if (st.paragraphs.isEmpty()) return
        val nextIdx = (st.currentIndex + delta).coerceIn(0, st.paragraphs.lastIndex)
        jumpTo(nextIdx)
    }

    private fun jumpTo(index: Int) {
        val st = _state.value
        if (st.paragraphs.isEmpty()) return
        val safeIdx = index.coerceIn(0, st.paragraphs.lastIndex)
        _state.value = st.copy(currentIndex = safeIdx)
        saveProgress(safeIdx)
        if (st.isPlaying) {
            tts?.stop()
            speakCurrentParagraph()
        }
        updateNotification()
    }

    private fun setSpeechRate(rate: Float) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putFloat(KEY_SPEECH_RATE, rate).apply()
        tts?.setSpeechRate(rate)
        _state.value = _state.value.copy(speechRate = rate)
        if (_state.value.isPlaying) {
            tts?.stop()
            speakCurrentParagraph()
        }
    }

    private fun handleUtteranceFinished() {
        val st = _state.value
        if (!st.isPlaying) return

        // 스마트 슬립 타이머: 설정 시간 도달 시 현재 문단까지 마치고 정지
        if (st.sleepTimerEndMs > 0L && System.currentTimeMillis() >= st.sleepTimerEndMs) {
            _state.value = st.copy(sleepTimerEndMs = 0L)
            pauseReading()
            return
        }

        val nextIdx = st.currentIndex + 1
        if (nextIdx >= st.paragraphs.size) {
            pauseReading()
            return
        }

        _state.value = st.copy(currentIndex = nextIdx)
        saveProgress(nextIdx)
        updateNotification()
        speakCurrentParagraph()
    }

    private fun speakCurrentParagraph() {
        val st = _state.value
        if (st.paragraphs.isEmpty() || st.currentIndex !in st.paragraphs.indices) return

        val raw = st.paragraphs[st.currentIndex]
        val cleaned = cleanTextForTts(raw)
        if (cleaned.isBlank()) {
            handleUtteranceFinished()
            return
        }

        tts?.setSpeechRate(st.speechRate)
        tts?.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, "p_${st.currentIndex}")
    }

    private fun cleanTextForTts(text: String): String {
        return text
            .replace(Regex("[=*\\-_~─━■□◆◇★☆•·]{2,}"), " ")
            .replace(Regex("\\.{3,}|…+"), ", ")
            .replace(Regex("[\\[\\]<>「」『』]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun saveProgress(index: Int) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LAST_INDEX, index).apply()
    }

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return true
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(audioFocusListener)
            .build()
        focusRequest = req
        return am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
    }

    private fun registerNoisyReceiver() {
        if (!noisyReceiverRegistered) {
            registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            noisyReceiverRegistered = true
        }
    }

    private fun unregisterNoisyReceiver() {
        if (noisyReceiverRegistered) {
            try {
                unregisterReceiver(noisyReceiver)
            } catch (_: Exception) {}
            noisyReceiverRegistered = false
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val st = _state.value
        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )

        val prevIntent = servicePendingIntent(ACTION_PREV, 1)
        val toggleIntent = servicePendingIntent(ACTION_TOGGLE, 2)
        val nextIntent = servicePendingIntent(ACTION_NEXT, 3)

        val preview = st.paragraphs.getOrNull(st.currentIndex)?.take(45) ?: "준비됨"
        val toggleIcon = if (st.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val toggleLabel = if (st.isPlaying) "일시정지" else "재생"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("${st.bookTitle} (${st.currentIndex + 1}/${st.paragraphs.size})")
            .setContentText(preview)
            .setContentIntent(openAppIntent)
            .setOngoing(st.isPlaying)
            .setSilent(true)
            .addAction(android.R.drawable.ic_media_previous, "이전", prevIntent)
            .addAction(toggleIcon, toggleLabel, toggleIntent)
            .addAction(android.R.drawable.ic_media_next, "다음", nextIntent)
            .setStyle(MediaStyle().setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    private fun servicePendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, TtsService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this, reqCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "소설 읽어주기",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "화면이 꺼진 상태에서도 소설을 읽어줍니다."
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        pauseReading()
        tts?.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
