package com.mimi.assistant.llm

/**
 * Clean interface for Mimi's offline local LLM engine.
 * Keeps com.mimi.assistant integration hooks stable for future NDK/C++ upgrades.
 */
interface LlamaEngine {
    val hasRealBackend: Boolean
    val isLoaded: Boolean
    val loadedModelPath: String?
    val modelInfo: String

    suspend fun loadModel(filePath: String, contextSize: Int = 2048, threads: Int = 4): Boolean
    suspend fun generate(
        prompt: String,
        maxTokens: Int = 256,
        temperature: Float = 0.65f,
        topP: Float = 0.9f,
        onToken: ((String) -> Unit)? = null
    ): String

    fun cancelGeneration()
    fun unloadModel()
}

/**
 * JNI callback interface invoked by llama_bridge.cpp as tokens stream out.
 */
interface TokenCallback {
    fun onToken(token: String)
}
