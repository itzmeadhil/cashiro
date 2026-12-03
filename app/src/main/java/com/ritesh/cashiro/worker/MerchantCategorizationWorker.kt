package com.ritesh.cashiro.worker

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ritesh.cashiro.data.manager.MerchantCategoryClassifier
import com.ritesh.cashiro.data.repository.CategoryRepository
import com.ritesh.cashiro.data.repository.MerchantMappingRepository
import com.ritesh.cashiro.data.repository.SubcategoryRepository
import com.ritesh.cashiro.data.repository.TransactionRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first

/**
 * Background fallback for spends left in Miscellaneous: asks the on-device LLM for a
 * category per merchant, saves it as a merchant mapping (so each merchant is asked once
 * and future imports reuse it), and moves that merchant's Miscellaneous spends over.
 * Runs only when the AI model is downloaded.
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
        private const val MAX_MERCHANTS_PER_RUN = 20

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<MerchantCategorizationWorker>()
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }

    override suspend fun doWork(): Result {
        if (!classifier.isAvailable()) return Result.success()

        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val attempted = prefs.getStringSet(KEY_ATTEMPTED, emptySet()).orEmpty().toMutableSet()
        val merchants = transactionRepository.getUncategorizedSpendMerchants()
            .filterNot { it in attempted }
            .take(MAX_MERCHANTS_PER_RUN)
        if (merchants.isEmpty()) return Result.success()

        val categories = categoryRepository.getExpenseCategories().first().map { it.name }
        if (categories.isEmpty() || !classifier.ensureLoaded()) return Result.success()

        var moved = 0
        for (merchant in merchants) {
            if (isStopped) break
            val result = classifier.classify(merchant, categories)
            if (result.isFailure) continue // generation failed: leave the merchant for a later run
            val category = result.getOrNull()
            attempted += merchant
            if (category != null && category != MerchantCategoryClassifier.FALLBACK_CATEGORY) {
                moved += applyCategory(merchant, category)
            }
        }
        prefs.edit().putStringSet(KEY_ATTEMPTED, attempted).apply()
        Log.d(TAG, "Classified ${merchants.size} merchants, moved $moved transactions")
        return Result.success()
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
