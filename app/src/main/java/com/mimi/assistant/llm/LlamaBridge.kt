package com.mimi.assistant.llm

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.mimi.assistant.core.LlamaLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Kotlin JNI bridge to libmimi_llama.so (llama.cpp).
 * Handles:
 *  - Auto-discovery of .gguf files in Downloads/MimiModel and app-internal filesDir/models
 *  - Importing/copying a user-picked .gguf file or folder URI into accessible local storage
 *  - 100% offline model loading, streaming generation, and cancellation
 *  - Real validation before reporting "connected" (file exists, size > 0, readable, live native pointers)
 */
class LlamaBridge(private val context: Context) : LlamaEngine {

    companion object {
        private const val TAG = "LlamaBridge"
        const val MODEL_FOLDER_NAME = "MimiModel"
        const val INTERNAL_MODELS_DIR = "models"

        @Volatile
        private var nativeLibLoaded = false

        init {
            try {
                System.loadLibrary("mimi_llama")
                nativeLibLoaded = true
                Log.i(TAG, "Loaded native library mimi_llama")
                LlamaLog.add(TAG, "Loaded native library mimi_llama")
            } catch (t: Throwable) {
                nativeLibLoaded = false
                Log.e(TAG, "Failed to load native library mimi_llama: ${t.message}")
                LlamaLog.add(TAG, "Failed to load native library: ${t.message}")
            }
        }
    }

    @Volatile
    override var lastError: String = ""
        private set

    override var loadedModelPath: String? = null
        private set

    override val hasRealBackend: Boolean
        get() = nativeLibLoaded && runCatching { nativeHasRealBackend() }.getOrDefault(false)

    override val isLoaded: Boolean
        get() = nativeLibLoaded && loadedModelPath != null &&
            runCatching { nativeIsLoaded() }.getOrDefault(false)

    override val modelInfo: String
        get() = if (!nativeLibLoaded) {
            "Native library not loaded"
        } else {
            runCatching { nativeGetModelInfo() }.getOrDefault("")
        }

    fun recommendedThreadCount(): Int {
        val cores = Runtime.getRuntime().availableProcessors()
        return (cores / 2).coerceIn(2, 6)
    }

    /**
     * Auto-checks Downloads/MimiModel (and app-internal models/) for a Gemma 2B Q4 .gguf file.
     */
    fun findLocalGgufModels(): List<File> {
        val results = mutableListOf<File>()

        // 1. Public Downloads/MimiModel
        runCatching {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val mimiDir = File(downloadsDir, MODEL_FOLDER_NAME)
            if (mimiDir.exists() && mimiDir.isDirectory) {
                mimiDir.listFiles()
                    ?.filter { it.isFile && it.length() > 0 && it.canRead() && it.name.endsWith(".gguf", ignoreCase = true) }
                    ?.sortedByDescending { it.name.contains("gemma", ignoreCase = true) }
                    ?.let { results.addAll(it) }
            }
        }.onFailure { Log.w(TAG, "Downloads scan failed: ${it.message}") }

        // 2. App-internal filesDir/models
        runCatching {
            val internalDir = File(context.filesDir, INTERNAL_MODELS_DIR)
            if (internalDir.exists() && internalDir.isDirectory) {
                internalDir.listFiles()
                    ?.filter { it.isFile && it.length() > 0 && it.canRead() && it.name.endsWith(".gguf", ignoreCase = true) }
                    ?.forEach { file ->
                        if (results.none { it.absolutePath == file.absolutePath }) {
                            results.add(file)
                        }
                    }
            }
        }.onFailure { Log.w(TAG, "Internal model scan failed: ${it.message}") }

        return results
    }

    /**
     * Finds the first .gguf file inside a SAF folder URI (e.g., user picked Downloads/MimiModel).
     */
    fun findGgufInTreeUri(treeUri: Uri): DocumentFile? {
        val tree = DocumentFile.fromTreeUri(context, treeUri) ?: return null
        val files = tree.listFiles().filter {
            it.isFile && it.name?.endsWith(".gguf", ignoreCase = true) == true
        }
        return files.firstOrNull { it.name?.contains("gemma", ignoreCase = true) == true } ?: files.firstOrNull()
    }

