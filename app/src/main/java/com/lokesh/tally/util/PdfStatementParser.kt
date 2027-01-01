package com.lokesh.tally.util

import android.content.Context
import com.lokesh.tally.data.AccountKind
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs

// INVARIANT (DO NOT REMOVE):
// 1. 100% Text + Running-Balance Delta Solver: Do NOT depend on hardcoded PDF X/Y pixel coordinates or OCR.
//    Debit vs Credit direction is solved mathematically from running balances and verified against statement summary totals.
// 2. Android ICU Regex Rule: NEVER use lookbehinds `(?<=` or `(?<!`.
// 3. Password-protected PDFs (RC4/AES) are unlocked strictly in memory and passwords are NEVER persisted.
sealed class PdfStatementParseOutcome {
    data object PasswordRequired : PdfStatementParseOutcome()
    data object WrongPassword : PdfStatementParseOutcome()
    data class ParseError(val message: String) : PdfStatementParseOutcome()
    data class Success(val statement: ParsedPdfStatement) : PdfStatementParseOutcome()
}

data class ParsedPdfStatement(
    val institutionName: String,
    val detectedAccountKind: String, // AccountKind.BANK or AccountKind.CREDIT_CARD
    val accountLast4: String,
    val accountHolderName: String = "",
    val ifscCode: String = "",
    val statementStartEpochDay: Long? = null,
    val statementEndEpochDay: Long? = null,
    val openingBalanceMinor: Long? = null,
    val closingBalanceMinor: Long? = null,
    val creditLimitMinor: Long? = null,
    val summaryDebitCount: Int? = null,
    val summaryDebitMinor: Long? = null,
    val summaryCreditCount: Int? = null,
    val summaryCreditMinor: Long? = null,
    val summaryVerified: Boolean = false,
    val rows: List<RawStatementRow>,
)

data class RawStatementRow(
    val rowIndex: Int,
    val epochDay: Long,
    val timeMinutes: Int? = null,
    val rawNarration: String,
    val referenceId: String,
    val amountMinor: Long,
    val isCredit: Boolean,
    val runningBalanceMinor: Long? = null,
    val channel: String = "",
)

/**
 * 100% offline, text- and running-balance-driven PDF bank & credit card statement parser.
 *
 * Design principles:
 * - Zero OCR and zero hardcoded pixel coordinates: extracts digital text lines in visual row order
 *   via PDFBox `PDFTextStripper(sortByPosition = true)`.
 * - Bank debit/credit direction is solved mathematically from running balance deltas
 *   (`prevBal - amt == rowBal` vs `prevBal + amt == rowBal`) whenever running balances exist.
 * - Cross-verifies extracted row counts and debit/credit sums against statement summary footers.
 * - Supports in-memory RC4 & AES password unlocking; passwords are never stored or logged.
 * - Android ICU regex safety: zero lookbehind patterns anywhere in this file.
 */
object PdfStatementParser {

    private val monthMap = mapOf(
        "JAN" to 1, "JANUARY" to 1,
        "FEB" to 2, "FEBRUARY" to 2,
        "MAR" to 3, "MARCH" to 3,
        "APR" to 4, "APRIL" to 4,
        "MAY" to 5,
        "JUN" to 6, "JUNE" to 6,
        "JUL" to 7, "JULY" to 7,
        "AUG" to 8, "AUGUST" to 8,
        "SEP" to 9, "SEPT" to 9, "SEPTEMBER" to 9,
        "OCT" to 10, "OCTOBER" to 10,
        "NOV" to 11, "NOVEMBER" to 11,
        "DEC" to 12, "DECEMBER" to 12,
    )

    private val ifscToBank = mapOf(
        "MAHB" to "Bank of Maharashtra",
        "HDFC" to "HDFC Bank",
        "SBIN" to "SBI",
        "ICIC" to "ICICI Bank",
        "UTIB" to "Axis Bank",
        "KKBK" to "Kotak Bank",
        "BARB" to "Bank of Baroda",
        "CNRB" to "Canara Bank",
        "PUNB" to "PNB",
        "UBIN" to "Union Bank",
        "IDFB" to "IDFC First Bank",
        "INDB" to "IndusInd Bank",
        "FDRL" to "Federal Bank",
        "YESB" to "Yes Bank",
        "IBKL" to "IDBI Bank",
        "IOBA" to "Indian Overseas Bank",
        "IDIB" to "Indian Bank",
        "BKID" to "Bank of India",
        "CBIN" to "Central Bank of India",
        "UCBA" to "UCO Bank",
        "RATN" to "RBL Bank",
        "SCBL" to "Standard Chartered",
        "HSBC" to "HSBC",
        "CITI" to "Citibank",
        "AUBL" to "AU Small Finance Bank",
        "ESFB" to "Equitas Bank",
        "UJVN" to "Ujjivan Bank",
    )

    // ---------- Regex Patterns (Strictly ICU-Safe: ZERO lookbehinds) ----------

    private val ifscRegex = Regex("""\b([A-Z]{4}0[A-Z0-9]{6})\b""")
    private val cardNumberRegex = Regex("""(?i)Card\s*No\.?[\s:]+(?:[0-9X*]{4}[\s-]*){2,3}([0-9]{4})\b""")
    private val bankStmtAccRegex = Regex("""(?i)Statement\s+for\s+Account\s+No\.?\s+([0-9X*]{6,20})\b""")
    private val bankAccNoRegex = Regex("""(?i)Account\s*(?:No|Number)\.?[\s:]+([0-9X*]{6,20})\b""")
    private val holderNameCardRegex = Regex("""(?m)^\s*([A-Z][A-Z .]{2,40}?)\s+Card\s*No\.""")
    private val holderNameLabelRegex = Regex("""(?i)Account\s+Holder\s+Names?\s+(?:Mr\.?|Ms\.?|Mrs\.?|Dr\.?)?\s*([A-Z][A-Za-z .]{2,40}?)(?:\s+GSTIN|\s{2,}|$)""")
    private val holderNamePrefixRegex = Regex(
        """(?m)^\s*(?:MR|MS|MRS|DR|SHRI|SMT)\.?\s+([A-Z][A-Z .]{2,45}?)(?=\s+(?:City|State|Address|Phone|Email|Cust|Account|Branch|OD|Currency|Card)\b|\s{2,}|\s+:|$)"""
    )

    private val dateRangeSlashRegex = Regex("""(?i)from\s*:?\s*(\d{1,2}[/-]\d{1,2}[/-]\d{2,4})\s+to\s*:?\s*(\d{1,2}[/-]\d{1,2}[/-]\d{2,4})""")
    private val billingPeriodRegex = Regex("""(?i)Billing\s+Period\s*:?\s*(\d{1,2}\s+[A-Za-z]{3,9},?\s+\d{2,4})\s*[-–to]+\s*(\d{1,2}\s+[A-Za-z]{3,9},?\s+\d{2,4})""")

