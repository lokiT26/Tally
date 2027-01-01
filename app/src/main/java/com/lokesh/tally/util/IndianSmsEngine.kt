package com.lokesh.tally.util

import com.lokesh.tally.data.*
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale

// INVARIANT (DO NOT REMOVE):
// 1. Android ICU Regex Rule: NEVER use lookbehinds `(?<=` or `(?<!` anywhere (guarded by TallyCoreTest).
// 2. Zero Place-Tag Pollution: Masked/raw UPI handles (e.g. `*qr9x@ptys`) are extracted from `LedgerEntry.rawSms`
//    via `extractCounterpartyMemoryKey` (`vpa:...`). NEVER auto-populate `LedgerEntry.merchantOrPerson` from SMS,
//    or `TitleTagParser` will render fake `📍 Place` pills on cards and search filters.
// 3. Categorized Refund Law: `EntryType.INCOME` with `incomeStreamId == null` (and `categoryId != null`, or on a
//    CREDIT_CARD account) is a Refund/Card-Credit (`isNonIncomeRefundOrCardCredit == true`) — NEVER count as Earned Income.
data class ParsedIndianSms(
    val externalKey: String,
    val sender: String,
    val senderCore: String,
    val institutionName: String = "",
    val rawBody: String,
    val smsTimestampMillis: Long,
    val epochDay: Long,
    val detectedType: String, // EXPENSE, INCOME, CARD_BILL_PAYMENT, LOAN_EMI_PAYMENT, INVEST_BUY
    val amountMinor: Long,
    /** Normalized ISO currency code of [amountMinor] (e.g. "INR", or "USD"/"EUR" if foreign-only with no base amount). */
    val detectedCurrencyCode: String = "INR",
    /** Non-empty whenever a foreign currency token appeared in the SMS (e.g. "USD 100.00" or "EUR 50.00"). */
    val foreignAmountDisplay: String = "",
    val accountLast4: String,
    val targetAccountLast4: String = "",
    val isCreditCardHint: Boolean,
    val isDebitCardSpend: Boolean = false,
    val merchant: String,
    val suggestedTitle: String,
    val referenceId: String,
    val reportedAvlBalanceMinor: Long?,
    val reportedAvlLimitMinor: Long?,
)

enum class SmsConfidenceTier {
    VERIFIED,
    HIGH,
    BASIC,
}

data class SmsReviewAssessment(
    val senderCore: String,
    val institutionName: String,
    val isKnownInstitution: Boolean,
    val isPairedTwoSms: Boolean,
    val signalCount: Int,
    val totalSignals: Int = 5,
    val tier: SmsConfidenceTier,
) {
    val displayInstitution: String
        get() = institutionName.ifBlank { senderCore.ifBlank { "Bank SMS" } }
}

/**
 * 100% Offline, State-of-the-Art 6-Gate Indian Banking, UPI, RuPay-on-UPI & Credit Card SMS Engine.
 *
 * Step 1 + Step 2 Capabilities:
 * - TRAI May 2025–2026 DLT header & 75+ Indian Financial Institution Registry (including Bank of Maharashtra,
 *   all 12 PSU banks, private/SFB/foreign banks, Maharashtra co-op/gramin banks, and card issuers).
 * - 12-Category Non-Transaction Shield (OTPs, failed txns, mandates, 24h pre-debit notices, CC bill reminders,
 *   post-purchase EMI conversions, Auto-Sweep/Reverse-Sweep MOD, FD creation notices, low-balance alerts,
 *   cheque dishonours, card limit config updates, promos & collect requests).
 * - Multi-Bank Movement Grammars: `debited`, `debit of`, `spent`, `withdrawn`, `withdrawal of`, `purchase of`,
 *   `was used for / used at` (Amex/Cards), `txn of ... done/made on` (Union Bank / HDFC Forex), `Sent Rs.` (HDFC),
 *   `TRF To ... debited` (PNB), `paid to` (Yes Bank), `credited`, `credit of`, `deposited`, `payment ... received`.
 * - Universal Tail Masking: `A/c XX1234`, `AC XX9988` (no slash), `A/c XXX XX2168` (spaced BoB masks),
 *   `ur A/cX1690` (glued SBI masks), `A/C 33020` (unmasked PSU tails), `ending 10005` (5-digit Amex),
 *   `ending XX90` (2-digit HSBC/RBL), and strict Debit-Card vs RuPay-Credit-Card-on-UPI separation.
 * - Dual & Varied Balance Labels: `AVL Bal`, `Avail Bal` / `A/c Bal ... CR/DR` (Bank of Maharashtra),
 *   `Total Bal` (BoB), `Avbl Lmt` (Kotak), `Avail. Lmt` (HDFC), `Total Avl Limit` (Axis/IndusInd),
 *   and `Avl Bal/Lmt` / `Avl Lmt/Bal` (IndusInd/StanChart).
 * - Foreign Currency (`USD`/`EUR`/`GBP`/`AED`/`SGD`...) Safety: auto-picks `(approx INR ...)` when present,
 *   and flags foreign-only swipes so `$20` is never silently logged as `₹20`.
 */
object IndianSmsEngine {

    // ---------- Gate 1: TRAI 2025-2026 DLT Sender Header & Verified Institution Registry ----------

    fun extractSenderCore(rawSender: String): String =
        IndianFinancialSenders.analyze(rawSender).core

    fun passesSenderGate(rawSender: String, mutedCores: Set<String> = emptySet()): Boolean =
        IndianFinancialSenders.analyze(rawSender, mutedCores).allowed

    // ---------- Gate 2: 12-Category Real-World Indian Banking Non-Transaction Shield ----------

    private val otpTrapRegex = Regex(
        """(?i)\b(?:one[\s-]*time[\s-]*password|verification\s+code|auth(?:entication)?\s+code|secret\s+code|login\s+code|security\s+code|otp\s+(?:is|for|to\b)|is\s+(?:the\s+|your\s+)?(?:otp|mpin|code)\b|use\s+otp\b|enter\s+otp\b|\d{4,8}\s+is\s+(?:your|the)\s+(?:otp|code|pin)|valid\s+for\s+\d+\s*(?:min|mins|minutes|sec|seconds))\b"""
    )

    private val failedTrapRegex = Regex(
        """(?i)\b(?:failed|declined|unsuccessful|could\s+not\s+be\s+(?:processed|completed|honoured)|cannot\s+be\s+processed|not\s+processed|timed?\s+out|insufficient\s+(?:funds|balance)\s*(?:for|to|in|\.|!|$)|(?:txn|transaction|payment|transfer)\s+(?:rejected|cancelled|aborted)|was\s+(?:declined|rejected))\b"""
    )

    // Completed reversal credits that reference an earlier failed txn ("Rs 500 credited towards reversal of failed UPI txn")
    private val completedReversalOverrideRegex = Regex(
        """(?i)\b(?:credited|refunded|has\s+been\s+reversed|reversal\s+of\s+failed)\b"""
    )

    private val futureReversalCaveatRegex = Regex(
        """(?i)\b(?:if\s+debited|(?:will|shall|would)\s+be\s+(?:reversed|credited|refunded))\b"""
    )

    private val mandateOrFutureTrapRegex = Regex(
        """(?i)(?:\bmandate\b[^\n]{0,65}?\b(?:created|registered|approved|set|activated|modified|revoked|cancelled|paused|initiated)\b|\bautopay\s+(?:active|set|created|registered|enabled|activated|cancelled)\b|\bstanding\s+instruction\s+(?:registered|set|created|cancelled)\b|\be-?mandate\s+(?:for|registered|created|approved)\b|\bsuccessfully\s+registered\s+for\s+(?:autopay|mandate)\b|\b(?:will|shall)\s+be\s+(?:debited|charged|deducted)\b|\bto\s+be\s+debited\b|\bscheduled\s+(?:for\s+debit|to\s+be\s+debited)\b|\bis\s+due\s+for\s+debit\b|\bupcoming\s+(?:debit|autopay|mandate|emi)\b)"""
    )

    private val billReminderTrapRegex = Regex(
        """(?i)(?:\bstatement\b[^\n]{0,55}?\bgenerated\b|\be-?statement\s+(?:for|of|is)\b|\btotal\s+(?:amount|amt)\s+due\b|\bmin(?:imum)?\s+(?:amount|amt)\s+due\b|\bbill\s+is\s+generated\b|\b(?:bill|payment|emi|installment)\b[^\n]{0,55}?\bis\s+due\s+(?:on|by)\b|\bdue\s+date\s*(?:is|:)\s*\d|\bplease\s+pay\s+(?:by|before)\b|\bavoid\s+late\s+(?:payment|fee|charges)\b)"""
    )

    private val emiConversionTrapRegex = Regex(
        """(?i)(?:\bconverted\s+(?:to|into)\s+(?:easy\s+|smart\s+)?emi\b|\bconversion\s+(?:to|into)\s+emi\b|\bemi\s+(?:request|conversion)\b[^\n]{0,55}?\b(?:executed|processed|approved|registered|successful)\b)"""
    )

    private val autoSweepTrapRegex = Regex(
        """(?i)\b(?:auto[\s-]*sweep|reverse[\s-]*sweep|sweep[\s-]*(?:in|out)\b|linked\s+(?:mod|fd)\b|mod\s+balance)\b"""
    )

    private val depositAdviceTrapRegex = Regex(
        """(?i)\b(?:fixed\s+deposit|recurring\s+deposit|term\s+deposit)\b[^\n]{0,65}?\b(?:created|opened|booked|renewed|matured|maturity\s+date)\b"""
    )

    private val lowBalanceWarningTrapRegex = Regex(
        """(?i)(?:\bbalance\s+is\s+low\b|\blow\s+balance\s+alert\b|\bplease\s+recharge\s+your\b|\bmaintain\s+(?:minimum|average|monthly)\s+balance\b|\bshortfall\s+in\s+(?:mab|amb|minimum\s+balance)\b)"""
    )

    private val dishonourAdviceTrapRegex = Regex(
        """(?i)\b(?:cheque|chq|ecs|nach)\b[^\n]{0,55}?\b(?:dishonoured|bounced|returned\s+unpaid|unpaid\s+due\s+to)\b"""
    )

    private val limitConfigTrapRegex = Regex(
        """(?i)\b(?:transaction|daily|pos|ecom|atm|contactless|international|usage|spend)\s+limit\b[^\n]{0,45}?\b(?:set\s+to|updated\s+to|changed\s+to|modified\s+to)\b"""
    )

    private val promoAndCollectTrapRegex = Regex(
        """(?i)\b(?:pre-?approved|pre-?qualified|eligible\s+for|apply\s+now|avail\s+(?:now|loan|offer)|instant\s+(?:personal\s+)?loan|loan\s+(?:of\s+|up\s+to\s+)(?:inr|rs\.?|₹)|credit\s+limit\s+(?:increase|enhancement|offer)|increase\s+your\s+(?:credit\s+)?limit|enhance\s+your\s+limit|convert\s+(?:your\s+|this\s+)?(?:purchase|transaction|txn|spend|bill)?\s*(?:into|to)\s+(?:easy\s+)?emi|cashback\s+up\s+to|win\s+(?:up\s+to|assured)|voucher\s+worth|gift\s+voucher|kyc\s+(?:is\s+)?(?:pending|due|expir|update)|has\s+requested\s+(?:inr|rs\.?|₹)|collect\s+request|payment\s+request\s+from|approve\s+(?:this\s+|the\s+)?(?:collect|request|payment)\s+(?:in|on))\b"""
    )

    fun failsDisqualifierGate(body: String): Boolean {
        val isFailedNonReversal = failedTrapRegex.containsMatchIn(body) &&
            !(completedReversalOverrideRegex.containsMatchIn(body) && !futureReversalCaveatRegex.containsMatchIn(body))
        return otpTrapRegex.containsMatchIn(body) ||
            isFailedNonReversal ||
            mandateOrFutureTrapRegex.containsMatchIn(body) ||
            billReminderTrapRegex.containsMatchIn(body) ||
            emiConversionTrapRegex.containsMatchIn(body) ||
            autoSweepTrapRegex.containsMatchIn(body) ||
            depositAdviceTrapRegex.containsMatchIn(body) ||
            lowBalanceWarningTrapRegex.containsMatchIn(body) ||
            dishonourAdviceTrapRegex.containsMatchIn(body) ||
            limitConfigTrapRegex.containsMatchIn(body) ||
            promoAndCollectTrapRegex.containsMatchIn(body)
    }

    // ---------- Gate 3: Balance/Limit Isolation, Multi-Currency Amount & Multi-Bank Movement Verbs ----------

    // Matches combined IndusInd / StanChart slash labels first: "Avl Bal/Lmt: INR 32,000.00" or "Avl Lmt/Bal: INR 47,500.00"
    private val combinedBalLimitRegex = Regex(
        """(?i)\b(?:total\s+)?(?:avl|avail\.?|avbl|available|curr(?:ent)?)\s+(?:bal(?:ance)?\s*/\s*(?:lmt|limit)|(?:lmt|limit)\s*/\s*bal(?:ance)?)\s*(?:is\s*)?[:=-]?\s*(?:INR\.?|Rs\.?|₹)?\s*(-?[0-9][0-9,]*(?:\.[0-9]{1,2})?)(?:/-)?"""
    )

    // Matches all liquid bank balance labels, including Bank of Maharashtra ("A/c Bal is Rs. 41,805.18 CR and AVL Bal is Rs. 41,805.18", "Avail Bal:"),
    // Bank of Baroda ("Total Bal: Rs. 13,078.39"), SBI/PNB/Canara ("Bal: Rs 8,920.10"), and DR/negative overdraft markers.
    // Groups: 1=kind, 2=kind2, 3=bal, 4=crdr (standard positional groups for 100% Android ICU compatibility)
    private val avlBalanceRegex = Regex(
        """(?i)(?:\b(avl|avail\.?|avbl|available|clear|eff(?:ective)?|closing|updated|curr(?:ent)?|net|total|a/?c|acct)\s+(?:(?:avl|avail\.?|available|a/?c)\s+)?bal(?:ance)?(?:\s+(?:in|for|of)\s+(?:your\s+)?(?:a/?c|acct|account)\s*(?:no\.?\s*)?[xX*•0-9 -]*)?|(?:;|,|\.|\band)\s*(avl\s+|avail\.?\s+)?bal(?:ance)?|\bbal(?:ance)?\s*(?:is|:))\s*(?:as\s+of\s+[^:is]{1,20}\s*)?(?:is\s*)?[:=-]?\s*(?:INR\.?|Rs\.?|₹)?\s*(-?[0-9][0-9,]{0,14}(?:\.[0-9]{1,2})?)(?:/-)?(?:\s*(CR|DR)\b)?"""
    )

