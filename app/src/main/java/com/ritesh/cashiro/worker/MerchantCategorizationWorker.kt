package com.ritesh.cashiro.worker

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.ritesh.cashiro.data.manager.MerchantCategoryClassifier
import com.ritesh.cashiro.data.manager.MerchantCategoryClassifier.MerchantEvidence
import com.ritesh.cashiro.presentation.common.icons.CategoryMapping
import com.ritesh.cashiro.data.repository.CategoryRepository
import com.ritesh.cashiro.data.repository.MerchantMappingRepository
import com.ritesh.cashiro.data.repository.SubcategoryRepository
import com.ritesh.cashiro.data.repository.TransactionRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/** Live state of the AI categorization run, shown in Settings. Lives in the app process. */
sealed interface AiCategorizationState {
    data object Idle : AiCategorizationState
    data object Queued : AiCategorizationState
    data class Running(
        val done: Int,
        val total: Int,
        val categorized: Int,
        val moved: Int,
        val currentMerchant: String?
    ) : AiCategorizationState
    data class Finished(
        val total: Int,
        val categorized: Int,
        val moved: Int,
        val cancelled: Boolean
    ) : AiCategorizationState
}

object AiCategorizationProgress {
    private val _state = MutableStateFlow<AiCategorizationState>(AiCategorizationState.Idle)
    val state: StateFlow<AiCategorizationState> = _state.asStateFlow()

    internal fun update(state: AiCategorizationState) {
        _state.value = state
    }
}

/**
 * Fallback for spends left in Miscellaneous: asks the on-device LLM for a category per
 * merchant, saves it as a merchant mapping (so each merchant is asked once and future
 * imports reuse it), and moves that merchant's Miscellaneous spends over.
 *
 * Sends [MERCHANTS_PER_REQUEST] merchants per model request (the category list is then read
 * once per request instead of once per merchant). Each run handles up to [BATCH_SIZE]
 * merchants and chains the next run until none are left,
 * keeping each run well inside WorkManager's 10-minute limit. Runs automatically after SMS
 * scans and statement imports, or on demand from Settings. Needs the AI model downloaded.
 */