    private val moneyAmountRegex = Regex("""^[0-9]{1,3}(?:,[0-9]{2,3})*\.\d{2}$|^\d+\.\d{2}$""")
    private val signedMoneyInlineRegex = Regex("""([+-])?\s*(?:₹|Rs\.?|INR|C)?\s*(\d{1,3}(?:,\d{2,3})*(?:\.\d{2})?|\d+(?:\.\d{2})?)""")

    private val bomOpeningRegex = Regex("""(?i)\bOpening\s+Balance\s+(-?\d{1,3}(?:,\d{2,3})*\.\d{2}|\d+\.\d{2})""")
    private val bomClosingRegex = Regex("""(?i)\bClosing\s+Bal(?:ance)?\s+(-?\d{1,3}(?:,\d{2,3})*\.\d{2}|\d+\.\d{2})""")
    private val bomDrCountRegex = Regex("""(?i)\bTotal\s+Debit\s+Count\s+(\d+)\b""")
    private val bomDrAmtRegex = Regex("""(?i)\bTotal\s+Debit\s+Amount\s+(\d{1,3}(?:,\d{2,3})*\.\d{2}|\d+\.\d{2})""")
    private val bomCrCountRegex = Regex("""(?i)\bTotal\s+Credit\s+Count\s+(\d+)\b""")
    private val bomCrAmtRegex = Regex("""(?i)\bTotal\s+Credit\s+Amount\s+(\d{1,3}(?:,\d{2,3})*\.\d{2}|\d+\.\d{2})""")
    private val tabularSummaryValuesRegex = Regex(
        """^\s*(-?\d[\d,]*\.\d{2})\s+(\d+)\s+(\d+)\s+(\d[\d,]*\.\d{2})\s+(\d[\d,]*\.\d{2})\s+(-?\d[\d,]*\.\d{2})\s*$"""
    )

    private val ccFormula5ColRegex = Regex(
        """(?:₹|Rs\.?|INR|C)\s*([\d,]+\.\d{2})\s+(?:[_\-–]\s+)?(?:₹|Rs\.?|INR|C)\s*([\d,]+\.\d{2})\s*\+\s*(?:₹|Rs\.?|INR|C)\s*([\d,]+\.\d{2})\s*\+\s*(?:₹|Rs\.?|INR|C)\s*([\d,]+\.\d{2})\s*=\s*(?:₹|Rs\.?|INR|C)\s*([\d,]+\.\d{2})"""
    )
    private val ccFormulaRowRegex = Regex(
        """[_\-–]\s*(?:₹|Rs\.?|INR|C)?\s*([\d,]+\.\d{2})\s*\+\s*(?:₹|Rs\.?|INR|C)?\s*([\d,]+\.\d{2})\s*\+\s*(?:₹|Rs\.?|INR|C)?\s*([\d,]+\.\d{2})\s*=\s*(?:₹|Rs\.?|INR|C)?\s*([\d,]+\.\d{2})"""
    )
    private val ccLimitRowRegex = Regex(
        """^\s*(?:₹|Rs\.?|INR|C)\s*([\d,]+(?:\.\d{2})?)\s+(?:₹|Rs\.?|INR|C)\s*([\d,]+(?:\.\d{2})?)\s+(?:₹|Rs\.?|INR|C)\s*([\d,]+(?:\.\d{2})?)"""
    )

    private val ccTxnLineStartRegex = Regex(
        """^\s*(\d{2}[/-]\d{2}[/-]\d{2,4})(?:\s*\|\s*(\d{2}):(\d{2})|\s+(\d{2}):(\d{2}))?\s+(.*)$"""
    )
    private val ccTxnTailAmountRegex = Regex(
        """^(.*?)\s+(?:(\d{1,4})\s+)?(\+\s*)?(?:(₹|Rs\.?|INR|C)\s*)?(\d{1,3}(?:,\d{2,3})*\.\d{2}|\d+\.\d{2})\s*(Cr|CR|Dr|DR)?(?:\s+[l•|])?\s*$"""
    )
    private val ccRefHashRegex = Regex("""(?i)\(\s*Ref#\s*([A-Za-z0-9]+)\s*\)""")
    private val ccEmiPromoPrefixRegex = Regex("""^EMI\s+(?=[A-Z0-9])""")

    private val serialAnchorRegex = Regex("""^\s*(\d{1,4})\s+(\d{2}[/-]\d{2}[/-]\d{2,4})\s+(.*)$""")
    private val dateAnchorRegex = Regex(
        """^\s*(\d{2}[/-]\d{2}[/-]\d{2,4}|\d{1,2}[-/\s][A-Za-z]{3,9}[-/\s]\d{2,4})\s+(.*)$"""
    )
    private val pageFooterRegex = Regex("""(?i)^\s*Page\s+(?:No\.?\s*:?\s*)?\d+(?:\s+of\s+\d+)?\s*$""")
    private val channelNoiseOnlyRegex = Regex(
        """(?i)^\s*(?:\d{3,5}-|CENTRAL|OFF|MUMBAI|SERVICE|BRANCH|NET|BANKING|UPI|ATM|IMPS|NEFT|RTGS|POS|ECS|NACH|ACH|CHQ|CLG|MOBILE)\s*$"""
    )
    private val moneyTokenRegex = Regex("""(?i)(-?\d{1,3}(?:,\d{2,3})*\.\d{2}|-?\d+\.\d{2})\s*(Cr|CR|Dr|DR)?""")
    private val shortDateTokenRegex = Regex("""^(?:\d{2}[/-]\d{2}[/-]\d{2,4}|\d{1,2}[-/\s][A-Za-z]{3,9}[-/\s]\d{2,4})$""")

    private val upiRrnInNarrationRegex = Regex("""(?i)(?:UPI[\s/]+(?:DR|CR)?[\s/]*|IMPS[\s/]+|-)(\d{12})(?:\b|/)""")
    private val any12DigitRefRegex = Regex("""\b(\d{12})\b""")
    private val zeroPadded16DigitRegex = Regex("""^0+(\d{10,14})$""")
    private val allZerosRegex = Regex("""^0+$""")

    private val creditHintRegex = Regex(
        """(?i)\b(?:NEFT\s*CR|IMPS\s*CR|RTGS\s*CR|UPI[\s/]*CR|BY\s+INTT|INTEREST\s+CREDIT|APB\s+CREDIT|PFMS|SALARY|REFUND|REVERSAL|CASHBACK|DIVIDEND|DEPOSIT|CR\b|PAYMENT\s+FROM|PAID\s+VIA)\b"""
    )
    private val debitHintRegex = Regex(
        """(?i)\b(?:UPI[\s/]*DR|IMPS[\s/]*DR|NEFT\s*DR|ATM\s*WDL|WITHDRAWAL|CHARGES?|SMS\s+CHA|FEE|AUTOPAY|MANDATE\s*EXECUTE|BILL\s+PAY|DEBIT)\b"""
    )
    private val multiWhitespaceRegex = Regex("""\s+""")
    private val holderHonorificPrefixRegex = Regex("""^(?:Mr|Ms|Mrs|Dr)\.?\s+""", RegexOption.IGNORE_CASE)
    private val ccPrevDueMoneyRegex = Regex("""(?:₹|Rs\.?|INR|C)\s*([\d,]+\.\d{2})""")
    private val numericSlashDashDateRegex = Regex("""^(\d{1,2})[/-](\d{1,2})[/-](\d{2,4})$""")
    private val namedMonthDateRegex = Regex("""^(\d{1,2})[-\s/]+([A-Za-z]{3,9})[-\s/]+(\d{2,4})$""")

