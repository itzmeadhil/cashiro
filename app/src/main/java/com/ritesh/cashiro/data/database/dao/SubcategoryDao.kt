package com.ritesh.cashiro.data.database.dao

import androidx.room.*
import com.ritesh.cashiro.data.database.entity.SubcategoryEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SubcategoryDao {
    @Query("SELECT * FROM subcategories WHERE category_id = :categoryId ORDER BY name ASC")
    fun getSubcategoriesByCategoryId(categoryId: Long): Flow<List<SubcategoryEntity>>

    @Query("SELECT * FROM subcategories ORDER BY name ASC")
    fun getAllSubcategories(): Flow<List<SubcategoryEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSubcategory(subcategory: SubcategoryEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSubcategories(subcategories: List<SubcategoryEntity>)

    @Update suspend fun updateSubcategory(subcategory: SubcategoryEntity)

    @Delete suspend fun deleteSubcategory(subcategory: SubcategoryEntity)

    @Query("SELECT * FROM subcategories WHERE id = :subcategoryId")
    suspend fun getSubcategoryById(subcategoryId: Long): SubcategoryEntity?

    // Name lookups are trimmed and case-insensitive: "Rent" and " rent" are the same subcategory.
    @Query("SELECT * FROM subcategories WHERE name = TRIM(:subcategoryName) COLLATE NOCASE ORDER BY id ASC LIMIT 1")
    suspend fun getSubcategoryByName(subcategoryName: String): SubcategoryEntity?

    @Query(
        "SELECT * FROM subcategories WHERE category_id = :categoryId " +
            "AND name = TRIM(:subcategoryName) COLLATE NOCASE LIMIT 1"
    )
    suspend fun getSubcategoryByCategoryAndName(
        categoryId: Long,
        subcategoryName: String
    ): SubcategoryEntity?

    /** Oldest subcategory named [subcategoryName] whose parent category matches [isIncome]. */
    @Query(
        "SELECT s.* FROM subcategories s INNER JOIN categories c ON c.id = s.category_id " +
            "WHERE s.name = TRIM(:subcategoryName) COLLATE NOCASE AND c.is_income = :isIncome " +
            "ORDER BY s.id ASC LIMIT 1"
    )
    suspend fun findSubcategoryByNameForType(
        subcategoryName: String,
        isIncome: Boolean
    ): SubcategoryEntity?

    @Query("DELETE FROM subcategories WHERE id = :subcategoryId")
    suspend fun deleteSubcategoryById(subcategoryId: Long)

    @Query("SELECT COUNT(*) FROM subcategories") suspend fun getSubcategoryCount(): Int
}