    // Matches all credit card limit labels: "Avl Lmt", "Avbl Lmt" (Kotak), "Avail. Lmt" (HDFC), "Total Avl Limit" (Axis), "Total Available Limit" (IndusInd)
    private val avlLimitRegex = Regex(
        """(?i)\b(?:total\s+)?(?:avl|avail\.?|avbl|available|curr(?:ent)?|rem(?:aining)?)\s+(?:cr(?:edit)?\s+)?(?:lmt|limit)(?:\s+(?:on|for|of)\s+(?:your\s+)?(?:credit\s+)?card\s*[xX*•0-9 -]*)?\s*(?:is\s*)?[:=-]?\s*(?:INR\.?|Rs\.?|₹)?\s*([0-9][0-9,]{0,14}(?:\.[0-9]{1,2})?)(?:/-)?"""
    )

    private val cardOutstandingRangeRegex = Regex(
        """(?i)\b(?:curr(?:ent)?|total)\s+(?:o/s|outstanding)\s*(?:is\s*)?[:=-]?\s*(?:INR\.?|Rs\.?|₹)?\s*[0-9][0-9,]{0,14}(?:\.[0-9]{1,2})?(?:/-)?"""
    )

    // Captures currency token + numeric amount across INR (INR, Rs., Rs, ₹) AND foreign currencies (USD, EUR, GBP, AED, SGD, AUD, CAD, JPY, CHF, THB, MYR, $, €, £)
    // Groups: 1=cur1, 2=amt1, 3=amt2, 4=cur2
    private val multiCurrencyAmountRegex = Regex(
        """(?i)(?:(INR|Rs|₹|USD|EUR|GBP|AED|SGD|AUD|CAD|JPY|CHF|THB|MYR|US\$|\$|€|£)\.?\s*[:=-]?\s*([0-9][0-9,]{0,14}(?:\.[0-9]{1,2})?)(?:/-)?|([0-9][0-9,]{0,14}(?:\.[0-9]{1,2})?)(?:/-)?\s*(INR|Rs\.?|₹|USD|EUR|GBP|AED|SGD|AUD|CAD|JPY|CHF|THB|MYR)\b)"""
    )

    // Bare-number fallback when bank omits Rs./INR (e.g. SBI "debited by 340.0", cooperative bank "debit of 4,000 via NEFT")
    private val verbBareAmountRegex = Regex(
        """(?i)\b(?:debited|credited|refunded|reversed|waived|spent|paid|sent|withdrawn|debit\s+of|credit\s+of|refund\s+of|reversal\s+of|waiver\s+of|withdrawal\s+of|purchase\s+of)\s+(?:by|for|with|of)?\s*(?:INR\.?|Rs\.?|₹)?\s*([0-9][0-9,]{0,14}(?:\.[0-9]{1,2})?)\b"""
    )

    // Universal Account / Card tail extractor:
    // - "A/c XX1234", "AC XX9988" (Union/BoB without slash), "A/c No xxxx4273" (Bank of Maharashtra)
    // - "A/c XXX XX2168" (BoB spaced masks), "ur A/cX1690" (SBI glued without space), "A/C 33020" (unmasked 5+ digits)
    // - "Amex Card ending 10005" (5 digits), "card ending XX11" / "a/c ending XX90" (2 digits), "OneCard ending 4321"
    private val accountOrCardTailRegex = Regex(
        """(?i)(?:\b(?:a/?c|acct|account|card|cc|onecard|bobcard|sbicard)(?:(?=\s|[-#*:]|[xX*•])|\b)\s*(?:no\.?\s*)?(?:ending(?:\s+with|\s+in)?\s*)?[-#*:]*\s*(?:[xX*•]+[\s-]*)*([0-9]{2,7})\b(?!\s*[-/]\s*(?:\d{1,2}|[A-Za-z]{3})\s*[-/])|\bending(?:\s+with|\s+in)?\s*(?:[xX*•]+[\s-]*)*([0-9]{2,5})\b(?!\s*[-/]\s*(?:\d{1,2}|[A-Za-z]{3})\s*[-/])|(?:[xX*•]{2,8}[\s-]*)([0-9]{3,5})\b)"""
    )

    private val refIdRegex = Regex(
        """(?i)(?:\b(?:UTR(?:\s*No\.?)?|UTRN|RRN|Ref(?:\s*No\.?)?|Refno|UPI\s*Ref(?:\s*No\.?)?|IMPS\s*Ref|NEFT\s*Ref|Reference(?:\s*No\.?)?|Txn\s*(?:ID|No\.?))\s*[:#-]?\s*([A-Z0-9]{6,22})\b|\b(?:UPI|IMPS)(?:[:/](?:DR/|CR/|P2M/|P2A/|P2P/)?|\s+)([0-9]{10,14})\b|\bUPI_\d{8}_([0-9]{10,14})_)"""
    )

    private val bankingAnchorRegex = Regex(
        """(?i)\b(?:a/?c|acct|account|credit\s+card|debit\s+card|onecard|bobcard|sbicard|amex\s+card|card|rrn|upi|vpa|utr|utrn|imps|neft|rtgs|ach|nach|pos|atm|fastag|(?:avl|avbl|avail\.?|available|clear|total|closing)\s*bal(?:ance)?|(?:avl|avbl|avail\.?|available)\s*(?:cr(?:edit)?\s*)?(?:lmt|limit))\b"""
    )

    // Forward prefix guard replacing variable-length lookbehinds (Android ICU PatternNative strictly forbids +/* inside lookbehinds!)
    private val negatedVerbPrefixRegex = Regex(
        """(?i)\b(?:will\s+be|to\s+be|shall\s+be|would\s+be|not)\s+$"""
    )

    private fun findActiveMovementMatch(regex: Regex, text: String): MatchResult? {
        for (m in regex.findAll(text)) {
            val windowStart = (m.range.first - 20).coerceAtLeast(0)
            val prefix = text.substring(windowStart, m.range.first)
            if (!negatedVerbPrefixRegex.containsMatchIn(prefix)) {
                return m
            }
        }
        return null
    }

    // Simplified, high-recall completed debit signals (100% forward regex — zero lookbehinds for Android ICU safety):
    // Covers: debited, debit of, dbt, spent, withdrawn, withdrawal of, deducted, charged, purchase of,
    // used for/at (Amex/Cards), using ... card (StanChart/Citi), Txn [of] Rs./INR/$ <amt> (HDFC RuPay CC / UBI / Forex),
    // Sent Rs. (HDFC), paid to/Rs. (Yes Bank)
    private val debitVerbRegex = Regex(
        """(?i)\b(?:debited|debit\s+of|dbt|spent|withdrawn|(?:cash\s+)?withdrawal\s+of|deducted|charged|purchase\s+of|(?:was\s+|is\s+|has\s+been\s+)?used\s+(?:for|at)\b|using\s+(?:your\s+)?(?:[A-Za-z]+\s+){0,3}card\b|(?:txn|transaction|trxn)\s+(?:of\s+)?(?:[A-Z]{2,3}\.?\s*|₹\s*|\$\s*|€\s*|£\s*)[0-9]|(?:amt\s+|amount\s+)?sent\s+(?:rs\.?|inr|₹|[0-9])|paid\s+(?:rs\.?|inr|₹|towards\b|to\b))"""
    )

    // Simplified, high-recall completed credit signals (100% forward regex — zero lookbehinds for Android ICU safety):
    // Covers: credited, credit of, refunded ("Rs. 2 refunded by AMAZON"), refund of, reversal of, has been reversed,
    // fuel surcharge waiver of / has been waived, deposited, payment of ... received, received in/towards your
    private val creditVerbRegex = Regex(
        """(?i)\b(?:credited|credit\s+of|refunded|refund\s+of|reversal\s+of|(?:has\s+been\s+|is\s+)reversed|(?:surcharge\s+)?waiver\s+of|(?:has\s+been\s+|is\s+)waived|deposited|payment\s+of\s+[^\n]{1,50}?\s+received|(?:received|rcvd)\s+(?:in\s+your|towards\s+your))"""
    )

    private val refundOrWaiverBodyRegex = Regex(
        """(?i)\b(?:refund(?:ed)?|reversal|reversed|surcharge\s+waiver|waiver|waived|cashback|cash\s+back|chargeback)\b|\bupi_\d{8}_\d+_(?:ret|cradj|rev)\b"""
    )

    private val refundTitleRegex = Regex(
        """(?i)\b(?:refund|reversal|surcharge\s+waiver|card\s+cashback|card\s+credit)\b"""
    )

    fun isRefundOrWaiverBody(text: String): Boolean = refundOrWaiverBodyRegex.containsMatchIn(text)

    fun isRefundLikeTitle(title: String): Boolean = refundTitleRegex.containsMatchIn(title)

    /**
     * Returns true when an [EntryType.INCOME] entry represents a Refund or Credit Card credit/waiver/cashback
     * rather than Earned Monthly Income:
     * - Any explicit Refund assigned to an Expense Category (`incomeStreamId == null && categoryId != null`)
     * - Any credit on a Credit Card (`accKind == AccountKind.CREDIT_CARD`)
     * - Legacy unstreamed refund/reversal/waiver entries (`incomeStreamId == null && isRefundLikeTitle(title)`)
     */
    fun isNonIncomeRefundOrCardCredit(
        entry: LedgerEntry,
        accountsById: Map<Long, Account> = emptyMap(),
    ): Boolean {
        if (entry.type != EntryType.INCOME) return false
        if (entry.incomeStreamId == null && entry.categoryId != null) return true
        val accKind = entry.accountId?.let { accountsById[it]?.kind }
        if (accKind == AccountKind.CREDIT_CARD) return true
        return entry.incomeStreamId == null && isRefundLikeTitle(entry.title)
    }

    // ---------- Multi-Bank Counterparty / Merchant Extractors ----------

    // 1. ICICI style: "Acct XX4567 debited for Rs 340.00 on 16-Dec-26; ZOMATO credited. UPI:635112345678"
    private val iciciCounterpartyCreditedRegex = Regex(
        """(?i);\s*([A-Za-z0-9][A-Za-z0-9 .&_-]{1,34}?)\s+credited\b"""
    )

    // 2. PNB leading-merchant style: "TRF To UPI-AMAN GUPTA-123(UPI Ref 6281920384) for Rs 300.00..."
    private val pnbTrfLeadingRegex = Regex(
        """(?i)\btrf\s+to\s+(?:upi[-/])?([A-Za-z][A-Za-z0-9 .&_-]{1,34}?)(?:-\d{2,12})?(?=\s*\(|\s+for\s+(?:rs|inr|₹)|\s+ref(?:no)?\b|\s+utr\b|\s+on\b|[.,;\n]|$)"""
    )

    // 3. SBI / Federal trailing transfer style: "trf to ZOMATO Refno", "transfer to RAHUL SHARMA Ref No", "txn fee/transfer to SWIGGY."
    private val sbiOrFedTransferToRegex = Regex(
        """(?i)\b(?:trf|transfer)\s+to\s+([A-Za-z0-9][A-Za-z0-9 .&_-]{1,34}?)(?=\s+(?:ref(?:no|\s+no)?\b|utr\b|on\s+\d|on\s+date|upi\b|\()|[.,;\n]|$)"""
    )

    // 4. Structured UPI slash path: "UPI/DR/6351.../UBER INDIA", "UPI/P2M/123456/Paytm", "for UPI/P2P/Paytm.", "info: UPI/ZOMATO/paytm"
    private val upiSlashMerchantRegex = Regex(
        """(?i)\bUPI/(?:(?:DR|CR|P2M|P2A|P2P)/)?(?:[0-9]{6,16}/)?([A-Za-z][A-Za-z0-9 .&_-]{1,34}?)(?:/(?:paytm|ybl|okaxis|oksbi|okhdfcbank|okicici|ibl|axl|upi)\b)?(?=\s+(?:on\s+\d|on\s+date|ref(?:no)?\b|utr\b|avl\b|avail\b|bal\b|never\b|not\s+you)|[/.,;\n]|$)"""
    )

    // 5. UPI hyphenated merchant (ICICI / Union Bank / BOI): "by UPI-ZOMATO (Ref:...)", "by UPI-MYNTRA-9988776655@paytm"
    private val upiHyphenMerchantRegex = Regex(
        """(?i)\b(?:by|via|through|to)\s+UPI-([A-Za-z][A-Za-z0-9 .&_-]{1,32}?)(?:-\d{6,14})?(?:@[A-Za-z0-9._-]+)?(?=\s*(?:\(|ref\b|utr\b|on\s+\d|avl\b|bal\b)|[.,;\n]|$)"""
    )

    // 6. Bank of Maharashtra credit UTR+Name style: "with UTR No. 947050133 RADHIK. A/c Bal is..."
    private val mahaBankUtrTrailingPartyRegex = Regex(
        """(?i)\bwith\s+UTR(?:\s*No\.?)?\s*[A-Z0-9]{6,22}\s+([A-Za-z][A-Za-z ]{2,28}?)(?=\s+(?:a/?c\s+bal|avl\s+bal|bal\b)|[.,;\n]|$)"""
    )

    // 7. NEFT / IMPS hyphenated party (Federal / Kotak): "by NEFT-SURESH KUMAR."
    private val neftImpsHyphenPartyRegex = Regex(
        """(?i)\b(?:by|via|from)\s+(?:NEFT|IMPS|RTGS)\s*[-/]\s*(?:Cr[-/])?([A-Za-z][A-Za-z0-9 .&_-]{2,34}?)(?:[-/](?:SALARY|HDFC\d+|SBIN\d+|ICIC\d+|UTIB\d+))?(?=\s*(?:\(|ref\b|utr\b|avl\b|bal\b)|[.,;\n]|$)"""
    )

    // 8. FASTag Toll Plaza extractor: "at Toll Plaza: Electronic City. Avl Bal"
    private val fastagTollPlazaRegex = Regex(
        """(?i)\bat\s+(Toll\s+Plaza\s*[:=-]?\s*[A-Za-z0-9][A-Za-z0-9 ._-]{1,28}?)(?=\s+(?:avl\b|avail\b|bal\b|on\s+\d)|[.,;\n]|$)"""
    )

