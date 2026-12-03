package com.ritesh.cashiro.data.manager

import com.ritesh.cashiro.core.Constants
import com.ritesh.cashiro.data.repository.ModelRepository
import com.ritesh.cashiro.domain.service.LlmService
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Picks a category for a merchant name with the on-device LLM. Nothing leaves the device.
 */
@Singleton
class MerchantCategoryClassifier @Inject constructor(
    private val llmService: LlmService,
    private val modelRepository: ModelRepository
) {
    /** True when the device can run the model and it is fully downloaded. */
    fun isAvailable(): Boolean = Constants.Device.is64Bit && modelRepository.isModelDownloaded()

    /** Loads the model if needed. The engine stays loaded and is shared with chat. */
    suspend fun ensureLoaded(): Boolean {
        if (llmService.isInitialized()) return true
        return llmService.initialize(modelRepository.getModelFile().absolutePath).isSuccess
    }

    /**
     * Returns success(category) with a name from [categories], success(null) when the model
     * answered but gave no usable category, or failure when generation failed.
     */
    suspend fun classify(merchantName: String, categories: List<String>): Result<String?> =
        llmService.generateOneShot(buildPrompt(merchantName, categories))
            .map { parseCategory(it, categories) }

    companion object {
        const val FALLBACK_CATEGORY = "Miscellaneous"

        fun buildPrompt(merchantName: String, categories: List<String>): String {
            val merchant = merchantName.replace(Regex("""\s+"""), " ").trim().take(80)
            return buildString {
                append("You categorize bank transactions.\n")
                append("Pick the single best category for the merchant from this list:\n")
                append(categories.joinToString(", "))
                append("\n\nRules: reply with the category name only, exactly as written in the list. ")
                append("If the merchant looks like a person's name or you are not sure, reply $FALLBACK_CATEGORY.\n\n")
                append("Merchant: $merchant\n")
                append("Category:")
            }
        }

        /** Maps a model reply onto one of [categories]; null when it names none, or several. */
        fun parseCategory(reply: String, categories: List<String>): String? {
            // Drop any reasoning block a thinking-capable model may still emit.
            val answer = reply.replace(Regex("""(?s)<think>.*?</think>"""), "")
            val firstLine = answer.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
            val cleaned = firstLine
                .removePrefix("Category:").trim()
                .trim('"', '\'', '*', '`', '.', ' ')
            categories.firstOrNull { it.equals(cleaned, ignoreCase = true) }?.let { return it }
            val mentioned = categories.filter { firstLine.contains(it, ignoreCase = true) }
            return mentioned.singleOrNull()
        }
    }
}