    @Synchronized
    fun ensureInitialized(context: Context) {
        if (!PDFBoxResourceLoader.isReady()) {
            PDFBoxResourceLoader.init(context.applicationContext)
        }
    }

    /**
     * Parses a bank or credit card PDF statement entirely offline in memory.
     * Supports RC4 & AES encrypted PDFs when [password] is supplied.
     */
    fun parsePdfBytes(
        pdfBytes: ByteArray,
        password: String = "",
        spec: CurrencySpec = CurrencySpec.INR,
    ): PdfStatementParseOutcome {
        if (pdfBytes.isEmpty()) {
            return PdfStatementParseOutcome.ParseError("The selected PDF file is empty.")
        }
        return try {
            PDDocument.load(pdfBytes, password).use { doc ->
                val stripper = PDFTextStripper().apply {
                    sortByPosition = true
                }
                val text = stripper.getText(doc)
                if (text.isBlank()) {
                    return PdfStatementParseOutcome.ParseError(
                        "No selectable text found in this PDF. Scanned/image-only statements are not supported offline."
                    )
                }
                parseExtractedStatementText(text, spec)
            }
        } catch (_: InvalidPasswordException) {
            if (password.isEmpty()) {
                PdfStatementParseOutcome.PasswordRequired
            } else {
                PdfStatementParseOutcome.WrongPassword
            }
        } catch (t: Throwable) {
            val msg = t.message.orEmpty()
            if (msg.contains("password", ignoreCase = true) || msg.contains("encrypt", ignoreCase = true)) {
                if (password.isEmpty()) PdfStatementParseOutcome.PasswordRequired
                else PdfStatementParseOutcome.WrongPassword
            } else {
                val rootCause = generateSequence(t) { it.cause }.lastOrNull()
                PdfStatementParseOutcome.ParseError("Could not read PDF: ${msg.ifBlank { t.javaClass.simpleName }} [cause=${rootCause?.javaClass?.simpleName}: ${rootCause?.message}]")
            }
        }
    }

    /**
     * Pure-Kotlin parser operating strictly on extracted statement text lines.
     * Easily unit-testable on JVM with zero Android dependencies.
     */
    fun parseExtractedStatementText(
        fullText: String,
        spec: CurrencySpec = CurrencySpec.INR,
    ): PdfStatementParseOutcome {
        val rawLines = fullText.replace("\r\n", "\n").replace('\r', '\n').lines()
        val nonEmpty = rawLines.map { it.replace('\u00A0', ' ').trim() }.filter { it.isNotEmpty() }
        if (nonEmpty.isEmpty()) {
            return PdfStatementParseOutcome.ParseError("No readable text found in this PDF.")
        }

        val upperText = fullText.uppercase(Locale.ENGLISH)
        val isCreditCard = detectIsCreditCard(upperText)
        val ifsc = extractIfsc(nonEmpty, isCreditCard)
        val institution = detectInstitutionName(upperText, ifsc, isCreditCard)
        val last4 = extractAccountLast4(fullText, isCreditCard)
        val holderName = extractAccountHolderName(fullText, isCreditCard)
        val (stmtStart, stmtEnd) = extractDateRange(fullText)

        if (isCreditCard) {
            val ccSummary = extractCreditCardSummary(nonEmpty, spec)
            val rows = parseCreditCardRows(nonEmpty, spec)
            if (rows.isEmpty()) {
                return PdfStatementParseOutcome.ParseError(
                    "Recognized a credit card statement, but couldn't find any transaction rows."
                )
            }
            val debitsSum = rows.filter { !it.isCredit }.sumOf { it.amountMinor }
            val creditsSum = rows.filter { it.isCredit }.sumOf { it.amountMinor }
            val drOk = ccSummary.debitMinor == null || abs(debitsSum - ccSummary.debitMinor) <= 2L
            val crOk = ccSummary.creditMinor == null || abs(creditsSum - ccSummary.creditMinor) <= 2L
            val verified = (ccSummary.debitMinor != null || ccSummary.creditMinor != null) && drOk && crOk

            return PdfStatementParseOutcome.Success(
                ParsedPdfStatement(
                    institutionName = institution,
                    detectedAccountKind = AccountKind.CREDIT_CARD,
                    accountLast4 = last4,
                    accountHolderName = holderName,
                    ifscCode = "",
                    statementStartEpochDay = stmtStart ?: rows.minOfOrNull { it.epochDay },
                    statementEndEpochDay = stmtEnd ?: rows.maxOfOrNull { it.epochDay },
                    openingBalanceMinor = ccSummary.previousDuesMinor,
                    closingBalanceMinor = ccSummary.totalDueMinor,
                    creditLimitMinor = ccSummary.creditLimitMinor,
                    summaryDebitCount = rows.count { !it.isCredit },
                    summaryDebitMinor = ccSummary.debitMinor,
                    summaryCreditCount = rows.count { it.isCredit },
                    summaryCreditMinor = ccSummary.creditMinor,
                    summaryVerified = verified,
                    rows = rows,
                )
            )
        }

        val bankSummary = extractBankSummary(nonEmpty, spec)
        val rawRows = parseBankRows(nonEmpty, spec)
        if (rawRows.isEmpty()) {
            return PdfStatementParseOutcome.ParseError(
                "Could not find transaction rows in this bank statement PDF."
            )
        }

        val solvedRows = solveBankDirections(rawRows, bankSummary)
        val debitsSum = solvedRows.filter { !it.isCredit }.sumOf { it.amountMinor }
        val creditsSum = solvedRows.filter { it.isCredit }.sumOf { it.amountMinor }
        val debitCount = solvedRows.count { !it.isCredit }
        val creditCount = solvedRows.count { it.isCredit }
        val lastRowBal = solvedRows.lastOrNull()?.runningBalanceMinor

        val checks = buildList {
            bankSummary.debitCount?.let { add(it == debitCount) }
            bankSummary.creditCount?.let { add(it == creditCount) }
            bankSummary.debitMinor?.let { add(abs(debitsSum - it) <= 2L) }
            bankSummary.creditMinor?.let { add(abs(creditsSum - it) <= 2L) }
            if (bankSummary.closingBalanceMinor != null && lastRowBal != null) {
                add(abs(lastRowBal - bankSummary.closingBalanceMinor) <= 2L)
            }
        }
        val verified = checks.isNotEmpty() && checks.all { it }

        return PdfStatementParseOutcome.Success(
            ParsedPdfStatement(
                institutionName = institution,
                detectedAccountKind = AccountKind.BANK,
                accountLast4 = last4,
                accountHolderName = holderName,
                ifscCode = ifsc,
                statementStartEpochDay = stmtStart ?: solvedRows.minOfOrNull { it.epochDay },
                statementEndEpochDay = stmtEnd ?: solvedRows.maxOfOrNull { it.epochDay },
                openingBalanceMinor = bankSummary.openingBalanceMinor,
                closingBalanceMinor = bankSummary.closingBalanceMinor ?: lastRowBal,
                creditLimitMinor = null,
                summaryDebitCount = bankSummary.debitCount ?: debitCount,
                summaryDebitMinor = bankSummary.debitMinor ?: debitsSum,
                summaryCreditCount = bankSummary.creditCount ?: creditCount,
                summaryCreditMinor = bankSummary.creditMinor ?: creditsSum,
                summaryVerified = verified,
                rows = solvedRows,
            )
        )
    }

