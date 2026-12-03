package com.ritesh.cashiro.data.service

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import com.ritesh.cashiro.domain.service.LlmService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "LiteRtLmServiceImpl"

// Context (prompt + reply) the engine reserves memory for. The model supports 4096, but that
// working memory pushed the app to ~2.3 GB and Android killed it on 6 GB phones. Chat needs
// ~600-1500 tokens (financial summary + 3 exchanges + reply); the categorizer far less.
private const val MAX_NUM_TOKENS = 2048
// How long to wait for the native decoder to confirm it stopped after a cancel.
private const val NATIVE_STOP_TIMEOUT_MS = 10_000L

/**
 * LiteRT-LM (com.google.ai.edge.litertlm) implementation of [LlmService].
 *
 * LiteRT-LM (com.google.ai.edge.litertlm) framework supporting .litertlm models (e.g. Qwen3-0.6B).
 *
 * Hardware backend: GPU (OpenCL) is attempted first, falling back to CPU when
 * libOpenCL.so is unavailable on the device.
 *
 * Sampler defaults (tuned for financial transaction parsing):
 *   - topK = 10       → focused, near-deterministic token selection
 *   - topP = 0.95     → nucleus sampling with slight variation
 *   - temperature = 0.8 → reduces hallucinations for structured data extraction
 *
 * Lifecycle is managed by [com.ritesh.cashiro.di.LlmModule] which constructs this
 * class as a Singleton when BuildConfig.USE_LITERT_LM = true.
 */
