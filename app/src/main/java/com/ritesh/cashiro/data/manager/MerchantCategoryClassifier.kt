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
     * Classifies several merchants in one request: the category list is processed once per
     * batch instead of once per merchant, which is where most of the time goes on-device.
     *
     * Returns success with an entry for every merchant the model answered (value = category
     * from [categories], or null for "no usable category"); merchants it skipped are absent
     * so they can be retried. Returns failure when generation failed.
     */
    suspend fun classifyBatch(
        merchants: List<MerchantEvidence>,
        categories: List<String>
    ): Result<Map<String, String?>> {
        if (merchants.isEmpty()) return Result.success(emptyMap())
        return llmService.generateOneShot(
            prompt = buildBatchPrompt(merchants, categories),
            maxOutputTokens = TOKENS_PER_MERCHANT * merchants.size + 16
        ).map { reply -> parseBatch(reply, merchants.map { it.name }, categories) }
    }

    /** What the categorizer is told about one merchant. */
    data class MerchantEvidence(
        val name: String,
        val notes: List<String> = emptyList(),
        val typicalAmount: java.math.BigDecimal? = null
    ) {
        fun describe(): String = buildString {
            append(name.replace(Regex("""\s+"""), " ").trim().take(80))
            if (notes.isNotEmpty()) append(" | notes: ").append(notes.joinToString("; "))
            typicalAmount?.let { append(" | usual amount: ").append(it.stripTrailingZeros().toPlainString()) }
        }
    }

    companion object {
        const val FALLBACK_CATEGORY = "Miscellaneous"
        // Room for "12. Bills & Utilities" plus slack per answer line.
        private const val TOKENS_PER_MERCHANT = 16

        fun buildBatchPrompt(merchants: List<MerchantEvidence>, categories: List<String>): String = buildString {
            append("You categorize bank transactions.\n")
            append("Categories: ")
            append(categories.joinToString(", "))
            append("\n\nEach merchant name may be cut off. The notes are what the payer typed and ")
            append("usually say what was bought; rely on them most. ")
            append("For each numbered merchant, write one line as \"<number>. <category>\" ")
            append("using a category exactly as written above. ")
            append("If it is a payment to a person with no purchase in the notes, or you are not sure, ")
            append("use $FALLBACK_CATEGORY.\n\n")
            append("Merchants:\n")
            merchants.forEachIndexed { i, m -> append("${i + 1}. ${m.describe()}\n") }
            append("\nAnswer:")
        }

        /** Maps "<number>. <category>" reply lines back to [merchants]; unanswered ones are absent. */
        fun parseBatch(reply: String, merchants: List<String>, categories: List<String>): Map<String, String?> {
            val answer = reply.replace(Regex("""(?s)<think>.*?</think>"""), "")
            val line = Regex("""^\s*\**(\d+)\**\s*[.):\-]\s*(.+)$""")
            val result = mutableMapOf<String, String?>()
            for (raw in answer.lineSequence()) {
                val match = line.find(raw) ?: continue
                val index = match.groupValues[1].toIntOrNull()?.minus(1) ?: continue
                val merchant = merchants.getOrNull(index) ?: continue
                if (merchant in result) continue // keep the first answer for a number
                result[merchant] = parseCategory(match.groupValues[2], categories)
            }
            return result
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