    // ---------- Metadata Extraction ----------

    private fun detectIsCreditCard(upper: String): Boolean {
        var score = 0
        if (upper.contains("CREDIT CARD STATEMENT")) score += 3
        if (upper.contains("TOTAL CREDIT LIMIT")) score += 2
        if (upper.contains("PREVIOUS STATEMENT DUES")) score += 2
        if (upper.contains("MINIMUM DUE") || upper.contains("MINIMUM AMOUNT DUE")) score += 1
        if (upper.contains("DOMESTIC TRANSACTIONS") || upper.contains("INTERNATIONAL TRANSACTIONS")) score += 2
        if (upper.contains("AVAILABLE CREDIT LIMIT")) score += 1
        if (upper.contains("STATEMENT FOR ACCOUNT NO") || upper.contains("STATEMENT OF ACCOUNT")) score -= 3
        if (upper.contains("WITHDRAWAL AMT") || upper.contains("OPENING BALANCE") && upper.contains("DEPOSIT AMT")) score -= 2
        return score >= 2
    }

    private fun extractIfsc(lines: List<String>, isCreditCard: Boolean): String {
        if (isCreditCard) return ""
        // Prefer explicit IFSC label lines over narration counterparty IFSCs
        val labelLine = lines.firstOrNull {
            it.contains("IFSC", ignoreCase = true)
        }
        if (labelLine != null) {
            ifscRegex.find(labelLine.uppercase(Locale.ENGLISH))?.let { return it.groupValues[1] }
        }
        return ""
    }

    private fun detectInstitutionName(upper: String, ifsc: String, isCreditCard: Boolean): String {
        if (ifsc.length >= 4) {
            ifscToBank[ifsc.take(4)]?.let { return it }
        }
        return when {
            upper.contains("BANK OF MAHARASHTRA") || upper.contains("MAHABANK") -> "Bank of Maharashtra"
            upper.contains("HDFC BANK") -> if (isCreditCard) "HDFC Card" else "HDFC Bank"
            upper.contains("SBI CARD") -> "SBI Card"
            upper.contains("STATE BANK OF INDIA") -> "SBI"
            upper.contains("ICICI BANK") -> if (isCreditCard) "ICICI Card" else "ICICI Bank"
            upper.contains("AXIS BANK") -> if (isCreditCard) "Axis Card" else "Axis Bank"
            upper.contains("KOTAK MAHINDRA") -> if (isCreditCard) "Kotak Card" else "Kotak Bank"
            upper.contains("BANK OF BARODA") || upper.contains("BOBCARD") -> if (isCreditCard) "BOBCARD" else "Bank of Baroda"
            upper.contains("IDFC FIRST") -> "IDFC First Bank"
            upper.contains("INDUSIND") -> "IndusInd Bank"
            upper.contains("FEDERAL BANK") -> "Federal Bank"
            upper.contains("YES BANK") -> "Yes Bank"
            upper.contains("CANARA BANK") -> "Canara Bank"
            upper.contains("PUNJAB NATIONAL") -> "PNB"
            upper.contains("UNION BANK") -> "Union Bank"
            upper.contains("ONECARD") -> "OneCard"
            else -> if (isCreditCard) "Credit Card" else "Bank Account"
        }
    }

    private fun extractAccountLast4(fullText: String, isCreditCard: Boolean): String {
        if (isCreditCard) {
            cardNumberRegex.find(fullText)?.let { return it.groupValues[1] }
        } else {
            bankStmtAccRegex.find(fullText)?.groupValues?.get(1)?.let { token ->
                val digits = token.filter { it.isDigit() }
                if (digits.length >= 4) return digits.takeLast(4)
            }
            for (m in bankAccNoRegex.findAll(fullText)) {
                val digits = m.groupValues[1].filter { it.isDigit() }
                if (digits.length >= 4) return digits.takeLast(4)
            }
        }
        return ""
    }

    private fun extractAccountHolderName(fullText: String, isCreditCard: Boolean): String {
        if (isCreditCard) {
            holderNameCardRegex.find(fullText)?.groupValues?.get(1)?.let {
                return cleanHolderName(it)
            }
        }
        holderNameLabelRegex.find(fullText)?.groupValues?.get(1)?.let {
            return cleanHolderName(it)
        }
        for (m in holderNamePrefixRegex.findAll(fullText)) {
            val cand = cleanHolderName(m.groupValues[1])
            if (cand.length >= 3 && !cand.contains("BANK", ignoreCase = true) && !cand.contains("BRANCH", ignoreCase = true)) {
                return cand
            }
        }
        return ""
    }

    private fun cleanHolderName(raw: String): String {
        return raw.replace(multiWhitespaceRegex, " ")
            .trim()
            .replace(holderHonorificPrefixRegex, "")
            .trim()
    }

    private fun extractDateRange(fullText: String): Pair<Long?, Long?> {
        dateRangeSlashRegex.find(fullText)?.let { m ->
            val s = parseDateToEpochDay(m.groupValues[1])
            val e = parseDateToEpochDay(m.groupValues[2])
            if (s != null && e != null) return s to e
        }
        billingPeriodRegex.find(fullText)?.let { m ->
            val s = parseDateToEpochDay(m.groupValues[1])
            val e = parseDateToEpochDay(m.groupValues[2])
            if (s != null && e != null) return s to e
        }
        return null to null
    }

    // ---------- Summary Extraction ----------

    private data class BankSummaryInfo(
        val openingBalanceMinor: Long? = null,
        val closingBalanceMinor: Long? = null,
        val debitCount: Int? = null,
        val debitMinor: Long? = null,
        val creditCount: Int? = null,
        val creditMinor: Long? = null,
    )

