package com.lokesh.tally.util

import com.lokesh.tally.data.Account
import com.lokesh.tally.data.AccountKind
import com.lokesh.tally.data.Category
import com.lokesh.tally.data.EmiLoan
import com.lokesh.tally.data.EntryType
import com.lokesh.tally.data.IncomeStream
import com.lokesh.tally.data.Investment
import com.lokesh.tally.data.LedgerEntry
import com.lokesh.tally.data.PendingSmsItem
import com.lokesh.tally.data.TallyRepository
import com.lokesh.tally.data.TimelineEvent
import java.util.Locale
import kotlin.math.abs

// INVARIANT (DO NOT REMOVE):
// 1. 5-Rule 1-to-1 Deduplicator & Distinct-RRN Shield: Two rows on the same day with the same ₹ amount
//    (e.g. 3x ₹1 UPI Mandate setup debits) that carry DISTINCT non-empty RRNs MUST NEVER be marked duplicate.
//    Credit Card PDF rows (often RRN-less) match 1-to-1 against SMS-confirmed card entries that DO carry an RRN.
// 2. Cross-Account Pairing: `namesMatchSelf` intentionally allows >=3-char prefix matches on the 3rd name token because
//    HDFC truncates UPI counterparty names at 20 chars (`MR FIRST MIDDLE SUR`). `BPPY PYMT` card credits pair 1-to-1
//    against bank debits including truncated `"Amazon Pay/Request"` remarks (`CROSS_ACCOUNT_MATCH`).
enum class StatementDuplicateStatus {
    NONE,
    EXACT_REF_MATCH,
    CROSS_ACCOUNT_MATCH,
    FUZZY_MANUAL_MATCH,
}

data class StatementBalanceCheck(
    val statementEndEpochDay: Long,
    val statementClosingBalanceMinor: Long,
    val projectedBalanceAtStatementEndMinor: Long,
    val differenceMinor: Long,
    val isExactMatch: Boolean,
)

data class StatementRowSplit(
    val personId: Long,
    val amountMinor: Long,
)

data class PreparedStatementRow(
    val rowIndex: Int,
    val rawRow: RawStatementRow,
    val selected: Boolean,
    val detectedType: String,
    val suggestedTitle: String,
    val cleanCounterparty: String,
    val vpaHandle: String = "",
    val referenceId: String,
    val accountId: Long?,
    val targetAccountId: Long? = null,
    val suggestedCategoryId: Long? = null,
    val suggestedStreamId: Long? = null,
    val suggestedInvestmentId: Long? = null,
    val suggestedEmiLoanId: Long? = null,
    val suggestedPersonId: Long? = null,
    val suggestedTimelineId: Long? = null,
    val splits: List<StatementRowSplit> = emptyList(),
    val selfTransferInstitutionHint: String = "",
    val duplicateStatus: StatementDuplicateStatus = StatementDuplicateStatus.NONE,
    val matchedExistingEntryId: Long? = null,
    val matchedExistingTitle: String? = null,
    val matchedExistingEpochDay: Long? = null,
)

data class PreparedStatementImport(
    val statement: ParsedPdfStatement,
    val matchedAccountId: Long?,
    val fromEpochDay: Long?,
    val toEpochDay: Long?,
    val rows: List<PreparedStatementRow>,
    val newCount: Int,
    val duplicateCount: Int,
    val selectedCount: Int,
    val balanceCheck: StatementBalanceCheck?,
)

data class ParsedStatementNarration(
    val counterpartyRaw: String,
    val cleanCounterparty: String,
    val vpaHandle: String = "",
    val bankCode4: String = "",
    val remark: String = "",
    val classificationProbe: String = "",
    val systemTitle: String = "",
    val isSelfKeyword: Boolean = false,
    val isBankCharge: Boolean = false,
    val isInterestCredit: Boolean = false,
    val isDividendCredit: Boolean = false,
    val isSalaryCredit: Boolean = false,
    val isPfmsCredit: Boolean = false,
    val isAtmWithdrawal: Boolean = false,
    val isRefundSignal: Boolean = false,
    val isInvestmentDebitSignal: Boolean = false,
    val isInvestmentCreditSignal: Boolean = false,
    val isLoanEmiSignal: Boolean = false,
    val isCardBillBankSignal: Boolean = false,
    val isCardBillCreditSignal: Boolean = false,
    val isBankRailNeftImpsRtgs: Boolean = false,
)

/**
 * 100% offline, deterministic classification, cross-account pairing, and 5-rule 1-to-1
 * deduplication engine for parsed PDF bank & credit card statements.
 *
 * Strictly zero Android Context dependencies and zero ICU-unsafe lookbehind/named regexes (`(?<`).
 */
object StatementImportEngine {

    private val bankCodeToName = mapOf(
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
        "AIRP" to "Airtel Payments Bank",
        "IPOS" to "India Post Payments Bank",
        "PYTM" to "Paytm Payments Bank",
        "JIOP" to "Jio Payments Bank",
        "SRCB" to "Saraswat Bank",
        "COSB" to "Cosmos Bank",
        "TJSB" to "TJSB Bank",
    )

    private val bankCodeKeywords = mapOf(
        "MAHB" to listOf("maharashtra", "mahabank", "bom"),
        "HDFC" to listOf("hdfc"),
        "SBIN" to listOf("sbi", "state bank"),
        "ICIC" to listOf("icici"),
        "UTIB" to listOf("axis"),
        "KKBK" to listOf("kotak"),
        "BARB" to listOf("baroda", "bob"),
        "CNRB" to listOf("canara"),
        "PUNB" to listOf("pnb", "punjab national"),
        "UBIN" to listOf("union bank", "ubi"),
        "IDFB" to listOf("idfc"),
        "INDB" to listOf("indusind"),
        "FDRL" to listOf("federal"),
        "YESB" to listOf("yes bank"),
        "IBKL" to listOf("idbi"),
        "IOBA" to listOf("iob", "indian overseas"),
        "IDIB" to listOf("indian bank"),
        "BKID" to listOf("bank of india", "boi"),
        "RATN" to listOf("rbl"),
        "SCBL" to listOf("standard chartered", "scbl"),
        "HSBC" to listOf("hsbc"),
        "CITI" to listOf("citi"),
        "AUBL" to listOf("au bank", "au small"),
        "ESFB" to listOf("equitas"),
        "AIRP" to listOf("airtel"),
        "PYTM" to listOf("paytm"),
        "SRCB" to listOf("saraswat"),
        "COSB" to listOf("cosmos"),
        "TJSB" to listOf("tjsb"),
    )

    private val knownSmallCreditRefundBrands = setOf(
        "google", "google cloud", "google play", "amazon", "amazon pay",
        "paytm", "phonepe", "razorpay", "apple", "microsoft",
        "netflix", "spotify", "flipkart", "myntra", "swiggy", "zomato",
        "uber", "ola", "blinkit", "zepto", "bigbasket", "irctc",
    )

    private val nameHonorifics = setOf("mr", "ms", "mrs", "dr", "shri", "smt", "kum", "late", "m/s")

    // ---------- ICU-Safe Regexes (ZERO lookbehinds or named groups) ----------

    private val whitespaceRegex = Regex("""\s+""")
    private val ifscRegex = Regex("""\b([A-Z]{4})0[A-Z0-9]{6}\b""")
    private val rawSmsRrnRegex = Regex("""(?i)\b(?:rrn|utr|ref(?:\s*no\.?)?|upi[:/ ])\s*[:#-]?\s*([0-9]{10,16})\b""")
    private val tailDigits4Regex = Regex("""\b\d{4}\b""")

    // BoM slash UPI: `UPI 632312345678/HDFC/NAME/REMARK` or `UPI/DR/632312345678/NAME/BANK/VPA/REMARK`
    private val slashUpiBomRegex = Regex("""(?i)^UPI\s+\d{10,16}\s*/\s*([A-Z]{4})\s*/\s*([^/]+?)(?:\s*/\s*(.*))?$""")
    private val slashUpiDirRegex = Regex("""(?i)^UPI\s*/\s*(?:DR|CR|P2M|P2A|P2P)\s*/\s*\d{10,16}\s*/\s*([^/]+?)(?:\s*/\s*([A-Z]{4}))?(?:\s*/\s*([^/@]+@[^/\s]+))?(?:\s*/\s*(.*))?$""")
    private val slashUpiSimpleRegex = Regex("""(?i)^UPI\s*/\s*\d{10,16}\s*/\s*([^/]+?)(?:\s*/\s*(.*))?$""")

    // HDFC hyphenated UPI anchored on IFSC+RRN (handles hyphens inside VPAs & wrapped spaces inside domains)
    private val hdfcUpiIfscAnchorRegex = Regex(
        """(?i)^UPI\s*-\s*(.+?)\s*-\s*([A-Z]{4}0[A-Z0-9]{6})\s*-\s*(\d{10,16})(?:\s*-\s*(.*))?$"""
    )
    private val hdfcUpiShortRegex = Regex("""(?i)^UPI\s*-\s*(.+)$""")

    // NEFT / RTGS / IMPS / ACH / NACH
    private val neftCrRegex = Regex("""(?i)^NEFT\s+(?:CR|DR)\s*-\s*([A-Z]{4}0[A-Z0-9]{6})\s*-\s*(.+)$""")
    private val neftSlashRegex = Regex("""(?i)^(?:NEFT|RTGS)\s*[/:\s-]\s*([A-Z0-9]+)\s*[/:\s-]\s*([^/\n]+?)(?:\s*/\s*(.*))?$""")
    private val impsSlashRegex = Regex("""(?i)^(?:MMT\s*/\s*)?IMPS\s*/\s*\d{8,16}\s*/\s*([^/\n]*?)\s*/\s*([^/\n]+?)(?:\s*/\s*([A-Z]{4}))?(?:\s*/\s*(.*))?$""")
    private val impsDashRegex = Regex("""(?i)^IMPS\s*-\s*\d{8,16}\s*-\s*([^-\n]+?)(?:\s*-\s*(.*))?$""")
    private val achNachRegex = Regex("""(?i)^(?:ACH|NACH|ECS)(?:\s+[DC])?\s*[-/]\s*([^-/\n]+?)(?:\s*[-/]\s*(.*))?$""")
    private val upiRetCodeRegex = Regex("""(?i)\bUPI_\d{8}_\d+_(?:RET|REV|CRADJ)\b""")

