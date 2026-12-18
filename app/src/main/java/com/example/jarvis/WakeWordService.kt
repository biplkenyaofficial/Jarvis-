package com.example.jarvis

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale

class WakeWordService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var recognitionActive = false
    private var capturingCommand = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification(true))
        when (intent?.action) {
            ACTION_TOGGLE_LISTENING -> {
                if (recognitionActive) {
                    recognitionActive = false
                    capturingCommand = false
                    speechRecognizer?.cancel()
                    updateNotification(false)
                } else {
                    recognitionActive = true
                    updateNotification(true)
                    startRecognition()
                }
            }
            ACTION_CAPTURE_COMMAND -> {
                capturingCommand = true
                recognitionActive = false
                handler.removeCallbacksAndMessages(null)
                speechRecognizer?.cancel()
                updateNotification(true)
                handler.postDelayed({
                    recognitionActive = true
                    startRecognition()
                }, RESTART_DELAY_MS)
            }
            else -> {
                recognitionActive = true
                updateNotification(true)
                startRecognition()
            }
        }
        return START_STICKY
    }

    private fun startRecognition() {
        if (!recognitionActive) return
        if (!hasMicrophonePermission()) {
            notifyUnavailable()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            notifyUnavailable()
            return
        }
        try {
            // No Vosk model is bundled yet; this uses the device speech engine and requests offline mode.
            val recognizer = speechRecognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
                speechRecognizer = it
                it.setRecognitionListener(recognitionListener)
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            recognizer.startListening(intent)
        } catch (_: IllegalStateException) {
            handler.postDelayed({ startRecognition() }, RESTART_DELAY_MS)
        } catch (_: SecurityException) {
            stopSelf()
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            if (!recognitionActive) return
            val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
                .trim()

            if (capturingCommand) {
                if (phrase.isNotEmpty()) publishCommand(phrase)
                capturingCommand = false
                handler.post { startRecognition() }
                return
            }

            val wakeWord = WAKE_WORD_REGEX.find(phrase)
            if (wakeWord != null) {
                sendBroadcast(Intent(FloatingOrbService.ACTION_PULSE).setPackage(packageName))
                val followUp = phrase.substring(wakeWord.range.last + 1).trim()
                if (followUp.isNotEmpty()) {
                    publishCommand(followUp)
                    handler.post { startRecognition() }
                } else {
                    capturingCommand = true
                    handler.post { startRecognition() }
                }
            } else {
                handler.post { startRecognition() }
            }
        }

        override fun onError(error: Int) {
            if (recognitionActive) handler.postDelayed({ startRecognition() }, RESTART_DELAY_MS)
        }

        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun publishCommand(command: String) {
        sendBroadcast(Intent(MainActivity.ACTION_OVERLAY_COMMAND)
            .setPackage(packageName)
            .putExtra(MainActivity.EXTRA_COMMAND, command))
    }

    private fun hasMicrophonePermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun notifyUnavailable() {
        updateNotification(false)
        recognitionActive = false
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "JARVIS hands-free assistant",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when JARVIS wake-word listening is active."
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(listening: Boolean): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(if (listening) "JARVIS is listening" else "JARVIS listening paused")
            .setContentText(
                if (listening) "Wake word: “Jarvis” • Offline recognition preferred"
                else "Double-tap the floating orb to resume listening."
            )
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openApp)
            .build()
    }

    private fun updateNotification(listening: Boolean) {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, buildNotification(listening))
    }

    override fun onDestroy() {
        recognitionActive = false
        handler.removeCallbacksAndMessages(null)
        speechRecognizer?.destroy()
        speechRecognizer = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_CAPTURE_COMMAND = "com.example.jarvis.action.CAPTURE_COMMAND"
        const val ACTION_TOGGLE_LISTENING = "com.example.jarvis.action.TOGGLE_LISTENING"
        private const val CHANNEL_ID = "jarvis_wake_word"
        private const val NOTIFICATION_ID = 7401
        private const val RESTART_DELAY_MS = 650L
        private val WAKE_WORD_REGEX = Regex("\\bjarvis\\b", RegexOption.IGNORE_CASE)
    }
}
