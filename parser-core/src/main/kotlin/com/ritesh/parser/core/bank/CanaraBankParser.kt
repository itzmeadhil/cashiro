package com.ritesh.parser.core.bank

import java.math.BigDecimal

/**
 * Parser for Canara Bank SMS messages
 */
class CanaraBankParser : BankParser() {

    override fun getBankName() = "Canara Bank"

    override fun canHandle(sender: String): Boolean {
        val normalizedSender = sender.uppercase()
        return normalizedSender.contains("CANBNK") ||
                normalizedSender.contains("CANBKNK") ||
                normalizedSender.contains("CCANBNK") ||
                normalizedSender.contains("CANARA")
    }

    override fun extractAmount(message: String): BigDecimal? {
        // Pattern: Rs.23.00 paid thru
        val upiAmountPattern = Regex(
            """Rs\.?\s*([\d,]+(?:\.\d{2})?)\s+paid""",
            RegexOption.IGNORE_CASE
        )
        upiAmountPattern.find(message)?.let { match ->
            val amount = match.groupValues[1].replace(",", "")
            return try {
                BigDecimal(amount)
            } catch (e: NumberFormatException) {
                null
            }
        }

        // Pattern: INR 50.00 has been DEBITED
        val debitPattern = Regex(
            """INR\s+([\d,]+(?:\.\d{2})?)\s+has\s+been\s+DEBITED""",
            RegexOption.IGNORE_CASE
        )
        debitPattern.find(message)?.let { match ->
            val amount = match.groupValues[1].replace(",", "")
            return try {
                BigDecimal(amount)
            } catch (e: NumberFormatException) {
                null
            }
        }

        // Pattern: Dr. INR 10.00 / Cr. INR 10.00
        val drCrPattern = Regex(
            """(?:Dr\.?|Cr\.?)\s+INR\s*([\d,]+(?:\.\d{2})?)""",
            RegexOption.IGNORE_CASE
        )
        drCrPattern.find(message)?.let { match ->
            val amount = match.groupValues[1].replace(",", "")
            return try {
                BigDecimal(amount)
            } catch (e: NumberFormatException) {
                null
            }
        }

        // Fall back to base class patterns
        return super.extractAmount(message)
    }

    override fun extractMerchant(message: String, sender: String): String? {
        // Pattern: paid thru A/C XX1234 on 08-8-25 16:41:00 to BMTC BUS KA57F6
        val upiMerchantPattern = Regex(
            """\sto\s+([^,]+?)(?:,\s*UPI|\.|-Canara)""",
            RegexOption.IGNORE_CASE
        )
        upiMerchantPattern.find(message)?.let { match ->
            val merchant = cleanMerchantName(match.groupValues[1].trim())
            if (isValidMerchantName(merchant)) {
                return merchant
            }
        }

        // Pattern: Dr. INR 10.00 ... to Santhanamari; UPI:
        val drCrMerchantPattern = Regex(
            """\b(?:Dr\.?|Cr\.?)\s+INR\s*[\d,]+(?:\.\d{2})?.*?\s+to\s+([^;.\n]+?)(?:;|\s+UPI|\s+Ref|-Canara|$)""",
            RegexOption.IGNORE_CASE
        )
        drCrMerchantPattern.find(message)?.let { match ->
            val merchant = cleanMerchantName(match.groupValues[1].trim())
            if (isValidMerchantName(merchant)) {
                return merchant
            }
        }

        // Check if it's a generic debit
        if (message.contains("DEBITED", ignoreCase = true) || Regex("""\bDr\.?\b""", RegexOption.IGNORE_CASE).containsMatchIn(message)) {
            return "Canara Bank Debit"
        }

        // Fall back to base class patterns
        return super.extractMerchant(message, sender)
    }

    override fun extractAccountLast4(message: String): String? {
        // Pattern: account XXX123 or A/C XX1234
        val accountPattern = Regex(
            """(?:account|A/C)\s+(?:XX|X\*+)?(\d{3,4})""",
            RegexOption.IGNORE_CASE
        )
        accountPattern.find(message)?.let { match ->
            return match.groupValues[1]
        }

        return super.extractAccountLast4(message)
    }

    override fun extractBalance(message: String): BigDecimal? {
        // Pattern: Total Avail.bal INR 1,092.62
        val balancePattern = Regex(
            """(?:Total\s+)?Avail\.?bal\s+INR\s+([\d,]+(?:\.\d{2})?)""",
            RegexOption.IGNORE_CASE
        )
        balancePattern.find(message)?.let { match ->
            val balanceStr = match.groupValues[1].replace(",", "")
            return try {
                BigDecimal(balanceStr)
            } catch (e: NumberFormatException) {
                null
            }
        }

        // Pattern: Bal INR 18,583.84
        val balInrPattern = Regex(
            """\bBal\s+INR\s+([\d,]+(?:\.\d{2})?)""",
            RegexOption.IGNORE_CASE
        )
        balInrPattern.find(message)?.let { match ->
            val balanceStr = match.groupValues[1].replace(",", "")
            return try {
                BigDecimal(balanceStr)
            } catch (e: NumberFormatException) {
                null
            }
        }

        return super.extractBalance(message)
    }

    override fun extractReference(message: String): String? {
        // Pattern: UPI Ref 123456789012
        val upiRefPattern = Regex(
            """UPI\s+Ref\s+(\d+)""",
            RegexOption.IGNORE_CASE
        )
        upiRefPattern.find(message)?.let { match ->
            return match.groupValues[1]
        }

        // Pattern: UPI: 670252585672
        val upiColonPattern = Regex(
            """UPI:\s*(\d+)""",
            RegexOption.IGNORE_CASE
        )
        upiColonPattern.find(message)?.let { match ->
            return match.groupValues[1]
        }

        return super.extractReference(message)
    }

    override fun isTransactionMessage(message: String): Boolean {
        val lowerMessage = message.lowercase()

        // Skip failed transactions
        if (lowerMessage.contains("failed due to")) {
            return false
        }

        // Check for Canara-specific transaction keywords
        if (lowerMessage.contains("paid thru") ||
            lowerMessage.contains("has been debited") ||
            lowerMessage.contains("has been credited") ||
            DR_CR_PATTERN.containsMatchIn(message)
        ) {
            return true
        }

        return super.isTransactionMessage(message)
    }

    companion object {
        private val DR_CR_PATTERN = Regex("""\b(?:Dr|Cr)\.?\b""", RegexOption.IGNORE_CASE)
    }
}