    // 9. HDFC multi-line style: "To ZOMATO\nOn 16/12/26" or "At *qr9x@ptys\nby UPI ..."
    private val multilineToFromRegex = Regex(
        """(?im)^\s*(?:to|from|at)\s+([*•A-Za-z0-9][A-Za-z0-9 .*&_@-]{1,38}?)\s*$"""
    )

    // 10A. Direction-aware Debit party ("at / to VPA / to / towards / on INT*Swiggy" — NEVER "from", which on a debit is your own bank account!)
    private val debitGeneralPartyRegex = Regex(
        """(?i)(?:\bto\s+VPA\s+|\bat\s+(?:POS[-* ]|ECOM[-* ])?|\bon\s+(?:INT\*|POS[-* ]|ECOM[-* ])|\bto\s+|\btowards\s+)(?!(?:your\s+)?(?:a/?c|acct|account|credit\s+card|debit\s+card|card)\b|\d{1,2}[-/]\d{1,2}(?:[-/]\d{2,4})?\b|\d{1,2}[-/ ][A-Za-z]{3}[-/ ]\d{2,4})([A-Za-z0-9.*_@-][A-Za-z0-9 .&*@_/-]{1,42}?)(?=\s+(?:on\s+\d|on\s+[0-9]{1,2}[-/A-Za-z]|on\s+date|by\s+upi\b|via\s+upi|through\s+upi|for\s+[^\n]{1,30}?\bautopay\b|from\s+a/?c|ref(?:no)?\b|utr\b|rrn\b|avl\b|avail\.?\b|avbl\b|total\s+avl|bal\b|not\s+you|if\s+not|upi\b|curr\b|\()|[.,;\n]|$)"""
    )

    // 10B. Direction-aware Credit party ("from VPA / by VPA / refunded by / towards Reversal from / at <Merchant> / from / by <Payer>")
    private val creditGeneralPartyRegex = Regex(
        """(?i)(?:\brefunded\s+by\s+|\b(?:towards\s+)?(?:(?:refund|reversal|cashback|credit)(?:\s*/\s*(?:refund|reversal))?\s+(?:from|by|at|for)\s+)|\bfrom\s+VPA\s+|\bby\s+VPA\s+|\bfrom\s+|\bat\s+(?:POS[-* ]|ECOM[-* ])?|\btowards\s+|\bby\s+(?!(?:inr|rs\.?|₹|upi\b|upi_|imps\b|neft\b|rtgs\b|\(|\d)))(?!(?:your\s+)?(?:a/?c|acct|account|credit\s+card|debit\s+card|card|fuel\s+surcharge|surcharge\s+waiver|reversal|refund)\b|\d{1,2}[-/]\d{1,2}(?:[-/]\d{2,4})?\b|\d{1,2}[-/ ][A-Za-z]{3}[-/ ]\d{2,4})([A-Za-z0-9.*_@-][A-Za-z0-9 .&*@_/-]{1,42}?)(?=\s+(?:on\s+\d|on\s+[0-9]{1,2}[-/A-Za-z]|on\s+date|&\s+adjusted\b|credited\s+to\b|via\b|through\b|ref(?:no)?\b|utr\b|rrn\b|avl\b|avail\.?\b|avbl\b|total\s+bal|a/?c\s+bal\b|bal\b|not\s+you|\()|[.,;\n]|$)"""
    )

    private val dateTokenRegex = Regex(
        """\b(\d{4}-\d{2}-\d{2}|\d{1,2}[-/]\d{1,2}[-/]\d{2,4}|\d{1,2}[-/ ][A-Za-z]{3}[-/ ]\d{2,4}|\d{1,2}[A-Za-z]{3}\d{2,4})\b"""
    )

    // Yearless day-month format used by HDFC RuPay CC UPI alerts: "On 26-11", "On 04-12"
    private val yearlessDayMonthRegex = Regex(
        """(?i)\bon\s+(\d{1,2})[-/](\d{1,2})(?=\s|[.,;\n]|$)"""
    )

    // Precompiled hot-path regexes (zero inline Pattern.compile churn; strictly ICU-safe, zero lookbehinds)
    private val creditedToCreditCardRegex = Regex("""(?i)\bcredited\s+to\s+your\s+(?:[a-z]+\s+){0,2}credit\s+card\b""")
    private val creditFromByAtPartyRegex = Regex("""(?i)\b(?:from|by|at)\s+[A-Za-z]{2,}""")
    private val blockCcFooterRegex = Regex("""(?i)\bblock\s+cc\b""")
    private val cardBillAppChannelRegex = Regex(
        """(?i)\b(?:amazon\s+pay\s+cred(?:it)?|cred(?:\s+club|\s+app|\.club)|dreamplug|cheq(?:\s+app|\s+digital)?|billdesk\s*cc|mobikwik\s*cc|paytm\s*cc|phonepe\s*cc|bbps\s*cc|onecard\s*bill|amex\s*epay)\b"""
    )
    private val cardBillIssuerTargetRegex = Regex(
        """(?i)\b(?:to|towards|for|upi[-/ ])\s*(?:sbicard|hdfc\s*card|icici\s*card|axis\s*card|kotak\s*card|bob\s*card|rbl\s*card|indusind\s*card|idfc\s*card|au\s*card|yes\s*card)\b"""
    )
    private val loanEmiBodyRegex = Regex(
        """(?i)\b(?:towards\s+(?:loan\s+)?emi|loan\s+emi|emi\s+debit|ach\s*d[- ].*(?:loan|fin|emi)|nach[- ].*(?:loan|fin|emi))\b"""
    )
    private val leadingVpaUpiLabelRegex = Regex("""(?i)^(?:vpa|upi)\s*[:/-]?\s*""")
    private val leadingVpaUpiSpaceRegex = Regex("""(?i)^(?:vpa|upi)\s+""")
    private val leadingRailDelimiterPrefixRegex = Regex("""(?i)^(?:vpa|upi|pos|ecom|e-com|int|imps|neft|rtgs|ach|nach)\s*[*:/-]\s*""")
    private val leadingRailSpacePrefixRegex = Regex("""(?i)^(?:vpa|upi|pos|ecom)\s+""")
    private val appleBillDescriptorRegex = Regex("""(?i)^apple\.com(?:/bill)?$""")
    private val leadingWwwUrlRegex = Regex("""(?i)^(?:https?://)?www\.""")
    private val trailingDomainTldRegex = Regex("""(?i)\.(?:co\.in|com|in|org|net)(?:/[A-Za-z0-9_-]*)?$""")
    private val leadingHonorificRegex = Regex("""(?i)^(?:m/s\.?|mr\.?|mrs\.?|shri\.?|smt\.?)\s+""")
    private val trailingSlashIfscRegex = Regex("""(?i)/[A-Z]{4}0[A-Z0-9]{6}$""")
    private val trailingHyphenOrderDigitsRegex = Regex("""-\d{5,14}$""")
    private val corporateAndPosCitySuffixRegex = Regex(
        """(?i)\b(?:pvt\.?\s*ltd\.?|private\s+limited|limited|ltd\.?|(?:bangalore|bengaluru|mumbai|navi\s+mumbai|thane|pune|delhi|new\s+delhi|gurgaon|gurugram|noida|hyderabad|chennai|kolkata|ahmedabad|nagpur|nashik|aurangabad)\s+in)\b"""
    )
    private val trailingIndiaWordRegex = Regex("""(?i)\s+india$""")
    private val multiWhitespaceRegex = Regex("""\s+""")
    private val internalUpiReversalCodeRegex = Regex("""(?i)^upi\s+\d{8}\s+\d{8,}""")
    private val upiRetCradjRevCodeRegex = Regex("""(?i)\bupi_\d{8}_\d+_(?:ret|cradj|rev)""")
    private val refundProbeStripWordsRegex = Regex("""(?i)\b(?:card\s+refund|upi\s+reversal|refund|reversal|cashback|card\s+credit)\b""")

    private fun buildFmt(pattern: String): DateTimeFormatter = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern(pattern)
        .toFormatter(Locale.ENGLISH)

    private val fmtIsoYmd = buildFmt("yyyy-MM-dd")
    private val fmtDashShort = buildFmt("dd-MM-yy")
    private val fmtDashLong = buildFmt("dd-MM-yyyy")
    private val fmtSlashShort = buildFmt("dd/MM/yy")
    private val fmtSlashLong = buildFmt("dd/MM/yyyy")
    private val fmtDashAlphaShort = buildFmt("dd-MMM-yy")
    private val fmtDashAlphaLong = buildFmt("dd-MMM-yyyy")
    private val fmtSlashAlphaShort = buildFmt("dd/MMM/yy")
    private val fmtSlashAlphaLong = buildFmt("dd/MMM/yyyy")
    private val fmtSpaceAlphaShort = buildFmt("dd MMM yy")
    private val fmtSpaceAlphaLong = buildFmt("dd MMM yyyy")
    private val fmtGluedAlphaShort = buildFmt("ddMMMyy")
    private val fmtGluedAlphaLong = buildFmt("ddMMMyyyy")

    private fun selectDateFormatter(token: String): DateTimeFormatter? {
        val len = token.length
        return when {
            len == 10 && token[4] == '-' && token[7] == '-' -> fmtIsoYmd
            token.indexOf('-') >= 0 -> {
                val hasLetter = token.any { it.isLetter() }
                when {
                    !hasLetter && len <= 8 -> fmtDashShort
                    !hasLetter -> fmtDashLong
                    len <= 9 -> fmtDashAlphaShort
                    else -> fmtDashAlphaLong
                }
            }
            token.indexOf('/') >= 0 -> {
                val hasLetter = token.any { it.isLetter() }
                when {
                    !hasLetter && len <= 8 -> fmtSlashShort
                    !hasLetter -> fmtSlashLong
                    len <= 9 -> fmtSlashAlphaShort
                    else -> fmtSlashAlphaLong
                }
            }
            token.indexOf(' ') >= 0 -> if (len <= 9) fmtSpaceAlphaShort else fmtSpaceAlphaLong
            len == 7 -> fmtGluedAlphaShort
            len == 9 -> fmtGluedAlphaLong
            else -> null
        }
    }

    private data class CurrencyAmountCandidate(
        val currencyCode: String,
        val rawNumberStr: String,
        val minorInBaseScale: Long,
        val range: IntRange,
    )