    // System entries
    private val interestCreditRegex = Regex("""(?i)\b(?:by\s+intt|int\.?\s*pd|credit\s+interest|sb\s+int|int\s+credited|interest\s+(?:paid|credit))\b""")
    private val dividendCreditRegex = Regex("""(?i)\b(?:dividend|ach\s*c.*div|interim\s+div|final\s+div)\b""")
    private val salaryCreditRegex = Regex("""(?i)\b(?:salary|sal\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec|\d{2})|sal$|payroll|stipend)\b""")
    private val salaryTrailingTagRegex = Regex("""(?i)\s+(?:sal|salary|payroll)(?:\s+(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec|\d{2,4}))*.*$""")
    private val smsChargesRegex = Regex("""(?i)\b(?:monthly\s+sms\s+cha(?:rges?)?|sms\s+cha(?:rges?)?|sms\s+alert\s+cha(?:rges?)?)\b""")
    private val bankChargesRegex = Regex("""(?i)\b(?:min(?:imum)?\s+bal(?:ance)?\s+cha|consolidated\s+cha|maintenance\s+cha|debit\s+card\s+(?:annual\s+)?fee|annual\s+fee|folio\s+cha|cheque\s+book\s+cha|service\s+cha|amb\s+non|mab\s+cha|gst\s+on\s+cha|bank\s+charges?)\b""")
    private val pfmsCreditRegex = Regex("""(?i)\b(?:apb\s+credit|pfms|dbt\s+credit|direct\s+benefit)\b""")
    private val atmWithdrawalRegex = Regex("""(?i)\b(?:atw[-/\s]|atm\s*(?:wdl|withdrawal|cash)|nfs\s*/\s*cash\s*wdl|cash\s+withdrawal)\b""")
    private val selfKeywordRegex = Regex("""(?i)\b(?:self\s+transfer|own\s+account|trf\s+to\s+self|trf\s+frm\s+self|self\s+upi|to\s+self|from\s+self)\b""")

    // Classification signals
    private val refundSignalRegex = Regex("""(?i)\b(?:refund(?:ed)?|reversal|reversed|chargeback|cashback|cash\s+back|surcharge\s+waiver|fee\s+waiver|waiver|waived)\b|/ref(?:\b|$)|_ret_|_rev_|_cradj_""")
    private val cardBillBankDebitRegex = Regex("""(?i)(?:\bcredit\s+card\s+bill\b|\bcc\s+bill\b|\bcard\s+bill\b|\bcredit\s+card\s+pay(?:ment|mt)?\b|\bcc\s+pay(?:ment|mt)?\b|\bbilldesk\b[^\n]{0,30}\bcard\b|\bbbps\b[^\n]{0,30}\bcard\b|\bsbicard\b|\bhdfc\s*card\b|\bicici\s*card\b|\baxis\s*card\b|\bbobcard\b|\bkotak\s*card\b|\brbl\s*card\b|\bonecard\b|\bamex\s+bill\b|\bcred\s+club\b|\bdreamplug\b|\bcheq\s+digital\b)""")
    private val cardBillCreditRegex = Regex("""(?i)(?:\bbppy\s+pymt\b|\bbbps\b|\bpayment\s+(?:received|rcvd)\b|\bpymt\s+rcvd\b|\binfinity\s+payment\b|\bcc\s+payment\b|\bcard\s+payment\b|\bneft\s+payment\b|\bimps\s+payment\b|\bupi\s+payment\b|\bautodebit\b|\bauto\s+debit\b|\bcred\s+club\s+pay|\bcheq\s+pay|\bclick\s+to\s+pay|\bautopay\s+pymt\b|\btele\s+banking\s+pymt\b|\bbank\s+pymt\b)""")
    private val cardBillCreditExcludeRegex = Regex("""(?i)\b(?:refund|reversal|reversed|cashback|cash\s+back|waiver|waived|chargeback|amazon|flipkart|myntra|paytm|swiggy|zomato|google|apple|uber|ola|razorpay)\b""")
    private val cardBillPairingChannelRegex = Regex(
        """(?i)\b(?:amazon\s+pay|cred\b|dreamplug|cheq\b|billdesk|bbps|bharat\s+bill|paytm|one97|phonepe|mobikwik|freecharge|razorpay|payu|ccavenue|cashfree|juspay|neft|imps|rtgs|ach|nach|credit\s+card|cc\s+bill|card\s+payment|card\s+bill|sbicard|hdfc\s*card|icici\s*card|axis\s*card|kotak\s*card|bob\s*card|rbl\s*card|indusind\s*card|idfc\s*card|au\s*card|yes\s*card|onecard|amex)\b"""
    )
    private val investmentSignalRegex = Regex("""(?i)\b(?:mutual\s+funds?|mf\s+sip|iccl|indian\s+clearing\s+corp|bse\s*star(?:\s*mf)?|bsestarmf|nsemf|nse\s+mf|nse\s+clearing|cams\b|kfintech|zerodha|groww|nextbillion|kuvera|coin\s+by\s+zerodha|indmoney|upstox|rksv|angel\s+one|paytm\s+money|et\s*money|mf\s*central|ppfas|parag\s+parikh|nippon\s+(?:india\s+)?mf|quant\s+mf|sbi\s+mf|hdfc\s+mf|icici\s+pru|axis\s+mf|kotak\s+mf|uti\s+mf|mirae\s+asset|motilal\s+oswal|dsp\s+mf|tata\s+mf|aditya\s+birla|ppf\s+deposit|nps\s+trust)\b""")
    private val investmentCreditRedeemRegex = Regex("""(?i)\b(?:redemption|redeem|payout|maturity|mf\s+red|mutual\s+fund\s+red|zerodha|groww|iccl|bse\s*star|cams|kfintech)\b""")
    private val loanEmiSignalRegex = Regex("""(?i)\b(?:loan\s+emi|emi\s+debit|emi\s+installment|towards\s+emi|(?:ach|nach|ecs)\s*[dc]?[-/].*(?:loan|fin|finance|housing|home\s+loan|auto\s+loan|bajaj\s+fin|hdfc\s+ltd|icici\s+home|emi))\b""")

    // Generic UPI remarks that should be stripped from user-visible titles
    private val genericRemarkRegex = Regex(
        """(?i)^(?:payment\s+from\s+p.*|paid\s+via\s+.*|no\s+remark.*|upi(?:\s+send(?:\s+money)?)?|upi\s+se.*|request\s+from\s+.*|mandateexecute.*|pay\s+to\s+.*|sent\s+using\s+.*|na|n/a|-+|\.+|\*+)$"""
    )

    // Glued trailing Indian city names seen in Credit Card POS/eCom statement lines (e.g. MYNTRABANGALORE, AMAZONINGURGAON)
    private val gluedCitySuffixes = listOf(
        "navimumbai", "newdelhi", "bangalore", "bengaluru", "hyderabad", "kanchipuram",
        "secunderabad", "ahmedabad", "chandigarh", "coimbatore", "aurangabad",
        "gurgaon", "gurugram", "chennai", "kolkata", "mumbai", "nagpur", "nashik",
        "noida", "thane", "pune", "jaipur", "surat", "indore", "bhopal", "kochi",
        "lucknow", "patna", "vadodara", "mysore", "mysuru", "delhi", "goa", "in",
    )
    private val gluedTrailingCityRegex = Regex(
        """(?i)^([A-Za-z][A-Za-z0-9 &.'_-]{2,}?)(?:${gluedCitySuffixes.joinToString("|")})$"""
    )
    private val truncatedCorpTailRegex = Regex(
        """(?i)\s+(?:india\s*p(?:vt|riv)?|indiap|priv(?:ate|a)?|pvt\.?\s*l(?:td)?|limited|limit|internet\s+priva?|internet|services?|solutions?)\s*$"""
    )
    private val cardBrandPrefixRegex = Regex("""(?i)^(?:UPI|POS|ECOM|E-COM|INT|ACH|CC|BBPS)\s*[-*:/]\s*""")
    private val cardTrailingRefRegex = Regex("""(?i)\s*\(\s*Ref\s*#\s*[A-Z0-9-]+\s*\)""")
    private val cardTrailingCitySpacedRegex = Regex(
        """(?i)\s+(?:navi\s+mumbai|new\s+delhi|bangalore|bengaluru|hyderabad|kanchipuram|gurgaon|gurugram|chennai|kolkata|mumbai|nagpur|nashik|noida|thane|pune|delhi|jaipur|surat|indore)(?:\s+in)?\s*$"""
    )
    private val amazonPrefixArtifactRegex = Regex("""(?i)^amazonin$""")
    private val leadingSlashArtifactRegex = Regex("""^[/\\\-_:.,\s]+""")
    private val trailingSlashArtifactRegex = Regex("""[/\\\-_:.,\s]+$""")
    private val wrappedSlashSpacesRegex = Regex("""\s*/\s*""")
    private val multiTokenSplitRegex = Regex("""[^a-z0-9]+""")

    // ---------- Public Account Auto-Matching ----------

    fun matchAccountForStatement(
        statement: ParsedPdfStatement,
        accounts: List<Account>,
    ): Account? {
        val active = accounts.filter { !it.archived }
        if (active.isEmpty()) return null

        val isCard = statement.detectedAccountKind == AccountKind.CREDIT_CARD
        val kindFiltered = if (isCard) {
            active.filter { it.kind == AccountKind.CREDIT_CARD }
        } else {
            active.filter { AccountKind.isLiquid(it.kind) && it.kind != AccountKind.CASH }
        }
        if (kindFiltered.isEmpty()) return null

        val instKeywords = keywordsForInstitution(statement.institutionName, statement.ifscCode)

        if (statement.accountLast4.length >= 4) {
            val tail4 = statement.accountLast4.takeLast(4)
            val exact = kindFiltered.filter { it.last4Digits == tail4 }
            if (exact.size == 1) return exact.first()
            if (exact.size > 1) {
                if (instKeywords.isNotEmpty()) {
                    exact.firstOrNull { acc ->
                        val n = acc.name.lowercase(Locale.ENGLISH)
                        instKeywords.any { kw -> n.contains(kw) }
                    }?.let { return it }
                }
                return exact.first()
            }
        }

        if (instKeywords.isNotEmpty()) {
            val unlinkedBrandMatches = kindFiltered.filter { acc ->
                val n = acc.name.lowercase(Locale.ENGLISH)
                acc.last4Digits.isBlank() && instKeywords.any { kw -> n.contains(kw) }
            }
            if (unlinkedBrandMatches.size == 1) return unlinkedBrandMatches.first()
        }

        return null
    }

    // ---------- Public Narration Parser ----------