    private fun extractBankSummary(lines: List<String>, spec: CurrencySpec): BankSummaryInfo {
        var opening: Long? = null
        var closing: Long? = null
        var drCount: Int? = null
        var drAmt: Long? = null
        var crCount: Int? = null
        var crAmt: Long? = null

        for (i in lines.indices) {
            val ln = lines[i]
            // Inline key-value summaries (e.g., Bank of Maharashtra)
            if (opening == null) bomOpeningRegex.find(ln)?.let { opening = parseMoneyMinor(it.groupValues[1], spec) }
            if (closing == null) bomClosingRegex.find(ln)?.let { closing = parseMoneyMinor(it.groupValues[1], spec) }
            if (drCount == null) bomDrCountRegex.find(ln)?.let { drCount = it.groupValues[1].toIntOrNull() }
            if (drAmt == null) bomDrAmtRegex.find(ln)?.let { drAmt = parseMoneyMinor(it.groupValues[1], spec) }
            if (crCount == null) bomCrCountRegex.find(ln)?.let { crCount = it.groupValues[1].toIntOrNull() }
            if (crAmt == null) bomCrAmtRegex.find(ln)?.let { crAmt = parseMoneyMinor(it.groupValues[1], spec) }

            // Tabular horizontal summary (e.g., HDFC Bank: header row followed by 6-column values row)
            if (ln.contains("Opening Balance", ignoreCase = true) &&
                ln.contains("Dr Count", ignoreCase = true) &&
                ln.contains("Cr Count", ignoreCase = true)
            ) {
                for (j in (i + 1) until minOf(i + 4, lines.size)) {
                    val m = tabularSummaryValuesRegex.matchEntire(lines[j])
                    if (m != null) {
                        opening = parseMoneyMinor(m.groupValues[1], spec)
                        drCount = m.groupValues[2].toIntOrNull()
                        crCount = m.groupValues[3].toIntOrNull()
                        drAmt = parseMoneyMinor(m.groupValues[4], spec)
                        crAmt = parseMoneyMinor(m.groupValues[5], spec)
                        closing = parseMoneyMinor(m.groupValues[6], spec)
                        break
                    }
                }
            }
        }
        return BankSummaryInfo(opening, closing, drCount, drAmt, crCount, crAmt)
    }

    private data class CreditCardSummaryInfo(
        val previousDuesMinor: Long? = null,
        val creditMinor: Long? = null,
        val debitMinor: Long? = null,
        val totalDueMinor: Long? = null,
        val creditLimitMinor: Long? = null,
    )

    private fun extractCreditCardSummary(lines: List<String>, spec: CurrencySpec): CreditCardSummaryInfo {
        var prevDues: Long? = null
        var credits: Long? = null
        var debits: Long? = null
        var totalDue: Long? = null
        var limit: Long? = null

        for (i in lines.indices) {
            val ln = lines[i]
            if (credits == null && debits == null) {
                val f5 = ccFormula5ColRegex.find(ln)
                if (f5 != null) {
                    prevDues = parseMoneyMinor(f5.groupValues[1], spec)
                    credits = parseMoneyMinor(f5.groupValues[2], spec)
                    debits = parseMoneyMinor(f5.groupValues[3], spec)
                    totalDue = parseMoneyMinor(f5.groupValues[5], spec)
                } else {
                    val fm = ccFormulaRowRegex.find(ln)
                    if (fm != null) {
                        credits = parseMoneyMinor(fm.groupValues[1], spec)
                        debits = parseMoneyMinor(fm.groupValues[2], spec)
                        totalDue = parseMoneyMinor(fm.groupValues[4], spec)
                        for (j in (i - 1) downTo maxOf(0, i - 3)) {
                            val pm = ccPrevDueMoneyRegex.find(lines[j])
                            if (pm != null) {
                                prevDues = parseMoneyMinor(pm.groupValues[1], spec)
                                break
                            }
                        }
                    }
                }
            }
            if (limit == null && ln.contains("TOTAL CREDIT LIMIT", ignoreCase = true)) {
                for (j in (i + 1) until minOf(i + 7, lines.size)) {
                    val lm = ccLimitRowRegex.find(lines[j])
                    if (lm != null) {
                        limit = parseMoneyMinor(lm.groupValues[1], spec)
                        break
                    }
                }
            }
        }
        return CreditCardSummaryInfo(prevDues, credits, debits, totalDue, limit)
    }

    // ---------- Credit Card Transaction Row Parsing ----------

    private fun parseCreditCardRows(rawLines: List<String>, spec: CurrencySpec): List<RawStatementRow> {
        val rows = mutableListOf<RawStatementRow>()
        var inTxnSection = false

        for (rawLine in rawLines) {
            val ln = rawLine.replace('\u00A0', ' ').trim()
            if (ln.isEmpty()) continue
            val upper = ln.uppercase(Locale.ENGLISH)

            if (upper.contains("DOMESTIC TRANSACTIONS") || upper.contains("INTERNATIONAL TRANSACTIONS")) {
                inTxnSection = true
                continue
            }
            if (inTxnSection && (
                    upper.contains("REWARDS PROGRAM POINTS") ||
                        upper.contains("ELIGIBLE FOR EMI") ||
                        upper.contains("CONVERT TO EMI") ||
                        upper.contains("IMPORTANT INFORMATION") ||
                        upper.contains("HOW TO READ GST") ||
                        upper.contains("USEFUL LINKS") ||
                        upper.contains("OFFERS ON YOUR CARD")
                    )
            ) {
                inTxnSection = false
                continue
            }
            if (!inTxnSection) continue
            if (pageFooterRegex.matches(ln) ||
                upper.contains("DATE & TIME") ||
                upper.contains("TRANSACTION DESCRIPTION") ||
                upper.contains("[CKYC ID")
            ) {
                continue
            }

            val m = ccTxnLineStartRegex.matchEntire(ln) ?: continue
            val epochDay = parseDateToEpochDay(m.groupValues[1]) ?: continue
            val hourStr = m.groupValues[2].ifBlank { m.groupValues[4] }
            val minStr = m.groupValues[3].ifBlank { m.groupValues[5] }
            val timeMinutes = if (hourStr.isNotBlank() && minStr.isNotBlank()) {
                val h = hourStr.toIntOrNull()
                val min = minStr.toIntOrNull()
                if (h != null && min != null && h in 0..23 && min in 0..59) h * 60 + min else null
            } else null

            val body = m.groupValues[6].trim()
            val tm = ccTxnTailAmountRegex.matchEntire(body) ?: continue
            var desc = tm.groupValues[1].trim()
            val plusPrefix = tm.groupValues[3].isNotBlank()
            val amtMinor = parseMoneyMinor(tm.groupValues[5], spec) ?: continue
            val crDrSuffix = tm.groupValues[6].uppercase(Locale.ENGLISH)
            val isCredit = plusPrefix || crDrSuffix == "CR"

            // Strip HDFC's standalone "EMI" promo tag on normal retail purchases (e.g. "EMI MYNTRABANGALORE")
            desc = ccEmiPromoPrefixRegex.replace(desc, "").replace(multiWhitespaceRegex, " ").trim()
            if (desc.isBlank() || amtMinor <= 0L) continue

            val refId = ccRefHashRegex.find(desc)?.groupValues?.get(1)
                ?: extractBestReferenceId(desc, "")

            rows.add(
                RawStatementRow(
                    rowIndex = rows.size,
                    epochDay = epochDay,
                    timeMinutes = timeMinutes,
                    rawNarration = desc,
                    referenceId = refId,
                    amountMinor = amtMinor,
                    isCredit = isCredit,
                    runningBalanceMinor = null,
                    channel = "CARD",
                )
            )
        }
        return rows
    }