    fun parse(
        sender: String,
        body: String,
        smsTimestampMillis: Long,
        spec: CurrencySpec = CurrencySpec.INR,
        mutedSenderCores: Set<String> = emptySet(),
    ): ParsedIndianSms? {
        val trimmed = body.trim()
        if (trimmed.length < 16) return null

        // Gate 1: TRAI 2025-2026 DLT Sender Gate & Verified Institution Lookup
        val senderAnalysis = IndianFinancialSenders.analyze(sender, mutedSenderCores)
        if (!senderAnalysis.allowed) return null

        // Gate 2: 12-Category Non-Transaction & Trap Disqualifier Gate
        if (failsDisqualifierGate(trimmed)) return null

        // Gate 3A: Banking Structural Anchor
        if (!bankingAnchorRegex.containsMatchIn(trimmed)) return null

        // Gate 3B: Isolate ALL Balance / Limit / Card O/s substrings BEFORE finding primary txn amount
        val excludedRanges = ArrayList<IntRange>()
        var combinedBalOrLmtMinor: Long? = null
        for (m in combinedBalLimitRegex.findAll(trimmed)) {
            excludedRanges.add(m.range)
            if (combinedBalOrLmtMinor == null) {
                combinedBalOrLmtMinor = parseSignedMinor(m.groupValues[1], isDebitBal = false, spec = spec)
            }
        }

        var preferredAvlBal: Long? = null
        var fallbackLedgerBal: Long? = null
        for (m in avlBalanceRegex.findAll(trimmed)) {
            if (excludedRanges.any { ex -> m.range.first >= ex.first && m.range.last <= ex.last }) continue
            excludedRanges.add(m.range)
            val kindToken = m.groupValues[1].ifEmpty { m.groupValues[2] }.trim().lowercase(Locale.ENGLISH)
            val numStr = m.groupValues[3]
            val crdr = m.groupValues[4].uppercase(Locale.ENGLISH)
            val parsedBal = parseSignedMinor(numStr, isDebitBal = (crdr == "DR"), spec = spec)
            if (parsedBal != null) {
                val isExplicitAvail = kindToken.startsWith("av") || kindToken.startsWith("eff") || kindToken.startsWith("clear")
                if (isExplicitAvail && preferredAvlBal == null) {
                    preferredAvlBal = parsedBal
                } else if (fallbackLedgerBal == null) {
                    fallbackLedgerBal = parsedBal
                }
            }
        }
        val reportedAvlBalRaw = preferredAvlBal ?: fallbackLedgerBal

        var reportedAvlLimitRaw: Long? = null
        for (m in avlLimitRegex.findAll(trimmed)) {
            if (excludedRanges.any { ex -> m.range.first >= ex.first && m.range.last <= ex.last }) continue
            excludedRanges.add(m.range)
            if (reportedAvlLimitRaw == null) {
                reportedAvlLimitRaw = MoneyFormat.parseInputToMinor(m.groupValues[1], spec)
            }
        }

        for (m in cardOutstandingRangeRegex.findAll(trimmed)) {
            excludedRanges.add(m.range)
        }

        fun overlapsExcluded(range: IntRange): Boolean =
            excludedRanges.any { ex -> range.first <= ex.last && range.last >= ex.first }

        // Gate 3C: Determine Completed Debit vs Credit Movement
        val debitMatch = findActiveMovementMatch(debitVerbRegex, trimmed)
        val creditMatch = findActiveMovementMatch(creditVerbRegex, trimmed)
        if (debitMatch == null && creditMatch == null) return null

        val lower = trimmed.lowercase(Locale.ENGLISH)
        val hasIciciMerchantCredited = debitMatch != null && iciciCounterpartyCreditedRegex.containsMatchIn(trimmed)
        val isRefundOrWaiver = refundOrWaiverBodyRegex.containsMatchIn(trimmed)

        // Never classify a Credit Card merchant refund, reversal, cashback, or fuel surcharge waiver as a Card Bill Payment!
        val isCardBillReceivedOnCard = !isRefundOrWaiver && (
            (lower.contains("payment") && (lower.contains("received") || lower.contains("credited")) &&
                (lower.contains("credit card") || lower.contains("card"))) ||
                (creditedToCreditCardRegex.containsMatchIn(trimmed) &&
                    !creditFromByAtPartyRegex.containsMatchIn(trimmed))
            )

        val senderCore = senderAnalysis.core
        val hasBlockCcFooter = blockCcFooterRegex.containsMatchIn(trimmed)
        val isCardSwipeOrIssuerSms = hasBlockCcFooter ||
            senderAnalysis.institution?.isCardOnlyIssuer == true ||
            reportedAvlLimitRaw != null ||
            senderCore.endsWith("CRD") ||
            lower.contains("onecard") ||
            lower.contains("bobcard") ||
            lower.contains("amex card") ||
            ((lower.contains("card") || lower.contains("cc")) &&
                (lower.contains("spent") || lower.contains("used for") || lower.contains("used at") ||
                    lower.contains("using ") || lower.contains("purchase of") || lower.startsWith("txn ")))

        val isBankSideCardBillPayment = debitMatch != null && !isCardSwipeOrIssuerSms && (
            lower.contains("credit card bill") ||
                lower.contains("cc bill") ||
                lower.contains("towards credit card") ||
                lower.contains("card payment") ||
                cardBillAppChannelRegex.containsMatchIn(trimmed) ||
                cardBillIssuerTargetRegex.containsMatchIn(trimmed)
            )

        val isDebit = when {
            isCardBillReceivedOnCard -> false
            hasIciciMerchantCredited -> true
            debitMatch != null && creditMatch == null -> true
            creditMatch != null && debitMatch == null -> false
            else -> (debitMatch?.range?.first ?: Int.MAX_VALUE) < (creditMatch?.range?.first ?: Int.MAX_VALUE)
        }

        // Gate 3D: Multi-Currency & Base-Currency Amount Resolution
        val baseCode = spec.code.uppercase(Locale.ENGLISH)
        val primaryVerbPos = if (isDebit) (debitMatch?.range?.first ?: 0) else (creditMatch?.range?.first ?: 0)

        val allNonExcludedAmounts = multiCurrencyAmountRegex.findAll(trimmed)
            .filter { !overlapsExcluded(it.range) }
            .mapNotNull { m ->
                val rawCur = m.groupValues[1].ifEmpty { m.groupValues[4] }
                val rawAmt = m.groupValues[2].ifEmpty { m.groupValues[3] }
                val normCur = normalizeCurrencyToken(rawCur)
                val minor = MoneyFormat.parseInputToMinor(rawAmt, spec)
                if (normCur.isNotEmpty() && minor != null && minor > 0L) {
                    CurrencyAmountCandidate(normCur, rawAmt, minor, m.range)
                } else null
            }
            .toList()

        val baseCandidates = allNonExcludedAmounts.filter { it.currencyCode == baseCode }
        val foreignCandidates = allNonExcludedAmounts.filter { it.currencyCode != baseCode }

        val detectedCurrencyCode: String
        val foreignAmountDisplay: String
        val amountMinor: Long

        when {
            baseCandidates.isNotEmpty() -> {
                // Base currency amount exists (either domestic INR SMS, or international SMS with "(approx INR 8,400.00)")
                val chosenBase = baseCandidates.minBy { kotlin.math.abs(it.range.first - primaryVerbPos) }
                amountMinor = chosenBase.minorInBaseScale
                detectedCurrencyCode = baseCode
                val foreignNote = foreignCandidates.firstOrNull()
                foreignAmountDisplay = if (foreignNote != null) "${foreignNote.currencyCode} ${foreignNote.rawNumberStr}" else ""
            }
            foreignCandidates.isNotEmpty() -> {
                // Foreign-currency ONLY SMS (e.g. "USD 20.00 spent on HDFC Card XX1234"):
                // Stage with foreign currency code so Confirm button stays disabled until user enters billed base amount!
                val chosenForeign = foreignCandidates.minBy { kotlin.math.abs(it.range.first - primaryVerbPos) }
                amountMinor = chosenForeign.minorInBaseScale
                detectedCurrencyCode = chosenForeign.currencyCode
                foreignAmountDisplay = "${chosenForeign.currencyCode} ${chosenForeign.rawNumberStr}"
            }
            else -> {
                // Bare number without currency symbol (e.g. SBI "debited by 340.0", cooperative bank "debit of 4,000")
                val bareMatch = verbBareAmountRegex.findAll(trimmed).firstOrNull { !overlapsExcluded(it.range) }
                val bareMinor = bareMatch?.groupValues?.getOrNull(1)?.let { MoneyFormat.parseInputToMinor(it, spec) } ?: return null
                if (bareMinor <= 0L) return null
                amountMinor = bareMinor
                detectedCurrencyCode = baseCode
                foreignAmountDisplay = ""
            }
        }
        if (amountMinor <= 0L) return null

        // Extract & Normalize Account / Card tail digits (supports 2..7 digits -> normalized 2..4 tail)
        val allTails = extractAccountTails(trimmed)
        val primaryLast4 = allTails.firstOrNull().orEmpty()
        val secondaryLast4 = allTails.getOrNull(1).orEmpty()

        val refMatch = refIdRegex.find(trimmed)
        val referenceId = refMatch?.let { m ->
            m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }
        }.orEmpty()

        val isDebitCardSpend = !hasBlockCcFooter && (
            lower.contains("debit card") ||
                (lower.contains("atm") && lower.contains("withdrawn"))
            )
        val isCreditCardHint = !isDebitCardSpend && (
            isCardSwipeOrIssuerSms ||
                lower.contains("credit card") ||
                (!isDebit && isRefundOrWaiver && lower.contains("card") && !lower.contains("a/c") && !lower.contains("acct")) ||
                isCardBillReceivedOnCard
            )

        val reportedAvlBal = when {
            isCreditCardHint -> null
            reportedAvlBalRaw != null -> reportedAvlBalRaw
            combinedBalOrLmtMinor != null -> combinedBalOrLmtMinor
            else -> null
        }
        val reportedAvlLimit = when {
            reportedAvlLimitRaw != null -> reportedAvlLimitRaw
            isCreditCardHint && combinedBalOrLmtMinor != null -> combinedBalOrLmtMinor
            else -> null
        }

        // Gate 4: Classify Transaction Type
        val detectedType = when {
            isCardBillReceivedOnCard || isBankSideCardBillPayment -> EntryType.CARD_BILL_PAYMENT
            !isDebit -> EntryType.INCOME
            isSipInvestmentText(trimmed) -> EntryType.INVEST_BUY
            isLoanEmiText(trimmed) -> EntryType.LOAN_EMI_PAYMENT
            else -> EntryType.EXPENSE
        }

        // Extract & Clean Merchant / Counterparty across all 10 bank-specific grammars
        val rawParty = extractRawPartyFromBody(
            trimmed = trimmed,
            isDebit = isDebit,
            hasIciciMerchantCredited = hasIciciMerchantCredited,
        )
        val cleanMerchant = cleanMerchantName(rawParty)

        val baseSuggestedTitle = buildSuggestedTitle(
            detectedType = detectedType,
            cleanMerchant = cleanMerchant,
            lowerBody = lower,
            isCreditCardHint = isCreditCardHint,
        )
        val suggestedTitle = if (foreignAmountDisplay.isNotBlank()) {
            "$baseSuggestedTitle ($foreignAmountDisplay)"
        } else {
            baseSuggestedTitle
        }

        // Gate 5: Extract True Event Date
        val smsArrivalDate = Instant.ofEpochMilli(smsTimestampMillis)
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
        val parsedEpochDay = extractEpochDayFromBody(trimmed, smsArrivalDate)

        val externalKey = buildDeterministicSmsKey(
            senderCore = senderCore,
            amountMinor = amountMinor,
            detectedType = detectedType,
            referenceId = referenceId,
            smsTimestampMillis = smsTimestampMillis,
            normalizedBody = trimmed,
        )

        val (accLast4, targetLast4) = if (isCardBillReceivedOnCard) {
            "" to primaryLast4
        } else {
            primaryLast4 to secondaryLast4
        }

