package com.lokesh.tally

import com.lokesh.tally.data.*
import com.lokesh.tally.ui.screens.AmountQuery
import com.lokesh.tally.ui.screens.parseAmountQuery
import com.lokesh.tally.util.CurrencySpec
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.GroupingStyle
import com.lokesh.tally.util.HourlyWorth
import com.lokesh.tally.util.IndianFinancialSenders
import com.lokesh.tally.util.IndianSmsEngine
import com.lokesh.tally.util.MoneyFormat
import com.lokesh.tally.util.PdfStatementParseOutcome
import com.lokesh.tally.util.PdfStatementParser
import com.lokesh.tally.util.PreparedStatementImport
import com.lokesh.tally.util.PreparedStatementRow
import com.lokesh.tally.util.SmsConfidenceTier
import com.lokesh.tally.util.StatementBalanceCheck
import com.lokesh.tally.util.StatementDuplicateStatus
import com.lokesh.tally.util.StatementImportEngine
import com.lokesh.tally.util.ParsedPdfStatement
import com.lokesh.tally.util.RawStatementRow
import com.lokesh.tally.util.TimelineCalculator
import com.lokesh.tally.util.TitleTagParser
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class TallyCoreTest {

    @Test
    fun indianAndInternationalFormatting_isExactAndZeroDrift() {
        val inr = CurrencySpec.INR
        assertEquals("₹1,85,000", MoneyFormat.format(1_85_000_00L, inr))
        assertEquals("₹12,40,500.50", MoneyFormat.format(12_40_500_50L, inr))
        assertEquals("-₹1,200", MoneyFormat.format(-1_200_00L, inr))
        assertEquals("+₹65,000", MoneyFormat.format(65_000_00L, inr, showPlus = true))
        assertEquals("₹ •••••", MoneyFormat.format(1_85_000_00L, inr, masked = true))
        assertEquals("₹1.85L", MoneyFormat.formatCompact(1_85_000_00L, inr))

        val usd = CurrencySpec.USD
        assertEquals("$185,000", MoneyFormat.format(185_000_00L, usd))
        assertEquals("$185K", MoneyFormat.formatCompact(185_000_00L, usd))

        val jpy = CurrencySpec.JPY
        assertEquals("¥12,500", MoneyFormat.format(12_500L, jpy))

        // Switching INR to INTERNATIONAL grouping works seamlessly
        val inrStd = inr.copy(grouping = GroupingStyle.INTERNATIONAL)
        assertEquals("₹185,000", MoneyFormat.format(1_85_000_00L, inrStd))

        // Plain editable input formatting preserves exact paise without symbols/commas
        assertEquals("0", MoneyFormat.formatPlainInput(0L, inr))
        assertEquals("1250", MoneyFormat.formatPlainInput(1_250_00L, inr))
        assertEquals("1250.5", MoneyFormat.formatPlainInput(1_250_50L, inr))
        assertEquals("1250.05", MoneyFormat.formatPlainInput(1_250_05L, inr))
        assertEquals("-450.25", MoneyFormat.formatPlainInput(-450_25L, inr))
    }

    @Test
    fun adaptiveMultiCurrencyConversion_convertsAccurately() {
        // $100.00 at 84.50 INR/USD (fxRateMicros = 84_500_000L) -> ₹8,450.00 (845000 paise)
        val converted = MoneyFormat.convertToBaseMinor(
            amountMinor = 100_00L,
            fxRateMicros = 84_500_000L,
            sourceSpec = CurrencySpec.USD,
            baseSpec = CurrencySpec.INR,
        )
        assertEquals(8_450_00L, converted)
    }

    @Test
    fun inlineExpressionCalculator_evaluatesCleanlyAndSafely() {
        val inr = CurrencySpec.INR
        assertEquals(425_00L, MoneyFormat.evaluateExpressionToMinor("340 + 85", inr))
        assertEquals(650_00L, MoneyFormat.evaluateExpressionToMinor("1200 ÷ 2 + 50", inr))
        assertEquals(650_00L, MoneyFormat.evaluateExpressionToMinor("250 × 3 − 100", inr))
        assertNull(MoneyFormat.evaluateExpressionToMinor("500 / 0", inr))
    }

    @Test
    fun creditCardCycleAndEmiBlocking_calculatesExactStatementUnbilledAndUtilization() {
        val today = LocalDate.of(2026, 12, 4).toEpochDay()
        val lastStmt = LocalDate.of(2026, 11, 18).toEpochDay()

        val card = Account(
            id = 10L,
            name = "HDFC Millennia",
            kind = AccountKind.CREDIT_CARD,
            cachedBalanceMinor = 16_200_00L, // 12,400 statement + 3,800 unbilled
            creditLimitMinor = 1_50_000_00L,
            billingDayOfMonth = 18,
            dueDayOfMonth = 7,
        )
        val entries = listOf(
            LedgerEntry(
                id = 1L,
                type = EntryType.EXPENSE,
                amountMinor = 12_400_00L,
                baseAmountMinor = 12_400_00L,
                title = "Prior cycle spend",
                epochDay = lastStmt - 3L,
                accountId = 10L,
            ),
            LedgerEntry(
                id = 2L,
                type = EntryType.EXPENSE,
                amountMinor = 3_800_00L,
                baseAmountMinor = 3_800_00L,
                title = "Post statement spend",
                epochDay = lastStmt + 5L,
                accountId = 10L,
            )
        )
        val emis = listOf(
            EmiLoan(
                id = 5L,
                title = "Monitor EMI",
                kind = "CARD_EMI",
                linkedCardAccountId = 10L,
                principalMinor = 18_000_00L,
                remainingPrincipalMinor = 9_000_00L,
                monthlyInstallmentMinor = 3_000_00L,
                totalMonths = 6,
                paidMonths = 3,
                nextDueEpochDay = today + 14L,
                active = true,
            )
        )

        val summary = TallyRepository.computeCreditCardSummary(card, entries, emis, today)
        assertEquals(12_400_00L, summary.statementDueMinor)
        assertEquals(3_800_00L, summary.unbilledMinor)
        assertEquals(9_000_00L, summary.activeEmiBlockedMinor)
        // Available = 1,50,000 - 16,200 - 9,000 = 1,24,800
        assertEquals(1_24_800_00L, summary.availableLimitMinor)
        assertEquals(1, summary.activeEmiCount)
    }

    @Test
    fun searchableIndexAndSplitBlueprint_roundTripsCleanly() {
        val entry = LedgerEntry(
            type = EntryType.EXPENSE,
            amountMinor = 2_350_00L,
            title = "Supermarket Run",
            merchantOrPerson = "D-Mart",
            referenceId = "UTR88192",
            epochDay = 20000L,
        )
        val items = listOf(
            EntryLineItem(title = "Coffee Beans", amountMinor = 650_00L),
            EntryLineItem(title = "Rolled Oats", amountMinor = 290_00L),
        )
        val index = TallyRepository.buildSearchableText(entry, items)
        assertTrue(index.contains("d-mart"))
        assertTrue(index.contains("coffee beans"))
        assertTrue(index.contains("utr88192"))

        val bp = listOf(SplitAllocationStep(1L, 20), SplitAllocationStep(2L, 10))
        val encoded = TallyRepository.encodeSplitBlueprint(bp)
        val decoded = TallyRepository.parseSplitBlueprint(encoded)
        assertEquals(bp, decoded)
    }

    @Test
    fun ledgerAmountQueryParser_supportsExactAndRangeQueriesWithoutHijackingText() {
        val inr = CurrencySpec.INR
        assertEquals(AmountQuery.Exact(1_499_00L, 99L), parseAmountQuery("1499", inr))
        assertEquals(AmountQuery.Exact(1_499_50L, 0L), parseAmountQuery("₹1,499.50", inr))
        assertEquals(AmountQuery.Range(500_00L, Long.MAX_VALUE), parseAmountQuery(">500", inr))
        assertEquals(AmountQuery.Range(0L, 1_200_00L), parseAmountQuery("<=1200", inr))
        assertEquals(AmountQuery.Range(500_00L, 1_500_00L), parseAmountQuery("500..1500", inr))
        // Hyphenated dates / shop numbers / bill refs must NOT hijack text search as an amount range
        assertNull(parseAmountQuery("12-09", inr))
        assertNull(parseAmountQuery("coffee", inr))
    }

    @Test
    fun creditCardDueDates_stayAnchoredWhenOverdueAndAdvanceWhenStatementPaid() {
        val nov18 = LocalDate.of(2026, 11, 18).toEpochDay()
        val dec7 = LocalDate.of(2026, 12, 7).toEpochDay()
        val dec8 = LocalDate.of(2026, 12, 8).toEpochDay()
        val jan7 = LocalDate.of(2027, 1, 7).toEpochDay()

        val unpaidCard = Account(
            id = 11L,
            name = "Axis Ace",
            kind = AccountKind.CREDIT_CARD,
            cachedBalanceMinor = 15_000_00L,
            creditLimitMinor = 1_00_000_00L,
            billingDayOfMonth = 18,
            dueDayOfMonth = 7,
        )
        val entries = listOf(
            LedgerEntry(
                id = 1L,
                type = EntryType.EXPENSE,
                amountMinor = 10_000_00L,
                baseAmountMinor = 10_000_00L,
                title = "Prior statement spend",
                epochDay = nov18 - 2L,
                accountId = 11L,
            ),
            LedgerEntry(
                id = 2L,
                type = EntryType.EXPENSE,
                amountMinor = 5_000_00L,
                baseAmountMinor = 5_000_00L,
                title = "New cycle unbilled swipe",
                epochDay = nov18 + 5L,
                accountId = 11L,
            ),
        )

        // On Dec 8 (1 day after Dec 7 due date), unpaid statement must report Dec 7 (-1d overdue), NOT jump to Jan 7!
        val overdueSummary = TallyRepository.computeCreditCardSummary(unpaidCard, entries, emptyList(), dec8)
        assertEquals(10_000_00L, overdueSummary.statementDueMinor)
        assertEquals(5_000_00L, overdueSummary.unbilledMinor)
        assertEquals(dec7, overdueSummary.nextDueEpochDay)
        assertEquals(-1L, overdueSummary.daysUntilDue)

        // Once the ₹10,000 statement is paid (only ₹5,000 unbilled left), statementDue is 0 and next due date advances to Jan 7!
        val paidStatementCard = unpaidCard.copy(cachedBalanceMinor = 5_000_00L)
        val settledSummary = TallyRepository.computeCreditCardSummary(paidStatementCard, entries, emptyList(), dec8)
        assertEquals(0L, settledSummary.statementDueMinor)
        assertEquals(5_000_00L, settledSummary.unbilledMinor)
        assertEquals(jan7, settledSummary.nextDueEpochDay)
    }

    @Test
    fun titleTagParser_extractsPlaceAndPeopleWithoutHijackingEmailsOrUnitPrices() {
        val t1 = TitleTagParser.extract("Dinner w/ Riya, Aman @ Truffles")
        assertEquals("Dinner", t1.cleanTitle)
        assertEquals("Truffles", t1.place)
        assertEquals(listOf("Riya", "Aman"), t1.people)

        val t2 = TitleTagParser.extract("Lunch @ Social w/ Rahul & Priya")
        assertEquals("Lunch", t2.cleanTitle)
        assertEquals("Social", t2.place)
        assertEquals(listOf("Rahul", "Priya"), t2.people)

        // Unit prices (@ 250, @ ₹120/kg, @ 180 each) must NOT be misparsed as places
        val t3 = TitleTagParser.extract("2 coffees @ 180 each @ Blue Tokai")
        assertEquals("2 coffees @ 180 each", t3.cleanTitle)
        assertEquals("Blue Tokai", t3.place)
        assertTrue(t3.people.isEmpty())

        val t4 = TitleTagParser.extract("Apples @ ₹120/kg")
        assertEquals("Apples @ ₹120/kg", t4.cleanTitle)
        assertEquals("", t4.place)

        // Emails / UPI VPAs without whitespace before '@' must remain intact
        val t5 = TitleTagParser.extract("Paid bluetokai@axisbank", fallbackMerchant = "Blue Tokai")
        assertEquals("Paid bluetokai@axisbank", t5.cleanTitle)
        assertEquals("Blue Tokai", t5.place)
    }

    @Test
    fun hourlyWorthCalculator_handlesAutoRollingFallbackCustomAndHoursFormatting() {
        // 1. Auto mode: ₹80,000 monthly income / 160 hrs = ₹500/hr
        val autoExact = HourlyWorth.computeHourlyWorthMinor(
            autoFromIncome = true,
            workHoursPerMonth = 160,
            customHourlyMinor = 350_00L,
            incomeThisMonthMinor = 80_000_00L,
            incomeRolling30dMinor = 0L,
            recurringMonthlyIncomeMinor = 0L,
            scaleFactor = 100L,
        )
        assertEquals(500_00L, autoExact)

        // 2. Auto mode early in month (0 this month, ₹96,000 in rolling 30 days) / 160 hrs = ₹600/hr
        val autoRolling = HourlyWorth.computeHourlyWorthMinor(
            autoFromIncome = true,
            workHoursPerMonth = 160,
            customHourlyMinor = 350_00L,
            incomeThisMonthMinor = 0L,
            incomeRolling30dMinor = 96_000_00L,
            recurringMonthlyIncomeMinor = 0L,
            scaleFactor = 100L,
        )
        assertEquals(600_00L, autoRolling)

        // 3. Auto mode with zero logged income falls back to active recurring income rules (₹48,000/mo / 160 = ₹300/hr)
        val autoRecurring = HourlyWorth.computeHourlyWorthMinor(
            autoFromIncome = true,
            workHoursPerMonth = 160,
            customHourlyMinor = 500_00L,
            incomeThisMonthMinor = 0L,
            incomeRolling30dMinor = 0L,
            recurringMonthlyIncomeMinor = 48_000_00L,
            scaleFactor = 100L,
        )
        assertEquals(300_00L, autoRecurring)

        // 4. Custom mode ignores auto income and uses custom rate directly
        val customRate = HourlyWorth.computeHourlyWorthMinor(
            autoFromIncome = false,
            workHoursPerMonth = 160,
            customHourlyMinor = 750_00L,
            incomeThisMonthMinor = 80_000_00L,
            incomeRolling30dMinor = 80_000_00L,
            recurringMonthlyIncomeMinor = 0L,
            scaleFactor = 100L,
        )
        assertEquals(750_00L, customRate)

        // 5. Spend-in-hours formatting, zero-division guard, and privacy masking
        assertNull(HourlyWorth.formatSpendInHours(500_00L, 0L))
        assertEquals("0 hrs", HourlyWorth.formatSpendInHours(0L, 500_00L))
        assertEquals("<0.1 hrs", HourlyWorth.formatSpendInHours(15_00L, 500_00L))
        assertEquals("1 hr", HourlyWorth.formatSpendInHours(500_00L, 500_00L))
        assertEquals("1.5 hrs", HourlyWorth.formatSpendInHours(750_00L, 500_00L))
        assertEquals("2 hrs", HourlyWorth.formatSpendInHours(1_000_00L, 500_00L))
        assertEquals("•• hrs", HourlyWorth.formatSpendInHours(750_00L, 500_00L, masked = true))
    }

    @Test
    fun titleTagParser_neverMarksPeopleOrIouCounterpartiesAsPlaces() {
        val knownPeople = setOf("aman", "riya", "rahul sharma")

        // 1. IOU settlement with person name stored in legacy merchantOrPerson must NEVER become a Place
        val iouSettle = TitleTagParser.extractForEntry(
            entryType = EntryType.IOU_SETTLE_IN,
            rawTitle = "Settled by Aman",
            fallbackMerchant = "Aman",
            knownPeopleLower = knownPeople,
        )
        assertEquals("", iouSettle.place)
        assertEquals(listOf("Aman"), iouSettle.people)

        // 2. Expense where merchantOrPerson matches a known person routes to people (👤), NOT place (📍)
        val expKnownPerson = TitleTagParser.extractForEntry(
            entryType = EntryType.EXPENSE,
            rawTitle = "Lunch split",
            fallbackMerchant = "Riya",
            knownPeopleLower = knownPeople,
        )
        assertEquals("", expKnownPerson.place)
        assertEquals(listOf("Riya"), expKnownPerson.people)

        // 3. P2P transfer phrasing ("Sent to Vikram") even for a brand-new person never gets a 📍 Place pin
        val p2pExpense = TitleTagParser.extractForEntry(
            entryType = EntryType.EXPENSE,
            rawTitle = "Sent to Vikram",
            fallbackMerchant = "Vikram",
            knownPeopleLower = knownPeople,
        )
        assertEquals("", p2pExpense.place)
        assertEquals(listOf("Vikram"), p2pExpense.people)

        // 4. Income payer ("Employer Payroll") is not a physical location
        val salaryIncome = TitleTagParser.extractForEntry(
            entryType = EntryType.INCOME,
            rawTitle = "Monthly Salary Credit",
            fallbackMerchant = "Employer Payroll",
            knownPeopleLower = knownPeople,
        )
        assertEquals("", salaryIncome.place)

        // 5. Genuine Expense merchant ("D-Mart") and explicit @Place ("Coffee @ Blue Tokai") remain Places
        val realMerchant = TitleTagParser.extractForEntry(
            entryType = EntryType.EXPENSE,
            rawTitle = "Supermarket Run",
            fallbackMerchant = "D-Mart",
            knownPeopleLower = knownPeople,
        )
        assertEquals("D-Mart", realMerchant.place)

        val explicitAtPlace = TitleTagParser.extractForEntry(
            entryType = EntryType.IOU_LEND,
            rawTitle = "Lent cash @ Pune Airport",
            fallbackMerchant = "Aman",
            knownPeopleLower = knownPeople,
        )
        assertEquals("Pune Airport", explicitAtPlace.place)
    }

    @Test
    fun indianSmsEngine_accuratelyParsesRealBankTemplatesAndExtractsAvlBal() {
        val ts = LocalDate.of(2026, 12, 16).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        // 1. HDFC Multi-line "Sent Rs." UPI Debit
        val hdfcUpi = IndianSmsEngine.parse(
            sender = "AX-HDFCBK-S",
            body = "Sent Rs.340.00\nFrom HDFC Bank A/C *4821\nTo ZOMATO LIMITED\nOn 16/12/26\nRef 635112345678\nNot You? Call 18002586161",
            smsTimestampMillis = ts,
        )
        assertNotNull(hdfcUpi)
        assertEquals(EntryType.EXPENSE, hdfcUpi!!.detectedType)
        assertEquals(340_00L, hdfcUpi.amountMinor)
        assertEquals("4821", hdfcUpi.accountLast4)
        assertEquals("Zomato", hdfcUpi.merchant)
        assertEquals("635112345678", hdfcUpi.referenceId)

        // 2. SBI Bare-Number UPI Debit ("debited by 245.5" without Rs. symbol + compact date 15Dec26)
        val sbiUpi = IndianSmsEngine.parse(
            sender = "JD-SBIUPI-S",
            body = "Dear UPI user A/C X4821 debited by 245.5 on date 15Dec26 trf to BLINKIT COMMERCE Refno 635099887766. If not u? call 1800111109",
            smsTimestampMillis = ts,
        )
        assertNotNull(sbiUpi)
        assertEquals(EntryType.EXPENSE, sbiUpi!!.detectedType)
        assertEquals(245_50L, sbiUpi.amountMinor)
        assertEquals("4821", sbiUpi.accountLast4)
        assertEquals("Blinkit Commerce", sbiUpi.merchant)
        assertEquals(LocalDate.of(2026, 12, 15).toEpochDay(), sbiUpi.epochDay)
        assertEquals("635099887766", sbiUpi.referenceId)

        // 3. ICICI UPI Debit where "; SWIGGY credited" appears after "debited" + Avl Bal extraction
        val iciciUpi = IndianSmsEngine.parse(
            sender = "AD-ICICIT-S",
            body = "ICICI Bank Acct XX1122 debited for Rs 480.00 on 16-Dec-26; SWIGGY credited. UPI:635144556677. Call 18002662 if not you. Avl Bal Rs 45,120.75.",
            smsTimestampMillis = ts,
        )
        assertNotNull(iciciUpi)
        assertEquals(EntryType.EXPENSE, iciciUpi!!.detectedType)
        assertEquals(480_00L, iciciUpi.amountMinor)
        assertEquals("1122", iciciUpi.accountLast4)
        assertEquals("Swiggy", iciciUpi.merchant)
        assertEquals("635144556677", iciciUpi.referenceId)
        assertEquals(45_120_75L, iciciUpi.reportedAvlBalanceMinor)

        // 4. SMS where Avl Bal appears BEFORE debit amount + ends with "Never share OTP/PIN" security footer
        val reverseBalOrder = IndianSmsEngine.parse(
            sender = "VM-PNBSMS-S",
            body = "Avl Bal in A/c XX7788 is Rs. 92,500.00. Rs. 1,250.00 debited via UPI/DR/635100112233/UBER INDIA on 16-12-2026. Never share OTP/PIN with anyone.",
            smsTimestampMillis = ts,
        )
        assertNotNull(reverseBalOrder)
        assertEquals(1_250_00L, reverseBalOrder!!.amountMinor)
        assertEquals(92_500_00L, reverseBalOrder.reportedAvlBalanceMinor)
        assertEquals("7788", reverseBalOrder.accountLast4)
        assertEquals("Uber", reverseBalOrder.merchant)

        // 5. Credit Card Swipe with Curr O/s & Avl Limit (must NOT pick Curr O/s or Avl Lmt as spend!)
        val cardSwipe = IndianSmsEngine.parse(
            sender = "AX-AXISBK-S",
            body = "Spent INR 2,499.00\nAxis Bank Card no. XX9012\n16-12-26 19:20:10\nAMAZON PAY\nCurr O/s: INR 14,899.00\nAvl Lmt: INR 1,35,101.00",
            smsTimestampMillis = ts,
        )
        assertNotNull(cardSwipe)
        assertEquals(EntryType.EXPENSE, cardSwipe!!.detectedType)
        assertTrue(cardSwipe.isCreditCardHint)
        assertEquals(2_499_00L, cardSwipe.amountMinor)
        assertEquals("9012", cardSwipe.accountLast4)
        assertNull(cardSwipe.reportedAvlBalanceMinor)
        assertEquals(1_35_101_00L, cardSwipe.reportedAvlLimitMinor)

        // 6. Credit Card Bill Payment Received on Card
        val cardBillRcvd = IndianSmsEngine.parse(
            sender = "VM-HDFCBK-S",
            body = "Dear Customer, Payment of Rs. 12,400.00 has been received towards your HDFC Bank Credit Card ending 9012 on 16-Dec-2026.",
            smsTimestampMillis = ts,
        )
        assertNotNull(cardBillRcvd)
        assertEquals(EntryType.CARD_BILL_PAYMENT, cardBillRcvd!!.detectedType)
        assertEquals(12_400_00L, cardBillRcvd.amountMinor)
        assertEquals("9012", cardBillRcvd.targetAccountLast4)

        // 7. Salary Credit + Avl Bal
        val salarySms = IndianSmsEngine.parse(
            sender = "AX-HDFCBK-S",
            body = "Update! INR 85,000.00 deposited in HDFC Bank A/c XX4821 on 01-DEC-26 for NEFT Cr-ACME TECH-SALARY. Avl Bal INR 1,42,300.00",
            smsTimestampMillis = ts,
        )
        assertNotNull(salarySms)
        assertEquals(EntryType.INCOME, salarySms!!.detectedType)
        assertEquals(85_000_00L, salarySms.amountMinor)
        assertEquals(1_42_300_00L, salarySms.reportedAvlBalanceMinor)

        // 8. SIP Investment Auto-Debit
        val sipSms = IndianSmsEngine.parse(
            sender = "AD-ICICIT-S",
            body = "Rs 5,000.00 debited from Acct XX1122 on 16-Dec-26 towards INDIAN CLEARING CORP ZERODHA COIN SIP. UTR 635188889999. Avl Bal Rs 38,000.00",
            smsTimestampMillis = ts,
        )
        assertNotNull(sipSms)
        assertEquals(EntryType.INVEST_BUY, sipSms!!.detectedType)
        assertEquals(5_000_00L, sipSms.amountMinor)
    }

    @Test
    fun indianSmsEngine_blocksAllSpamTrapsMandatesRemindersOtpsAndPersonalNumbers() {
        val ts = System.currentTimeMillis()

        // 1. Personal 10-digit mobile number pretending to be a debit/credit
        assertNull(
            IndianSmsEngine.parse("+919876543210", "Rs. 5,000 credited to your A/c XX4821 via UPI Ref 635112345678", ts)
        )

        // 2. TRAI Promotional (-P) header
        assertNull(
            IndianSmsEngine.parse("AX-HDFCBK-P", "Rs. 5,00,000 instant loan credited to your HDFC Bank A/c XX4821 in 10 seconds!", ts)
        )

        // 3. E-commerce / Food merchant order confirmation (would duplicate bank debit SMS)
        assertNull(
            IndianSmsEngine.parse("AD-SWIGGY-S", "Payment of Rs. 340.00 received for your Swiggy order #194821.", ts)
        )
        assertNull(
            IndianSmsEngine.parse("VM-AMZNIN-S", "Rs. 1,499.00 paid for Amazon order. UPI Ref 635112345678.", ts)
        )

        // 4. OTP SMS containing rupee transaction amount
        assertNull(
            IndianSmsEngine.parse("AX-HDFCBK-S", "482910 is your OTP for txn of Rs. 2,499.00 on HDFC Bank Card XX9012 at AMAZON. Do not share OTP.", ts)
        )

        // 5. Failed / Declined UPI transaction
        assertNull(
            IndianSmsEngine.parse("JD-SBIUPI-S", "Txn of Rs. 650.00 from A/c X4821 to ZOMATO failed due to technical error. Ref 635112345678.", ts)
        )

        // 6. UPI AutoPay / Mandate setup & 24-hour RBI pre-debit advance notice ("will be debited")
        assertNull(
            IndianSmsEngine.parse("AX-HDFCBK-S", "UPI Mandate for Rs. 199.00 towards NETFLIX successfully created on A/c XX4821.", ts)
        )
        assertNull(
            IndianSmsEngine.parse("AX-HDFCBK-S", "Your HDFC Bank A/c XX4821 will be debited with Rs. 649.00 on 18-12-2026 towards Netflix AutoPay Mandate.", ts)
        )

        // 7. Credit Card Statement Generated & Due Date Reminder
        assertNull(
            IndianSmsEngine.parse("VM-SBICRD-S", "Statement for SBI Card XX9012 is generated. Total Amount Due: Rs. 18,450.00. Minimum Amt Due: Rs. 920.00. Due on 07-Jan-27.", ts)
        )
        assertNull(
            IndianSmsEngine.parse("AX-AXISBK-S", "Reminder: Payment of Rs. 14,200.00 for Axis Credit Card XX9012 is due on 20-Dec-26. Please pay before due date to avoid late fee.", ts)
        )

        // 8. Loan / Limit Increase / Convert-to-EMI promotional SMS on -S header
        assertNull(
            IndianSmsEngine.parse("AX-ICICIB-S", "Congrats! You are eligible for Pre-approved Personal Loan of Rs. 3,00,000 on A/c XX1122. Apply now!", ts)
        )
        assertNull(
            IndianSmsEngine.parse("VM-HDFCBK-S", "Convert your recent spend of Rs. 12,499 on HDFC Card XX9012 into easy EMI. Click here to avail offer.", ts)
        )

        // 9. UPI Collect Request & Pure Balance Enquiry
        assertNull(
            IndianSmsEngine.parse("AD-PAYTMB-S", "IRCTC has requested Rs. 1,240.00 via UPI on A/c XX4821. Approve collect request in your UPI app.", ts)
        )
        assertNull(
            IndianSmsEngine.parse("AX-HDFCBK-S", "Available Balance in your HDFC Bank A/c XX4821 as of 16-Dec-26 is INR 54,210.00.", ts)
        )

        // 10. Muted sender core
        assertNull(
            IndianSmsEngine.parse(
                sender = "AD-PAYTMB-S",
                body = "Rs. 50.00 debited from Paytm Bank A/c XX1234. Avl Bal Rs. 400.00",
                smsTimestampMillis = ts,
                mutedSenderCores = setOf("PAYTMB"),
            )
        )
    }

    @Test
    fun step1_trai2025DltRegistry_12TrapShield_andInstitutionMatching() {
        val ts = System.currentTimeMillis()

        // A. Modern 2025-2026 TRAI DLT Headers: 1-letter operator prefix ("A-SBIBNK-S"), hyphenated brand ("VM-UBI-SMS-T"),
        // 7-char core ("AD-CNBKSMS-T", "BV-FEDERAL-T", "ONECARD"), and numeric promo shortcode ("567676")
        val sbi1Letter = IndianFinancialSenders.analyze("A-SBIBNK-S")
        assertTrue(sbi1Letter.allowed)
        assertEquals("SBIBNK", sbi1Letter.core)
        assertEquals("S", sbi1Letter.dltCategorySuffix)
        assertEquals("SBI", sbi1Letter.institution?.canonicalName)

        val ubiHyphen = IndianFinancialSenders.analyze("VM-UBI-SMS-T")
        assertTrue(ubiHyphen.allowed)
        assertEquals("UBISMS", ubiHyphen.core)
        assertEquals("Union Bank", ubiHyphen.institution?.canonicalName)

        val canara7Char = IndianFinancialSenders.analyze("AD-CNBKSMS-T")
        assertTrue(canara7Char.allowed)
        assertEquals("CNBKSMS", canara7Char.core)
        assertEquals("Canara Bank", canara7Char.institution?.canonicalName)

        val oneCard = IndianFinancialSenders.analyze("VM-ONECARD-T")
        assertTrue(oneCard.allowed)
        assertTrue(oneCard.institution?.isCardOnlyIssuer == true)

        assertFalse(IndianFinancialSenders.analyze("567676").allowed)
        assertFalse(IndianFinancialSenders.analyze("J-HDFCBK-P").allowed)
        assertFalse(IndianFinancialSenders.analyze("V-SBIBNK-G").allowed)

        // B. Expanded 12-Trap Real-World Banking Non-Transaction Shield:
        // Trap 6: Post-purchase EMI Conversion confirmation (must NOT double-charge ₹30,000!)
        assertNull(
            IndianSmsEngine.parse(
                "AX-AXISBK-S",
                "Dear Cardholder, your Credit Card XX1234 transaction of Rs 30,000.00 has been successfully converted to EMI (12 months @ 14% p.a.).",
                ts
            )
        )
        assertNull(
            IndianSmsEngine.parse(
                "AD-ICICIB-S",
                "EMI Request for Rs. 25,000.00 on ICICI Credit Card XX5678 executed successfully. Tenure: 6 Months.",
                ts
            )
        )

        // Trap 7: Auto-Sweep MOD & Reverse-Sweep internal savings<->FD sweeps
        assertNull(
            IndianSmsEngine.parse(
                "AD-SBIBNK-S",
                "Your A/c XX1234 is debited by INR 25,000.00 on 20-Oct-26 due to Auto-Sweep to linked MOD/FD A/c YY5678. Avl Bal: INR 25,000.00.",
                ts
            )
        )
        assertNull(
            IndianSmsEngine.parse(
                "VM-KOTAKB-S",
                "Your A/c XX1234 is credited by INR 10,000.00 on 21-Oct-26 via Auto Reverse Sweep from FD A/c YY5678. Avl Bal: INR 11,200.00.",
                ts
            )
        )

        // Trap 8: Fixed Deposit creation notice
        assertNull(
            IndianSmsEngine.parse(
                "AX-HDFCBK-S",
                "Dear Customer, Fixed Deposit A/c FD987654 for INR 50,000.00 has been successfully created from your A/c XX1234 on 22-Oct-26. Maturity Date: 22-Oct-27.",
                ts
            )
        )

        // Trap 9: FASTag / Low-Balance Warning vs Real FASTag Toll Debit
        assertNull(
            IndianSmsEngine.parse(
                "AD-INDBNK-S",
                "Alert: Your FASTag wallet balance is low (INR 75.00). Please recharge your FASTag to ensure smooth transit.",
                ts
            )
        )
        val realFastagToll = IndianSmsEngine.parse(
            "AD-INDBNK-T",
            "Your IB FASTag Wallet (Tag ID: ISB012345678) has been debited by INR 100.00 on 24-Oct-26 at Toll Plaza: Electronic City. Avl Bal: INR 350.00.",
            ts
        )
        assertNotNull(realFastagToll)
        assertEquals(100_00L, realFastagToll!!.amountMinor)

        // Trap 10: Cheque dishonour notice
        assertNull(
            IndianSmsEngine.parse(
                "VM-PNBSMS-S",
                "Cheque No 441209 for Rs. 15,000.00 drawn on A/c XX4412 returned unpaid due to insufficient funds.",
                ts
            )
        )

        // Trap 11: Card daily usage limit config notice ("set to Rs. 50,000")
        assertNull(
            IndianSmsEngine.parse(
                "AX-HDFCBK-S",
                "Your daily POS limit on HDFC Bank Debit Card XX4321 has been updated to Rs. 50,000.00.",
                ts
            )
        )

        // C. Genuine Debit with RBI Liability Clause ("If debited and beneficiary not received, funds will be auto-reversed") MUST PASS!
        val debitWithLiabilityClause = IndianSmsEngine.parse(
            "AX-AXISBK-T",
            "Your A/c XX6789 is debited with INR 2,000.00 on 18-Oct-26 by UPI/Paytm. Ref: 629283718192. If debited and beneficiary not received, funds will be auto-reversed within 3-5 working days. Avl Bal: INR 12,500.00.",
            ts
        )
        assertNotNull(debitWithLiabilityClause)
        assertEquals(2_000_00L, debitWithLiabilityClause!!.amountMinor)
        assertEquals(12_500_00L, debitWithLiabilityClause.reportedAvlBalanceMinor)

        // D. Institution-Aware Account Matching (Debit Card XX4321 bridging to SBI Savings A/c ••1690!)
        val sbiDebitCardSms = IndianSmsEngine.parse(
            "A-SBIBNK-T",
            "Rs 1,240.00 spent on SBI Debit Card XX4321 on 14-Oct-26 at POS-Amazon India. Avl Bal: Rs 14,520.30.",
            ts
        )
        assertNotNull(sbiDebitCardSms)
        assertTrue(sbiDebitCardSms!!.isDebitCardSpend)
        assertFalse(sbiDebitCardSms.isCreditCardHint)

        val userAccounts = listOf(
            Account(id = 1L, name = "SBI Savings", kind = AccountKind.BANK, last4Digits = "1690"),
            Account(id = 2L, name = "HDFC Salary", kind = AccountKind.BANK, last4Digits = "8899"),
            Account(id = 3L, name = "SBI SimplyCLICK", kind = AccountKind.CREDIT_CARD, last4Digits = "4321"),
        )
        val matched = IndianSmsEngine.matchAccountForSms(
            last4 = sbiDebitCardSms.accountLast4,
            isCreditCardHint = sbiDebitCardSms.isCreditCardHint,
            accounts = userAccounts,
            senderCore = sbiDebitCardSms.senderCore,
            rawBody = sbiDebitCardSms.rawBody,
            isDebitCardSpend = sbiDebitCardSms.isDebitCardSpend,
        )
        // WAIT: Notice userAccounts[2] is a CREDIT_CARD with last4 "4321", while sbiDebitCardSms is a DEBIT CARD spend!
        // Let's verify what matchAccountForSms returns when a Debit Card happens to share last4 or doesn't share last4!
        val accountsWithoutCollision = userAccounts.take(2)
        val bridgedToSbiBank = IndianSmsEngine.matchAccountForSms(
            last4 = sbiDebitCardSms.accountLast4,
            isCreditCardHint = sbiDebitCardSms.isCreditCardHint,
            accounts = accountsWithoutCollision,
            senderCore = sbiDebitCardSms.senderCore,
            rawBody = sbiDebitCardSms.rawBody,
            isDebitCardSpend = sbiDebitCardSms.isDebitCardSpend,
        )
        assertEquals(1L, bridgedToSbiBank?.id)
    }

    @Test
    fun step2_multiBankGrammars_bankOfMaharashtra_tailMasks_rupayUpi_andForeignCurrencyGuard() {
        val ts = LocalDate.of(2026, 12, 17).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        // 1. Bank of Maharashtra (MAHABK) Credit with dual "A/c Bal ... CR and AVL Bal ..." + trailing UTR party
        val mahaCredit = IndianSmsEngine.parse(
            sender = "VM-MAHABK-T",
            body = "Your A/c No xxxx4273 has been credited by Rs. 800.00 on 06-APR-2026 with UTR No. 947050133 RADHIK. A/c Bal is Rs. 41,805.18 CR and AVL Bal is Rs. 41,605.18.",
            smsTimestampMillis = ts,
        )
        assertNotNull(mahaCredit)
        assertEquals("Bank of Maharashtra", mahaCredit!!.institutionName)
        assertEquals(EntryType.INCOME, mahaCredit.detectedType)
        assertEquals(800_00L, mahaCredit.amountMinor)
        assertEquals("4273", mahaCredit.accountLast4)
        assertEquals("947050133", mahaCredit.referenceId)
        assertEquals("Radhik", mahaCredit.merchant)
        // Must prefer explicit AVL Bal (41,605.18) over ledger A/c Bal (41,805.18)!
        assertEquals(41_605_18L, mahaCredit.reportedAvlBalanceMinor)

        // 2. Bank of Maharashtra (MAHABK) Debit with "Avail Bal:" and "for UPI/P2P/Paytm"
        val mahaDebit = IndianSmsEngine.parse(
            sender = "AD-MAHABK-T",
            body = "Your A/c No. XXXXXX1234 has been debited by INR 1,500.00 on 18-Dec-2026 for UPI/P2P/Paytm. Avail Bal: INR 12,450.65.",
            smsTimestampMillis = ts,
        )
        assertNotNull(mahaDebit)
        assertEquals(EntryType.EXPENSE, mahaDebit!!.detectedType)
        assertEquals(1_500_00L, mahaDebit.amountMinor)
        assertEquals("1234", mahaDebit.accountLast4)
        assertEquals("Paytm", mahaDebit.merchant)
        assertEquals(12_450_65L, mahaDebit.reportedAvlBalanceMinor)

        // 3. Maharashtra Co-op / Regional Banks (TJSB, SVC, Cosmos, Saraswat)
        assertEquals("TJSB Bank", IndianFinancialSenders.analyze("VM-TJSBNK-T").institution?.canonicalName)
        assertEquals("SVC Bank", IndianFinancialSenders.analyze("AD-SVCBNK-T").institution?.canonicalName)
        assertEquals("Cosmos Bank", IndianFinancialSenders.analyze("VM-COSMOS-T").institution?.canonicalName)
        assertEquals("Saraswat Bank", IndianFinancialSenders.analyze("AD-SRSWAT-T").institution?.canonicalName)

        // 4. Union Bank of India: "Txn of INR 1,500.00 done on UBI A/c XX9911" & "Your AC XX9988 ... by UPI-MYNTRA-9988776655@paytm"
        val ubiTxnDone = IndianSmsEngine.parse(
            sender = "VM-UBI-SMS-T",
            body = "Txn of INR 1,500.00 done on UBI A/c XX9911 on 18-Oct-26 by UPI/Trf. Ref 62819211. Bal INR 4,300.00.",
            smsTimestampMillis = ts,
        )
        assertNotNull(ubiTxnDone)
        assertEquals(1_500_00L, ubiTxnDone!!.amountMinor)
        assertEquals("9911", ubiTxnDone.accountLast4)
        assertEquals(4_300_00L, ubiTxnDone.reportedAvlBalanceMinor)

        val ubiAcNoSlash = IndianSmsEngine.parse(
            sender = "CB-UNIONB-T",
            body = "Your AC XX9988 is debited for Rs 750.00 on 12-OCT-26 by UPI-MYNTRA-9988776655@paytm (UPI Ref 529102384910).",
            smsTimestampMillis = ts,
        )
        assertNotNull(ubiAcNoSlash)
        assertEquals(750_00L, ubiAcNoSlash!!.amountMinor)
        assertEquals("9988", ubiAcNoSlash.accountLast4)
        assertEquals("Myntra", ubiAcNoSlash.merchant)
        assertEquals("529102384910", ubiAcNoSlash.referenceId)

        // 5. American Express India: "was used for" + 5-digit tail "ending 10005" -> normalized "0005"
        val amex = IndianSmsEngine.parse(
            sender = "AX-AMEXIN-T",
            body = "Amex Card ending 10005 was used for INR 5,499.00 at APPLE INDIA on 16-Dec-26. Available Credit Limit: INR 1,95,000.00.",
            smsTimestampMillis = ts,
        )
        assertNotNull(amex)
        assertTrue(amex!!.isCreditCardHint)
        assertEquals(5_499_00L, amex.amountMinor)
        assertEquals("0005", amex.accountLast4)
        assertEquals("Apple", amex.merchant)
        assertEquals(1_95_000_00L, amex.reportedAvlLimitMinor)

        // 6. ICICI Credit Card: noun "debit of INR 3,299.00" & "on INT*Swiggy"
        val iciciCardDebitOf = IndianSmsEngine.parse(
            sender = "AD-ICICIB-T",
            body = "Alert: ICICI Bank Credit Card XX3434 debit of INR 3,299.00 on 16-Dec-26 at FLIPKART. Info: Avl Lmt INR 2,10,000.",
            smsTimestampMillis = ts,
        )
        assertNotNull(iciciCardDebitOf)
        assertTrue(iciciCardDebitOf!!.isCreditCardHint)
        assertEquals(3_299_00L, iciciCardDebitOf.amountMinor)
        assertEquals("3434", iciciCardDebitOf.accountLast4)
        assertEquals("Flipkart", iciciCardDebitOf.merchant)

        val iciciIntStar = IndianSmsEngine.parse(
            sender = "AD-ICICIB-T",
            body = "INR 1,200.00 spent using ICICI Bank Card XX9100 on 14-Oct-26 on INT*Swiggy. Avl Limit: INR 8,811.73.",
            smsTimestampMillis = ts,
        )
        assertNotNull(iciciIntStar)
        assertEquals("Swiggy", iciciIntStar!!.merchant)
        assertEquals(8_811_73L, iciciIntStar.reportedAvlLimitMinor)

        // 7. Bank of Baroda: spaced mask "A/c XXX XX2168" + "Total Bal:" + single-line "from Baroda Bank AC ... to Amit Kumar"
        val bobCredit = IndianSmsEngine.parse(
            sender = "VM-BARODB-T",
            body = "Your A/c XXX XX2168 is credited by Rs. 4,542.00 on 14-10-26 Total Bal: Rs. 13,078.39 -Bank Of Baroda",
            smsTimestampMillis = ts,
        )
        assertNotNull(bobCredit)
        assertEquals(EntryType.INCOME, bobCredit!!.detectedType)
        assertEquals(4_542_00L, bobCredit.amountMinor)
        assertEquals("2168", bobCredit.accountLast4)
        assertEquals(13_078_39L, bobCredit.reportedAvlBalanceMinor)

        val bobDebitSingleLine = IndianSmsEngine.parse(
            sender = "VM-BOBTXN-T",
            body = "Rs. 650.00 debited from Baroda Bank AC XX2168 on 14-10-26 by UPI to Amit Kumar Ref: 315415598762.",
            smsTimestampMillis = ts,
        )
        assertNotNull(bobDebitSingleLine)
        assertEquals("2168", bobDebitSingleLine!!.accountLast4)
        assertEquals("Amit Kumar", bobDebitSingleLine.merchant)

        val hdfcSingleLine = IndianSmsEngine.parse(
            sender = "AX-HDFCBK-T",
            body = "Sent Rs.450.00 From HDFC Bank A/C *1234 To SHARMA GENERAL STORE On 14/10/26 Ref 000000000001",
            smsTimestampMillis = ts,
        )
        assertNotNull(hdfcSingleLine)
        assertEquals(450_00L, hdfcSingleLine!!.amountMinor)
        assertEquals("1234", hdfcSingleLine.accountLast4)
        assertEquals("Sharma General Store", hdfcSingleLine.merchant)

        // 8. SBI Glued "ur A/cX1690" & Unmasked 5-digit "A/C 33020"
        val sbiGlued = IndianSmsEngine.parse(
            sender = "A-SBIBNK-T",
            body = "Dear SBI UPI User, ur A/cX1690 credited by Rs 500.00 on 14-Oct-26 by (Ref no 320125212325)",
            smsTimestampMillis = ts,
        )
        assertNotNull(sbiGlued)
        assertEquals("1690", sbiGlued!!.accountLast4)
        assertEquals(500_00L, sbiGlued.amountMinor)

        val sbiUnmasked5 = IndianSmsEngine.parse(
            sender = "AD-SBIBNK-T",
            body = "A/C 33020 debited by 1,200.00 on 22-Oct-26 ref transfer to RAHUL SHARMA Ref No 302102120232",
            smsTimestampMillis = ts,
        )
        assertNotNull(sbiUnmasked5)
        assertEquals("3020", sbiUnmasked5!!.accountLast4)
        assertEquals(1_200_00L, sbiUnmasked5.amountMinor)
        assertEquals("Rahul Sharma", sbiUnmasked5.merchant)

        // 9. PNB leading "TRF To UPI-AMAN GUPTA-123(UPI Ref ...) for Rs 300.00 ... debited from PNB A/C XXXXXX4412"
        val pnbUpi = IndianSmsEngine.parse(
            sender = "VM-PNBSMS-T",
            body = "TRF To UPI-AMAN GUPTA-123(UPI Ref 6281920384) for Rs 300.00 on 14-10-26 debited from PNB A/C XXXXXX4412. Bal: Rs 8,920.10.",
            smsTimestampMillis = ts,
        )
        assertNotNull(pnbUpi)
        assertEquals(300_00L, pnbUpi!!.amountMinor)
        assertEquals("4412", pnbUpi.accountLast4)
        assertEquals("Aman Gupta", pnbUpi.merchant)
        assertEquals(8_920_10L, pnbUpi.reportedAvlBalanceMinor)

        // 10. Kotak "Avbl Lmt:", Yes Bank "paid to ... from a/c ending 4433", StanChart "Avl Bal/Lmt:", HSBC 2-digit "ending XX90"
        val kotakCard = IndianSmsEngine.parse(
            sender = "VM-KOTAKB-T",
            body = "INR 4,500.00 spent on Kotak Credit Card XX5678 at AMAZON PAY on 12-OCT-26. Avbl Lmt: INR 45,500.00.",
            smsTimestampMillis = ts,
        )
        assertNotNull(kotakCard)
        assertEquals(4_500_00L, kotakCard!!.amountMinor)
        assertEquals(45_500_00L, kotakCard.reportedAvlLimitMinor)

        val yesUpi = IndianSmsEngine.parse(
            sender = "VM-YESBNK-T",
            body = "INR 350.00 paid to bluetokai@ybl via UPI from a/c ending 4433 on 12-OCT-26. Ref: 628192736451. Avl Bal: INR 8,910.00.",
            smsTimestampMillis = ts,
        )
        assertNotNull(yesUpi)
        assertEquals(350_00L, yesUpi!!.amountMinor)
        assertEquals("4433", yesUpi.accountLast4)
        assertEquals("Bluetokai", yesUpi.merchant)

        val hsbc2Digit = IndianSmsEngine.parse(
            sender = "VM-HSBCIN-T",
            body = "HSBC Alert: INR 10,000.00 debited from a/c ending XX90 on 18-Oct-26. Ref: 72819011. Bal: INR 45,000.00.",
            smsTimestampMillis = ts,
        )
        assertNotNull(hsbc2Digit)
        assertEquals("90", hsbc2Digit!!.accountLast4)
        assertEquals(10_000_00L, hsbc2Digit.amountMinor)

        // 11. RuPay Credit Card on UPI vs Debit Card collision safety!
        val rupayCcOnUpi = IndianSmsEngine.parse(
            sender = "AX-HDFCBK-T",
            body = "Rs 250.00 debited from HDFC Bank Credit Card XX8899 on 16-Dec-26 to VPA merchant@okaxis (UPI Ref 418212345678). Avl Lmt: Rs 65,000.00.",
            smsTimestampMillis = ts,
        )
        assertNotNull(rupayCcOnUpi)
        assertTrue(rupayCcOnUpi!!.isCreditCardHint)
        assertFalse(rupayCcOnUpi.isDebitCardSpend)

        val collisionAccounts = listOf(
            Account(id = 10L, name = "SBI Savings", kind = AccountKind.BANK, last4Digits = "1690"),
            Account(id = 20L, name = "SBI Card", kind = AccountKind.CREDIT_CARD, last4Digits = "4321"),
            Account(id = 30L, name = "HDFC Bank", kind = AccountKind.BANK, last4Digits = "8899"),
            Account(id = 40L, name = "HDFC Tata Neu RuPay", kind = AccountKind.CREDIT_CARD, last4Digits = "8899"),
        )
        // RuPay CC on UPI ending 8899 must ONLY match Credit Card (id=40), NEVER Bank (id=30)!
        val matchedRupayCc = IndianSmsEngine.matchAccountForSms(
            last4 = rupayCcOnUpi.accountLast4,
            isCreditCardHint = rupayCcOnUpi.isCreditCardHint,
            accounts = collisionAccounts,
            senderCore = rupayCcOnUpi.senderCore,
        )
        assertEquals(40L, matchedRupayCc?.id)

        // SBI Debit Card ending 4321 must NEVER match Credit Card ending 4321 (id=20); bridges to SBI Savings (id=10)!
        val sbiDebit4321 = IndianSmsEngine.parse(
            "A-SBIBNK-T",
            "Rs 1,240.00 spent on SBI Debit Card XX4321 on 14-Oct-26 at POS-Amazon India. Avl Bal: Rs 14,520.30.",
            ts
        )!!
        val matchedDebitBridge = IndianSmsEngine.matchAccountForSms(
            last4 = sbiDebit4321.accountLast4,
            isCreditCardHint = sbiDebit4321.isCreditCardHint,
            accounts = collisionAccounts,
            senderCore = sbiDebit4321.senderCore,
            isDebitCardSpend = sbiDebit4321.isDebitCardSpend,
        )
        assertEquals(10L, matchedDebitBridge?.id)

        // 12. International / Foreign Currency Safety:
        // Case A: Both USD & "(approx INR 8,400.00)" present -> picks INR 8,400, ready to confirm!
        val fxWithApproxInr = IndianSmsEngine.parse(
            sender = "AX-HDFCBK-T",
            body = "Txn of USD 100.00 (approx INR 8,400.00) done on HDFC Bank Credit Card XX8899 at OPENAI on 16-12-26. Avail. Lmt: INR 1,25,000.00.",
            smsTimestampMillis = ts,
        )
        assertNotNull(fxWithApproxInr)
        assertEquals("INR", fxWithApproxInr!!.detectedCurrencyCode)
        assertEquals(8_400_00L, fxWithApproxInr.amountMinor)
        assertEquals("USD 100.00", fxWithApproxInr.foreignAmountDisplay)
        assertTrue(fxWithApproxInr.suggestedTitle.contains("USD 100.00"))

        // Case B: Foreign currency ONLY ("USD 20.00") even when Avail. Lmt is in INR -> must stage as USD and DISABLE Confirm!
        val fxOnlyUsd = IndianSmsEngine.parse(
            sender = "AX-HDFCBK-T",
            body = "Txn of USD 20.00 done on HDFC Bank Credit Card XX8899 at ANTHROPIC on 16-12-26. Avail. Lmt: INR 1,40,000.00.",
            smsTimestampMillis = ts,
        )
        assertNotNull(fxOnlyUsd)
        assertEquals("USD", fxOnlyUsd!!.detectedCurrencyCode)
        assertEquals("USD 20.00", fxOnlyUsd.foreignAmountDisplay)
        assertEquals(1_40_000_00L, fxOnlyUsd.reportedAvlLimitMinor)

        val stagedForeignItem = PendingSmsItem(
            externalKey = fxOnlyUsd.externalKey,
            sender = fxOnlyUsd.sender,
            rawBody = fxOnlyUsd.rawBody,
            smsTimestampMillis = ts,
            epochDay = fxOnlyUsd.epochDay,
            detectedType = fxOnlyUsd.detectedType,
            amountMinor = fxOnlyUsd.amountMinor,
            accountLast4 = fxOnlyUsd.accountLast4,
            isCreditCardHint = fxOnlyUsd.isCreditCardHint,
            matchedAccountId = 40L,
            suggestedTitle = fxOnlyUsd.suggestedTitle,
            detectedCurrencyCode = fxOnlyUsd.detectedCurrencyCode,
            foreignAmountDisplay = fxOnlyUsd.foreignAmountDisplay,
        )
        assertTrue(stagedForeignItem.requiresManualCurrencyConversion("INR"))
        assertFalse(isPendingSmsReadyToConfirm(stagedForeignItem, "INR"))
    }

    @Test
    fun indianBankAndRupayCardSmsFormats_100PercentAccuracyAcrossHdfcAndMahaBank() {
        val dec17Ts = LocalDate.of(2026, 12, 17).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        // 1. HDFC RuPay Credit Card on UPI ("Txn Rs.347.00" + yearless "On 26-11" + space "by UPI 600100200301" + "SMS BLOCK CC 4111")
        val hdfcRupay1 = IndianSmsEngine.parse(
            sender = "JX-HDFCBK-S",
            body = "Txn Rs.347.00\nOn HDFC Bank Card 4111\nAt *ABCD@ybl\nby UPI 600100200301\nOn 26-11\nNot You?\nCall 18002586161/SMS BLOCK CC 4111 to\n7308080808",
            smsTimestampMillis = dec17Ts,
        )
        assertNotNull(hdfcRupay1)
        assertEquals(EntryType.EXPENSE, hdfcRupay1!!.detectedType)
        assertTrue(hdfcRupay1.isCreditCardHint)
        assertEquals(347_00L, hdfcRupay1.amountMinor)
        assertEquals("4111", hdfcRupay1.accountLast4)
        assertEquals("600100200301", hdfcRupay1.referenceId)
        assertEquals(LocalDate.of(2026, 11, 26).toEpochDay(), hdfcRupay1.epochDay)

        // 2. HDFC RuPay Credit Card on UPI with "At NA" and masked numeric "*7766@okbizaxis" -> clean "UPI Card Spend"
        val hdfcRupayNa = IndianSmsEngine.parse(
            sender = "VM-HDFCBK-S",
            body = "Txn Rs.100.00\nOn HDFC Bank Card 4111\nAt NA\nby UPI 600100200302\nOn 02-12\nNot You?\nCall 18002586161/SMS BLOCK CC 4111 to 7308080808",
            smsTimestampMillis = dec17Ts,
        )
        assertNotNull(hdfcRupayNa)
        assertEquals("", hdfcRupayNa!!.merchant)
        assertEquals("UPI Card Spend", hdfcRupayNa.suggestedTitle)
        assertEquals(LocalDate.of(2026, 12, 2).toEpochDay(), hdfcRupayNa.epochDay)

        val hdfcRupayNumericQr = IndianSmsEngine.parse(
            sender = "VM-HDFCBK-S",
            body = "Txn Rs.40.00\nOn HDFC Bank Card 4111\nAt *7766@okbizaxis\nby UPI 600100200303\nOn 03-12\nNot You?\nCall 18002586161/SMS BLOCK CC 4111 to 7308080808",
            smsTimestampMillis = dec17Ts,
        )
        assertNotNull(hdfcRupayNumericQr)
        assertEquals("", hdfcRupayNumericQr!!.merchant)
        assertEquals("UPI Card Spend", hdfcRupayNumericQr.suggestedTitle)

        // 3. HDFC Credit Card Refund ("Rs. 2 refunded by AMAZON on 20/NOV/2026 & adjusted against HDFC Bank Credit Card 4111")
        val hdfcCardRefund = IndianSmsEngine.parse(
            sender = "VD-HDFCBK-S",
            body = "Alert! Rs. 2 refunded by AMAZON on 20/NOV/2026 & adjusted against HDFC Bank Credit Card 4111 View updated balance here:https://1.hdfc.bank.in/HDFCBK/s/demoRef1",
            smsTimestampMillis = dec17Ts,
        )
        assertNotNull(hdfcCardRefund)
        assertEquals(EntryType.INCOME, hdfcCardRefund!!.detectedType)
        assertTrue(hdfcCardRefund.isCreditCardHint)
        assertEquals(2_00L, hdfcCardRefund.amountMinor)
        assertEquals("4111", hdfcCardRefund.accountLast4)
        assertEquals("Amazon", hdfcCardRefund.merchant)
        assertEquals("Refund · Amazon", hdfcCardRefund.suggestedTitle)
        assertEquals(LocalDate.of(2026, 11, 20).toEpochDay(), hdfcCardRefund.epochDay)

        // 4. HDFC Credit Card Online Spend with ISO timestamp ("2026-12-09:14:18:57.Not You?")
        val hdfcGoogleCloud = IndianSmsEngine.parse(
            sender = "JD-HDFCBK-S",
            body = "Spent Rs.1000 On HDFC Bank Card 8899 At GOOGLECLOUD On 2026-12-09:14:18:57.Not You? To Block+Reissue Call 18002586161/SMS BLOCK CC 8899 to 7308080808",
            smsTimestampMillis = dec17Ts,
        )
        assertNotNull(hdfcGoogleCloud)
        assertEquals(1_000_00L, hdfcGoogleCloud!!.amountMinor)
        assertEquals("8899", hdfcGoogleCloud.accountLast4)
        assertEquals("Google Cloud", hdfcGoogleCloud.merchant)
        assertEquals(LocalDate.of(2026, 12, 9).toEpochDay(), hdfcGoogleCloud.epochDay)

        // 5. HDFC Credit Card Bill Payment Received (no space after dot: "ON 17-12-2026.YOUR AVAILABLE LIMIT IS RS. 40000.00")
        val hdfcCardBill = IndianSmsEngine.parse(
            sender = "AD-HDFCBK-S",
            body = "DEAR HDFCBANK CARDMEMBER, PAYMENT OF Rs. 3567.00 RECEIVED TOWARDS YOUR CREDIT CARD ENDING WITH 4111 ON 17-12-2026.YOUR AVAILABLE LIMIT IS RS. 40000.00",
            smsTimestampMillis = dec17Ts,
        )
        assertNotNull(hdfcCardBill)
        assertEquals(EntryType.CARD_BILL_PAYMENT, hdfcCardBill!!.detectedType)
        assertEquals(3_567_00L, hdfcCardBill.amountMinor)
        assertEquals("4111", hdfcCardBill.targetAccountLast4)
        assertEquals(40_000_00L, hdfcCardBill.reportedAvlLimitMinor)

        // 6. Bank of Maharashtra UPI Credit ("from ROHAN K M RRN: 600100200304" -> must NOT leave "Rrn" in name!)
        val mahaUpiCredit = IndianSmsEngine.parse(
            sender = "AX-MAHABK-S",
            body = "A/c X1122 credited with Rs. 120.00 on 08-Nov-26 from ROHAN K M RRN: 600100200304 -Bank of Maharashtra",
            smsTimestampMillis = dec17Ts,
        )
        assertNotNull(mahaUpiCredit)
        assertEquals(120_00L, mahaUpiCredit!!.amountMinor)
        assertEquals("1122", mahaUpiCredit.accountLast4)
        assertEquals("Rohan K M", mahaUpiCredit.merchant)
        assertEquals("600100200304", mahaUpiCredit.referenceId)

        // 7. Bank of Maharashtra AutoPay Execution Debit without A/c digits ("towards Google Cloud for GOOGLE AutoPay")
        val mahaAutopayExec = IndianSmsEngine.parse(
            sender = "VM-MAHABK-S",
            body = "Your account has been successfully debited with Rs 2.00 on 09-Dec-26 towards Google Cloud for GOOGLE AutoPay, RRN 600100200305-Bank of Maharashtra",
            smsTimestampMillis = dec17Ts,
        )
        assertNotNull(mahaAutopayExec)
        assertEquals(2_00L, mahaAutopayExec!!.amountMinor)
        assertEquals("Google Cloud", mahaAutopayExec.merchant)
        assertEquals("600100200305", mahaAutopayExec.referenceId)

        // 8. Bank of Maharashtra UPI Reversal Code ("by UPI_22102026_600100200306_RET_A100") & IMPS ("by IMPS 600100200307 from REMITTER")
        val mahaUpiRet = IndianSmsEngine.parse(
            sender = "AD-MAHABK-T",
            body = "Your a/c xxxx 1122 has been credited by INR 944.00 on 28-OCT-2026 by UPI_22102026_600100200306_RET_A100. A/c Bal is INR 1,287.91 CR and AVL Bal is INR 1,287.91-Bank of Maharashtra",
            smsTimestampMillis = dec17Ts,
        )
        assertNotNull(mahaUpiRet)
        assertEquals(944_00L, mahaUpiRet!!.amountMinor)
        assertEquals("600100200306", mahaUpiRet.referenceId)
        assertEquals("UPI Reversal / Refund", mahaUpiRet.suggestedTitle)
        assertEquals(1_287_91L, mahaUpiRet.reportedAvlBalanceMinor)

        val mahaImps = IndianSmsEngine.parse(
            sender = "VA-MAHABK-S",
            body = "Your A/c No xx 1122 has been credited by INR 1.00 on 15-DEC-2026 by IMPS 600100200307 from REMITTER. A/c Bal is INR 2,832.12 CR and AVL Bal INR 2,832.12-Bank of Maharashtra",
            smsTimestampMillis = dec17Ts,
        )
        assertNotNull(mahaImps)
        assertEquals(1_00L, mahaImps!!.amountMinor)
        assertEquals("600100200307", mahaImps.referenceId)
        assertEquals("Bank Credit", mahaImps.suggestedTitle)

        // 9. Non-Transactions MUST all return null!
        assertNull(
            IndianSmsEngine.parse(
                "VA-MAHABK-S",
                "Your AutoPay mandate with ASPRESENTED is successfully created towards Google Cloud from 09-Dec-26 to 31-Dec-36 for Rs 15000.00, RRN 600100200308-Bank of Maharashtra",
                dec17Ts
            )
        )
        assertNull(
            IndianSmsEngine.parse(
                "AD-HDFCBK-S",
                "AutoPay Active!\nFor Google Cloud\nStarting:09/12/2026\nMandate ID:DEMO123456\nOn HDFC Bank Card 8899",
                dec17Ts
            )
        )
        assertNull(
            IndianSmsEngine.parse(
                "VD-HDFCBK-S",
                "Update!\nFrom 1 Jan 2027, HDFC Bank will stop UPI SMS alerts up to Rs.500. All UPI email alerts continue.",
                dec17Ts
            )
        )
        assertNull(
            IndianSmsEngine.parse(
                "VM-HDFCBK-S",
                "Rs.250 Awaits:\nRs.250 benefit is ready in your Digital Rupee wallet as your HDFC Bank Credit Card is activated.",
                dec17Ts
            )
        )
        assertNull(
            IndianSmsEngine.parse(
                "JM-HDFCBK-S",
                "Your transaction on HDFC Bank card for 0.00 at Visa Provisioning Serv is declined due to wrong input of ExpiryDate or CVV. Please try again.",
                dec17Ts
            )
        )
    }

    @Test
    fun step3_creditCardRefundsWaiversAndAccountingSemantics() {
        val ts = System.currentTimeMillis()
        val streams = listOf(
            IncomeStream(id = 1L, name = "Primary Salary", emoji = "💼"),
            IncomeStream(id = 2L, name = "Gifts", emoji = "🎁"),
        )

        // 1. SBI Card Refund ("credited to your SBI Credit Card ... towards Reversal from AMAZON")
        // MUST be EntryType.INCOME with isCreditCardHint=true & suggestedStreamId=null, NEVER misclassified as CARD_BILL_PAYMENT!
        val sbiCardRefund = IndianSmsEngine.parse(
            sender = "VM-SBICRD-S",
            body = "Rs. 1,500.00 credited to your SBI Credit Card ending 9876 towards Reversal from AMAZON on 17/12/26.",
            smsTimestampMillis = ts,
        )
        assertNotNull(sbiCardRefund)
        assertEquals(EntryType.INCOME, sbiCardRefund!!.detectedType)
        assertTrue(sbiCardRefund.isCreditCardHint)
        assertEquals(1_500_00L, sbiCardRefund.amountMinor)
        assertEquals("9876", sbiCardRefund.accountLast4)
        assertEquals("Amazon", sbiCardRefund.merchant)
        assertEquals("Refund · Amazon", sbiCardRefund.suggestedTitle)
        assertNull(
            IndianSmsEngine.suggestIncomeStreamId(
                title = sbiCardRefund.suggestedTitle,
                rawBody = sbiCardRefund.rawBody,
                streams = streams,
                isCreditCardHint = sbiCardRefund.isCreditCardHint,
            )
        )

        // 2. Fuel Surcharge Waiver (both "credited to your ... Credit Card" and "has been waived on SBI Card")
        val hdfcFuelWaiver = IndianSmsEngine.parse(
            sender = "AD-HDFCBK-S",
            body = "Fuel surcharge waiver of Rs. 45.00 has been credited to your HDFC Bank Credit Card ending 4111 on 17-12-2026.",
            smsTimestampMillis = ts,
        )
        assertNotNull(hdfcFuelWaiver)
        assertEquals(EntryType.INCOME, hdfcFuelWaiver!!.detectedType)
        assertTrue(hdfcFuelWaiver.isCreditCardHint)
        assertEquals(45_00L, hdfcFuelWaiver.amountMinor)
        assertEquals("4111", hdfcFuelWaiver.accountLast4)
        assertEquals("Fuel Surcharge Waiver", hdfcFuelWaiver.suggestedTitle)

        val sbiFuelWaived = IndianSmsEngine.parse(
            sender = "VM-SBICRD-S",
            body = "Your fuel surcharge of INR 75.00 has been waived on SBI Card XX9876 on 17-Dec-26.",
            smsTimestampMillis = ts,
        )
        assertNotNull(sbiFuelWaived)
        assertEquals(EntryType.INCOME, sbiFuelWaived!!.detectedType)
        assertTrue(sbiFuelWaived.isCreditCardHint)
        assertEquals(75_00L, sbiFuelWaived.amountMinor)
        assertEquals("Fuel Surcharge Waiver", sbiFuelWaived.suggestedTitle)

        // 3. ICICI Card Reversal ("Reversal of INR 320.00 on ICICI Bank Credit Card XX4455 at SWIGGY")
        val iciciCardReversal = IndianSmsEngine.parse(
            sender = "AD-ICICIB-S",
            body = "Reversal of INR 320.00 on ICICI Bank Credit Card XX4455 at SWIGGY on 17-Dec-26.",
            smsTimestampMillis = ts,
        )
        assertNotNull(iciciCardReversal)
        assertEquals(EntryType.INCOME, iciciCardReversal!!.detectedType)
        assertTrue(iciciCardReversal.isCreditCardHint)
        assertEquals(320_00L, iciciCardReversal.amountMinor)
        assertEquals("Swiggy", iciciCardReversal.merchant)
        assertEquals("Refund · Swiggy", iciciCardReversal.suggestedTitle)

        // 4. Completed Bank Reversal referencing an earlier failed UPI txn passes Gate 2, whereas actual failed txn is blocked!
        val completedFailedReversal = IndianSmsEngine.parse(
            sender = "A-SBIBNK-S",
            body = "Dear Customer, Rs. 500.00 has been credited to your A/c XX1234 on 17-12-26 towards reversal of failed UPI txn Ref 635198765432. Avl Bal: Rs. 15,500.00",
            smsTimestampMillis = ts,
        )
        assertNotNull(completedFailedReversal)
        assertEquals(EntryType.INCOME, completedFailedReversal!!.detectedType)
        assertEquals(500_00L, completedFailedReversal.amountMinor)

        assertNull(
            IndianSmsEngine.parse(
                "A-SBIBNK-S",
                "Your UPI txn of Rs. 500.00 to ZOMATO failed. If debited, amount will be reversed within 3 working days.",
                ts
            )
        )

        // 5. Credit Card Cycle Summary & Earned Income Exclusion Accounting:
        // Billed statement = ₹3,000 (on Dec 1), new unbilled swipe = ₹2,000 (Dec 12), unbilled refund = ₹500 (Dec 14) -> totalOwed = ₹4,500.
        // Unbilled MUST drop to ₹1,500 while Statement Due stays ₹3,000!
        val today = LocalDate.of(2026, 12, 17).toEpochDay()
        val card = Account(
            id = 50L,
            name = "HDFC Millennia",
            kind = AccountKind.CREDIT_CARD,
            creditLimitMinor = 1_00_000_00L,
            billingDayOfMonth = 10,
            dueDayOfMonth = 28,
            cachedBalanceMinor = 4_500_00L,
        )
        val bank = Account(id = 10L, name = "Bank of Maharashtra", kind = AccountKind.BANK)
        val entries = listOf(
            LedgerEntry(id = 1L, type = EntryType.EXPENSE, amountMinor = 3_000_00L, baseAmountMinor = 3_000_00L, title = "Amazon", accountId = 50L, epochDay = LocalDate.of(2026, 12, 5).toEpochDay()),
            LedgerEntry(id = 2L, type = EntryType.EXPENSE, amountMinor = 2_000_00L, baseAmountMinor = 2_000_00L, title = "Flipkart", accountId = 50L, epochDay = LocalDate.of(2026, 12, 12).toEpochDay()),
            LedgerEntry(id = 3L, type = EntryType.INCOME, amountMinor = 500_00L, baseAmountMinor = 500_00L, accountId = 50L, title = "Refund · Amazon", incomeStreamId = null, epochDay = LocalDate.of(2026, 12, 14).toEpochDay()),
            LedgerEntry(id = 4L, type = EntryType.INCOME, amountMinor = 60_000_00L, baseAmountMinor = 60_000_00L, accountId = 10L, title = "Salary Credit", incomeStreamId = 1L, epochDay = LocalDate.of(2026, 12, 1).toEpochDay()),
            LedgerEntry(id = 5L, type = EntryType.INCOME, amountMinor = 347_00L, baseAmountMinor = 347_00L, accountId = 10L, title = "UPI Reversal / Refund", incomeStreamId = null, epochDay = LocalDate.of(2026, 12, 15).toEpochDay()),
        )
        val summary = TallyRepository.computeCreditCardSummary(card, entries, emptyList(), today)
        assertEquals(3_000_00L, summary.statementDueMinor)
        assertEquals(1_500_00L, summary.unbilledMinor)

        val accMap = mapOf(10L to bank, 50L to card)
        assertTrue(IndianSmsEngine.isNonIncomeRefundOrCardCredit(entries[2], accMap)) // Card refund -> NOT earned income
        assertFalse(IndianSmsEngine.isNonIncomeRefundOrCardCredit(entries[3], accMap)) // Salary -> Earned income
        assertTrue(IndianSmsEngine.isNonIncomeRefundOrCardCredit(entries[4], accMap)) // Unstreamed UPI reversal -> NOT earned income
    }

    @Test
    fun step3_paymentGatewayCleanerAnd300IndianMerchantCategories() {
        // Default 6 Tally seeded categories
        val defaultCats = listOf(
            Category(id = 1L, name = "Food & Dining", emoji = "🍜"),
            Category(id = 2L, name = "Groceries", emoji = "🛒"),
            Category(id = 3L, name = "Bills & Rent", emoji = "🏠"),
            Category(id = 4L, name = "Transport", emoji = "🚕"),
            Category(id = 5L, name = "Shopping", emoji = "🛍️"),
            Category(id = 6L, name = "Health", emoji = "❤️"),
        )

        // 1. Payment-Gateway & POS Terminal Aggregator Prefix Stripping
        assertEquals("Blinkit", IndianSmsEngine.cleanMerchantName("RAZORPAY*BLINKIT"))
        assertEquals("Swiggy Instamart", IndianSmsEngine.cleanMerchantName("RZP*SWIGGY INSTAMART"))
        assertEquals("IRCTC", IndianSmsEngine.cleanMerchantName("PAYU*IRCTC"))
        assertEquals("MSRTC", IndianSmsEngine.cleanMerchantName("CCAVENUE*MSRTC"))
        assertEquals("MSEDCL", IndianSmsEngine.cleanMerchantName("BILLDESK*MSEDCL"))
        assertEquals("Uber", IndianSmsEngine.cleanMerchantName("PAYTM*UBER INDIA"))
        assertEquals("Sharma Sweets", IndianSmsEngine.cleanMerchantName("BHARATPE*SHARMA SWEETS"))
        assertEquals("Wellness Forever", IndianSmsEngine.cleanMerchantName("PHONEPE*WELLNESS FOREVER"))
        assertEquals("DMart", IndianSmsEngine.cleanMerchantName("PINELABS*DMART"))
        assertEquals("Croma", IndianSmsEngine.cleanMerchantName("WORLDLINE*CROMA"))
        assertEquals("Netflix", IndianSmsEngine.cleanMerchantName("CYBS*NETFLIX.COM"))
        assertEquals("YouTube", IndianSmsEngine.cleanMerchantName("GOOGLE *YouTube"))
        assertEquals("Google Cloud", IndianSmsEngine.cleanMerchantName("GOOGLE *CLOUD"))
        assertEquals("Google Cloud", IndianSmsEngine.cleanMerchantName("GOOGLECLOUD"))
        assertEquals("Apple", IndianSmsEngine.cleanMerchantName("CYBS*APPLE.COM/BILL"))
        assertEquals("Amazon", IndianSmsEngine.cleanMerchantName("WWW.AMAZON.IN"))
        assertEquals("Chitale Bandhu Mithaiwale", IndianSmsEngine.cleanMerchantName("M/S CHITALE BANDHU MITHAIWALE PUNE IN"))
        // Standalone wallet/gateway names without a sub-merchant remain intact!
        assertEquals("Amazon Pay", IndianSmsEngine.cleanMerchantName("Amazon Pay"))
        assertEquals("Paytm", IndianSmsEngine.cleanMerchantName("Paytm"))

        // 2. Accurate Category Mapping across Maharashtra & Pan-India Merchants
        fun catFor(merchant: String, body: String = ""): Long? =
            IndianSmsEngine.suggestCategoryId(merchant, merchant, body, defaultCats, emptyList())

        assertEquals(4L, catFor("MSRTC")) // Transport
        assertEquals(4L, catFor("Indian Railways")) // Transport
        assertEquals(4L, catFor("MahaMetro")) // Transport
        assertEquals(4L, catFor("PMPML")) // Transport
        assertEquals(4L, catFor("Thambaram Cloak")) // Transport
        assertEquals(3L, catFor("MSEDCL")) // Bills & Rent
        assertEquals(3L, catFor("Mahanagar Gas")) // Bills & Rent
        assertEquals(3L, catFor("Google Cloud")) // Subscriptions/Cloud -> Bills & Rent on default 6-category setup!
        assertEquals(3L, catFor("Netflix")) // Subscriptions -> Bills & Rent (NOT Food & Dining!)
        assertEquals(1L, catFor("Adyar Ananda Bh")) // Food & Dining
        assertEquals(1L, catFor("Chitale Bandhu")) // Food & Dining
        assertEquals(2L, catFor("Swiggy Instamart")) // Groceries (NOT Food & Dining!)
        assertEquals(2L, catFor("DMart")) // Groceries
        assertEquals(5L, catFor("Ekart")) // Shopping
        assertEquals(5L, catFor("Flipkart Payments")) // Shopping
        assertEquals(5L, catFor("BookMyShow")) // Entertainment -> Shopping (Lifestyle) on default 6-category setup
        assertEquals(6L, catFor("Wellness Forever")) // Health
        assertEquals(6L, catFor("Noble Plus")) // Health

        // 3. Merchant probe takes priority over payment app mentioned in raw SMS body, & word boundaries prevent "ola" inside "Chocolate"!
        assertEquals(4L, catFor("MSRTC", "Paid Rs 240 to MSRTC via Amazon Pay"))
        assertEquals(1L, catFor("Chocolate Bakery")) // Must NOT match "ola" -> Transport!
    }

    @Test
    fun step3_bidirectionalCrossSmsCardBillAndSelfTransferPairing() {
        val ts = 1_765_960_000_000L
        val mahaBank = Account(id = 1L, name = "Bank of Maharashtra", kind = AccountKind.BANK, last4Digits = "1122")
        val hdfcBank = Account(id = 2L, name = "HDFC Savings", kind = AccountKind.BANK, last4Digits = "5500")
        val hdfcCard8899 = Account(id = 3L, name = "HDFC Swiggy Card", kind = AccountKind.CREDIT_CARD, last4Digits = "8899")
        val hdfcCardUnlinked = Account(id = 4L, name = "HDFC RuPay Card", kind = AccountKind.CREDIT_CARD, last4Digits = "")
        val allAccs = listOf(mahaBank, hdfcBank, hdfcCard8899, hdfcCardUnlinked)

        val bankBillSms = IndianSmsEngine.parse(
            sender = "VM-MAHABK-S",
            body = "A/c X1122 debited by Rs. 1002.00 for UPI payment to Amazon Pay on 17-Dec-26 RRN: 600100200401. Avail Bal: Rs. 18824.30 - Bank of Maharashtra",
            smsTimestampMillis = ts,
        )!!
        val cardReceiptSms = IndianSmsEngine.parse(
            sender = "AD-HDFCBK-S",
            body = "DEAR HDFCBANK CARDMEMBER, PAYMENT OF Rs. 1002.00 RECEIVED TOWARDS YOUR CREDIT CARD ENDING WITH 8899 ON 17-12-2026.YOUR AVAILABLE LIMIT IS RS. 40000.00",
            smsTimestampMillis = ts + 45_000L,
        )!!

        // Order A: Bank debit arrives first -> Card receipt arrives second
        val existingBankPending = PendingSmsItem(
            id = 101L,
            externalKey = bankBillSms.externalKey,
            sender = bankBillSms.sender,
            rawBody = bankBillSms.rawBody,
            smsTimestampMillis = bankBillSms.smsTimestampMillis,
            epochDay = bankBillSms.epochDay,
            detectedType = bankBillSms.detectedType,
            amountMinor = bankBillSms.amountMinor,
            accountLast4 = bankBillSms.accountLast4,
            isCreditCardHint = bankBillSms.isCreditCardHint,
            matchedAccountId = mahaBank.id,
            suggestedTitle = bankBillSms.suggestedTitle,
            merchant = bankBillSms.merchant,
            referenceId = bankBillSms.referenceId,
            reportedAvlBalanceMinor = bankBillSms.reportedAvlBalanceMinor,
        )
        val mergedBankFirst = TallyRepository.tryMergeIntoCardBillPayment(
            existing = existingBankPending,
            incoming = cardReceiptSms,
            incomingAcc = null,
            incomingTargetAcc = hdfcCard8899,
            allAccounts = allAccs,
        )
        assertNotNull(mergedBankFirst)
        assertEquals(EntryType.CARD_BILL_PAYMENT, mergedBankFirst!!.detectedType)
        assertEquals(mahaBank.id, mergedBankFirst.matchedAccountId)
        assertEquals(hdfcCard8899.id, mergedBankFirst.matchedTargetAccountId)
        assertEquals("HDFC Swiggy Card Bill Payment", mergedBankFirst.suggestedTitle)
        assertEquals(18_824_30L, mergedBankFirst.reportedAvlBalanceMinor)

        // Order B: Card receipt arrives first (even for an UNLINKED card ending 4111!) -> Bank "Amazon Pay Cred" arrives second
        val unlinkedCardReceipt = IndianSmsEngine.parse(
            sender = "AD-HDFCBK-S",
            body = "DEAR HDFCBANK CARDMEMBER, PAYMENT OF Rs. 3567.00 RECEIVED TOWARDS YOUR CREDIT CARD ENDING WITH 4111 ON 17-12-2026.",
            smsTimestampMillis = ts,
        )!!
        val amazonPayCredBank = IndianSmsEngine.parse(
            sender = "VM-MAHABK-S",
            body = "A/c X1122 debited by Rs. 3567.00 for UPI payment to Amazon Pay Cred on 17-Dec-26 RRN: 600100200402. Avail Bal: Rs. 15257.30 - Bank of Maharashtra",
            smsTimestampMillis = ts + 15_000L,
        )!!
        assertEquals(EntryType.CARD_BILL_PAYMENT, amazonPayCredBank.detectedType)

        val existingUnlinkedCardPending = PendingSmsItem(
            id = 102L,
            externalKey = unlinkedCardReceipt.externalKey,
            sender = unlinkedCardReceipt.sender,
            rawBody = unlinkedCardReceipt.rawBody,
            smsTimestampMillis = unlinkedCardReceipt.smsTimestampMillis,
            epochDay = unlinkedCardReceipt.epochDay,
            detectedType = unlinkedCardReceipt.detectedType,
            amountMinor = unlinkedCardReceipt.amountMinor,
            accountLast4 = unlinkedCardReceipt.accountLast4,
            targetAccountLast4 = unlinkedCardReceipt.targetAccountLast4,
            isCreditCardHint = true,
            matchedAccountId = null,
            matchedTargetAccountId = null, // 4111 not yet linked!
            suggestedTitle = unlinkedCardReceipt.suggestedTitle,
        )
        val mergedCardFirstUnlinked = TallyRepository.tryMergeIntoCardBillPayment(
            existing = existingUnlinkedCardPending,
            incoming = amazonPayCredBank,
            incomingAcc = mahaBank,
            incomingTargetAcc = null,
            allAccounts = allAccs,
        )
        assertNotNull(mergedCardFirstUnlinked)
        assertEquals(EntryType.CARD_BILL_PAYMENT, mergedCardFirstUnlinked!!.detectedType)
        assertEquals(mahaBank.id, mergedCardFirstUnlinked.matchedAccountId)
        assertNull(mergedCardFirstUnlinked.matchedTargetAccountId)
        assertEquals("4111", mergedCardFirstUnlinked.targetAccountLast4)
        assertEquals("Credit Card ••4111 Bill Payment", mergedCardFirstUnlinked.suggestedTitle)

        // Retail Guard: A ₹1,002 Zomato food order must NEVER merge into a ₹1,002 Card Bill Payment!
        val zomatoPending = existingBankPending.copy(merchant = "Zomato", suggestedTitle = "Zomato", rawBody = "Debited Rs 1002 to Zomato")
        assertNull(
            TallyRepository.tryMergeIntoCardBillPayment(
                existing = zomatoPending,
                incoming = cardReceiptSms,
                incomingAcc = null,
                incomingTargetAcc = hdfcCard8899,
                allAccounts = allAccs,
            )
        )

        // Self-Transfer Pairing:
        // 1) Merges when user's own name ("Aarav") is counterparty across two owned liquid banks
        val selfDebit = IndianSmsEngine.parse(
            "AX-HDFCBK-S",
            "Sent Rs.5000.00 From HDFC Bank A/C *5500 To AARAV PATIL On 17/12/26",
            ts
        )!!
        val selfCredit = IndianSmsEngine.parse(
            "VM-MAHABK-S",
            "Your A/c X1122 is credited by Rs. 5000.00 on 17-12-26. Avail Bal: Rs. 23824.30 - Bank of Maharashtra",
            ts + 120_000L
        )!!
        val selfDebitPending = PendingSmsItem(
            id = 103L,
            externalKey = selfDebit.externalKey,
            sender = selfDebit.sender,
            rawBody = selfDebit.rawBody,
            smsTimestampMillis = selfDebit.smsTimestampMillis,
            epochDay = selfDebit.epochDay,
            detectedType = selfDebit.detectedType,
            amountMinor = selfDebit.amountMinor,
            accountLast4 = selfDebit.accountLast4,
            matchedAccountId = hdfcBank.id,
            suggestedTitle = selfDebit.suggestedTitle,
            merchant = selfDebit.merchant,
        )
        val mergedSelfTransfer = TallyRepository.tryMergeIntoSelfTransfer(
            existing = selfDebitPending,
            incoming = selfCredit,
            incomingAcc = mahaBank,
            allAccounts = allAccs,
            userName = "Aarav",
            hasMatchingReference = false,
        )
        assertNotNull(mergedSelfTransfer)
        assertEquals(EntryType.ACCOUNT_TRANSFER, mergedSelfTransfer!!.detectedType)
        assertEquals(hdfcBank.id, mergedSelfTransfer.matchedAccountId)
        assertEquals(mahaBank.id, mergedSelfTransfer.matchedTargetAccountId)
        assertEquals("HDFC Savings → Bank of Maharashtra", mergedSelfTransfer.suggestedTitle)

        // 2) Rejects merging two separate UPI transactions with DIFFERENT 12-digit UPI RRNs!
        val diffRrnDebit = selfDebitPending.copy(merchant = "Amit", referenceId = "635111111111")
        val diffRrnCredit = selfCredit.copy(referenceId = "635122222222")
        assertNull(
            TallyRepository.tryMergeIntoSelfTransfer(
                existing = diffRrnDebit,
                incoming = diffRrnCredit,
                incomingAcc = mahaBank,
                allAccounts = allAccs,
                userName = "Aarav",
                hasMatchingReference = false,
            )
        )
    }

    private data class BenchmarkPositiveSms(
        val id: String,
        val sender: String,
        val body: String,
        val expectedType: String,
        val expectedAmountMinor: Long,
        val expectedCreditCard: Boolean = false,
        val expectedCurrency: String = "INR",
    )

    @Test
    fun step4_confidenceAssessmentAnd120AuthenticIndianSmsCorpusBenchmark() {
        val ts = LocalDate.of(2026, 12, 17).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        // Part A: Non-Blocking Tier-3 Enrichment Confidence & Institution Assessment
        val richMahaSms = IndianSmsEngine.parse(
            sender = "VM-MAHABK-S",
            body = "A/c X1122 debited by Rs. 240.00 for UPI payment to MSRTC on 17-Dec-26 RRN: 635117350001. Avail Bal: Rs. 18584.30 - Bank of Maharashtra",
            smsTimestampMillis = ts,
        )!!
        val richAssessment = IndianSmsEngine.assessParsedSms(richMahaSms)
        assertEquals("Bank of Maharashtra", richAssessment.displayInstitution)
        assertEquals(5, richAssessment.signalCount)
        assertEquals(SmsConfidenceTier.VERIFIED, richAssessment.tier)

        val pairedPending = PendingSmsItem(
            externalKey = "pair_1",
            sender = "VM-MAHABK-S",
            rawBody = "A/c X1122 debited by Rs. 1002.00\n---\nPAYMENT OF Rs. 1002.00 RECEIVED TOWARDS CREDIT CARD 8899",
            smsTimestampMillis = ts,
            epochDay = LocalDate.of(2026, 12, 17).toEpochDay(),
            detectedType = EntryType.CARD_BILL_PAYMENT,
            amountMinor = 1_002_00L,
            accountLast4 = "1122",
            targetAccountLast4 = "8899",
            isCreditCardHint = false,
            suggestedTitle = "HDFC Card Bill Payment",
        )
        val pairedAssessment = IndianSmsEngine.assessPendingSms(pairedPending)
        assertTrue(pairedAssessment.isPairedTwoSms)
        assertEquals(SmsConfidenceTier.VERIFIED, pairedAssessment.tier)

        val minimalCoopSms = IndianSmsEngine.parse(
            sender = "VM-LOCBNK-T",
            body = "Rs. 500.00 debited from A/c XX4321.",
            smsTimestampMillis = ts,
        )!!
        val minimalAssessment = IndianSmsEngine.assessParsedSms(minimalCoopSms)
        assertEquals("LOCBNK", minimalAssessment.displayInstitution)
        assertFalse(minimalAssessment.isKnownInstitution)
        assertEquals(1, minimalAssessment.signalCount)
        assertEquals(SmsConfidenceTier.BASIC, minimalAssessment.tier)

        // Part B: 85 Authentic Positive Indian Financial SMS across 75+ PSU, Private, Co-op, SFB, Foreign & Card Issuers
        val positiveCorpus = listOf(
            // --- 12 Public Sector Banks (PSUs) ---
            BenchmarkPositiveSms("PSU-01", "A-SBIBNK-S", "Dear UPI user A/C X1690 debited by 340.0 on date 17Dec26 trf to ZOMATO Refno 635112345678.", EntryType.EXPENSE, 340_00L),
            BenchmarkPositiveSms("PSU-02", "JD-SBIUPI-S", "Dear SBI UPI User, ur A/cX1690 credited by Rs 1,250.00 on 17Dec26 by RAHUL (Ref no 635199887766)", EntryType.INCOME, 1_250_00L),
            BenchmarkPositiveSms("PSU-03", "AD-ATMSBI-S", "Rs 2000.00 withdrawn at SBI ATM S1NW01 from A/c XX1690 on 17-Dec-26. Avl Bal Rs 14200.50.", EntryType.EXPENSE, 2_000_00L),
            BenchmarkPositiveSms("PSU-04", "CB-CBSSBI-T", "Your A/C XXXXX33020 Credited INR 58,400.00 on 01/12/26 -Deposit by NEFT SALARY. Avl Bal INR 72,100.00.", EntryType.INCOME, 58_400_00L),
            BenchmarkPositiveSms("PSU-05", "A-SBIPSG-S", "Rs 890.00 spent on SBI Debit Card XX4321 at POS DMART on 17-Dec-26. Avl Bal Rs 13310.50.", EntryType.EXPENSE, 890_00L),
            BenchmarkPositiveSms("PSU-06", "VM-MAHABK-S", "A/c X1122 debited by Rs. 145.00 for UPI payment to MSRTC on 17-Dec-26 RRN: 635111223344. Avail Bal: Rs. 18439.30 - Bank of Maharashtra", EntryType.EXPENSE, 145_00L),
            BenchmarkPositiveSms("PSU-07", "AX-MAHABK-S", "A/c X1122 credited with Rs. 650.00 on 17-Dec-26 from SANKET KULKARNI RRN: 635122334455 -Bank of Maharashtra", EntryType.INCOME, 650_00L),
            BenchmarkPositiveSms("PSU-08", "VA-MAHABK-S", "Your A/c No xx 1122 has been credited by INR 2,500.00 on 15-DEC-2026 by IMPS 634926081999 from REMITTER. A/c Bal is INR 21,000.00 CR and AVL Bal INR 21,000.00-Bank of Maharashtra", EntryType.INCOME, 2_500_00L),
            BenchmarkPositiveSms("PSU-09", "AD-BOMBNK-T", "Your a/c xxxx 1122 has been credited by INR 420.00 on 14-DEC-2026 by UPI_10122026_634500112233_RET_A1. A/c Bal is INR 21,420.00 CR and AVL Bal is INR 21,420.00-Bank of Maharashtra", EntryType.INCOME, 420_00L),
            BenchmarkPositiveSms("PSU-10", "VM-MAHABK-S", "Your account has been successfully debited with Rs 199.00 on 17-Dec-26 towards Spotify for SPOTIFY AutoPay, RRN 635199001122-Bank of Maharashtra", EntryType.EXPENSE, 199_00L),
            BenchmarkPositiveSms("PSU-11", "VM-BARODB-T", "Rs. 780.00 debited from Baroda Bank AC XX2168 on 17-12-26 by UPI to Wellness Forever Ref: 635177889900. Total Bal: Rs. 12,298.39", EntryType.EXPENSE, 780_00L),
            BenchmarkPositiveSms("PSU-12", "AD-BOBTXN-S", "Your A/c XXX XX2168 is credited by Rs. 3,200.00 on 17-12-26 Total Bal: Rs. 15,498.39 -Bank Of Baroda", EntryType.INCOME, 3_200_00L),
            BenchmarkPositiveSms("PSU-13", "VM-BOBCRD-S", "INR 1,499.00 spent on BOBCARD ending 6677 at RAZORPAY*BLINKIT on 17-Dec-26. Avl Limit: INR 48,501.00.", EntryType.EXPENSE, 1_499_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PSU-14", "VM-PNBSMS-T", "TRF To UPI-CHITALE BANDHU-123(UPI Ref 635144556677) for Rs 460.00 on 17-12-26 debited from PNB A/C XXXXXX4412. Bal: Rs 8,460.10.", EntryType.EXPENSE, 460_00L),
            BenchmarkPositiveSms("PSU-15", "AD-PUNBSB-S", "Ac XXXXX4412 Credited with Rs. 15,000.00 on 17-12-2026 by NEFT. Aval Bal Rs. 23,460.10 -PNB", EntryType.INCOME, 15_000_00L),
            BenchmarkPositiveSms("PSU-16", "VM-UBI-SMS-T", "Txn of INR 950.00 done on UBI A/c XX9911 on 17-Dec-26 by UPI/Trf. Ref 635133445566. Bal INR 5,100.00.", EntryType.EXPENSE, 950_00L),
            BenchmarkPositiveSms("PSU-17", "CB-UNIONB-T", "Your AC XX9988 is debited for Rs 1,299.00 on 17-DEC-26 by UPI-FLIPKART-9988776655@paytm (UPI Ref 635122110099).", EntryType.EXPENSE, 1_299_00L),
            BenchmarkPositiveSms("PSU-18", "AD-CNBKSMS-T", "An amount of INR 540.00 has been debited to your A/c XXX8812 on 17-12-2026 towards UPI/DR/635188776655/SWIGGY. Avail.bal INR 9,420.00 -Canara Bank", EntryType.EXPENSE, 540_00L),
            BenchmarkPositiveSms("PSU-19", "VM-CANBNK-S", "INR 4,000.00 credited to your A/c XXX8812 on 17-12-2026 via IMPS Ref 635100998877. Avl Bal INR 13,420.00 -Canara Bank", EntryType.INCOME, 4_000_00L),
            BenchmarkPositiveSms("PSU-20", "AD-BOIIND-T", "Rs. 620.00 debited A/c XX3344 and credited to MSEDCL via UPI Ref No 635166554433 on 17Dec26. Avl Bal Rs. 7,800.00 -BOI", EntryType.EXPENSE, 620_00L),
            BenchmarkPositiveSms("PSU-21", "VM-INDBNK-S", "Your A/c X9901 is debited Rs. 310.00 on 17-Dec-26 to ADYAR ANANDA BH. UPI Ref: 635155443322. Bal: Rs. 6,110.00 -Indian Bank", EntryType.EXPENSE, 310_00L),
            BenchmarkPositiveSms("PSU-22", "AD-INDBNK-S", "Rs. 85.00 debited from your FASTag A/c XX5500 at Toll Plaza: Khalapur on 17-Dec-26. Avl Bal: Rs. 615.00", EntryType.EXPENSE, 85_00L),
            BenchmarkPositiveSms("PSU-23", "VM-CENTBK-T", "Rs. 1,100.00 debited from Central Bank A/c XX7711 on 17-Dec-26 via UPI Ref 635144332211. Avl Bal Rs. 4,900.00", EntryType.EXPENSE, 1_100_00L),
            BenchmarkPositiveSms("PSU-24", "AD-IOBCHN-S", "Your IOB A/c XX6123 is debited by Rs. 275.00 on 17-Dec-26 for UPI/P2M/635133221100/IRCTC. Avl Bal Rs. 8,225.00", EntryType.EXPENSE, 275_00L),
            BenchmarkPositiveSms("PSU-25", "VM-UCOBNK-T", "A/c XX5109 debited with Rs. 450.00 on 17-12-2026 by UPI Ref 635122119988. Avl Bal Rs. 3,550.00 -UCO Bank", EntryType.EXPENSE, 450_00L),
            BenchmarkPositiveSms("PSU-26", "AD-PSBANK-S", "Your PSB A/c XX1984 is debited with INR 900.00 on 17-Dec-26 via IMPS Ref 635111009988. Avl Bal INR 11,100.00", EntryType.EXPENSE, 900_00L),

            // --- Private Sector Banks ---
            BenchmarkPositiveSms("PRV-01", "AX-HDFCBK-S", "Sent Rs.280.00\nFrom HDFC Bank A/C *5500\nTo PMPML\nOn 17/12/26\nRef 635112300001", EntryType.EXPENSE, 280_00L),
            BenchmarkPositiveSms("PRV-02", "JX-HDFCBK-S", "Txn Rs.520.00\nOn HDFC Bank Card 4111\nAt EKART\nby UPI 635112300002\nOn 17-12\nNot You?\nCall 18002586161/SMS BLOCK CC 4111 to 7308080808", EntryType.EXPENSE, 520_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-03", "JD-HDFCBK-S", "Spent Rs.1499 On HDFC Bank Card 8899 At PAYU*MYNTRA On 2026-12-17:11:18:57.Not You? SMS BLOCK CC 8899 to 7308080808", EntryType.EXPENSE, 1_499_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-04", "VD-HDFCBK-S", "Alert! Rs. 399 refunded by FLIPKART on 17/DEC/2026 & adjusted against HDFC Bank Credit Card 4111", EntryType.INCOME, 399_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-05", "AD-HDFCBK-S", "DEAR HDFCBANK CARDMEMBER, PAYMENT OF Rs. 8450.00 RECEIVED TOWARDS YOUR CREDIT CARD ENDING WITH 8899 ON 17-12-2026.YOUR AVAILABLE LIMIT IS RS. 95000.00", EntryType.CARD_BILL_PAYMENT, 8_450_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-06", "AX-HDFCBK-S", "Update! INR 92,000.00 deposited in HDFC Bank A/c XX5500 on 01-DEC-26 for NEFT Cr-INFOSYS-SALARY. Avl Bal INR 1,18,400.00", EntryType.INCOME, 92_000_00L),
            BenchmarkPositiveSms("PRV-07", "AD-HDFCBK-S", "Fuel surcharge waiver of Rs. 32.50 has been credited to your HDFC Bank Credit Card ending 8899 on 17-12-2026.", EntryType.INCOME, 32_50L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-08", "AX-HDFCBK-S", "Rs. 4,500.00 debited from HDFC Bank A/c XX5500 towards Credit Card Bill Payment via BillDesk CC Ref 635112300008.", EntryType.CARD_BILL_PAYMENT, 4_500_00L),
            BenchmarkPositiveSms("PRV-09", "AD-ICICIT-S", "ICICI Bank Acct XX4567 debited for Rs 265.00 on 17-Dec-26; BLUE TOKAI credited. UPI:635112300009. Avl Bal Rs 24,100.00", EntryType.EXPENSE, 265_00L),
            BenchmarkPositiveSms("PRV-10", "AD-ICICIB-T", "Alert: ICICI Bank Credit Card XX3434 debit of INR 2,150.00 on 17-Dec-26 at CROMA. Info: Avl Lmt INR 1,80,000.", EntryType.EXPENSE, 2_150_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-11", "AD-ICICIB-S", "Reversal of INR 450.00 on ICICI Bank Credit Card XX3434 at ZOMATO on 17-Dec-26.", EntryType.INCOME, 450_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-12", "AD-ICICIT-S", "Rs 10,000.00 debited from Acct XX4567 on 17-Dec-26 towards INDIAN CLEARING CORP GROWW SIP. UTR 635112300012.", EntryType.INVEST_BUY, 10_000_00L),
            BenchmarkPositiveSms("PRV-13", "AD-ICICIT-S", "Dear Customer, Acct XX4567 is credited with Rs 3,500.00 on 17-Dec-26 from PRIYA DESHMUKH. UPI:635112300013.", EntryType.INCOME, 3_500_00L),
            BenchmarkPositiveSms("PRV-14", "AX-AXISBK-S", "Spent INR 1,899.00\nAxis Bank Card no. XX9012\n17-12-26 14:20:10\nPINELABS*DECATHLON\nCurr O/s: INR 16,798.00\nAvl Lmt: INR 1,33,202.00", EntryType.EXPENSE, 1_899_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-15", "J-AXISBK-T", "INR 360.00 debited from A/c no. XX8123 on 17-12-26 at UPI/P2M/635112300015/ZEPTO. Avl Bal: INR 19,640.00", EntryType.EXPENSE, 360_00L),
            BenchmarkPositiveSms("PRV-16", "AX-AXISBK-S", "INR 1,200.00 credited to A/c no. XX8123 on 17-12-26. Info: NEFT/HDFC00001/DIVIDEND. Avl Bal: INR 20,840.00", EntryType.INCOME, 1_200_00L),
            BenchmarkPositiveSms("PRV-17", "VM-KOTAKB-T", "Sent Rs.180.00 from Kotak Bank AC X7744 to joshiwadewale@okicici on 17-12-26.UPI Ref 635112300017. Avl Bal Rs.9,820.00", EntryType.EXPENSE, 180_00L),
            BenchmarkPositiveSms("PRV-18", "VM-KOTAKB-T", "INR 3,499.00 spent on Kotak Credit Card XX5678 at WORLDLINE*VIJAY SALES on 17-DEC-26. Avbl Lmt: INR 42,001.00.", EntryType.EXPENSE, 3_499_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-19", "AD-IDFCFB-S", "Your IDFC FIRST Bank A/c XX6011 is debited by Rs. 410.00 on 17-Dec-26 towards UPI/MAHAMETRO Ref 635112300019. Avl Bal: Rs. 31,590.00", EntryType.EXPENSE, 410_00L),
            BenchmarkPositiveSms("PRV-20", "AD-IDFCCC-S", "INR 799.00 spent on IDFC FIRST Credit Card XX3022 at GOOGLE *YouTube on 17-Dec-26. Avl Lmt: INR 99,201.00", EntryType.EXPENSE, 799_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-21", "VM-INDUSB-T", "A/c *2233 debited by Rs 550.00 on 17-Dec-26 towards VPA nobleplus@ybl RRN 635112300021. Avl Bal/Lmt: INR 32,000.00", EntryType.EXPENSE, 550_00L),
            BenchmarkPositiveSms("PRV-22", "VM-INDUSC-T", "Txn of INR 2,200.00 on IndusInd Bank Credit Card *8811 at BOOKMYSHOW on 17-Dec-26. Total Avl Limit: INR 1,10,000.00", EntryType.EXPENSE, 2_200_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-23", "VM-YESBNK-T", "INR 490.00 paid to starbucks@ybl via UPI from a/c ending 4433 on 17-DEC-26. Ref: 635112300023. Avl Bal: INR 8,420.00.", EntryType.EXPENSE, 490_00L),
            BenchmarkPositiveSms("PRV-24", "BV-FEDERAL-T", "Rs 720.00 debited via UPI on 17-12-2026 to VPA Uber@axisbank from A/c XX5566. Ref:635112300024. Bal:Rs 14,280.00 -Federal Bank", EntryType.EXPENSE, 720_00L),
            BenchmarkPositiveSms("PRV-25", "AD-JUPITR-S", "Rs. 1,050.00 debited from your Jupiter Federal A/c XX5566 to BIGBASKET on 17-Dec-26. UPI Ref 635112300025.", EntryType.EXPENSE, 1_050_00L),
            BenchmarkPositiveSms("PRV-26", "VM-RBLBNK-S", "Your RBL Bank a/c ending XX45 is debited with INR 600.00 on 17-Dec-26 via UPI Ref 635112300026. Avl Bal INR 11,400.00", EntryType.EXPENSE, 600_00L),
            BenchmarkPositiveSms("PRV-27", "VM-RBLCRD-S", "INR 1,750.00 spent on RBL Bank Credit Card ending XX11 at APOLLO PHARMACY on 17-Dec-26. Avl Limit: INR 58,250.00", EntryType.EXPENSE, 1_750_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("PRV-28", "AD-IDBIBK-S", "IDBI Bank A/c XX8901 debited for Rs. 1,400.00 on 17-Dec-26; MAHANAGAR GAS credited. RRN 635112300028. Bal Rs 9,600.00", EntryType.EXPENSE, 1_400_00L),
            BenchmarkPositiveSms("PRV-29", "VM-BDNBNK-S", "Your Bandhan Bank A/c XX1029 is debited with INR 350.00 on 17-Dec-26 for UPI Ref 635112300029. Clear Bal INR 7,650.00", EntryType.EXPENSE, 350_00L),
            BenchmarkPositiveSms("PRV-30", "AD-SIBSMS-S", "SIB A/c XX7812 debited Rs. 480.00 on 17-12-26 for UPI to SARAVANA BHAVAN Ref 635112300030. Bal Rs. 12,520.00", EntryType.EXPENSE, 480_00L),
            BenchmarkPositiveSms("PRV-31", "VM-KTKBNK-S", "Your Karnataka Bank A/c XX3390 is debited for Rs.230.00 on 17-12-26 (UPI Ref 635112300031). Avl Bal Rs.6,770.00", EntryType.EXPENSE, 230_00L),
            BenchmarkPositiveSms("PRV-32", "AD-KVBSMS-S", "KVB A/c XX6712 debited by Rs. 840.00 on 17-Dec-26 towards UPI/635112300032/MEDPLUS. Bal: Rs. 15,160.00", EntryType.EXPENSE, 840_00L),
            BenchmarkPositiveSms("PRV-33", "VM-CUBANK-S", "CUB A/c XX9123 debited Rs. 510.00 on 17-Dec-26 via UPI Ref 635112300033. Avl Bal Rs. 10,490.00", EntryType.EXPENSE, 510_00L),
            BenchmarkPositiveSms("PRV-34", "AD-CSBBNK-S", "Your CSB Bank A/c XX4012 is debited for INR 295.00 on 17-Dec-26 via UPI Ref 635112300034. Bal INR 5,705.00", EntryType.EXPENSE, 295_00L),
            BenchmarkPositiveSms("PRV-35", "VM-DCBSMS-S", "DCB Bank A/c XX5088 debited with Rs. 1,150.00 on 17-Dec-26 via IMPS Ref 635112300035. Avl Bal Rs. 18,850.00", EntryType.EXPENSE, 1_150_00L),
            BenchmarkPositiveSms("PRV-36", "AD-TMBSMS-S", "TMB A/c XX2077 debited Rs. 390.00 on 17-12-2026 for UPI txn Ref 635112300036. Bal Rs. 9,610.00", EntryType.EXPENSE, 390_00L),
            BenchmarkPositiveSms("PRV-37", "VM-JKBANK-S", "Your J&K Bank A/c XX8199 has been debited by Rs. 660.00 on 17-Dec-26 (UPI Ref 635112300037). Bal Rs. 14,340.00", EntryType.EXPENSE, 660_00L),

            // --- Maharashtra Co-op, Gramin, Small Finance, Payments, Foreign & Card-Only Issuers ---
            BenchmarkPositiveSms("REG-01", "AD-SRSWAT-T", "Saraswat Bank A/c XX4102 debited with Rs. 520.00 on 17-Dec-26 for UPI to GRAHAK PETH Ref 635112300038. Bal Rs. 22,480.00", EntryType.EXPENSE, 520_00L),
            BenchmarkPositiveSms("REG-02", "VM-COSMOS-T", "Your Cosmos Bank A/c XX7301 is debited by Rs. 1,800.00 on 17-12-2026 via UPI Ref 635112300039. Avl Bal Rs. 16,200.00", EntryType.EXPENSE, 1_800_00L),
            BenchmarkPositiveSms("REG-03", "VM-TJSBNK-T", "TJSB A/c XX6204 debited Rs. 340.00 on 17-Dec-26 towards UPI/635112300040/SAHAKARI BHANDAR. Avl Bal Rs. 11,660.00", EntryType.EXPENSE, 340_00L),
            BenchmarkPositiveSms("REG-04", "AD-SVCBNK-T", "SVC Bank A/c XX9405 debited by INR 970.00 on 17-Dec-26 via UPI Ref 635112300041. Clear Bal INR 19,030.00", EntryType.EXPENSE, 970_00L),
            BenchmarkPositiveSms("REG-05", "VM-MGBANK-S", "Maharashtra Gramin Bank A/c XX3108 credited with Rs. 4,500.00 on 17-12-26 via NEFT Ref 635112300042. Bal Rs. 12,500.00", EntryType.INCOME, 4_500_00L),
            BenchmarkPositiveSms("REG-06", "AD-VKGBNK-S", "Your VKGB A/c XX5209 is debited by Rs. 300.00 on 17-12-26 by UPI Ref 635112300043. Avl Bal Rs. 5,700.00", EntryType.EXPENSE, 300_00L),
            BenchmarkPositiveSms("REG-07", "VM-PARSIK-S", "GP Parsik Bank A/c XX8310 debited Rs. 250.00 on 17-Dec-26 for UPI Ref 635112300044. Bal Rs. 8,750.00", EntryType.EXPENSE, 250_00L),
            BenchmarkPositiveSms("REG-08", "AD-DNSBNK-S", "DNS Bank A/c XX1411 debited by Rs. 430.00 on 17-Dec-26 via UPI Ref 635112300045. Avl Bal Rs. 9,570.00", EntryType.EXPENSE, 430_00L),
            BenchmarkPositiveSms("REG-09", "VM-ABHYUD-S", "Abhyudaya Bank A/c XX2512 debited Rs. 610.00 on 17-12-26 via UPI Ref 635112300046. Bal Rs. 7,390.00", EntryType.EXPENSE, 610_00L),
            BenchmarkPositiveSms("REG-10", "AD-NKGSBB-S", "NKGSB A/c XX3613 debited with Rs. 790.00 on 17-Dec-26 via UPI Ref 635112300047. Avl Bal Rs. 14,210.00", EntryType.EXPENSE, 790_00L),
            BenchmarkPositiveSms("REG-11", "VM-JSBPUN-S", "Janata Sahakari Bank Pune A/c XX4714 debited Rs. 500.00 on 17-Dec-26 (UPI Ref 635112300048). Bal Rs. 10,500.00", EntryType.EXPENSE, 500_00L),
            BenchmarkPositiveSms("REG-12", "AD-BCBBNK-S", "Bassein Catholic Bank A/c XX5815 debited Rs. 320.00 on 17-Dec-26 via UPI Ref 635112300049. Bal Rs. 6,680.00", EntryType.EXPENSE, 320_00L),
            BenchmarkPositiveSms("REG-13", "VM-AUBANK-S", "Debited INR 680.00 from AU Bank A/c XX6916 on 17-Dec-26 to UPI/RAPIDO Ref 635112300050. Avl Bal INR 21,320.00", EntryType.EXPENSE, 680_00L),
            BenchmarkPositiveSms("REG-14", "AD-EQUITB-S", "Equitas Bank A/c XX7017 debited for Rs. 450.00 on 17-Dec-26 via UPI Ref 635112300051. Avl Bal Rs. 8,550.00", EntryType.EXPENSE, 450_00L),
            BenchmarkPositiveSms("REG-15", "VM-UJJIVN-S", "Rs. 900.00 debited from Ujjivan SFB A/c XX8118 on 17-Dec-26 via UPI Ref 635112300052. Bal Rs. 11,100.00", EntryType.EXPENSE, 900_00L),
            BenchmarkPositiveSms("REG-16", "AD-JANABK-S", "Jana Bank A/c XX9219 credited with INR 2,000.00 on 17-Dec-26 via UPI Ref 635112300053. Avl Bal INR 7,000.00", EntryType.INCOME, 2_000_00L),
            BenchmarkPositiveSms("REG-17", "AD-AIRBNK-S", "Rs. 299.00 debited from Airtel Payments Bank A/c XX1320 towards JIO RECHARGE on 17-Dec-26. Ref 635112300054. Bal Rs. 701.00", EntryType.EXPENSE, 299_00L),
            BenchmarkPositiveSms("REG-18", "VM-JIOBNK-S", "Your Jio Payments Bank A/c XX2421 is debited with Rs. 159.00 on 17-Dec-26 via UPI Ref 635112300055. Avl Bal Rs. 841.00", EntryType.EXPENSE, 159_00L),
            BenchmarkPositiveSms("REG-19", "AD-IPPBSM-S", "IPPB A/c XX3522 credited by Rs. 1,500.00 on 17-12-26 via UPI Ref 635112300056. Avl Bal Rs. 4,500.00", EntryType.INCOME, 1_500_00L),
            BenchmarkPositiveSms("REG-20", "VM-HSBCIN-T", "HSBC Alert: INR 6,500.00 debited from a/c ending XX90 on 17-Dec-26 towards Loan EMI via NACH-BAJAJ FIN EMI. Bal: INR 38,500.00.", EntryType.LOAN_EMI_PAYMENT, 6_500_00L),
            BenchmarkPositiveSms("REG-21", "AD-SCBANK-T", "Thank you for using StanChart Card No. XX4623 for INR 2,850.00 at CYBS*NETFLIX.COM on 17-12-26. Avl Lmt/Bal: INR 87,150.00", EntryType.EXPENSE, 2_850_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("REG-22", "VM-DBSBANK-S", "DBS Bank A/c XX5724 debited INR 1,120.00 on 17-Dec-26 to NATURE'S BASKET via UPI Ref 635112300059. Avl Bal INR 28,880.00", EntryType.EXPENSE, 1_120_00L),

            // --- Standalone Credit Cards & International FX ---
            BenchmarkPositiveSms("CRD-01", "VM-SBICRD-S", "Rs.1,640.00 spent on your SBI Credit Card ending 9876 at CCAVENUE*IRCTC on 17/12/26. Trxn. not done by you? Report at sbicard.com", EntryType.EXPENSE, 1_640_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("CRD-02", "VM-SBICRD-S", "Rs. 640.00 credited to your SBI Credit Card ending 9876 towards Refund from IRCTC on 17/12/26.", EntryType.INCOME, 640_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("CRD-03", "VM-SBICRD-S", "Your fuel surcharge of INR 48.00 has been waived on SBI Card XX9876 on 17-Dec-26.", EntryType.INCOME, 48_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("CRD-04", "AX-AMEXIN-T", "Amex Card ending 10005 was used for INR 4,299.00 at CYBS*APPLE.COM/BILL on 17-Dec-26. Available Credit Limit: INR 1,90,701.00.", EntryType.EXPENSE, 4_299_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("CRD-05", "VM-ONECARD-T", "You spent Rs. 875.00 on OneCard ending 4321 at THIRD WAVE COFFEE on 17-Dec-26. Avl Limit: Rs. 64,125.00", EntryType.EXPENSE, 875_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("CRD-06", "VM-UNICRD-T", "Rs. 1,190.00 spent on Uni Card XX7654 at ZUDIO on 17-Dec-26. Avl Lmt: Rs. 38,810.00", EntryType.EXPENSE, 1_190_00L, expectedCreditCard = true),
            BenchmarkPositiveSms("FX-01", "AX-HDFCBK-T", "Txn of USD 25.00 (approx INR 2,125.00) done on HDFC Bank Credit Card XX8899 at GITHUB on 17-12-26. Avail. Lmt: INR 92,875.00.", EntryType.EXPENSE, 2_125_00L, expectedCreditCard = true, expectedCurrency = "INR"),
            BenchmarkPositiveSms("FX-02", "AX-HDFCBK-T", "Txn of EUR 19.00 done on HDFC Bank Credit Card XX8899 at HETZNER on 17-12-26. Avail. Lmt: INR 90,000.00.", EntryType.EXPENSE, 19_00L, expectedCreditCard = true, expectedCurrency = "EUR"),
        )

        // Part C: 35 Adversarial Non-Transaction, Spam, Mandate, Reminder, OTP & Promo SMS (ALL MUST RETURN NULL!)
        val negativeCorpus = listOf(
            "TRAP-01" to ("+919820112233" to "Rs. 5,000.00 credited to your A/c XX1122 via UPI Ref 635112345678. Avl Bal Rs. 25,000.00"),
            "TRAP-02" to ("567676" to "Rs. 2,500.00 debited from your A/c XX1234 via UPI."),
            "TRAP-03" to ("AX-HDFCBK-P" to "Pre-approved loan! Rs. 4,00,000 credited directly to your HDFC Bank A/c XX5500. Apply now!"),
            "TRAP-04" to ("VM-SBIBNK-G" to "Govt scheme alert: Rs. 2,000 installment for PM-KISAN credited to eligible bank accounts."),
            "TRAP-05" to ("AD-SWIGGY-S" to "Rs. 340.00 paid via UPI for your Swiggy order #129044. Food is on the way!"),
            "TRAP-06" to ("VM-AMZNIN-S" to "Payment of Rs. 1,499.00 received for your Amazon.in order. Track package in app."),
            "TRAP-07" to ("JX-FLPKRT-S" to "Refund of Rs. 799.00 initiated for your Flipkart order to Credit Card XX4111."),
            "TRAP-08" to ("AD-IRCTCI-S" to "PNR 8421093812 booked. Fare Rs. 1,245.00 paid via UPI."),
            "TRAP-09" to ("VM-UBERIN-S" to "Thanks for riding with Uber. Your trip fare of INR 285.00 was charged to UPI."),
            "TRAP-10" to ("AD-NETFLX-S" to "Your Netflix monthly membership of Rs. 649.00 was renewed."),
            "TRAP-11" to ("JD-AIRTEL-S" to "Recharge of Rs. 299.00 successful on your Airtel mobile."),
            "TRAP-12" to ("VM-DREAM1-S" to "Rs. 500.00 credited to your Dream11 winnings wallet!"),
            "TRAP-13" to ("AX-HDFCBK-S" to "739201 is your OTP for transaction of Rs. 4,500.00 on HDFC Bank Card XX8899 at AMAZON. Valid for 10 mins."),
            "TRAP-14" to ("A-SBIBNK-S" to "Use OTP 491822 for UPI txn of Rs. 1,200.00 from A/c XX1690. Do not share this code."),
            "TRAP-15" to ("JD-SBIUPI-S" to "Txn of Rs. 650.00 from A/c X1690 to ZOMATO failed due to bank server timeout. Ref 635112345678."),
            "TRAP-16" to ("JM-HDFCBK-S" to "Your transaction on HDFC Bank card for Rs. 1,999.00 at MYNTRA was declined due to insufficient limit."),
            "TRAP-17" to ("A-SBIBNK-S" to "Your UPI payment of Rs. 850.00 to MSRTC could not be processed. If debited, amount will be reversed in 3 days."),
            "TRAP-18" to ("VA-MAHABK-S" to "Your AutoPay mandate with ASPRESENTED is successfully created towards Google Cloud for Rs 15000.00, RRN 600100200308-Bank of Maharashtra"),
            "TRAP-19" to ("AD-HDFCBK-S" to "AutoPay Active! For YouTube Starting:17/12/2026 Mandate ID:DEMO123456 On HDFC Bank Card 8899"),
            "TRAP-20" to ("AX-HDFCBK-S" to "Your HDFC Bank A/c XX5500 will be debited with Rs. 649.00 on 19-12-2026 towards Netflix UPI AutoPay Mandate."),
            "TRAP-21" to ("VM-ICICIB-S" to "Dear Customer, INR 1,499.00 is scheduled to be debited from your ICICI Bank Acct XX4567 on 20-Dec-26 for Standing Instruction."),
            "TRAP-22" to ("VM-SBICRD-S" to "E-Statement for SBI Card XX9876 is generated. Total Amt Due: Rs. 22,340.00. Min Amt Due: Rs. 1,120.00. Due Date: 05-Jan-27."),
            "TRAP-23" to ("AX-AXISBK-S" to "Reminder: Bill payment of INR 16,798.00 for Axis Bank Credit Card XX9012 is due on 24-Dec-26. Please pay before due date."),
            "TRAP-24" to ("AX-AXISBK-S" to "Your Credit Card XX9012 purchase of Rs. 18,000.00 has been converted into Easy EMI for 6 months."),
            "TRAP-25" to ("AD-SBIBNK-S" to "Your A/c XX1690 is debited by INR 20,000.00 on 17-Dec-26 due to Auto-Sweep to linked MOD A/c XX9900."),
            "TRAP-26" to ("VM-KOTAKB-S" to "Your A/c XX7744 is credited by INR 10,000.00 on 17-Dec-26 via Reverse Sweep from linked FD."),
            "TRAP-27" to ("AX-HDFCBK-S" to "Fixed Deposit of INR 1,00,000.00 has been booked from your HDFC Bank A/c XX5500. Maturity Date: 17-Dec-27."),
            "TRAP-28" to ("AD-INDBNK-S" to "Low balance alert: Your FASTag balance for vehicle MH12AB1234 is Rs. 90.00. Please recharge your FASTag."),
            "TRAP-29" to ("VM-MAHABK-S" to "Please maintain minimum average monthly balance of Rs. 2,000.00 in your A/c XX1122 to avoid charges."),
            "TRAP-30" to ("AD-ICICIB-S" to "Cheque No. 048291 for Rs. 15,000.00 drawn on Acct XX4567 was dishonoured due to signature mismatch."),
            "TRAP-31" to ("AX-HDFCBK-S" to "Online ECOM spend limit on your HDFC Bank Credit Card XX8899 has been updated to Rs. 75,000.00."),
            "TRAP-32" to ("VM-HDFCBK-S" to "Congrats! Increase your Credit Limit on HDFC Card XX8899 up to Rs. 3,50,000 at zero fee."),
            "TRAP-33" to ("AD-PAYTMB-S" to "Ramesh has requested Rs. 1,500.00 on UPI A/c XX1234. Approve collect request only if you know the requester."),
            "TRAP-34" to ("AX-HDFCBK-S" to "Available Balance in your HDFC Bank A/c XX5500 as of 17-Dec-26 is INR 54,210.00."),
            "TRAP-35" to ("VD-HDFCBK-S" to "Update! From 1 Jan 2027, HDFC Bank will stop UPI SMS alerts up to Rs.500. All UPI email alerts continue."),
        )

        assertEquals(93, positiveCorpus.size)
        assertEquals(35, negativeCorpus.size)
        assertEquals(128, positiveCorpus.size + negativeCorpus.size)

        for (tc in positiveCorpus) {
            val parsed = IndianSmsEngine.parse(tc.sender, tc.body, ts)
            assertNotNull("Expected positive SMS [${tc.id}] to be parsed: ${tc.body}", parsed)
            assertEquals("Wrong detectedType on [${tc.id}]", tc.expectedType, parsed!!.detectedType)
            assertEquals("Wrong amountMinor on [${tc.id}]", tc.expectedAmountMinor, parsed.amountMinor)
            assertEquals("Wrong isCreditCardHint on [${tc.id}]", tc.expectedCreditCard, parsed.isCreditCardHint)
            assertEquals("Wrong detectedCurrencyCode on [${tc.id}]", tc.expectedCurrency, parsed.detectedCurrencyCode)
        }

        for ((id, pair) in negativeCorpus) {
            val (sender, body) = pair
            val parsed = IndianSmsEngine.parse(sender, body, ts)
            assertNull("Expected non-txn trap [$id] from $sender to return null, but got $parsed", parsed)
        }
    }

    @Test
    fun androidIcuRegexSafety_zeroLookbehindsAndCleanDefaults() {
        // Android's native ICU PatternNative crashes on variable-length lookbehinds (?<!...) / (?<=...).
        // Inspect every compiled Regex field across IndianSmsEngine, IndianFinancialSenders, and TallyRepository
        // so a desktop-only regex syntax can NEVER sneak in and crash on Android!
        val classesToInspect = listOf(
            IndianSmsEngine::class.java,
            IndianFinancialSenders::class.java,
            PdfStatementParser::class.java,
            StatementImportEngine::class.java,
            TimelineCalculator::class.java,
            TallyRepository.Companion::class.java,
            TallyRepository::class.java,
        )
        var inspectedCount = 0
        for (cls in classesToInspect) {
            for (field in cls.declaredFields) {
                if (field.type == Regex::class.java) {
                    field.isAccessible = true
                    val owner = runCatching { cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null) }.getOrNull()
                    if (owner != null || java.lang.reflect.Modifier.isStatic(field.modifiers)) {
                        val rx = field.get(owner) as Regex
                        val pat = rx.pattern
                        assertFalse(
                            "Android ICU unsafe lookbehind or named group in ${cls.simpleName}.${field.name}: $pat",
                            pat.contains("(?<")
                        )
                        inspectedCount++
                    }
                }
            }
        }
        assertTrue("Expected to inspect at least 25 Regex patterns, found $inspectedCount", inspectedCount >= 25)

        // Verify updated defaults: Monthly budget OFF, Hourly worth vibe OFF, Today's spend in hours OFF, SMS OFF
        val defaultSettings = AppSettings()
        assertFalse(defaultSettings.useMonthlySpendCap)
        assertFalse(defaultSettings.pulseShowHourlyWorth)
        assertFalse(defaultSettings.pulseShowTodayHours)
        assertFalse(defaultSettings.smsTrackingEnabled)

        // Verify legacy clipboard/single-SMS parser is completely removed
        val legacyParserPresent = runCatching { Class.forName("com.lokesh.tally.util.UpiSmsParser") }.isSuccess
        assertFalse("Legacy UpiSmsParser must remain deleted", legacyParserPresent)
    }

    @Test
    fun zeroSetupSmsAccountDiscovery_extractsBankLast4AndExactPreTxnBalance() {
        val ts1 = 1_765_950_000_000L
        val ts2 = ts1 + 60_000L
        val sms1 = IndianSmsEngine.parse(
            sender = "AD-HDFCBK-S",
            body = "Rs. 100.00 debited from A/c XX4821 on 17-12-26 to VPA chai@okaxis. UPI Ref 635111222333. Avl Bal: Rs. 18,700.00 - HDFC Bank",
            smsTimestampMillis = ts1,
        )
        val sms2 = IndianSmsEngine.parse(
            sender = "AD-HDFCBK-S",
            body = "Rs. 250.00 debited from A/c XX4821 on 17-12-26 to VPA dmart@icici. UPI Ref 635111222444. Avl Bal: Rs. 18,450.00 - HDFC Bank",
            smsTimestampMillis = ts2,
        )
        assertNotNull(sms1)
        assertNotNull(sms2)
        assertEquals("4821", sms2!!.accountLast4)
        assertEquals(18_450_00L, sms2.reportedAvlBalanceMinor)

        val pending2 = PendingSmsItem(
            id = 2L,
            externalKey = "sms_2",
            sender = sms2.sender,
            rawBody = sms2.rawBody,
            smsTimestampMillis = ts2,
            epochDay = sms2.epochDay,
            detectedType = sms2.detectedType,
            amountMinor = sms2.amountMinor,
            accountLast4 = sms2.accountLast4,
            reportedAvlBalanceMinor = sms2.reportedAvlBalanceMinor,
            suggestedTitle = sms2.merchant.ifBlank { "DMart" },
        )
        val assessment = IndianSmsEngine.assessPendingSms(pending2)
        assertEquals("HDFC Bank", assessment.institutionName)

        // Reversing both queued debits (-100 and -250) from latest Avl Bal (18,450) yields 18,800 pre-queue opening balance
        val reversedOpening = sms2.reportedAvlBalanceMinor!! + sms1!!.amountMinor + sms2.amountMinor
        assertEquals(18_800_00L, reversedOpening)
        assertEquals("18800", MoneyFormat.formatPlainInput(reversedOpening, CurrencySpec.INR))
    }

    @Test
    fun maskedUpiHandleAndRawSmsHistoricalMemory_learnsTitleAndCategoryWithZeroBloat() {
        val dec18Ts = LocalDate.of(2026, 12, 18).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

        // 1. Digital Rupee promo must be rejected
        val digitalRupeePromo = IndianSmsEngine.parse(
            sender = "VM-HDFCBK-S",
            body = "Rs.250 Awaits:\nRs.250 benefit is ready in your Digital Rupee wallet as your HDFC Bank Credit Card is activated.\nTap: https://1.hdfc.bank.in/HDFCBK/s/demoRef2\nT&C",
            smsTimestampMillis = dec18Ts,
        )
        assertNull(digitalRupeePromo)

        // 2. HDFC RuPay CC UPI spend at masked Paytm QR "*qr9x@ptys"
        //    Must NOT set gibberish "qr9x" as merchant/title — defaults cleanly to "UPI Card Spend"
        val rawSmsBody1 = """
            Txn Rs.20.00
            On HDFC Bank Card 4111
            At *qr9x@ptys
            by UPI 600100200501
            On 18-12
            Not You?
            Call 18002586161/SMS BLOCK CC 4111 to 7308080808
        """.trimIndent()
        val parsed1 = IndianSmsEngine.parse(
            sender = "VM-HDFCBK-S",
            body = rawSmsBody1,
            smsTimestampMillis = dec18Ts,
        )
        assertNotNull(parsed1)
        assertEquals("", parsed1!!.merchant)
        assertEquals("UPI Card Spend", parsed1.suggestedTitle)
        assertEquals("600100200501", parsed1.referenceId)
        assertEquals("4111", parsed1.accountLast4)
        assertTrue(parsed1.isCreditCardHint)
        assertEquals("vpa:*qr9x@ptys", IndianSmsEngine.extractCounterpartyMemoryKey(rawSmsBody1))
        assertEquals("*qr9x@ptys", IndianSmsEngine.extractVpaHandleForSearch(rawSmsBody1))

        // 3. Stored rawSms round-trip & zero Place-tag pollution
        val storedRaw = IndianSmsEngine.formatStoredRawSms("VM-HDFCBK-S", rawSmsBody1)
        val (splitSender, splitBody) = IndianSmsEngine.splitStoredRawSms(storedRaw)
        assertEquals("VM-HDFCBK-S", splitSender)
        assertEquals(rawSmsBody1, splitBody)

        val defaultCats = listOf(
            Category(id = 1L, name = "Food & Dining", emoji = "🍜"),
            Category(id = 2L, name = "Shopping", emoji = "🛍️"),
            Category(id = 3L, name = "Health", emoji = "❤️"),
        )

        // User renames first "*qr9x@ptys" payment to "Medical w/ Rahul" and picks Health (id=3), then confirms
        val confirmedEntry1 = LedgerEntry(
            id = 101L,
            type = EntryType.EXPENSE,
            amountMinor = 20_00L,
            title = "Medical w/ Rahul",
            merchantOrPerson = "", // clean! no fake location pin
            referenceId = "600100200501",
            rawSms = storedRaw,
            epochDay = parsed1.epochDay,
            categoryId = 3L,
        )
        val tagsOnCard = TitleTagParser.extractForEntry(
            entryType = confirmedEntry1.type,
            rawTitle = confirmedEntry1.title,
            fallbackMerchant = confirmedEntry1.merchantOrPerson,
        )
        assertEquals("", tagsOnCard.place) // Never pollutes card or search with "📍 *qr9x@ptys"!
        val search1 = TallyRepository.buildSearchableText(confirmedEntry1, emptyList())
        assertTrue("Expected *qr9x@ptys searchable via rawSms, got: $search1", search1.contains("*qr9x@ptys"))

        // Explicit `@Place` typed by user in title DOES appear cleanly as a real 📍 Location!
        val explicitPlaceTags = TitleTagParser.extractForEntry(
            entryType = EntryType.EXPENSE,
            rawTitle = "Haircut @ Kothrud",
            fallbackMerchant = TitleTagParser.extract("Haircut @ Kothrud").place,
        )
        assertEquals("Kothrud", explicitPlaceTags.place)

        // 4. Next payment to the exact same QR "*qr9x@ptys" automatically recalls BOTH "Medical" (stripping one-off "w/ Rahul") AND Health (3L)!
        val rawSmsBody2 = """
            Txn Rs.45.00
            On HDFC Bank Card 4111
            At *qr9x@ptys
            by UPI 951699881122
            On 19-12
            Not You?
            Call 18002586161/SMS BLOCK CC 4111 to 7308080808
        """.trimIndent()
        val parsed2 = IndianSmsEngine.parse("VM-HDFCBK-S", rawSmsBody2, dec18Ts + 86_400_000L)!!
        val learnedTitle = IndianSmsEngine.suggestHistoricalTitle(parsed2, listOf(confirmedEntry1))
        val learnedCatId = IndianSmsEngine.suggestCategoryId(
            merchant = parsed2.merchant,
            title = learnedTitle,
            rawBody = parsed2.rawBody,
            categories = defaultCats,
            pastEntries = listOf(confirmedEntry1),
        )
        assertEquals("Medical", learnedTitle)
        assertEquals(3L, learnedCatId)

        // 5. Generic "At NA" must never create a false memory key across unrelated shops
        val naBody = "Txn Rs.100.00\nOn HDFC Bank Card 4111\nAt NA\nby UPI 600100200302\nOn 18-12\nSMS BLOCK CC 4111"
        assertEquals("", IndianSmsEngine.extractCounterpartyMemoryKey(naBody))

        // 6. Big multi-category brand ("At AMAZON") with merchantOrPerson="" keeps canonical "Amazon" title,
        //    never shows a fake "📍 Amazon" pin when renamed to "USB Cable", AND remains searchable by "amazon" via rawSms!
        val amazonPast = LedgerEntry(
            id = 102L,
            type = EntryType.EXPENSE,
            amountMinor = 299_00L,
            title = "USB Cable",
            merchantOrPerson = "",
            rawSms = IndianSmsEngine.formatStoredRawSms("VM-HDFCBK-S", "Alert: Spent Rs.299.00 on HDFC Bank Card 4111 at AMAZON on 15-12-2026."),
            epochDay = parsed1.epochDay,
            categoryId = 2L,
        )
        assertEquals("", TitleTagParser.extractForEntry(amazonPast.type, amazonPast.title, amazonPast.merchantOrPerson).place)
        val amazonSearch = TallyRepository.buildSearchableText(amazonPast, emptyList())
        assertTrue("Expected renamed Amazon order to stay searchable by 'amazon' via rawSms, got: $amazonSearch", amazonSearch.contains("amazon"))
        val nextAmazon = IndianSmsEngine.parse(
            sender = "VM-HDFCBK-S",
            body = "Alert: Spent Rs.899.00 on HDFC Bank Card 4111 at AMAZON on 18-12-2026.",
            smsTimestampMillis = dec18Ts,
        )!!
        assertEquals("Amazon", IndianSmsEngine.suggestHistoricalTitle(nextAmazon, listOf(amazonPast)))
    }

    @Test
    fun sipDetectionReadiness_directionSafeMemory_andCreditCardSurplus() {
        val ts = java.time.LocalDateTime.of(2026, 12, 20, 10, 0)
            .atZone(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()

        // 1. Expanded SIP SMS detection (NACH/ACH/BSE Star MF/AMC)
        val sipSms = "Your A/c XX4273 debited for Rs.5,000.00 on 20-12-26 towards ACH/NACH SIP mandate for Parag Parikh Flexi Cap. Ref 635511223344. Avl Bal Rs.45,000.00."
        val parsedSip = IndianSmsEngine.parse("AD-MAHABK-S", sipSms, ts)
        assertNotNull(parsedSip)
        assertEquals(EntryType.INVEST_BUY, parsedSip!!.detectedType)
        assertEquals(5_000_00L, parsedSip.amountMinor)

        val bseStarSms = "Dear Customer, Rs 2500.00 debited from A/c XX1234 on 20-12-2026 to BSE STAR MF via UPI 635599887766. Avl Bal Rs 12000.00"
        val parsedBse = IndianSmsEngine.parse("VK-HDFCBK-S", bseStarSms, ts)
        assertNotNull(parsedBse)
        assertEquals(EntryType.INVEST_BUY, parsedBse!!.detectedType)

        // 2. isPendingSmsReadyToConfirm blocks INVEST_BUY until an Investment Bucket is linked
        val pendingSipUnlinked = PendingSmsItem(
            externalKey = "sip_unlinked",
            sender = "AD-MAHABK-S",
            rawBody = sipSms,
            smsTimestampMillis = ts,
            epochDay = parsedSip.epochDay,
            detectedType = EntryType.INVEST_BUY,
            amountMinor = 5_000_00L,
            accountLast4 = "4273",
            matchedAccountId = 1L,
            suggestedTitle = "Parag Parikh SIP",
            suggestedInvestmentId = null,
        )
        assertFalse(isPendingSmsReadyToConfirm(pendingSipUnlinked, "INR"))
        assertTrue(isPendingSmsReadyToConfirm(pendingSipUnlinked.copy(suggestedInvestmentId = 7L), "INR"))

        // 3. Same-direction counterparty memory:
        //    Debit clearing VPA previously confirmed as INVEST_BUY recalls INVEST_BUY + investmentId + title
        val clearingDebit1 = "A/c XX4273 debited by Rs.5,000.00 on 20-11-26 to achclearing@icici Ref 632011223344. Avl Bal Rs.50,000.00"
        val clearingDebit2 = "A/c XX4273 debited by Rs.5,000.00 on 20-12-26 to achclearing@icici Ref 635011223344. Avl Bal Rs.45,000.00"
        val pastSipEntry = LedgerEntry(
            id = 201L,
            type = EntryType.INVEST_BUY,
            amountMinor = 5_000_00L,
            title = "Parag Parikh Flexi Cap SIP",
            rawSms = IndianSmsEngine.formatStoredRawSms("AD-MAHABK-S", clearingDebit1),
            epochDay = parsedSip.epochDay - 30L,
            investmentId = 7L,
        )
        val parsedClearing2 = IndianSmsEngine.parse("AD-MAHABK-S", clearingDebit2, ts)!!
        val recalled = IndianSmsEngine.recallHistoricalDebit(
            parsed = parsedClearing2,
            pastEntries = listOf(pastSipEntry),
            categories = listOf(Category(id = 1L, name = "Food & Dining")),
            activeInvestmentIds = setOf(7L),
            activeLoanIds = emptySet(),
        )
        assertNotNull(recalled)
        assertEquals(EntryType.INVEST_BUY, recalled!!.detectedType)
        assertEquals(7L, recalled.suggestedInvestmentId)
        assertEquals("Parag Parikh Flexi Cap SIP", recalled.suggestedTitle)

        // Incoming CREDIT from the exact same handle MUST NEVER recall INVEST_BUY or EXPENSE title
        val creditSameHandle = "A/c XX4273 credited with Rs.500.00 on 21-12-26 from achclearing@icici Ref 635199001122. Avl Bal Rs.45,500.00"
        val parsedCredit = IndianSmsEngine.parse("AD-MAHABK-S", creditSameHandle, ts + 86_400_000L)!!
        assertEquals(EntryType.INCOME, parsedCredit.detectedType)
        assertNotEquals("Parag Parikh Flexi Cap SIP", IndianSmsEngine.suggestHistoricalIncomeTitle(parsedCredit, listOf(pastSipEntry)))

        // Repeated non-refund INCOME from same sender recalls Income Stream
        val streams = listOf(
            IncomeStream(id = 1L, name = "Primary Salary"),
            IncomeStream(id = 2L, name = "Freelance & Side"),
        )
        val clientCredit1 = "A/c XX4273 credited with Rs.15,000.00 on 01-11-26 from acme.studio@okicici Ref 630100112233. Avl Bal Rs.60,000.00"
        val clientCredit2 = "A/c XX4273 credited with Rs.18,000.00 on 01-12-26 from acme.studio@okicici Ref 633100112233. Avl Bal Rs.78,000.00"
        val pastIncomeEntry = LedgerEntry(
            id = 202L,
            type = EntryType.INCOME,
            amountMinor = 15_000_00L,
            title = "Design Retainer",
            rawSms = IndianSmsEngine.formatStoredRawSms("AD-MAHABK-S", clientCredit1),
            epochDay = parsedSip.epochDay - 20L,
            incomeStreamId = 2L,
        )
        val parsedClient2 = IndianSmsEngine.parse("AD-MAHABK-S", clientCredit2, ts)!!
        assertEquals(
            2L,
            IndianSmsEngine.suggestIncomeStreamId(
                title = parsedClient2.suggestedTitle,
                rawBody = parsedClient2.rawBody,
                streams = streams,
                isCreditCardHint = false,
                pastEntries = listOf(pastIncomeEntry),
            )
        )
        assertEquals("Design Retainer", IndianSmsEngine.suggestHistoricalIncomeTitle(parsedClient2, listOf(pastIncomeEntry)))

        // 4. Credit Card positive / surplus credit balance math
        val today = LocalDate.of(2026, 12, 22).toEpochDay()
        val surplusCard = Account(
            id = 20L,
            name = "HDFC Regalia",
            kind = AccountKind.CREDIT_CARD,
            cachedBalanceMinor = -1_200_00L, // +₹1,200 credit in user's favor
            creditLimitMinor = 1_50_000_00L,
            billingDayOfMonth = 18,
            dueDayOfMonth = 7,
        )
        val summaryNoEmi = TallyRepository.computeCreditCardSummary(surplusCard, emptyList(), emptyList(), today)
        assertEquals(1_200_00L, summaryNoEmi.creditSurplusMinor)
        assertEquals(0L, summaryNoEmi.statementDueMinor)
        assertEquals(0L, summaryNoEmi.unbilledMinor)
        assertEquals(0f, summaryNoEmi.utilizationPercent, 0.001f)
        assertEquals(1_51_200_00L, summaryNoEmi.availableLimitMinor)

        val activeEmi = EmiLoan(
            id = 30L,
            title = "Phone EMI",
            kind = "CARD_EMI",
            linkedCardAccountId = 20L,
            principalMinor = 18_000_00L,
            remainingPrincipalMinor = 9_000_00L,
            monthlyInstallmentMinor = 3_000_00L,
            totalMonths = 6,
            paidMonths = 3,
            nextDueEpochDay = today + 10L,
            active = true,
        )
        val summaryWithEmi = TallyRepository.computeCreditCardSummary(surplusCard, emptyList(), listOf(activeEmi), today)
        assertEquals(1_200_00L, summaryWithEmi.creditSurplusMinor)
        assertEquals(0L, summaryWithEmi.statementDueMinor)
        // Limit 1,50,000 - (-1,200 + 9,000) = 1,42,200
        assertEquals(1_42_200_00L, summaryWithEmi.availableLimitMinor)
    }

    @Test
    fun categorizedRefunds_autoSelectCategory_excludeFromIncome_andPreserveGiftsStream() {
        val ts = System.currentTimeMillis()
        val categories = listOf(
            Category(id = 1L, name = "Food & Dining", emoji = "🍜", isEssential = false),
            Category(id = 2L, name = "Shopping", emoji = "🛍️", isEssential = false),
            Category(id = 3L, name = "Transport", emoji = "🚕", isEssential = true),
            Category(id = 4L, name = "Health", emoji = "❤️", isEssential = true),
        )
        val accountsById = mapOf(
            10L to Account(id = 10L, name = "SBI Bank", kind = AccountKind.BANK),
            50L to Account(id = 50L, name = "HDFC Card", kind = AccountKind.CREDIT_CARD),
        )

        // 1. Auto-fill refund categories across merchants, waivers, past VPA memory & fallback
        assertEquals(
            2L,
            IndianSmsEngine.suggestRefundCategoryId(
                merchant = "Amazon",
                title = "Refund · Amazon",
                rawBody = "Rs. 1,999.00 credited to your A/c XX1234 towards refund from AMAZON.",
                categories = categories,
                pastEntries = emptyList(),
            )
        )
        assertEquals(
            1L,
            IndianSmsEngine.suggestRefundCategoryId(
                merchant = "Swiggy",
                title = "Refund · Swiggy",
                rawBody = "Reversal of INR 320.00 on Credit Card XX4455 at SWIGGY.",
                categories = categories,
                pastEntries = emptyList(),
            )
        )
        assertEquals(
            3L,
            IndianSmsEngine.suggestRefundCategoryId(
                merchant = "",
                title = "Fuel Surcharge Waiver",
                rawBody = "Fuel surcharge waiver of Rs. 45.00 credited to your HDFC Bank Credit Card ending 4111.",
                categories = categories,
                pastEntries = emptyList(),
            )
        )

        // Masked VPA past expense memory recalls exact category when that VPA sends a refund
        val pastMedicalExpense = LedgerEntry(
            id = 301L,
            type = EntryType.EXPENSE,
            amountMinor = 450_00L,
            title = "Pharmacy",
            rawSms = IndianSmsEngine.formatStoredRawSms("VM-HDFCBK-S", "Rs.450.00 debited from A/c XX1234 to VPA noblemeds@okaxis on 18-12-26."),
            epochDay = 20000L,
            categoryId = 4L,
        )
        assertEquals(
            4L,
            IndianSmsEngine.suggestRefundCategoryId(
                merchant = "",
                title = "UPI Reversal / Refund",
                rawBody = "Rs.150.00 credited to A/c XX1234 from VPA noblemeds@okaxis on 19-12-26.",
                categories = categories,
                pastEntries = listOf(pastMedicalExpense),
            )
        )

        // Unknown manual refund falls back to first category (never null!)
        assertEquals(
            1L,
            IndianSmsEngine.suggestRefundCategoryId(
                merchant = "",
                title = "Order Return",
                rawBody = "",
                categories = categories,
                pastEntries = emptyList(),
            )
        )

        // 2. Categorized refund (even with a custom title without the word "Refund") is NEVER counted as income!
        val manualCustomTitledRefund = LedgerEntry(
            id = 302L,
            type = EntryType.INCOME,
            amountMinor = 2_000_00L,
            baseAmountMinor = 2_000_00L,
            title = "Shoes Return", // does not match refundTitleRegex!
            accountId = 10L,
            categoryId = 2L, // assigned to Shopping -> explicit Option B Refund!
            incomeStreamId = null,
            epochDay = 20005L,
        )
        assertTrue(IndianSmsEngine.isNonIncomeRefundOrCardCredit(manualCustomTitledRefund, accountsById))

        // 3. Existing transactions in renamed "Gifts" stream (incomeStreamId != null, categoryId == null) stay as Income!
        val legacyGiftEntry = LedgerEntry(
            id = 303L,
            type = EntryType.INCOME,
            amountMinor = 5_000_00L,
            baseAmountMinor = 5_000_00L,
            title = "Birthday Gift",
            accountId = 10L,
            categoryId = null,
            incomeStreamId = 2L, // "Gifts" stream
            epochDay = 20005L,
        )
        assertFalse(IndianSmsEngine.isNonIncomeRefundOrCardCredit(legacyGiftEntry, accountsById))
    }

    @Test
    fun tripsAndTimelines_crossMonthAggregation_autoEnd_andStrictTripOnlyRefunds() {
        // 1. Cross-month & cross-year date range formatting
        assertEquals(
            "From 29 Dec 2026",
            Dates.formatDateRange(LocalDate.of(2026, 12, 29).toEpochDay(), null, currentYear = 2027)
        )
        assertEquals(
            "From 29 Dec",
            Dates.formatDateRange(LocalDate.of(2026, 12, 29).toEpochDay(), null, currentYear = 2026)
        )
        assertEquals(
            "3 Jan",
            Dates.formatDateRange(
                LocalDate.of(2027, 1, 3).toEpochDay(),
                LocalDate.of(2027, 1, 3).toEpochDay(),
                currentYear = 2027
            )
        )
        assertEquals(
            "12–16 Nov",
            Dates.formatDateRange(
                LocalDate.of(2026, 11, 12).toEpochDay(),
                LocalDate.of(2026, 11, 16).toEpochDay(),
                currentYear = 2026
            )
        )
        assertEquals(
            "29 Nov – 3 Dec",
            Dates.formatDateRange(
                LocalDate.of(2026, 11, 29).toEpochDay(),
                LocalDate.of(2026, 12, 3).toEpochDay(),
                currentYear = 2026
            )
        )
        assertEquals(
            "29 Dec 2026 – 3 Jan 2027",
            Dates.formatDateRange(
                LocalDate.of(2026, 12, 29).toEpochDay(),
                LocalDate.of(2027, 1, 3).toEpochDay(),
                currentYear = 2027
            )
        )

        // 2. Cross-year trip aggregation (29 Dec 2026 – 3 Jan 2027)
        val categories = listOf(
            Category(id = 1L, name = "Travel", emoji = "✈️", isEssential = false),
            Category(id = 2L, name = "Stay", emoji = "🏨", isEssential = false),
            Category(id = 3L, name = "Food & Dining", emoji = "🍜", isEssential = false),
            Category(id = 4L, name = "Transport", emoji = "⛽", isEssential = true),
        )
        val categoriesById = categories.associateBy { it.id }
        val accountsById = mapOf(
            10L to Account(id = 10L, name = "HDFC Bank", kind = AccountKind.BANK),
            50L to Account(id = 50L, name = "HDFC Card", kind = AccountKind.CREDIT_CARD),
            99L to Account(id = 99L, name = "ICICI Card", kind = AccountKind.CREDIT_CARD),
        )
        val tripStart = LocalDate.of(2026, 12, 29).toEpochDay()
        val tripEnd = LocalDate.of(2027, 1, 3).toEpochDay()
        val trip = TimelineEvent(
            id = 1L,
            name = "Goa New Year",
            emoji = "🏖️",
            startEpochDay = tripStart,
            endEpochDay = tripEnd,
            isActive = false,
        )

        val flightExp = LedgerEntry(
            id = 101L,
            type = EntryType.EXPENSE,
            amountMinor = 4_500_00L,
            baseAmountMinor = 4_500_00L,
            title = "Indigo Flight",
            merchantOrPerson = "MakeMyTrip",
            rawSms = IndianSmsEngine.formatStoredRawSms("VM-HDFCBK-S", "Rs.4500.00 spent on HDFC Card XX4111 at INDIGO on 18-12-26."),
            epochDay = LocalDate.of(2026, 12, 18).toEpochDay(),
            accountId = 50L,
            categoryId = 1L,
            timelineId = trip.id,
        )
        val hotelExp = LedgerEntry(
            id = 102L,
            type = EntryType.EXPENSE,
            amountMinor = 6_000_00L,
            baseAmountMinor = 6_000_00L,
            title = "Beach Hotel",
            epochDay = LocalDate.of(2026, 12, 30).toEpochDay(),
            accountId = 50L,
            categoryId = 2L,
            personId = 7L,
            splitRecoverableMinor = 3_000_00L,
            timelineId = trip.id,
        )
        val dinnerExp = LedgerEntry(
            id = 103L,
            type = EntryType.EXPENSE,
            amountMinor = 1_200_00L,
            baseAmountMinor = 1_200_00L,
            title = "Seafood Dinner",
            epochDay = LocalDate.of(2027, 1, 1).toEpochDay(),
            accountId = 10L,
            categoryId = 3L,
            timelineId = trip.id,
        )
        val postTripRefund = LedgerEntry(
            id = 104L,
            type = EntryType.INCOME,
            amountMinor = 1_000_00L,
            baseAmountMinor = 1_000_00L,
            title = "Refund · Indigo Flight",
            rawSms = IndianSmsEngine.formatStoredRawSms("VM-HDFCBK-S", "Rs.1000.00 credited to HDFC Card XX4111 towards refund from INDIGO on 08-01-27."),
            epochDay = LocalDate.of(2027, 1, 8).toEpochDay(),
            accountId = 50L,
            categoryId = 1L,
            incomeStreamId = null,
            timelineId = trip.id,
        )
        val unrelatedHomeBill = LedgerEntry(
            id = 105L,
            type = EntryType.EXPENSE,
            amountMinor = 2_500_00L,
            baseAmountMinor = 2_500_00L,
            title = "Home Electricity Bill",
            epochDay = LocalDate.of(2026, 12, 31).toEpochDay(),
            accountId = 10L,
            categoryId = 2L,
            timelineId = null,
        )

        val allEntries = listOf(flightExp, hotelExp, dinnerExp, postTripRefund, unrelatedHomeBill)
            .map { EntryWithItems(entry = it) }
        val summary = TimelineCalculator.computeSummary(
            timeline = trip,
            allEntries = allEntries,
            categoriesById = categoriesById,
            accountsById = accountsById,
            todayEpochDay = LocalDate.of(2027, 1, 10).toEpochDay(),
        )
        assertFalse(summary.isEffectivelyActive)
        assertEquals(8_700_00L, summary.grossExpenseMinor)
        assertEquals(1_000_00L, summary.refundMinor)
        assertEquals(7_700_00L, summary.netSpendMinor)
        assertEquals(3_000_00L, summary.recoverableSplitMinor)
        assertEquals(11_700_00L, summary.totalCashOutMinor)
        assertEquals(6L, summary.daySpan)
        assertEquals(listOf(7L), summary.peopleInvolvedIds)
        assertEquals(4, summary.entryCount)
        assertEquals(1, summary.refundCount)
        assertEquals(3_500_00L, summary.categoryBreakdown.first { it.categoryId == 1L }.netMinor)
        assertEquals(3_000_00L, summary.categoryBreakdown.first { it.categoryId == 2L }.netMinor)
        assertEquals(1_200_00L, summary.categoryBreakdown.first { it.categoryId == 3L }.netMinor)

        // 3. Strict trip-only refund matching
        val fuelExp = LedgerEntry(
            id = 106L,
            type = EntryType.EXPENSE,
            amountMinor = 2_000_00L,
            baseAmountMinor = 2_000_00L,
            title = "HPCL Petrol",
            epochDay = LocalDate.of(2026, 12, 29).toEpochDay(),
            accountId = 50L,
            categoryId = 4L,
            timelineId = trip.id,
        )
        val tripExpenses = listOf(flightExp, hotelExp, dinnerExp, fuelExp)

        // Matching flight partial refund
        assertTrue(
            TimelineCalculator.doesRefundMatchTripPayment(
                refundAmountMinor = 1_000_00L,
                refundTitle = "Refund · Indigo",
                refundMerchant = "Indigo",
                refundRawSms = "Rs.1000 credited from INDIGO",
                refundAccountId = 50L,
                tripExpenses = tripExpenses,
            )
        )
        // Same-card fuel surcharge waiver matches; different card does NOT
        assertTrue(
            TimelineCalculator.doesRefundMatchTripPayment(
                refundAmountMinor = 45_00L,
                refundTitle = "Fuel Surcharge Waiver",
                refundMerchant = "",
                refundRawSms = "Fuel surcharge waiver of Rs.45.00 credited to HDFC Card",
                refundAccountId = 50L,
                tripExpenses = tripExpenses,
            )
        )
        assertFalse(
            TimelineCalculator.doesRefundMatchTripPayment(
                refundAmountMinor = 45_00L,
                refundTitle = "Fuel Surcharge Waiver",
                refundMerchant = "",
                refundRawSms = "Fuel surcharge waiver of Rs.45.00 credited to ICICI Card",
                refundAccountId = 99L,
                tripExpenses = tripExpenses,
            )
        )
        // Unrelated home Amazon refund MUST NOT attach to trip
        assertFalse(
            TimelineCalculator.doesRefundMatchTripPayment(
                refundAmountMinor = 1_500_00L,
                refundTitle = "Refund · Amazon",
                refundMerchant = "Amazon",
                refundRawSms = "Rs.1500 credited towards refund from AMAZON",
                refundAccountId = 50L,
                tripExpenses = tripExpenses,
            )
        )
        // Oversized refund (> matching expense total) MUST NOT auto-attach
        assertFalse(
            TimelineCalculator.doesRefundMatchTripPayment(
                refundAmountMinor = 6_000_00L,
                refundTitle = "Refund · Indigo",
                refundMerchant = "Indigo",
                refundRawSms = "Rs.6000 credited from INDIGO",
                refundAccountId = 50L,
                tripExpenses = tripExpenses,
            )
        )

        // 4. Optional auto-end date lifecycle & elapsed daily average
        val activeAutoEndTrip = trip.copy(isActive = true)
        val day2 = LocalDate.of(2026, 12, 30).toEpochDay()
        val endDay = LocalDate.of(2027, 1, 3).toEpochDay()
        val dayAfterEnd = LocalDate.of(2027, 1, 4).toEpochDay()

        assertTrue(TimelineCalculator.isTimelineEffectivelyActive(activeAutoEndTrip, day2))
        assertEquals(
            2L,
            TimelineCalculator.computeSummary(activeAutoEndTrip, allEntries, categoriesById, accountsById, day2).daySpan
        )
        assertTrue(TimelineCalculator.isTimelineEffectivelyActive(activeAutoEndTrip, endDay))
        assertEquals(
            6L,
            TimelineCalculator.computeSummary(activeAutoEndTrip, allEntries, categoriesById, accountsById, endDay).daySpan
        )
        assertFalse(TimelineCalculator.isTimelineEffectivelyActive(activeAutoEndTrip, dayAfterEnd))
        assertEquals(
            6L,
            TimelineCalculator.computeSummary(activeAutoEndTrip, allEntries, categoriesById, accountsById, dayAfterEnd).daySpan
        )

        // 5. Eligibility guard
        assertTrue(TimelineCalculator.isEntryEligibleForTimeline(flightExp, accountsById))
        assertTrue(TimelineCalculator.isEntryEligibleForTimeline(postTripRefund, accountsById))
        assertFalse(
            TimelineCalculator.isEntryEligibleForTimeline(
                LedgerEntry(type = EntryType.INCOME, amountMinor = 50_000_00L, title = "Salary", incomeStreamId = 1L, accountId = 10L, epochDay = tripStart),
                accountsById
            )
        )
        assertFalse(
            TimelineCalculator.isEntryEligibleForTimeline(
                LedgerEntry(type = EntryType.ACCOUNT_TRANSFER, amountMinor = 5_000_00L, title = "Transfer", accountId = 10L, epochDay = tripStart),
                accountsById
            )
        )
        assertFalse(
            TimelineCalculator.isEntryEligibleForTimeline(
                LedgerEntry(type = EntryType.CARD_BILL_PAYMENT, amountMinor = 5_000_00L, title = "Bill", accountId = 10L, epochDay = tripStart),
                accountsById
            )
        )
        assertFalse(
            TimelineCalculator.isEntryEligibleForTimeline(
                LedgerEntry(type = EntryType.INVEST_BUY, amountMinor = 5_000_00L, title = "SIP", accountId = 10L, epochDay = tripStart),
                accountsById
            )
        )
    }

    @Test
    fun pendingSmsDuplicateWarnings_respectRrnDirectionAccountAndOneToOne() {
        val day = LocalDate.of(2026, 12, 26).toEpochDay()

        // 1. 3x ₹1 UPI Mandate debits on same day & same account with 3 DISTINCT RRNs: zero false warnings!
        val confirmedMandate1 = LedgerEntry(
            id = 1L,
            type = EntryType.EXPENSE,
            amountMinor = 1_00L,
            title = "Subscription Mandate",
            referenceId = "636011111111",
            epochDay = day,
            accountId = 10L,
        )
        val pendingMandate2 = PendingSmsItem(
            id = 2L,
            externalKey = "k2",
            sender = "VM-HDFCBK",
            rawBody = "Rs 1 debited RRN 636022222222",
            smsTimestampMillis = 1000L,
            epochDay = day,
            detectedType = EntryType.EXPENSE,
            amountMinor = 1_00L,
            matchedAccountId = 10L,
            suggestedTitle = "Subscription Mandate",
            referenceId = "636022222222",
        )
        val pendingMandate3 = pendingMandate2.copy(
            id = 3L,
            externalKey = "k3",
            rawBody = "Rs 1 debited RRN 636033333333",
            referenceId = "636033333333",
        )
        assertTrue(
            TallyRepository.computePendingSmsDuplicateWarnings(
                listOf(pendingMandate2, pendingMandate3),
                listOf(confirmedMandate1),
            ).isEmpty()
        )

        // 2. ₹1 Mandate debit + ₹1 Mandate reversal credit sharing the EXACT same RRN: zero false warning!
        val pendingMandateReversal = pendingMandate2.copy(
            id = 4L,
            externalKey = "k4",
            detectedType = EntryType.INCOME,
            referenceId = "636011111111",
        )
        assertTrue(
            TallyRepository.computePendingSmsDuplicateWarnings(
                listOf(pendingMandateReversal),
                listOf(confirmedMandate1),
            ).isEmpty()
        )

        // 3. 1 manual RRN-less ₹20 expense + 2 pending ₹20 SMS on same day/account: warns ONLY 1 (1-to-1)
        val manualChai = LedgerEntry(
            id = 10L,
            type = EntryType.EXPENSE,
            amountMinor = 20_00L,
            title = "Chai",
            referenceId = "",
            epochDay = day,
            accountId = 10L,
        )
        val smsChai1 = pendingMandate2.copy(id = 11L, externalKey = "c1", amountMinor = 20_00L, referenceId = "636044444444")
        val smsChai2 = pendingMandate2.copy(id = 12L, externalKey = "c2", amountMinor = 20_00L, referenceId = "636055555555")
        val chaiWarnings = TallyRepository.computePendingSmsDuplicateWarnings(
            listOf(smsChai1, smsChai2),
            listOf(manualChai),
        )
        assertEquals(1, chaiWarnings.size)
        assertEquals("Chai", chaiWarnings[11L])
        assertNull(chaiWarnings[12L])

        // 4. Manual ₹100 Cash expense (acc 2) + pending ₹100 Bank SMS (acc 1): zero false warning
        val manualCash = LedgerEntry(
            id = 20L,
            type = EntryType.EXPENSE,
            amountMinor = 100_00L,
            title = "Snacks",
            referenceId = "",
            epochDay = day,
            accountId = 2L,
        )
        val smsBank = pendingMandate2.copy(id = 21L, externalKey = "b1", amountMinor = 100_00L, matchedAccountId = 1L, referenceId = "636066666666")
        assertTrue(
            TallyRepository.computePendingSmsDuplicateWarnings(
                listOf(smsBank),
                listOf(manualCash),
            ).isEmpty()
        )

        // 5. IOU validation guard for SMS Review
        val amit = Person(id = 1L, name = "Amit", netBalanceMinor = 500_00L) // Amit owes you ₹500
        val peopleMap = mapOf(1L to amit)
        val okSettle = pendingMandate2.copy(detectedType = EntryType.IOU_SETTLE_IN, amountMinor = 300_00L, suggestedPersonId = 1L)
        assertNull(TallyRepository.validatePendingSmsIouError(okSettle, peopleMap, CurrencySpec.INR))
        val overSettle = okSettle.copy(amountMinor = 600_00L)
        assertNotNull(TallyRepository.validatePendingSmsIouError(overSettle, peopleMap, CurrencySpec.INR))
        val wrongDir = okSettle.copy(detectedType = EntryType.IOU_SETTLE_OUT)
        assertNotNull(TallyRepository.validatePendingSmsIouError(wrongDir, peopleMap, CurrencySpec.INR))
    }

    @Test
    fun pdfStatementParser_parsesSyntheticBankAndCardLayoutsAccurately() {
        // 1. Bank of Maharashtra vertically-centered 3-line + inline 1-line + multi-line channel noise
        val bomText = """
            Account No 60000001234
            IFSC MAHB0009999
            A. Statement for Account No 60000001234 from 30/09/2026 to 31/10/2026
            Sr No Date Particulars Cheque /Reference No Debit Credit Balance Channel
            UPI 111122223333/ICIC/ALICE/Payment
            1 30/09/2026 111122223333 50.00 250.00 UPI
            from P
            9999-
            2 30/09/2026 BY INTT 10.00 260.00 CENTRAL
            OFF
            3 01/10/2026 UPI 222233334444/HDFC/COFFEE SHOP/UPI 222233334444 60.00 200.00 UPI
            B. Summary for Account No 60000001234 from 30/09/2026 to 31/10/2026
            Total Transaction Count 3 Opening Balance 200.00
            Total Debit Count 1 Total Debit Amount 60.00
            Total Credit Count 2 Total Credit Amount 60.00
            Closing Balance 200.00
            * END OF STATEMENT
        """.trimIndent()
        val bomOutcome = PdfStatementParser.parseExtractedStatementText(bomText)
        assertTrue("BoM parse failed: $bomOutcome", bomOutcome is PdfStatementParseOutcome.Success)
        val bom = (bomOutcome as PdfStatementParseOutcome.Success).statement
        assertEquals("Bank of Maharashtra", bom.institutionName)
        assertEquals(AccountKind.BANK, bom.detectedAccountKind)
        assertEquals("1234", bom.accountLast4)
        assertEquals(3, bom.rows.size)
        assertTrue("BoM summary should verify mathematically", bom.summaryVerified)
        assertTrue(bom.rows[0].isCredit)
        assertEquals(50_00L, bom.rows[0].amountMinor)
        assertEquals("111122223333", bom.rows[0].referenceId)
        assertTrue(bom.rows[0].rawNarration.contains("ALICE"))
        assertTrue(bom.rows[1].isCredit)
        assertFalse(bom.rows[2].isCredit)
        assertEquals(60_00L, bom.rows[2].amountMinor)

        // 2. HDFC Bank 2-digit year, 0000-padded 16-digit UPI ref, all-zero ref, NEFT salary, empty page 2
        val hdfcText = """
            Account No : 50100000009876 OTHER
            RTGS/NEFT IFSC : HDFC0000123
            From : 01/11/2026 To : 30/11/2026 Statement of account
            Date Narration Chq./Ref.No. Value Dt Withdrawal Amt. Deposit Amt. Closing Balance
            03/11/26 UPI-TEST SHOP-xxx@okaxis- 0000123456789012 03/11/26 500.00 9,500.00
            HDFC0000123-123456789012-UPI SEND
            MONEY
            26/11/26 GOOGLE CLOUD MUMBAI IN 0000000000000000 26/11/26 2.00 9,502.00
            30/11/26 NEFT CR-CHAS0INBX01-ACME SAL NOV CHASH00012345678 30/11/26 25,000.00 34,502.00
            26
            ACME CORP-EMP
            STATEMENT SUMMARY :-
            Opening Balance Dr Count Cr Count Debits Credits Closing Bal
            10,000.00 1 2 500.00 25,002.00 34,502.00
            Generated On: 26-Dec-2026 16:33
            Page No .: 2
            Account No : 50100000009876 OTHER
            From : 01/11/2026 To : 30/11/2026 Statement of account
        """.trimIndent()
        val hdfcOutcome = PdfStatementParser.parseExtractedStatementText(hdfcText)
        assertTrue("HDFC parse failed: $hdfcOutcome", hdfcOutcome is PdfStatementParseOutcome.Success)
        val hdfc = (hdfcOutcome as PdfStatementParseOutcome.Success).statement
        assertEquals("HDFC Bank", hdfc.institutionName)
        assertEquals(AccountKind.BANK, hdfc.detectedAccountKind)
        assertEquals("9876", hdfc.accountLast4)
        assertEquals(3, hdfc.rows.size)
        assertTrue("HDFC summary should verify mathematically", hdfc.summaryVerified)
        assertFalse(hdfc.rows[0].isCredit)
        assertEquals("123456789012", hdfc.rows[0].referenceId)
        assertTrue(hdfc.rows[1].isCredit)
        assertEquals("", hdfc.rows[1].referenceId)
        assertTrue(hdfc.rows[2].isCredit)
        assertEquals("CHASH00012345678", hdfc.rows[2].referenceId)

        // 3. HDFC Credit Card ('C' Rupee glyph, '+' credit sign, timestamps, standalone 'EMI' promo badge, footer tables)
        val ccText = """
            DUPLICATE Freedom Credit Card Statement
            DEMO USER Card No. 489377XXXXXX4321
            Billing Period 16 Sep, 2026 - 15 Oct, 2026
            PREVIOUS STATEMENT DUES PAYMENTS/CREDITS RECEIVED PURCHASES/DEBIT FINANCE CHARGES TOTAL AMOUNT DUE
            C0.00
            _ C1,564.00 + C2,731.95 + C0.00 = C1,167.95
            TOTAL CREDIT LIMIT AVAILABLE CREDIT LIMIT AVAILABLE CASH LIMIT MINIMUM DUE DUE DATE
            C40,000 C38,832 C16,000
            Domestic Transactions
            DATE & TIME TRANSACTION DESCRIPTION REWARDS AMOUNT PI
            19/11/2026| 09:14 BPPY PYMT AZ0163 (Ref# 123456789012345) + C 1,562.00 l
            19/11/2026| 00:00 AMAZON + C 2.00 l
            09/10/2026| 11:52 EMI MYNTRABANGALORE C 2,530.00 l
            10/10/2026| 16:54 AMAZONINGURGAON C 201.95 l
            Eligible for EMI
            1 C2,530.00
            Rewards Program Points Summary
            1 1% CP on other spends 16 pts
            How to read GST entry in your Credit Card statement:
            SGST-VPS - Rate 9.0
        """.trimIndent()
        val ccOutcome = PdfStatementParser.parseExtractedStatementText(ccText)
        assertTrue("CC parse failed: $ccOutcome", ccOutcome is PdfStatementParseOutcome.Success)
        val cc = (ccOutcome as PdfStatementParseOutcome.Success).statement
        assertEquals(AccountKind.CREDIT_CARD, cc.detectedAccountKind)
        assertEquals("4321", cc.accountLast4)
        assertEquals(40_000_00L, cc.creditLimitMinor)
        assertEquals(4, cc.rows.size)
        assertTrue("CC summary should verify mathematically", cc.summaryVerified)
        assertTrue(cc.rows[0].isCredit)
        assertEquals(9 * 60 + 14, cc.rows[0].timeMinutes)
        assertEquals("123456789012345", cc.rows[0].referenceId)
        assertTrue(cc.rows[1].isCredit)
        assertEquals(2_00L, cc.rows[1].amountMinor)
        assertFalse(cc.rows[2].isCredit)
        assertEquals("MYNTRABANGALORE", cc.rows[2].rawNarration) // Standalone EMI promo badge stripped
        assertFalse(cc.rows[3].isCredit)
        assertEquals(201_95L, cc.rows[3].amountMinor)
    }

    @Test
    fun statementImportEngine_classifiesUnified4TypesPairsAndDeduplicatesOneToOne() {
        // 1. Glued city & descriptor cleaning on Credit Card statements
        assertEquals("Myntra", StatementImportEngine.cleanStatementMerchant("MYNTRABANGALORE", isCreditCardDescriptor = true))
        assertEquals("Amazon", StatementImportEngine.cleanStatementMerchant("AMAZONINGURGAON", isCreditCardDescriptor = true))
        assertEquals("Amazon", StatementImportEngine.cleanStatementMerchant("AMAZONMUMBAI", isCreditCardDescriptor = true))
        assertEquals("Max Hypermarket", StatementImportEngine.cleanStatementMerchant("MAX HYPERMARKET INDIAPKANCHIPURAM", isCreditCardDescriptor = true))
        assertEquals("Flipkart", StatementImportEngine.cleanStatementMerchant("FLIPKART INTERNET PRIVABANGALORE", isCreditCardDescriptor = true))

        val bomAcc = Account(id = 1L, name = "Bank of Maharashtra", kind = AccountKind.BANK, last4Digits = "1122", openingBalanceMinor = 5_000_00L)
        val hdfcAcc = Account(id = 2L, name = "HDFC Savings", kind = AccountKind.BANK, last4Digits = "5500", openingBalanceMinor = 20_000_00L)
        val cc4111 = Account(id = 3L, name = "HDFC RuPay 4111", kind = AccountKind.CREDIT_CARD, last4Digits = "4111", creditLimitMinor = 40_000_00L)
        val accounts = listOf(bomAcc, hdfcAcc, cc4111)

        val categories = listOf(
            Category(id = 1L, name = "Food & Dining"),
            Category(id = 2L, name = "Groceries"),
            Category(id = 3L, name = "Bills & Rent"),
            Category(id = 4L, name = "Transport"),
            Category(id = 5L, name = "Shopping"),
            Category(id = 6L, name = "Health"),
        )
        val streams = listOf(
            IncomeStream(id = 1L, name = "Primary Salary"),
            IncomeStream(id = 2L, name = "Freelance & Side"),
            IncomeStream(id = 3L, name = "Dividends & Interest"),
            IncomeStream(id = 4L, name = "Gifts"),
        )
        val investments = listOf(
            Investment(id = 10L, name = "Parag Parikh Flexi Cap SIP", assetClass = AssetClass.MUTUAL_FUND)
        )

        val d1 = LocalDate.of(2026, 11, 19).toEpochDay()
        val d2 = LocalDate.of(2026, 11, 20).toEpochDay()
        val d3 = LocalDate.of(2026, 11, 30).toEpochDay()

        // 2. Bank statement classification covering Salary, SIP, Card Bill, Self-Transfer (Credit leg), Interest, SMS Charges, and Refund
        val synthBank = ParsedPdfStatement(
            institutionName = "Bank of Maharashtra",
            detectedAccountKind = AccountKind.BANK,
            accountLast4 = "1122",
            accountHolderName = "MR AARAV RAJESH KULKARNI",
            ifscCode = "MAHB0000123",
            statementStartEpochDay = d1,
            statementEndEpochDay = d3,
            openingBalanceMinor = 5_000_00L,
            closingBalanceMinor = 5_000_00L + 11_000_00L + 25_000_00L + 13_00L + 2_00L - 500_00L - 1_562_00L - 17_70L,
            rows = listOf(
                RawStatementRow(0, d1, null, "UPI 111111111111/HDFC/MR AARAV RAJESH KUL/Rent", "111111111111", 11_000_00L, isCredit = true),
                RawStatementRow(1, d1, null, "UPI 222222222222/YESB/Amazon Pay India Pvt Ltd/Amazon Pay Credit Card Bill", "222222222222", 1_562_00L, isCredit = false),
                RawStatementRow(2, d1, null, "UPI 333333333333/UTIB/MUTUAL FUNDS ICCL AUTOPAY/MandateExecute", "333333333333", 500_00L, isCredit = false),
                RawStatementRow(3, d2, null, "UPI 444444444444/ICIC/Google Play/UPI", "444444444444", 2_00L, isCredit = true),
                RawStatementRow(4, d2, null, "BY INTT", "", 13_00L, isCredit = true),
                RawStatementRow(5, d2, null, "MONTHLY SMS CHA", "", 17_70L, isCredit = false),
                RawStatementRow(6, d3, null, "NEFT CR-CHAS0INBX01-ACME CORP SAL NOV 26", "CHASH00012345678", 25_000_00L, isCredit = true),
            ),
        )
        val prepBank = StatementImportEngine.prepare(
            statement = synthBank,
            accounts = accounts,
            categories = categories,
            incomeStreams = streams,
            investments = investments,
            emiLoans = emptyList(),
            existingEntries = emptyList(),
            userName = "Aarav",
            defaultLiquidAccountId = bomAcc.id,
        )
        assertEquals(bomAcc.id, prepBank.matchedAccountId)
        assertEquals(7, prepBank.newCount)
        assertTrue("Expected exact closing balance match, got ${prepBank.balanceCheck}", prepBank.balanceCheck?.isExactMatch == true)

        // Row 0: Credit self-transfer from HDFC -> BoM (even with 20-char truncated surname "MR AARAV RAJESH KUL") must set accountId=HDFC, targetAccountId=BoM
        assertEquals(EntryType.ACCOUNT_TRANSFER, prepBank.rows[0].detectedType)
        assertEquals(hdfcAcc.id, prepBank.rows[0].accountId)
        assertEquals(bomAcc.id, prepBank.rows[0].targetAccountId)
        // Row 1: Card Bill Payment from BoM -> CC 4111
        assertEquals(EntryType.CARD_BILL_PAYMENT, prepBank.rows[1].detectedType)
        assertEquals(bomAcc.id, prepBank.rows[1].accountId)
        assertEquals(cc4111.id, prepBank.rows[1].targetAccountId)
        // Row 2: SIP Investment Buy
        assertEquals(EntryType.INVEST_BUY, prepBank.rows[2].detectedType)
        assertEquals(10L, prepBank.rows[2].suggestedInvestmentId)
        // Row 3: ₹2 Google Play credit -> Refund mode (no stream, has category)
        assertEquals(EntryType.INCOME, prepBank.rows[3].detectedType)
        assertNull(prepBank.rows[3].suggestedStreamId)
        assertNotNull(prepBank.rows[3].suggestedCategoryId)
        // Row 4: Bank Interest -> Dividends & Interest stream
        assertEquals(EntryType.INCOME, prepBank.rows[4].detectedType)
        assertEquals(3L, prepBank.rows[4].suggestedStreamId)
        // Row 5: SMS Charges -> Bills & Rent expense
        assertEquals(EntryType.EXPENSE, prepBank.rows[5].detectedType)
        assertEquals(3L, prepBank.rows[5].suggestedCategoryId)
        // Row 6: NEFT Salary -> Primary Salary stream
        assertEquals(EntryType.INCOME, prepBank.rows[6].detectedType)
        assertEquals(1L, prepBank.rows[6].suggestedStreamId)
        assertTrue(prepBank.rows[6].suggestedTitle.startsWith("Salary"))

        // 3. 3x ₹1 UPI Mandate Distinct-RRN Shield: only 1 matching RRN is deduped, other 2 stay NEW!
        val existingMandate = LedgerEntry(
            id = 50L,
            type = EntryType.EXPENSE,
            amountMinor = 1_00L,
            title = "Mandate",
            referenceId = "636011111111",
            epochDay = d1,
            accountId = bomAcc.id,
        )
        val mandateStmt = synthBank.copy(
            closingBalanceMinor = null,
            rows = listOf(
                RawStatementRow(0, d1, null, "UPI 636011111111/HDFC/SUB APP/Mandate", "636011111111", 1_00L, isCredit = false),
                RawStatementRow(1, d1, null, "UPI 636022222222/HDFC/SUB APP/Mandate", "636022222222", 1_00L, isCredit = false),
                RawStatementRow(2, d1, null, "UPI 636033333333/HDFC/SUB APP/Mandate", "636033333333", 1_00L, isCredit = false),
            ),
        )
        val prepMandates = StatementImportEngine.prepare(
            statement = mandateStmt,
            accounts = accounts,
            categories = categories,
            incomeStreams = streams,
            investments = investments,
            emiLoans = emptyList(),
            existingEntries = listOf(existingMandate),
        )
        assertEquals(StatementDuplicateStatus.EXACT_REF_MATCH, prepMandates.rows[0].duplicateStatus)
        assertFalse(prepMandates.rows[0].selected)
        assertEquals(StatementDuplicateStatus.NONE, prepMandates.rows[1].duplicateStatus)
        assertTrue(prepMandates.rows[1].selected)
        assertEquals(StatementDuplicateStatus.NONE, prepMandates.rows[2].duplicateStatus)
        assertTrue(prepMandates.rows[2].selected)

        // 4. Credit Card RRN-less PDF row matches 1-to-1 against SMS-confirmed card entry (with RRN) + cross-rail BPPY PYMT (even when bank debit was truncated "Amazon Pay/Request" EXPENSE!)
        val existingTruncatedAmazonPayBankDebit = LedgerEntry(
            id = 60L,
            type = EntryType.EXPENSE,
            amountMinor = 1_562_00L,
            title = "Amazon Pay",
            referenceId = "222222222222", // Bank UPI RRN
            epochDay = d1,
            accountId = bomAcc.id,
        )
        val existingCardSwipe = LedgerEntry(
            id = 61L,
            type = EntryType.EXPENSE,
            amountMinor = 100_00L,
            title = "UPI Card Spend",
            referenceId = "999988887777", // Card SMS had an RRN; PDF row won't!
            epochDay = d2,
            accountId = cc4111.id,
        )
        val ccStmt = ParsedPdfStatement(
            institutionName = "HDFC Card",
            detectedAccountKind = AccountKind.CREDIT_CARD,
            accountLast4 = "4111",
            creditLimitMinor = 40_000_00L,
            statementStartEpochDay = d1,
            statementEndEpochDay = d3,
            rows = listOf(
                RawStatementRow(0, d1, 9 * 60 + 14, "BPPY PYMT AZ0163 (Ref# BBPS987654321)", "BBPS987654321", 1_562_00L, isCredit = true, channel = "CARD"),
                RawStatementRow(1, d1, 0, "AMAZON", "", 2_00L, isCredit = true, channel = "CARD"),
                RawStatementRow(2, d2, 12 * 60, "UPI-LOCAL SHOP", "", 100_00L, isCredit = false, channel = "CARD"),
                RawStatementRow(3, d2, 18 * 60, "UPI-OTHER SHOP", "", 100_00L, isCredit = false, channel = "CARD"),
            ),
        )
        val prepCc = StatementImportEngine.prepare(
            statement = ccStmt,
            accounts = accounts,
            categories = categories,
            incomeStreams = streams,
            investments = investments,
            emiLoans = emptyList(),
            existingEntries = listOf(existingTruncatedAmazonPayBankDebit, existingCardSwipe),
            defaultLiquidAccountId = bomAcc.id,
        )
        assertEquals(StatementDuplicateStatus.CROSS_ACCOUNT_MATCH, prepCc.rows[0].duplicateStatus)
        assertFalse(prepCc.rows[0].selected)
        assertEquals(EntryType.INCOME, prepCc.rows[1].detectedType)
        assertNull(prepCc.rows[1].suggestedStreamId) // Card credit -> Refund mode
        assertTrue(prepCc.rows[1].selected)
        assertEquals(StatementDuplicateStatus.FUZZY_MANUAL_MATCH, prepCc.rows[2].duplicateStatus)
        assertFalse(prepCc.rows[2].selected)
        assertEquals(StatementDuplicateStatus.NONE, prepCc.rows[3].duplicateStatus)
        assertTrue(prepCc.rows[3].selected)

        // 4b. Cross-statement HDFC -> BoM self-transfer RRN deduplication when importing second bank's PDF
        val committedSelfTransfer = LedgerEntry(
            id = 62L,
            type = EntryType.ACCOUNT_TRANSFER,
            amountMinor = 11_000_00L,
            title = "HDFC Savings → Bank of Maharashtra",
            referenceId = "111111111111",
            epochDay = d1,
            accountId = hdfcAcc.id,
            targetAccountId = bomAcc.id,
        )
        val hdfcSecondStmt = ParsedPdfStatement(
            institutionName = "HDFC Bank",
            detectedAccountKind = AccountKind.BANK,
            accountLast4 = "5500",
            accountHolderName = "MR AARAV RAJESH KULKARNI",
            ifscCode = "HDFC0000123",
            statementStartEpochDay = d1,
            statementEndEpochDay = d3,
            rows = listOf(
                RawStatementRow(0, d1, null, "UPI-MR AARAV RAJESH KUL-demo@okhdfcbank-MAHB0000123-111111111111-Rent", "111111111111", 11_000_00L, isCredit = false),
            ),
        )
        val prepHdfcAgainstBom = StatementImportEngine.prepare(
            statement = hdfcSecondStmt,
            accounts = accounts,
            categories = categories,
            incomeStreams = streams,
            investments = investments,
            emiLoans = emptyList(),
            existingEntries = listOf(committedSelfTransfer),
            userName = "Aarav",
            defaultLiquidAccountId = bomAcc.id,
        )
        assertEquals(EntryType.ACCOUNT_TRANSFER, prepHdfcAgainstBom.rows[0].detectedType)
        assertEquals(StatementDuplicateStatus.EXACT_REF_MATCH, prepHdfcAgainstBom.rows[0].duplicateStatus)
        assertFalse(prepHdfcAgainstBom.rows[0].selected)

        // 5. Pending SMS Auto-Sync Matcher (1-to-1, preferring exact CARD_BILL_PAYMENT over generic EXPENSE)
        val existingCardBill = existingTruncatedAmazonPayBankDebit.copy(
            type = EntryType.CARD_BILL_PAYMENT,
            title = "HDFC RuPay 4111 Bill Payment",
            targetAccountId = cc4111.id,
        )
        val pendingList = listOf(
            PendingSmsItem(id = 101L, externalKey = "p1", sender = "VM-MAHABK", rawBody = "", smsTimestampMillis = 0L, epochDay = d1, detectedType = EntryType.EXPENSE, amountMinor = 1_562_00L, matchedAccountId = bomAcc.id, suggestedTitle = "Amazon Pay", referenceId = "222222222222"),
            PendingSmsItem(id = 102L, externalKey = "p2", sender = "VM-MAHABK", rawBody = "", smsTimestampMillis = 0L, epochDay = d1, detectedType = EntryType.CARD_BILL_PAYMENT, amountMinor = 1_562_00L, matchedAccountId = bomAcc.id, matchedTargetAccountId = cc4111.id, suggestedTitle = "Card Bill", referenceId = "222222222222"),
            PendingSmsItem(id = 103L, externalKey = "p3", sender = "VM-MAHABK", rawBody = "", smsTimestampMillis = 0L, epochDay = d1, detectedType = EntryType.EXPENSE, amountMinor = 99_00L, matchedAccountId = bomAcc.id, suggestedTitle = "Unrelated", referenceId = "555555555555"),
        )
        val synced = StatementImportEngine.matchPendingSmsToCommittedStatementEntries(pendingList, listOf(existingCardBill))
        assertEquals(listOf(102L), synced)

        // 6. Date-range filtering keeps only in-range rows
        val ranged = StatementImportEngine.prepare(
            statement = synthBank,
            accounts = accounts,
            categories = categories,
            incomeStreams = streams,
            investments = investments,
            emiLoans = emptyList(),
            existingEntries = emptyList(),
            fromEpochDay = d2,
            toEpochDay = d2,
        )
        assertEquals(3, ranged.rows.size)
        assertTrue(ranged.rows.all { it.rawRow.epochDay == d2 })

        // 7. Closing balance check stays exact even when newer post-statement entries exist
        val postStmtEntry = LedgerEntry(
            id = 99L,
            type = EntryType.EXPENSE,
            amountMinor = 999_00L,
            baseAmountMinor = 999_00L,
            title = "Post-statement spend",
            epochDay = d3 + 5L,
            accountId = bomAcc.id,
        )
        val prepWithFuture = StatementImportEngine.prepare(
            statement = synthBank,
            accounts = accounts,
            categories = categories,
            incomeStreams = streams,
            investments = investments,
            emiLoans = emptyList(),
            existingEntries = listOf(postStmtEntry),
            userName = "Aarav",
            defaultLiquidAccountId = bomAcc.id,
        )
        assertTrue("Post-statement entry must not skew statement closing balance check", prepWithFuture.balanceCheck?.isExactMatch == true)
    }

    @Test
    fun roomV1SchemaAndArchitectureInvariants_stayClean() {
        // Resolve exported Room schema directory regardless of Gradle CWD (root project vs :app module)
        val schemaDir = listOf(
            java.io.File("schemas/com.lokesh.tally.data.TallyDatabase"),
            java.io.File("app/schemas/com.lokesh.tally.data.TallyDatabase"),
        ).firstOrNull { it.isDirectory }
        assertNotNull("Expected exported Room schema directory", schemaDir)
        val schemaFiles = schemaDir!!.listFiles()?.filter { it.extension == "json" }?.map { it.name }?.sorted().orEmpty()
        assertEquals("Room baseline must stay squashed to single 1.json schema", listOf("1.json"), schemaFiles)

        val schemaText = java.io.File(schemaDir, "1.json").readText()
        assertTrue(schemaText.contains("\"version\": 1,"))
        val tables = Regex(""""tableName":\s*"([^"]+)"""").findAll(schemaText).map { it.groupValues[1] }.toList()
        assertEquals("Expected lean 15-table Room v1 schema, got: $tables", 15, tables.size)
        assertFalse("Dead investment_snapshots table must stay deleted", "investment_snapshots" in tables)
        assertTrue("timelineId FK must be enforced in ledger_entries SQL", schemaText.contains("FOREIGN KEY(`timelineId`) REFERENCES `timeline_events`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL"))
        assertTrue("importBatchId FK must be enforced in ledger_entries SQL", schemaText.contains("FOREIGN KEY(`importBatchId`) REFERENCES `import_batches`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL"))

        // Ensure deleted classes never silently return
        assertFalse(runCatching { Class.forName("com.lokesh.tally.data.InvestmentSnapshot") }.isSuccess)
        assertFalse(runCatching { Class.forName("com.lokesh.tally.data.InvestmentWithSnapshots") }.isSuccess)
        assertFalse(runCatching { Class.forName("com.lokesh.tally.util.UpiSmsParser") }.isSuccess)
    }

    @Test
    fun customCategoryPersistence_neverDeletedByStartupOrRepo() {
        val dataDir = listOf(
            java.io.File("src/main/java/com/lokesh/tally/data"),
            java.io.File("app/src/main/java/com/lokesh/tally/data"),
        ).firstOrNull { it.isDirectory }
        assertNotNull("Expected data package directory", dataDir)
        val repoLayerFiles = dataDir!!.listFiles()
            ?.filter { it.isFile && it.extension == "kt" && it.name != "TallyDao.kt" }
            .orEmpty()
        assertTrue("Expected TallyRepository and extracted collaborators", repoLayerFiles.isNotEmpty())
        val combinedText = repoLayerFiles.joinToString("\n") { it.readText() }
        assertFalse("Repository layer must never hard-delete categories", combinedText.contains("dao.deleteCategory("))
        assertEquals(
            "clearAllCategories must only appear in resetToFreshSetup and importBackupJsonString",
            2,
            Regex("""dao\.clearAllCategories\(\)""").findAll(combinedText).count(),
        )
        val sampleSeederText = repoLayerFiles.firstOrNull { it.name == "SampleDataSeeder.kt" }?.readText().orEmpty()
        assertFalse(
            "Startup trimmer must never delete user categories by name",
            sampleSeederText.contains("Travel & Trips") && sampleSeederText.contains("ensureDefaultCurrenciesAndMasterData"),
        )
    }

    @Test
    fun statementBalanceEffect_keepCurrentProtectsVaultsAdjustedBalancesAndCrossAccounts() {
        val bank = Account(
            id = 1L,
            name = "HDFC Bank",
            kind = AccountKind.BANK,
            openingBalanceMinor = 50_000_00L,
            cachedBalanceMinor = 50_000_00L,
        )
        val card = Account(
            id = 2L,
            name = "HDFC Card",
            kind = AccountKind.CREDIT_CARD,
            openingBalanceMinor = 10_000_00L,
            cachedBalanceMinor = 10_000_00L,
        )
        val otherBank = Account(
            id = 3L,
            name = "BoM Savings",
            kind = AccountKind.BANK,
            openingBalanceMinor = 20_000_00L,
            cachedBalanceMinor = 20_000_00L,
        )
        val accountsById = listOf(bank, card, otherBank).associateBy { it.id }

        val rows = listOf(
            PreparedStatementRow(
                rowIndex = 0,
                rawRow = RawStatementRow(0, 20000L, null, "UPI-Swiggy", "111111111111", 500_00L, false),
                selected = true,
                detectedType = EntryType.EXPENSE,
                suggestedTitle = "Swiggy",
                cleanCounterparty = "Swiggy",
                referenceId = "111111111111",
                accountId = bank.id,
            ),
            PreparedStatementRow(
                rowIndex = 1,
                rawRow = RawStatementRow(1, 20001L, null, "NEFT Refund", "222222222222", 200_00L, true),
                selected = true,
                detectedType = EntryType.INCOME,
                suggestedTitle = "Refund",
                cleanCounterparty = "Swiggy",
                referenceId = "222222222222",
                accountId = bank.id,
            ),
            PreparedStatementRow(
                rowIndex = 2,
                rawRow = RawStatementRow(2, 20002L, null, "CC Bill Payment", "333333333333", 4_000_00L, false),
                selected = true,
                detectedType = EntryType.CARD_BILL_PAYMENT,
                suggestedTitle = "HDFC Card Bill Payment",
                cleanCounterparty = "HDFC Card",
                referenceId = "333333333333",
                accountId = bank.id,
                targetAccountId = card.id,
            ),
            PreparedStatementRow(
                rowIndex = 3,
                rawRow = RawStatementRow(3, 20003L, null, "Self Transfer", "444444444444", 3_000_00L, false),
                selected = true,
                detectedType = EntryType.ACCOUNT_TRANSFER,
                suggestedTitle = "HDFC Bank → BoM Savings",
                cleanCounterparty = "Self",
                referenceId = "444444444444",
                accountId = bank.id,
                targetAccountId = otherBank.id,
            ),
        )

        val deltas = StatementImportEngine.computeSelectedAccountDeltas(bank.id, rows, accountsById)
        assertEquals(-7_300_00L, deltas[bank.id])
        assertEquals(-4_000_00L, deltas[card.id])
        assertEquals(+3_000_00L, deltas[otherBank.id])

        // Applying openingBalance shift = -delta keeps ALL 3 accounts' cachedBalanceMinor mathematically identical!
        assertEquals(bank.cachedBalanceMinor, bank.openingBalanceMinor + (-deltas[bank.id]!!) + deltas[bank.id]!!)
        assertEquals(card.cachedBalanceMinor, card.openingBalanceMinor + (-deltas[card.id]!!) + deltas[card.id]!!)
        assertEquals(otherBank.cachedBalanceMinor, otherBank.openingBalanceMinor + (-deltas[otherBank.id]!!) + deltas[otherBank.id]!!)

        // Smart default: Vaults-adjusted balance on day 20050 -> historical rows ending 20003 default to KEEP CURRENT
        val stmt = ParsedPdfStatement("HDFC Bank", AccountKind.BANK, "1234", rows = rows.map { it.rawRow })
        assertTrue(
            StatementImportEngine.shouldDefaultKeepCurrentBalance(
                statement = stmt,
                targetAccount = bank,
                rows = rows,
                existingEntries = emptyList(),
                balanceCheck = StatementBalanceCheck(20003L, 42_000_00L, 42_700_00L, 700_00L, false),
                lastBalanceAdjustedEpochDay = 20050L,
                todayEpochDay = 20060L,
            )
        )
        // Exact closing balance match -> defaults to UPDATE BALANCE
        assertFalse(
            StatementImportEngine.shouldDefaultKeepCurrentBalance(
                statement = stmt,
                targetAccount = bank,
                rows = rows,
                existingEntries = emptyList(),
                balanceCheck = StatementBalanceCheck(20003L, 42_700_00L, 42_700_00L, 0L, true),
                lastBalanceAdjustedEpochDay = 20050L,
                todayEpochDay = 20060L,
            )
        )
        // Pre-earliest-entry historical backfill -> defaults to KEEP CURRENT even without adjusted-day stamp
        val newerExisting = listOf(
            LedgerEntry(id = 99L, type = EntryType.EXPENSE, amountMinor = 100_00L, baseAmountMinor = 100_00L, title = "Recent Coffee", epochDay = 20020L, accountId = bank.id)
        )
        assertTrue(
            StatementImportEngine.shouldDefaultKeepCurrentBalance(
                statement = stmt,
                targetAccount = bank,
                rows = rows,
                existingEntries = newerExisting,
                balanceCheck = null,
                lastBalanceAdjustedEpochDay = null,
                todayEpochDay = 20060L,
            )
        )
    }

    @Test
    fun statementRefunds_matchSameStatementAndDelayedPdfExpensesWithIdenticalCategory() {
        val bank = Account(id = 1L, name = "HDFC Bank", kind = AccountKind.BANK, last4Digits = "4321")
        val customHobbyCat = Category(id = 77L, name = "Hobbies & Gear", emoji = "🎧")
        val foodCat = Category(id = 1L, name = "Food & Dining", emoji = "🍜")
        val shoppingCat = Category(id = 2L, name = "Shopping", emoji = "🛍️")
        val categories = listOf(foodCat, shoppingCat, customHobbyCat)
        val streams = listOf(IncomeStream(id = 10L, name = "Salary", emoji = "💼"))

        // Case A: Expense + 20-day delayed refund to SAME custom VPA already imported from a past PDF (rawSms = "")
        val pastPdfExpense = LedgerEntry(
            id = 50L,
            type = EntryType.EXPENSE,
            amountMinor = 2_499_00L,
            baseAmountMinor = 2_499_00L,
            title = "Studio Headphones",
            merchantOrPerson = "",
            rawSms = "",
            searchableText = "studio headphones audiogear@icici audiogear",
            epochDay = 20000L,
            accountId = bank.id,
            categoryId = customHobbyCat.id,
        )
        val stmtA = ParsedPdfStatement(
            institutionName = "HDFC Bank",
            detectedAccountKind = AccountKind.BANK,
            accountLast4 = "4321",
            rows = listOf(
                RawStatementRow(
                    rowIndex = 0,
                    epochDay = 20020L, // 20 days later (beyond old 7-day limit!)
                    rawNarration = "UPI-AUDIOGEAR-audiogear@icici-ICIC0001234-612345678901-Returned",
                    referenceId = "612345678901",
                    amountMinor = 1_200_00L,
                    isCredit = true,
                ),
                // Case B: Both debit and credit inside SAME statement
                RawStatementRow(
                    rowIndex = 1,
                    epochDay = 20021L,
                    rawNarration = "UPI-ZOMATO-zomato@hdfcbank-HDFC0000123-612345678902-Order",
                    referenceId = "612345678902",
                    amountMinor = 450_00L,
                    isCredit = false,
                ),
                RawStatementRow(
                    rowIndex = 2,
                    epochDay = 20024L,
                    rawNarration = "UPI-ZOMATO-zomato@hdfcbank-HDFC0000123-612345678903-Cancel",
                    referenceId = "612345678903",
                    amountMinor = 450_00L,
                    isCredit = true,
                ),
                // Case C: Standalone refund whose original expense is NOT in Tally
                RawStatementRow(
                    rowIndex = 3,
                    epochDay = 20025L,
                    rawNarration = "UPI-AMAZON-amazonpay@apl-UTIB0000123-612345678904-REFUND",
                    referenceId = "612345678904",
                    amountMinor = 799_00L,
                    isCredit = true,
                ),
            ),
        )

        val prep = StatementImportEngine.prepare(
            statement = stmtA,
            accounts = listOf(bank),
            categories = categories,
            incomeStreams = streams,
            investments = emptyList(),
            emiLoans = emptyList(),
            existingEntries = listOf(pastPdfExpense),
        )
        val r0 = prep.rows.first { it.rowIndex == 0 }
        assertEquals(EntryType.INCOME, r0.detectedType)
        assertNull("20-day delayed VPA refund must NOT count as earned income", r0.suggestedStreamId)
        assertEquals("Must inherit custom category from past PDF-imported expense", customHobbyCat.id, r0.suggestedCategoryId)

        val r1 = prep.rows.first { it.rowIndex == 1 }
        val r2 = prep.rows.first { it.rowIndex == 2 }
        assertEquals(EntryType.INCOME, r2.detectedType)
        assertNull("Same-statement reversal must NOT count as earned income", r2.suggestedStreamId)
        assertEquals("Same-statement refund must match debit's exact category", r1.suggestedCategoryId, r2.suggestedCategoryId)
        assertEquals(foodCat.id, r2.suggestedCategoryId)

        val r3 = prep.rows.first { it.rowIndex == 3 }
        assertEquals(EntryType.INCOME, r3.detectedType)
        assertNull("Standalone refund must NOT count as earned income", r3.suggestedStreamId)
        assertEquals("Standalone Amazon refund must auto-resolve to Shopping", shoppingCat.id, r3.suggestedCategoryId)
    }

    @Test
    fun statementDraftStorage_jsonRoundTripAndDuplicateRefreshPreserveEdits() {
        val bank = Account(id = 1L, name = "HDFC Bank", kind = AccountKind.BANK, last4Digits = "1234")
        val r0 = RawStatementRow(0, 20010L, 615, "UPI-SWIGGY", "600011112222", 350_00L, false, 9650_00L)
        val r1 = RawStatementRow(1, 20011L, null, "UPI-AMAZON", "600033334444", 1200_00L, false, 8450_00L)
        val stmt = ParsedPdfStatement(
            institutionName = "HDFC Bank",
            detectedAccountKind = AccountKind.BANK,
            accountLast4 = "1234",
            statementStartEpochDay = 20001L,
            statementEndEpochDay = 20030L,
            openingBalanceMinor = 10_000_00L,
            closingBalanceMinor = 8_450_00L,
            summaryVerified = true,
            rows = listOf(r0, r1),
        )
        val prepared = PreparedStatementImport(
            statement = stmt,
            matchedAccountId = bank.id,
            fromEpochDay = 20005L,
            toEpochDay = 20025L,
            rows = listOf(
                PreparedStatementRow(
                    rowIndex = 0,
                    rawRow = r0,
                    selected = true,
                    detectedType = EntryType.EXPENSE,
                    suggestedTitle = "Team Lunch",
                    cleanCounterparty = "Swiggy",
                    vpaHandle = "swiggy@icici",
                    referenceId = "600011112222",
                    accountId = bank.id,
                    suggestedCategoryId = 5L,
                    suggestedTimelineId = 9L,
                ),
                PreparedStatementRow(
                    rowIndex = 1,
                    rawRow = r1,
                    selected = true,
                    detectedType = EntryType.EXPENSE,
                    suggestedTitle = "Kindle Case",
                    cleanCounterparty = "Amazon",
                    referenceId = "600033334444",
                    accountId = bank.id,
                    suggestedCategoryId = 2L,
                ),
            ),
            newCount = 2,
            duplicateCount = 0,
            selectedCount = 2,
            balanceCheck = null,
        )
        val draft = com.lokesh.tally.util.SavedStatementDraft(
            id = "draft_abc123",
            savedAtMillis = 1700000000000L,
            fileName = "hdfc_nov.pdf",
            prepared = prepared,
            keepCurrentBalance = true,
        )
        val json = com.lokesh.tally.util.StatementDraftStorage.serializeDraftToJson(draft)
        val parsed = com.lokesh.tally.util.StatementDraftStorage.parseDraftFromJson(json)
        assertNotNull(parsed)
        assertEquals("draft_abc123", parsed!!.id)
        assertEquals("hdfc_nov.pdf", parsed.fileName)
        assertTrue(parsed.keepCurrentBalance)
        assertEquals(20005L, parsed.prepared.fromEpochDay)
        assertEquals(20025L, parsed.prepared.toEpochDay)
        assertEquals("Team Lunch", parsed.prepared.rows[0].suggestedTitle)
        assertEquals(5L, parsed.prepared.rows[0].suggestedCategoryId)
        assertEquals(9L, parsed.prepared.rows[0].suggestedTimelineId)
        assertNull(parsed.prepared.rows[1].suggestedTimelineId)

        // Simulate user adding row 0 to Tally before resuming draft -> row 0 becomes duplicate & unselected, edits preserved!
        val newlyAddedEntry = LedgerEntry(
            id = 700L,
            type = EntryType.EXPENSE,
            amountMinor = 350_00L,
            baseAmountMinor = 350_00L,
            title = "Team Lunch",
            referenceId = "600011112222",
            epochDay = 20010L,
            accountId = bank.id,
        )
        val refreshed = StatementImportEngine.refreshDraftDuplicates(
            draftRows = parsed.prepared.rows,
            statementAccountId = bank.id,
            isCardStatement = false,
            activeCards = emptyList(),
            existingEntries = listOf(newlyAddedEntry),
        )
        assertEquals(StatementDuplicateStatus.EXACT_REF_MATCH, refreshed[0].duplicateStatus)
        assertFalse("Newly duplicated row must auto-unselect", refreshed[0].selected)
        assertEquals("User's renamed title must be preserved", "Team Lunch", refreshed[0].suggestedTitle)
        assertEquals(StatementDuplicateStatus.NONE, refreshed[1].duplicateStatus)
        assertTrue(refreshed[1].selected)
        assertEquals("Kindle Case", refreshed[1].suggestedTitle)
    }

    @Test
    fun statementFollowUps_newAccountDefaultsUpdate_splitsRoundTrip_andSplitSourceRef() {
        val bank = Account(
            id = 1L,
            name = "HDFC Bank",
            kind = AccountKind.BANK,
            openingBalanceMinor = 10_000_00L,
            cachedBalanceMinor = 10_000_00L,
        )
        val r0 = RawStatementRow(0, 20010L, null, "UPI-Dinner", "700011112222", 1_500_00L, false, 8_500_00L)
        val stmt = ParsedPdfStatement("HDFC Bank", AccountKind.BANK, "4321", rows = listOf(r0))
        val row = PreparedStatementRow(
            rowIndex = 0,
            rawRow = r0,
            selected = true,
            detectedType = EntryType.EXPENSE,
            suggestedTitle = "Team Dinner",
            cleanCounterparty = "Dinner",
            referenceId = "700011112222",
            accountId = bank.id,
            splits = listOf(
                com.lokesh.tally.util.StatementRowSplit(personId = 11L, amountMinor = 500_00L),
                com.lokesh.tally.util.StatementRowSplit(personId = 12L, amountMinor = 500_00L),
            ),
        )
        // Newly created account inside Statement Review ALWAYS defaults to Update balance even for old PDF without closing balance
        assertFalse(
            StatementImportEngine.shouldDefaultKeepCurrentBalance(
                statement = stmt,
                targetAccount = bank,
                rows = listOf(row),
                existingEntries = emptyList(),
                balanceCheck = null,
                lastBalanceAdjustedEpochDay = 20050L,
                todayEpochDay = 20060L,
                isNewlyCreatedInStatement = true,
            )
        )
        // Ready-to-confirm accepts valid splits and rejects splits exceeding row total
        assertTrue(isStatementRowReadyToConfirm(row, bank.id))
        val overSplit = row.copy(
            splits = listOf(com.lokesh.tally.util.StatementRowSplit(personId = 11L, amountMinor = 1_600_00L))
        )
        assertFalse(isStatementRowReadyToConfirm(overSplit, bank.id))

        // Draft JSON round-trip preserves StatementRowSplit list cleanly
        val draft = com.lokesh.tally.util.SavedStatementDraft(
            id = "draft_splits",
            savedAtMillis = 1700000000123L,
            fileName = "stmt_splits.pdf",
            prepared = PreparedStatementImport(
                statement = stmt,
                matchedAccountId = bank.id,
                fromEpochDay = null,
                toEpochDay = null,
                rows = listOf(row),
                newCount = 1,
                duplicateCount = 0,
                selectedCount = 1,
                balanceCheck = null,
            ),
            keepCurrentBalance = false,
        )
        val parsed = com.lokesh.tally.util.StatementDraftStorage.parseDraftFromJson(
            com.lokesh.tally.util.StatementDraftStorage.serializeDraftToJson(draft)
        )
        assertNotNull(parsed)
        assertEquals(2, parsed!!.prepared.rows[0].splits.size)
        assertEquals(11L, parsed.prepared.rows[0].splits[0].personId)
        assertEquals(500_00L, parsed.prepared.rows[0].splits[0].amountMinor)
        assertEquals(12L, parsed.prepared.rows[0].splits[1].personId)

        // Split source reference tag stays deterministic
        assertEquals("split_src:42", TallyRepository.splitSourceRef(42L))

        // Negative-net category sorting puts positive spend descending first, refund surpluses last
        val sortedCats = listOf(
            "RefundCat" to -400_00L,
            "Food" to 1_200_00L,
            "Bills" to 3_000_00L,
            "BigRefund" to -900_00L,
        ).sortedWith(
            compareByDescending<Pair<String, Long>> { it.second >= 0L }
                .thenByDescending { it.second }
        )
        assertEquals(listOf("Bills", "Food", "RefundCat", "BigRefund"), sortedCats.map { it.first })
    }

    @Test
    fun sectionB_settingsDefaultsAndHeatmapLevelThresholds() {
        val defaults = AppSettings()
        assertFalse(defaults.useMonthlySpendCap)
        assertTrue(defaults.pulseShowBudgetBar)
        assertEquals(1, defaults.pulseEnabledInsightCount)
        assertEquals(2, defaults.copy(useMonthlySpendCap = true).pulseEnabledInsightCount)
        assertEquals(1, defaults.copy(useMonthlySpendCap = true, pulseShowBudgetBar = false).pulseEnabledInsightCount)

        assertEquals(0, com.lokesh.tally.ui.screens.heatmapLevelIndex(0L, 0f))
        assertEquals(0, com.lokesh.tally.ui.screens.heatmapLevelIndex(0L, 0.9f))
        assertEquals(1, com.lokesh.tally.ui.screens.heatmapLevelIndex(100_00L, 0.10f))
        assertEquals(2, com.lokesh.tally.ui.screens.heatmapLevelIndex(200_00L, 0.30f))
        assertEquals(3, com.lokesh.tally.ui.screens.heatmapLevelIndex(300_00L, 0.50f))
        assertEquals(4, com.lokesh.tally.ui.screens.heatmapLevelIndex(400_00L, 0.75f))
        assertEquals(5, com.lokesh.tally.ui.screens.heatmapLevelIndex(500_00L, 0.95f))
    }

    @Test
    fun reminderRolloverAndAiPromptSuite_handleEmptySparseAndPrivacyMasking() {
        val today = java.time.LocalDate.of(2026, 12, 29).toEpochDay()
        // Rolling forward preserves monthly anchor and advances past today - 2
        val oldDue = java.time.LocalDate.of(2026, 10, 5).toEpochDay()
        val rolled = TallyRepository.computeNextReminderEpochDay(oldDue, "MONTHLY", today)
        assertTrue("Expected rolled date >= today - 2", rolled >= today - 2L)
        assertEquals(5, java.time.LocalDate.ofEpochDay(rolled).dayOfMonth)

        // Upcoming/current reminder advances exactly one cycle
        val todayDue = today
        val nextMonth = TallyRepository.computeNextReminderEpochDay(todayDue, "MONTHLY", today)
        assertEquals(java.time.LocalDate.ofEpochDay(today).plusMonths(1).toEpochDay(), nextMonth)

        // 1. Empty ledger: no crashes, clear statusBanner, 4 cards present
        val emptySuite = com.lokesh.tally.util.AiAdvisorPrompts.buildSuite(
            window = com.lokesh.tally.util.AiPromptWindow.LAST_30_DAYS,
            maskNames = false,
            todayEpochDay = today,
            settings = AppSettings(),
            accounts = emptyList(),
            categories = emptyList(),
            streams = emptyList(),
            funds = emptyList(),
            investments = emptyList(),
            emiLoans = emptyList(),
            people = emptyList(),
            entries = emptyList(),
        )
        assertFalse(emptySuite.hasAnyLedgerData)
        assertNotNull(emptySuite.statusBanner)
        assertEquals(4, emptySuite.cards.size)

        // 2. Sparse & zero-income window injects guardrails and maskNames strips real identifiers
        val secretAcc = Account(id = 1L, name = "HDFC Secret Savings", kind = AccountKind.BANK, cachedBalanceMinor = 50_000_00L)
        val secretCard = Account(id = 2L, name = "Axis Secret Card", kind = AccountKind.CREDIT_CARD, creditLimitMinor = 100_000_00L, cachedBalanceMinor = 12_000_00L)
        val secretFund = VirtualFund(id = 1L, name = "My Private Emergency", fundType = FundType.EMERGENCY, allocatedMinor = 25_000_00L)
        val secretInv = Investment(id = 1L, name = "Secret Nifty Index", assetClass = AssetClass.MUTUAL_FUND, investedPrincipalMinor = 40_000_00L)
        val secretPerson = Person(id = 1L, name = "Rahul Secret", netBalanceMinor = 2_000_00L)
        val secretLoan = EmiLoan(id = 1L, title = "Secret Laptop EMI", kind = "CARD_EMI", linkedCardAccountId = 2L, principalMinor = 60_000_00L, remainingPrincipalMinor = 30_000_00L, monthlyInstallmentMinor = 5_000_00L, totalMonths = 12, paidMonths = 6, nextDueEpochDay = today + 2L)
        val foodCat = Category(id = 1L, name = "Food", emoji = "🍜", isEssential = false)
        val sparseEntries = listOf(
            LedgerEntry(id = 1L, type = EntryType.EXPENSE, amountMinor = 500_00L, baseAmountMinor = 500_00L, title = "Secret Cafe Spend", epochDay = today, accountId = 1L, categoryId = 1L)
        )

        val maskedSuite = com.lokesh.tally.util.AiAdvisorPrompts.buildSuite(
            window = com.lokesh.tally.util.AiPromptWindow.THIS_MONTH,
            maskNames = true,
            todayEpochDay = today,
            settings = AppSettings(),
            accounts = listOf(secretAcc, secretCard),
            categories = listOf(foodCat),
            streams = listOf(IncomeStream(id = 1L, name = "Secret Employer")),
            funds = listOf(secretFund),
            investments = listOf(secretInv),
            emiLoans = listOf(secretLoan),
            people = listOf(secretPerson),
            entries = sparseEntries,
        )
        assertTrue(maskedSuite.hasAnyLedgerData)
        maskedSuite.cards.forEach { card ->
            assertTrue("Expected guardrails in ${card.id}", card.prompt.contains("[CONTEXT NOTES FOR AI]"))
            assertFalse("Bank leaked in ${card.id}", card.prompt.contains("HDFC Secret Savings"))
            assertFalse("Card leaked in ${card.id}", card.prompt.contains("Axis Secret Card"))
            assertFalse("Fund leaked in ${card.id}", card.prompt.contains("My Private Emergency"))
            assertFalse("Inv leaked in ${card.id}", card.prompt.contains("Secret Nifty Index"))
            assertFalse("Person leaked in ${card.id}", card.prompt.contains("Rahul Secret"))
            assertFalse("Loan leaked in ${card.id}", card.prompt.contains("Secret Laptop EMI"))
            assertFalse("Title leaked in ${card.id}", card.prompt.contains("Secret Cafe Spend"))
            assertFalse("Stream leaked in ${card.id}", card.prompt.contains("Secret Employer"))
        }
    }

    @Test
    fun phase1_verifiedCorrectnessFixes_allPass() {
        val spec = CurrencySpec.INR
        val today = LocalDate.of(2026, 12, 31).toEpochDay()

        // 1. Multi-page Credit Card PDF must NOT truncate Page 2+ transactions on "Page 1 of 3"
        val multiPageCcText = """
            DUPLICATE Freedom Credit Card Statement
            DEMO USER Card No. 489377XXXXXX4321
            Billing Period 16 Nov, 2026 - 15 Dec, 2026
            PREVIOUS STATEMENT DUES PAYMENTS/CREDITS RECEIVED PURCHASES/DEBIT FINANCE CHARGES TOTAL AMOUNT DUE
            C0.00
            _ C1,000.00 + C1,750.00 + C0.00 = C750.00
            TOTAL CREDIT LIMIT AVAILABLE CREDIT LIMIT AVAILABLE CASH LIMIT MINIMUM DUE DUE DATE
            C40,000 C39,250 C16,000
            Domestic Transactions
            DATE & TIME TRANSACTION DESCRIPTION REWARDS AMOUNT PI
            19/11/2026| 09:14 BPPY PYMT AZ0163 (Ref# 123456789012345) + C 1,000.00 l
            20/11/2026| 11:20 SWIGGYBANGALORE C 500.00 l
            Page 1 of 2
            DATE & TIME TRANSACTION DESCRIPTION REWARDS AMOUNT PI
            22/11/2026| 18:40 AMAZONMUMBAI C 1,250.00 l
            Rewards Program Points Summary
            1 1% CP on other spends 12 pts
        """.trimIndent()
        val ccOut = PdfStatementParser.parseExtractedStatementText(multiPageCcText)
        assertTrue("Multi-page CC parse failed: $ccOut", ccOut is PdfStatementParseOutcome.Success)
        val ccStmt = (ccOut as PdfStatementParseOutcome.Success).statement
        assertEquals(3, ccStmt.rows.size)
        assertTrue("Multi-page CC summary should verify", ccStmt.summaryVerified)
        assertEquals(1_250_00L, ccStmt.rows[2].amountMinor)
        assertFalse(ccStmt.rows[2].isCredit)

        // 2. Bank statement Row-0 direction back-solved from summary totals when opening balance is omitted
        val row0BankText = """
            HDFC BANK Account Statement
            Account No: 50100123459876
            From : 01/11/2026 To : 05/11/2026
            Date Narration Chq./Ref.No. Value Dt Withdrawal Amt. Deposit Amt. Closing Balance
            01/11/26 NEFT-ACME-PAYROLL 0000111222333 01/11/26 25,000.00 30,000.00
            02/11/26 UPI-SWIGGY-123456789012 0000123456789012 02/11/26 500.00 29,500.00
            STATEMENT SUMMARY :-
            Total Debit Count 1
            Total Credit Count 1
            Total Debit Amount 500.00
            Total Credit Amount 25,000.00
        """.trimIndent()
        val bankOut = PdfStatementParser.parseExtractedStatementText(row0BankText)
        assertTrue("Bank parse failed: $bankOut", bankOut is PdfStatementParseOutcome.Success)
        val bankStmt = (bankOut as PdfStatementParseOutcome.Success).statement
        assertEquals(2, bankStmt.rows.size)
        assertTrue("Row 0 should solve as credit from summary totals", bankStmt.rows[0].isCredit)
        assertFalse("Row 1 should solve as debit", bankStmt.rows[1].isCredit)

        // 3. Same-RRN opposite-direction reversal / mandate refund leg compatibility
        val debitLegs = TallyRepository.entryDirectionLegs(EntryType.EXPENSE, 1L, null)
        val creditRefundLegs = TallyRepository.entryDirectionLegs(EntryType.INCOME, 1L, null)
        val transferLegs = TallyRepository.entryDirectionLegs(EntryType.ACCOUNT_TRANSFER, 1L, 2L)
        assertFalse(TallyRepository.sharesCompatibleDirectionLeg(debitLegs, creditRefundLegs))
        assertTrue(TallyRepository.sharesCompatibleDirectionLeg(debitLegs, debitLegs))
        assertTrue(TallyRepository.sharesCompatibleDirectionLeg(debitLegs, transferLegs))
        assertTrue(TallyRepository.sharesCompatibleDirectionLeg(TallyRepository.entryDirectionLegs(EntryType.INCOME, 2L, null), transferLegs))

        // 4. namesMatchSelf: reject 1-token matches against merchants/peers while preserving 20-char truncation
        assertFalse(StatementImportEngine.namesMatchSelf("LOKESH MEDICALS", "", "Lokesh"))
        assertFalse(StatementImportEngine.namesMatchSelf("LOKESH SHARMA", "", "Lokesh"))
        assertFalse(StatementImportEngine.namesMatchSelf("LOKESH", "MR LOKESH PATIL", "Lokesh"))
        assertTrue(StatementImportEngine.namesMatchSelf("MR AARAV RAJESH KUL", "MR AARAV RAJESH KULKARNI", "Aarav"))
        assertTrue(StatementImportEngine.namesMatchSelf("LOKESH", "", "Lokesh"))

        // 5. EntryDraftValidator entity guards + edit-safe fund release + chronological batch IOU validation
        val acc1 = Account(id = 1L, name = "HDFC Bank", kind = AccountKind.BANK, cachedBalanceMinor = 50_000_00L)
        val acc2 = Account(id = 2L, name = "SBI Bank", kind = AccountKind.BANK, cachedBalanceMinor = 10_000_00L)
        val card1 = Account(id = 3L, name = "HDFC Card", kind = AccountKind.CREDIT_CARD, creditLimitMinor = 50_000_00L)
        val fund1 = VirtualFund(id = 10L, name = "Travel", allocatedMinor = 1_000_00L)
        val inv1 = Investment(id = 20L, name = "Nifty 50", assetClass = AssetClass.MUTUAL_FUND)
        val p1 = Person(id = 30L, name = "Aman", netBalanceMinor = 0L)
        val accMap = listOf(acc1, acc2, card1).associateBy { it.id }
        val fundMap = mapOf(fund1.id to fund1)
        val invMap = mapOf(inv1.id to inv1)
        val pplMap = mapOf(p1.id to p1)

        assertNotNull(
            com.lokesh.tally.util.EntryDraftValidator.validateDraft(
                EntryType.ACCOUNT_TRANSFER, 500_00L, 1L, null, null, null, null, "", null,
                accMap, fundMap, invMap, pplMap, emptySet(), spec
            )
        )
        assertNotNull(
            com.lokesh.tally.util.EntryDraftValidator.validateDraft(
                EntryType.ACCOUNT_TRANSFER, 500_00L, 1L, 1L, null, null, null, "", null,
                accMap, fundMap, invMap, pplMap, emptySet(), spec
            )
        )
        assertNotNull(
            com.lokesh.tally.util.EntryDraftValidator.validateDraft(
                EntryType.CARD_BILL_PAYMENT, 500_00L, 1L, 2L, null, null, null, "", null,
                accMap, fundMap, invMap, pplMap, emptySet(), spec
            )
        )
        assertNull(
            com.lokesh.tally.util.EntryDraftValidator.validateDraft(
                EntryType.CARD_BILL_PAYMENT, 500_00L, 1L, 3L, null, null, null, "", null,
                accMap, fundMap, invMap, pplMap, emptySet(), spec
            )
        )
        assertNotNull(
            com.lokesh.tally.util.EntryDraftValidator.validateDraft(
                EntryType.INVEST_BUY, 500_00L, 1L, null, null, null, null, "", null,
                accMap, fundMap, invMap, pplMap, emptySet(), spec
            )
        )
        assertNotNull(
            com.lokesh.tally.util.EntryDraftValidator.validateDraft(
                EntryType.FUND_RELEASE, 1_500_00L, null, null, 10L, null, null, "", null,
                accMap, fundMap, invMap, pplMap, emptySet(), spec
            )
        )
        assertNull(
            com.lokesh.tally.util.EntryDraftValidator.validateDraft(
                EntryType.FUND_RELEASE, 1_500_00L, null, null, 10L, null, null, "", null,
                accMap, fundMap, invMap, pplMap, emptySet(), spec,
                existingEntry = LedgerEntry(
                    id = 99L, type = EntryType.FUND_RELEASE, amountMinor = 600_00L,
                    baseAmountMinor = 600_00L, title = "Release", epochDay = today, virtualFundId = 10L
                )
            )
        )
        assertNotNull(
            com.lokesh.tally.util.EntryDraftValidator.validateDraft(
                EntryType.IOU_LEND, 500_00L, 1L, null, null, null, null, "", null,
                accMap, fundMap, invMap, pplMap, emptySet(), spec
            )
        )
        assertNull(
            com.lokesh.tally.util.EntryDraftValidator.validateDraft(
                EntryType.IOU_LEND, 500_00L, 1L, null, null, null, null, "Riya", null,
                accMap, fundMap, invMap, pplMap, emptySet(), spec
            )
        )

        // Structural guard on committed entry
        assertFalse(
            com.lokesh.tally.util.EntryDraftValidator.isCommittedEntryStructurallyValid(
                LedgerEntry(type = EntryType.ACCOUNT_TRANSFER, amountMinor = 100_00L, baseAmountMinor = 100_00L, title = "Bad", epochDay = today, accountId = 1L, targetAccountId = null)
            )
        )
        assertTrue(
            com.lokesh.tally.util.EntryDraftValidator.isCommittedEntryStructurallyValid(
                LedgerEntry(type = EntryType.INVEST_BUY, amountMinor = 100_00L, baseAmountMinor = 100_00L, title = "SIP", epochDay = today, accountId = 1L, investmentId = 20L)
            )
        )

        // Chronological batch validation: Borrow 1000 -> Repay 600 (OK) -> Repay 500 (REJECT: only 400 remaining!)
        val borrowItem = PendingSmsItem(
            id = 1L, externalKey = "b1", sender = "HDFC", rawBody = "", smsTimestampMillis = 1000L,
            epochDay = today, detectedType = EntryType.IOU_BORROW, amountMinor = 1_000_00L,
            matchedAccountId = 1L, suggestedPersonId = 30L, suggestedTitle = "Borrow",
        )
        val repay1 = borrowItem.copy(id = 2L, externalKey = "r1", smsTimestampMillis = 2000L, detectedType = EntryType.IOU_SETTLE_OUT, amountMinor = 600_00L)
        val repay2 = borrowItem.copy(id = 3L, externalKey = "r2", smsTimestampMillis = 3000L, detectedType = EntryType.IOU_SETTLE_OUT, amountMinor = 500_00L)
        val validSms = com.lokesh.tally.util.EntryDraftValidator.filterValidPendingSmsBatch(
            listOf(repay2, borrowItem, repay1), pplMap, spec
        )
        assertEquals(listOf(1L, 2L), validSms.map { it.id })

        // Same check on statement rows
        val stmtRows = listOf(
            PreparedStatementRow(
                rowIndex = 0,
                rawRow = RawStatementRow(0, today, null, "b", "", 1_000_00L, isCredit = true),
                selected = true,
                detectedType = EntryType.IOU_BORROW,
                suggestedTitle = "Borrow",
                cleanCounterparty = "",
                referenceId = "",
                accountId = 1L,
                suggestedPersonId = 30L,
            ),
            PreparedStatementRow(
                rowIndex = 1,
                rawRow = RawStatementRow(1, today, null, "r1", "", 600_00L, isCredit = false),
                selected = true,
                detectedType = EntryType.IOU_SETTLE_OUT,
                suggestedTitle = "Repay 1",
                cleanCounterparty = "",
                referenceId = "",
                accountId = 1L,
                suggestedPersonId = 30L,
            ),
            PreparedStatementRow(
                rowIndex = 2,
                rawRow = RawStatementRow(2, today, null, "r2", "", 500_00L, isCredit = false),
                selected = true,
                detectedType = EntryType.IOU_SETTLE_OUT,
                suggestedTitle = "Repay 2",
                cleanCounterparty = "",
                referenceId = "",
                accountId = 1L,
                suggestedPersonId = 30L,
            ),
        )
        val validStmt = com.lokesh.tally.util.EntryDraftValidator.filterValidStatementRowBatch(stmtRows, pplMap, spec)
        assertEquals(listOf(0, 1), validStmt.map { it.rawRow.rowIndex })

        // 6. saveEmiLoan pre-reconcile paidMonths (Trap #2):
        //    id == 0L keeps initialPaidMonths (delta == 0 -> nextDue unchanged);
        //    id != 0L keeps DB prev.paidMonths (delta == +2 -> nextDue shifts +2 months).
        val newLoan = EmiLoan(id = 0L, title = "Phone", principalMinor = 60_000_00L, remainingPrincipalMinor = 40_000_00L, monthlyInstallmentMinor = 5_000_00L, totalMonths = 12, initialPaidMonths = 4, paidMonths = 0, nextDueEpochDay = today + 15L)
        assertEquals(4, TallyRepository.resolvePreReconcileLoanPaidMonths(newLoan, existingInDb = null))
        val prevLoan = newLoan.copy(id = 7L, initialPaidMonths = 2, paidMonths = 2)
        val editedLoan = prevLoan.copy(initialPaidMonths = 4)
        assertEquals(2, TallyRepository.resolvePreReconcileLoanPaidMonths(editedLoan, existingInDb = prevLoan))

        // 7. EXIF orientation transform mapping (framework android.media.ExifInterface constants)
        assertEquals(90f to false, com.lokesh.tally.util.ReceiptStorage.exifOrientationTransform(android.media.ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(180f to false, com.lokesh.tally.util.ReceiptStorage.exifOrientationTransform(android.media.ExifInterface.ORIENTATION_ROTATE_180))
        assertEquals(270f to false, com.lokesh.tally.util.ReceiptStorage.exifOrientationTransform(android.media.ExifInterface.ORIENTATION_ROTATE_270))
        assertEquals(0f to true, com.lokesh.tally.util.ReceiptStorage.exifOrientationTransform(android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL))
        assertEquals(180f to true, com.lokesh.tally.util.ReceiptStorage.exifOrientationTransform(android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL))
        assertEquals(90f to true, com.lokesh.tally.util.ReceiptStorage.exifOrientationTransform(android.media.ExifInterface.ORIENTATION_TRANSPOSE))
        assertEquals(270f to true, com.lokesh.tally.util.ReceiptStorage.exifOrientationTransform(android.media.ExifInterface.ORIENTATION_TRANSVERSE))
        assertEquals(0f to false, com.lokesh.tally.util.ReceiptStorage.exifOrientationTransform(android.media.ExifInterface.ORIENTATION_NORMAL))
    }

    @Test
    fun phase2_regexIndexDedupAndExactMoneyOptimizations_allPass() {
        val spec = CurrencySpec.INR
        val today = LocalDate.of(2026, 12, 31).toEpochDay()
        val ts = 1_798_700_000_000L

        // 1. CounterpartyMemoryIndex parity across all 5 lookup helpers (incl. newest archived INVEST_BUY fallback & refund VPA tie-breaking)
        val cats = listOf(
            Category(id = 1L, name = "Food & Dining"),
            Category(id = 2L, name = "Groceries"),
            Category(id = 3L, name = "Shopping"),
        )
        val streams = listOf(
            IncomeStream(id = 10L, name = "Primary Salary"),
            IncomeStream(id = 11L, name = "Freelance & Side"),
        )
        val pastEntriesNewestFirst = listOf(
            // Newest: archived investment buy on *qr9x@ptys (should be skipped in recallHistoricalDebit)
            LedgerEntry(
                id = 105L, type = EntryType.INVEST_BUY, amountMinor = 1_000_00L, baseAmountMinor = 1_000_00L,
                title = "Old SIP", epochDay = today - 1, accountId = 1L, investmentId = 999L,
                rawSms = "Sender: VM-HDFCBK-S\nSent Rs.1000.00 from HDFC Bank A/c *5500 to *qr9x@ptys on 30/12/26. Ref 636500000001",
            ),
            // Older: active EXPENSE on *qr9x@ptys -> Groceries
            LedgerEntry(
                id = 104L, type = EntryType.EXPENSE, amountMinor = 250_00L, baseAmountMinor = 250_00L,
                title = "Corner Kirana", epochDay = today - 2, accountId = 1L, categoryId = 2L,
                rawSms = "Sender: VM-HDFCBK-S\nSent Rs.250.00 from HDFC Bank A/c *5500 to *qr9x@ptys on 29/12/26. Ref 636500000002",
            ),
            // Refund from amazonrefund@ybl -> Shopping (newer than debit below, verifies orderIdx tie-breaking)
            LedgerEntry(
                id = 103L, type = EntryType.INCOME, amountMinor = 300_00L, baseAmountMinor = 300_00L,
                title = "Refund · Amazon", epochDay = today - 3, accountId = 1L, categoryId = 3L, incomeStreamId = null,
                rawSms = "Sender: AX-HDFCBK-S\nRs.300.00 credited to A/c *5500 from amazonrefund@ybl on 28/12/26. Ref 636500000003",
            ),
            // Non-refund income from acme.payroll@icici -> Primary Salary
            LedgerEntry(
                id = 102L, type = EntryType.INCOME, amountMinor = 50_000_00L, baseAmountMinor = 50_000_00L,
                title = "Acme Monthly Pay", epochDay = today - 4, accountId = 1L, incomeStreamId = 10L,
                rawSms = "Sender: AX-HDFCBK-S\nRs.50000.00 credited to A/c *5500 from acme.payroll@icici on 27/12/26. Ref 636500000004",
            ),
            // Expense with merchantOrPerson tag (no rawSms) -> Food
            LedgerEntry(
                id = 101L, type = EntryType.EXPENSE, amountMinor = 420_00L, baseAmountMinor = 420_00L,
                title = "Bistro Lunch", merchantOrPerson = "ChaiPoint", epochDay = today - 5, accountId = 1L, categoryId = 1L,
            ),
        )
        val memIdx = IndianSmsEngine.buildCounterpartyMemoryIndex(pastEntriesNewestFirst)

        val incomingDebit = IndianSmsEngine.parse(
            "VM-HDFCBK-S",
            "Sent Rs.180.00 from HDFC Bank A/c *5500 to *qr9x@ptys on 31/12/26. Ref 636599999991",
            ts,
        )!!
        assertEquals(
            IndianSmsEngine.recallHistoricalDebit(incomingDebit, pastEntriesNewestFirst, cats, setOf(1L), emptySet()),
            IndianSmsEngine.recallHistoricalDebit(incomingDebit, pastEntriesNewestFirst, cats, setOf(1L), emptySet(), memoryIndex = memIdx),
        )
        assertEquals(
            IndianSmsEngine.suggestCategoryId(incomingDebit.merchant, incomingDebit.suggestedTitle, incomingDebit.rawBody, cats, pastEntriesNewestFirst),
            IndianSmsEngine.suggestCategoryId(incomingDebit.merchant, incomingDebit.suggestedTitle, incomingDebit.rawBody, cats, pastEntriesNewestFirst, memoryIndex = memIdx),
        )

        val incomingRefund = IndianSmsEngine.parse(
            "AX-HDFCBK-S",
            "Rs.150.00 credited to A/c *5500 from amazonrefund@ybl on 31/12/26. Ref 636599999992",
            ts,
        )!!
        assertEquals(
            IndianSmsEngine.suggestRefundCategoryId(incomingRefund.merchant, incomingRefund.suggestedTitle, incomingRefund.rawBody, cats, pastEntriesNewestFirst),
            IndianSmsEngine.suggestRefundCategoryId(incomingRefund.merchant, incomingRefund.suggestedTitle, incomingRefund.rawBody, cats, pastEntriesNewestFirst, memoryIndex = memIdx),
        )

        val incomingIncome = IndianSmsEngine.parse(
            "AX-HDFCBK-S",
            "Rs.50000.00 credited to A/c *5500 from acme.payroll@icici on 31/12/26. Ref 636599999993",
            ts,
        )!!
        assertEquals(
            IndianSmsEngine.suggestHistoricalIncomeTitle(incomingIncome, pastEntriesNewestFirst),
            IndianSmsEngine.suggestHistoricalIncomeTitle(incomingIncome, pastEntriesNewestFirst, memoryIndex = memIdx),
        )
        assertEquals(
            IndianSmsEngine.suggestIncomeStreamId(incomingIncome.suggestedTitle, incomingIncome.rawBody, streams, false, pastEntriesNewestFirst),
            IndianSmsEngine.suggestIncomeStreamId(incomingIncome.suggestedTitle, incomingIncome.rawBody, streams, false, pastEntriesNewestFirst, memoryIndex = memIdx),
        )

        // 2. Priority SMS duplicate warning: RRN-less item #1 must NOT steal confirmed entry from exact-RRN item #2
        val confirmedEntry = LedgerEntry(
            id = 50L, type = EntryType.EXPENSE, amountMinor = 500_00L, baseAmountMinor = 500_00L,
            title = "Swiggy Order", epochDay = today, accountId = 1L, referenceId = "699887766554",
        )
        val pendingNoRef = PendingSmsItem(
            id = 1L, externalKey = "k1", sender = "HDFC", rawBody = "", smsTimestampMillis = ts,
            epochDay = today, detectedType = EntryType.EXPENSE, amountMinor = 500_00L,
            matchedAccountId = 1L, suggestedTitle = "Cash/Other", referenceId = "",
        )
        val pendingExactRef = pendingNoRef.copy(id = 2L, externalKey = "k2", referenceId = "UPI699887766554")
        val dupMap = TallyRepository.computePendingSmsDuplicateWarnings(listOf(pendingNoRef, pendingExactRef), listOf(confirmedEntry))
        assertNull("RRN-less item should NOT steal exact-RRN confirmed entry", dupMap[1L])
        assertEquals("Swiggy Order", dupMap[2L])

        // 3. MoneyFormat exact Long precision + groupDigits CharArray + live ExpressionParser preserved
        assertEquals("1,23,45,678", MoneyFormat.groupDigits(12_345_678L, GroupingStyle.INDIAN))
        assertEquals("12,345,678", MoneyFormat.groupDigits(12_345_678L, GroupingStyle.INTERNATIONAL))
        assertEquals(99_999_999_999_99L, MoneyFormat.parseInputToMinor("99,999,999,999.99", spec))
        assertEquals(50L, MoneyFormat.parseInputToMinor(".50", spec))
        assertEquals(500_00L, MoneyFormat.parseInputToMinor("500.", spec))
        assertEquals(12_35L, MoneyFormat.parseInputToMinor("12.345", spec))
        assertEquals(1250L, MoneyFormat.parseInputToMinor("1,250", CurrencySpec.byCode("JPY")))
        assertNull(MoneyFormat.parseInputToMinor("9999999999999999", spec))
        assertNull(MoneyFormat.parseInputToMinor(".", spec))
        assertEquals(500_00L, MoneyFormat.evaluateExpressionToMinor("500 / -", spec))
        assertEquals(150_00L, MoneyFormat.evaluateExpressionToMinor("100 + (50", spec))

        // 4. IndianSmsEngine delimiter-dispatched date parsing across all 13 formats + 16-digit bare number guard
        val expectedDay = LocalDate.of(2026, 12, 15).toEpochDay()
        val refTs = java.time.LocalDate.of(2026, 12, 16)
            .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val dateSamples = listOf(
            "2026-12-15", "15-12-26", "15-12-2026", "15/12/26", "15/12/2026",
            "15-Dec-26", "15-Dec-2026", "15/Dec/26", "15/Dec/2026",
            "15 Dec 26", "15 Dec 2026", "15Dec26", "15Dec2026",
        )
        for (ds in dateSamples) {
            val sms = IndianSmsEngine.parse(
                "AX-HDFCBK-S",
                "Rs.250.00 debited from A/c *5500 on $ds to Swiggy. Ref 635012345678",
                refTs,
            )
            assertNotNull("Failed to parse SMS with date $ds", sms)
            assertEquals("Wrong epochDay for date $ds", expectedDay, sms!!.epochDay)
        }
        assertNull(
            IndianSmsEngine.parse(
                "AX-HDFCBK-S",
                "Card A/c *5500 debited by 12345678901234567 on 15/12/26",
                refTs,
            )
        )

        // 5. HourlyWorth integer-division tenths formatting
        assertEquals("0 hrs", HourlyWorth.formatSpendInHours(0L, 500_00L))
        assertEquals("<0.1 hrs", HourlyWorth.formatSpendInHours(10_00L, 500_00L))
        assertEquals("1 hr", HourlyWorth.formatSpendInHours(500_00L, 500_00L))
        assertEquals("2 hrs", HourlyWorth.formatSpendInHours(1_000_00L, 500_00L))
        assertEquals("1.4 hrs", HourlyWorth.formatSpendInHours(700_00L, 500_00L))
    }

    @Test
    fun phase3_sqliteProjectionBatchAndReminderReliability_allPass() {
        val zone = java.time.ZoneId.of("Asia/Kolkata")
        val today = LocalDate.of(2026, 12, 20).toEpochDay()
        val at0830 = java.time.LocalDateTime.of(2026, 12, 20, 8, 30).atZone(zone).toInstant().toEpochMilli()
        val at0930 = java.time.LocalDateTime.of(2026, 12, 20, 9, 30).atZone(zone).toInstant().toEpochMilli()
        val at1005 = java.time.LocalDateTime.of(2026, 12, 20, 10, 5).atZone(zone).toInstant().toEpochMilli()
        val at1100 = java.time.LocalDateTime.of(2026, 12, 20, 11, 0).atZone(zone).toInstant().toEpochMilli()

        // 1. Credit card due alert scheduling (never silently drop post-10:00 AM unpaid alerts)
        assertNull(
            com.lokesh.tally.reminder.TallyReminders.computeCardAlertEpochDay(
                nextDueEpochDay = today + 1L,
                owedMinor = 0L,
                todayEpochDay = today,
                nowMillis = at0930,
                zoneId = zone,
            )
        )
        assertEquals(
            today + 3L,
            com.lokesh.tally.reminder.TallyReminders.computeCardAlertEpochDay(
                nextDueEpochDay = today + 5L,
                owedMinor = 15_000_00L,
                todayEpochDay = today,
                nowMillis = at1005,
                zoneId = zone,
            )
        )
        assertEquals(
            today,
            com.lokesh.tally.reminder.TallyReminders.computeCardAlertEpochDay(
                nextDueEpochDay = today + 1L,
                owedMinor = 15_000_00L,
                todayEpochDay = today,
                nowMillis = at0930,
                zoneId = zone,
            )
        )
        assertEquals(
            today + 1L,
            com.lokesh.tally.reminder.TallyReminders.computeCardAlertEpochDay(
                nextDueEpochDay = today + 1L,
                owedMinor = 15_000_00L,
                todayEpochDay = today,
                nowMillis = at1005,
                zoneId = zone,
            )
        )
        assertEquals(
            today + 1L,
            com.lokesh.tally.reminder.TallyReminders.computeCardAlertEpochDay(
                nextDueEpochDay = today - 3L,
                owedMinor = 15_000_00L,
                todayEpochDay = today,
                nowMillis = at1005,
                zoneId = zone,
            )
        )

        // 2. Recurring rule alarm follow-up within the 2-day unpaid window (no silent death)
        assertEquals(
            today + 4L,
            com.lokesh.tally.reminder.TallyReminders.computeRuleAlarmEpochDay(
                ruleNextEpochDay = today + 4L,
                minutesFromMidnight = 540,
                todayEpochDay = today,
                nowMillis = at1100,
                zoneId = zone,
            )
        )
        assertEquals(
            today,
            com.lokesh.tally.reminder.TallyReminders.computeRuleAlarmEpochDay(
                ruleNextEpochDay = today,
                minutesFromMidnight = 540,
                todayEpochDay = today,
                nowMillis = at0830,
                zoneId = zone,
            )
        )
        assertEquals(
            today + 1L,
            com.lokesh.tally.reminder.TallyReminders.computeRuleAlarmEpochDay(
                ruleNextEpochDay = today,
                minutesFromMidnight = 540,
                todayEpochDay = today,
                nowMillis = at1100,
                zoneId = zone,
            )
        )
        assertEquals(
            today,
            com.lokesh.tally.reminder.TallyReminders.computeRuleAlarmEpochDay(
                ruleNextEpochDay = today - 1L,
                minutesFromMidnight = 540,
                todayEpochDay = today,
                nowMillis = at0830,
                zoneId = zone,
            )
        )
        assertEquals(
            today + 1L,
            com.lokesh.tally.reminder.TallyReminders.computeRuleAlarmEpochDay(
                ruleNextEpochDay = today - 1L,
                minutesFromMidnight = 540,
                todayEpochDay = today,
                nowMillis = at1100,
                zoneId = zone,
            )
        )
        assertNull(
            com.lokesh.tally.reminder.TallyReminders.computeRuleAlarmEpochDay(
                ruleNextEpochDay = today - 3L,
                minutesFromMidnight = 540,
                todayEpochDay = today,
                nowMillis = at1100,
                zoneId = zone,
            )
        )

        // 3. SmsBroadcastReceiver pre-filter gate skips personal, promo, and merchant senders
        assertFalse(IndianFinancialSenders.analyze("+919876543210").allowed)
        assertFalse(IndianFinancialSenders.analyze("VM-HDFCBK-P").allowed)
        assertFalse(IndianFinancialSenders.analyze("VM-SWIGGY-S").allowed)
        assertTrue(IndianFinancialSenders.analyze("VM-HDFCBK-T").allowed)
        assertTrue(IndianFinancialSenders.analyze("AD-SBIBNK-S").allowed)

        // 4. EntryBalanceProjection carries all 10 deterministic replay columns
        val proj = EntryBalanceProjection(
            id = 1L, type = EntryType.EXPENSE, baseAmountMinor = 250_00L,
            accountId = 10L, targetAccountId = null, virtualFundId = 20L,
            investmentId = null, personId = 30L, splitRecoverableMinor = 100_00L, emiLoanId = null,
        )
        assertEquals(250_00L, proj.baseAmountMinor)
        assertEquals(100_00L, proj.splitRecoverableMinor)
    }

    @Test
    fun phase4_streamingBackupAdjustedDaysAndMiniJsonHardening_allPass() {
        // 1. PushbackInputStream ZIP vs JSON detection preserves all bytes cleanly
        val zipBytes = java.io.ByteArrayOutputStream().apply {
            java.util.zip.ZipOutputStream(this).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("tally_backup.json"))
                zos.write("""{"schemaVersion":2}""".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }.toByteArray()
        val (isZipTrue, zipPb) = TallyRepository.peekIsZipArchive(zipBytes.inputStream())
        assertTrue(isZipTrue)
        java.util.zip.ZipInputStream(zipPb).use { zis ->
            val entry = zis.nextEntry
            assertNotNull(entry)
            assertEquals("tally_backup.json", entry!!.name)
            assertEquals("""{"schemaVersion":2}""", TallyRepository.readLimitedUtf8(zis, 1024))
        }

        val jsonText = """{"schemaVersion":2,"app":"Tally"}"""
        val (isZipFalse, jsonPb) = TallyRepository.peekIsZipArchive(jsonText.toByteArray(Charsets.UTF_8).inputStream())
        assertFalse(isZipFalse)
        assertEquals(jsonText, TallyRepository.readLimitedUtf8(jsonPb, 1024))

        val (emptyIsZip, emptyPb) = TallyRepository.peekIsZipArchive(ByteArray(0).inputStream())
        assertFalse(emptyIsZip)
        assertEquals("", TallyRepository.readLimitedUtf8(emptyPb, 1024))

        val (shortPkIsZip, shortPkPb) = TallyRepository.peekIsZipArchive("PK".toByteArray(Charsets.UTF_8).inputStream())
        assertFalse(shortPkIsZip)
        assertEquals("PK", TallyRepository.readLimitedUtf8(shortPkPb, 1024))

        // 2. Zip-slip filename sanitization
        assertEquals("abc.webp", TallyRepository.sanitizeZipReceiptFileName("receipts/abc.webp"))
        assertEquals("evil.webp", TallyRepository.sanitizeZipReceiptFileName("../../evil.webp"))
        assertNull(TallyRepository.sanitizeZipReceiptFileName(""))
        assertNull(TallyRepository.sanitizeZipReceiptFileName("."))
        assertNull(TallyRepository.sanitizeZipReceiptFileName(".."))

        // 3. accountBalanceAdjustedDays round-trip serialization + validAccountIds filtering
        val rawAdjusted = SettingsStore.formatAccountBalanceAdjustedDays(
            mapOf(1L to 20100L, 2L to 20105L, 99L to 20110L)
        )
        assertEquals(
            mapOf(1L to 20100L, 2L to 20105L),
            TallyRepository.filterRestoredAccountBalanceAdjustedDays(rawAdjusted, setOf(1L, 2L)),
        )
        assertEquals(
            emptyMap<Long, Long>(),
            TallyRepository.filterRestoredAccountBalanceAdjustedDays(rawAdjusted, emptySet()),
        )

        // 4. MiniJsonParser hardening: rejects trailing garbage, malformed numbers, bad unicode escapes
        val badInputs = listOf(
            """{"a":1} trailing""",
            "-",
            "1.",
            "1e+",
            "12abc",
            """{"s":"\uZZZZ"}""",
        )
        for (bad in badInputs) {
            assertTrue(
                "Expected MiniJsonParser to reject: $bad",
                runCatching { com.lokesh.tally.util.StatementDraftStorage.parseRawJsonForTest(bad) }.isFailure,
            )
            assertNull(com.lokesh.tally.util.StatementDraftStorage.parseDraftFromJson(bad))
        }
        @Suppress("UNCHECKED_CAST")
        val validObj = com.lokesh.tally.util.StatementDraftStorage.parseRawJsonForTest(
            """  {"neg":-42,"f":3.5,"e":1e2}  """
        ) as Map<String, Any?>
        assertEquals(-42L, validObj["neg"])
        assertEquals(3.5, validObj["f"])
        assertEquals(100.0, validObj["e"])
    }

    @Test
    fun phase5_statementEditMergePinSaltMigrationAndAiPrompts_allPass() {
        val today = LocalDate.of(2026, 12, 20).toEpochDay()

        // 1. StatementImportUiState row-edit merging across scope/account changes
        val raw0 = RawStatementRow(0, today, null, "UPI-SWIGGY", "111122223333", 500_00L, false)
        val raw1 = RawStatementRow(1, today, null, "TRANSFER TO SELF", "444455556666", 1_000_00L, false)
        val raw2 = RawStatementRow(2, today, null, "UPI-METRO", "777788889999", 200_00L, false)

        val prevRows = listOf(
            PreparedStatementRow(
                rowIndex = 0, rawRow = raw0, selected = false, detectedType = EntryType.EXPENSE,
                suggestedTitle = "Custom Swiggy Lunch", cleanCounterparty = "Swiggy", referenceId = "111122223333",
                accountId = 1L, suggestedCategoryId = 9L,
                splits = listOf(com.lokesh.tally.util.StatementRowSplit(personId = 4L, amountMinor = 250_00L)),
            ),
            PreparedStatementRow(
                rowIndex = 1, rawRow = raw1, selected = true, detectedType = EntryType.ACCOUNT_TRANSFER,
                suggestedTitle = "To New Account", cleanCounterparty = "Self", referenceId = "444455556666",
                accountId = 1L, targetAccountId = 2L,
            ),
            PreparedStatementRow(
                rowIndex = 2, rawRow = raw2, selected = true, detectedType = EntryType.EXPENSE,
                suggestedTitle = "Old Auto Metro", cleanCounterparty = "Metro", referenceId = "777788889999",
                accountId = 1L,
            ),
        )
        val freshRows = listOf(
            PreparedStatementRow(
                rowIndex = 0, rawRow = raw0, selected = true, detectedType = EntryType.EXPENSE,
                suggestedTitle = "Swiggy", cleanCounterparty = "Swiggy", referenceId = "111122223333",
                accountId = 2L,
                duplicateStatus = com.lokesh.tally.util.StatementDuplicateStatus.EXACT_REF_MATCH,
                matchedExistingTitle = "Swiggy Order",
            ),
            PreparedStatementRow(
                rowIndex = 1, rawRow = raw1, selected = true, detectedType = EntryType.EXPENSE,
                suggestedTitle = "Self Transfer", cleanCounterparty = "Self", referenceId = "444455556666",
                accountId = 2L,
            ),
            PreparedStatementRow(
                rowIndex = 2, rawRow = raw2, selected = true, detectedType = EntryType.EXPENSE,
                suggestedTitle = "Fresh Metro", cleanCounterparty = "Metro", referenceId = "777788889999",
                accountId = 2L,
            ),
        )
        val merged = com.lokesh.tally.ui.TallyViewModel.mergeEditedStatementRows(
            previousRows = prevRows,
            editedRowIndices = setOf(0, 1),
            previousStatementAccountId = 1L,
            newlyPreparedRows = freshRows,
            newStatementAccountId = 2L,
        )
        // Edited row 0 keeps user edits while adopting fresh accountId & duplicate status
        assertFalse(merged[0].selected)
        assertEquals("Custom Swiggy Lunch", merged[0].suggestedTitle)
        assertEquals(9L, merged[0].suggestedCategoryId)
        assertEquals(1, merged[0].splits.size)
        assertEquals(2L, merged[0].accountId)
        assertEquals(com.lokesh.tally.util.StatementDuplicateStatus.EXACT_REF_MATCH, merged[0].duplicateStatus)
        assertEquals("Swiggy Order", merged[0].matchedExistingTitle)
        // Edited row 1 drops targetAccountId when it collides with newStatementAccountId
        assertEquals(EntryType.ACCOUNT_TRANSFER, merged[1].detectedType)
        assertNull(merged[1].targetAccountId)
        // Unedited row 2 takes fresh result verbatim
        assertEquals("Fresh Metro", merged[2].suggestedTitle)
        assertEquals(2L, merged[2].accountId)

        // 2. Trap #1: Backward-compatible v1 -> v2 salted PIN verification, migration & cooldown
        val legacyHash = SettingsStore.hashPin("1234")
        assertTrue(SettingsStore.needsPinSaltMigration(""))
        assertTrue(SettingsStore.verifyPin("1234", legacyHash, ""))
        assertFalse(SettingsStore.verifyPin("9999", legacyHash, ""))

        val salt1 = SettingsStore.generatePinSalt()
        val salt2 = SettingsStore.generatePinSalt()
        assertEquals(32, salt1.length)
        assertFalse(SettingsStore.needsPinSaltMigration(salt1))
        val v2Hash1 = SettingsStore.hashPinSaltedV2("1234", salt1)
        val v2Hash2 = SettingsStore.hashPinSaltedV2("1234", salt2)
        assertNotEquals(v2Hash1, v2Hash2)
        assertTrue(SettingsStore.verifyPin("1234", v2Hash1, salt1))
        assertFalse(SettingsStore.verifyPin("0000", v2Hash1, salt1))

        assertEquals(0, SettingsStore.computePinCooldownSeconds(1))
        assertEquals(0, SettingsStore.computePinCooldownSeconds(4))
        assertEquals(30, SettingsStore.computePinCooldownSeconds(5))
        assertEquals(60, SettingsStore.computePinCooldownSeconds(6))
        assertEquals(120, SettingsStore.computePinCooldownSeconds(7))
        assertEquals(300, SettingsStore.computePinCooldownSeconds(8))
        assertEquals(300, SettingsStore.computePinCooldownSeconds(12))

        // 3. Single-pass AiAdvisorPrompts.buildSuite works cleanly with refunds, essential spends & cards
        val bank = Account(id = 1L, name = "HDFC Bank", kind = AccountKind.BANK, cachedBalanceMinor = 50_000_00L)
        val card = Account(id = 2L, name = "HDFC Card", kind = AccountKind.CREDIT_CARD, cachedBalanceMinor = 5_000_00L, creditLimitMinor = 100_000_00L, billingDayOfMonth = 15, dueDayOfMonth = 5)
        val foodCat = Category(id = 1L, name = "Groceries", isEssential = true)
        val salaryStream = IncomeStream(id = 1L, name = "Salary")
        val sampleEntries = listOf(
            LedgerEntry(id = 1L, type = EntryType.INCOME, amountMinor = 80_000_00L, baseAmountMinor = 80_000_00L, title = "Salary", epochDay = today - 5L, accountId = 1L, incomeStreamId = 1L),
            LedgerEntry(id = 2L, type = EntryType.EXPENSE, amountMinor = 3_000_00L, baseAmountMinor = 3_000_00L, title = "Groceries", epochDay = today - 3L, accountId = 1L, categoryId = 1L),
            LedgerEntry(id = 3L, type = EntryType.INCOME, amountMinor = 500_00L, baseAmountMinor = 500_00L, title = "Refund", epochDay = today - 2L, accountId = 1L, categoryId = 1L, incomeStreamId = null),
            LedgerEntry(id = 4L, type = EntryType.EXPENSE, amountMinor = 5_000_00L, baseAmountMinor = 5_000_00L, title = "Flight", epochDay = today - 1L, accountId = 2L, categoryId = 1L),
        )
        val suite = com.lokesh.tally.util.AiAdvisorPrompts.buildSuite(
            window = com.lokesh.tally.util.AiPromptWindow.LAST_30_DAYS,
            maskNames = false,
            todayEpochDay = today,
            settings = AppSettings(),
            accounts = listOf(bank, card),
            categories = listOf(foodCat),
            streams = listOf(salaryStream),
            funds = emptyList(),
            investments = emptyList(),
            emiLoans = emptyList(),
            people = emptyList(),
            entries = sampleEntries,
        )
        assertTrue(suite.hasAnyLedgerData)
        assertEquals(4, suite.windowEntryCount)
        assertEquals(4, suite.cards.size)
        assertTrue(suite.cards.first().prompt.contains("Groceries"))
    }

    @Test
    fun phase6_flatCombineSinglePassMetricsAndTimelineBatch_allPass() {
        val today = LocalDate.of(2026, 12, 20).toEpochDay()
        val nowYm = java.time.YearMonth.of(2026, 12)

        // 1. Flat 3-flow combineEntriesWithChildren preserves order, children & rawSms (Trap #5)
        val e1 = LedgerEntry(
            id = 10L, type = EntryType.EXPENSE, amountMinor = 500_00L, baseAmountMinor = 500_00L,
            title = "Dinner w/ Aman", rawSms = "AX-HDFCBK-S|Rs 500 debited to swiggy@icici",
            epochDay = today, accountId = 1L, categoryId = 1L, timelineId = 1L,
            splitRecoverableMinor = 250_00L, personId = 5L,
        )
        val e2 = LedgerEntry(
            id = 11L, type = EntryType.INCOME, amountMinor = 100_00L, baseAmountMinor = 100_00L,
            title = "Refund", rawSms = "AX-HDFCBK-S|Rs 100 credited refund",
            epochDay = today, accountId = 1L, categoryId = 1L, incomeStreamId = null, timelineId = 1L,
        )
        val e3 = LedgerEntry(
            id = 12L, type = EntryType.EXPENSE, amountMinor = 2_000_00L, baseAmountMinor = 2_000_00L,
            title = "Hotel", epochDay = today - 2L, accountId = 2L, categoryId = 1L, timelineId = 2L,
        )
        val e4 = LedgerEntry(
            id = 13L, type = EntryType.INCOME, amountMinor = 60_000_00L, baseAmountMinor = 60_000_00L,
            title = "Salary", epochDay = today - 5L, accountId = 1L, incomeStreamId = 1L,
        )
        val li1 = EntryLineItem(id = 1L, entryId = 10L, title = "Paneer", amountMinor = 250_00L, sortOrder = 0)
        val sp1 = EntrySplit(id = 1L, entryId = 10L, personId = 5L, amountMinor = 250_00L)

        val combined = TallyRepository.combineEntriesWithChildren(
            entries = listOf(e1, e2, e3, e4),
            lineItems = listOf(li1),
            splits = listOf(sp1),
        )
        assertEquals(listOf(10L, 11L, 12L, 13L), combined.map { it.entry.id })
        assertEquals(e1.rawSms, combined[0].entry.rawSms)
        assertEquals(listOf(li1), combined[0].items)
        assertEquals(listOf(sp1), combined[0].splits)
        assertTrue(combined[2].items.isEmpty())
        assertTrue(combined[2].splits.isEmpty())

        // 2. TimelineCalculator.computeSummariesBatch matches per-trip computeSummary identically
        val bank = Account(id = 1L, name = "Bank", kind = AccountKind.BANK, cachedBalanceMinor = 50_000_00L)
        val card = Account(id = 2L, name = "Card", kind = AccountKind.CREDIT_CARD, cachedBalanceMinor = -500_00L, creditLimitMinor = 50_000_00L, billingDayOfMonth = 15, dueDayOfMonth = 5)
        val cats = listOf(Category(id = 1L, name = "Food", isEssential = true))
        val catsMap = cats.associateBy { it.id }
        val accsMap = listOf(bank, card).associateBy { it.id }
        val trip1 = TimelineEvent(id = 1L, name = "Goa", startEpochDay = today - 1L, endEpochDay = today, isActive = true)
        val trip2 = TimelineEvent(id = 2L, name = "Pune", startEpochDay = today - 3L, endEpochDay = today - 1L, isActive = false)
        val batch = com.lokesh.tally.util.TimelineCalculator.computeSummariesBatch(
            timelines = listOf(trip1, trip2),
            allEntries = combined,
            categoriesById = catsMap,
            accountsById = accsMap,
            todayEpochDay = today,
        )
        assertEquals(
            com.lokesh.tally.util.TimelineCalculator.computeSummary(trip1, combined, catsMap, accsMap, today),
            batch[0],
        )
        assertEquals(
            com.lokesh.tally.util.TimelineCalculator.computeSummary(trip2, combined, catsMap, accsMap, today),
            batch[1],
        )

        // 3. Single-pass TallyViewModel.computeDashboardMetrics accuracy
        val metrics = com.lokesh.tally.ui.TallyViewModel.computeDashboardMetrics(
            settings = AppSettings(useMonthlySpendCap = true, monthlySpendCapMinor = 30_000_00L),
            accounts = listOf(bank, card),
            funds = listOf(VirtualFund(id = 1L, name = "Emergency", fundType = FundType.EMERGENCY, allocatedMinor = 60_000_00L)),
            investments = listOf(Investment(id = 1L, name = "Nifty", investedPrincipalMinor = 40_000_00L)),
            categories = cats,
            people = listOf(Person(id = 5L, name = "Aman", netBalanceMinor = 250_00L)),
            emiLoans = emptyList(),
            entries = combined,
            rules = emptyList(),
            todayEpochDay = today,
            nowYm = nowYm,
        )
        assertEquals(150_00L, metrics.spentTodayMinor) // 250 personal - 100 refund
        assertEquals(2_150_00L, metrics.routineSpentThisMonthMinor) // 250 + 2000 - 100 refund
        assertEquals(60_000_00L, metrics.incomeThisMonthMinor) // refund excluded
        assertEquals(500_00L, metrics.totalCardCreditSurplusMinor)
        assertEquals(90_750_00L, metrics.trueNetWorthMinor) // 50k + 40k + 250 + 500
        assertTrue(metrics.emergencyRunwayMonths > 0f)
        assertEquals(1, metrics.creditCards.size)

        // 4. TitleTagParser.collectKnownPeopleLower fast `w/` skip guard preserves all names
        val known = TitleTagParser.collectKnownPeopleLower(
            entries = combined + EntryWithItems(
                LedgerEntry(id = 14L, type = EntryType.EXPENSE, amountMinor = 100_00L, title = "Tea W/ Priya", epochDay = today)
            ),
            people = listOf(Person(id = 9L, name = "Rahul")),
        )
        assertEquals(setOf("rahul", "aman", "priya"), known)
    }

    @Test
    fun layerBoundary_viewModelRepoIsPrivateAndUiHasNoDirectRepoAccess() {
        val repoField = com.lokesh.tally.ui.TallyViewModel::class.java.getDeclaredField("repo")
        assertTrue(
            "TallyViewModel.repo must be private",
            java.lang.reflect.Modifier.isPrivate(repoField.modifiers),
        )
        val hasPublicGetRepo = com.lokesh.tally.ui.TallyViewModel::class.java.methods.any { it.name == "getRepo" }
        assertFalse("TallyViewModel must not expose a public getRepo() accessor", hasPublicGetRepo)

        val srcRoot = listOf(
            java.io.File("src/main/java/com/lokesh/tally"),
            java.io.File("app/src/main/java/com/lokesh/tally"),
        ).firstOrNull { it.isDirectory }
        assertNotNull("Expected main source root", srcRoot)
        val uiFiles = buildList {
            val mainActivity = java.io.File(srcRoot!!, "MainActivity.kt")
            if (mainActivity.isFile) add(mainActivity)
            java.io.File(srcRoot, "ui/screens").listFiles()?.filter { it.isFile && it.extension == "kt" }?.let(::addAll)
            java.io.File(srcRoot, "ui/components").listFiles()?.filter { it.isFile && it.extension == "kt" }?.let(::addAll)
        }
        assertTrue("Expected UI Kotlin files", uiFiles.isNotEmpty())
        val repoRefPattern = Regex("""\bvm\.repo\b|\b\.repo\b""")
        val offenders = uiFiles.filter { repoRefPattern.containsMatchIn(it.readText()) }.map { it.name }
        assertTrue("UI files must not bypass TallyViewModel via .repo: $offenders", offenders.isEmpty())
    }

    @Test
    fun unifiedTaxonomy_fourTopLevelGroupsAndLabelsMatchContract() {
        val groups = com.lokesh.tally.ui.components.TaxonomyGroup.entries
        assertEquals(4, groups.size)
        assertEquals(
            listOf("💸 Expense", "💰 Income", "⇄ Transfer", "📈 Invest"),
            groups.map { it.label },
        )
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.EXPENSE, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.EXPENSE))
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.EXPENSE, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.LOAN_EMI_PAYMENT))
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.INCOME, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.INCOME))
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.TRANSFER, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.ACCOUNT_TRANSFER))
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.TRANSFER, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.CARD_BILL_PAYMENT))
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.TRANSFER, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.IOU_LEND))
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.TRANSFER, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.IOU_BORROW))
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.TRANSFER, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.IOU_SETTLE_IN))
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.TRANSFER, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.IOU_SETTLE_OUT))
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.INVEST, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.INVEST_BUY))
        assertEquals(com.lokesh.tally.ui.components.TaxonomyGroup.INVEST, com.lokesh.tally.ui.components.TaxonomyGroup.fromEntryType(EntryType.INVEST_SELL))
    }
}