    fun parseNarration(
        rawNarration: String,
        isCredit: Boolean,
        isCreditCardStatement: Boolean,
    ): ParsedStatementNarration {
        val normalized = rawNarration
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace(whitespaceRegex, " ")
            .trim()
        val lower = normalized.lowercase(Locale.ENGLISH)

        var counterpartyRaw = ""
        var vpaHandle = ""
        var bankCode4 = ""
        var remark = ""
        var systemTitle = ""
        var isBankRail = false

        when {
            // Bank system entries first
            interestCreditRegex.containsMatchIn(normalized) && isCredit -> {
                systemTitle = "Bank Interest Credit"
            }
            dividendCreditRegex.containsMatchIn(normalized) && isCredit -> {
                systemTitle = "Dividend Credit"
            }
            smsChargesRegex.containsMatchIn(normalized) && !isCredit -> {
                systemTitle = "Monthly SMS Charges"
            }
            bankChargesRegex.containsMatchIn(normalized) && !isCredit -> {
                systemTitle = "Bank Charges"
            }
            pfmsCreditRegex.containsMatchIn(normalized) && isCredit -> {
                systemTitle = "PFMS Direct Benefit Credit"
            }
            atmWithdrawalRegex.containsMatchIn(normalized) && !isCredit -> {
                systemTitle = "ATM Cash Withdrawal"
            }
            upiRetCodeRegex.containsMatchIn(normalized) && isCredit -> {
                systemTitle = "UPI Reversal / Refund"
            }
        }

        // Parse structured rail narrations (even if systemTitle is set, keep probing remark/bankCode/counterparty)
        if (!isCreditCardStatement) {
            val bomM = slashUpiBomRegex.matchEntire(normalized)
            val dirM = if (bomM == null) slashUpiDirRegex.matchEntire(normalized) else null
            val simpleM = if (bomM == null && dirM == null) slashUpiSimpleRegex.matchEntire(normalized) else null
            val hdfcM = if (bomM == null && dirM == null && simpleM == null) hdfcUpiIfscAnchorRegex.matchEntire(normalized) else null
            val neftCrM = if (bomM == null && dirM == null && simpleM == null && hdfcM == null) neftCrRegex.matchEntire(normalized) else null
            val neftSlashM = if (bomM == null && dirM == null && simpleM == null && hdfcM == null && neftCrM == null) neftSlashRegex.matchEntire(normalized) else null
            val impsSlashM = if (neftSlashM == null && neftCrM == null && bomM == null && dirM == null && simpleM == null && hdfcM == null) impsSlashRegex.matchEntire(normalized) else null
            val impsDashM = if (impsSlashM == null && neftSlashM == null && neftCrM == null && bomM == null && dirM == null && simpleM == null && hdfcM == null) impsDashRegex.matchEntire(normalized) else null
            val achM = if (impsDashM == null && impsSlashM == null && neftSlashM == null && neftCrM == null && bomM == null && dirM == null && simpleM == null && hdfcM == null) achNachRegex.matchEntire(normalized) else null

            when {
                bomM != null -> {
                    bankCode4 = bomM.groupValues[1].uppercase(Locale.ENGLISH)
                    counterpartyRaw = bomM.groupValues[2].trim()
                    remark = bomM.groupValues.getOrNull(3).orEmpty().trim()
                }
                dirM != null -> {
                    counterpartyRaw = dirM.groupValues[1].trim()
                    bankCode4 = dirM.groupValues.getOrNull(2).orEmpty().uppercase(Locale.ENGLISH)
                    vpaHandle = dirM.groupValues.getOrNull(3).orEmpty().trim().lowercase(Locale.ENGLISH)
                    remark = dirM.groupValues.getOrNull(4).orEmpty().trim()
                }
                simpleM != null -> {
                    counterpartyRaw = simpleM.groupValues[1].trim()
                    remark = simpleM.groupValues.getOrNull(2).orEmpty().trim()
                }
                hdfcM != null -> {
                    val partyAndVpa = hdfcM.groupValues[1].trim()
                    bankCode4 = hdfcM.groupValues[2].take(4).uppercase(Locale.ENGLISH)
                    remark = hdfcM.groupValues.getOrNull(4).orEmpty().trim()
                    val atIdx = partyAndVpa.indexOf('@')
                    if (atIdx > 0) {
                        var splitIdx = -1
                        for (idx in 2 until atIdx) {
                            if (partyAndVpa[idx] == '-' && idx + 1 < partyAndVpa.length && partyAndVpa[idx + 1] == '*') {
                                splitIdx = idx
                                break
                            }
                        }
                        if (splitIdx < 0) {
                            splitIdx = partyAndVpa.lastIndexOf('-', atIdx)
                        }
                        if (splitIdx > 0) {
                            counterpartyRaw = partyAndVpa.substring(0, splitIdx).trim()
                            vpaHandle = partyAndVpa.substring(splitIdx + 1).replace(" ", "").lowercase(Locale.ENGLISH)
                        } else {
                            counterpartyRaw = partyAndVpa
                        }
                    } else {
                        counterpartyRaw = partyAndVpa
                    }
                }
                neftCrM != null -> {
                    isBankRail = true
                    bankCode4 = neftCrM.groupValues[1].take(4).uppercase(Locale.ENGLISH)
                    val rest = neftCrM.groupValues[2].trim()
                    counterpartyRaw = if (salaryCreditRegex.containsMatchIn(rest)) {
                        rest.replace(salaryTrailingTagRegex, "").trim().ifBlank { rest }
                    } else {
                        rest.substringBefore('-').trim().ifBlank { rest }
                    }
                    remark = rest
                }
                neftSlashM != null -> {
                    isBankRail = true
                    val code = neftSlashM.groupValues[1].uppercase(Locale.ENGLISH)
                    if (code.length >= 4 && code.take(4) in bankCodeToName) bankCode4 = code.take(4)
                    counterpartyRaw = neftSlashM.groupValues[2].trim()
                    remark = neftSlashM.groupValues.getOrNull(3).orEmpty().trim()
                }
                impsSlashM != null -> {
                    isBankRail = true
                    remark = impsSlashM.groupValues[1].trim()
                    counterpartyRaw = impsSlashM.groupValues[2].trim()
                    bankCode4 = impsSlashM.groupValues.getOrNull(3).orEmpty().uppercase(Locale.ENGLISH)
                }
                impsDashM != null -> {
                    isBankRail = true
                    counterpartyRaw = impsDashM.groupValues[1].trim()
                    remark = impsDashM.groupValues.getOrNull(2).orEmpty().trim()
                }
                achM != null -> {
                    counterpartyRaw = achM.groupValues[1].trim()
                    remark = achM.groupValues.getOrNull(2).orEmpty().trim()
                }
                else -> {
                    val ifscM = ifscRegex.find(normalized.uppercase(Locale.ENGLISH))
                    if (ifscM != null) bankCode4 = ifscM.groupValues[1]
                    val shortUpi = hdfcUpiShortRegex.matchEntire(normalized)
                    counterpartyRaw = shortUpi?.groupValues?.get(1)?.trim() ?: normalized
                    if (lower.startsWith("neft") || lower.startsWith("rtgs") || lower.startsWith("imps")) {
                        isBankRail = true
                    }
                }
            }
        } else {
            // Credit Card statement descriptor cleaning
            val noRef = normalized.replace(cardTrailingRefRegex, "").trim()
            val noPrefix = noRef.replace(cardBrandPrefixRegex, "").trim()
            counterpartyRaw = noPrefix
        }

        val cleanCounterparty = if (systemTitle.isNotEmpty()) {
            ""
        } else {
            cleanStatementMerchant(counterpartyRaw, isCreditCardStatement)
        }

        // Preserve meaningful user remarks (e.g. "Rent", "Prime Recurring") while stripping UPI boilerplate
        val cleanedRemark = remark
            .replace(wrappedSlashSpacesRegex, " ")
            .replace(leadingSlashArtifactRegex, "")
            .replace(trailingSlashArtifactRegex, "")
            .trim()
        val isGenericRem = cleanedRemark.isBlank() || genericRemarkRegex.matches(cleanedRemark)

        val probe = "$normalized $counterpartyRaw $cleanedRemark"
        val isSalary = isCredit && salaryCreditRegex.containsMatchIn(probe)
        val isInterest = isCredit && interestCreditRegex.containsMatchIn(probe)
        val isDividend = isCredit && dividendCreditRegex.containsMatchIn(probe)
        val isBankCharge = !isCredit && (smsChargesRegex.containsMatchIn(probe) || bankChargesRegex.containsMatchIn(probe))
        val isPfms = isCredit && pfmsCreditRegex.containsMatchIn(probe)
        val isAtm = !isCredit && atmWithdrawalRegex.containsMatchIn(probe)
        val isSelfKw = !isCreditCardStatement && selfKeywordRegex.containsMatchIn(probe)
        val isRefund = isCredit && (refundSignalRegex.containsMatchIn(probe) || upiRetCodeRegex.containsMatchIn(normalized))
        val isInvDebit = !isCredit && !isCreditCardStatement && investmentSignalRegex.containsMatchIn(probe)
        val isInvCredit = isCredit && !isCreditCardStatement && !isDividend &&
            investmentSignalRegex.containsMatchIn(probe) &&
            investmentCreditRedeemRegex.containsMatchIn(probe)
        val isLoanEmi = !isCredit && !isCreditCardStatement && loanEmiSignalRegex.containsMatchIn(probe)
        val isCardBillBank = !isCredit && !isCreditCardStatement && cardBillBankDebitRegex.containsMatchIn(probe)
        val isCardBillCredit = isCredit && isCreditCardStatement &&
            cardBillCreditRegex.containsMatchIn(normalized) &&
            !cardBillCreditExcludeRegex.containsMatchIn(normalized)

        return ParsedStatementNarration(
            counterpartyRaw = counterpartyRaw,
            cleanCounterparty = cleanCounterparty,
            vpaHandle = vpaHandle,
            bankCode4 = bankCode4,
            remark = if (isGenericRem) "" else cleanedRemark,
            classificationProbe = probe,
            systemTitle = systemTitle,
            isSelfKeyword = isSelfKw,
            isBankCharge = isBankCharge,
            isInterestCredit = isInterest,
            isDividendCredit = isDividend,
            isSalaryCredit = isSalary,
            isPfmsCredit = isPfms,
            isAtmWithdrawal = isAtm,
            isRefundSignal = isRefund,
            isInvestmentDebitSignal = isInvDebit,
            isInvestmentCreditSignal = isInvCredit,
            isLoanEmiSignal = isLoanEmi,
            isCardBillBankSignal = isCardBillBank,
            isCardBillCreditSignal = isCardBillCredit,
            isBankRailNeftImpsRtgs = isBankRail,
        )
    }