@HiltWorker
class MerchantCategorizationWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val classifier: MerchantCategoryClassifier,
    private val transactionRepository: TransactionRepository,
    private val categoryRepository: CategoryRepository,
    private val subcategoryRepository: SubcategoryRepository,
    private val merchantMappingRepository: MerchantMappingRepository
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "MerchantCategorization"
        const val WORK_NAME = "merchant_ai_categorization"
        private const val PREFS = "merchant_ai_categorization"
        // Merchants the model already answered for (including "no category"), so they are not re-asked.
        private const val KEY_ATTEMPTED = "attempted_merchants"
        private const val BATCH_SIZE = 48
        // Small enough for the 0.6B model to follow the rules for every line.
        private const val MERCHANTS_PER_REQUEST = 4
        private const val MAX_NOTES = 3

        // Running totals carried from one batch to the next.
        private const val KEY_MANUAL = "manual"
        private const val KEY_TOTAL = "total"
        private const val KEY_DONE = "done"
        private const val KEY_CATEGORIZED = "categorized"
        private const val KEY_MOVED = "moved"

        /** Automatic run after an SMS scan or statement import; waits for battery not low. */
        fun enqueue(context: Context) =
            enqueue(context, workDataOf(KEY_MANUAL to false), ExistingWorkPolicy.KEEP)

        /** Run started from Settings: starts now (no battery constraint) and shows progress. */
        fun enqueueManual(context: Context) {
            AiCategorizationProgress.update(AiCategorizationState.Queued)
            enqueue(context, workDataOf(KEY_MANUAL to true), ExistingWorkPolicy.KEEP)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }

        /**
         * New runs use KEEP: a run already in progress continues until no merchants are left,
         * so a second one would only repeat work. Only a run's own continuation is appended.
         */
        private fun enqueue(context: Context, input: Data, policy: ExistingWorkPolicy) {
            val manual = input.getBoolean(KEY_MANUAL, false)
            val request = OneTimeWorkRequestBuilder<MerchantCategorizationWorker>()
                .setInputData(input)
                .apply {
                    if (!manual) setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                }
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, policy, request)
        }
    }

    override suspend fun doWork(): Result {
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val attempted = prefs.getStringSet(KEY_ATTEMPTED, emptySet()).orEmpty().toMutableSet()
        val remaining = transactionRepository.getUncategorizedSpendMerchants().filterNot { it in attempted }

        val isFirstBatch = !inputData.keyValueMap.containsKey(KEY_TOTAL)
        val total = if (isFirstBatch) remaining.size else inputData.getInt(KEY_TOTAL, remaining.size)
        var done = inputData.getInt(KEY_DONE, 0)
        var categorized = inputData.getInt(KEY_CATEGORIZED, 0)
        var moved = inputData.getInt(KEY_MOVED, 0)

        fun finish(cancelled: Boolean = false) =
            AiCategorizationProgress.update(
                AiCategorizationState.Finished(total, categorized, moved, cancelled)
            )

        if (remaining.isEmpty() || !classifier.isAvailable()) {
            // An automatic run with nothing to do must not overwrite a manual run's summary.
            if (manual || !isFirstBatch) finish()
            return Result.success()
        }

        val categories = categoryRepository.getExpenseCategories().first().map { it.name }
        if (categories.isEmpty() || !classifier.ensureLoaded()) {
            if (manual || !isFirstBatch) finish()
            return Result.success()
        }

        var answeredThisBatch = 0
        try {
            for (group in remaining.take(BATCH_SIZE).chunked(MERCHANTS_PER_REQUEST)) {
                if (isStopped) break
                AiCategorizationProgress.update(
                    AiCategorizationState.Running(done, total, categorized, moved, group.joinToString(", "))
                )
                val answers = decide(group.map { evidenceFor(it) }, categories)
                done = (done + group.size).coerceAtMost(total)
                // Merchants missing from answers (generation failed or skipped) are retried later.
                for ((merchant, category) in answers) {
                    answeredThisBatch++
                    attempted += merchant
                    if (category != null && category != MerchantCategoryClassifier.FALLBACK_CATEGORY) {
                        categorized++
                        moved += applyCategory(merchant, category)
                    }
                }
                // Saved per request so a stopped run never re-asks finished merchants.
                prefs.edit().putStringSet(KEY_ATTEMPTED, attempted.toSet()).apply()
            }
        } catch (e: CancellationException) {
            finish(cancelled = true)
            throw e
        }

        if (isStopped) {
            finish(cancelled = true)
            return Result.success()
        }

        // Stop chaining if the model answered nothing this batch (e.g. it keeps failing),
        // otherwise the same merchants would be retried forever.
        val hasMore = remaining.size > BATCH_SIZE && answeredThisBatch > 0
        if (hasMore) {
            AiCategorizationProgress.update(
                AiCategorizationState.Running(done, total, categorized, moved, null)
            )
            enqueue(
                applicationContext,
                workDataOf(
                    KEY_MANUAL to manual,
                    KEY_TOTAL to total,
                    KEY_DONE to done,
                    KEY_CATEGORIZED to categorized,
                    KEY_MOVED to moved
                ),
                ExistingWorkPolicy.APPEND_OR_REPLACE
            )
        } else {
            finish()
        }
        Log.d(TAG, "Batch done: $done/$total merchants, $categorized categorized, $moved moved, more=$hasMore")
        return Result.success()
    }

    /**
     * Decides categories for one group. Deterministic rules go first and need no AI:
     * a keyword in the payer's notes (e.g. "TEA", "PETROL") sets the category, and a payee
     * with a personal title (MR, MRS, ...) stays in Miscellaneous. The model sees only the rest,
     * with notes and usual amount as evidence. Returns category, or null for "leave as is".
     */
    private suspend fun decide(group: List<MerchantEvidence>, categories: List<String>): Map<String, String?> {
        val answers = mutableMapOf<String, String?>()
        val forModel = mutableListOf<MerchantEvidence>()
        for (merchant in group) {
            val fromNotes = merchant.notes.firstNotNullOfOrNull { CategoryMapping.getCategoryFromNote(it) }
                ?.let { found -> categories.firstOrNull { it.equals(found, ignoreCase = true) } }
            when {
                fromNotes != null -> answers[merchant.name] = fromNotes
                CategoryMapping.looksLikePerson(merchant.name) -> answers[merchant.name] = null
                else -> forModel += merchant
            }
        }
        if (forModel.isNotEmpty()) {
            classifier.classifyBatch(forModel, categories).getOrNull()?.let { answers.putAll(it) }
        }
        return answers
    }

    private suspend fun evidenceFor(merchant: String): MerchantEvidence {
        val samples = transactionRepository.getUncategorizedSpendSamples(merchant)
        val notes = samples.mapNotNull { it.description?.trim()?.takeIf(String::isNotEmpty) }
            .distinctBy { it.lowercase() }
            .take(MAX_NOTES)
        val amounts = samples.map { it.amount }.sorted()
        return MerchantEvidence(merchant, notes, amounts.getOrNull(amounts.size / 2))
    }

    /** Saves the mapping and moves the merchant's Miscellaneous spends, keeping subcategory names. */
    private suspend fun applyCategory(merchant: String, categoryName: String): Int {
        merchantMappingRepository.setMapping(merchant, categoryName)
        val category = subcategoryRepository.ensureCategory(categoryName)
        var moved = 0
        for (oldSub in transactionRepository.getUncategorizedSpendSubcategories(merchant)) {
            val newSub = oldSub?.let { subcategoryRepository.ensureSubcategory(category.id, it).name }
            moved += transactionRepository.recategorizeUncategorizedSpends(
                merchantName = merchant,
                oldSubcategory = oldSub,
                newCategory = category.name,
                newSubcategory = newSub
            )
        }
        return moved
    }
}
