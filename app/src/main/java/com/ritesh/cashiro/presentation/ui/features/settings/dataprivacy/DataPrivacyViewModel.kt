package com.ritesh.cashiro.presentation.ui.features.settings.dataprivacy

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ritesh.cashiro.data.backup.BackupConfiguration
import com.ritesh.cashiro.data.backup.BackupExporter
import com.ritesh.cashiro.data.backup.BackupImporter
import com.ritesh.cashiro.data.backup.CashewImporter
import com.ritesh.cashiro.data.backup.ExportResult
import com.ritesh.cashiro.data.backup.ImportResult
import com.ritesh.cashiro.data.backup.ImportStrategy
import com.ritesh.cashiro.data.database.entity.AccountBalanceEntity
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.data.database.entity.TransactionType
import com.ritesh.cashiro.data.parser.pdf.CanaraBankPdfParser
import com.ritesh.cashiro.data.parser.pdf.GPayPdfParser
import com.ritesh.cashiro.data.parser.pdf.PhonePePdfParser
import com.ritesh.cashiro.data.preferences.UserPreferencesRepository
import com.ritesh.cashiro.data.repository.AccountBalanceRepository
import com.ritesh.cashiro.data.repository.SubcategoryRepository
import com.ritesh.cashiro.data.repository.MerchantMappingRepository
import com.ritesh.cashiro.data.repository.TransactionRepository
import com.ritesh.cashiro.presentation.common.icons.CategoryMapping
import com.ritesh.cashiro.domain.repository.RuleRepository
import com.ritesh.cashiro.domain.service.RuleEngine
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import javax.inject.Inject

