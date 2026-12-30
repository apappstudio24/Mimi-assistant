package com.mimi.assistant.core

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.mimi.assistant.data.AiProvider
import com.mimi.assistant.data.ChatMessage
import com.mimi.assistant.data.MimiDatabaseHelper
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.data.Sender
import com.mimi.assistant.data.VoiceState
import com.mimi.assistant.llm.CloudAiClient
import com.mimi.assistant.llm.LlamaBridge
import com.mimi.assistant.services.WakeWordService
import com.mimi.assistant.voice.ConversationManager
import com.mimi.assistant.voice.OfflineSttEngine
import com.mimi.assistant.voice.OfflineTtsEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Central coordinator linking the AI brain (local llama.cpp or optional cloud provider),
 * voice loop, command router, quiet mode rules, and UI surfaces
 * (MainActivity + Floating Overlay + Lock Screen Activity).
 *
 * All model loading, file scans, inference and SQLite work run off the main thread.
 */
class MimiAssistantController(
    private val context: Context,
    val prefs: MimiPrefs,
    val db: MimiDatabaseHelper,
    val llm: LlamaBridge,
    val stt: OfflineSttEngine,
    val tts: OfflineTtsEngine,
    val quietMode: QuietModeManager,
    val cloud: CloudAiClient
) {
    companion object {
        private const val TAG = "MimiController"
        const val ERROR_GENERIC = "மன்னிக்கணும், இப்போ பதில் தர முடியல. மறுபடி முயற்சி பண்ணுங்க."
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    val actionFlow = ActionFlowStateMachine(context)
    val router = CommandRouter(context, prefs, db, quietMode, actionFlow, llm, cloud)
    val conversation = ConversationManager(stt, tts, prefs)

    // Guards against reloading the model on rotations / recompositions / onResume.
    private val modelLoadMutex = Mutex()
    private val autoScanDone = AtomicBoolean(false)
    @Volatile
    private var loadingModel = false

    private val _voiceState = MutableStateFlow(VoiceState.IDLE)
    val voiceState: StateFlow<VoiceState> = _voiceState

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel

    private val _liveTranscript = MutableStateFlow("")
    val liveTranscript: StateFlow<String> = _liveTranscript

    private val _liveReply = MutableStateFlow("")
    val liveReply: StateFlow<String> = _liveReply

    private val _chatEvents = MutableSharedFlow<ChatMessage>(extraBufferCapacity = 32)
    val chatEvents: SharedFlow<ChatMessage> = _chatEvents

    private val _modelStatus = MutableStateFlow("மாடல் தேடுறேன் (Downloads/MimiModel)...")
    val modelStatus: StateFlow<String> = _modelStatus

    private val _modelLoaded = MutableStateFlow(false)
    val modelLoaded: StateFlow<Boolean> = _modelLoaded

    @Volatile
    private var isInputBusy = false

    init {
        conversation.setCallbacks(object : ConversationManager.Callbacks {
            override fun onVoiceStateChanged(state: VoiceState) {
                _voiceState.value = state
            }

            override fun onRmsChanged(rmsdB: Float) {
                _rmsLevel.value = rmsdB
            }

            override fun onPartialTranscript(text: String) {
                _liveTranscript.value = text
            }

            override fun onUserSpoken(text: String) {
                _liveTranscript.value = text
                processUserInput(text, speakBack = true, fromVoice = true)
            }

            override fun onVoiceError(message: String) {
                _liveReply.value = message
                _voiceState.value = VoiceState.IDLE
            }

            override fun canSpeakNow(): Boolean {
                return quietMode.evaluateQuietStatus().canSpeak
            }

            override fun onWakeWordPauseRequested(paused: Boolean) {
                WakeWordService.setPaused(paused)
            }
        })
    }

    /**
     * Runs at app launch (idempotent). Does not reload the model if it is already loaded.
     */
    fun autoScanAndLoadModel(forceRescan: Boolean = false) {
        if (!forceRescan && !autoScanDone.compareAndSet(false, true)) return
        if (forceRescan) autoScanDone.set(true)
        if (prefs.aiProvider != AiProvider.LOCAL_GGUF) {
            _modelLoaded.value = false
            _modelStatus.value = "Cloud AI: ${prefs.aiProvider.label} (${prefs.cloudModelFor(prefs.aiProvider)})"
            return
        }
        scope.launch {
            if (loadingModel) return@launch
            loadingModel = true
            try {
                val candidate: File? = withContext(Dispatchers.IO) {
                    val savedPath = prefs.modelPath
                    val savedFile = savedPath?.takeIf { it.isNotBlank() }?.let { File(it) }
                    if (savedFile != null && savedFile.exists() && savedFile.length() > 0 && savedFile.canRead()) {
                        savedFile
                    } else {
                        runCatching { llm.findLocalGgufModels().firstOrNull() }.getOrNull()
                    }
                }

                if (candidate == null) {
                    _modelLoaded.value = false
                    _modelStatus.value = "Downloads/MimiModel-ல .gguf மாடல் கிடைக்கல — Pick பண்ணுங்க"
                    return@launch
                }

                if (llm.isLoaded && llm.loadedModelPath == candidate.absolutePath) {
                    _modelLoaded.value = true
                    _modelStatus.value = "Connected: ${candidate.name} • ${llm.modelInfo}"
                    return@launch
                }
                loadModelFile(candidate.absolutePath)
            } catch (t: Throwable) {
                Log.e(TAG, "autoScanAndLoadModel failed: ${t.message}", t)
                _modelStatus.value = "மாடல் scan பண்ண முடியல: ${t.message}"
            } finally {
                loadingModel = false
            }
        }
    }

    fun loadModelFile(filePath: String) {
        scope.launch {
            modelLoadMutex.withLock {
                loadingModel = true
                try {
                    val file = File(filePath)
                    val name = file.name
                    if (llm.isLoaded && llm.loadedModelPath == filePath) {
                        _modelLoaded.value = true
                        _modelStatus.value = "Connected: $name • ${llm.modelInfo}"
                        return@withLock
                    }
                    _modelStatus.value = "Loading $name..."
                    val ok = withContext(Dispatchers.IO) {
                        llm.loadModel(filePath, prefs.contextSize, llm.recommendedThreadCount())
                    }
                    _modelLoaded.value = ok
                    if (ok && llm.isLoaded) {
                        prefs.modelPath = filePath
                        _modelStatus.value = "Connected: $name • ${llm.modelInfo}"
                        emitSystemMessage("Gemma மாடல் connect ஆயிடுச்சு: $name (100% offline)")
                    } else {
                        val err = llm.lastError.ifBlank { "unknown native error" }
                        _modelStatus.value = if (!llm.hasRealBackend) {
                            "Stub build: llama.cpp இல்ல ($name) — ${llm.lastError}"
                        } else {
                            "மாடல் load ஆகல: $name — $err"
                        }
                        emitSystemMessage("மாடல் load ஆகல: $err")
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "loadModelFile failed: ${t.message}", t)
                    _modelLoaded.value = false
                    _modelStatus.value = "மாடல் load error: ${t.message}"
                } finally {
                    loadingModel = false
                }
            }
        }
    }

    fun importAndLoadModelUri(uri: Uri) {
        scope.launch {
            _modelStatus.value = "மாடல் copy ஆகுது..."
            val imported = try {
                withContext(Dispatchers.IO) {
                    llm.importModelFromUri(uri) { percent, fileName ->
                        _modelStatus.value = "Importing $fileName: $percent%"
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "import failed: ${t.message}", t)
                null
            }
            if (imported != null) {
                loadModelFile(imported.absolutePath)
            } else {
                _modelStatus.value = "மாடல் file import ஆகல — ${llm.lastError.ifBlank { "பைல் படிக்க முடியல" }}"
            }
        }
    }

    /** Called when the system reports memory pressure. Frees the native model safely. */
    fun onLowMemory() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                llm.cancelGeneration()
                llm.unloadModel()
                _modelLoaded.value = false
                _modelStatus.value = "Low memory: மாடல் unload ஆயிடுச்சு — மறுபடி Pick/Re-scan பண்ணுங்க"
            }
            autoScanDone.set(false)
        }
    }

    fun startVoiceListening(continuous: Boolean = prefs.handsFreeLoopEnabled) {
        if (!prefs.masterEnabled) {
            _liveReply.value = "Mimi OFF-ல இருக்கு. ON பண்ணிட்டு பேசுங்க."
            return
        }
        if (!stt.hasMicPermission()) {
            _liveReply.value = "மைக் பெர்மிஷன் குடுங்க ${prefs.honorific}, அப்போ தான் கேக்க முடியும்."
            _voiceState.value = VoiceState.IDLE
            return
        }
        quietMode.recordUserInteraction()
        _liveTranscript.value = ""
        conversation.startListeningOnce(continuous)
    }

    fun stopVoiceAndGeneration() {
        runCatching { llm.cancelGeneration() }
        conversation.stopAll()
        _voiceState.value = VoiceState.IDLE
    }

    fun processUserInput(text: String, speakBack: Boolean = true, fromVoice: Boolean = false) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        if (isInputBusy) {
            // Do not queue overlapping generations on a single-context model.
            _liveReply.value = "முந்தைய பதில் முடியட்டும் ${prefs.honorific}..."
            return
        }
        isInputBusy = true

        quietMode.recordUserInteraction()
        _liveTranscript.value = clean
        _liveReply.value = "யோசிக்கிறேன்..."
        _voiceState.value = VoiceState.THINKING

        scope.launch {
            try {
                val userId = withContext(Dispatchers.IO) {
                    db.insertChatMessage(Sender.USER, clean)
                }
                _chatEvents.tryEmit(ChatMessage(id = userId, sender = Sender.USER, text = clean))

                val streamBuffer = StringBuilder()
                val result = try {
                    withContext(Dispatchers.IO) {
                        router.route(clean) { token ->
                            streamBuffer.append(token)
                            _liveReply.value = streamBuffer.toString()
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.e(TAG, "Error handling input: ${t.message}", t)
                    LlamaLog.add(TAG, "route error: ${t.message}")
                    CommandRouter.RouteResult(ERROR_GENERIC)
                }

                val finalReply = result.reply.ifBlank { ERROR_GENERIC }
                _liveReply.value = finalReply

                val replyId = withContext(Dispatchers.IO) {
                    db.insertChatMessage(Sender.MIMI, finalReply)
                }
                _chatEvents.tryEmit(ChatMessage(id = replyId, sender = Sender.MIMI, text = finalReply))

                val quietStatus = quietMode.evaluateQuietStatus()
                val shouldSpeak = speakBack && result.allowSpeak && quietStatus.canSpeak
                if (shouldSpeak) {
                    conversation.speakReply(
                        reply = finalReply,
                        allowFollowUpListen = fromVoice && prefs.handsFreeLoopEnabled
                    )
                } else {
                    _voiceState.value = VoiceState.IDLE
                    WakeWordService.setPaused(false)
                    if (speakBack && !quietStatus.canSpeak) {
                        NotificationHelper.showNotification(
                            context = context,
                            channelId = NotificationHelper.CH_SILENT_REMINDERS,
                            notificationId = 6501,
                            title = "Mimi (Silent mode)",
                            text = finalReply,
                            silent = true
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "processUserInput failed: ${t.message}", t)
                _voiceState.value = VoiceState.IDLE
            } finally {
                isInputBusy = false
            }
        }
    }

    private fun emitSystemMessage(text: String) {
        scope.launch {
            val id = withContext(Dispatchers.IO) { db.insertChatMessage(Sender.SYSTEM, text) }
            _chatEvents.tryEmit(ChatMessage(id = id, sender = Sender.SYSTEM, text = text))
        }
    }
}