    // ---------- Bank Statement Transaction Row Parsing ----------

    private data class IntermediateBankRow(
        val epochDay: Long,
        val rawNarration: String,
        val refToken: String,
        val amountMinor: Long,
        val balanceMinor: Long?,
        val explicitIsCredit: Boolean?,
        val channel: String,
    )

    private fun parseBankRows(nonEmpty: List<String>, spec: CurrencySpec): List<IntermediateBankRow> {
        // Detect serial-numbered table (e.g. Bank of Maharashtra: `1 30/09/2026 ... 50.00 283.91 UPI`)
        val serialAnchorHits = nonEmpty.count { ln ->
            val m = serialAnchorRegex.matchEntire(ln)
            m != null && parseDateToEpochDay(m.groupValues[2]) != null && moneyTokenRegex.findAll(m.groupValues[3]).count() >= 2
        }
        if (serialAnchorHits >= 2) {
            return parseSerialNumberedBankRows(nonEmpty, spec)
        }
        return parseDateFirstBankRows(nonEmpty, spec)
    }

    private fun parseSerialNumberedBankRows(lines: List<String>, spec: CurrencySpec): List<IntermediateBankRow> {
        val rows = mutableListOf<IntermediateBankRow>()
        var inTable = true
        var i = 0

        // Find table start header if present
        val headerIdx = lines.indexOfFirst {
            val u = it.uppercase(Locale.ENGLISH)
            u.contains("PARTICULARS") && u.contains("DEBIT") && u.contains("CREDIT")
        }
        if (headerIdx >= 0) i = headerIdx + 1

        while (i < lines.size) {
            val ln = lines[i]
            val upper = ln.uppercase(Locale.ENGLISH)

            if (isBankTableStopLine(upper)) {
                inTable = false
                if (upper.startsWith("B. SUMMARY") || upper.contains("TOTAL TRANSACTION COUNT") || upper.contains("END OF STATEMENT")) {
                    break
                }
                i++
                continue
            }
            if (!inTable) {
                if (upper.contains("PARTICULARS") || pageFooterRegex.matches(ln)) {
                    inTable = true
                }
                i++
                continue
            }

            val m = serialAnchorRegex.matchEntire(ln)
            val epochDay = m?.let { parseDateToEpochDay(it.groupValues[2]) }
            val tail = m?.groupValues?.get(3).orEmpty()
            val parsedTail = if (epochDay != null) parseBankRowTail(tail, spec) else null

            if (epochDay != null && parsedTail != null) {
                var narration = parsedTail.inlineNarration
                // Case 1: Vertically-centered row (narration above & below anchor line)
                if (narration.isBlank()) {
                    val aboveParts = mutableListOf<String>()
                    var back = i - 1
                    while (back > headerIdx.coerceAtLeast(-1) && aboveParts.size < 2) {
                        val prev = lines[back]
                        val prevUpper = prev.uppercase(Locale.ENGLISH)
                        if (isRowBoundaryOrHeader(prev, prevUpper)) break
                        if (!isPureChannelNoise(prev)) {
                            aboveParts.add(0, prev)
                        }
                        back--
                    }
                    val belowParts = mutableListOf<String>()
                    var fwd = i + 1
                    while (fwd < lines.size && belowParts.size < 2) {
                        val next = lines[fwd]
                        val nextUpper = next.uppercase(Locale.ENGLISH)
                        if (isRowBoundaryOrHeader(next, nextUpper)) break
                        if (!isPureChannelNoise(next)) {
                            belowParts.add(next)
                        }
                        fwd++
                    }
                    narration = joinNarrationLines(aboveParts + belowParts)
                    i = fwd
                } else {
                    i++
                }

                val bestRef = extractBestReferenceId(narration, parsedTail.refToken)
                rows.add(
                    IntermediateBankRow(
                        epochDay = epochDay,
                        rawNarration = narration.ifBlank { parsedTail.channel.ifBlank { "Transaction" } },
                        refToken = bestRef,
                        amountMinor = parsedTail.amountMinor,
                        balanceMinor = parsedTail.balanceMinor,
                        explicitIsCredit = parsedTail.explicitIsCredit,
                        channel = parsedTail.channel,
                    )
                )
            } else if (epochDay != null) {
                // Case 2: PDFBox top-down wrapped serial-numbered row:
                // Line A: `13 06/10/2026 UPI <RRN>/ICIC/NAME`
                // Line B: `/NO REMARK <RRN> 735.00 2,482.91 UPI` (possibly with extra wrapped lines)
                val narrParts = mutableListOf<String>()
                if (tail.isNotBlank() && !isPureChannelNoise(tail)) narrParts.add(tail.trim())
                var fwd = i + 1
                var foundTail: ParsedBankTail? = null
                while (fwd < lines.size && fwd <= i + 4) {
                    val next = lines[fwd]
                    val nextUpper = next.uppercase(Locale.ENGLISH)
                    if (isBankTableStopLine(nextUpper) || isHeaderMetadataOrPageLine(next, nextUpper)) break
                    val nextSerial = serialAnchorRegex.matchEntire(next)
                    if (nextSerial != null && parseDateToEpochDay(nextSerial.groupValues[2]) != null) break

                    val candTail = parseBankRowTail(next, spec)
                    if (candTail != null) {
                        if (candTail.inlineNarration.isNotBlank()) narrParts.add(candTail.inlineNarration)
                        foundTail = candTail
                        fwd++
                        break
                    } else if (!isPureChannelNoise(next)) {
                        narrParts.add(next)
                    }
                    fwd++
                }
                if (foundTail != null) {
                    // Skip trailing channel-noise continuation line (e.g. `OFF`, `BRANCH`) right after the amounts line
                    while (fwd < lines.size && isPureChannelNoise(lines[fwd]) && !pageFooterRegex.matches(lines[fwd])) {
                        fwd++
                    }
                    val narration = joinNarrationLines(narrParts)
                    val bestRef = extractBestReferenceId(narration, foundTail.refToken)
                    rows.add(
                        IntermediateBankRow(
                            epochDay = epochDay,
                            rawNarration = narration.ifBlank { foundTail.channel.ifBlank { "Transaction" } },
                            refToken = bestRef,
                            amountMinor = foundTail.amountMinor,
                            balanceMinor = foundTail.balanceMinor,
                            explicitIsCredit = foundTail.explicitIsCredit,
                            channel = foundTail.channel,
                        )
                    )
                    i = fwd
                } else {
                    i++
                }
            } else {
                i++
            }
        }
        return rows
    }

