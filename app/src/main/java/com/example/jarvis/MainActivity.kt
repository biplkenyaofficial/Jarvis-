package com.example.jarvis

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {
    private lateinit var chatLog: LinearLayout
    private lateinit var chatScroll: ScrollView
    private lateinit var commandInput: EditText
    private lateinit var statusText: TextView
    private lateinit var cameraManager: CameraManager
    private lateinit var knowledgeBase: KnowledgeBase
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var torchEnabled = false
    private var initializedTts = false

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
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        knowledgeBase = KnowledgeBase(this)
        textToSpeech = TextToSpeech(this, this)
        ObjectAnimator.ofFloat(findViewById(R.id.reactorOrb), "alpha", 1f, 0.65f).apply {
            duration = 1100
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }

        addMessage("JARVIS", "Good day. I'm ready to assist you, even while offline.")
        findViewById<MaterialButton>(R.id.sendButton).setOnClickListener { sendTypedCommand() }
        findViewById<MaterialButton>(R.id.micButton).setOnClickListener { requestVoiceInput() }
        findViewById<MaterialButton>(R.id.timeButton).setOnClickListener { routeCommand("time") }
        findViewById<MaterialButton>(R.id.flashlightButton).setOnClickListener { routeCommand("flashlight") }
        findViewById<MaterialButton>(R.id.alarmButton).setOnClickListener { routeCommand("set alarm") }
        findViewById<MaterialButton>(R.id.emailButton).setOnClickListener { routeCommand("email") }
        findViewById<MaterialButton>(R.id.syncButton).setOnClickListener { routeCommand("sync library") }
        commandInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTypedCommand()
                true
            } else {
                false
            }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val languageStatus = textToSpeech?.setLanguage(Locale.US)
            initializedTts = languageStatus != TextToSpeech.LANG_MISSING_DATA &&
                languageStatus != TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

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
            normalized.contains("flashlight") || normalized.contains("torch") -> requestFlashlight()
            normalized.contains("alarm") -> setAlarm(command)
            normalized.contains("email") || normalized.contains("mail") -> launchEmail()
            normalized.contains("update library") || normalized.contains("sync") -> syncLibrary()
            else -> reply(knowledgeBase.findAnswer(command))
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

    private fun addMessage(speaker: String, message: String) {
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
    }

    override fun onDestroy() {
        speechRecognizer?.destroy()
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        knowledgeBase.close()
        worker.shutdown()
        super.onDestroy()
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