    internal fun cleanStatementMerchant(raw: String, isCreditCardDescriptor: Boolean = false): String {
        if (raw.isBlank()) return ""
        var s = raw
            .replace(wrappedSlashSpacesRegex, " ")
            .replace(cardTrailingRefRegex, "")
            .replace(cardBrandPrefixRegex, "")
            .replace(leadingSlashArtifactRegex, "")
            .replace(trailingSlashArtifactRegex, "")
            .replace(whitespaceRegex, " ")
            .trim()

        if (isCreditCardDescriptor) {
            s = s.replace(cardTrailingCitySpacedRegex, "").trim()
            if (amazonPrefixArtifactRegex.matches(s)) return "Amazon"
            // Strip glued trailing Indian city names (e.g. MYNTRABANGALORE, AMAZONINGURGAON, MAX HYPERMARKET INDIAPKANCHIPURAM)
            val glued = gluedTrailingCityRegex.matchEntire(s)
            if (glued != null) {
                var head = glued.groupValues[1].trim()
                head = head.replace(truncatedCorpTailRegex, "").trim()
                // Handle "AMAZONINGURGAON" -> head "AMAZONIN" -> "AMAZON"
                if (amazonPrefixArtifactRegex.matches(head)) {
                    head = "Amazon"
                }
                if (head.length >= 3 && head.any { it.isLetter() }) {
                    s = head
                }
            } else {
                s = s.replace(truncatedCorpTailRegex, "").trim()
            }
        } else {
            s = s.replace(truncatedCorpTailRegex, "").trim()
        }

        if (s.isBlank()) return ""
        val cleaned = IndianSmsEngine.cleanMerchantName(s)
        if (cleaned.isNotBlank()) return cleaned
        return if (s.any { it.isLetter() }) {
            s.lowercase(Locale.ENGLISH).split(" ").joinToString(" ") { w ->
                w.replaceFirstChar { ch -> ch.titlecase(Locale.ENGLISH) }
            }.take(36)
        } else ""
    }

    // ---------- Public Prepare Pipeline (Classify + Pair + 5-Rule 1-to-1 Dedup + Balance Check) ----------

    fun prepare(
        statement: ParsedPdfStatement,
        accounts: List<Account>,
        categories: List<Category>,
        incomeStreams: List<IncomeStream>,
        investments: List<Investment>,
        emiLoans: List<EmiLoan>,
        existingEntries: List<LedgerEntry>,
        activeTimeline: TimelineEvent? = null,
        userName: String = "",
        defaultLiquidAccountId: Long? = null,
        overrideAccountId: Long? = null,
        fromEpochDay: Long? = null,
        toEpochDay: Long? = null,
    ): PreparedStatementImport {
        val activeAccounts = accounts.filter { !it.archived }
        val activeCategories = categories.filter { !it.archived }
        val activeStreams = incomeStreams.filter { !it.archived }
        val activeInvestments = investments.filter { !it.archived }
        val activeLoans = emiLoans.filter { it.active }
        val accById = activeAccounts.associateBy { it.id }

        val matchedAccount = when {
            overrideAccountId != null -> accById[overrideAccountId]
            else -> matchAccountForStatement(statement, activeAccounts)
        }
        val statementAccId = matchedAccount?.id
        val isCardStatement = (matchedAccount?.kind ?: statement.detectedAccountKind) == AccountKind.CREDIT_CARD
        val statementAccName = matchedAccount?.name ?: statement.institutionName.ifBlank {
            if (isCardStatement) "Credit Card" else "Bank"
        }

        val otherLiquidAccounts = activeAccounts.filter {
            AccountKind.isLiquid(it.kind) && it.kind != AccountKind.CASH && it.id != statementAccId
        }
        val activeCards = activeAccounts.filter { it.kind == AccountKind.CREDIT_CARD }
        val defaultLiquidBank = activeAccounts.firstOrNull {
            it.id == defaultLiquidAccountId && AccountKind.isLiquid(it.kind) && it.kind != AccountKind.CASH
        } ?: activeAccounts.firstOrNull { it.kind == AccountKind.BANK }
            ?: activeAccounts.firstOrNull { AccountKind.isLiquid(it.kind) && it.kind != AccountKind.CASH }

        val pastEntriesNewestFirst = existingEntries.sortedWith(
            compareByDescending<LedgerEntry> { it.epochDay }.thenByDescending { it.id }
        )

        val filteredRawRows = statement.rows.filter { r ->
            (fromEpochDay == null || r.epochDay >= fromEpochDay) &&
                (toEpochDay == null || r.epochDay <= toEpochDay)
        }

        // Pre-parse narrations so refund detection can also inspect same-statement prior debits
        val parsedNarrations = filteredRawRows.map { r ->
            parseNarration(r.rawNarration, r.isCredit, isCardStatement)
        }

        val activeInvIds = activeInvestments.map { it.id }.toSet()
        val activeLoanIds = activeLoans.map { it.id }.toSet()
        val memoryIndex = IndianSmsEngine.buildCounterpartyMemoryIndex(pastEntriesNewestFirst)
        val activeTripExpenses = if (activeTimeline != null) {
            pastEntriesNewestFirst.filter { it.timelineId == activeTimeline.id && it.type == EntryType.EXPENSE }
        } else emptyList()

        // 2-Pass classification: classify all debit / non-credit rows FIRST so credit refund rows
        // can inherit the exact resolved Category of matching debits in the same PDF statement.
        val classifiedArray = arrayOfNulls<PreparedStatementRow>(filteredRawRows.size)
        val sameStatementDebits = mutableListOf<PreparedStatementRow>()

        fun classifyRowAt(idx: Int): PreparedStatementRow {
            val row = filteredRawRows[idx]
            val narr = parsedNarrations[idx]
            val cleanRef = normalizeStmtReference(row.referenceId)
            val probeLower = narr.classificationProbe.lowercase(Locale.ENGLISH)

            var detectedType = if (row.isCredit) EntryType.INCOME else EntryType.EXPENSE
            var entryAccountId: Long? = statementAccId
            var entryTargetAccountId: Long? = null
            var suggestedTitle = ""
            var suggestedCategoryId: Long? = null
            var suggestedStreamId: Long? = null
            var suggestedInvestmentId: Long? = null
            var suggestedEmiLoanId: Long? = null
            var selfTransferHint = ""

            val matchesSelf = !isCardStatement && (
                narr.isSelfKeyword ||
                    namesMatchSelf(narr.counterpartyRaw, statement.accountHolderName, userName)
                )

            // 1. Credit Card Bill Payment (highest priority on both Bank & Card sides)
            if (isCardStatement && row.isCredit && narr.isCardBillCreditSignal) {
                detectedType = EntryType.CARD_BILL_PAYMENT
                entryAccountId = defaultLiquidBank?.id
                entryTargetAccountId = statementAccId
                suggestedTitle = "$statementAccName Bill Payment"
            } else if (!isCardStatement && !row.isCredit && narr.isCardBillBankSignal) {
                detectedType = EntryType.CARD_BILL_PAYMENT
                entryAccountId = statementAccId
                val matchedCard = matchCardForBillPayment(narr.classificationProbe, activeCards)
                entryTargetAccountId = matchedCard?.id
                suggestedTitle = matchedCard?.let { "${it.name} Bill Payment" } ?: "Credit Card Bill Payment"
            }
            // 2. Self-Transfer between owned liquid accounts (handles BOTH Debit and Credit statement legs!)
            else if (matchesSelf) {
                val otherBankName = bankCodeToName[narr.bankCode4].orEmpty()
                val matchedOther = matchOtherLiquidAccountForSelfTransfer(
                    bankCode4 = narr.bankCode4,
                    narration = narr.classificationProbe,
                    otherLiquidAccounts = otherLiquidAccounts,
                )
                if (matchedOther != null) {
                    detectedType = EntryType.ACCOUNT_TRANSFER
                    if (!row.isCredit) {
                        entryAccountId = statementAccId
                        entryTargetAccountId = matchedOther.id
                        suggestedTitle = "$statementAccName → ${matchedOther.name}"
                    } else {
                        entryAccountId = matchedOther.id
                        entryTargetAccountId = statementAccId
                        suggestedTitle = "${matchedOther.name} → $statementAccName"
                    }
                } else {
                    selfTransferHint = otherBankName.ifBlank { "Own Bank Account" }
                }
            }

            // If not already classified as CARD_BILL_PAYMENT or ACCOUNT_TRANSFER:
            if (detectedType != EntryType.CARD_BILL_PAYMENT && detectedType != EntryType.ACCOUNT_TRANSFER) {
                if (!row.isCredit) {
                    // Check historical debit recall via VPA handle or non-retail counterparty
                    val isKnownRetail = narr.cleanCounterparty.isNotBlank() &&
                        IndianSmsEngine.matchesKnownRetailMerchant(narr.cleanCounterparty)
                    val recalledPast = recallPastDebitForStatement(
                        vpaHandle = narr.vpaHandle,
                        cleanCounterparty = narr.cleanCounterparty,
                        isKnownRetail = isKnownRetail,
                        isCardStatement = isCardStatement,
                        pastEntries = pastEntriesNewestFirst,
                        categories = activeCategories,
                        activeInvIds = activeInvIds,
                        activeLoanIds = activeLoanIds,
                    )

                    when {
                        // 3a. SIP / Investments Debit
                        narr.isInvestmentDebitSignal || recalledPast?.type == EntryType.INVEST_BUY -> {
                            detectedType = EntryType.INVEST_BUY
                            suggestedInvestmentId = recalledPast?.investmentId?.takeIf { it in activeInvIds }
                                ?: activeInvestments.firstOrNull { inv ->
                                    narr.classificationProbe.contains(inv.name, ignoreCase = true) ||
                                        (narr.cleanCounterparty.isNotBlank() && inv.name.contains(narr.cleanCounterparty, ignoreCase = true))
                                }?.id
                                ?: activeInvestments.firstOrNull()?.id
                            suggestedTitle = recalledPast?.title?.takeIf { it.isNotBlank() }
                                ?: narr.cleanCounterparty.ifBlank { "Mutual Fund SIP" }
                        }
                        // 4. Loan EMI Debit (only when an active loan exists)
                        (narr.isLoanEmiSignal || recalledPast?.type == EntryType.LOAN_EMI_PAYMENT) && activeLoans.isNotEmpty() -> {
                            val loan = activeLoans.firstOrNull { it.id == recalledPast?.emiLoanId }
                                ?: activeLoans.firstOrNull { it.monthlyInstallmentMinor == row.amountMinor }
                                ?: activeLoans.firstOrNull { ln -> narr.classificationProbe.contains(ln.title, ignoreCase = true) }
                                ?: activeLoans.first()
                            detectedType = EntryType.LOAN_EMI_PAYMENT
                            suggestedEmiLoanId = loan.id
                            suggestedTitle = recalledPast?.title?.takeIf { it.isNotBlank() }
                                ?: narr.cleanCounterparty.takeIf { it.isNotBlank() }?.let { "$it EMI" }
                                ?: "${loan.title} EMI"
                        }
                        // 6. Regular Expense
                        else -> {
                            detectedType = EntryType.EXPENSE
                            suggestedTitle = when {
                                narr.systemTitle.isNotEmpty() -> narr.systemTitle
                                recalledPast?.type == EntryType.EXPENSE && !isKnownRetail && recalledPast.title.isNotBlank() -> recalledPast.title
                                narr.cleanCounterparty.isNotBlank() -> narr.cleanCounterparty
                                isCardStatement -> "Card Spend"
                                else -> "Bank / UPI Payment"
                            }
                            suggestedCategoryId = when {
                                narr.isBankCharge ->
                                    activeCategories.firstOrNull {
                                        val n = it.name.lowercase(Locale.ENGLISH)
                                        n.contains("bill") || n.contains("utilit") || n.contains("rent")
                                    }?.id ?: activeCategories.firstOrNull()?.id
                                recalledPast?.type == EntryType.EXPENSE && recalledPast.categoryId != null ->
                                    recalledPast.categoryId
                                else ->
                                    IndianSmsEngine.suggestCategoryId(
                                        merchant = narr.cleanCounterparty,
                                        title = suggestedTitle,
                                        rawBody = narr.classificationProbe,
                                        categories = activeCategories,
                                        pastEntries = pastEntriesNewestFirst,
                                        memoryIndex = memoryIndex,
                                    )
                            }
                        }
                    }
                } else {
                    // CREDIT rows
                    if (!isCardStatement && narr.isInvestmentCreditSignal && activeInvestments.isNotEmpty()) {
                        // 3b. Investment Redemption
                        detectedType = EntryType.INVEST_SELL
                        suggestedInvestmentId = activeInvestments.firstOrNull { inv ->
                            narr.classificationProbe.contains(inv.name, ignoreCase = true)
                        }?.id ?: activeInvestments.first().id
                        suggestedTitle = narr.cleanCounterparty.takeIf { it.isNotBlank() }?.let { "Redemption · $it" }
                            ?: "Investment Withdrawal"
                    } else {
                        detectedType = EntryType.INCOME
                        val isSmallKnownBrandReversal = row.amountMinor <= 10_00L && isKnownRefundBrand(narr.cleanCounterparty)
                        val priorMatch = findMatchingPriorDebitForRefund(
                            creditRow = row,
                            vpaHandle = narr.vpaHandle,
                            cleanCounterparty = narr.cleanCounterparty,
                            sameStatementDebits = sameStatementDebits,
                            pastEntries = pastEntriesNewestFirst,
                            isCardStatement = isCardStatement,
                        )
                        val isRefundMode = isCardStatement ||
                            narr.isRefundSignal ||
                            isSmallKnownBrandReversal ||
                            priorMatch.hasPriorDebitMatch

                        if (isRefundMode) {
                            // 5a. Refund / Cashback / Card Adjustment (excluded from Earned Income!)
                            suggestedStreamId = null
                            suggestedTitle = when {
                                narr.systemTitle.isNotEmpty() -> narr.systemTitle
                                probeLower.contains("cashback") || probeLower.contains("cash back") ->
                                    if (narr.cleanCounterparty.isNotBlank()) "Cashback · ${narr.cleanCounterparty}"
                                    else if (isCardStatement) "Card Cashback" else "Cashback"
                                probeLower.contains("surcharge") && probeLower.contains("waiv") -> "Fuel Surcharge Waiver"
                                narr.cleanCounterparty.isNotBlank() -> "Refund · ${narr.cleanCounterparty}"
                                isCardStatement -> "Card Refund / Reversal"
                                else -> "UPI Reversal / Refund"
                            }
                            suggestedCategoryId = resolveStatementRefundCategoryId(
                                narr = narr,
                                suggestedTitle = suggestedTitle,
                                priorMatch = priorMatch,
                                activeCategories = activeCategories,
                                pastEntries = pastEntriesNewestFirst,
                                memoryIndex = memoryIndex,
                            )
                        } else {
                            // 5b. Earned Income
                            suggestedCategoryId = null
                            suggestedTitle = when {
                                narr.isSalaryCredit ->
                                    narr.cleanCounterparty.takeIf { it.isNotBlank() }?.let { "Salary · $it" } ?: "Salary Credit"
                                narr.isDividendCredit ->
                                    narr.cleanCounterparty.takeIf { it.isNotBlank() }?.let { "Dividend · $it" } ?: "Dividend Credit"
                                narr.isInterestCredit -> "Bank Interest Credit"
                                narr.isPfmsCredit -> "PFMS Direct Benefit Credit"
                                narr.systemTitle.isNotEmpty() -> narr.systemTitle
                                narr.cleanCounterparty.isNotBlank() -> "From ${narr.cleanCounterparty}"
                                else -> "Bank Credit"
                            }
                            suggestedStreamId = suggestStatementIncomeStreamId(
                                narr = narr,
                                amountMinor = row.amountMinor,
                                streams = activeStreams,
                                pastEntries = pastEntriesNewestFirst,
                            )
                        }
                    }
                }
            }

            // Suggest active Trip / Timeline when date window matches
            val isRefundIncome = detectedType == EntryType.INCOME && suggestedStreamId == null
            val suggestedTimelineId = if (activeTimeline != null) {
                when {
                    detectedType == EntryType.EXPENSE &&
                        TimelineCalculator.isEpochDayInActiveWindow(activeTimeline, row.epochDay) -> activeTimeline.id
                    isRefundIncome -> {
                        if (TimelineCalculator.doesRefundMatchTripPayment(
                                refundAmountMinor = row.amountMinor,
                                refundTitle = suggestedTitle,
                                refundMerchant = narr.cleanCounterparty,
                                refundRawSms = narr.classificationProbe,
                                refundAccountId = statementAccId,
                                tripExpenses = activeTripExpenses,
                            )
                        ) activeTimeline.id else null
                    }
                    else -> null
                }
            } else null

            return PreparedStatementRow(
                rowIndex = row.rowIndex,
                rawRow = row,
                selected = true,
                detectedType = detectedType,
                suggestedTitle = suggestedTitle,
                cleanCounterparty = narr.cleanCounterparty,
                vpaHandle = narr.vpaHandle,
                referenceId = cleanRef,
                accountId = entryAccountId,
                targetAccountId = entryTargetAccountId,
                suggestedCategoryId = suggestedCategoryId,
                suggestedStreamId = suggestedStreamId,
                suggestedInvestmentId = suggestedInvestmentId,
                suggestedEmiLoanId = suggestedEmiLoanId,
                suggestedTimelineId = suggestedTimelineId,
                selfTransferInstitutionHint = selfTransferHint,
            )
        }

        // Pass 1: Debits
        for (idx in filteredRawRows.indices) {
            if (!filteredRawRows[idx].isCredit) {
                val prepared = classifyRowAt(idx)
                classifiedArray[idx] = prepared
                if (prepared.detectedType == EntryType.EXPENSE) {
                    sameStatementDebits.add(prepared)
                }
            }
        }
        // Pass 2: Credits (can now match prior same-statement debits and inherit their exact category!)
        for (idx in filteredRawRows.indices) {
            if (filteredRawRows[idx].isCredit) {
                classifiedArray[idx] = classifyRowAt(idx)
            }
        }
        val classifiedRows = classifiedArray.filterNotNull()

        // Run 5-Rule 1-to-1 Deduplication Engine
        val dedupedRows = applyFiveRuleDeduplication(
            rows = classifiedRows,
            existingEntries = existingEntries,
            statementAccountId = statementAccId,
            isCardStatement = isCardStatement,
            activeCards = activeCards,
        )

        val balanceCheck = if (matchedAccount != null) {
            computeBalanceCheck(
                statement = statement,
                targetAccount = matchedAccount,
                rows = dedupedRows,
                existingEntries = existingEntries,
            )
        } else null

        val newCount = dedupedRows.count { it.duplicateStatus == StatementDuplicateStatus.NONE }
        val dupCount = dedupedRows.size - newCount
        val selectedCount = dedupedRows.count { it.selected }

        return PreparedStatementImport(
            statement = statement,
            matchedAccountId = statementAccId,
            fromEpochDay = fromEpochDay,
            toEpochDay = toEpochDay,
            rows = dedupedRows,
            newCount = newCount,
            duplicateCount = dupCount,
            selectedCount = selectedCount,
            balanceCheck = balanceCheck,
        )
    }

