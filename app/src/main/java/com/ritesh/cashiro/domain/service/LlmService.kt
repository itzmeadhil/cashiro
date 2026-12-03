package com.ritesh.cashiro.domain.service

import kotlinx.coroutines.flow.Flow

interface LlmService {
    suspend fun initialize(modelPath: String): Result<Unit>
    suspend fun generateResponse(prompt: String): Result<String>
    fun generateResponseStream(prompt: String): Flow<String>

    /**
     * Streams a chat reply in a fresh conversation built from real turns: [systemPrompt] as
     * the system instruction, [history] (isUser to text, oldest first) as prior turns, then
     * [message] as the new user turn.
     */
    fun generateChatStream(
        systemPrompt: String,
        history: List<Pair<Boolean, String>>,
        message: String
    ): Flow<String>
    suspend fun reset()
    /** Resets the conversation history without unloading the model engine. */
    suspend fun resetConversation()

    /**
     * Runs [prompt] in a fresh conversation and returns the full reply. Serialized with chat
     * generation, and leaves a clean conversation behind so chat history is not affected.
     * Failures are returned, never routed to the crash screen. The reply is capped at
     * [maxOutputTokens] so a run can always stop promptly.
     */
    suspend fun generateOneShot(prompt: String, maxOutputTokens: Int = 32): Result<String>
    fun isInitialized(): Boolean
}