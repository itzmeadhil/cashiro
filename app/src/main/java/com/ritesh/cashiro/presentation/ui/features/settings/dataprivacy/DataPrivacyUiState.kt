package com.ritesh.cashiro.presentation.ui.features.settings.dataprivacy

import com.ritesh.cashiro.data.backup.BackupConfiguration
import com.ritesh.cashiro.data.database.entity.AccountBalanceEntity
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import java.io.File

/**
 * Holds the result of the PDF analysis phase.
 */
data class PdfAnalysisResult(
// Parsed transactions waiting to be committed.
    val pendingTransactions: List<com.ritesh.parser.core.ParsedTransaction>,
    // Enriched transaction items with duplicate info and decisions.
    val transactionItems: List<PdfTransactionImportItem>,
    // Number of distinct transactions extracted.
    val transactionCount: Int,
    // Accounts found in this PDF (last4 → existing account or null if new).
    val accountMatches: List<PdfAccountMatch>
)

data class PdfTransactionImportItem(
    val parsed: com.ritesh.parser.core.ParsedTransaction,
    val duplicateMatch: TransactionEntity? = null,
    // Category/subcategory the row will be filed under; computed read-only for the preview.
    val categoryName: String = "Miscellaneous",
    val subcategoryName: String? = null,
    // True when the subcategory does not exist yet and will be created on import.
    val isNewSubcategory: Boolean = false,
    val initialDecision: TransactionImportDecision = if (duplicateMatch != null) TransactionImportDecision.SKIP else TransactionImportDecision.IMPORT_NEW
)

enum class TransactionImportDecision { IMPORT_NEW, SKIP, OVERRIDE_EXISTING }

data class PdfAccountMatch(
    val last4: String,
    val bankNameInPdf: String,
    // Existing account in the DB that matches, or null if no match.
    val existingAccount: AccountBalanceEntity?
) {
    val hasExistingMatch: Boolean get() = existingAccount != null
}

/**
 * User's decision for each account found in the PDF.
 */
enum class AccountImportDecision { MERGE_WITH_EXISTING, CREATE_NEW }

data class DataPrivacyUiState(
    val importExportMessage: String? = null,
    val exportedBackupFile: File? = null,
    val backupConfiguration: BackupConfiguration = BackupConfiguration(),

    // PDF import flow
    val isPdfProcessing: Boolean = false,
    val pdfAnalysisResult: PdfAnalysisResult? = null,
    val pdfProcessingError: String? = null,
    val pdfImportAccounts: List<AccountBalanceEntity> = emptyList(),
    val hasNewAccountsCreated: Boolean = false,

    // Main account selection after an import that resulted in multiple accounts
    val showMainAccountSelection: Boolean = false,
    val mainAccountSelectionAccounts: List<AccountBalanceEntity> = emptyList()
)