    // ---------- 5-Rule 1-to-1 Deduplication Engine ----------

    private data class DedupCandidate(
        val listIdx: Int,
        val entry: LedgerEntry,
        val status: StatementDuplicateStatus,
        val priority: Int,
        val tieBreakScore: Long,
    )

    private fun applyFiveRuleDeduplication(
        rows: List<PreparedStatementRow>,
        existingEntries: List<LedgerEntry>,
        statementAccountId: Long?,
        isCardStatement: Boolean,
        activeCards: List<Account>,
    ): List<PreparedStatementRow> {
        if (rows.isEmpty() || existingEntries.isEmpty()) return rows

        val minRowDay = rows.minOf { it.rawRow.epochDay } - 5L
        val maxRowDay = rows.maxOf { it.rawRow.epochDay } + 5L
        val windowedEntries = existingEntries.filter { it.epochDay in minRowDay..maxRowDay }
        if (windowedEntries.isEmpty()) return rows

        val entriesByAmount = windowedEntries.groupBy { it.amountMinor }
        val entryRefsMap = windowedEntries.associate { e ->
            e.id to extractAllNormalizedRefs(e)
        }
        val entryPrimaryRefMap = windowedEntries.associate { e ->
            e.id to TallyRepository.normalizeReferenceForPairing(e.referenceId)
        }
        val entryLegsMap = windowedEntries.associate { e ->
            e.id to TallyRepository.entryDirectionLegs(e.type, e.accountId, e.targetAccountId)
        }

        val candidates = mutableListOf<DedupCandidate>()

        for (i in rows.indices) {
            val row = rows[i]
            val rAmt = row.rawRow.amountMinor
            val rCredit = row.rawRow.isCredit
            val rDay = row.rawRow.epochDay
            val rNormRef = TallyRepository.normalizeReferenceForPairing(row.referenceId)
            val amtCandidates = entriesByAmount[rAmt] ?: continue

            for (e in amtCandidates) {
                val dayDiff = abs(rDay - e.epochDay)
                if (dayDiff > 5L) continue

                val eLegs = entryLegsMap[e.id].orEmpty()
                val eRefs = entryRefsMap[e.id].orEmpty()
                val ePrimaryRef = entryPrimaryRefMap[e.id].orEmpty()

                val matchesAccountAndDirection = if (statementAccountId != null) {
                    eLegs.any { (ec, eAcc) -> ec == rCredit && eAcc == statementAccountId }
                } else {
                    eLegs.any { (ec, _) -> ec == rCredit }
                }

                // Rule 3 — Tier 1: Exact Normalized RRN / UTR Match (±5 days)
                if (rNormRef.length >= 6 && rNormRef in eRefs && matchesAccountAndDirection) {
                    candidates.add(
                        DedupCandidate(
                            listIdx = i,
                            entry = e,
                            status = StatementDuplicateStatus.EXACT_REF_MATCH,
                            priority = 1,
                            tieBreakScore = dayDiff * 10_000L + timePenalty(row.rawRow.timeMinutes, e.timeMinutes),
                        )
                    )
                    continue
                }

                // Rule 4 — Tier 1b: Cross-Account Card Bill / Self-Transfer Match (±3d card bill, ±2d transfer)
                val isCrossRailCardBill =
                    dayDiff <= 3L && when {
                        row.detectedType == EntryType.CARD_BILL_PAYMENT && e.type == EntryType.CARD_BILL_PAYMENT ->
                            matchesAccountAndDirection || (isCardStatement && statementAccountId == null && activeCards.size <= 1 && rCredit)
                        isCardStatement && rCredit && row.detectedType == EntryType.CARD_BILL_PAYMENT && e.type == EntryType.EXPENSE -> {
                            e.accountId != statementAccountId &&
                                cardBillPairingChannelRegex.containsMatchIn("${e.title} ${e.merchantOrPerson} ${e.searchableText}") &&
                                TallyRepository.isPlausibleCardBillBankDebit(e.type, e.title, e.searchableText)
                        }
                        !isCardStatement && !rCredit && row.detectedType == EntryType.EXPENSE && e.type == EntryType.CARD_BILL_PAYMENT -> {
                            (statementAccountId == null || e.accountId == statementAccountId) &&
                                cardBillPairingChannelRegex.containsMatchIn("${row.cleanCounterparty} ${row.rawRow.rawNarration}") &&
                                TallyRepository.isPlausibleCardBillBankDebit(row.detectedType, row.cleanCounterparty, row.rawRow.rawNarration)
                        }
                        else -> false
                    }
                val isCrossAccountSelfTransfer =
                    row.detectedType == EntryType.ACCOUNT_TRANSFER &&
                        e.type == EntryType.ACCOUNT_TRANSFER &&
                        dayDiff <= 2L &&
                        matchesAccountAndDirection &&
                        !(rNormRef.length >= 6 && ePrimaryRef.length >= 6 && rNormRef != ePrimaryRef)

                if (isCrossRailCardBill || isCrossAccountSelfTransfer) {
                    candidates.add(
                        DedupCandidate(
                            listIdx = i,
                            entry = e,
                            status = StatementDuplicateStatus.CROSS_ACCOUNT_MATCH,
                            priority = 2,
                            tieBreakScore = dayDiff * 10_000L + timePenalty(row.rawRow.timeMinutes, e.timeMinutes),
                        )
                    )
                    continue
                }

                // Rule 5 — Tier 2: Fuzzy Match (±1d bank, ±2d credit card settlement lag)
                // Strictly enforces Distinct-RRN Shield: if BOTH sides have non-blank RRNs and they differ, NEVER fuzzy-match!
                val maxFuzzyDays = if (isCardStatement) 2L else 1L
                val bothHaveDifferentRefs =
                    rNormRef.length >= 6 && ePrimaryRef.length >= 6 && rNormRef != ePrimaryRef
                if (statementAccountId != null && matchesAccountAndDirection && dayDiff <= maxFuzzyDays && !bothHaveDifferentRefs) {
                    val simBonus = computeSimilarityBonus(row, e)
                    val score = dayDiff * 10_000L + timePenalty(row.rawRow.timeMinutes, e.timeMinutes) - simBonus
                    candidates.add(
                        DedupCandidate(
                            listIdx = i,
                            entry = e,
                            status = StatementDuplicateStatus.FUZZY_MANUAL_MATCH,
                            priority = if (dayDiff == 0L) 3 else 4,
                            tieBreakScore = score,
                        )
                    )
                }
            }
        }

        // Rule 1 — 1-to-1 Consumption in strict priority order
        val sortedCandidates = candidates.sortedWith(
            compareBy<DedupCandidate> { it.priority }
                .thenBy { it.tieBreakScore }
                .thenBy { it.listIdx }
                .thenBy { it.entry.id }
        )

        val consumedRowIndices = mutableSetOf<Int>()
        val consumedEntryIds = mutableSetOf<Long>()
        val mutableRows = rows.toMutableList()

        for (c in sortedCandidates) {
            if (c.listIdx in consumedRowIndices || c.entry.id in consumedEntryIds) continue
            consumedRowIndices.add(c.listIdx)
            consumedEntryIds.add(c.entry.id)
            mutableRows[c.listIdx] = mutableRows[c.listIdx].copy(
                selected = false,
                duplicateStatus = c.status,
                matchedExistingEntryId = c.entry.id,
                matchedExistingTitle = c.entry.title,
                matchedExistingEpochDay = c.entry.epochDay,
            )
        }
        return mutableRows
    }