    /**
     * Copies a SAF content URI (.gguf) into app-internal filesDir/models/ so C++ fopen/mmap can read it cleanly.
     */
    suspend fun importModelFromUri(
        uri: Uri,
        onProgress: ((percent: Int, fileName: String) -> Unit)? = null
    ): File? = withContext(Dispatchers.IO) {
        val fileName = (queryDisplayName(uri) ?: "gemma-2b-q4.gguf").substringAfterLast('/')
        val destDir = File(context.filesDir, INTERNAL_MODELS_DIR).apply { mkdirs() }
        val destFile = File(destDir, fileName)

        val totalSize = queryFileSize(uri)
        if (destFile.exists() && destFile.length() > 0 && totalSize > 0 && destFile.length() == totalSize) {
            onProgress?.invoke(100, fileName)
            return@withContext destFile
        }

        val tempFile = File(destDir, "$fileName.part")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(1024 * 1024) // 1 MB chunks
                    var copied = 0L
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (totalSize > 0) {
                            val percent = ((copied * 100L) / totalSize).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress?.invoke(percent, fileName)
                            }
                        }
                    }
                    output.flush()
                }
            } ?: run {
                lastError = "Cannot open selected file"
                return@withContext null
            }

            if (tempFile.length() <= 0L) {
                lastError = "Copied model file is empty"
                tempFile.delete()
                return@withContext null
            }
            if (destFile.exists()) destFile.delete()
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
            onProgress?.invoke(100, fileName)
            destFile
        } catch (t: Throwable) {
            Log.e(TAG, "Model import failed: ${t.message}", t)
            LlamaLog.add(TAG, "Model import failed: ${t.message}")
            lastError = "Model import failed: ${t.message}"
            tempFile.delete()
            null
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun queryFileSize(uri: Uri): Long {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
            }
        }
        return -1L
    }

    override suspend fun loadModel(filePath: String, contextSize: Int, threads: Int): Boolean =
        withContext(Dispatchers.IO) {
            lastError = ""
            if (!nativeLibLoaded) {
                lastError = "Native library libmimi_llama.so not loaded"
                LlamaLog.add(TAG, lastError)
                return@withContext false
            }
            val file = File(filePath)
            when {
                !file.exists() -> {
                    lastError = "Model file does not exist: $filePath"
                    LlamaLog.add(TAG, lastError)
                    return@withContext false
                }
                !file.isFile -> {
                    lastError = "Model path is not a file: $filePath"
                    LlamaLog.add(TAG, lastError)
                    return@withContext false
                }
                file.length() <= 0L -> {
                    lastError = "Model file is empty (0 bytes): ${file.name}"
                    LlamaLog.add(TAG, lastError)
                    return@withContext false
                }
                !file.canRead() -> {
                    lastError = "Model file is not readable: ${file.name}"
                    LlamaLog.add(TAG, lastError)
                    return@withContext false
                }
            }
            if (!hasRealBackend) {
                lastError = "Native llama.cpp backend is not compiled in this build"
                LlamaLog.add(TAG, lastError)
                return@withContext false
            }
            val ok = runCatching {
                nativeLoadModel(filePath, contextSize, threads)
            }.getOrElse { t ->
                lastError = "Native load crashed: ${t.message}"
                LlamaLog.add(TAG, lastError)
                false
            }
            if (ok && nativeIsLoaded()) {
                loadedModelPath = filePath
                lastError = ""
                LlamaLog.add(TAG, "Model ready: $filePath (${file.length() / (1024 * 1024)} MB)")
                true
            } else {
                loadedModelPath = null
                if (lastError.isBlank()) {
                    lastError = runCatching { nativeGetLastError() }.getOrDefault("")
                }
                if (lastError.isBlank()) lastError = "Unknown native model load failure"
                LlamaLog.add(TAG, "Load failed: $lastError")
                false
            }
        }

    override suspend fun generate(
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        onToken: ((String) -> Unit)?,
        timeoutMs: Long
    ): String = withContext(Dispatchers.IO) {
        if (!nativeLibLoaded || !isLoaded) {
            lastError = "No model loaded"
            return@withContext ""
        }
        lastError = ""
        val callback = onToken?.let { listener ->
            object : TokenCallback {
                override fun onToken(token: String) {
                    runCatching { listener(token) }
                }
            }
        }
        val safeMaxTokens = maxTokens.coerceIn(16, 320)
        val result = runCatching {
            nativeGenerate(prompt, safeMaxTokens, temperature, topP, callback)
        }.getOrElse { t ->
            lastError = "Native generate failed: ${t.message}"
            LlamaLog.add(TAG, lastError)
            ""
        }
        if (result.isBlank()) {
            val nativeErr = runCatching { nativeGetLastError() }.getOrDefault("")
            if (nativeErr.isNotBlank()) {
                lastError = nativeErr
                LlamaLog.add(TAG, nativeErr)
            }
        }
        result
    }

    override fun cancelGeneration() {
        if (nativeLibLoaded) {
            runCatching { nativeCancel() }
        }
    }

    override fun unloadModel() {
        if (nativeLibLoaded) {
            runCatching { nativeUnloadModel() }
        }
        loadedModelPath = null
    }

    // Native JNI methods (must stay synchronized with app/src/main/cpp/llama_bridge.cpp)
    private external fun nativeHasRealBackend(): Boolean
    private external fun nativeIsLoaded(): Boolean
    private external fun nativeGetModelInfo(): String
    private external fun nativeGetLastError(): String
    private external fun nativeLoadModel(path: String, nCtx: Int, nThreads: Int): Boolean
    private external fun nativeUnloadModel()
    private external fun nativeCancel()
    private external fun nativeGenerate(
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        callback: TokenCallback?
    ): String
}
