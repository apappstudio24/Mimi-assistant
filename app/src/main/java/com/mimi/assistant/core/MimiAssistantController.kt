package com.mimi.assistant.core

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.mimi.assistant.data.ChatMessage
import com.mimi.assistant.data.MimiDatabaseHelper
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.data.Sender
import com.mimi.assistant.data.VoiceState
import com.mimi.assistant.llm.LlamaBridge
import com.mimi.assistant.services.WakeWordService
import com.mimi.assistant.voice.ConversationManager
import com.mimi.assistant.voice.OfflineSttEngine
import com.mimi.assistant.voice.OfflineTtsEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Central coordinator linking the offline LLM bridge, voice loop, command router,
 * quiet mode rules, and UI surfaces (MainActivity + Floating Overlay + Lock Screen Activity).
 */
class MimiAssistantController(
    private val context: Context,
    val prefs: MimiPrefs,
    val db: MimiDatabaseHelper,
    val llm: LlamaBridge,
    val stt: OfflineSttEngine,
    val tts: OfflineTtsEngine,
    val quietMode: QuietModeManager
) {
    companion object {
        private const val TAG = "MimiController"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    val actionFlow = ActionFlowStateMachine(context)
    val router = CommandRouter(context, prefs, db, quietMode, actionFlow, llm)
    val conversation = ConversationManager(stt, tts, prefs)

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
            }

            override fun canSpeakNow(): Boolean {
                return quietMode.evaluateQuietStatus().canSpeak
            }

            override fun onWakeWordPauseRequested(paused: Boolean) {
                WakeWordService.setPaused(paused)
            }
        })
    }

    fun autoScanAndLoadModel() {
        scope.launch {
            val savedPath = prefs.modelPath
            val candidate = if (!savedPath.isNullOrBlank() && java.io.File(savedPath).exists()) {
                java.io.File(savedPath)
            } else {
                llm.findLocalGgufModels().firstOrNull()
            }

            if (candidate == null) {
                _modelLoaded.value = false
                _modelStatus.value = "Downloads/MimiModel-ல .gguf மாடல் கிடைக்கல — Pick பண்ணுங்க"
                return@launch
            }

            loadModelFile(candidate.absolutePath)
        }
    }

    fun loadModelFile(filePath: String) {
        scope.launch {
            val name = java.io.File(filePath).name
            _modelStatus.value = "Loading $name..."
            val ok = llm.loadModel(filePath, prefs.contextSize, llm.recommendedThreadCount())
            _modelLoaded.value = ok
            if (ok) {
                prefs.modelPath = filePath
                _modelStatus.value = "Connected: $name • ${llm.modelInfo}"
                emitSystemMessage("Gemma மாடல் connect ஆயிடுச்சு: $name (100% offline)")
            } else {
                _modelStatus.value = if (!llm.hasRealBackend) {
                    "Stub build: GitHub Actions-ல build பண்ணும்போது real llama.cpp இணைக்கப்படும் ($name)"
                } else {
                    "மாடல் load ஆகல: $name"
                }
            }
        }
    }

    fun importAndLoadModelUri(uri: Uri) {
        scope.launch {
            _modelStatus.value = "மாடல் copy ஆகுது..."
            val imported = llm.importModelFromUri(uri) { percent, fileName ->
                mainHandler.post {
                    _modelStatus.value = "Importing $fileName: $percent%"
                }
            }
            if (imported != null) {
                loadModelFile(imported.absolutePath)
            } else {
                _modelStatus.value = "மாடல் file import ஆகல"
            }
        }
    }

    fun startVoiceListening(continuous: Boolean = prefs.handsFreeLoopEnabled) {
        if (!prefs.masterEnabled) {
            _liveReply.value = "Mimi OFF-ல இருக்கு. ON பண்ணிட்டு பேசுங்க."
            return
        }
        quietMode.recordUserInteraction()
        _liveTranscript.value = ""
        conversation.startListeningOnce(continuous)
    }

    fun stopVoiceAndGeneration() {
        llm.cancelGeneration()
        conversation.stopAll()
        _voiceState.value = VoiceState.IDLE
    }

    fun processUserInput(text: String, speakBack: Boolean = true, fromVoice: Boolean = false) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        quietMode.recordUserInteraction()

        val userId = db.insertChatMessage(Sender.USER, clean)
        val userMsg = ChatMessage(id = userId, sender = Sender.USER, text = clean)
        _chatEvents.tryEmit(userMsg)
        _liveTranscript.value = clean
        _liveReply.value = "யோசிக்கிறேன்..."
        _voiceState.value = VoiceState.THINKING

        scope.launch {
            val streamBuffer = StringBuilder()
            val result = try {
                router.route(clean) { token ->
                    streamBuffer.append(token)
                    _liveReply.value = streamBuffer.toString()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Error handling input: ${t.message}", t)
                CommandRouter.RouteResult("எனக்கு இது சரியா தெரியல")
            }

            val finalReply = result.reply.ifBlank { "எனக்கு இது சரியா தெரியல" }
            _liveReply.value = finalReply

            val replyId = db.insertChatMessage(Sender.MIMI, finalReply)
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
        }
    }

    private fun emitSystemMessage(text: String) {
        val id = db.insertChatMessage(Sender.SYSTEM, text)
        _chatEvents.tryEmit(ChatMessage(id = id, sender = Sender.SYSTEM, text = text))
    }
}
