package com.example.jarvis

import android.Manifest
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.button.MaterialButton
import org.json.JSONArray
import org.json.JSONObject
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {
    private lateinit var chatLog: LinearLayout
    private lateinit var chatScroll: ScrollView
    private lateinit var commandInput: EditText
    private lateinit var statusText: TextView
    private lateinit var cameraManager: CameraManager
    private lateinit var knowledgeBase: KnowledgeBase
    private lateinit var jarvisEngine: JarvisEngine
    private lateinit var inferenceProvider: StreamingInferenceProvider
    private lateinit var voiceStudioPanel: LinearLayout
    private lateinit var voiceStudioButton: MaterialButton
    private lateinit var voicePicker: Spinner
    private lateinit var pitchSlider: SeekBar
    private lateinit var rateSlider: SeekBar
    private lateinit var pitchValue: TextView
    private lateinit var rateValue: TextView
    private var installedEnglishVoices: List<Voice> = emptyList()
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var torchEnabled = false
    private var initializedTts = false
    private var pendingAssistantEnable = false
    private lateinit var assistantToggle: SwitchMaterial
    private var overlayReceiverRegistered = false

    private val overlayCommandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent?.getStringExtra(EXTRA_COMMAND)?.takeIf(String::isNotBlank)?.let(::routeCommand)
        }
    }

    private val modelPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            statusText.text = "LOCAL MODEL • IMPORTING"
            findViewById<MaterialButton>(R.id.modelButton).isEnabled = false
            inferenceProvider.importModel(
                uri,
                onLoaded = { modelName ->
                    mainHandler.post {
                        statusText.text = "LOCAL MODEL • READY"
                        findViewById<MaterialButton>(R.id.modelButton).apply {
                            text = "Change Model"
                            isEnabled = true
                        }
                        reply("Loaded $modelName. Offline chat is ready.")
                    }
                },
                onError = { message ->
                    mainHandler.post {
                        val modelIsLoaded = inferenceProvider.isLoaded
                        statusText.text =
                            if (modelIsLoaded) "LOCAL MODEL • READY" else "INTENT ONLY • READY"
                        findViewById<MaterialButton>(R.id.modelButton).apply {
                            text = if (modelIsLoaded) "Change Model" else "Load Model"
                            isEnabled = true
                        }
                        val fallback = if (modelIsLoaded) {
                            "The existing local model is still available."
                        } else {
                            "Intent-only mode is still available."
                        }
                        reply("I couldn't load that model: $message $fallback")
                    }
                }
            )
        }
    }

    private val overlaySettings = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (pendingAssistantEnable) continueAssistantPermissionFlow()
    }

    private val assistantMicrophonePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) requestNotificationPermission()
        else disableAssistant("Microphone permission is required for hands-free listening.")
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startAssistantServices()
        else disableAssistant("Notification permission is required for the listening service.")
    }

    private val audioPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startVoiceInput() else reply("Microphone permission is needed for voice input.")
    }

    private val cameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) toggleFlashlight() else reply("Camera permission is needed to use the flashlight.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        chatLog = findViewById(R.id.chatLog)
        chatScroll = findViewById(R.id.chatScroll)
        commandInput = findViewById(R.id.commandInput)
        statusText = findViewById(R.id.statusText)
        assistantToggle = findViewById(R.id.assistantToggle)
        voiceStudioPanel = findViewById(R.id.voiceStudioPanel)
        voiceStudioButton = findViewById(R.id.voiceStudioButton)
        voicePicker = findViewById(R.id.voicePicker)
        pitchSlider = findViewById(R.id.pitchSlider)
        rateSlider = findViewById(R.id.rateSlider)
        pitchValue = findViewById(R.id.pitchValue)
        rateValue = findViewById(R.id.rateValue)
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        knowledgeBase = KnowledgeBase(this)
        jarvisEngine = JarvisEngine(knowledgeBase::findAnswer)
        inferenceProvider = MediaPipeInferenceProvider(this)
        setupVoiceStudio()
        textToSpeech = TextToSpeech(this, this)
        ObjectAnimator.ofFloat(findViewById(R.id.reactorOrb), "alpha", 1f, 0.65f).apply {
            duration = 1100
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }

        addMessage("JARVIS", "Good day. I'm ready to assist you, even while offline.")
        assistantToggle.isChecked = getPreferences(MODE_PRIVATE).getBoolean(PREF_ASSISTANT_ENABLED, false)
        assistantToggle.setOnCheckedChangeListener { _, enabled ->
            if (enabled) {
                pendingAssistantEnable = true
                beginAssistantPermissionFlow()
            } else {
                pendingAssistantEnable = false
                getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_ASSISTANT_ENABLED, false).apply()
                stopService(Intent(this, WakeWordService::class.java))
                stopService(Intent(this, FloatingOrbService::class.java))
            }
        }
        if (assistantToggle.isChecked) {
            if (hasAssistantPermissions()) startAssistantServices()
            else {
                assistantToggle.isChecked = false
                getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_ASSISTANT_ENABLED, false).apply()
            }
        }
        ContextCompat.registerReceiver(
            this,
            overlayCommandReceiver,
            IntentFilter(ACTION_OVERLAY_COMMAND),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        overlayReceiverRegistered = true

        findViewById<MaterialButton>(R.id.sendButton).setOnClickListener { sendTypedCommand() }
        findViewById<MaterialButton>(R.id.modelButton).setOnClickListener {
            modelPicker.launch(arrayOf("application/octet-stream", "*/*"))
        }
        findViewById<MaterialButton>(R.id.micButton).setOnClickListener { requestVoiceInput() }
        findViewById<MaterialButton>(R.id.timeButton).setOnClickListener { routeCommand("time") }
        findViewById<MaterialButton>(R.id.flashlightButton).setOnClickListener { routeCommand("flashlight") }
        findViewById<MaterialButton>(R.id.alarmButton).setOnClickListener { routeCommand("set alarm") }
        findViewById<MaterialButton>(R.id.emailButton).setOnClickListener { routeCommand("email") }
        findViewById<MaterialButton>(R.id.syncButton).setOnClickListener { routeCommand("sync library") }
        voiceStudioButton.setOnClickListener {
            val expanded = voiceStudioPanel.visibility != View.VISIBLE
            voiceStudioPanel.visibility = if (expanded) View.VISIBLE else View.GONE
            voiceStudioButton.text = if (expanded) "HIDE VOICE OPTIONS" else "VOICE OPTIONS STUDIO"
        }
        commandInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTypedCommand()
                true
            } else {
                false
            }
        }
        if (!inferenceProvider.loadSavedModel(
                onLoaded = {
                    mainHandler.post {
                        statusText.text = "LOCAL MODEL • READY"
                        findViewById<MaterialButton>(R.id.modelButton).text = "Change Model"
                    }
                },
                onError = {
                    mainHandler.post { statusText.text = "INTENT ONLY • READY" }
                }
            )
        ) {
            statusText.text = "INTENT ONLY • READY"
        } else {
            statusText.text = "LOCAL MODEL • LOADING"
        }
    }

    private fun beginAssistantPermissionFlow() {
        if (!Settings.canDrawOverlays(this)) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlaySettings.launch(settingsIntent)
            return
        }
        continueAssistantPermissionFlow()
    }

    private fun continueAssistantPermissionFlow() {
        if (!pendingAssistantEnable) return
        if (!Settings.canDrawOverlays(this)) {
            disableAssistant("Allow JARVIS to display over other apps to enable the floating orb.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            assistantMicrophonePermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        requestNotificationPermission()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startAssistantServices()
        }
    }

    private fun hasAssistantPermissions() =
        Settings.canDrawOverlays(this) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED)

    private fun startAssistantServices() {
        if (!pendingAssistantEnable && !assistantToggle.isChecked) return
        try {
            startService(Intent(this, FloatingOrbService::class.java))
            ContextCompat.startForegroundService(this, Intent(this, WakeWordService::class.java))
            pendingAssistantEnable = false
            getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_ASSISTANT_ENABLED, true).apply()
            assistantToggle.isChecked = true
        } catch (_: SecurityException) {
            disableAssistant("Android could not start the microphone service. Check the app permissions.")
        } catch (_: IllegalStateException) {
            disableAssistant("Android could not start the assistant services. Please try again.")
        }
    }

    private fun disableAssistant(message: String) {
        pendingAssistantEnable = false
        assistantToggle.isChecked = false
        getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_ASSISTANT_ENABLED, false).apply()
        stopService(Intent(this, WakeWordService::class.java))
        stopService(Intent(this, FloatingOrbService::class.java))
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val languageStatus = textToSpeech?.setLanguage(Locale.US)
            initializedTts = languageStatus != TextToSpeech.LANG_MISSING_DATA &&
                languageStatus != TextToSpeech.LANG_NOT_SUPPORTED
            if (initializedTts) {
                populateInstalledEnglishVoices()
                textToSpeech?.setPitch(pitchFromProgress(pitchSlider.progress))
                textToSpeech?.setSpeechRate(rateFromProgress(rateSlider.progress))
            }
        }
    }

    private fun setupVoiceStudio() {
        val preferences = getPreferences(MODE_PRIVATE)
        pitchSlider.progress = progressFromScale(preferences.getFloat(PREF_TTS_PITCH, DEFAULT_TTS_SCALE))
        rateSlider.progress = progressFromScale(preferences.getFloat(PREF_TTS_RATE, DEFAULT_TTS_SCALE))
        updateVoiceScaleLabels()

        pitchSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pitch = pitchFromProgress(progress)
                pitchValue.text = String.format(Locale.US, "Pitch: %.2f×", pitch)
                if (fromUser) {
                    textToSpeech?.setPitch(pitch)
                    preferences.edit().putFloat(PREF_TTS_PITCH, pitch).apply()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        rateSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val rate = rateFromProgress(progress)
                rateValue.text = String.format(Locale.US, "Speech rate: %.2f×", rate)
                if (fromUser) {
                    textToSpeech?.setSpeechRate(rate)
                    preferences.edit().putFloat(PREF_TTS_RATE, rate).apply()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        findViewById<MaterialButton>(R.id.testVoiceButton).apply {
            isEnabled = false
            setOnClickListener {
                if (initializedTts) {
                    textToSpeech?.speak(
                        "Hello. This is a preview of your selected JARVIS voice.",
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        "jarvis-voice-preview"
                    )
                }
            }
        }
    }

    private fun populateInstalledEnglishVoices() {
        installedEnglishVoices = textToSpeech?.voices.orEmpty()
            .filter { it.locale.language.equals("en", ignoreCase = true) && !it.isNetworkConnectionRequired }
            .sortedWith(compareBy({ it.locale.displayName }, { it.name }))

        val labels = installedEnglishVoices.map {
            "${it.locale.getDisplayName(Locale.US)} • ${it.name}"
        }.ifEmpty { listOf("No installed offline English voices") }

        voicePicker.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            labels
        ).also { adapter ->
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        voicePicker.isEnabled = installedEnglishVoices.isNotEmpty()
        findViewById<MaterialButton>(R.id.testVoiceButton).isEnabled =
            installedEnglishVoices.isNotEmpty()
        if (installedEnglishVoices.isEmpty()) return

        val savedVoiceName = getPreferences(MODE_PRIVATE).getString(PREF_TTS_VOICE, null)
        val selectedIndex = installedEnglishVoices.indexOfFirst { it.name == savedVoiceName }
            .takeIf { it >= 0 } ?: 0
        voicePicker.setSelection(selectedIndex, false)
        voicePicker.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                applySelectedVoice(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        applySelectedVoice(selectedIndex)
    }

    private fun applySelectedVoice(position: Int) {
        val voice = installedEnglishVoices.getOrNull(position) ?: return
        val result = textToSpeech?.setVoice(voice)
        if (result == TextToSpeech.SUCCESS) {
            getPreferences(MODE_PRIVATE).edit().putString(PREF_TTS_VOICE, voice.name).apply()
            textToSpeech?.setPitch(pitchFromProgress(pitchSlider.progress))
            textToSpeech?.setSpeechRate(rateFromProgress(rateSlider.progress))
        } else {
            Toast.makeText(this, "That voice could not be selected.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateVoiceScaleLabels() {
        pitchValue.text = String.format(
            Locale.US,
            "Pitch: %.2f×",
            pitchFromProgress(pitchSlider.progress)
        )
        rateValue.text = String.format(
            Locale.US,
            "Speech rate: %.2f×",
            rateFromProgress(rateSlider.progress)
        )
    }

    private fun progressFromScale(scale: Float) = ((scale - MIN_TTS_SCALE) * 100f)
        .roundToInt()
        .coerceIn(0, MAX_TTS_PROGRESS)

    private fun pitchFromProgress(progress: Int) = MIN_TTS_SCALE + progress / 100f

    private fun rateFromProgress(progress: Int) = MIN_TTS_SCALE + progress / 100f

    private fun sendTypedCommand() {
        val text = commandInput.text.toString().trim()
        if (text.isEmpty()) return
        commandInput.text.clear()
        routeCommand(text)
    }

    private fun routeCommand(rawCommand: String) {
        val command = rawCommand.trim()
        val normalized = command.lowercase(Locale.US)
        addMessage("YOU", command)

        when {
            normalized.contains("time") -> {
                val now = SimpleDateFormat("h:mm a", Locale.US).format(Date())
                reply("The time is $now.")
            }
            normalized.contains("unmute") -> changeMediaMute(mute = false)
            normalized == "mute" || normalized.startsWith("mute ") ||
                normalized.contains("mute media") -> changeMediaMute(mute = true)
            normalized.contains("flashlight") || normalized.contains("torch") -> requestFlashlight()
            normalized.contains("alarm") -> setAlarm(command)
            normalized.contains("email") || normalized.contains("mail") -> launchEmail()
            normalized.contains("drop my needle") || normalized == "drop needle" -> resumeMediaPlayback()
            normalized.contains("update library") || normalized.contains("sync") -> syncLibrary()
            else -> askAssistant(command)
        }
    }

    private fun askAssistant(command: String) {
        if (!inferenceProvider.isLoaded) {
            reply(jarvisEngine.respond(command))
            return
        }
        statusText.text = "LOCAL MODEL • THINKING"
        val responseView = addMessage("JARVIS", "")
        val history = jarvisEngine.recentTurns().takeLast(3).joinToString("\n") { turn ->
            "User: ${turn.userMessage.take(180)}\nAssistant: ${turn.assistantMessage.take(180)}"
        }.takeLast(MAX_CONTEXT_HISTORY_CHARS)
        val prompt = buildString {
            append("You are JARVIS, a concise and helpful offline assistant.\n")
            if (history.isNotEmpty()) append("Recent conversation:\n$history\n")
            append("User: ${command.take(600)}\nAssistant:")
        }

        inferenceProvider.generateResponse(
            prompt = prompt,
            onToken = { token ->
                mainHandler.post {
                    responseView.append(token)
                    chatScroll.post { chatScroll.fullScroll(ScrollView.FOCUS_DOWN) }
                }
            },
            onComplete = { response ->
                mainHandler.post {
                    statusText.text = "LOCAL MODEL • READY"
                    val finalResponse = response.trim()
                    val responseToSpeak = if (finalResponse.isNotEmpty()) {
                        jarvisEngine.rememberResponse(command, finalResponse)
                        finalResponse
                    } else {
                        jarvisEngine.respond(command)
                    }
                    if (responseView.text.isEmpty()) responseView.text = responseToSpeak
                    if (initializedTts) {
                        textToSpeech?.speak(
                            responseToSpeak,
                            TextToSpeech.QUEUE_FLUSH,
                            null,
                            "jarvis-${System.nanoTime()}"
                        )
                    }
                }
            },
            onError = { message ->
                mainHandler.post {
                    statusText.text = "INTENT ONLY • READY"
                    responseView.text =
                        "Local inference failed: $message Using offline conversation memory."
                    reply(jarvisEngine.respond(command))
                }
            }
        )
    }

    private fun changeMediaMute(mute: Boolean) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                AudioManager.FLAG_SHOW_UI
            )
            reply(if (mute) "Media audio muted." else "Media audio unmuted.")
        } catch (_: SecurityException) {
            reply("Android denied access to change the media volume.")
        }
    }

    private fun resumeMediaPlayback() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            audioManager.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)
            )
            audioManager.dispatchMediaKeyEvent(
                KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)
            )
            reply("Resuming media playback.")
        } catch (_: SecurityException) {
            reply("Android couldn't send the media playback command.")
        }
    }

    private fun requestVoiceInput() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startVoiceInput()
        } else {
            audioPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startVoiceInput() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            reply("Speech recognition is not available on this device.")
            return
        }
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).also { recognizer ->
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    statusText.text = "LISTENING • OFFLINE PREFERRED"
                }

                override fun onResults(results: Bundle?) {
                    statusText.text = "OFFLINE • READY"
                    val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (phrase.isNullOrBlank()) reply("I didn't catch that. Please try again.")
                    else routeCommand(phrase)
                }

                override fun onError(error: Int) {
                    statusText.text = "OFFLINE • READY"
                    reply("Voice input couldn't be completed. You can type a command instead.")
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        try {
            speechRecognizer?.startListening(intent)
        } catch (_: IllegalStateException) {
            statusText.text = "OFFLINE • READY"
            reply("Voice input couldn't be started. Please try again.")
        }
    }

    private fun requestFlashlight() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            toggleFlashlight()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun toggleFlashlight() {
        try {
            val cameraId = cameraManager.cameraIdList.firstOrNull {
                cameraManager.getCameraCharacteristics(it)
                    .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (cameraId == null) {
                reply("This device does not have an available camera flash.")
                return
            }
            torchEnabled = !torchEnabled
            cameraManager.setTorchMode(cameraId, torchEnabled)
            reply(if (torchEnabled) "Flashlight switched on." else "Flashlight switched off.")
        } catch (exception: Exception) {
            torchEnabled = false
            reply("I couldn't change the flashlight: ${exception.localizedMessage ?: "camera unavailable"}.")
        }
    }

    private fun setAlarm(command: String) {
        val timePattern = Regex("""\b(\d{1,2})(?::(\d{2}))?\s*(am|pm)?\b""", RegexOption.IGNORE_CASE)
        val match = timePattern.find(command)
        val hourInput = match?.groupValues?.get(1)?.toIntOrNull()
        val minute = match?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        val meridiem = match?.groupValues?.get(3)?.lowercase(Locale.US)
        val valid = hourInput != null && minute in 0..59 &&
            if (meridiem == null) hourInput in 0..23 else hourInput in 1..12
        val hour = if (!valid) 7 else when {
            meridiem == "pm" && hourInput != 12 -> hourInput!! + 12
            meridiem == "am" && hourInput == 12 -> 0
            else -> hourInput!!
        }
        val alarmIntent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, if (valid) minute else 0)
            putExtra(AlarmClock.EXTRA_MESSAGE, "JARVIS alarm")
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        }
        try {
            startActivity(alarmIntent)
            reply(if (valid) "Opening the clock to set your alarm." else "Opening the clock to set a 7:00 AM alarm.")
        } catch (_: Exception) {
            reply("I couldn't open an alarm app on this device.")
        }
    }

    private fun launchEmail() {
        val emailIntent = Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:"))
            .setPackage("com.google.android.gm")
        try {
            startActivity(emailIntent)
            reply("Opening Gmail.")
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:")))
                reply("Opening your email app.")
            } catch (_: Exception) {
                reply("No email app is available on this device.")
            }
        }
    }

    private fun syncLibrary() {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork
        val capabilities = network?.let(connectivity::getNetworkCapabilities)
        if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true) {
            reply("You're offline. Your local knowledge library is still available.")
            return
        }

        reply("Checking for a library update...")
        worker.execute {
            val result = runCatching { fetchLibraryUpdate() }
            mainHandler.post {
                val response = result.getOrElse {
                    "Library update failed. Your offline knowledge is still available."
                }
                reply(response)
            }
        }
    }

    private fun fetchLibraryUpdate(): String {
        val connection = URL(BuildConfig.LIBRARY_UPDATE_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.requestMethod = "GET"
        return try {
            if (connection.responseCode !in 200..299) {
                error("Library server returned HTTP ${connection.responseCode}")
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val entries = json.optJSONArray("items") ?: json.optJSONArray("knowledge")
                ?: error("Library response must contain an items array")
            val updated = knowledgeBase.merge(entries)
            "Library sync complete. $updated entries updated."
        } finally {
            connection.disconnect()
        }
    }

    private fun reply(message: String) {
        addMessage("JARVIS", message)
        if (initializedTts) {
            textToSpeech?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "jarvis-${System.nanoTime()}")
        }
    }

    private fun addMessage(speaker: String, message: String): TextView {
        val label = TextView(this).apply {
            text = speaker
            textSize = 10f
            setTextColor(if (speaker == "YOU") 0xFF82A9BA.toInt() else 0xFF47DFF5.toInt())
            letterSpacing = 0.1f
        }
        val content = TextView(this).apply {
            text = message
            textSize = 15f
            setTextColor(0xFFE0EDF2.toInt())
            setLineSpacing(3f, 1f)
            setPadding(12, 9, 12, 9)
            setBackgroundColor(if (speaker == "YOU") 0xFF152333.toInt() else 0xFF101D2A.toInt())
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (speaker == "YOU") Gravity.END else Gravity.START
            addView(label)
            addView(content, LinearLayout.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.76f).toInt(),
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 4 }
            )
            setPadding(0, 0, 0, 13)
        }
        chatLog.addView(row)
        chatScroll.post { chatScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        return content
    }

    override fun onDestroy() {
        if (overlayReceiverRegistered) unregisterReceiver(overlayCommandReceiver)
        speechRecognizer?.destroy()
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        inferenceProvider.close()
        knowledgeBase.close()
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_OVERLAY_COMMAND = "com.example.jarvis.action.OVERLAY_COMMAND"
        const val EXTRA_COMMAND = "command"
        private const val PREF_ASSISTANT_ENABLED = "floating_assistant_enabled"
        private const val PREF_TTS_VOICE = "tts_voice_name"
        private const val PREF_TTS_PITCH = "tts_pitch"
        private const val PREF_TTS_RATE = "tts_rate"
        private const val MIN_TTS_SCALE = 0.5f
        private const val DEFAULT_TTS_SCALE = 1f
        private const val MAX_TTS_PROGRESS = 150
        private const val MAX_CONTEXT_HISTORY_CHARS = 420
    }
}