    private fun parseDateFirstBankRows(lines: List<String>, spec: CurrencySpec): List<IntermediateBankRow> {
        val rows = mutableListOf<IntermediateBankRow>()
        val headerIdx = lines.indexOfFirst {
            val u = it.uppercase(Locale.ENGLISH)
            (u.contains("NARRATION") || u.contains("PARTICULARS") || u.contains("DESCRIPTION")) &&
                (u.contains("WITHDRAWAL") || u.contains("DEBIT") || u.contains("BALANCE"))
        }
        var inTable = true
        var i = if (headerIdx >= 0) headerIdx + 1 else 0
        var current: IntermediateBankRow? = null
        val pendingLines = mutableListOf<String>()

        fun flushCurrent() {
            val cur = current ?: return
            val fullNarr = joinNarrationLines(listOf(cur.rawNarration) + pendingLines)
            val bestRef = extractBestReferenceId(fullNarr, cur.refToken)
            rows.add(cur.copy(rawNarration = fullNarr.ifBlank { "Transaction" }, refToken = bestRef))
            current = null
            pendingLines.clear()
        }

        while (i < lines.size) {
            val ln = lines[i]
            val upper = ln.uppercase(Locale.ENGLISH)

            if (isBankTableStopLine(upper)) {
                flushCurrent()
                inTable = false
                if (upper.startsWith("STATEMENT SUMMARY") ||
                    upper.contains("TOTAL TRANSACTION COUNT") ||
                    upper.contains("END OF STATEMENT")
                ) {
                    break
                }
                i++
                continue
            }
            if (!inTable) {
                if ((upper.contains("NARRATION") || upper.contains("PARTICULARS") || upper.contains("DESCRIPTION")) &&
                    (upper.contains("WITHDRAWAL") || upper.contains("DEBIT") || upper.contains("BALANCE"))
                ) {
                    inTable = true
                }
                i++
                continue
            }
            if (isHeaderMetadataOrPageLine(ln, upper)) {
                flushCurrent()
                if (upper.startsWith("PAGE NO")) {
                    // Wait until next table header or skip repeated page header metadata block
                    inTable = false
                }
                i++
                continue
            }

            val m = dateAnchorRegex.matchEntire(ln)
            val epochDay = m?.let { parseDateToEpochDay(it.groupValues[1]) }
            val tail = m?.groupValues?.get(2).orEmpty()
            val parsedTail = if (epochDay != null) parseBankRowTail(tail, spec) else null

            if (epochDay != null && parsedTail != null) {
                flushCurrent()
                current = IntermediateBankRow(
                    epochDay = epochDay,
                    rawNarration = parsedTail.inlineNarration,
                    refToken = parsedTail.refToken,
                    amountMinor = parsedTail.amountMinor,
                    balanceMinor = parsedTail.balanceMinor,
                    explicitIsCredit = parsedTail.explicitIsCredit,
                    channel = parsedTail.channel,
                )
            } else if (current != null && !isPureChannelNoise(ln)) {
                pendingLines.add(ln)
            }
            i++
        }
        flushCurrent()
        return rows
    }

    private data class ParsedBankTail(
        val inlineNarration: String,
        val refToken: String,
        val amountMinor: Long,
        val balanceMinor: Long?,
        val explicitIsCredit: Boolean?,
        val channel: String,
    )

    private fun parseBankRowTail(tail: String, spec: CurrencySpec): ParsedBankTail? {
        val moneyMatches = moneyTokenRegex.findAll(tail).toList()
        if (moneyMatches.size < 2) return null

        // The last money token on the row is the running balance; the preceding non-zero token is the txn amount.
        val balMatch = moneyMatches.last()
        val balMinor = parseMoneyMinor(balMatch.groupValues[1], spec) ?: return null

        // Check channel text right after balance (e.g. BoM: `UPI`, `9999-`, `CENTRAL`)
        val afterBal = tail.substring(balMatch.range.last + 1).trim()
        val channel = if (afterBal.length in 1..20 && !afterBal.contains('.')) afterBal else ""

        val amountCandidates = moneyMatches.dropLast(1)
        val amtMatch = amountCandidates.lastOrNull {
            val v = parseMoneyMinor(it.groupValues[1], spec) ?: 0L
            v > 0L
        } ?: return null
        val amtMinor = parseMoneyMinor(amtMatch.groupValues[1], spec) ?: return null
        if (amtMinor <= 0L) return null

        val crDrTag = amtMatch.groupValues[2].uppercase(Locale.ENGLISH)
        val explicitIsCredit = when (crDrTag) {
            "CR" -> true
            "DR" -> false
            else -> null
        }

        // Everything before the first amount token (debit/credit/amount) holds Narration + optional RefNo + optional ValueDate
        val beforeAmounts = tail.substring(0, amountCandidates.first().range.first).trim()
        val tokens = beforeAmounts.split(multiWhitespaceRegex).filter { it.isNotEmpty() }.toMutableList()

        // Strip trailing Value Date if present (e.g. HDFC `17/12/26`)
        if (tokens.isNotEmpty() && shortDateTokenRegex.matches(tokens.last())) {
            tokens.removeAt(tokens.lastIndex)
        }
        // Extract trailing Ref / Chq token if it looks like an alphanumeric ref/UTR (length >= 6, contains digits)
        var refToken = ""
        if (tokens.isNotEmpty()) {
            val last = tokens.last()
            val looksLikeRef = last.length >= 6 &&
                last.all { it.isLetterOrDigit() } &&
                last.any { it.isDigit() } &&
                !last.equals("PAYMENT", ignoreCase = true)
            if (looksLikeRef) {
                refToken = last
                tokens.removeAt(tokens.lastIndex)
            }
        }
        // Strip leading inline Value Date if a bank repeats it? (kept clean)
        val inlineNarration = tokens.joinToString(" ").trim()
        return ParsedBankTail(
            inlineNarration = inlineNarration,
            refToken = refToken,
            amountMinor = amtMinor,
            balanceMinor = balMinor,
            explicitIsCredit = explicitIsCredit,
            channel = channel,
        )
    }

    // ---------- Running-Balance Mathematical Direction Solver ----------