    // ---------- Dynamic Closing Balance Verification ----------

    fun computeBalanceCheck(
        statement: ParsedPdfStatement,
        targetAccount: Account,
        rows: List<PreparedStatementRow>,
        existingEntries: List<LedgerEntry>,
    ): StatementBalanceCheck? {
        val closing = statement.closingBalanceMinor ?: return null
        val endDay = statement.statementEndEpochDay ?: rows.maxOfOrNull { it.rawRow.epochDay } ?: return null
        val isLiquid = AccountKind.isLiquid(targetAccount.kind)

        var projected = targetAccount.openingBalanceMinor
        for (e in existingEntries) {
            if (e.epochDay > endDay) continue
            val legs = TallyRepository.entryDirectionLegs(e.type, e.accountId, e.targetAccountId)
            for ((isCreditLeg, accId) in legs) {
                if (accId != targetAccount.id) continue
                projected += signedAccountDelta(isLiquid, isCreditLeg, e.baseAmountMinor)
            }
        }
        for (r in rows) {
            if (!r.selected || r.rawRow.epochDay > endDay) continue
            val rowAccount = r.accountId ?: targetAccount.id
            val legs = TallyRepository.entryDirectionLegs(r.detectedType, rowAccount, r.targetAccountId)
            for ((isCreditLeg, accId) in legs) {
                if (accId != targetAccount.id) continue
                projected += signedAccountDelta(isLiquid, isCreditLeg, r.rawRow.amountMinor)
            }
        }
        val diff = projected - closing
        return StatementBalanceCheck(
            statementEndEpochDay = endDay,
            statementClosingBalanceMinor = closing,
            projectedBalanceAtStatementEndMinor = projected,
            differenceMinor = diff,
            isExactMatch = diff == 0L,
        )
    }

    /**
     * Re-evaluates duplicate status on a resumed saved statement draft against current ledger entries
     * while preserving ALL user edits (title, type, category, stream, trip, investment, loan, person, account).
     * Automatically unselects any row that newly became a duplicate since the draft was saved.
     */
    fun refreshDraftDuplicates(
        draftRows: List<PreparedStatementRow>,
        statementAccountId: Long?,
        isCardStatement: Boolean,
        activeCards: List<Account>,
        existingEntries: List<LedgerEntry>,
    ): List<PreparedStatementRow> {
        if (draftRows.isEmpty()) return emptyList()
        val cleared = draftRows.map { r ->
            r.copy(
                duplicateStatus = StatementDuplicateStatus.NONE,
                matchedExistingEntryId = null,
                matchedExistingTitle = null,
                matchedExistingEpochDay = null,
            )
        }
        val fresh = applyFiveRuleDeduplication(
            rows = cleared,
            existingEntries = existingEntries,
            statementAccountId = statementAccountId,
            isCardStatement = isCardStatement,
            activeCards = activeCards,
        )
        return draftRows.mapIndexed { idx, original ->
            val checked = fresh[idx]
            val newlyDup = original.duplicateStatus == StatementDuplicateStatus.NONE &&
                checked.duplicateStatus != StatementDuplicateStatus.NONE
            original.copy(
                selected = if (newlyDup) false else original.selected,
                duplicateStatus = checked.duplicateStatus,
                matchedExistingEntryId = checked.matchedExistingEntryId,
                matchedExistingTitle = checked.matchedExistingTitle,
                matchedExistingEpochDay = checked.matchedExistingEpochDay,
            )
        }
    }

    /**
     * Computes exact signed balance deltas per account that committing [selectedRows] would apply
     * under Tally's deterministic `reconcileAllBalancesInternal()` math.
     * For liquid accounts: positive = cash increases.
     * For credit cards: positive = owed debt increases (negative = reduces bill / adds credit surplus).
     */
    fun computeSelectedAccountDeltas(
        statementAccountId: Long,
        selectedRows: List<PreparedStatementRow>,
        accountsById: Map<Long, Account>,
    ): Map<Long, Long> {
        val deltas = LinkedHashMap<Long, Long>()
        for (r in selectedRows) {
            if (!r.selected || r.rawRow.amountMinor <= 0L) continue
            val rowAccount = r.accountId ?: statementAccountId
            val legs = TallyRepository.entryDirectionLegs(r.detectedType, rowAccount, r.targetAccountId)
            for ((isCreditLeg, accId) in legs) {
                val acc = accountsById[accId] ?: continue
                val signed = signedAccountDelta(AccountKind.isLiquid(acc.kind), isCreditLeg, r.rawRow.amountMinor)
                val next = (deltas[acc.id] ?: 0L) + signed
                if (next == 0L) deltas.remove(acc.id) else deltas[acc.id] = next
            }
        }
        return deltas
    }

    /**
     * Smart auto-default for the Statement Review "Balance Effect" selector:
     * - Returns `false` (`Update balance`) when importing selected rows matches the statement closing balance,
     *   or when adding catch-up rows newer than the user's last balance adjustment.
     * - Returns `true` (`Keep current balance`) when the statement is a historical backfill on/before the
     *   user's explicit Vaults balance adjustment day or strictly before the account's earliest logged entry.
     */
    fun shouldDefaultKeepCurrentBalance(
        statement: ParsedPdfStatement,
        targetAccount: Account?,
        rows: List<PreparedStatementRow>,
        existingEntries: List<LedgerEntry>,
        balanceCheck: StatementBalanceCheck?,
        lastBalanceAdjustedEpochDay: Long?,
        todayEpochDay: Long = Dates.todayEpochDay(),
        isNewlyCreatedInStatement: Boolean = false,
    ): Boolean {
        if (targetAccount == null) return false
        if (isNewlyCreatedInStatement) return false
        if (balanceCheck?.isExactMatch == true) return false
        val selectedRows = rows.filter { it.selected }
        if (selectedRows.isEmpty()) return false

        val selectedMaxDay = selectedRows.maxOf { it.rawRow.epochDay }
        if (lastBalanceAdjustedEpochDay != null && selectedMaxDay <= lastBalanceAdjustedEpochDay) {
            return true
        }
        val accountEntries = existingEntries.filter {
            it.accountId == targetAccount.id || it.targetAccountId == targetAccount.id
        }
        val earliestEntryDay = accountEntries.minOfOrNull { it.epochDay }
        if (earliestEntryDay != null && selectedMaxDay < earliestEntryDay) {
            return true
        }
        if (accountEntries.isEmpty() && targetAccount.openingBalanceMinor != 0L && selectedMaxDay < todayEpochDay) {
            return true
        }
        return false
    }

