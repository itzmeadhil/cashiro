
package com.ritesh.cashiro.data.repository

import android.content.Context
import com.ritesh.cashiro.data.database.dao.SubcategoryDao
import com.ritesh.cashiro.data.database.dao.CategoryDao
import com.ritesh.cashiro.data.database.entity.CategoryEntity
import com.ritesh.cashiro.data.database.entity.SubcategoryEntity
import com.ritesh.cashiro.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.time.LocalDateTime
import dagger.hilt.android.qualifiers.ApplicationContext
import com.ritesh.cashiro.utils.IconResolutionUtils
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SubcategoryRepository @Inject constructor(
    private val subcategoryDao: SubcategoryDao,
    private val categoryDao: CategoryDao,
    @ApplicationContext private val context: Context,
    @ApplicationScope private val externalScope: CoroutineScope
) {
    val subcategoriesMap: StateFlow<Map<Long, List<SubcategoryEntity>>> = subcategoryDao.getAllSubcategories()
        .map { allSubs -> allSubs.groupBy { it.categoryId } }
        .stateIn(
            scope = externalScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyMap()
        )
    fun getSubcategoriesByCategoryId(categoryId: Long): Flow<List<SubcategoryEntity>> {
        return subcategoryDao.getSubcategoriesByCategoryId(categoryId)
    }

    fun getAllSubcategories(): Flow<List<SubcategoryEntity>> {
        return subcategoryDao.getAllSubcategories()
    }

    suspend fun getSubcategoryByName(name: String): SubcategoryEntity? {
        return subcategoryDao.getSubcategoryByName(name)
    }

    suspend fun getSubcategoryByCategoryAndName(categoryId: Long, name: String): SubcategoryEntity? {
        return subcategoryDao.getSubcategoryByCategoryAndName(categoryId, name)
    }

    suspend fun createSubcategory(
        categoryId: Long,
        name: String,
        iconResId: Int = 0,
        iconName: String = "",
        color: String = "#757575"
    ): Long {
        val subcategory = SubcategoryEntity(
            categoryId = categoryId,
            name = name,
            iconResId = iconResId,
            iconName = iconName,
            color = color,
            isSystem = false
        )
        return subcategoryDao.insertSubcategory(subcategory)
    }

    /**
     * Returns the [categoryName] category, creating it when it does not exist.
     * Category names are unique, so an existing category is always reused.
     */
    suspend fun ensureCategory(
        categoryName: String,
        isIncome: Boolean = false,
        color: String = "#91CC4D",
        iconName: String = "type_stationary_clipboard"
    ): CategoryEntity {
        val name = categoryName.trim()
        categoryDao.getCategoryByName(name)?.let { return it }
        val entity = CategoryEntity(
            name = name,
            color = color,
            iconName = iconName,
            isSystem = false,
            isIncome = isIncome
        )
        val id = categoryDao.insertCategory(entity)
        return categoryDao.getCategoryByName(name) ?: entity.copy(id = id)
    }

    /**
     * Returns the subcategory named [name] under [categoryId], creating it when missing.
     * Uniqueness is (category_id, name), so the same name may exist in different categories
     * but never twice within one category.
     */
    suspend fun ensureSubcategory(
        categoryId: Long,
        name: String,
        color: String = "#757575",
        iconName: String = "type_stationary_clipboard"
    ): SubcategoryEntity {
        val cleanName = name.trim()
        subcategoryDao.getSubcategoryByCategoryAndName(categoryId, cleanName)?.let { return it }
        val entity = SubcategoryEntity(
            categoryId = categoryId,
            name = cleanName,
            color = color,
            iconName = iconName,
            isSystem = false
        )
        val id = subcategoryDao.insertSubcategory(entity)
        return subcategoryDao.getSubcategoryByCategoryAndName(categoryId, cleanName)
            ?: entity.copy(id = id)
    }

    /**
     * Read-only lookup of an existing subcategory named [name] for an imported transaction.
     * Order: subcategory under [preferredCategoryName] → subcategory of the same
     * income/expense type in any category. Returns it with its parent category, or null.
     */
    suspend fun findSubcategoryMatch(
        preferredCategoryName: String,
        name: String,
        isIncome: Boolean
    ): Pair<CategoryEntity, SubcategoryEntity>? {
        categoryDao.getCategoryByName(preferredCategoryName)?.let { category ->
            subcategoryDao.getSubcategoryByCategoryAndName(category.id, name)
                ?.let { return category to it }
        }
        val existing = subcategoryDao.findSubcategoryByNameForType(name, isIncome) ?: return null
        val parent = categoryDao.getCategoryById(existing.categoryId) ?: return null
        return parent to existing
    }

    /** [findSubcategoryMatch], creating the subcategory under [preferredCategory] when none exists. */
    suspend fun resolveSubcategory(
        preferredCategory: CategoryEntity,
        name: String,
        isIncome: Boolean
    ): Pair<CategoryEntity, SubcategoryEntity> {
        return findSubcategoryMatch(preferredCategory.name, name, isIncome)
            ?: (preferredCategory to ensureSubcategory(preferredCategory.id, name))
    }

    suspend fun updateSubcategory(subcategory: SubcategoryEntity) {
        subcategoryDao.updateSubcategory(
            subcategory.copy(updatedAt = LocalDateTime.now())
        )
    }

    suspend fun resetSubcategoryToDefault(subcategoryId: Long) {
        val subcategory = subcategoryDao.getSubcategoryById(subcategoryId)
        if (subcategory != null && subcategory.isSystem) {
            // Reset to default values
            val resetSubcategory = subcategory.copy(
                name = subcategory.defaultName ?: subcategory.name,
                iconResId = subcategory.defaultIconResId ?: subcategory.iconResId,
                iconName = subcategory.defaultIconName ?: subcategory.iconName,
                color = subcategory.defaultColor ?: subcategory.color,
                updatedAt = LocalDateTime.now()
            )
            subcategoryDao.updateSubcategory(resetSubcategory)
        }
    }

    suspend fun deleteSubcategory(subcategory: SubcategoryEntity): Boolean {
        // Only delete non-system subcategories
        if (!subcategory.isSystem) {
            subcategoryDao.deleteSubcategory(subcategory)
            return true
        }
        return false
    }

    suspend fun deleteSubcategoryById(subcategoryId: Long): Boolean {
        val subcategory = subcategoryDao.getSubcategoryById(subcategoryId)
        if (subcategory != null && !subcategory.isSystem) {
            subcategoryDao.deleteSubcategoryById(subcategoryId)
            return true
        }
        return false
    }

    suspend fun initializeDefaultSubcategories() {
        if (subcategoryDao.getSubcategoryCount() == 0) {
            val foodCategory = categoryDao.getCategoryByName("Food & Drinks")
            if (foodCategory != null) {
                val defaultSubcategories = listOf(
                    "Eat out",
                    "Take Away",
                    "Tea & Coffee",
                    "FastFood",
                    "Snacks"
                ).map { name ->
                    SubcategoryEntity(
                        categoryId = foodCategory.id,
                        name = name
                    )
                }
                subcategoryDao.insertSubcategories(defaultSubcategories)
            }
        }
    }
}
