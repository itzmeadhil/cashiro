package com.ritesh.cashiro.presentation.ui.features.settings.transactions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.data.database.entity.TransactionType
import com.ritesh.cashiro.data.repository.TransactionRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class DeleteTransactionsUiState(
    val filteredTransactions: List<TransactionEntity> = emptyList(),
    val selectedIds: Set<Long> = emptySet(),
    val query: String = "",
    val typeFilter: TransactionType? = null,
    val categoryFilter: String? = null,
    val totalCount: Int = 0
)

@HiltViewModel
class DeleteTransactionsViewModel @Inject constructor(
    private val transactionRepository: TransactionRepository
) : ViewModel() {

    private val query = MutableStateFlow("")
    private val typeFilter = MutableStateFlow<TransactionType?>(null)
    private val categoryFilter = MutableStateFlow<String?>(null)
    private val selectedIds = MutableStateFlow<Set<Long>>(emptySet())

    val categories: StateFlow<List<String>> = transactionRepository.getAllCategories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val uiState: StateFlow<DeleteTransactionsUiState> = combine(
        transactionRepository.getAllTransactions(),
        query,
        typeFilter,
        categoryFilter,
        selectedIds
    ) { transactions, searchQuery, selectedType, selectedCategory, selected ->
        val filtered = transactions.filter { transaction ->
            val matchesType = selectedType == null || transaction.transactionType == selectedType
            val matchesCategory = selectedCategory == null || transaction.category == selectedCategory
            val matchesQuery = searchQuery.isBlank() ||
                transaction.merchantName.contains(searchQuery, ignoreCase = true) ||
                transaction.category.contains(searchQuery, ignoreCase = true) ||
                transaction.subcategory?.contains(searchQuery, ignoreCase = true) == true ||
                transaction.bankName?.contains(searchQuery, ignoreCase = true) == true ||
                transaction.accountNumber?.contains(searchQuery, ignoreCase = true) == true ||
                transaction.description?.contains(searchQuery, ignoreCase = true) == true ||
                transaction.amount.toPlainString().contains(searchQuery)

            matchesType && matchesCategory && matchesQuery
        }

        val visibleIds = filtered.mapTo(mutableSetOf()) { it.id }
        DeleteTransactionsUiState(
            filteredTransactions = filtered,
            selectedIds = selected.intersect(visibleIds),
            query = searchQuery,
            typeFilter = selectedType,
            categoryFilter = selectedCategory,
            totalCount = transactions.size
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        DeleteTransactionsUiState()
    )

    fun setQuery(value: String) {
        query.value = value
    }

    fun setTypeFilter(value: TransactionType?) {
        typeFilter.value = value
    }

    fun setCategoryFilter(value: String?) {
        categoryFilter.value = value
    }

    fun toggleSelection(id: Long) {
        selectedIds.update { selected ->
            if (id in selected) selected - id else selected + id
        }
    }

    fun selectAllFiltered() {
        selectedIds.value = uiState.value.filteredTransactions.mapTo(mutableSetOf()) { it.id }
    }

    fun clearSelection() {
        selectedIds.value = emptySet()
    }

    fun deleteTransactions(transactions: List<TransactionEntity>) {
        if (transactions.isEmpty()) return
        viewModelScope.launch {
            transactionRepository.deleteTransactions(transactions)
            selectedIds.value = emptySet()
        }
    }
}