    private fun signedAccountDelta(isLiquid: Boolean, isCredit: Boolean, amountMinor: Long): Long {
        return if (isLiquid) {
            if (isCredit) amountMinor else -amountMinor
        } else {
            if (isCredit) -amountMinor else amountMinor
        }
    }

    // ---------- Pending SMS Auto-Sync Matcher (After Committing Statement Entries) ----------

    /**
     * 1-to-1 matcher returning IDs of `PENDING` [PendingSmsItem]s that match newly committed
     * statement [LedgerEntry] rows so the SMS Review queue stays clean without double-logging.
     */
    fun matchPendingSmsToCommittedStatementEntries(
        pendingItems: List<PendingSmsItem>,
        committedEntries: List<LedgerEntry>,
        baseCurrencyCode: String = "INR",
    ): List<Long> {
        if (pendingItems.isEmpty() || committedEntries.isEmpty()) return emptyList()

        data class SyncCandidate(
            val pendingId: Long,
            val entryId: Long,
            val priority: Int,
            val dayDiff: Long,
        )

        val candidates = mutableListOf<SyncCandidate>()
        for (item in pendingItems) {
            if (item.requiresManualCurrencyConversion(baseCurrencyCode)) continue
            val pNormRef = TallyRepository.normalizeReferenceForPairing(item.referenceId)
            val pLegs = TallyRepository.entryDirectionLegs(item.detectedType, item.matchedAccountId, item.matchedTargetAccountId)

            for (e in committedEntries) {
                if (e.amountMinor != item.amountMinor) continue
                val dayDiff = abs(e.epochDay - item.epochDay)
                if (dayDiff > 3L) continue

                val eNormRef = TallyRepository.normalizeReferenceForPairing(e.referenceId)
                val eLegs = TallyRepository.entryDirectionLegs(e.type, e.accountId, e.targetAccountId)
                val legOk = pLegs.any { (pc, pAcc) ->
                    eLegs.any { (ec, eAcc) -> pc == ec && (pAcc == null || eAcc == null || pAcc == eAcc) }
                }
                if (!legOk) continue

                val refMatch = pNormRef.length >= 6 && eNormRef.length >= 6 && pNormRef == eNormRef
                val bothHaveDiffRefs = pNormRef.length >= 6 && eNormRef.length >= 6 && pNormRef != eNormRef
                val crossRailCardBill = item.detectedType == EntryType.CARD_BILL_PAYMENT && e.type == EntryType.CARD_BILL_PAYMENT

                if (!refMatch && !crossRailCardBill && (bothHaveDiffRefs || dayDiff > 1L)) continue

                val exactType = item.detectedType == e.type
                val priority = when {
                    refMatch && exactType -> 1
                    refMatch -> 2
                    crossRailCardBill -> 3
                    exactType -> 4
                    else -> 5
                }
                candidates.add(SyncCandidate(item.id, e.id, priority, dayDiff))
            }
        }

        val consumedPendingIds = mutableSetOf<Long>()
        val consumedEntryIds = mutableSetOf<Long>()
        for (c in candidates.sortedWith(compareBy<SyncCandidate> { it.priority }.thenBy { it.dayDiff }.thenBy { it.pendingId }.thenBy { it.entryId })) {
            if (c.pendingId in consumedPendingIds || c.entryId in consumedEntryIds) continue
            consumedPendingIds.add(c.pendingId)
            consumedEntryIds.add(c.entryId)
        }
        return pendingItems.map { it.id }.filter { it in consumedPendingIds }
    }

    // ---------- Internal Helpers ----------

    private fun extractAllNormalizedRefs(entry: LedgerEntry): Set<String> {
        val refs = mutableSetOf<String>()
        val primary = TallyRepository.normalizeReferenceForPairing(entry.referenceId)
        if (primary.length >= 6) refs.add(primary)
        if (entry.rawSms.isNotBlank()) {
            for (m in rawSmsRrnRegex.findAll(entry.rawSms)) {
                val n = TallyRepository.normalizeReferenceForPairing(m.groupValues[1])
                if (n.length >= 6) refs.add(n)
            }
        }
        return refs
    }