    private fun solveBankDirections(
        rawRows: List<IntermediateBankRow>,
        summary: BankSummaryInfo,
    ): List<RawStatementRow> {
        val result = MutableList<RawStatementRow?>(rawRows.size) { null }
        var prevBal: Long? = summary.openingBalanceMinor

        for (idx in rawRows.indices) {
            val r = rawRows[idx]
            val curBal = r.balanceMinor
            val solvedCredit = when {
                prevBal != null && curBal != null -> {
                    val ifDebit = abs((prevBal - r.amountMinor) - curBal) <= 2L
                    val ifCredit = abs((prevBal + r.amountMinor) - curBal) <= 2L
                    when {
                        ifDebit && !ifCredit -> false
                        ifCredit && !ifDebit -> true
                        else -> r.explicitIsCredit ?: inferDirectionFromText(r.rawNarration)
                    }
                }
                r.explicitIsCredit != null -> r.explicitIsCredit
                idx == 0 && rawRows.size == 1 && summary.creditCount == 1 && summary.debitCount == 0 -> true
                idx == 0 && rawRows.size == 1 && summary.debitCount == 1 && summary.creditCount == 0 -> false
                else -> inferDirectionFromText(r.rawNarration)
            }
            result[idx] = RawStatementRow(
                rowIndex = idx,
                epochDay = r.epochDay,
                timeMinutes = null,
                rawNarration = r.rawNarration,
                referenceId = r.refToken,
                amountMinor = r.amountMinor,
                isCredit = solvedCredit,
                runningBalanceMinor = curBal,
                channel = r.channel,
            )
            if (curBal != null) prevBal = curBal
        }
        if (summary.openingBalanceMinor == null &&
            rawRows.isNotEmpty() &&
            rawRows[0].explicitIsCredit == null &&
            (summary.debitMinor != null || summary.creditMinor != null)
        ) {
            val r0 = result[0]
            if (r0 != null) {
                val tailRows = result.drop(1).filterNotNull()
                val tailDebits = tailRows.filter { !it.isCredit }.sumOf { it.amountMinor }
                val tailCredits = tailRows.filter { it.isCredit }.sumOf { it.amountMinor }
                fun matchesSummary(asCredit: Boolean): Boolean {
                    val totalDr = tailDebits + if (!asCredit) r0.amountMinor else 0L
                    val totalCr = tailCredits + if (asCredit) r0.amountMinor else 0L
                    return (summary.debitMinor == null || abs(totalDr - summary.debitMinor) <= 2L) &&
                        (summary.creditMinor == null || abs(totalCr - summary.creditMinor) <= 2L)
                }
                val creditFits = matchesSummary(true)
                val debitFits = matchesSummary(false)
                if (creditFits && !debitFits) {
                    result[0] = r0.copy(isCredit = true)
                } else if (debitFits && !creditFits) {
                    result[0] = r0.copy(isCredit = false)
                }
            }
        }
        return result.filterNotNull()
    }

    private fun inferDirectionFromText(narration: String): Boolean {
        if (debitHintRegex.containsMatchIn(narration) && !narration.contains("REFUND", ignoreCase = true) && !narration.contains("REVERSAL", ignoreCase = true)) {
            return false
        }
        if (creditHintRegex.containsMatchIn(narration)) {
            return true
        }
        return false
    }

    // ---------- Helpers ----------

    private fun isBankTableStopLine(upper: String): Boolean {
        return upper.startsWith("STATEMENT SUMMARY") ||
            upper.startsWith("B. SUMMARY") ||
            upper.contains("TOTAL TRANSACTION COUNT") ||
            upper.contains("* END OF STATEMENT") ||
            upper.startsWith("GENERATED ON:") ||
            upper.startsWith("HDFC BANK LIMITED")
    }

    private fun isHeaderMetadataOrPageLine(ln: String, upper: String): Boolean {
        return pageFooterRegex.matches(ln) ||
            upper.startsWith("PAGE NO") ||
            upper.startsWith("CHEQUE") ||
            upper.startsWith("/REFERENCE NO") ||
            upper.startsWith("SR NO") ||
            (upper.contains("PARTICULARS") && upper.contains("DEBIT")) ||
            (upper.contains("NARRATION") && upper.contains("WITHDRAWAL"))
    }

    private fun isRowBoundaryOrHeader(ln: String, upper: String): Boolean {
        if (isBankTableStopLine(upper) || isHeaderMetadataOrPageLine(ln, upper)) return true
        val sm = serialAnchorRegex.matchEntire(ln)
        if (sm != null && parseDateToEpochDay(sm.groupValues[2]) != null && moneyTokenRegex.findAll(sm.groupValues[3]).count() >= 2) {
            return true
        }
        return false
    }

    private fun isPureChannelNoise(ln: String): Boolean {
        return ln.isBlank() || channelNoiseOnlyRegex.matches(ln) || pageFooterRegex.matches(ln)
    }

    private fun joinNarrationLines(parts: List<String>): String {
        val cleanParts = parts.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanParts.isEmpty()) return ""
        val sb = StringBuilder()
        for (p in cleanParts) {
            if (sb.isEmpty()) {
                sb.append(p)
            } else {
                val prev = sb.toString()
                val endsHyphen = prev.endsWith("-")
                val splitIfscWord = prev.endsWith("SBI") && p.startsWith("N0") ||
                    prev.endsWith("HDF") && p.startsWith("C0") ||
                    prev.endsWith("ICI") && p.startsWith("C0") ||
                    prev.endsWith("MAH") && p.startsWith("B0")
                val splitSlash = prev.endsWith("/") || p.startsWith("/")
                if (endsHyphen || splitIfscWord || splitSlash) {
                    sb.append(p)
                } else {
                    sb.append(' ').append(p)
                }
            }
        }
        return sb.toString().replace(multiWhitespaceRegex, " ").trim()
    }

    internal fun extractBestReferenceId(narration: String, refColumnToken: String): String {
        // 1. Prefer explicit 12-digit UPI / IMPS RRN embedded in narration
        upiRrnInNarrationRegex.find(narration)?.let { return it.groupValues[1] }
        any12DigitRefRegex.find(narration)?.let { return it.groupValues[1] }

        // 2. Fall back to Ref / Chq column token (stripping leading zero-padding like HDFC's `0000<12d>`)
        val cleanCol = refColumnToken.trim()
        if (cleanCol.isBlank() || allZerosRegex.matches(cleanCol)) return ""
        zeroPadded16DigitRegex.matchEntire(cleanCol)?.let { return it.groupValues[1] }
        return cleanCol
    }

    internal fun parseMoneyMinor(raw: String, spec: CurrencySpec = CurrencySpec.INR): Long? {
        val clean = raw.replace(",", "").replace("₹", "").replace(" ", "").trim()
        if (clean.isEmpty()) return null
        val isNeg = clean.startsWith("-")
        val num = if (isNeg) clean.drop(1) else clean
        val parsed = MoneyFormat.parseInputToMinor(num, spec) ?: return null
        return if (isNeg) -parsed else parsed
    }

    internal fun parseDateToEpochDay(raw: String): Long? {
        val clean = raw.replace(",", " ").replace(multiWhitespaceRegex, " ").trim()
        // Numeric: DD/MM/YYYY, DD/MM/YY, DD-MM-YYYY, DD-MM-YY
        numericSlashDashDateRegex.matchEntire(clean)?.let { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return null
            val mo = m.groupValues[2].toIntOrNull() ?: return null
            var y = m.groupValues[3].toIntOrNull() ?: return null
            if (y < 100) y += 2000
            return runCatching { LocalDate.of(y, mo, d).toEpochDay() }.getOrNull()
        }
        // Named month: 15 Dec 2026, 15-Dec-2026, 15-Dec-26
        namedMonthDateRegex.matchEntire(clean)?.let { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return null
            val mo = monthMap[m.groupValues[2].uppercase(Locale.ENGLISH)] ?: return null
            var y = m.groupValues[3].toIntOrNull() ?: return null
            if (y < 100) y += 2000
            return runCatching { LocalDate.of(y, mo, d).toEpochDay() }.getOrNull()
        }
        return null
    }
}
