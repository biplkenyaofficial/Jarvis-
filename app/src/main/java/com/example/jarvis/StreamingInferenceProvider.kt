package com.example.jarvis

import android.app.ActivityManager
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.ProgressListener
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors

interface StreamingInferenceProvider : AutoCloseable {
    val isLoaded: Boolean

    fun loadSavedModel(onLoaded: (String) -> Unit, onError: (String) -> Unit): Boolean

    fun loadModel(file: File, onLoaded: (String) -> Unit, onError: (String) -> Unit)

    fun importModel(uri: Uri, onLoaded: (String) -> Unit, onError: (String) -> Unit)

    fun generateResponse(
        prompt: String,
        onToken: (String) -> Unit,
        onComplete: (String) -> Unit,
        onError: (String) -> Unit
    )
}

@Suppress("DEPRECATION")
class MediaPipeInferenceProvider(context: Context) : StreamingInferenceProvider {
    private val appContext = context.applicationContext
    private val modelDirectory = appContext.noBackupFilesDir
    private val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var inference: LlmInference? = null

    override val isLoaded: Boolean
        get() = inference != null

    override fun loadSavedModel(onLoaded: (String) -> Unit, onError: (String) -> Unit): Boolean {
        val savedFileName = preferences.getString(MODEL_FILE_KEY, null)
        if (savedFileName != null && savedFileName in MODEL_FILE_NAMES) {
            val savedFile = File(modelDirectory, savedFileName)
            if (savedFile.isFile) {
                loadModel(savedFile, onLoaded, onError)
                return true
            }
        }
        return false
    }

    override fun importModel(uri: Uri, onLoaded: (String) -> Unit, onError: (String) -> Unit) {
        executor.execute {
            try {
                val selectedName = displayName(uri).ifBlank { uri.lastPathSegment.orEmpty() }
                val modelFileName = when {
                    selectedName.isBlank() || selectedName.endsWith(".task", ignoreCase = true) ->
                        MODEL_TASK_FILE_NAME
                    selectedName.endsWith(".bin", ignoreCase = true) -> MODEL_BIN_FILE_NAME
                    else -> throw IOException("Choose a compatible MediaPipe .task or quantized .bin model.")
                }
                val modelFile = File(modelDirectory, modelFileName)
                val temporaryFile = File(modelDirectory, "$modelFileName.tmp")
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: throw IOException("The selected model file could not be opened.")
                input.use { source ->
                    temporaryFile.outputStream().buffered().use { destination ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        var totalBytes = 0L
                        while (true) {
                            val bytesRead = source.read(buffer)
                            if (bytesRead < 0) break
                            totalBytes += bytesRead
                            if (totalBytes > MAX_MODEL_BYTES) {
                                throw IOException("Choose a quantized model smaller than 1.5 GB.")
                            }
                            destination.write(buffer, 0, bytesRead)
                        }
                    }
                }
                Files.move(
                    temporaryFile.toPath(),
                    modelFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
                loadModelOnWorker(modelFile, onLoaded, onError)
            } catch (exception: Exception) {
                File(modelDirectory, "$MODEL_TASK_FILE_NAME.tmp").delete()
                File(modelDirectory, "$MODEL_BIN_FILE_NAME.tmp").delete()
                onError(exception.message ?: "The selected model could not be loaded.")
            }
        }
    }

    override fun loadModel(file: File, onLoaded: (String) -> Unit, onError: (String) -> Unit) {
        executor.execute { loadModelOnWorker(file, onLoaded, onError) }
    }

    private fun loadModelOnWorker(
        file: File,
        onLoaded: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            require(file.isFile && file.length() in 1..MAX_MODEL_BYTES) {
                "Choose a valid quantized .task or .bin model smaller than 1.5 GB."
            }
            inference?.close()
            inference = null
            val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memoryInfo)
            require(memoryInfo.availMem >= file.length() + MINIMUM_FREE_MEMORY_BYTES) {
                "There isn't enough free memory to load this model safely. Try a smaller quantized model."
            }

            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(file.absolutePath)
                .setMaxTokens(MAX_CONTEXT_TOKENS)
                .build()
            inference = LlmInference.createFromOptions(appContext, options)
            if (file.parentFile == modelDirectory && file.name in MODEL_FILE_NAMES) {
                preferences.edit().putString(MODEL_FILE_KEY, file.name).apply()
                MODEL_FILE_NAMES.filter { it != file.name }
                    .forEach { File(modelDirectory, it).delete() }
            }
            onLoaded(file.nameWithoutExtension)
        } catch (exception: Exception) {
            inference?.close()
            inference = null
            preferences.edit().remove(MODEL_FILE_KEY).apply()
            onError(exception.message ?: "The model could not be loaded on this device.")
        } catch (_: OutOfMemoryError) {
            inference?.close()
            inference = null
            preferences.edit().remove(MODEL_FILE_KEY).apply()
            onError("This model needs more memory than is available. Try a smaller quantized model.")
        } catch (_: LinkageError) {
            inference?.close()
            inference = null
            preferences.edit().remove(MODEL_FILE_KEY).apply()
            onError("The local inference runtime is unavailable for this device.")
        }
    }

    override fun generateResponse(
        prompt: String,
        onToken: (String) -> Unit,
        onComplete: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        executor.execute {
            val model = inference
            if (model == null) {
                onError("No local model is loaded.")
                return@execute
            }
            try {
                val response = model.generateResponseAsync(
                    prompt.take(MAX_PROMPT_CHARACTERS),
                    ProgressListener<String> { partialResult, _ ->
                        if (partialResult.isNotEmpty()) onToken(partialResult)
                    }
                ).get()
                onComplete(response)
            } catch (exception: Exception) {
                inference?.close()
                inference = null
                onError((exception.cause ?: exception).message ?: "Local inference failed.")
            } catch (_: OutOfMemoryError) {
                inference?.close()
                inference = null
                onError("Local inference ran out of memory. Try a smaller quantized model.")
            } catch (_: LinkageError) {
                inference?.close()
                inference = null
                onError("The local inference runtime stopped unexpectedly.")
            }
        }
    }

    override fun close() {
        executor.execute {
            inference?.close()
            inference = null
        }
        executor.shutdown()
    }

    private fun displayName(uri: Uri): String {
        var cursor: Cursor? = null
        try {
            cursor = appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )
            if (cursor?.moveToFirst() == true) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) return cursor.getString(nameIndex)
            }
        } finally {
            cursor?.close()
        }
        return ""
    }

    private companion object {
        const val PREFERENCES_NAME = "local_model"
        const val MODEL_FILE_KEY = "model_file_name"
        const val MODEL_TASK_FILE_NAME = "selected_model.task"
        const val MODEL_BIN_FILE_NAME = "selected_model.bin"
        val MODEL_FILE_NAMES = setOf(MODEL_TASK_FILE_NAME, MODEL_BIN_FILE_NAME)
        const val MAX_CONTEXT_TOKENS = 512
        const val MAX_PROMPT_CHARACTERS = 1200
        const val MAX_MODEL_BYTES = 1536L * 1024L * 1024L
        const val MINIMUM_FREE_MEMORY_BYTES = 512L * 1024L * 1024L
        const val COPY_BUFFER_SIZE = 64 * 1024
    }
}