    private fun normalizeStmtReference(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.all { it == '0' }) return ""
        return trimmed.uppercase(Locale.ENGLISH)
    }

    private fun timePenalty(t1: Int?, t2: Int?): Long {
        if (t1 == null || t2 == null) return 720L
        return abs(t1 - t2).toLong().coerceAtMost(1440L)
    }

    private fun computeSimilarityBonus(row: PreparedStatementRow, entry: LedgerEntry): Long {
        val rowTokens = tokenize("${row.suggestedTitle} ${row.cleanCounterparty}")
        val entryTokens = tokenize("${entry.title} ${entry.merchantOrPerson} ${entry.searchableText}")
        if (rowTokens.isEmpty() || entryTokens.isEmpty()) return 0L
        val overlap = rowTokens.count { it in entryTokens }
        return (overlap.toLong() * 500L).coerceAtMost(2000L)
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase(Locale.ENGLISH)
            .split(multiTokenSplitRegex)
            .filter { it.length >= 3 }
            .toSet()

    internal fun namesMatchSelf(counterpartyRaw: String, accountHolderName: String, userName: String): Boolean {
        val partyTokens = cleanNameTokens(counterpartyRaw)
        if (partyTokens.isEmpty()) return false
        val holderTokens = cleanNameTokens(accountHolderName)
        val userProfileTokens = cleanNameTokens(userName)
        val hasMultiTokenHolder = holderTokens.size >= 2
        val candidateTokenLists = buildList {
            if (holderTokens.isNotEmpty()) add(holderTokens)
            // Never fall back to a 1-token profile userName when the statement holder name already has 2+ tokens.
            if (userProfileTokens.isNotEmpty() && (!hasMultiTokenHolder || userProfileTokens.size >= 2)) {
                add(userProfileTokens)
            }
        }
        val partyFirst = partyTokens.first()
        for (userTokens in candidateTokenLists) {
            val userFirst = userTokens.first()
            if (userTokens.size == 1 && partyTokens.size == 1) {
                if (holderTokens.isEmpty() && userFirst.length >= 4 && partyFirst == userFirst) {
                    return true
                }
                continue
            }
            // Require 2+ tokens on both sides so a 1-token userName never matches "LOKESH MEDICALS" or "LOKESH SHARMA".
            if (userTokens.size < 2 || partyTokens.size < 2) continue
            if (userFirst.length >= 4 && partyFirst == userFirst) {
                val userLast = userTokens.last()
                val partyLast = partyTokens.last()
                if (partyLast == userLast ||
                    (partyLast.length >= 2 && userLast.startsWith(partyLast)) ||
                    (userLast.length >= 2 && partyLast.startsWith(userLast)) ||
                    (partyLast.startsWith(userLast.take(1)) && userTokens.any { it == partyLast })
                ) {
                    return true
                }
                if (partyTokens.containsAll(userTokens) || userTokens.containsAll(partyTokens)) return true
            }
            if (partyTokens.first() == userTokens.first() && partyTokens.last() == userTokens.last()) {
                return true
            }
        }
        return false
    }

    private fun cleanNameTokens(raw: String): List<String> =
        raw.lowercase(Locale.ENGLISH)
            .split(multiTokenSplitRegex)
            .filter { it.isNotBlank() && it !in nameHonorifics }

    private fun matchOtherLiquidAccountForSelfTransfer(
        bankCode4: String,
        narration: String,
        otherLiquidAccounts: List<Account>,
    ): Account? {
        if (otherLiquidAccounts.isEmpty()) return null
        val codeKeywords = bankCodeKeywords[bankCode4].orEmpty()

        // 1. Last 4 digits present in narration
        for (m in tailDigits4Regex.findAll(narration)) {
            val d4 = m.value
            otherLiquidAccounts.firstOrNull { it.last4Digits == d4 }?.let { return it }
        }
        // 2. Counterparty bank code matches an owned liquid account name
        if (codeKeywords.isNotEmpty()) {
            val brandMatches = otherLiquidAccounts.filter { acc ->
                val n = acc.name.lowercase(Locale.ENGLISH)
                codeKeywords.any { kw -> n.contains(kw) }
            }
            if (brandMatches.size == 1) return brandMatches.first()
            if (brandMatches.size > 1) return brandMatches.first()
            // Don't falsely pair HDFC narration to an ICICI account just because it's the only other bank!
            return null
        }
        // 3. Sole other liquid account when narration had no conflicting bank code
        if (otherLiquidAccounts.size == 1) return otherLiquidAccounts.first()
        return null
    }

    private fun matchCardForBillPayment(probe: String, activeCards: List<Account>): Account? {
        if (activeCards.isEmpty()) return null
        for (m in tailDigits4Regex.findAll(probe)) {
            val d4 = m.value
            activeCards.firstOrNull { it.last4Digits == d4 }?.let { return it }
        }
        val lower = probe.lowercase(Locale.ENGLISH)
        val brandMatched = activeCards.filter { card ->
            val words = tokenize(card.name).filter { it !in setOf("card", "credit", "bank", "rupay", "visa", "mastercard") }
            words.any { lower.contains(it) }
        }
        if (brandMatched.size == 1) return brandMatched.first()
        if (activeCards.size == 1) return activeCards.first()
        return null
    }

    private data class RecalledStatementDebit(
        val type: String,
        val title: String,
        val categoryId: Long? = null,
        val investmentId: Long? = null,
        val emiLoanId: Long? = null,
    )

    private fun recallPastDebitForStatement(
        vpaHandle: String,
        cleanCounterparty: String,
        isKnownRetail: Boolean,
        isCardStatement: Boolean,
        pastEntries: List<LedgerEntry>,
        categories: List<Category>,
        activeInvIds: Set<Long>,
        activeLoanIds: Set<Long>,
    ): RecalledStatementDebit? {
        if (pastEntries.isEmpty()) return null
        val targetVpa = vpaHandle.trim().lowercase(Locale.ENGLISH)
        val targetName = cleanCounterparty.trim().lowercase(Locale.ENGLISH)
        if (targetVpa.isEmpty() && targetName.length < 3) return null

        val match = pastEntries.firstOrNull { e ->
            val isDebitType = e.type == EntryType.EXPENSE ||
                e.type == EntryType.INVEST_BUY ||
                e.type == EntryType.LOAN_EMI_PAYMENT
            if (!isDebitType) return@firstOrNull false
            if (e.type == EntryType.INVEST_BUY && (isKnownRetail || isCardStatement || e.investmentId == null || e.investmentId !in activeInvIds)) {
                return@firstOrNull false
            }
            if (e.type == EntryType.LOAN_EMI_PAYMENT && (isKnownRetail || e.emiLoanId == null || e.emiLoanId !in activeLoanIds)) {
                return@firstOrNull false
            }
            val vpaHit = targetVpa.isNotEmpty() && (
                e.searchableText.contains(targetVpa, ignoreCase = true) ||
                    e.rawSms.contains(targetVpa, ignoreCase = true)
                )
            val nameHit = !vpaHit && targetName.length >= 3 && (
                e.title.equals(targetName, ignoreCase = true) ||
                    e.merchantOrPerson.equals(targetName, ignoreCase = true) ||
                    (e.searchableText.contains(targetName, ignoreCase = true) && !isKnownRetail)
                )
            vpaHit || nameHit
        } ?: return null

        return RecalledStatementDebit(
            type = match.type,
            title = if (isKnownRetail) "" else match.title.trim(),
            categoryId = match.categoryId?.takeIf { cid -> categories.any { it.id == cid } },
            investmentId = match.investmentId?.takeIf { it in activeInvIds },
            emiLoanId = match.emiLoanId?.takeIf { it in activeLoanIds },
        )
    }

    private fun isKnownRefundBrand(cleanCounterparty: String): Boolean {
        val lower = cleanCounterparty.trim().lowercase(Locale.ENGLISH)
        if (lower.isEmpty()) return false
        return lower in knownSmallCreditRefundBrands ||
            knownSmallCreditRefundBrands.any { brand -> lower.startsWith("$brand ") || lower == brand }
    }

    private data class PriorRefundDebitMatch(
        val sameStatementDebit: PreparedStatementRow? = null,
        val pastExpenseEntry: LedgerEntry? = null,
    ) {
        val hasPriorDebitMatch: Boolean
            get() = sameStatementDebit != null || pastExpenseEntry != null
    }

    private fun findMatchingPriorDebitForRefund(
        creditRow: RawStatementRow,
        vpaHandle: String,
        cleanCounterparty: String,
        sameStatementDebits: List<PreparedStatementRow>,
        pastEntries: List<LedgerEntry>,
        isCardStatement: Boolean,
    ): PriorRefundDebitMatch {
        val vpaLower = vpaHandle.trim().lowercase(Locale.ENGLISH)
        val partyLower = cleanCounterparty.trim().lowercase(Locale.ENGLISH)
        val hasVpa = vpaLower.length >= 4
        val hasParty = partyLower.length >= 3
        if (!hasVpa && !hasParty) return PriorRefundDebitMatch()

        val isRetailOrRefundBrand = hasParty && (
            IndianSmsEngine.matchesKnownRetailMerchant(partyLower) || isKnownRefundBrand(partyLower)
            )
        val allowGeneralPartyMatch = !isCardStatement && hasParty && partyLower.length >= 4

        // Priority 1: Matching debit inside the SAME PDF statement (0..30 days earlier, refund <= debit)
        val stmtHit = sameStatementDebits.firstOrNull { d ->
            val delta = creditRow.epochDay - d.rawRow.epochDay
            if (delta !in 0L..30L || creditRow.amountMinor > d.rawRow.amountMinor) return@firstOrNull false
            val vpaHit = hasVpa && d.vpaHandle.equals(vpaLower, ignoreCase = true)
            val partyHit = hasParty && d.cleanCounterparty.equals(partyLower, ignoreCase = true)
            val brandHit = isRetailOrRefundBrand && d.cleanCounterparty.contains(partyLower, ignoreCase = true)
            vpaHit || partyHit || brandHit
        }

        // Priority 2: Matching EXPENSE already in Tally (0..30 days earlier, refund <= debit)
        // Inspects both `rawSms` AND `searchableText` so previously PDF-imported expenses (rawSms == "") match!
        val pastHit = pastEntries.firstOrNull { e ->
            if (e.type != EntryType.EXPENSE) return@firstOrNull false
            val delta = creditRow.epochDay - e.epochDay
            if (delta !in 0L..30L || creditRow.amountMinor > e.amountMinor) return@firstOrNull false
            val vpaHit = hasVpa && (
                e.rawSms.contains(vpaLower, ignoreCase = true) ||
                    e.searchableText.contains(vpaLower, ignoreCase = true)
                )
            val partyHit = (isRetailOrRefundBrand || allowGeneralPartyMatch) && (
                e.title.equals(partyLower, ignoreCase = true) ||
                    e.title.contains(partyLower, ignoreCase = true) ||
                    e.merchantOrPerson.equals(partyLower, ignoreCase = true) ||
                    e.searchableText.contains(partyLower, ignoreCase = true)
                )
            vpaHit || partyHit
        }

        return PriorRefundDebitMatch(
            sameStatementDebit = stmtHit,
            pastExpenseEntry = pastHit,
        )
    }

    private fun resolveStatementRefundCategoryId(
        narr: ParsedStatementNarration,
        suggestedTitle: String,
        priorMatch: PriorRefundDebitMatch,
        activeCategories: List<Category>,
        pastEntries: List<LedgerEntry>,
        memoryIndex: IndianSmsEngine.CounterpartyMemoryIndex? = null,
    ): Long? {
        if (activeCategories.isEmpty()) return null
        val activeIds = activeCategories.map { it.id }.toSet()

        // 1. Matching debit in the SAME PDF statement (guaranteed identical Category!)
        priorMatch.sameStatementDebit?.suggestedCategoryId?.takeIf { it in activeIds }?.let { return it }

        // 2. Matching recent (0..30d) EXPENSE in Tally (including previously PDF-imported entries!)
        priorMatch.pastExpenseEntry?.categoryId?.takeIf { it in activeIds }?.let { return it }

        // 3. Historical (>30d) VPA or counterparty lookup across past EXPENSE or Refund INCOME entries
        val vpaLower = narr.vpaHandle.trim().lowercase(Locale.ENGLISH)
        val partyLower = narr.cleanCounterparty.trim().lowercase(Locale.ENGLISH)
        if (vpaLower.length >= 4) {
            val byVpa = pastEntries.firstOrNull { e ->
                e.categoryId != null && e.categoryId in activeIds &&
                    (e.type == EntryType.EXPENSE || (e.type == EntryType.INCOME && e.incomeStreamId == null)) &&
                    (e.rawSms.contains(vpaLower, ignoreCase = true) || e.searchableText.contains(vpaLower, ignoreCase = true))
            }
            if (byVpa?.categoryId != null) return byVpa.categoryId
        }
        if (partyLower.length >= 3) {
            val byParty = pastEntries.firstOrNull { e ->
                e.categoryId != null && e.categoryId in activeIds &&
                    (e.type == EntryType.EXPENSE || (e.type == EntryType.INCOME && e.incomeStreamId == null)) &&
                    (e.title.equals(partyLower, ignoreCase = true) ||
                        e.merchantOrPerson.equals(partyLower, ignoreCase = true) ||
                        e.searchableText.contains(partyLower, ignoreCase = true))
            }
            if (byParty?.categoryId != null) return byParty.categoryId
        }

        // 4. Dictionary / generic refund fallback (covers refunds whose original expense is NOT in Tally)
        return IndianSmsEngine.suggestRefundCategoryId(
            merchant = narr.cleanCounterparty,
            title = suggestedTitle,
            rawBody = narr.classificationProbe,
            categories = activeCategories,
            pastEntries = pastEntries,
            memoryIndex = memoryIndex,
        )
    }

    private fun suggestStatementIncomeStreamId(
        narr: ParsedStatementNarration,
        amountMinor: Long,
        streams: List<IncomeStream>,
        pastEntries: List<LedgerEntry>,
    ): Long? {
        if (streams.isEmpty()) return null
        val lower = narr.classificationProbe.lowercase(Locale.ENGLISH)
        if (narr.isSalaryCredit) {
            streams.firstOrNull { it.name.contains("salary", ignoreCase = true) }?.let { return it.id }
        }
        if (narr.isInterestCredit || narr.isDividendCredit) {
            streams.firstOrNull {
                it.name.contains("dividend", ignoreCase = true) ||
                    it.name.contains("interest", ignoreCase = true) ||
                    it.name.contains("passive", ignoreCase = true) ||
                    it.name.contains("invest", ignoreCase = true)
            }?.let { return it.id }
        }
        // Historical credit stream recall
        val targetVpa = narr.vpaHandle.trim().lowercase(Locale.ENGLISH)
        val targetName = narr.cleanCounterparty.trim().lowercase(Locale.ENGLISH)
        if (targetVpa.isNotEmpty() || targetName.length >= 3) {
            val pastInc = pastEntries.firstOrNull { e ->
                e.type == EntryType.INCOME &&
                    e.incomeStreamId != null &&
                    e.categoryId == null &&
                    !IndianSmsEngine.isRefundLikeTitle(e.title) &&
                    (
                        (targetVpa.isNotEmpty() && (e.searchableText.contains(targetVpa, ignoreCase = true) || e.rawSms.contains(targetVpa, ignoreCase = true))) ||
                            (targetName.length >= 3 && (e.title.contains(targetName, ignoreCase = true) || e.searchableText.contains(targetName, ignoreCase = true)))
                        )
            }
            if (pastInc?.incomeStreamId != null && streams.any { it.id == pastInc.incomeStreamId }) {
                return pastInc.incomeStreamId
            }
        }
        if (narr.isPfmsCredit || (!narr.isBankRailNeftImpsRtgs && lower.startsWith("upi"))) {
            streams.firstOrNull { it.name.contains("gift", ignoreCase = true) }?.let { return it.id }
        }
        if (narr.isBankRailNeftImpsRtgs && amountMinor >= 5_000_00L) {
            streams.firstOrNull {
                it.name.contains("freelance", ignoreCase = true) || it.name.contains("side", ignoreCase = true)
            }?.let { return it.id }
        }
        return streams.firstOrNull()?.id
    }

    private fun keywordsForInstitution(institutionName: String, ifscCode: String): List<String> {
        if (ifscCode.length >= 4) {
            bankCodeKeywords[ifscCode.take(4).uppercase(Locale.ENGLISH)]?.let { return it }
        }
        val lower = institutionName.lowercase(Locale.ENGLISH)
        return when {
            lower.contains("maharashtra") -> listOf("maharashtra", "mahabank", "bom")
            lower.contains("hdfc") -> listOf("hdfc")
            lower.contains("sbi") || lower.contains("state bank") -> listOf("sbi", "state bank")
            lower.contains("icici") -> listOf("icici")
            lower.contains("axis") -> listOf("axis")
            lower.contains("kotak") -> listOf("kotak")
            lower.contains("baroda") || lower.contains("bob") -> listOf("baroda", "bob")
            lower.contains("canara") -> listOf("canara")
            lower.contains("pnb") || lower.contains("punjab national") -> listOf("pnb", "punjab national")
            lower.contains("union") -> listOf("union")
            lower.contains("idfc") -> listOf("idfc")
            lower.contains("indusind") -> listOf("indusind")
            lower.contains("federal") -> listOf("federal")
            lower.contains("yes") -> listOf("yes")
            lower.contains("onecard") -> listOf("onecard")
            else -> tokenize(institutionName).filter { it !in setOf("bank", "card", "credit", "account") }
        }
    }
}