        return ParsedIndianSms(
            externalKey = externalKey,
            sender = sender.trim(),
            senderCore = senderCore,
            institutionName = senderAnalysis.institution?.canonicalName.orEmpty(),
            rawBody = trimmed,
            smsTimestampMillis = smsTimestampMillis,
            epochDay = parsedEpochDay,
            detectedType = detectedType,
            amountMinor = amountMinor,
            detectedCurrencyCode = detectedCurrencyCode,
            foreignAmountDisplay = foreignAmountDisplay,
            accountLast4 = accLast4,
            targetAccountLast4 = targetLast4,
            isCreditCardHint = isCreditCardHint && !isBankSideCardBillPayment,
            isDebitCardSpend = isDebitCardSpend,
            merchant = cleanMerchant,
            suggestedTitle = suggestedTitle,
            referenceId = referenceId,
            reportedAvlBalanceMinor = reportedAvlBal,
            reportedAvlLimitMinor = reportedAvlLimit,
        )
    }

    private fun parseSignedMinor(rawNum: String, isDebitBal: Boolean, spec: CurrencySpec): Long? {
        val clean = rawNum.trim()
        val isNeg = isDebitBal || clean.startsWith("-")
        val unsigned = clean.removePrefix("-")
        val minor = MoneyFormat.parseInputToMinor(unsigned, spec) ?: return null
        return if (isNeg && minor > 0L) -minor else minor
    }

    private fun normalizeCurrencyToken(raw: String): String {
        return when (raw.trim().trimEnd('.').uppercase(Locale.ENGLISH)) {
            "INR", "RS", "₹" -> "INR"
            "USD", "US$", "$" -> "USD"
            "EUR", "€" -> "EUR"
            "GBP", "£" -> "GBP"
            "AED" -> "AED"
            "SGD" -> "SGD"
            "AUD" -> "AUD"
            "CAD" -> "CAD"
            "JPY" -> "JPY"
            "CHF" -> "CHF"
            "THB" -> "THB"
            "MYR" -> "MYR"
            else -> ""
        }
    }

    /**
     * Extracts account/card tails across 2..7 digit representations while avoiding 6+ digit UTR/Ref collisions:
     * - 5-7 digit tails (e.g. SBI `A/C 33020`, Amex `ending 10005`) normalize cleanly to their last 4 digits (`3020`, `0005`).
     * - 2-4 digit tails (`XX1234`, `X1690`, `X821`, `XX90`) are preserved as-is (`1234`, `1690`, `821`, `90`).
     */
    fun extractAccountTails(text: String): List<String> {
        return accountOrCardTailRegex.findAll(text)
            .mapNotNull { m ->
                val rawDigits = m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }
                when {
                    rawDigits.isEmpty() -> null
                    rawDigits.length > 4 -> rawDigits.takeLast(4)
                    else -> rawDigits
                }
            }
            .distinct()
            .toList()
    }

    private val sipInvestmentRegex = Regex(
        """(?i)\b(?:zerodha|coin\s+sip|coin\s+by\s+zerodha|groww\s*(?:mf|invest|sip|mutual)|kuvera|mf\s*central|mfcentral|indian\s+clearing\s+corp|iccl|bse\s*star(?:\s*mf)?|bsestarmf|nsemf|nse\s*clearing|cams\s*(?:mf|online)|kfintech|et\s*money|paytm\s*money|indmoney|upstox\s*mf|angel\s*(?:one\s*)?mf|mutual\s+fund|mf\s+sip|sip\s+(?:installment|instalment|debit|purchase|autopay|mandate|payment)|(?:autopay|mandate|nach|ach|otm)\b[^\n]{0,40}?\b(?:sip|mf|mutual\s+fund|amc)|parag\s+parikh|ppfas|nippon\s+india\s+mf|quant\s+mf|sbi\s+mf|hdfc\s+mf|icici\s+pru(?:dential)?\s+mf|axis\s+mf|kotak\s+mf|uti\s+mf|mirae\s+asset|motilal\s+oswal\s+mf|dsp\s+mf|tata\s+mf|aditya\s+birla\s+(?:sun\s+life\s+)?mf|absl\s+mf|bandhan\s+mf|edelweiss\s+mf|franklin\s+templeton|canara\s+robeco|sundaram\s+mf|invesco\s+mf|ppf\s+deposit|nps\s+trust)\b"""
    )

    private fun isSipInvestmentText(text: String): Boolean {
        return sipInvestmentRegex.containsMatchIn(text)
    }

    private fun isLoanEmiText(text: String): Boolean {
        return loanEmiBodyRegex.containsMatchIn(text)
    }

    // Indian Payment Gateway & POS Terminal Aggregator prefixes (stripped ONLY when followed by a sub-merchant!)
    private val paymentGatewaySubMerchantRegex = Regex(
        """(?i)^(?:razorpay(?:\s+software)?|rzp|payu(?:money|\s+payments)?|ccavenue|cca|cashfree|cf|billdesk|bd|juspay|paytm|pytm|phonepe|ppe|bharatpe|gpay|googlepay|pinelabs|pine\s+labs|pl|worldline|wl|ingenico|mswipe|ezetap|innoviti|paynearby|cybs|cybersource|stripe|amzn\s*mktp)\s*[*:/_-]+\s*(?=[A-Za-z0-9]{2,})"""
    )

    private val googleDescriptorRegex = Regex(
        """(?i)^google\s*[*_-]\s*(.+)$"""
    )

    private val googleProductSubnames = setOf(
        "cloud", "one", "play", "workspace", "ads", "domains", "fi", "store", "pay", "storage",
    )

    private val uppercaseAcronyms = setOf(
        "msrtc", "irctc", "msedcl", "pmpml", "bmrcl", "dmrc", "cmrl", "hmrl", "kmrl",
        "mmrda", "uts", "kfc", "pvr", "inox", "hp", "bp", "vi", "jio", "bsnl", "mtnl",
        "mgl", "igl", "mnl", "hpcl", "bpcl", "iocl", "nhai", "ihmcl", "lic", "aws",
        "emi", "sip", "atm", "ksrtc", "tsrtc", "apsrtc", "gsrtc", "upsrtc", "bmtc",
        "cesc", "uppcl", "tneb", "kseb", "bses", "bmc", "pmc", "pcmc", "a2b",
    )

    private val exactBrandCasing = mapOf(
        "dmart" to "DMart",
        "d mart" to "DMart",
        "googlecloud" to "Google Cloud",
        "youtube" to "YouTube",
        "bookmyshow" to "BookMyShow",
        "makemytrip" to "MakeMyTrip",
        "cleartrip" to "Cleartrip",
        "easemytrip" to "EaseMyTrip",
        "indiGo" to "IndiGo",
        "indigo" to "IndiGo",
        "airtel" to "Airtel",
        "phonepe" to "PhonePe",
        "paytm" to "Paytm",
        "bharatpe" to "BharatPe",
        "zepto" to "Zepto",
        "blinkit" to "Blinkit",
        "bigbasket" to "BigBasket",
        "instamart" to "Instamart",
        "jiomart" to "JioMart",
        "jiocinema" to "JioCinema",
        "jiofiber" to "JioFiber",
        "sonyliv" to "SonyLIV",
        "zee5" to "ZEE5",
        "pharmeasy" to "PharmEasy",
        "medplus" to "MedPlus",
        "netmeds" to "Netmeds",
        "lenskart" to "Lenskart",
        "firstcry" to "FirstCry",
        "nykaa" to "Nykaa",
        "myntra" to "Myntra",
        "flipkart" to "Flipkart",
        "ekart" to "Ekart",
        "onecard" to "OneCard",
        "openai" to "OpenAI",
        "chatgpt" to "ChatGPT",
        "github" to "GitHub",
        "icloud" to "iCloud",
        "mahametro" to "MahaMetro",
        "mahavitaran" to "Mahavitaran",
        "mahadiscom" to "Mahadiscom",
    )

    // Bank-masked UPI VPA suffixes (e.g. HDFC "*qr9x@ptys", "*7766@okbizaxis", "*9541@ybl", "*ABCD@ybl", "XX91ab@okaxis")
    private val maskedVpaSuffixRegex = Regex(
        """(?i)^(?:[*•]+[A-Za-z0-9._-]{1,12}(?:@[A-Za-z0-9._-]+)?|[xX]{2,6}[A-Za-z0-9]{2,6}@[A-Za-z0-9._-]+)$"""
    )

    // Unnamed machine QR VPAs (e.g. "paytmqr281005050101@paytm", "q987654321@ybl", "bharatpe.900123456@fbpe")
    private val machineQrVpaRegex = Regex(
        """(?i)^(?:paytmqr[a-z0-9._-]{4,}|paytm-[0-9a-z._-]{5,}|bharatpe[._-]?[0-9]{5,}[a-z0-9._-]*|gpay-[0-9]{6,}[a-z0-9._-]*|q[0-9]{7,}[a-z0-9._-]*)(?:@[a-z0-9._-]+)?$"""
    )

    private val genericPlaceholderParties = setOf(
        "your", "a/c", "ac", "acct", "account", "credit card", "debit card",
        "card", "upi", "bank", "self", "pos", "ecom", "e-com", "trf",
        "na", "n/a", "null", "none", "remitter",
        "refund", "reversal", "surcharge waiver", "fuel surcharge",
        "fuel surcharge waiver", "waiver", "cashback", "cash back",
    )

    private val genericExpensePlaceholderTitles = setOf(
        "upi card spend", "card spend", "upi payment", "bank / upi payment", "expense", "transaction",
        "investment / sip", "loan emi", "bank credit",
    )

    private val trailingEmiInstallmentRegex = Regex("""(?i)\s*\(\s*emi\s+\d+\s*/\s*\d+\s*\)\s*$""")

    fun isGenericExpensePlaceholderTitle(title: String): Boolean =
        title.trim().lowercase(Locale.ENGLISH) in genericExpensePlaceholderTitles

    data class HistoricalDebitRecall(
        val detectedType: String,
        val suggestedTitle: String,
        val suggestedCategoryId: Long? = null,
        val suggestedInvestmentId: Long? = null,
        val suggestedEmiLoanId: Long? = null,
    )

    fun formatStoredRawSms(sender: String, rawBody: String): String {
        val cleanBody = rawBody.trim()
        if (cleanBody.isEmpty()) return ""
        val cleanSender = sender.trim()
        return if (cleanSender.isNotEmpty() && !cleanBody.startsWith("Sender:", ignoreCase = true)) {
            "Sender: $cleanSender\n$cleanBody"
        } else {
            cleanBody
        }
    }

    fun splitStoredRawSms(stored: String): Pair<String, String> {
        val trimmed = stored.trim()
        if (trimmed.isEmpty()) return "" to ""
        if (trimmed.startsWith("Sender:", ignoreCase = true)) {
            val nl = trimmed.indexOf('\n')
            if (nl > 0) {
                val sender = trimmed.substring("Sender:".length, nl).trim()
                val body = trimmed.substring(nl + 1).trim()
                return sender to body
            }
        }
        return "" to trimmed
    }

    private fun extractRawPartyFromBody(
        trimmed: String,
        isDebit: Boolean,
        hasIciciMerchantCredited: Boolean = isDebit && iciciCounterpartyCreditedRegex.containsMatchIn(trimmed),
    ): String {
        return when {
            hasIciciMerchantCredited -> iciciCounterpartyCreditedRegex.find(trimmed)?.groupValues?.getOrNull(1).orEmpty()
            fastagTollPlazaRegex.containsMatchIn(trimmed) -> fastagTollPlazaRegex.find(trimmed)?.groupValues?.getOrNull(1).orEmpty()
            else -> pnbTrfLeadingRegex.find(trimmed)?.groupValues?.getOrNull(1)
                ?: sbiOrFedTransferToRegex.find(trimmed)?.groupValues?.getOrNull(1)
                ?: upiSlashMerchantRegex.find(trimmed)?.groupValues?.getOrNull(1)
                ?: upiHyphenMerchantRegex.find(trimmed)?.groupValues?.getOrNull(1)
                ?: mahaBankUtrTrailingPartyRegex.find(trimmed)?.groupValues?.getOrNull(1)
                ?: neftImpsHyphenPartyRegex.find(trimmed)?.groupValues?.getOrNull(1)
                ?: multilineToFromRegex.find(trimmed)?.groupValues?.getOrNull(1)
                ?: (if (isDebit) debitGeneralPartyRegex else creditGeneralPartyRegex).find(trimmed)?.groupValues?.getOrNull(1)
                ?: ""
        }
    }

    /**
     * Extracts a normalized, zero-bloat counterparty memory key from a raw SMS body (or stored `LedgerEntry.rawSms`)
     * so future payments to the exact same UPI VPA (including masked handles like `*qr9x@ptys` or QR codes like
     * `paytmqr...@paytm`) automatically recall the user's previous Category and custom Title.
     */
    fun extractCounterpartyMemoryKey(rawSmsOrBody: String, isDebit: Boolean = true): String {
        if (rawSmsOrBody.isBlank()) return ""
        val (_, fullBody) = splitStoredRawSms(rawSmsOrBody)
        val primaryLeg = fullBody.substringBefore("\n---\n").trim()
        if (primaryLeg.isEmpty()) return ""

        val rawParty = extractRawPartyFromBody(primaryLeg, isDebit = isDebit)
            .trim()
            .replace(leadingVpaUpiLabelRegex, "")
            .trim(' ', ',', ';', ':', '.')

        if (rawParty.isEmpty()) return ""
        val rawLower = rawParty.lowercase(Locale.ENGLISH)
        if (rawLower in genericPlaceholderParties) return ""

        if (rawLower.contains('@')) {
            val vpaToken = rawLower.substringBefore(' ').trim('(', ')', '[', ']', ',', ';', '.')
            if (vpaToken.length >= 4 && !vpaToken.endsWith(".com") && !vpaToken.endsWith(".in") && !vpaToken.endsWith(".org")) {
                return "vpa:$vpaToken"
            }
        }

        val cleaned = cleanMerchantName(rawParty)
        if (cleaned.isEmpty()) return ""
        return "mer:${cleaned.lowercase(Locale.ENGLISH)}"
    }

    fun extractVpaHandleForSearch(rawSmsOrBody: String): String {
        val key = extractCounterpartyMemoryKey(rawSmsOrBody, isDebit = true)
        return if (key.startsWith("vpa:")) key.removePrefix("vpa:") else ""
    }

    /**
     * Extracts clean counterparty search tokens (VPA handle and/or cleaned merchant brand) from `rawSms`
     * so renamed SMS transactions (e.g. "Amazon" -> "USB Cable") remain 100% searchable by merchant or VPA
     * without polluting `merchantOrPerson` / `📍 Place` tags or indexing SMS boilerplate footers.
     */
    fun extractSearchTokensFromRawSms(rawSmsOrBody: String, isDebit: Boolean = true): String {
        val key = extractCounterpartyMemoryKey(rawSmsOrBody, isDebit = isDebit)
        if (key.isEmpty()) return ""
        return when {
            key.startsWith("vpa:") -> {
                val vpa = key.removePrefix("vpa:")
                val cleaned = cleanMerchantName(vpa).lowercase(Locale.ENGLISH)
                if (cleaned.isNotEmpty() && !vpa.contains(cleaned)) "$vpa $cleaned" else vpa
            }
            key.startsWith("mer:") -> key.removePrefix("mer:")
            else -> ""
        }
    }

    private fun matchesCounterpartyMemoryKey(
        entry: LedgerEntry,
        targetKey: String,
        expectDebit: Boolean = true,
    ): Boolean {
        if (targetKey.isEmpty()) return false
        val directionMatches = if (expectDebit) {
            entry.type == EntryType.EXPENSE ||
                entry.type == EntryType.INVEST_BUY ||
                entry.type == EntryType.LOAN_EMI_PAYMENT
        } else {
            entry.type == EntryType.INCOME
        }
        if (!directionMatches) return false

        if (entry.rawSms.isNotBlank()) {
            val entryKey = extractCounterpartyMemoryKey(entry.rawSms, isDebit = expectDebit)
            if (entryKey == targetKey) return true
        }
        if (expectDebit && targetKey.startsWith("mer:") && entry.merchantOrPerson.isNotBlank()) {
            val merLower = entry.merchantOrPerson.trim().lowercase(Locale.ENGLISH)
            if ("mer:$merLower" == targetKey) return true
        }
        return false
    }

    private fun cleanRecalledTitle(
        pastTitle: String,
        foreignAmountDisplay: String,
        fallback: String,
        stripEmiSuffix: Boolean = false,
    ): String {
        val raw = if (stripEmiSuffix) {
            pastTitle.replace(trailingEmiInstallmentRegex, "").trim()
        } else {
            pastTitle.trim()
        }
        val parsedTags = TitleTagParser.extract(raw)
        val cleanBase = when {
            parsedTags.cleanTitle.isNotBlank() && parsedTags.place.isNotBlank() ->
                "${parsedTags.cleanTitle} @ ${parsedTags.place}"
            parsedTags.cleanTitle.isNotBlank() -> parsedTags.cleanTitle
            else -> raw
        }.trim()

        if (cleanBase.isEmpty() || isGenericExpensePlaceholderTitle(cleanBase)) {
            return fallback
        }
        return if (foreignAmountDisplay.isNotBlank()) {
            "$cleanBase ($foreignAmountDisplay)"
        } else {
            cleanBase
        }
    }

    data class IndexedEntry(val orderIdx: Int, val entry: LedgerEntry)

    data class CategorizedExpenseProbe(
        val categoryId: Long,
        val titleLower: String,
        val merchantLower: String,
    )

    /**
     * Transient single-pass `O(N)` in-memory counterparty index built once per SMS sync or PDF import batch.
     * Preserves Tally's `rawSms`-only persistent VPA memory invariant and exact newest-first tie-breaking.
     */
    class CounterpartyMemoryIndex internal constructor(
        private val debitByKey: Map<String, List<IndexedEntry>>,
        private val creditByKey: Map<String, List<IndexedEntry>>,
        internal val categorizedExpenses: List<CategorizedExpenseProbe>,
        val isEmpty: Boolean,
    ) {
        internal fun debitCandidates(key: String): List<IndexedEntry> = debitByKey[key].orEmpty()
        internal fun creditCandidates(key: String): List<IndexedEntry> = creditByKey[key].orEmpty()
    }

    fun buildCounterpartyMemoryIndex(pastEntries: List<LedgerEntry>): CounterpartyMemoryIndex {
        if (pastEntries.isEmpty()) {
            return CounterpartyMemoryIndex(emptyMap(), emptyMap(), emptyList(), isEmpty = true)
        }
        val debitMap = HashMap<String, MutableList<IndexedEntry>>()
        val creditMap = HashMap<String, MutableList<IndexedEntry>>()
        val catExpenses = ArrayList<CategorizedExpenseProbe>()

        for (idx in pastEntries.indices) {
            val e = pastEntries[idx]
            when (e.type) {
                EntryType.EXPENSE, EntryType.INVEST_BUY, EntryType.LOAN_EMI_PAYMENT -> {
                    val indexed = IndexedEntry(idx, e)
                    var primaryKey = ""
                    if (e.rawSms.isNotBlank()) {
                        primaryKey = extractCounterpartyMemoryKey(e.rawSms, isDebit = true)
                        if (primaryKey.isNotEmpty()) {
                            debitMap.getOrPut(primaryKey) { ArrayList(2) }.add(indexed)
                        }
                    }
                    if (e.merchantOrPerson.isNotBlank()) {
                        val merKey = "mer:${e.merchantOrPerson.trim().lowercase(Locale.ENGLISH)}"
                        if (merKey != primaryKey) {
                            debitMap.getOrPut(merKey) { ArrayList(2) }.add(indexed)
                        }
                    }
                    if (e.type == EntryType.EXPENSE && e.categoryId != null) {
                        catExpenses.add(
                            CategorizedExpenseProbe(
                                categoryId = e.categoryId,
                                titleLower = e.title.lowercase(Locale.ENGLISH),
                                merchantLower = e.merchantOrPerson.lowercase(Locale.ENGLISH),
                            )
                        )
                    }
                }
                EntryType.INCOME -> {
                    if (e.rawSms.isNotBlank()) {
                        val ck = extractCounterpartyMemoryKey(e.rawSms, isDebit = false)
                        if (ck.isNotEmpty()) {
                            creditMap.getOrPut(ck) { ArrayList(2) }.add(IndexedEntry(idx, e))
                        }
                    }
                }
            }
        }
        return CounterpartyMemoryIndex(debitMap, creditMap, catExpenses, isEmpty = false)
    }

    fun recallHistoricalDebit(
        parsed: ParsedIndianSms,
        pastEntries: List<LedgerEntry>,
        categories: List<Category>,
        activeInvestmentIds: Set<Long>,
        activeLoanIds: Set<Long>,
        memoryIndex: CounterpartyMemoryIndex? = null,
    ): HistoricalDebitRecall? {
        val isDebitType = parsed.detectedType == EntryType.EXPENSE ||
            parsed.detectedType == EntryType.INVEST_BUY ||
            parsed.detectedType == EntryType.LOAN_EMI_PAYMENT
        if (!isDebitType || (memoryIndex?.isEmpty ?: pastEntries.isEmpty())) return null

        val isKnownRetail = parsed.merchant.isNotBlank() && matchesKnownRetailMerchant(parsed.merchant)
        val incomingKey = extractCounterpartyMemoryKey(parsed.rawBody, isDebit = true)
        if (incomingKey.isEmpty()) return null

        fun isEligible(e: LedgerEntry): Boolean = when (e.type) {
            EntryType.INVEST_BUY -> !isKnownRetail && !parsed.isCreditCardHint && e.investmentId != null && e.investmentId in activeInvestmentIds
            EntryType.LOAN_EMI_PAYMENT -> !isKnownRetail && e.emiLoanId != null && e.emiLoanId in activeLoanIds
            EntryType.EXPENSE -> true
            else -> false
        }

        val matchedPast = if (memoryIndex != null) {
            memoryIndex.debitCandidates(incomingKey).firstOrNull { isEligible(it.entry) }?.entry
        } else {
            pastEntries.firstOrNull { e ->
                matchesCounterpartyMemoryKey(e, incomingKey, expectDebit = true) && isEligible(e)
            }
        } ?: return null

        return when (matchedPast.type) {
            EntryType.INVEST_BUY -> HistoricalDebitRecall(
                detectedType = EntryType.INVEST_BUY,
                suggestedTitle = cleanRecalledTitle(matchedPast.title, parsed.foreignAmountDisplay, parsed.suggestedTitle),
                suggestedInvestmentId = matchedPast.investmentId,
            )
            EntryType.LOAN_EMI_PAYMENT -> HistoricalDebitRecall(
                detectedType = EntryType.LOAN_EMI_PAYMENT,
                suggestedTitle = cleanRecalledTitle(
                    matchedPast.title,
                    parsed.foreignAmountDisplay,
                    parsed.suggestedTitle,
                    stripEmiSuffix = true,
                ),
                suggestedEmiLoanId = matchedPast.emiLoanId,
            )
            EntryType.EXPENSE -> {
                val recalledTitle = if (isKnownRetail) {
                    parsed.suggestedTitle
                } else {
                    cleanRecalledTitle(matchedPast.title, parsed.foreignAmountDisplay, parsed.suggestedTitle)
                }
                val validCatId = matchedPast.categoryId?.takeIf { cid -> categories.any { it.id == cid } }
                HistoricalDebitRecall(
                    detectedType = EntryType.EXPENSE,
                    suggestedTitle = recalledTitle,
                    suggestedCategoryId = validCatId,
                )
            }
            else -> null
        }
    }

    fun suggestHistoricalIncomeTitle(
        parsed: ParsedIndianSms,
        pastEntries: List<LedgerEntry>,
        memoryIndex: CounterpartyMemoryIndex? = null,
    ): String {
        if (parsed.detectedType != EntryType.INCOME || (memoryIndex?.isEmpty ?: pastEntries.isEmpty())) return parsed.suggestedTitle
        if (parsed.isCreditCardHint || isRefundLikeTitle(parsed.suggestedTitle) || isRefundOrWaiverBody(parsed.rawBody)) {
            return parsed.suggestedTitle
        }
        val isGenericIncomeTitle = parsed.suggestedTitle == "Bank Credit" || parsed.suggestedTitle.startsWith("From ")
        if (!isGenericIncomeTitle) return parsed.suggestedTitle

        val creditKey = extractCounterpartyMemoryKey(parsed.rawBody, isDebit = false)
        if (creditKey.isEmpty()) return parsed.suggestedTitle

        val matchedPast = if (memoryIndex != null) {
            memoryIndex.creditCandidates(creditKey).firstOrNull { (_, e) ->
                e.incomeStreamId != null && e.categoryId == null && !isRefundLikeTitle(e.title)
            }?.entry
        } else {
            pastEntries.firstOrNull { e ->
                e.type == EntryType.INCOME &&
                    e.incomeStreamId != null &&
                    e.categoryId == null &&
                    !isRefundLikeTitle(e.title) &&
                    matchesCounterpartyMemoryKey(e, creditKey, expectDebit = false)
            }
        } ?: return parsed.suggestedTitle

        val clean = matchedPast.title.trim()
        return if (clean.isNotEmpty() && !isGenericExpensePlaceholderTitle(clean)) clean else parsed.suggestedTitle
    }

    fun suggestHistoricalTitle(
        parsed: ParsedIndianSms,
        pastEntries: List<LedgerEntry>,
        memoryIndex: CounterpartyMemoryIndex? = null,
    ): String {
        if (parsed.detectedType != EntryType.EXPENSE || (memoryIndex?.isEmpty ?: pastEntries.isEmpty())) return parsed.suggestedTitle
        // Keep canonical brand titles for known big multi-category merchants (e.g. Amazon, Flipkart, DMart)
        // so buying "USB Cable" once on Amazon doesn't title every future Amazon order "USB Cable".
        if (parsed.merchant.isNotBlank() && matchesKnownRetailMerchant(parsed.merchant)) {
            return parsed.suggestedTitle
        }
        val incomingKey = extractCounterpartyMemoryKey(parsed.rawBody, isDebit = true)
        if (incomingKey.isEmpty()) return parsed.suggestedTitle

        val matchedPast = if (memoryIndex != null) {
            memoryIndex.debitCandidates(incomingKey).firstOrNull { it.entry.type == EntryType.EXPENSE }?.entry
        } else {
            pastEntries.firstOrNull { e ->
                e.type == EntryType.EXPENSE && matchesCounterpartyMemoryKey(e, incomingKey, expectDebit = true)
            }
        } ?: return parsed.suggestedTitle

        return cleanRecalledTitle(matchedPast.title, parsed.foreignAmountDisplay, parsed.suggestedTitle)
    }

    fun cleanMerchantName(raw: String): String {
        if (raw.isBlank()) return ""
        val preTrimmed = raw.trim()
            .replace(leadingVpaUpiSpaceRegex, "")
            .trim(' ', ',', ';', ':', '.')
        // Reject bank-masked VPA suffixes ("*qr9x@ptys", "*7766@okbizaxis", "*ABCD@ybl") & machine QR handles ("paytmqr...@paytm")
        if (maskedVpaSuffixRegex.matches(preTrimmed) || machineQrVpaRegex.matches(preTrimmed)) {
            return ""
        }
        var s = raw.trim()
            .substringBefore("@") // strip UPI VPA domain (@okaxis, @ybl, @oksbi, @paytm)
            .replace(leadingRailDelimiterPrefixRegex, "")
            .replace(leadingRailSpacePrefixRegex, "")

        // Handle "APPLE.COM/BILL" -> "Apple" before domain/slash stripping
        if (appleBillDescriptorRegex.matches(s.trim())) {
            return "Apple"
        }

        // Handle "GOOGLE *YouTube" -> "YouTube" vs "GOOGLE *CLOUD" -> "Google Cloud"
        val googleMatch = googleDescriptorRegex.find(s)
        if (googleMatch != null) {
            val sub = googleMatch.groupValues[1].trim()
            if (sub.isNotEmpty()) {
                val subLower = sub.lowercase(Locale.ENGLISH)
                s = when {
                    subLower.startsWith("google ") -> sub
                    subLower in googleProductSubnames ->
                        "Google ${subLower.replaceFirstChar { ch -> ch.titlecase(Locale.ENGLISH) }}"
                    else -> sub
                }
            }
        } else {
            // Strip Indian payment-gateway & POS prefixes ONLY when followed by a sub-merchant (e.g. "RAZORPAY*BLINKIT" -> "BLINKIT")
            val stripped = s.replace(paymentGatewaySubMerchantRegex, "").trim()
            if (stripped.any { it.isLetter() }) {
                s = stripped
            }
        }

        s = s
            // Strip leading URL scheme / www. and trailing domain TLDs (.com, .co.in, .in, .org, .net)
            .replace(leadingWwwUrlRegex, "")
            .replace(trailingDomainTldRegex, "")
            // Strip Indian bank P2P/firm honorifics ("MR ", "MRS ", "SHRI ", "SMT ", "M/S ")
            .replace(leadingHonorificRegex, "")
            // Strip trailing IFSC or numeric mobile/order suffix on UPI/NEFT strings (e.g. "BENEFICIARY/HDFC0001234", "MYNTRA-9988776655")
            .replace(trailingSlashIfscRegex, "")
            .replace(trailingHyphenOrderDigitsRegex, "")
            // Strip corporate suffixes and trailing POS city+country tags ("MUMBAI IN", "PUNE IN", "BANGALORE IN")
            .replace(corporateAndPosCitySuffixRegex, "")
            .replace(trailingIndiaWordRegex, "")
            .replace('_', ' ')
            .replace('*', ' ')
            .replace(multiWhitespaceRegex, " ")
            .trim(' ', '-', '/', ',', ';', ':', '.')

        val sLower = s.lowercase(Locale.ENGLISH)
        if (sLower in genericPlaceholderParties) {
            return ""
        }
        // Masked numeric QR handles like "*7766@okbizaxis" or "*5646@ybl" leave only digits ("7766") — not a merchant name!
        if (s.none { it.isLetter() }) {
            return ""
        }
        // Bank internal UPI reversal codes like "UPI 22102026 600100200306 RET A100"
        if (internalUpiReversalCodeRegex.containsMatchIn(s)) {
            return ""
        }

        // Exact single/multi-word brand casing check first (e.g. "GOOGLECLOUD" -> "Google Cloud", "DMART" -> "DMart")
        exactBrandCasing[sLower]?.let { return it }

        if (s.length >= 2 && s.any { it.isLetter() } && (s == s.uppercase(Locale.ENGLISH) || s == sLower)) {
            s = sLower.split(" ").joinToString(" ") { word ->
                exactBrandCasing[word]
                    ?: if (word in uppercaseAcronyms) word.uppercase(Locale.ENGLISH)
                    else word.replaceFirstChar { ch -> ch.titlecase(Locale.ENGLISH) }
            }
        }
        return s.take(36)
    }

    private fun buildSuggestedTitle(
        detectedType: String,
        cleanMerchant: String,
        lowerBody: String,
        isCreditCardHint: Boolean,
    ): String {
        return when (detectedType) {
            EntryType.CARD_BILL_PAYMENT -> "Credit Card Bill Payment"
            EntryType.INVEST_BUY -> cleanMerchant.ifBlank { "Investment / SIP" }
            EntryType.LOAN_EMI_PAYMENT -> if (cleanMerchant.isNotBlank()) "$cleanMerchant EMI" else "Loan EMI"
            EntryType.INCOME -> when {
                lowerBody.contains("surcharge") && (lowerBody.contains("waiv") || lowerBody.contains("revers") || lowerBody.contains("refund")) ->
                    "Fuel Surcharge Waiver"
                lowerBody.contains("cashback") || lowerBody.contains("cash back") ->
                    if (cleanMerchant.isNotBlank()) "Cashback · $cleanMerchant"
                    else if (isCreditCardHint) "Card Cashback"
                    else "Cashback"
                lowerBody.contains("refund") || lowerBody.contains("reversal") || lowerBody.contains("reversed") ||
                    lowerBody.contains("chargeback") ||
                    upiRetCradjRevCodeRegex.containsMatchIn(lowerBody) ->
                    if (cleanMerchant.isNotBlank()) "Refund · $cleanMerchant"
                    else if (isCreditCardHint) "Card Refund / Reversal"
                    else "UPI Reversal / Refund"
                lowerBody.contains("salary") || lowerBody.contains("payroll") ->
                    cleanMerchant.takeIf { it.isNotBlank() }?.let { "Salary · $it" } ?: "Salary Credit"
                lowerBody.contains("dividend") ->
                    if (cleanMerchant.isNotBlank()) "Dividend · $cleanMerchant" else "Dividend"
                lowerBody.contains("interest") -> "Bank Interest Credit"
                isCreditCardHint ->
                    if (cleanMerchant.isNotBlank()) "Card Credit · $cleanMerchant" else "Card Credit"
                cleanMerchant.isNotBlank() -> "From $cleanMerchant"
                else -> "Bank Credit"
            }
            else -> when {
                lowerBody.contains("atm") && (lowerBody.contains("withdrawn") || lowerBody.contains("withdrawal") || lowerBody.contains("txn of")) ->
                    "ATM Cash Withdrawal"
                lowerBody.contains("cheque") && lowerBody.contains("self") -> "Self Cheque Withdrawal"
                cleanMerchant.isNotBlank() -> cleanMerchant
                isCreditCardHint && lowerBody.contains("upi") -> "UPI Card Spend"
                isCreditCardHint -> "Card Spend"
                lowerBody.contains("upi") -> "UPI Payment"
                else -> "Bank / UPI Payment"
            }
        }
    }

    private fun extractEpochDayFromBody(body: String, fallbackDate: LocalDate): Long {
        for (m in dateTokenRegex.findAll(body)) {
            var token = m.groupValues[1].trim()
            if (token.length >= 2 && token[0].isDigit() && !token[1].isDigit()) {
                token = "0$token"
            }
            val fmt = selectDateFormatter(token) ?: continue
            val parsed = runCatching { LocalDate.parse(token, fmt) }.getOrNull()
            if (parsed != null) {
                val daysDiff = kotlin.math.abs(parsed.toEpochDay() - fallbackDate.toEpochDay())
                if (daysDiff <= 370L) {
                    return parsed.toEpochDay()
                }
            }
        }
        // Fallback for yearless day-month format (e.g. HDFC RuPay CC UPI "On 26-11", "On 04-12")
        val ymMatch = yearlessDayMonthRegex.find(body)
        if (ymMatch != null) {
            val day = ymMatch.groupValues[1].toIntOrNull()
            val month = ymMatch.groupValues[2].toIntOrNull()
            if (day != null && month != null && month in 1..12 && day in 1..31) {
                val sameYear = runCatching { LocalDate.of(fallbackDate.year, month, day) }.getOrNull()
                if (sameYear != null) {
                    val resolved = if (sameYear.toEpochDay() - fallbackDate.toEpochDay() > 30L) {
                        runCatching { LocalDate.of(fallbackDate.year - 1, month, day) }.getOrDefault(sameYear)
                    } else sameYear
                    return resolved.toEpochDay()
                }
            }
        }
        return fallbackDate.toEpochDay()
    }

    fun buildDeterministicSmsKey(
        senderCore: String,
        amountMinor: Long,
        detectedType: String,
        referenceId: String,
        smsTimestampMillis: Long,
        normalizedBody: String,
    ): String {
        if (referenceId.length >= 8) {
            return "ref:${senderCore}:${detectedType}:${amountMinor}:${referenceId.uppercase(Locale.ENGLISH)}"
        }
        val bucket = smsTimestampMillis / 300_000L
        val compactBody = normalizedBody.lowercase(Locale.ENGLISH).replace(multiWhitespaceRegex, " ")
        val md = MessageDigest.getInstance("SHA-256")
        val hashHex = md.digest(compactBody.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return "fp:${senderCore}:${detectedType}:${amountMinor}:${bucket}:${hashHex}"
    }

    /**
     * Evaluates the 5 non-blocking Tier-3 optional enrichment signals on top of the 3 mandatory core pillars:
     * 1) Verified Indian financial institution in DLT registry
     * 2) Account / Card tail digits extracted
     * 3) Reference / UTR / RRN extracted
     * 4) Named counterparty/merchant OR paired transfer/card-bill route
     * 5) Explicit balance/limit snapshot OR explicit transaction date in SMS body
     */
    fun assessParsedSms(parsed: ParsedIndianSms): SmsReviewAssessment = computeAssessment(
        rawSender = parsed.sender,
        rawBody = parsed.rawBody,
        detectedType = parsed.detectedType,
        accountLast4 = parsed.accountLast4,
        targetAccountLast4 = parsed.targetAccountLast4,
        merchant = parsed.merchant,
        referenceId = parsed.referenceId,
        reportedAvlBalanceMinor = parsed.reportedAvlBalanceMinor,
        reportedAvlLimitMinor = parsed.reportedAvlLimitMinor,
    )

    fun assessPendingSms(item: PendingSmsItem): SmsReviewAssessment = computeAssessment(
        rawSender = item.sender,
        rawBody = item.rawBody,
        detectedType = item.detectedType,
        accountLast4 = item.accountLast4,
        targetAccountLast4 = item.targetAccountLast4,
        merchant = item.merchant,
        referenceId = item.referenceId,
        reportedAvlBalanceMinor = item.reportedAvlBalanceMinor,
        reportedAvlLimitMinor = item.reportedAvlLimitMinor,
    )

    private fun computeAssessment(
        rawSender: String,
        rawBody: String,
        detectedType: String,
        accountLast4: String,
        targetAccountLast4: String,
        merchant: String,
        referenceId: String,
        reportedAvlBalanceMinor: Long?,
        reportedAvlLimitMinor: Long?,
    ): SmsReviewAssessment {
        val analysis = IndianFinancialSenders.analyze(rawSender)
        val isPaired = rawBody.contains("\n---\n")
        val hasKnownInst = analysis.institution != null
        val hasTail = accountLast4.isNotBlank() || targetAccountLast4.isNotBlank()
        val hasRef = referenceId.isNotBlank()
        val hasPartyOrRoute = merchant.isNotBlank() ||
            isPaired ||
            detectedType == EntryType.CARD_BILL_PAYMENT ||
            detectedType == EntryType.ACCOUNT_TRANSFER
        val hasBalOrBodyDate = reportedAvlBalanceMinor != null ||
            reportedAvlLimitMinor != null ||
            dateTokenRegex.containsMatchIn(rawBody) ||
            yearlessDayMonthRegex.containsMatchIn(rawBody)

        var signals = 0
        if (hasKnownInst) signals++
        if (hasTail) signals++
        if (hasRef) signals++
        if (hasPartyOrRoute) signals++
        if (hasBalOrBodyDate) signals++

        val tier = when {
            isPaired || signals >= 4 -> SmsConfidenceTier.VERIFIED
            signals == 3 -> SmsConfidenceTier.HIGH
            else -> SmsConfidenceTier.BASIC
        }
        return SmsReviewAssessment(
            senderCore = analysis.core,
            institutionName = analysis.institution?.canonicalName.orEmpty(),
            isKnownInstitution = hasKnownInst,
            isPairedTwoSms = isPaired,
            signalCount = signals,
            tier = tier,
        )
    }

    // ---------- Gate 6: Strict Instrument-Aware Account, Category & Stream Matching ----------

    fun matchAccountForSms(
        last4: String,
        isCreditCardHint: Boolean,
        accounts: List<Account>,
        defaultLiquidAccountId: Long? = null,
        senderCore: String = "",
        rawBody: String = "",
        isDebitCardSpend: Boolean = false,
    ): Account? {
        val active = accounts.filter { !it.archived }
        if (active.isEmpty()) return null

        val kindFiltered = if (isCreditCardHint) {
            active.filter { it.kind == AccountKind.CREDIT_CARD }
        } else {
            active.filter { AccountKind.isLiquid(it.kind) }
        }

        // Strict instrument lock:
        // - If SMS explicitly says "Debit Card" (isDebitCardSpend), NEVER match a Credit Card even on last4 collision!
        // - If SMS explicitly says "Credit Card" / Avl Limit / Card-only issuer (isCreditCardHint), NEVER match a Bank Account!
        val candidatePoolForExact = when {
            isDebitCardSpend || isCreditCardHint -> kindFiltered
            else -> active
        }

        if (last4.isNotBlank()) {
            val normalizedTail4 = last4.takeLast(4)
            // 1. Exact 4-digit match within eligible instrument pool
            if (normalizedTail4.length == 4) {
                val exact = candidatePoolForExact.filter { it.last4Digits == normalizedTail4 }
                if (exact.size == 1) return exact.first()
                if (exact.size > 1) {
                    val inst = IndianFinancialSenders.lookupInstitution(senderCore)
                    if (inst != null) {
                        exact.firstOrNull { acc ->
                            inst.brandKeywords.any { kw -> acc.name.lowercase(Locale.ENGLISH).contains(kw) }
                        }?.let { return it }
                    }
                    return exact.first()
                }
            }
            // 2. 2-to-3 digit suffix match (e.g. SBI "A/C X821", RBL "ending XX11", HSBC "ending XX90")
            if (last4.length in 2..3) {
                val suffixMatches = kindFiltered.filter { it.last4Digits.length >= last4.length && it.last4Digits.endsWith(last4) }
                if (suffixMatches.size == 1) return suffixMatches.first()
            }
            // 3. Debit Card plastic number -> Parent Bank Account bridge (or unlinked single bank account matching institution)
            val inst = IndianFinancialSenders.lookupInstitution(senderCore)
            if (inst != null) {
                val brandMatches = kindFiltered.filter { acc ->
                    val nameLower = acc.name.lowercase(Locale.ENGLISH)
                    inst.brandKeywords.any { kw -> nameLower.contains(kw) } &&
                        (isDebitCardSpend || acc.last4Digits.isBlank())
                }
                if (brandMatches.size == 1) return brandMatches.first()
            }
            return null
        }

        // 4. When SMS omitted last4 altogether: match by verified sender institution brand first
        val inst = IndianFinancialSenders.lookupInstitution(senderCore)
        if (inst != null) {
            val brandMatches = kindFiltered.filter { acc ->
                val nameLower = acc.name.lowercase(Locale.ENGLISH)
                inst.brandKeywords.any { kw -> nameLower.contains(kw) }
            }
            if (brandMatches.size == 1) return brandMatches.first()
        }

        if (kindFiltered.size == 1) return kindFiltered.first()
        if (!isCreditCardHint && defaultLiquidAccountId != null) {
            return kindFiltered.firstOrNull { it.id == defaultLiquidAccountId }
        }
        return null
    }

    fun matchesKnownRetailMerchant(text: String): Boolean {
        if (text.isBlank()) return false
        val probe = text.lowercase(Locale.ENGLISH)
        return matchCategoryBucket(probe) != null
    }

    private fun matchCategoryBucket(probe: String): CatBucket? {
        if (probe.isBlank()) return null
        return when {
            containsAnyWordBounded(probe, groceryKeywords) -> CatBucket.GROCERY
            containsAnyWordBounded(probe, foodKeywords) -> CatBucket.FOOD
            containsAnyWordBounded(probe, transportKeywords) -> CatBucket.TRANSPORT
            containsAnyWordBounded(probe, subscriptionAndCloudKeywords) -> CatBucket.SUBSCRIPTIONS_AND_BILLS
            containsAnyWordBounded(probe, billKeywords) -> CatBucket.BILLS
            containsAnyWordBounded(probe, healthKeywords) -> CatBucket.HEALTH
            containsAnyWordBounded(probe, entertainmentKeywords) -> CatBucket.ENTERTAINMENT
            containsAnyWordBounded(probe, shoppingKeywords) -> CatBucket.SHOPPING
            else -> null
        }
    }

    fun suggestCategoryId(
        merchant: String,
        title: String,
        rawBody: String,
        categories: List<Category>,
        pastEntries: List<LedgerEntry>,
        memoryIndex: CounterpartyMemoryIndex? = null,
    ): Long? {
        if (categories.isEmpty()) return null
        val hasPast = if (memoryIndex != null) !memoryIndex.isEmpty else pastEntries.isNotEmpty()

        // 1. Exact UPI VPA / counterparty handle memory from past confirmed SMS entries (handles masked VPAs like "*qr9x@ptys"!)
        if (rawBody.isNotBlank() && hasPast) {
            val incomingKey = extractCounterpartyMemoryKey(rawBody, isDebit = true)
            if (incomingKey.isNotEmpty()) {
                val byHandle = if (memoryIndex != null) {
                    memoryIndex.debitCandidates(incomingKey).firstOrNull { (_, e) ->
                        e.type == EntryType.EXPENSE && e.categoryId != null
                    }?.entry
                } else {
                    pastEntries.firstOrNull { e ->
                        e.type == EntryType.EXPENSE &&
                            e.categoryId != null &&
                            matchesCounterpartyMemoryKey(e, incomingKey, expectDebit = true)
                    }
                }
                if (byHandle?.categoryId != null && categories.any { it.id == byHandle.categoryId }) {
                    return byHandle.categoryId
                }
            }
        }

        // 2. Merchant / Title history match across manual & SMS entries
        val cleanM = merchant.trim().lowercase(Locale.ENGLISH)
        if (cleanM.length >= 3 && hasPast) {
            val historicalCatId = if (memoryIndex != null) {
                memoryIndex.categorizedExpenses.firstOrNull { p ->
                    p.merchantLower == cleanM || p.titleLower == cleanM || p.titleLower.contains(cleanM)
                }?.categoryId
            } else {
                pastEntries.firstOrNull { e ->
                    e.type == EntryType.EXPENSE &&
                        e.categoryId != null &&
                        (e.merchantOrPerson.equals(cleanM, ignoreCase = true) ||
                            e.title.equals(cleanM, ignoreCase = true) ||
                            e.title.contains(cleanM, ignoreCase = true))
                }?.categoryId
            }
            if (historicalCatId != null && categories.any { it.id == historicalCatId }) {
                return historicalCatId
            }
        }

        // Probe extracted merchant + title FIRST (so e.g. "Paid to MSRTC via Amazon Pay" categorizes as MSRTC -> Transport, not Amazon -> Shopping!)
        val primaryProbe = "$merchant $title".lowercase(Locale.ENGLISH)
        val targetBucket = matchCategoryBucket(primaryProbe)
            ?: matchCategoryBucket(rawBody.lowercase(Locale.ENGLISH))

        if (targetBucket != null) {
            for (hint in targetBucket.categoryHints) {
                val matched = categories.firstOrNull { cat ->
                    cat.name.lowercase(Locale.ENGLISH).contains(hint)
                }
                if (matched != null) return matched.id
            }
        }

        return categories.firstOrNull()?.id
    }

    /**
     * Auto-selects an Expense Category for a Refund (never leaves category blank unless user has 0 categories):
     * 1) Matches credit counterparty handle/merchant against past confirmed Refunds OR past Expenses to that merchant/VPA.
     * 2) Falls back to [suggestCategoryId] (title/merchant history -> 300+ Indian merchant dictionary -> first category).
     */
    fun suggestRefundCategoryId(
        merchant: String,
        title: String,
        rawBody: String,
        categories: List<Category>,
        pastEntries: List<LedgerEntry>,
        memoryIndex: CounterpartyMemoryIndex? = null,
    ): Long? {
        if (categories.isEmpty()) return null
        val hasPast = if (memoryIndex != null) !memoryIndex.isEmpty else pastEntries.isNotEmpty()

        if (rawBody.isNotBlank() && hasPast) {
            val creditKey = extractCounterpartyMemoryKey(rawBody, isDebit = false)
            if (creditKey.isNotEmpty()) {
                val byHandle = if (memoryIndex != null) {
                    val bestCredit = memoryIndex.creditCandidates(creditKey).firstOrNull { (_, e) ->
                        e.categoryId != null && e.incomeStreamId == null
                    }
                    val bestDebit = memoryIndex.debitCandidates(creditKey).firstOrNull { (_, e) ->
                        e.type == EntryType.EXPENSE && e.categoryId != null
                    }
                    when {
                        bestCredit != null && bestDebit != null ->
                            if (bestCredit.orderIdx <= bestDebit.orderIdx) bestCredit.entry else bestDebit.entry
                        bestCredit != null -> bestCredit.entry
                        else -> bestDebit?.entry
                    }
                } else {
                    pastEntries.firstOrNull { e ->
                        e.categoryId != null && (
                            (e.type == EntryType.INCOME && e.incomeStreamId == null && matchesCounterpartyMemoryKey(e, creditKey, expectDebit = false)) ||
                                (e.type == EntryType.EXPENSE && matchesCounterpartyMemoryKey(e, creditKey, expectDebit = true))
                            )
                    }
                }
                if (byHandle?.categoryId != null && categories.any { it.id == byHandle.categoryId }) {
                    return byHandle.categoryId
                }
            }
        }

        // Also match clean merchant/title words against past Expenses (e.g. "Refund · Amazon" -> "Amazon" -> Shopping)
        val cleanProbe = title
            .replace(refundProbeStripWordsRegex, " ")
            .replace('·', ' ')
            .trim()
        return suggestCategoryId(
            merchant = merchant.ifBlank { cleanProbe },
            title = title,
            rawBody = rawBody,
            categories = categories,
            pastEntries = pastEntries,
            memoryIndex = memoryIndex,
        )
    }

    fun suggestIncomeStreamId(
        title: String,
        rawBody: String,
        streams: List<IncomeStream>,
        isCreditCardHint: Boolean = false,
        pastEntries: List<LedgerEntry> = emptyList(),
        memoryIndex: CounterpartyMemoryIndex? = null,
    ): Long? {
        // Credit Card refunds/waivers/cashback reduce card liability and are NEVER an Earned Income Stream.
        if (isCreditCardHint) return null
        // Bank/UPI merchant refunds & reversals restore bank balance without inflating Earned Monthly Income.
        if (isRefundLikeTitle(title) || isRefundOrWaiverBody(rawBody)) return null
        if (streams.isEmpty()) return null
        val hasPast = if (memoryIndex != null) !memoryIndex.isEmpty else pastEntries.isNotEmpty()

        // Strictly same-direction Credit-to-Credit stream memory from past confirmed non-refund Income entries
        if (rawBody.isNotBlank() && hasPast) {
            val creditKey = extractCounterpartyMemoryKey(rawBody, isDebit = false)
            if (creditKey.isNotEmpty()) {
                val byHandle = if (memoryIndex != null) {
                    memoryIndex.creditCandidates(creditKey).firstOrNull { (_, e) ->
                        e.incomeStreamId != null && e.categoryId == null && !isRefundLikeTitle(e.title)
                    }?.entry
                } else {
                    pastEntries.firstOrNull { e ->
                        e.type == EntryType.INCOME &&
                            e.incomeStreamId != null &&
                            e.categoryId == null &&
                            !isRefundLikeTitle(e.title) &&
                            matchesCounterpartyMemoryKey(e, creditKey, expectDebit = false)
                    }
                }
                if (byHandle?.incomeStreamId != null && streams.any { it.id == byHandle.incomeStreamId }) {
                    return byHandle.incomeStreamId
                }
            }
        }

        val lower = "$title $rawBody".lowercase(Locale.ENGLISH)
        return when {
            lower.contains("salary") || lower.contains("payroll") ->
                streams.firstOrNull { it.name.contains("salary", true) }?.id
            lower.contains("dividend") || lower.contains("interest") ->
                streams.firstOrNull { it.name.contains("dividend", true) || it.name.contains("passive", true) || it.name.contains("invest", true) }?.id
            else -> null
        } ?: streams.firstOrNull()?.id
    }

    private enum class CatBucket(val categoryHints: List<String>) {
        FOOD(listOf("food", "dining", "eat", "cafe", "restaurant")),
        GROCERY(listOf("grocer", "supermarket", "mart", "daily")),
        TRANSPORT(listOf("transport", "travel", "commute", "fuel", "cab", "transit")),
        BILLS(listOf("bill", "utilit", "rent", "recharge", "housing")),
        // Prefers dedicated Subscriptions/Tech/Entertainment category if user created one; otherwise maps cleanly to "Bills & Rent"!
        SUBSCRIPTIONS_AND_BILLS(listOf("sub", "digital", "cloud", "entertain", "bill", "utilit")),
        SHOPPING(listOf("shop", "cloth", "gear", "lifestyle")),
        HEALTH(listOf("health", "medic", "pharma", "fitness", "wellness")),
        // Prefers dedicated Entertainment/Movies/Leisure category if user created one; otherwise maps cleanly to "Shopping" (Lifestyle)!
        ENTERTAINMENT(listOf("entertain", "fun", "movie", "leisure", "lifestyle", "shop")),
    }

    /**
     * Fast word-boundary substring match so short Indian brands like `"ola"`, `"uts"`, `"vi"`, `"a2b"`, `"mgl"`
     * never misfire inside unrelated words like `"chocolate"`, `"coca cola"`, `"nuts"`, or `"violation"`.
     */
    private fun containsAnyWordBounded(haystack: String, keywords: List<String>): Boolean {
        for (kw in keywords) {
            var startIdx = haystack.indexOf(kw)
            while (startIdx >= 0) {
                val endIdx = startIdx + kw.length
                val leftOk = startIdx == 0 || !haystack[startIdx - 1].isLetterOrDigit()
                val rightOk = endIdx == haystack.length || !haystack[endIdx].isLetterOrDigit()
                if (leftOk && rightOk) return true
                startIdx = haystack.indexOf(kw, startIdx + 1)
            }
        }
        return false
    }

    // 300+ National & Regional (Maharashtra + Pan-India) Merchants
    private val foodKeywords = listOf(
        // Delivery & QSR
        "zomato", "swiggy", "magicpin", "eatsure", "eatclub", "box8", "behrouz", "faasos",
        "ovenstory", "firangi bake", "lunchbox", "dominos", "jubilant foodworks", "pizza hut",
        "la pinoz", "mojo pizza", "kfc", "mcdonald", "mcdonalds", "hardcastle restaurants",
        "westlife foodworld", "burger king", "wendys", "subway", "taco bell", "wow momo",
        "barbeque nation", "baskin", "baskin robbins", "naturals ice", "keventers", "gianis",
        "cream stone", "nic ice", "haldiram", "haldirams", "bikanervala",
        // Cafes & Bakeries
        "starbucks", "tata starbucks", "blue tokai", "third wave", "chaayos", "chai point",
        "cafe coffee day", "barista", "tim hortons", "pret a manger", "theobroma", "monginis",
        "merwans", "ribbons and balloons", "karachi bakery",
        // Maharashtra / South / Iconic Indian Restaurants (incl. Adyar Ananda Bhavan)
        "adyar ananda", "adyar ananda bh", "a2b", "saravana bhavan", "udupi", "chitale",
        "chitale bandhu", "vaishali restaurant", "roopali", "goodluck cafe", "joshi wadewale",
        "goli vada pav", "jumbo king", "jumboking", "pk biryani", "paradise biryani",
        "meghana foods", "truffles", "mainland china", "irctc ecatering",
        // Generic dining tokens
        "cafe", "restaurant", "restaurants", "biryani", "bakery", "bakers", "dhaba",
        "canteen", "sweet mart", "sweets", "mithai", "mithaiwale", "bhojanalaya",
    )

    private val groceryKeywords = listOf(
        // Quick-Commerce & Daily Milk/Meat
        "blinkit", "grofers", "zepto", "kiranakart", "bigbasket", "innovative retail",
        "instamart", "jiomart", "flipkart minutes", "amazon fresh", "milkbasket",
        "country delight", "otaiku", "freshtohome", "licious", "zappfresh", "tender cuts",
        // Supermarkets & Maharashtra/National Chains
        "dmart", "d-mart", "d mart", "avenue supermarts", "reliance smart", "reliance fresh",
        "smart bazaar", "star bazaar", "trent hypermarket", "more supermarket", "more retail",
        "more megastore", "spencer", "spencers", "nature's basket", "natures basket",
        "ratnadeep", "patel retail", "sahakari bhandar", "apna bazar", "grahak peth",
        "dorabjee", "dorabjees", "lulu hypermarket", "spar hypermarket", "nilgiris",
        // Generic grocery tokens
        "supermarket", "hypermarket", "kirana", "general store", "provision store", "dairy",
    )

    private val transportKeywords = listOf(
        // Cabs, Autos & Rides
        "uber", "ola", "ola cabs", "ola electric", "ani technologies", "rapido",
        "roppen transportation", "namma yatri", "mana yatri", "yatri sathi", "blu smart",
        "blusmart", "indrive", "meru cabs", "savaari", "yulu", "zoomcar", "revv",
        // Railways, Maharashtra & State Buses, Metros (incl. MSRTC, Indian Railways, MahaMetro, PMPML, BEST)
        "msrtc", "maharashtra state road", "indian railways", "irctc", "uts", "cris",
        "railone", "thambaram cloak", "cloak room", "mahametro", "maha metro", "pune metro",
        "mumbai metro", "mmrda", "mmocl", "pmpml", "best undertaking", "best bus", "chalo",
        "zophop", "dmrc", "bmrcl", "cmrl", "hmrl", "kmrl", "ksrtc", "tsrtc", "apsrtc",
        "gsrtc", "upsrtc", "tnstc", "bmtc", "ktcl", "metro",
        // Flights, Intercity Buses & OTAs
        "indigo", "interglobe", "air india", "vistara", "akasa", "akasa air", "snv aviation",
        "spicejet", "redbus", "abhibus", "makemytrip", "goibibo", "ibibo", "cleartrip",
        "ixigo", "le travenues", "easemytrip", "yatra", "intrcity", "zingbus",
        "neeta travels", "vrl travels", "prasanna purple", "purple metrolink",
        // Fuel, EV & FASTag / Tolls
        "fastag", "toll plaza", "ihmcl", "nhai", "park+", "parkplus", "hpcl", "bpcl",
        "indianoil", "indian oil", "iocl", "hindustan petroleum", "bharat petroleum",
        "nayara", "jio bp", "shell", "ather grid", "statiq", "chargezone",
        "petrol", "fuel", "filling station", "cng",
    )

    private val billKeywords = listOf(
        // Electricity DISCOMs (Maharashtra MSEDCL/Mahavitaran + Pan-India)
        "msedcl", "mahavitaran", "mahadiscom", "tata power", "adani electricity", "adani elec",
        "best electricity", "torrent power", "bescom", "hescom", "mescom", "cesc", "uppcl",
        "pspcl", "tangedco", "tneb", "kseb", "tsspdcl", "apepdcl", "bses", "dgvcl", "pgvcl",
        "mgvcl", "ugvcl", "nbpdcl", "sbpdcl",
        // Gas & LPG
        "mahanagar gas", "mgl", "mnl", "maharashtra natural gas", "indraprastha gas", "igl",
        "gujarat gas", "adani total gas", "indane", "bharatgas", "bharat gas", "hp gas",
        // Telecom, Broadband & DTH
        "airtel", "bharti airtel", "jio", "reliance jio", "jiofiber", "vodafone",
        "vi postpaid", "vi prepaid", "vi recharge", "bsnl", "mtnl", "act fibernet",
        "atria convergence", "hathway", "excitel", "you broadband", "tikona", "mach1",
        "tata play", "tatasky", "dish tv", "d2h", "sun direct",
        // Municipal, Society & Insurance Bills
        "mcgm", "bmc", "pmc tax", "pcmc", "bwssb", "hmwssb", "delhi jal", "nobroker",
        "mygate", "apnacomplex", "lic of india", "life insurance", "hdfc life",
        "icici prudential", "sbi life", "max life", "star health", "hdfc ergo",
        "icici lombard", "bajaj allianz", "policybazaar", "acko", "digit insurance",
        // Generic bill tokens
        "electricity", "broadband", "water bill", "gas bill", "maintenance", "house rent",
    )

    private val subscriptionAndCloudKeywords = listOf(
        // Cloud, AI, Dev & SaaS (incl. Google Cloud)
        "google cloud", "googlecloud", "google one", "google workspace", "google play",
        "apple.com/bill", "apple", "icloud", "aws", "amazon web services", "digitalocean",
        "cloudflare", "github", "openai", "chatgpt", "anthropic", "claude", "microsoft",
        "office 365", "adobe", "canva", "notion", "zoom.us", "linkedin", "truecaller",
        // OTT & Audio
        "netflix", "spotify", "youtube", "amazon prime", "hotstar", "disney", "jiocinema",
        "sonyliv", "zee5", "fancode", "audible", "kindle", "apple music", "gaana",
        "jiosaavn", "wynk", "times prime",
    )

    private val shoppingKeywords = listOf(
        // E-Commerce & Logistics (incl. Ekart & Flipkart Payments)
        "amazon", "amzn", "flipkart", "ekart", "instakart", "myntra", "ajio", "nykaa",
        "fsn ecommerce", "meesho", "fashnear", "tatacliq", "tata cliq", "snapdeal",
        "purplle", "mamaearth", "honasa", "boat lifestyle", "imagine marketing",
        "wakefit", "pepperfry", "urban ladder", "livspace", "firstcry", "brainbees",
        "ferns n petals", "fnp", "archies",
        // Retail, Apparel, Footwear, Electronics & Jewellery
        "zudio", "westside", "trent", "pantaloons", "max fashion", "max retail",
        "shoppers stop", "reliance trends", "reliancetrends", "uniqlo", "h&m", "zara",
        "marks and spencer", "allen solly", "peter england", "van heusen", "louis philippe",
        "raymond", "manyavar", "fabindia", "biba", "bata", "metro shoes", "mochi",
        "skechers", "puma", "adidas", "nike", "decathlon", "croma", "infiniti retail",
        "reliance digital", "vijay sales", "poorvika", "sangeetha mobiles", "ikea",
        "home centre", "crossword", "titan", "tanishq", "malabar gold", "kalyan jewellers",
        "caratlane", "lenskart",
    )

    private val healthKeywords = listOf(
        // Pharmacies (Maharashtra Wellness Forever / Noble Plus + Pan-India)
        "wellness forever", "noble plus", "noble medical", "apollo pharmacy", "medplus",
        "pharmeasy", "axelia", "tata 1mg", "1mg", "netmeds", "frank ross", "dawaa dost",
        "zeelab", "jan aushadhi",
        // Diagnostics, Hospitals & Fitness
        "practo", "dr lal", "lal pathlabs", "thyrocare", "metropolis", "suburban diagnostics",
        "srl diagnostics", "agilus", "vijaya diagnostic", "ruby hall", "sahyadri hospital",
        "deenanath mangeshkar", "jupiter hospital", "kokilaben", "lilavati", "hinduja",
        "fortis", "max healthcare", "manipal hospital", "narayana health", "apollo hospital",
        "cult.fit", "curefit", "healthifyme",
        // Generic health tokens
        "hospital", "clinic", "diagnostic", "diagnostics", "pharmacy", "medicals",
        "chemist", "pathology", "dental",
    )

    private val entertainmentKeywords = listOf(
        "bookmyshow", "bigtree", "pvr", "inox", "cinepolis", "citypride", "city pride",
        "miraj cinemas", "mukta a2", "district", "paytm insider", "steam", "playstation",
        "sony interactive", "xbox", "nintendo", "imagicaa", "wonderla", "esselworld",
        "timezone", "smaash",
    )
}
