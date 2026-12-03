package com.ritesh.cashiro.data.manager

import com.ritesh.cashiro.data.manager.MerchantCategoryClassifier.Companion.buildBatchPrompt
import com.ritesh.cashiro.data.manager.MerchantCategoryClassifier.Companion.parseBatch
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
    fun `batch prompt numbers merchants and lists categories once`() {
        val prompt = buildBatchPrompt(
            listOf(
                MerchantCategoryClassifier.MerchantEvidence("SAMPLE\nSTORE   LTD", listOf("TEA"), java.math.BigDecimal("20.00")),
                MerchantCategoryClassifier.MerchantEvidence("CITY CAB")
            ),
            categories
        )
        assertEquals(1, Regex("Food & Drinks").findAll(prompt).count())
        assertTrue(prompt.contains("1. SAMPLE STORE LTD | notes: TEA | usual amount: 20\n2. CITY CAB\n"))
        assertTrue(prompt.endsWith("Answer:"))
    }

    @Test
    fun `parses numbered batch answers back to merchants`() {
        val merchants = listOf("SHOP A", "CAB B", "PERSON C")
        val reply = "1. Groceries\n2) **Transport**\n3. Miscellaneous"
        assertEquals(
            mapOf("SHOP A" to "Groceries", "CAB B" to "Transport", "PERSON C" to "Miscellaneous"),
            parseBatch(reply, merchants, categories)
        )
    }

    @Test
    fun `batch parsing leaves skipped, unknown and out-of-range lines out or null`() {
        val merchants = listOf("SHOP A", "CAB B", "PERSON C")
        val reply = "Here you go:\n1. Groceries\n3. Electronics\n7. Transport\n1. Transport"
        assertEquals(mapOf("SHOP A" to "Groceries", "PERSON C" to null), parseBatch(reply, merchants, categories))
    }
}
