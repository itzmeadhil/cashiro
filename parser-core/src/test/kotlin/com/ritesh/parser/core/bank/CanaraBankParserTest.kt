package com.ritesh.parser.core.bank

import com.ritesh.parser.core.TransactionType
import com.ritesh.parser.core.test.ExpectedTransaction
import com.ritesh.parser.core.test.ParserTestCase
import com.ritesh.parser.core.test.ParserTestUtils
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class CanaraBankParserTest {

    @Test
    fun `canara parser handles dr cr upi format`() {
        val parser = CanaraBankParser()
        ParserTestUtils.printTestHeader(
            parserName = "Canara Bank",
            bankName = parser.getBankName(),
            currency = parser.getCurrency()
        )

        val cases = listOf(
            ParserTestCase(
                name = "Dr INR UPI debit",
                message = "Dear Customer, Acct XXXX6794 Dr. INR 10.00 on 02/12/26 to SamplePayee; UPI: 670252585672; Bal INR 18,583.84.Not you?SMS BLOCKUPI to 9901771222-CanaraBank",
                sender = "VA-CANBNK-S",
                expected = ExpectedTransaction(
                    amount = BigDecimal("10.00"),
                    currency = "INR",
                    type = TransactionType.EXPENSE,
                    merchant = "SamplePayee",
                    reference = "670252585672",
                    accountLast4 = "6794",
                    balance = BigDecimal("18583.84"),
                    isFromCard = false
                )
            ),
            ParserTestCase(
                name = "Cr INR UPI credit",
                message = "Dear Customer, Acct XXXX6794 Cr. INR 500.00 on 02/12/26 to SampleSender; UPI: 670252585673; Bal INR 19,083.84.Not you?SMS BLOCKUPI to 9901771222-CanaraBank",
                sender = "VA-CANBNK-S",
                expected = ExpectedTransaction(
                    amount = BigDecimal("500.00"),
                    currency = "INR",
                    type = TransactionType.INCOME,
                    merchant = "SampleSender",
                    reference = "670252585673",
                    accountLast4 = "6794",
                    balance = BigDecimal("19083.84"),
                    isFromCard = false
                )
            )
        )

        val handleCases = listOf(
            "VA-CANBNK-S" to true,
            "AX-CANBNK-S" to true,
            "JD-CCANBNK-S" to true,
            "AD-CANBNK-S" to true,
            "VM-CANBKNK-S" to true,
            "JM-CANBNK-S" to true,
            "Canara Bank" to true,
            "CANARA" to true,
            "HDFCBK" to false
        )

        ParserTestUtils.runTestSuite(parser, cases, handleCases, "Canara Dr/Cr format")
    }
}
