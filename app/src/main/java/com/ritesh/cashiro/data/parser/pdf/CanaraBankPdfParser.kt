package com.ritesh.cashiro.data.parser.pdf

import android.util.Log
import com.ritesh.parser.core.ParsedTransaction
import com.ritesh.parser.core.TransactionType
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class CanaraBankPdfParser : PdfStatementParser {

    override fun canHandle(text: String): Boolean {
        val lower = text.lowercase()
        return (lower.contains("canara bank") || lower.contains("cnrb")) &&
            lower.contains("statement for a/c") &&
            lower.contains("particulars")
    }

    override fun parse(text: String): List<ParsedTransaction> {
        val transactions = mutableListOf<ParsedTransaction>()
        val accountLast4 = extractAccountLast4(text)
        val lines = text.lines()

        var currentDate: LocalDate? = null
        val currentParticulars = mutableListOf<String>()
        var currentAmounts = mutableListOf<BigDecimal>()
        var currentBalance: BigDecimal? = null

        var previousBalance: BigDecimal? = extractOpeningBalance(text)

        fun flush() {
            val date = currentDate ?: return
            val particulars = currentParticulars.joinToString(" ").replace(Regex("\\s+"), " ").trim()
            if (particulars.isBlank() || currentAmounts.isEmpty()) {
                currentParticulars.clear()
                currentAmounts.clear()
                currentBalance = null
                return
            }

            val amount = resolveAmount(currentAmounts, previousBalance, currentBalance) ?: run {
                previousBalance = currentBalance ?: previousBalance
                currentParticulars.clear()
                currentAmounts.clear()
                currentBalance = null
                return
            }
            if (amount == BigDecimal.ZERO) {
                previousBalance = currentBalance ?: previousBalance
                currentParticulars.clear()
                currentAmounts.clear()
                currentBalance = null
                return
            }

            val type = if (amount < BigDecimal.ZERO) TransactionType.INCOME else TransactionType.EXPENSE
            val absAmount = amount.abs()
            val time = extractTime(particulars)
            val dateTime = LocalDateTime.of(date, time ?: LocalTime.NOON)
            val merchant = extractMerchant(particulars)
            val reference = extractReference(particulars)

            transactions.add(
                ParsedTransaction(
                    amount = absAmount,
                    type = type,
                    merchant = merchant,
                    reference = reference,
                    accountLast4 = accountLast4,
                    balance = currentBalance,
                    creditLimit = null,
                    smsBody = particulars,
                    sender = "Canara Bank PDF",
                    timestamp = dateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                    bankName = "Canara Bank",
                    isFromCard = false,
                    currency = "INR",
                    fromAccount = if (type == TransactionType.EXPENSE) accountLast4 else null,
                    toAccount = if (type == TransactionType.INCOME) accountLast4 else null
                )
            )

            previousBalance = currentBalance ?: previousBalance
            currentParticulars.clear()
            currentAmounts.clear()
            currentBalance = null
        }

        for (raw in lines) {
            val line = raw.replace('\u00A0', ' ').trimEnd()
            val trimmed = line.trim()
            if (trimmed.isBlank()) continue
            if (shouldSkipLine(trimmed)) continue

            val dateMatch = DATE_START_REGEX.find(trimmed)
            if (dateMatch != null) {
                flush()
                currentDate = parseDate(dateMatch.groupValues[1])
                val rest = trimmed.removePrefix(dateMatch.value).trim()
                parseLineContent(rest, currentParticulars, currentAmounts) { currentBalance = it }
                continue
            }

            if (currentDate != null) {
                parseLineContent(trimmed, currentParticulars, currentAmounts) { currentBalance = it }
            }
        }
        flush()

        Log.d(TAG, "Canara PDF parsed ${transactions.size} transactions")
        return transactions
    }

    private fun parseLineContent(
        text: String,
        particulars: MutableList<String>,
        amounts: MutableList<BigDecimal>,
        onBalance: (BigDecimal) -> Unit
    ) {
        var remaining = text
        val amountMatches = AMOUNT_REGEX.findAll(text).toList()
        if (amountMatches.isNotEmpty()) {
            amountMatches.forEach { m ->
                parseAmount(m.groupValues[1])?.let { amounts.add(it) }
            }
            remaining = AMOUNT_REGEX.replace(text, " ").replace(Regex("\\s+"), " ").trim()
            // Last amount on transaction row is usually balance in this format
            amountMatches.lastOrNull()?.groupValues?.get(1)?.let { parseAmount(it) }?.let(onBalance)
        }

        if (remaining.isNotBlank() && !shouldSkipLine(remaining)) {
            particulars.add(remaining)
        }
    }

    private fun resolveAmount(
        amounts: List<BigDecimal>,
        previousBalance: BigDecimal?,
        currentBalance: BigDecimal?
    ): BigDecimal? {
        if (amounts.isEmpty()) return null
        val txnAmounts = if (amounts.size >= 2) amounts.dropLast(1) else amounts
        val nonZero = txnAmounts.filter { it != BigDecimal.ZERO }
        if (nonZero.isEmpty()) return null

        val net = nonZero.reduce { acc, v -> acc + v }
        if (previousBalance != null && currentBalance != null) {
            val delta = currentBalance - previousBalance
            if (delta.compareTo(BigDecimal.ZERO) != 0 && delta.abs().compareTo(net.abs()) == 0) {
                // Positive delta: balance increased -> income; negative delta: expense
                return if (delta > BigDecimal.ZERO) net.abs().negate() else net.abs()
            }
        }
        return net
    }

    private fun extractOpeningBalance(text: String): BigDecimal? {
        val m = Regex("""Opening Balance\s+(-?[\d,]+\.\d{2})""", RegexOption.IGNORE_CASE).find(text)
        return m?.groupValues?.get(1)?.let(::parseAmount)
    }

    private fun extractAccountLast4(text: String): String? {
        val m = Regex("""Statement\s+for\s+A/c\s+(\d{3,})""", RegexOption.IGNORE_CASE).find(text)
        return m?.groupValues?.get(1)?.takeLast(4)
    }

    private fun extractTime(particulars: String): LocalTime? {
        val m = Regex("""\b(\d{2}:\d{2}:\d{2})\b""").find(particulars) ?: return null
        return runCatching { LocalTime.parse(m.groupValues[1], DateTimeFormatter.ofPattern("HH:mm:ss")) }.getOrNull()
    }

    private fun extractMerchant(particulars: String): String {
        val upi = Regex("""UPI/(?:DR|CR|REV)/[A-Z0-9]+/([^/]+)/""", RegexOption.IGNORE_CASE).find(particulars)
        if (upi != null) return cleanMerchant(upi.groupValues[1])
        val imps = Regex("""(?:IMPS|INET-IMPS|MOB-IMPS)-(?:CR|DR)/([^/]+)/""", RegexOption.IGNORE_CASE).find(particulars)
        if (imps != null) return cleanMerchant(imps.groupValues[1])
        return cleanMerchant(particulars.take(60))
    }

    private fun extractReference(particulars: String): String? {
        val upi = Regex("""UPI/(?:DR|CR|REV)/(\d+)""", RegexOption.IGNORE_CASE).find(particulars)
        if (upi != null) return upi.groupValues[1]
        val chq = Regex("""Chq:\s*(\d+)""", RegexOption.IGNORE_CASE).find(particulars)
        if (chq != null) return chq.groupValues[1]
        val impsRef = Regex("""/(\d{10,})(?:/|$)""").find(particulars)
        return impsRef?.groupValues?.get(1)
    }

    private fun cleanMerchant(raw: String): String {
        return raw.replace(Regex("""\*+"""), " ")
            .replace(Regex("""[_/]+"""), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { "Canara Bank Transaction" }
    }

    private fun parseDate(value: String): LocalDate? {
        return runCatching { LocalDate.parse(value, DATE_FORMATTER) }.getOrNull()
    }

    private fun parseAmount(value: String): BigDecimal? {
        val cleaned = value.replace(",", "").trim()
        if (cleaned.isBlank()) return null
        return runCatching { BigDecimal(cleaned) }.getOrNull()
    }

    private fun shouldSkipLine(line: String): Boolean {
        val lower = line.lowercase()
        return lower.startsWith("date ") && lower.contains("particulars") ||
            lower.contains("opening balance") ||
            lower.contains("closing balance") ||
            lower.startsWith("statement for a/c") ||
            lower.startsWith("disclaimer") ||
            lower.startsWith("unless the constituent") ||
            lower.startsWith("beware of phishing") ||
            lower.startsWith("imb users") ||
            lower.startsWith("change in the address") ||
            lower.startsWith("do not share atm") ||
            lower.startsWith("details of ombudsman") ||
            lower.startsWith("are you a merchant") ||
            lower.startsWith("computer output") ||
            lower.startsWith("end of statement") ||
            lower.startsWith("page ") ||
            lower == "particulars" ||
            lower == "deposits withdrawals balance"
    }

    companion object {
        private const val TAG = "PDF_PARSER_DEBUG"
        private val DATE_FORMATTER = DateTimeFormatter.ofPattern("dd-MM-yyyy", Locale.ENGLISH)
        private val DATE_START_REGEX = Regex("""^(\d{2}-\d{2}-\d{4})\b""")
        private val AMOUNT_REGEX = Regex("""(?<!\d)(-?[\d,]+\.\d{2})(?!\d)""")
    }
}