private class KnowledgeBase(context: Context) : android.database.sqlite.SQLiteOpenHelper(
    context,
    "jarvis_knowledge.db",
    null,
    1
) {
    override fun onCreate(db: android.database.sqlite.SQLiteDatabase) {
        db.execSQL("CREATE TABLE knowledge (question TEXT PRIMARY KEY, answer TEXT NOT NULL)")
        val seed = listOf(
            "hello" to "Hello. How can I help you today?",
            "who are you" to "I'm JARVIS, your offline voice assistant.",
            "what can you do" to "I can tell the time, set alarms, control the flashlight, open email, and answer from my local knowledge library.",
            "how are you" to "All systems are operating within normal parameters.",
            "what is the capital of france" to "Paris is the capital of France.",
            "what is the largest planet" to "Jupiter is the largest planet in our solar system.",
            "what is photosynthesis" to "Photosynthesis is how plants use sunlight, water, and carbon dioxide to make sugars and release oxygen."
        )
        db.beginTransaction()
        try {
            seed.forEach { (question, answer) ->
                db.execSQL(
                    "INSERT INTO knowledge(question, answer) VALUES(?, ?)",
                    arrayOf(question, answer)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun onUpgrade(db: android.database.sqlite.SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun findAnswer(question: String): String {
        val normalized = question.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9 ]"), "")
            .trim()
        val database = readableDatabase
        database.rawQuery(
            "SELECT answer FROM knowledge WHERE lower(question) = ? LIMIT 1",
            arrayOf(normalized)
        ).use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0)
        }
        return "I don't have an offline answer for that yet. Try asking a common question or sync the library when you're online."
    }

    fun merge(entries: JSONArray): Int {
        val database = writableDatabase
        var updated = 0
        database.beginTransaction()
        try {
            for (index in 0 until entries.length()) {
                val item = entries.optJSONObject(index) ?: continue
                val question = item.optString("question").trim()
                val answer = item.optString("answer").trim()
                if (question.isEmpty() || answer.isEmpty()) continue
                database.execSQL(
                    "INSERT OR REPLACE INTO knowledge(question, answer) VALUES(?, ?)",
                    arrayOf(question.lowercase(Locale.US), answer)
                )
                updated++
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        return updated
    }
}