@HiltViewModel
class DataPrivacyViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val backupExporter: BackupExporter,
    private val backupImporter: BackupImporter,
    private val cashewImporter: CashewImporter,
    private val transactionRepository: TransactionRepository,
    private val accountBalanceRepository: AccountBalanceRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val ruleRepository: RuleRepository,
    private val ruleEngine: RuleEngine,
    private val subcategoryRepository: SubcategoryRepository,
    private val merchantMappingRepository: MerchantMappingRepository
) : ViewModel() {

    private val sharedPrefs = context.getSharedPreferences("account_prefs", Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow(DataPrivacyUiState())
    val uiState: StateFlow<DataPrivacyUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            accountBalanceRepository.getAllLatestBalances().collect { accounts ->
                _uiState.update { it.copy(pdfImportAccounts = accounts) }
            }
        }
    }

    fun exportBackup(config: BackupConfiguration) {
        viewModelScope.launch {
            try {
                _uiState.update { it.copy(importExportMessage = "Creating backup...") }
                when (val result = backupExporter.exportBackup(config)) {
                    is ExportResult.Success -> {
                        _uiState.update { it.copy(
                            exportedBackupFile = result.file,
                            importExportMessage = "Backup created successfully! Choose where to save it."
                        ) }
                    }
                    is ExportResult.Error -> {
                        _uiState.update { it.copy(importExportMessage = "Export failed: ${result.message}") }
                    }
                    else -> {}
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(importExportMessage = "Export error: ${e.message}") }
            }
        }
    }

    fun saveBackupToFile(uri: Uri) {
        viewModelScope.launch {
            try {
                _uiState.value.exportedBackupFile?.let { file ->
                    context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                        file.inputStream().use { inputStream ->
                            inputStream.copyTo(outputStream)
                        }
                    }
                    _uiState.update { it.copy(
                        importExportMessage = "Backup saved successfully!",
                        exportedBackupFile = null
                    ) }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(importExportMessage = "Failed to save backup: ${e.message}") }
            }
        }
    }

    fun importBackup(uri: Uri) {
        viewModelScope.launch {
            try {
                _uiState.update { it.copy(importExportMessage = "Importing backup...") }
                when (val result = backupImporter.importBackup(uri, ImportStrategy.MERGE)) {
                    is ImportResult.Success -> {
                        _uiState.update { it.copy(importExportMessage = "Import successful! Imported ${result.importedTransactions} transactions, ${result.importedCategories} categories.") }
                        maybePromptMainAccountSelection(result.importedAccounts)
                    }
                    is ImportResult.Error -> {
                        _uiState.update { it.copy(importExportMessage = "Import failed: ${result.message}") }
                    }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(importExportMessage = "Import error: ${e.message}") }
            }
        }
    }

    fun importCashew(uri: Uri) {
        viewModelScope.launch {
            try {
                _uiState.update { it.copy(importExportMessage = "Importing from Cashew...") }
                when (val result = cashewImporter.importCashew(uri)) {
                    is ImportResult.Success -> {
                        val attachmentSuffix = if (result.importedAttachments > 0 || result.failedAttachments > 0) {
                            ", ${result.importedAttachments} attachments" +
                                (if (result.failedAttachments > 0) " (${result.failedAttachments} failed)" else "")
                        } else ""
                        _uiState.update { it.copy(importExportMessage = "Cashew import successful! Imported ${result.importedTransactions} transactions, ${result.importedCategories} categories$attachmentSuffix.") }
                        maybePromptMainAccountSelection(result.importedAccounts)
                    }
                    is ImportResult.Error -> {
                        _uiState.update { it.copy(importExportMessage = "Cashew import failed: ${result.message}") }
                    }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(importExportMessage = "Cashew import error: ${e.message}") }
            }
        }
    }

    /**
     * After a successful import, if the backup contained multiple accounts and the user
     * does not currently have a valid main account (e.g. a Cashew backup with several
     * wallets imported into a fresh app), prompt them to pick which account should act
     * as the main account.
     */
    private suspend fun maybePromptMainAccountSelection(importedAccountCount: Int) {
        if (importedAccountCount < 2) return

        val mainAccountKey = sharedPrefs.getString("main_account", null)
        val accounts = accountBalanceRepository.getAllLatestBalances().first()

        // Only prompt when there is no main account, or the configured main account no
        // longer refers to an existing account (stale/invalid).
        val mainAccountValid = accounts.any {
            "${it.bankName}_${it.accountLast4}" == mainAccountKey
        }
        if (mainAccountKey.isNullOrBlank() || !mainAccountValid) {
            _uiState.update {
                it.copy(showMainAccountSelection = true, mainAccountSelectionAccounts = accounts)
            }
        }
    }

    fun selectMainAccount(account: AccountBalanceEntity) {
        viewModelScope.launch {
            applyMainAccount(account)
            _uiState.update {
                it.copy(showMainAccountSelection = false, mainAccountSelectionAccounts = emptyList())
            }
        }
    }

    private suspend fun applyMainAccount(account: AccountBalanceEntity) {
        val key = "${account.bankName}_${account.accountLast4}"
        sharedPrefs.edit { putString("main_account", key) }
        userPreferencesRepository.updateBaseCurrency(account.currency)

        // Keep the built-in Cash wallet in sync with the main account's currency
        val cashWallet = accountBalanceRepository.getLatestBalance("Cash", "wallet")
        if (cashWallet != null && cashWallet.currency != account.currency) {
            accountBalanceRepository.insertBalance(
                cashWallet.copy(
                    id = 0,
                    currency = account.currency,
                    timestamp = LocalDateTime.now(),
                    sourceType = "MAIN_ACCOUNT_SYNC"
                )
            )
        }
    }

    private fun hasValidMainAccount(accounts: List<AccountBalanceEntity>): Boolean {
        val mainAccountKey = sharedPrefs.getString("main_account", null)
        return !mainAccountKey.isNullOrBlank() && accounts.any {
            "${it.bankName}_${it.accountLast4}" == mainAccountKey
        }
    }

    fun dismissMainAccountSelection() {
        _uiState.update {
            it.copy(showMainAccountSelection = false, mainAccountSelectionAccounts = emptyList())
        }
    }
    
    fun shareBackup() {
        _uiState.value.exportedBackupFile?.let { file ->
            shareBackupFile(file)
        }
    }

    private fun shareBackupFile(file: File) {
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Cashiro Backup")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            context.startActivity(Intent.createChooser(intent, "Share Backup").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            Log.e("DataPrivacyViewModel", "Error sharing backup file", e)
        }
    }
    
    //Parse the PDF and emit analysis result
    fun analyzePdfStatement(uri: Uri) {
        viewModelScope.launch {
            try {
                _uiState.update { it.copy(isPdfProcessing = true, pdfAnalysisResult = null, pdfProcessingError = null) }

                PDFBoxResourceLoader.init(context)
                val text = context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    PDDocument.load(inputStream).use { document ->
                        PDFTextStripper().getText(document)
                    }
                } ?: throw Exception("Failed to open PDF")

                Log.d("DataPrivacyViewModel", "Extracted Text (first 500 chars): ${text.take(500)}")

                val parsers = listOf(GPayPdfParser(), PhonePePdfParser(), CanaraBankPdfParser())
                var parsedTransactions = emptyList<com.ritesh.parser.core.ParsedTransaction>()

                for (parser in parsers) {
                    if (parser.canHandle(text)) {
                        val result = parser.parse(text)
                        if (result.isNotEmpty()) {
                            parsedTransactions = result
                            break
                        }
                    }
                }

                if (parsedTransactions.isEmpty()) {
                    throw Exception("No transactions found in this PDF. Supported: GPay, PhonePe, Canara Bank statements.")
                }

                // Collect distinct account last-4 values from all transactions.
                val distinctLast4s = parsedTransactions.mapNotNull { it.accountLast4 }.distinct()

                // For each distinct account, look up whether it exists in the app.
                val accountMatches = distinctLast4s.map { last4 ->
                    val existing = accountBalanceRepository.getAccountByLast4(last4)
                    PdfAccountMatch(
                        last4 = last4,
                        bankNameInPdf = parsedTransactions.firstOrNull { it.accountLast4 == last4 }?.bankName ?: "PhonePe",
                        existingAccount = existing
                    )
                }

                // Enrich transactions with duplicate detection
                val transactionItems = parsedTransactions.map { parsed ->
                    val dateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(parsed.timestamp), ZoneId.systemDefault())
                    val potentialDuplicates = transactionRepository.findPotentialDuplicates(
                        amount = parsed.amount,
                        startDate = dateTime.minusMinutes(15),
                        endDate = dateTime.plusMinutes(15)
                    )

                    // Match logic: same amount AND (ref id match OR account last-4 match)
                    val duplicateMatch = potentialDuplicates.find { existing ->
                        // 1. Technical Reference (UTR/UPI) match - Highest confidence
                        val parsedUtr = parsed.reference?.replace(Regex("""\D"""), "")
                        if (!parsedUtr.isNullOrEmpty()) {
                            val existingUtr = extractUtr(existing.smsBody) ?: extractUtr(existing.description)
                            if (existingUtr == parsedUtr) return@find true
                        }
                        
                        // 2. Account match refinement (last 4 digits)
                        val existingAcc = existing.accountNumber
                        val parsedAcc = parsed.accountLast4
                        
                        if (existingAcc == null || parsedAcc == null) {
                            // If we can't verify account (e.g. manual/missing), we match by amount + date (from query)
                            return@find true
                        }

                        // Compare strictly by last 4 digits (digit-only)
                        val existingDigits = existingAcc.replace(Regex("""\D"""), "")
                        val parsedDigits = parsedAcc.replace(Regex("""\D"""), "")
                        val existingLast4 = existingDigits.takeLast(4)
                        val parsedLast4 = parsedDigits.takeLast(4)
                        if (existingLast4 == parsedLast4 && existingLast4.isNotEmpty()) return@find true
                        
                        false
                    }

                    // Preview the category/subcategory mapping without writing to the DB.
                    val mappedCategoryName = statementCategoryFor(parsed)
                    val subcategoryName = normalizeSubcategoryName(parsed.description)
                    val match = subcategoryName?.let {
                        subcategoryRepository.findSubcategoryMatch(
                            preferredCategoryName = mappedCategoryName,
                            name = it,
                            isIncome = parsed.type == com.ritesh.parser.core.TransactionType.INCOME
                        )
                    }

                    PdfTransactionImportItem(
                        parsed = parsed,
                        duplicateMatch = duplicateMatch,
                        categoryName = match?.first?.name ?: mappedCategoryName,
                        subcategoryName = match?.second?.name
                    )
                }

                _uiState.update {
                    it.copy(
                        isPdfProcessing = false,
                        pdfAnalysisResult = PdfAnalysisResult(
                            pendingTransactions = parsedTransactions,
                            transactionItems = transactionItems,
                            transactionCount = parsedTransactions.size,
                            accountMatches = accountMatches
                        )
                    )
                }
            } catch (e: Exception) {
                Log.e("DataPrivacyViewModel", "Error analyzing PDF", e)
                _uiState.update { it.copy(isPdfProcessing = false, pdfProcessingError = e.message) }
            }
        }
    }


    fun confirmPdfImport(
        accountDecisions: Map<String, AccountImportDecision>,
        transactionDecisions: Map<Int, TransactionImportDecision>,
        preferredAccountLast4: String? = null,
        statementBank: String? = null,
        createAccountFromStatement: Boolean = false
    ) {
        val analysis = _uiState.value.pdfAnalysisResult ?: return
        viewModelScope.launch {
            try {
                _uiState.update { it.copy(isPdfProcessing = true) }

                val accountsBeforeImport = accountBalanceRepository.getAllLatestBalances().first()
                val selectedBank = statementBank?.trim()?.takeIf { it.isNotBlank() }
                val bankAccounts = selectedBank?.let { bank ->
                    accountsBeforeImport.filter { it.bankName.equals(bank, ignoreCase = true) }
                }.orEmpty()
                // The user chose "Add account from statement" and no account exists
                // under the selected bank, so the statement is the source of truth.
                val mustCreateFromStatement = createAccountFromStatement &&
                    selectedBank != null && bankAccounts.isEmpty()
                val statementBalance = analysis.transactionItems
                    .lastOrNull { it.parsed.balance != null }?.parsed?.balance

                // Resolve/create account for each last4 based on user's decision.
                val resolvedAccounts = mutableMapOf<String, Pair<String, String>>() // last4 → (bankName, last4)
                val preferredAccount = preferredAccountLast4?.let { last4 ->
                    _uiState.value.pdfImportAccounts.firstOrNull { it.accountLast4 == last4 }
                } ?: if (createAccountFromStatement) bankAccounts.firstOrNull() else null
                var newAccountsCreated = false

                suspend fun createStatementAccount(bankName: String, last4: String) {
                    if (accountBalanceRepository.getLatestBalance(bankName, last4) == null) {
                        accountBalanceRepository.insertBalance(
                            AccountBalanceEntity(
                                bankName = bankName,
                                accountLast4 = last4,
                                balance = if (mustCreateFromStatement) {
                                    statementBalance ?: java.math.BigDecimal.ZERO
                                } else {
                                    java.math.BigDecimal.ZERO
                                },
                                timestamp = LocalDateTime.now(),
                                sourceType = "PDF_IMPORT",
                                iconName = "type_finance_bank"
                            )
                        )
                        newAccountsCreated = true
                    }
                }

                for (match in analysis.accountMatches) {
                    if (preferredAccount != null) {
                        resolvedAccounts[match.last4] = preferredAccount.bankName to preferredAccount.accountLast4
                        continue
                    }
                    if (mustCreateFromStatement) {
                        val bankName = selectedBank ?: match.bankNameInPdf
                        createStatementAccount(bankName, match.last4)
                        resolvedAccounts[match.last4] = bankName to match.last4
                        continue
                    }
                    val decision = accountDecisions[match.last4] ?: AccountImportDecision.MERGE_WITH_EXISTING
                    val accountPair: Pair<String, String> = if (decision == AccountImportDecision.MERGE_WITH_EXISTING && match.existingAccount != null) {
                        match.existingAccount.bankName to match.last4
                    } else {
                        // Create account for this last4.
                        createStatementAccount(match.bankNameInPdf, match.last4)
                        match.bankNameInPdf to match.last4
                    }
                    resolvedAccounts[match.last4] = accountPair
                }

                // Some statements mask the account number. If the app has no accounts at
                // all (e.g. after "Delete All Data") or the user chose to add the account
                // from this statement, create one so the transactions still belong to it.
                var fallbackAccount: Pair<String, String>? = null
                if (resolvedAccounts.isEmpty() && (accountsBeforeImport.isEmpty() || mustCreateFromStatement)) {
                    val fallbackBank = selectedBank
                        ?: analysis.transactionItems.firstOrNull()?.parsed?.bankName
                        ?: "Bank"
                    val fallbackLast4 = "0000"
                    fallbackAccount = fallbackBank to fallbackLast4
                    createStatementAccount(fallbackBank, fallbackLast4)
                }

                // Promote the statement account to primary. When the account was added
                // from the statement it always becomes primary; otherwise only when no
                // valid main account exists.
                val accountsAfterImport = accountBalanceRepository.getAllLatestBalances().first()
                val resolvedEntities = resolvedAccounts.values.mapNotNull { (bankName, last4) ->
                    accountBalanceRepository.getLatestBalance(bankName, last4)
                }
                if (mustCreateFromStatement) {
                    val createdAccount = resolvedEntities.firstOrNull()
                        ?: fallbackAccount?.let { (bankName, last4) ->
                            accountBalanceRepository.getLatestBalance(bankName, last4)
                        }
                    if (createdAccount != null) {
                        applyMainAccount(createdAccount)
                    }
                } else if (!hasValidMainAccount(accountsAfterImport)) {
                    val primaryAccount = preferredAccount
                        ?: fallbackAccount?.let { (bankName, last4) ->
                            accountBalanceRepository.getLatestBalance(bankName, last4)
                        }
                        ?: resolvedEntities.firstOrNull()
                        ?: accountsAfterImport.firstOrNull()
                    if (primaryAccount != null) {
                        applyMainAccount(primaryAccount)
                    }
                }

                var importedCount = 0
                // Reuse category/subcategory lookups across rows to avoid repeat queries.
                // Subcategory misses are cached too (null value), hence the explicit key check below.
                val categoryCache = mutableMapOf<String, com.ritesh.cashiro.data.database.entity.CategoryEntity>()
                val subcategoryCache = mutableMapOf<
                    String,
                    Pair<com.ritesh.cashiro.data.database.entity.CategoryEntity, com.ritesh.cashiro.data.database.entity.SubcategoryEntity>?
                >()
                analysis.transactionItems.forEachIndexed { index, item ->
                    val decision = transactionDecisions[index] ?: item.initialDecision
                    if (decision == TransactionImportDecision.SKIP) return@forEachIndexed

                    val parsed = item.parsed

                    // Handle Override logic: Delete existing transaction if it's a duplicate and user wants to override
                    if (decision == TransactionImportDecision.OVERRIDE_EXISTING && item.duplicateMatch != null) {
                        transactionRepository.deleteTransaction(item.duplicateMatch, hardDelete = true)
                    }

                    val hash = generateHash(parsed.smsBody, parsed.amount.toString(), parsed.timestamp)
                    
                    // Check if already exists (incase another transaction in same PDF has same hash, though unlikely)
                    if (transactionRepository.getTransactionByHash(hash) == null) {
                        val resolved = parsed.accountLast4?.let { resolvedAccounts[it] }
                            ?: fallbackAccount
                            ?: preferredAccount?.let { it.bankName to it.accountLast4 }
                        val entityType = when (parsed.type) {
                            com.ritesh.parser.core.TransactionType.INCOME -> TransactionType.INCOME
                            else -> TransactionType.EXPENSE
                        }
                        // Category follows the merchant keyword mapping used for SMS imports
                        // (Miscellaneous when nothing matches). The statement note (description)
                        // maps to an existing subcategory when one matches (its parent category
                        // then wins). Import never creates subcategories: with no match the
                        // subcategory stays empty and the description is kept on the transaction.
                        val isIncome = entityType == TransactionType.INCOME
                        val categoryName = statementCategoryFor(parsed)
                        val mappedCategory = categoryCache[categoryName]
                            ?: subcategoryRepository.ensureCategory(
                                categoryName = categoryName,
                                isIncome = isIncome
                            ).also { categoryCache[categoryName] = it }
                        val subcategoryName = normalizeSubcategoryName(parsed.description)
                        val resolvedSubcategory = subcategoryName?.let { name ->
                            val cacheKey = "${mappedCategory.name}|$isIncome|${name.lowercase()}"
                            if (cacheKey in subcategoryCache) subcategoryCache[cacheKey]
                            else subcategoryRepository.findSubcategoryMatch(mappedCategory.name, name, isIncome)
                                .also { subcategoryCache[cacheKey] = it }
                        }
                        val ensuredCategory = resolvedSubcategory?.first ?: mappedCategory
                        val ensuredSubcategory = resolvedSubcategory?.second
                        val transaction = TransactionEntity(
                            amount = parsed.amount,
                            merchantName = parsed.merchant ?: "Unknown",
                            category = ensuredCategory.name,
                            subcategory = ensuredSubcategory?.name,
                            transactionType = entityType,
                            dateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(parsed.timestamp), ZoneId.systemDefault()),
                            description = parsed.description,
                            smsBody = parsed.smsBody,
                            bankName = resolved?.first ?: parsed.bankName,
                            accountNumber = resolved?.second ?: parsed.accountLast4,
                            transactionHash = hash,
                            currency = parsed.currency
                        )

                        // Apply rules to the transaction
                        val activeRules = ruleRepository.getActiveRulesByType(transaction.transactionType)

                        // Check if this transaction should be blocked
                        val blockingRule = ruleEngine.shouldBlockTransaction(
                            transaction,
                            transaction.smsBody,
                            activeRules
                        )

                        if (blockingRule != null) {
                            Log.d("DataPrivacyViewModel", "Transaction blocked by rule: ${blockingRule.name}")
                            return@forEachIndexed
                        }

                        // Apply non-blocking rules
                        val (entityWithRules, ruleApplications) = ruleEngine.evaluateRules(
                            transaction,
                            transaction.smsBody,
                            activeRules
                        )

                        val rowId = transactionRepository.insertTransaction(entityWithRules)
                        if (rowId != -1L) {
                            if (ruleApplications.isNotEmpty()) {
                                // Update transactionId in ruleApplications before saving
                                val applicationsWithId = ruleApplications.map { 
                                    it.copy(transactionId = rowId.toString())
                                }
                                ruleRepository.saveRuleApplications(applicationsWithId)
                                Log.d("DataPrivacyViewModel", "Applied ${ruleApplications.size} rules to transaction")
                            }
                            importedCount++
                        }
                    }
                }

                // On-device AI pass for merchants still in Miscellaneous (no-op without the model).
                if (importedCount > 0) {
                    com.ritesh.cashiro.worker.MerchantCategorizationWorker.enqueue(context)
                }

                _uiState.update {
                    it.copy(
                        isPdfProcessing = false,
                        pdfAnalysisResult = null,
                        importExportMessage = "Successfully imported $importedCount transactions from PDF!",
                        hasNewAccountsCreated = newAccountsCreated
                    )
                }
            } catch (e: Exception) {
                Log.e("DataPrivacyViewModel", "Error committing PDF import", e)
                _uiState.update { it.copy(isPdfProcessing = false, pdfProcessingError = e.message) }
            }
        }
    }

    // Dismiss the PDF import dialog without saving.
    fun dismissPdfImport() {
        _uiState.update { it.copy(isPdfProcessing = false, pdfAnalysisResult = null, pdfProcessingError = null) }
    }

    private fun generateHash(message: String, amount: String, timestamp: Long): String {
        val input = "$message$amount$timestamp"
        return MessageDigest.getInstance("MD5")
            .digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    /**
     * Category for a statement row: the user's saved merchant mapping, then the merchant
     * keyword rules, then (for outflows) the payment note, then the payee's UPI ID handle.
     */
    private suspend fun statementCategoryFor(parsed: com.ritesh.parser.core.ParsedTransaction): String {
        val merchant = parsed.merchant.orEmpty()
        if (merchant.isNotBlank()) {
            merchantMappingRepository.getCategoryForMerchant(merchant)?.let { return it }
        }
        val byMerchant = CategoryMapping.getCategory(merchant)
        if (byMerchant != "Miscellaneous" || parsed.type == com.ritesh.parser.core.TransactionType.INCOME) {
            return byMerchant
        }
        return CategoryMapping.getCategoryFromNote(parsed.description)
            ?: CategoryMapping.getCategoryFromUpiId(parsed.smsBody)
            ?: byMerchant
    }

    /** Turns a statement note into a stable Title Case subcategory name. */
    private fun normalizeSubcategoryName(raw: String?): String? {
        val cleaned = raw?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        if (cleaned.isBlank()) return null
        return cleaned.split(" ").joinToString(" ") { word ->
            word.lowercase().replaceFirstChar { it.uppercase() }
        }
    }

    fun clearImportExportMessage() {
        _uiState.update { it.copy(importExportMessage = null, hasNewAccountsCreated = false) }
    }
    
    fun clearExportedFile() {
        _uiState.update { it.copy(exportedBackupFile = null) }
    }

    private fun extractUtr(text: String?): String? {
        if (text == null) return null
        // Matches UPI: 123 456... or UTR No. 123 456... etc (allowing spaces in digits)
        val utrRegex = Regex("""(?:UPI[:\s]*|UTR\s+No\.?[:\s]*|Ref\s+No\.?[:\s]*|ID[:\s]*)([\d\s]+)""", RegexOption.IGNORE_CASE)
        return utrRegex.find(text)?.groupValues?.get(1)?.replace(Regex("""\D"""), "")
    }
}