class LiteRtLmServiceImpl(
    private val context: Context
) : LlmService {

    private var engine: Engine? = null
    private var conversation: Conversation? = null

    // Serializes everything that touches [conversation]: a chat stream and a background
    // one-shot must never close or reuse each other's conversation mid-generation.
    private val generationLock = Mutex()

    /** Returns true once [initialize] has successfully loaded the model. */
    override fun isInitialized(): Boolean = engine != null

    /**
     * Loads the model from [modelPath] into the LiteRT-LM runtime.
     * Must be called on a background thread (dispatches to [Dispatchers.IO]).
     *
     * GPU (OpenCL) is attempted first; falls back silently to CPU on failure.
     */
    // Locked so chat and the background categorizer can't load the ~1.5 GB model twice.
    override suspend fun initialize(modelPath: String): Result<Unit> =
        withContext(Dispatchers.IO) { generationLock.withLock { initializeLocked(modelPath) } }

    private fun initializeLocked(modelPath: String): Result<Unit> {
        if (engine != null) {
            Log.d(TAG, "Already initialized — skipping.")
            return Result.success(Unit)
        }

        val cacheDir = File(context.cacheDir, "litert_lm_cache").also { it.mkdirs() }

        // Build a priority-ordered list of backends to attempt.
        // GPU (OpenCL) is tried first when available; CPU is always the final fallback.
        val preferredBackend = resolveBackend()
        val backendsToTry: List<Backend> = if (preferredBackend is Backend.CPU) {
            listOf(preferredBackend)
        } else {
            listOf(preferredBackend, Backend.CPU())
        }

        var lastException: Throwable? = null
        for (backend in backendsToTry) {
            try {
                val config = EngineConfig(
                    modelPath = modelPath,
                    backend = backend,
                    maxNumTokens = MAX_NUM_TOKENS,
                    cacheDir = cacheDir.absolutePath
                )
                Log.d(TAG, "Initializing LiteRT-LM engine. backend=$backend, model=$modelPath")
                engine = Engine(config).also { it.initialize() }
                Log.d(TAG, "LiteRT-LM engine initialized successfully with backend=$backend")

                conversation = engine!!.createConversation(buildConversationConfig())
                Log.d(TAG, "Conversation session created.")
                return Result.success(Unit)
            } catch (t: Throwable) {
                // Must catch Throwable, not Exception: native/JNI failures surface as
                // UnsatisfiedLinkError (System.loadLibrary), ExceptionInInitializerError
                // (NativeLibraryLoader runs in LiteRtLmJni.<clinit>), NoClassDefFoundError,
                // and OutOfMemoryError on a ~1.5 GB model — none of which are Exceptions.
                // Catching only Exception would let exactly the failures this loop exists to
                // recover from propagate past it and defeat the CPU fallback.
                Log.w(TAG, "Backend $backend failed (${t.javaClass.simpleName}: ${t.message}) — trying next backend if available.")
                lastException = t
                engine = null
                conversation = null
            }
        }

        Log.e(TAG, "All backends failed to initialize LiteRT-LM engine", lastException)
        return Result.failure(lastException ?: Exception("All backends failed"))
    }

    /**
     * Blocking single-shot response generation.
     * Collects the streaming flow and concatenates all text chunks into one string.
     */
    override suspend fun generateResponse(prompt: String): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val sb = StringBuilder()
                generateResponseStream(prompt).collect { chunk -> sb.append(chunk) }
                Result.success(sb.toString())
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                Log.e(TAG, "generateResponse error", t)
                com.ritesh.cashiro.utils.CrashHandler.triggerCrash(context, t)
                Result.failure(t)
            }
        }

    /**
     * Streaming response via Kotlin [Flow].
     * Each emission is a partial text chunk extracted from the model's [Message].
     *
     * [Conversation.sendMessageAsync] returns a [Flow] of [Message] objects.
     * Each [Message] carries a [Contents] bag of [Content] parts; we collect only
     * [Content.Text] parts and join them into a single string per emission.
     */
    override fun generateResponseStream(prompt: String): Flow<String> = flow {
        generationLock.withLock { emitResponse(prompt) }
    }.routeErrorsToCrashScreen()

    override fun generateChatStream(
        systemPrompt: String,
        history: List<Pair<Boolean, String>>,
        message: String
    ): Flow<String> = flow {
        generationLock.withLock {
            val turns = history.map { (isUser, text) ->
                if (isUser) Message.user(text) else Message.model(text)
            }
            replaceConversation(Contents.of(systemPrompt), turns)
            emitResponse(message)
        }
    }.routeErrorsToCrashScreen()

    private fun Flow<String>.routeErrorsToCrashScreen(): Flow<String> = catch { e ->
        if (e is kotlinx.coroutines.CancellationException) throw e
        Log.e(TAG, "Fatal error in LiteRT-LM stream", e)
        // Route unhandled native/JNI flow exceptions to our crash screen
        com.ritesh.cashiro.utils.CrashHandler.triggerCrash(context, e)
        throw e // Re-throw to cancel the flow
    }.flowOn(Dispatchers.IO)

    override suspend fun generateOneShot(prompt: String, maxOutputTokens: Int): Result<String> = withContext(Dispatchers.IO) {
        generationLock.withLock {
            try {
                replaceConversation(maxOutputTokens = maxOutputTokens)
                val sb = StringBuilder()
                flow { emitResponse(prompt) }.collect { sb.append(it) }
                Result.success(sb.toString())
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                Log.w(TAG, "One-shot generation failed: ${t.message}")
                Result.failure(t)
            } finally {
                // Never leave this prompt in the KV-cache for the next chat turn.
                try { replaceConversation() } catch (_: Throwable) { }
            }
        }
    }

    private fun replaceConversation(
        systemInstruction: Contents? = null,
        initialMessages: List<Message> = emptyList(),
        maxOutputTokens: Int? = null
    ) {
        try { conversation?.close() } catch (_: Exception) { }
        conversation = engine?.createConversation(
            buildConversationConfig(systemInstruction, initialMessages, maxOutputTokens)
        )
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<String>.emitResponse(prompt: String) {
        val conv = conversation
            ?: throw IllegalStateException("LiteRT-LM not initialized. Call initialize() first.")

        // Length only: the prompt carries the user's financial data.
        Log.d(TAG, "Sending message (${prompt.length} chars)")

        // Callback API instead of the library's Flow: its Flow does not stop the native
        // decoder when the collector is cancelled, and closing a conversation while the
        // decoder is still running crashes the process (SIGSEGV in liblitertlm_jni).
        val chunks = Channel<String>(Channel.UNLIMITED)
        val nativeFinished = CompletableDeferred<Unit>()
        conv.sendMessageAsync(prompt, object : MessageCallback {
            override fun onMessage(message: Message) {
                val text = message.contents.contents
                    .filterIsInstance<Content.Text>()
                    .joinToString("") { it.text }
                if (text.isNotEmpty()) chunks.trySend(text)
            }

            override fun onDone() {
                chunks.close()
                nativeFinished.complete(Unit)
            }

            override fun onError(throwable: Throwable) {
                chunks.close(throwable)
                nativeFinished.complete(Unit)
            }
        }, emptyMap())

        try {
            for (chunk in chunks) emit(chunk)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Stop the decoder and wait for it to finish before releasing the lock, so no one
            // can close this conversation underneath it.
            withContext(NonCancellable) {
                try { conv.cancelProcess() } catch (_: Throwable) { }
                if (withTimeoutOrNull(NATIVE_STOP_TIMEOUT_MS) { nativeFinished.await() } == null) {
                    Log.w(TAG, "Native decoder did not confirm stop within ${NATIVE_STOP_TIMEOUT_MS}ms")
                }
            }
            throw e
        }
    }

    /**
     * Resets the active conversation session WITHOUT unloading the engine.
     * Call this at the start of each new chat to clear the model's internal KV-cache history.
     */
    override suspend fun resetConversation(): Unit = withContext(Dispatchers.IO) {
        Log.d(TAG, "Resetting conversation (keeping engine loaded).")
        generationLock.withLock { replaceConversation() }
        Log.d(TAG, "Conversation reset. New session ready.")
    }

    /**
     * Closes the active conversation and shuts down the engine.
     * After reset, [initialize] must be called again before using the service.
     */
    override suspend fun reset() = withContext(Dispatchers.IO) {
        Log.d(TAG, "Resetting LiteRT-LM engine.")
        generationLock.withLock {
            try { conversation?.close() } catch (_: Exception) { }
            conversation = null
            try { engine?.close() } catch (_: Exception) { }
            engine = null
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // Private helpers
    // ──────────────────────────────────────────────────────────────────

    /**
     * Attempts to load OpenCL native library to confirm GPU availability.
     * Falls back to CPU backend silently when OpenCL is absent.
     */
    private fun resolveBackend(): Backend {
        return try {
            System.loadLibrary("OpenCL")
            Log.d(TAG, "OpenCL available — using GPU backend.")
            Backend.GPU()
        } catch (e: UnsatisfiedLinkError) {
            Log.d(TAG, "OpenCL not available — using CPU backend.")
            Backend.CPU()
        }
    }

    /**
     * Builds a [ConversationConfig] with a [SamplerConfig] suited for financial parsing.
     *
     * Note: [SamplerConfig] takes [Double] parameters (not Float).
     */
    private fun buildConversationConfig(
        systemInstruction: Contents? = null,
        initialMessages: List<Message> = emptyList(),
        maxOutputTokens: Int? = null
    ): ConversationConfig {
        val sampler = SamplerConfig(
            topK = 10,
            topP = 0.95,
            temperature = 0.3  // Lower temperature = more focused, less hallucinatory output
        )
        // Thinking off: Qwen3 would otherwise spend tokens on hidden reasoning before each
        // reply, which is slow on-device and unnecessary for short finance answers.
        return ConversationConfig(
            systemInstruction = systemInstruction,
            initialMessages = initialMessages,
            maxOutputToken = maxOutputTokens,
            samplerConfig = sampler,
            thinkingConfig = ThinkingConfig(enableThinking = false)
        )
    }
}
