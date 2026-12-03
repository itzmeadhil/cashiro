package com.ritesh.cashiro.data.manager

import com.ritesh.cashiro.data.manager.MerchantCategoryClassifier.Companion.buildPrompt
import com.ritesh.cashiro.data.manager.MerchantCategoryClassifier.Companion.parseCategory
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MerchantCategoryClassifierTest {

    private val categories = listOf("Food & Drinks", "Groceries", "Transport", "Miscellaneous")

    @Test
    fun `parses exact and decorated replies`() {
        assertEquals("Groceries", parseCategory("Groceries", categories))
        assertEquals("Groceries", parseCategory("  groceries.\n", categories))
        assertEquals("Food & Drinks", parseCategory("Category: \"Food & Drinks\"", categories))
        assertEquals("Transport", parseCategory("**Transport**\nBecause it is a taxi.", categories))
    }

    @Test
    fun `accepts a reply that mentions exactly one category`() {
        assertEquals("Transport", parseCategory("The best fit is Transport", categories))
    }

    @Test
    fun `rejects unknown, empty, or ambiguous replies`() {
        assertNull(parseCategory("Electronics", categories))
        assertNull(parseCategory("   ", categories))
        assertNull(parseCategory("Groceries or Transport", categories))
    }

    @Test
    fun `prompt lists categories and flattens the merchant name`() {
        val prompt = buildPrompt("SAMPLE\nSTORE   LTD", categories)
        assertTrue(prompt.contains("Food & Drinks, Groceries, Transport, Miscellaneous"))
        assertTrue(prompt.contains("Merchant: SAMPLE STORE LTD\n"))
        assertTrue(prompt.endsWith("Category:"))
    }
}
