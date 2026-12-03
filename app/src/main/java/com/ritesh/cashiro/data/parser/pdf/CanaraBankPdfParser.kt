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

        var previousBalance: BigDecimal? = extractOpeningBalance(text)

        // PDF text usually places part of each row's particulars before its date
        // line and the rest after it, so buffer both sides of every date anchor.
        data class Row(
            val date: LocalDate,
            val preLines: List<String>,
            val dateRest: String,
            var afterLines: List<String> = emptyList()
        )

        val rows = mutableListOf<Row>()
        var current: Row? = null
        var pendingBetween = mutableListOf<String>()
        var pendingPre = mutableListOf<String>()

        for (raw in text.lines()) {
            val trimmed = raw.replace('\u00A0', ' ').trim()
            if (trimmed.isBlank()) continue

            val lower = trimmed.lowercase()
            if (lower.startsWith("closing balance")) break
            if (lower.startsWith("opening balance")) continue
            if (shouldSkipLine(trimmed)) continue

            val dateMatch = DATE_START_REGEX.find(trimmed)
            if (dateMatch != null) {
                val date = parseDate(dateMatch.groupValues[1]) ?: continue
                current?.let { finished ->
                    finished.afterLines = pendingBetween.toList()
                    rows.add(finished)
                    pendingPre = pendingBetween.toMutableList()
                }
                pendingBetween = mutableListOf()
                current = Row(
                    date = date,
                    preLines = pendingPre.toList(),
                    dateRest = trimmed.removePrefix(dateMatch.value).trim()
                )
                pendingPre = mutableListOf()
            } else if (current != null) {
                pendingBetween.add(trimmed)
            } else {
                pendingPre.add(trimmed)
            }
        }
        current?.let { finished ->
            finished.afterLines = pendingBetween.toList()
            rows.add(finished)
        }

        rows.forEachIndexed { index, row ->
            val dateAmounts = parseAmounts(row.dateRest)
            val trailingAmounts = if (dateAmounts.isEmpty()) {
                parseAmounts(row.afterLines.joinToString(" "))
            } else {
                emptyList()
            }
            val amounts = if (dateAmounts.isNotEmpty()) dateAmounts else trailingAmounts
            val currentBalance = amounts.lastOrNull()

            val amount = resolveAmount(amounts, previousBalance, currentBalance)
            if (amount == null || amount == BigDecimal.ZERO) {
                previousBalance = currentBalance ?: previousBalance
                return@forEachIndexed
            }

            val type = if (amount < BigDecimal.ZERO) TransactionType.INCOME else TransactionType.EXPENSE
            val absAmount = amount.abs()

            // The final row on a page can appear date-first with its narrative
            // after the date instead of before it.
            val beforeText = (row.preLines + row.dateRest).joinToString(" ")
            val afterNarrative = row.afterLines.filterNot { AMOUNT_REGEX.containsMatchIn(it) }
            val useAfterNarrative = index == rows.lastIndex &&
                row.dateRest.isBlank() &&
                !STRUCTURED_NARRATIVE_REGEX.containsMatchIn(beforeText) &&
                STRUCTURED_NARRATIVE_REGEX.containsMatchIn(afterNarrative.joinToString(" "))
            val particulars = (
                if (useAfterNarrative) afterNarrative else row.preLines + row.dateRest
            ).joinToString(" ")
                .replace(Regex("\\s+"), " ")
                .trim()

            val time = extractTime(row.afterLines.joinToString(" ")) ?: extractTime(particulars)
            val dateTime = LocalDateTime.of(row.date, time ?: LocalTime.NOON)
            val merchant = extractMerchant(particulars)
            val reference = extractReference(particulars)
            val description = extractDescription(particulars)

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
                    toAccount = if (type == TransactionType.INCOME) accountLast4 else null,
                    description = description
                )
            )

            previousBalance = currentBalance ?: previousBalance
        }

        Log.d(TAG, "Canara PDF parsed ${transactions.size} transactions")
        return transactions
    }

    private fun parseAmounts(text: String): List<BigDecimal> =
        AMOUNT_REGEX.findAll(text).mapNotNull { parseAmount(it.groupValues[1]) }.toList()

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
        val accountNumber = Regex(
            """A/\s*c\s*(?:no\.?|number)?\s*[:\-]?\s*([Xx*]*\d{3,})""",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.get(1)
            ?: Regex(
                """(?:Account\s*(?:No\.?|Number)?)\s*[:\-]?\s*([Xx*]*\d{4,})""",
                RegexOption.IGNORE_CASE
            ).find(text)?.groupValues?.get(1)
        return accountNumber?.filter { it.isDigit() }?.takeLast(4)?.takeIf { it.length == 4 }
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

    // UPI narrative form: UPI/DR/<ref>/<payee>/<bank>/<vpa>/<note>//<txn-id>/...
    // The note (human description) is the segment after the VPA and before "//".
    private fun extractDescription(particulars: String): String? {
        val narrative = particulars.substringBefore("//", "")
        if (narrative.isBlank()) return null
        val segments = narrative.split("/")
        val vpaIndex = segments.indexOfLast { it.contains("@") }
        if (vpaIndex < 0 || vpaIndex >= segments.lastIndex) return null
        val note = segments.subList(vpaIndex + 1, segments.size).joinToString(" ")
        return cleanDescription(note)
    }

    private fun cleanDescription(raw: String): String? {
        return raw.replace(Regex("""\s+"""), " ").trim().ifBlank { null }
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
        private val STRUCTURED_NARRATIVE_REGEX = Regex("""(?:UPI|IMPS)[-/]""", RegexOption.IGNORE_CASE)
    }
}
