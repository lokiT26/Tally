package com.lokesh.tally.ui.screens

import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.DashboardMetrics
import com.lokesh.tally.ui.SessionTabState
import com.lokesh.tally.ui.components.ConfirmDeleteButton
import com.lokesh.tally.ui.components.MoneyText
import com.lokesh.tally.ui.components.fmtMoney
import com.lokesh.tally.ui.components.tallyMainTabPadding
import com.lokesh.tally.ui.theme.Palette
import com.lokesh.tally.ui.theme.TallyColors
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.Dates
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun InsightsScreen(
    sessionUi: SessionTabState,
    metrics: DashboardMetrics,
    entries: List<EntryWithItems>,
    accounts: List<Account> = emptyList(),
    categories: List<Category>,
    streams: List<IncomeStream>,
    funds: List<VirtualFund>,
    onSaveStream: (IncomeStream) -> Unit,
    onArchiveStream: (IncomeStream) -> Unit,
) {
    val t = tally
    val selectedMonth = sessionUi.insightsSelectedMonth
    var editingStream by remember { mutableStateOf<IncomeStream?>(null) }
    var creatingNewStream by remember { mutableStateOf(false) }
    var inspectedCashflowMonth by remember(selectedMonth) { mutableStateOf<YearMonth?>(null) }
    var showSavingsBreakdown by remember { mutableStateOf(false) }
    var selectedHeatmapDay by remember { mutableStateOf<Pair<LocalDate, Long>?>(null) }

    val listState = rememberLazyListState()
    var lastHandledScrollTrigger by remember { mutableIntStateOf(sessionUi.insightsScrollTopTrigger) }
    LaunchedEffect(sessionUi.insightsScrollTopTrigger) {
        if (sessionUi.insightsScrollTopTrigger != lastHandledScrollTrigger) {
            lastHandledScrollTrigger = sessionUi.insightsScrollTopTrigger
            listState.animateScrollToItem(0)
        }
    }
    LaunchedEffect(selectedHeatmapDay) {
        if (selectedHeatmapDay != null) {
            withFrameNanos { }
            withFrameNanos { }
            val layout = listState.layoutInfo
            val heatmapItem = layout.visibleItemsInfo.firstOrNull { it.key == "heatmap_card" }
            if (heatmapItem != null) {
                val clearBottom = layout.viewportEndOffset - layout.afterContentPadding
                val itemBottom = heatmapItem.offset + heatmapItem.size
                val overflowPx = itemBottom - clearBottom
                if (overflowPx > 0) {
                    listState.animateScrollBy(
                        value = overflowPx.toFloat(),
                        animationSpec = spring(dampingRatio = 0.86f, stiffness = 380f),
                    )
                }
            }
        }
    }

    val rawEntries = remember(entries) { entries.map { it.entry } }
    val accountsById = remember(accounts) { accounts.associateBy { it.id } }
    val monthStart = selectedMonth.atDay(1).toEpochDay()
    val monthEnd = selectedMonth.atEndOfMonth().toEpochDay()

    val monthEntries = remember(rawEntries, monthStart, monthEnd) {
        rawEntries.filter { it.epochDay in monthStart..monthEnd }
    }

    val monthIncome = remember(monthEntries, accountsById) {
        monthEntries
            .filter {
                it.type == EntryType.INCOME &&
                    !com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(it, accountsById)
            }
            .sumOf { it.baseAmountMinor }
    }
    val monthRoutineExpense = remember(monthEntries, accountsById) {
        val gross = monthEntries.filter { it.type == EntryType.EXPENSE && it.virtualFundId == null }.sumOf { it.personalExpenseMinor }
        val refunds = monthEntries.filter {
            com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(it, accountsById) && it.virtualFundId == null
        }.sumOf { it.baseAmountMinor }
        (gross - refunds).coerceAtLeast(0L)
    }
    val monthGoalFundedExpense = remember(monthEntries, accountsById) {
        val gross = monthEntries.filter { it.type == EntryType.EXPENSE && it.virtualFundId != null }.sumOf { it.personalExpenseMinor }
        val refunds = monthEntries.filter {
            com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(it, accountsById) && it.virtualFundId != null
        }.sumOf { it.baseAmountMinor }
        (gross - refunds).coerceAtLeast(0L)
    }
    val monthLoanEmi = remember(monthEntries) {
        monthEntries.filter { it.type == EntryType.LOAN_EMI_PAYMENT }.sumOf { it.baseAmountMinor }
    }
    val monthRoutineOutflow = monthRoutineExpense + monthLoanEmi
    val monthInvested = remember(monthEntries) {
        val buy = monthEntries.filter { it.type == EntryType.INVEST_BUY }.sumOf { it.baseAmountMinor }
        val sell = monthEntries.filter { it.type == EntryType.INVEST_SELL }.sumOf { it.baseAmountMinor }
        (buy - sell).coerceAtLeast(0L)
    }

    val savingsAndInvestRate = remember(monthIncome, monthRoutineOutflow) {
        if (monthIncome <= 0L) 0 else (((monthIncome - monthRoutineOutflow).coerceAtLeast(0L).toFloat() / monthIncome.toFloat()) * 100f).roundToInt()
    }

    val worthItPct: Int? = remember(monthEntries) {
        val tagged = monthEntries.filter { it.type == EntryType.EXPENSE && it.worthItTag != WorthItTag.NEUTRAL }
        if (tagged.isEmpty()) {
            null
        } else {
            val worthMinor = tagged.filter { it.worthItTag == WorthItTag.WORTH_IT }.sumOf { it.personalExpenseMinor }
            val totalTagged = tagged.sumOf { it.personalExpenseMinor }.coerceAtLeast(1L)
            ((worthMinor.toFloat() / totalTagged.toFloat()) * 100f).roundToInt()
        }
    }

    val streamTotals = remember(monthEntries, streams) {
        streams.map { st ->
            val sum = monthEntries.filter { it.type == EntryType.INCOME && it.incomeStreamId == st.id }.sumOf { it.baseAmountMinor }
            st to sum
        }.sortedByDescending { it.second }
    }
    val visibleStreams = remember(streamTotals) {
        streamTotals.filter { (st, amt) ->
            amt > 0L || TallyRepository.parseSplitBlueprint(st.splitBlueprintJson).isNotEmpty()
        }
    }
    val activeStreamCount = streamTotals.count { it.second > 0L }

    val (monthZeroSpendDays, monthDailyAvgMinor) = remember(selectedMonth, monthEntries, monthRoutineOutflow, accountsById) {
        val today = LocalDate.now()
        val currentYm = YearMonth.from(today)
        val elapsedDays = when {
            selectedMonth.isAfter(currentYm) -> 0
            selectedMonth == currentYm -> today.dayOfMonth
            else -> selectedMonth.lengthOfMonth()
        }
        val netByDay = HashMap<Long, Long>()
        for (e in monthEntries) {
            when {
                e.type == EntryType.EXPENSE -> netByDay[e.epochDay] = (netByDay[e.epochDay] ?: 0L) + e.personalExpenseMinor
                com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById) ->
                    netByDay[e.epochDay] = (netByDay[e.epochDay] ?: 0L) - e.baseAmountMinor
            }
        }
        val spendDays = netByDay.values.count { it > 0L }
        val zeroDays = (elapsedDays - spendDays).coerceAtLeast(0)
        val dailyAvg = if (elapsedDays > 0) monthRoutineOutflow / elapsedDays.toLong() else 0L
        zeroDays to dailyAvg
    }

    // 6-Month Cashflow Bars (Earned Income excluding Refunds/Card Credits, Net Outflow incl. Loan EMIs & minus Refunds, Net Invested)
    val sixMonths = remember(selectedMonth, rawEntries, accountsById) {
        (5 downTo 0).map { offset ->
            val ym = selectedMonth.minusMonths(offset.toLong())
            val s = ym.atDay(1).toEpochDay()
            val e = ym.atEndOfMonth().toEpochDay()
            var inc = 0L
            var exp = 0L
            var invBuy = 0L
            var invSell = 0L
            for (en in rawEntries) {
                if (en.epochDay in s..e) {
                    when (en.type) {
                        EntryType.INCOME -> if (!com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(en, accountsById)) {
                            inc += en.baseAmountMinor
                        } else {
                            exp -= en.baseAmountMinor
                        }
                        EntryType.EXPENSE -> exp += en.personalExpenseMinor
                        EntryType.LOAN_EMI_PAYMENT -> exp += en.baseAmountMinor
                        EntryType.INVEST_BUY -> invBuy += en.baseAmountMinor
                        EntryType.INVEST_SELL -> invSell += en.baseAmountMinor
                    }
                }
            }
            QuadMonth(ym, inc, exp.coerceAtLeast(0L), (invBuy - invSell).coerceAtLeast(0L))
        }
    }

    // Category Breakdown (Essential vs Lifestyle, raw net of Refunds so cross-month refund surpluses show as negative)
    val categoryTotals = remember(monthEntries, categories, accountsById) {
        categories.mapNotNull { cat ->
            val gross = monthEntries.filter { it.type == EntryType.EXPENSE && it.categoryId == cat.id }.sumOf { it.personalExpenseMinor }
            val refunded = monthEntries.filter {
                com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(it, accountsById) && it.categoryId == cat.id
            }.sumOf { it.baseAmountMinor }
            val net = gross - refunded
            if (net != 0L || (cat.monthlyBudgetMinor ?: 0L) > 0L) cat to net else null
        }.sortedWith(
            compareByDescending<Pair<Category, Long>> { it.second >= 0L }
                .thenByDescending { it.second }
        )
    }

    // 18-Week Mindful Spend Heatmap (net of Refunds; 90th-percentile scale scoped to the displayed 18-week window)
    val heatmapWeeks = remember(rawEntries, accountsById) {
        val today = LocalDate.now()
        val endSunday = today.plusDays((DayOfWeek.SUNDAY.value - today.dayOfWeek.value).toLong())
        val startMonday = endSunday.minusWeeks(17).minusDays(6)
        val startEpoch = startMonday.toEpochDay()
        val todayEpoch = today.toEpochDay()
        val spendByDay = HashMap<Long, Long>()
        for (e in rawEntries) {
            if (e.type == EntryType.EXPENSE) {
                spendByDay[e.epochDay] = (spendByDay[e.epochDay] ?: 0L) + e.personalExpenseMinor
            } else if (com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)) {
                spendByDay[e.epochDay] = (spendByDay[e.epochDay] ?: 0L) - e.baseAmountMinor
            }
        }
        val windowNonZero = spendByDay
            .filter { (ep, amt) -> ep in startEpoch..todayEpoch && amt > 0L }
            .values
            .sorted()
        val refDaily = if (windowNonZero.isEmpty()) {
            1L
        } else {
            val p90Idx = ((windowNonZero.size - 1) * 0.90).toInt().coerceIn(0, windowNonZero.lastIndex)
            windowNonZero[p90Idx].coerceAtLeast(1L)
        }
        List(18) { w ->
            List(7) { d ->
                val date = startMonday.plusDays((w * 7 + d).toLong())
                val ep = date.toEpochDay()
                val sp = (spendByDay[ep] ?: 0L).coerceAtLeast(0L)
                Triple(date, sp, (sp.toFloat() / refDaily.toFloat()).coerceIn(0f, 1f))
            }
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
        contentPadding = tallyMainTabPadding(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header + Month Switcher
        item(key = "header") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${Dates.formatMonthYear(selectedMonth)} overview", style = MaterialTheme.typography.bodyMedium, color = t.textMuted)
                    Spacer(Modifier.height(2.dp))
                    Text("Insights", style = MaterialTheme.typography.headlineLarge, color = t.text)
                }
                Row(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(t.card)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { sessionUi.insightsSelectedMonth = selectedMonth.minusMonths(1) }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Rounded.ChevronLeft, "Prev", tint = t.text)
                    }
                    Text(
                        Dates.formatShortMonth(selectedMonth),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selectedMonth == YearMonth.now()) t.text else t.accentStrong,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { sessionUi.insightsSelectedMonth = YearMonth.now() }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    )
                    IconButton(onClick = { sessionUi.insightsSelectedMonth = selectedMonth.plusMonths(1) }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Rounded.ChevronRight, "Next", tint = t.text)
                    }
                }
            }
        }

        // 2x2 Pastel Summary Tiles (Exact Sibling to Tidy & Mockup #4!)
        item(key = "summary_tiles") {
            val (savingsHeadline, savingsSubtitle) = if (monthIncome > 0L) {
                "$savingsAndInvestRate%" to "Income saved & invested"
            } else {
                "—" to "No income this month"
            }
            val hasEmergencyRunway = metrics.emergencyFundMinor > 0L && metrics.rollingMonthlyEssentialMinor > 0L
            val (tile3Emoji, tile3Headline, tile3Subtitle) = if (hasEmergencyRunway) {
                Triple(
                    "🛡️",
                    String.format(Locale.US, "%.1f mo", metrics.emergencyRunwayMonths),
                    "Emergency runway"
                )
            } else {
                Triple(
                    "🌿",
                    "$monthZeroSpendDays",
                    "Zero-spend ${if (monthZeroSpendDays == 1) "day" else "days"}"
                )
            }
            val (tile4Emoji, tile4Headline, tile4Subtitle) = if (worthItPct != null) {
                Triple("✨", "$worthItPct%", "Mindful worth-it spends")
            } else {
                Triple("📅", fmtMoney(monthDailyAvgMinor, compact = true), "Daily avg spend")
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SummaryPastelTile(
                        emoji = "💰",
                        headline = savingsHeadline,
                        subtitle = savingsSubtitle,
                        pastelIndex = 3, // Mint
                        onClick = { showSavingsBreakdown = true },
                        modifier = Modifier.weight(1f)
                    )
                    val streamSubtitle = when (activeStreamCount) {
                        0 -> "Income this month"
                        1 -> "1 Income stream"
                        else -> "$activeStreamCount Income streams"
                    }
                    SummaryPastelTile(
                        emoji = "💼",
                        headline = fmtMoney(monthIncome, compact = true),
                        subtitle = streamSubtitle,
                        pastelIndex = 4, // Sky
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SummaryPastelTile(
                        emoji = tile3Emoji,
                        headline = tile3Headline,
                        subtitle = tile3Subtitle,
                        pastelIndex = 5, // Butter
                        modifier = Modifier.weight(1f)
                    )
                    SummaryPastelTile(
                        emoji = tile4Emoji,
                        headline = tile4Headline,
                        subtitle = tile4Subtitle,
                        pastelIndex = 2, // Peach
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // Multi-Stream Income Card + 1-Tap Split Blueprint & Stream Manager (Shown only when income or split blueprints are used)
        if (visibleStreams.isNotEmpty()) {
            item(key = "income_streams_card") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(26.dp))
                        .background(t.card)
                        .padding(18.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Income Streams", style = MaterialTheme.typography.titleLarge, color = t.text)
                            Text("Tap a stream to edit or set auto-split", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                        }
                        Text(
                            "+ Stream",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = t.accentStrong,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(t.accentSoft)
                                .clickable { creatingNewStream = true }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                    Spacer(Modifier.height(12.dp))

                    val totalStreamSum = visibleStreams.sumOf { it.second }.coerceAtLeast(1L)
                    val barColors = listOf(Palette.income, Palette.invest, Palette.transfer, Palette.warning)
                    if (monthIncome > 0L) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(14.dp)
                                .clip(RoundedCornerShape(50))
                                .background(t.cardAlt)
                        ) {
                            visibleStreams.filter { it.second > 0L }.forEachIndexed { idx, (_, amt) ->
                                val w = (amt.toFloat() / totalStreamSum.toFloat()).coerceAtLeast(0.04f)
                                Box(
                                    Modifier
                                        .weight(w)
                                        .fillMaxHeight()
                                        .background(barColors[idx % barColors.size])
                                )
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        var activeColorIdx = 0
                        visibleStreams.forEach { (st, amt) ->
                            val bpCount = TallyRepository.parseSplitBlueprint(st.splitBlueprintJson).sumOf { it.percent }
                            val dotColor = if (amt > 0L) barColors[(activeColorIdx++) % barColors.size] else t.textFaint.copy(alpha = 0.4f)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(t.cardAlt.copy(alpha = 0.55f))
                                    .clickable { editingStream = st }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                                Spacer(Modifier.width(8.dp))
                                Text("${st.emoji} ${st.name}", style = MaterialTheme.typography.titleSmall, color = t.text, modifier = Modifier.weight(1f))
                                if (bpCount > 0) {
                                    Text(
                                        "${bpCount}% split  ",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = t.accentStrong
                                    )
                                }
                                MoneyText(amt, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), color = t.text)
                            }
                        }
                    }
                }
            }
        }

        // 6-Month Cashflow Grouped Bar Chart (Anchored window — tapping a bar previews without shifting the chart!)
        item(key = "cashflow_card") {
            val maxBar = sixMonths.maxOfOrNull { maxOf(it.inc, it.exp, it.inv) }?.coerceAtLeast(1L) ?: 1L
            val inspectedData = inspectedCashflowMonth?.let { ym -> sixMonths.firstOrNull { it.ym == ym } }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(26.dp))
                    .background(t.card)
                    .padding(18.dp)
            ) {
                Text("Monthly Cashflow", style = MaterialTheme.typography.titleLarge, color = t.text)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    LegendDot("Income", Palette.income)
                    LegendDot("Expense", Palette.expense)
                    LegendDot("Invested", Palette.invest)
                }
                if (inspectedData != null) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("${Dates.formatShortMonth(inspectedData.ym)}:", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold), color = t.text)
                        Text("In ${fmtMoney(inspectedData.inc, compact = true)}", style = MaterialTheme.typography.labelSmall, color = Palette.income)
                        Text("·", style = MaterialTheme.typography.labelSmall, color = t.textFaint)
                        Text("Out ${fmtMoney(inspectedData.exp, compact = true)}", style = MaterialTheme.typography.labelSmall, color = Palette.expense)
                        Text("·", style = MaterialTheme.typography.labelSmall, color = t.textFaint)
                        Text("Inv ${fmtMoney(inspectedData.inv, compact = true)}", style = MaterialTheme.typography.labelSmall, color = Palette.invest)
                    }
                }
                Spacer(Modifier.height(16.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(136.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    sixMonths.forEach { m ->
                        val isHighlighted = (inspectedCashflowMonth ?: selectedMonth) == m.ym
                        Column(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    inspectedCashflowMonth = if (inspectedCashflowMonth == m.ym) null else m.ym
                                }
                                .padding(vertical = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom
                        ) {
                            Row(
                                Modifier.height(110.dp),
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                verticalAlignment = Alignment.Bottom
                            ) {
                                CashBar(m.inc, maxBar, Palette.income)
                                CashBar(m.exp, maxBar, Palette.expense)
                                CashBar(m.inv, maxBar, Palette.invest)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                Dates.formatShortMonth(m.ym),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = if (isHighlighted) FontWeight.Bold else FontWeight.Medium
                                ),
                                color = if (isHighlighted) t.accentStrong else t.textMuted
                            )
                        }
                    }
                }
            }
        }

        // Category Spend & Essentials-vs-Lifestyle Breakdown (including Loan EMIs)
        if (categoryTotals.isNotEmpty() || monthLoanEmi > 0L) {
            item(key = "category_breakdown") {
                val essentialSum = categoryTotals.filter { it.first.isEssential }.sumOf { it.second } + monthLoanEmi
                val lifestyleSum = categoryTotals.filter { !it.first.isEssential }.sumOf { it.second }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(26.dp))
                        .background(t.card)
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Spending by Category", style = MaterialTheme.typography.titleLarge, color = t.text)
                    Text(
                        "Essentials ${fmtMoney(essentialSum, compact = true)} · Lifestyle ${fmtMoney(lifestyleSum, compact = true)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted
                    )
                    if (monthGoalFundedExpense > 0L) {
                        Text(
                            "Includes ${fmtMoney(monthGoalFundedExpense, compact = true)} paid from Goal Funds · excluded from routine savings rate",
                            style = MaterialTheme.typography.labelSmall,
                            color = t.accentStrong
                        )
                    }
                    val maxCat = maxOf(categoryTotals.maxOfOrNull { kotlin.math.abs(it.second) } ?: 1L, monthLoanEmi, 1L)
                    categoryTotals.forEach { (cat, spent) ->
                        val isRefundSurplus = spent < 0L
                        val c = if (isRefundSurplus) Palette.income else Palette.vivid.getOrElse(cat.colorIndex) { t.accentStrong }
                        val ratio = when {
                            spent <= 0L -> 0f
                            (cat.monthlyBudgetMinor ?: 0L) > 0L ->
                                (spent.toFloat() / cat.monthlyBudgetMinor!!.toFloat()).coerceIn(0f, 1f)
                            else ->
                                (spent.toFloat() / maxCat.toFloat()).coerceIn(0.04f, 1f)
                        }
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "${cat.emoji} ${cat.name}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = t.text,
                                    modifier = Modifier.weight(1f),
                                )
                                if (isRefundSurplus) {
                                    Text(
                                        "refund · ",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Palette.income,
                                    )
                                }
                                MoneyText(
                                    spent,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (isRefundSurplus) Palette.income else t.text,
                                )
                                if (!isRefundSurplus && (cat.monthlyBudgetMinor ?: 0L) > 0L) {
                                    Text(" / ${fmtMoney(cat.monthlyBudgetMinor!!, compact = true)}", style = MaterialTheme.typography.bodySmall, color = t.textMuted)
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(t.cardAlt)) {
                                if (ratio > 0f) {
                                    Box(Modifier.fillMaxWidth(ratio).fillMaxHeight().clip(RoundedCornerShape(50)).background(c))
                                }
                            }
                        }
                    }
                    if (monthLoanEmi > 0L) {
                        val emiRatio = (monthLoanEmi.toFloat() / maxCat.toFloat()).coerceIn(0.04f, 1f)
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("🏦 Loan EMIs", style = MaterialTheme.typography.titleSmall, color = t.text, modifier = Modifier.weight(1f))
                                MoneyText(monthLoanEmi, style = MaterialTheme.typography.labelLarge, color = t.text)
                            }
                            Spacer(Modifier.height(4.dp))
                            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(t.cardAlt)) {
                                Box(Modifier.fillMaxWidth(emiRatio).fillMaxHeight().clip(RoundedCornerShape(50)).background(Palette.transfer))
                            }
                        }
                    }
                }
            }
        }

        // 18-Week Mindful Spend Heatmap (Tidy Sibling — Sub-pixel Canvas so all 18 columns align identically!)
        item(key = "heatmap_card") {
            val today = LocalDate.now()
            val latestSelectedDay by rememberUpdatedState(selectedHeatmapDay)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(26.dp))
                    .background(t.card)
                    .padding(18.dp)
            ) {
                val (futureColor, heatmapLevels) = remember(t) { heatmapColors(t) }
                Text("18-Week Mindful Spend Heatmap", style = MaterialTheme.typography.titleLarge, color = t.text)
                Text(
                    if (t.dark) "Brighter squares mark higher-spend days · tap any day"
                    else "Darker squares mark higher-spend days · tap any day",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .size(10.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(heatmapLevels[0])
                    )
                    Spacer(Modifier.width(5.dp))
                    Text("Zero", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                    Spacer(Modifier.width(14.dp))
                    Text("Less", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                    Spacer(Modifier.width(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                        for (lvl in 1..5) {
                            Box(
                                Modifier
                                    .size(10.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(heatmapLevels[lvl])
                            )
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    Text("More", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                }
                Spacer(Modifier.height(12.dp))
                val weeks = heatmapWeeks.size.coerceAtLeast(1)
                val days = 7
                val gapDp = 3.dp
                val selectedBorderColor = t.text

                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val cellDp = (maxWidth - gapDp * (weeks - 1)) / weeks
                    val exactGridHeight = cellDp * days + gapDp * (days - 1)
                    Canvas(
                        Modifier
                            .fillMaxWidth()
                            .height(exactGridHeight)
                            .pointerInput(heatmapWeeks, today) {
                                detectTapGestures { pos ->
                                    val gapPx = gapDp.toPx()
                                    val cellPx = (size.width.toFloat() - gapPx * (weeks - 1)) / weeks.toFloat()
                                    val stepPx = cellPx + gapPx
                                    if (stepPx <= 0f) return@detectTapGestures
                                    val col = ((pos.x + gapPx * 0.5f) / stepPx).toInt().coerceIn(0, weeks - 1)
                                    val row = ((pos.y + gapPx * 0.5f) / stepPx).toInt().coerceIn(0, days - 1)
                                    val (date, spend, _) = heatmapWeeks[col][row]
                                    if (!date.isAfter(today)) {
                                        selectedHeatmapDay = if (latestSelectedDay?.first == date) null else (date to spend)
                                    }
                                }
                            }
                    ) {
                        val gapPx = gapDp.toPx()
                        val cellPx = (size.width - gapPx * (weeks - 1)) / weeks.toFloat()
                        val stepPx = cellPx + gapPx
                        val cornerPx = 3.5.dp.toPx()
                        val corner = CornerRadius(cornerPx, cornerPx)
                        val strokePx = 1.5.dp.toPx()
                        val halfStroke = strokePx * 0.5f

                        for (w in 0 until weeks) {
                            val weekCol = heatmapWeeks[w]
                            val x = w * stepPx
                            for (d in 0 until weekCol.size) {
                                val (date, spend, intensity) = weekCol[d]
                                val y = d * stepPx
                                val isFuture = date.isAfter(today)
                                val cellColor = if (isFuture) {
                                    futureColor
                                } else {
                                    heatmapLevels[heatmapLevelIndex(spend, intensity)]
                                }
                                drawRoundRect(
                                    color = cellColor,
                                    topLeft = Offset(x, y),
                                    size = Size(cellPx, cellPx),
                                    cornerRadius = corner,
                                )
                                if (selectedHeatmapDay?.first == date) {
                                    drawRoundRect(
                                        color = selectedBorderColor,
                                        topLeft = Offset(x + halfStroke, y + halfStroke),
                                        size = Size(
                                            (cellPx - strokePx).coerceAtLeast(1f),
                                            (cellPx - strokePx).coerceAtLeast(1f)
                                        ),
                                        cornerRadius = CornerRadius(
                                            (cornerPx - halfStroke).coerceAtLeast(1f),
                                            (cornerPx - halfStroke).coerceAtLeast(1f)
                                        ),
                                        style = Stroke(width = strokePx),
                                    )
                                }
                            }
                        }
                    }
                }

                selectedHeatmapDay?.let { (d, sp) ->
                    Spacer(Modifier.height(12.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(t.cardAlt.copy(alpha = 0.65f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            Dates.formatDayLabel(d.toEpochDay()),
                            style = MaterialTheme.typography.labelLarge,
                            color = t.text,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            if (sp == 0L) "Zero-spend mindful day ✨" else "${fmtMoney(sp)} spent",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (sp == 0L) t.accentStrong else t.textMuted
                        )
                    }
                }
            }
        }
    }

    if (showSavingsBreakdown) {
        val keptMinor = (monthIncome - monthRoutineOutflow).coerceAtLeast(0L)
        val remainingCashFunds = (keptMinor - monthInvested).coerceAtLeast(0L)
        AlertDialog(
            onDismissRequest = { showSavingsBreakdown = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Income Saved & Invested", color = t.text)
                    Text(
                        Dates.formatMonthYear(selectedMonth),
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(t.accentSoft)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "Savings & invest rate",
                            style = MaterialTheme.typography.labelLarge,
                            color = t.text
                        )
                        Text(
                            if (monthIncome > 0L) "$savingsAndInvestRate%" else "—",
                            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.ExtraBold),
                            color = t.accentStrong
                        )
                    }
                    BreakdownRow("Earned income", fmtMoney(monthIncome), t.text)
                    BreakdownRow("Routine expenses", "−${fmtMoney(monthRoutineExpense)}", t.textMuted)
                    if (monthLoanEmi > 0L) {
                        BreakdownRow("Loan EMIs", "−${fmtMoney(monthLoanEmi)}", t.textMuted)
                    }
                    HorizontalDivider(color = t.divider)
                    BreakdownRow(
                        label = "Kept (saved & invested)",
                        value = fmtMoney(keptMinor),
                        valueColor = t.accentStrong,
                        bold = true,
                    )
                    if (monthIncome > 0L && monthInvested > 0L) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(t.cardAlt)
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            BreakdownRow("Invested (net)", fmtMoney(monthInvested), t.text)
                            BreakdownRow("Remaining in cash / funds", fmtMoney(remainingCashFunds), t.textMuted)
                        }
                    }
                    if (monthGoalFundedExpense > 0L) {
                        Text(
                            "Goal-funded spends (${fmtMoney(monthGoalFundedExpense)}) are excluded since they draw from saved Purpose Funds.",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted
                        )
                    }
                    Text(
                        if (monthIncome > 0L) {
                            "Rate = (Earned income − Routine spend − EMIs) ÷ Earned income"
                        } else {
                            "No earned income logged in ${Dates.formatShortMonth(selectedMonth)} yet."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = t.textFaint
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showSavingsBreakdown = false }) { Text("Got it") }
            }
        )
    }

    if (creatingNewStream || editingStream != null) {
        IncomeStreamDialog(
            initial = editingStream,
            funds = funds,
            onSave = { updated ->
                onSaveStream(updated)
                editingStream = null
                creatingNewStream = false
            },
            onArchive = editingStream?.let { st ->
                {
                    onArchiveStream(st)
                    editingStream = null
                    creatingNewStream = false
                }
            },
            onDismiss = {
                editingStream = null
                creatingNewStream = false
            }
        )
    }
}

private data class QuadMonth(val ym: YearMonth, val inc: Long, val exp: Long, val inv: Long)

internal fun heatmapLevelIndex(spendMinor: Long, intensity: Float): Int {
    if (spendMinor <= 0L) return 0
    return when {
        intensity <= 0.20f -> 1
        intensity <= 0.40f -> 2
        intensity <= 0.65f -> 3
        intensity <= 0.88f -> 4
        else -> 5
    }
}

private fun heatmapColors(t: TallyColors): Pair<Color, List<Color>> {
    val isGraphite = t.accent.name.equals("Graphite", ignoreCase = true)
    return if (!t.dark) {
        val future = lerp(t.card, t.cardAlt, 0.45f)
        val zero = Color(0xFFEBE8E2)
        val levels = if (isGraphite) {
            listOf(
                zero,
                Color(0xFFD5D5DF),
                Color(0xFFB1B1C0),
                Color(0xFF88889A),
                Color(0xFF5C5C6D),
                Color(0xFF2E2E39),
            )
        } else {
            listOf(
                zero,
                lerp(t.card, t.accent.pastel, 0.72f),
                lerp(t.accent.pastel, t.accent.strong, 0.26f),
                lerp(t.accent.pastel, t.accent.strong, 0.58f),
                t.accent.strong,
                lerp(t.accent.strong, Color.Black, 0.24f),
            )
        }
        future to levels
    } else {
        val future = if (t.amoled) Color(0xFF15151A) else Color(0xFF212128)
        val zero = if (t.amoled) Color(0xFF202028) else Color(0xFF2C2C35)
        val darkBase = if (t.amoled) Color(0xFF16161C) else Color(0xFF22222A)
        val levels = if (isGraphite) {
            listOf(
                zero,
                if (t.amoled) Color(0xFF33333E) else Color(0xFF3D3D4A),
                Color(0xFF5A5A6B),
                Color(0xFF818196),
                Color(0xFFAEAEBF),
                Color(0xFFE2E2EC),
            )
        } else {
            listOf(
                zero,
                lerp(darkBase, t.accent.strong, if (t.amoled) 0.24f else 0.28f),
                lerp(darkBase, t.accent.strong, if (t.amoled) 0.46f else 0.50f),
                lerp(darkBase, t.accent.strong, if (t.amoled) 0.74f else 0.76f),
                lerp(t.accent.strong, t.accent.pastel, 0.30f),
                lerp(t.accent.strong, t.accent.pastel, 0.72f),
            )
        }
        future to levels
    }
}

@Composable
private fun BreakdownRow(
    label: String,
    value: String,
    valueColor: Color,
    bold: Boolean = false,
) {
    val t = tally
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = if (bold) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodySmall,
            color = if (bold) t.text else t.textMuted
        )
        Text(
            value,
            style = if (bold) {
                MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
            } else {
                MaterialTheme.typography.labelLarge
            },
            color = valueColor
        )
    }
}

@Composable
private fun SummaryPastelTile(
    emoji: String,
    headline: String,
    subtitle: String,
    pastelIndex: Int,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val t = tally
    val bg = Palette.surfaceTint(pastelIndex, t.dark)
    Column(
        modifier
            .clip(RoundedCornerShape(24.dp))
            .background(bg)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(emoji, fontSize = 20.sp)
            Spacer(Modifier.width(8.dp))
            Text(headline, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.ExtraBold), color = t.text, maxLines = 1)
        }
        Spacer(Modifier.height(6.dp))
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = t.textMuted, maxLines = 1)
    }
}

@Composable
private fun LegendDot(label: String, color: Color) {
    val t = tally
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(5.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = t.textMuted)
    }
}

@Composable
private fun CashBar(amountMinor: Long, maxMinor: Long, color: Color) {
    val t = tally
    if (amountMinor <= 0L) {
        Box(
            Modifier
                .width(9.dp)
                .height(2.dp)
                .clip(RoundedCornerShape(50))
                .background(t.cardAlt)
        )
    } else {
        val ratio = (amountMinor.toFloat() / maxMinor.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
        val h = (ratio * 104f).coerceAtLeast(5f).dp
        Box(
            Modifier
                .width(9.dp)
                .height(h)
                .clip(RoundedCornerShape(50))
                .background(color)
        )
    }
}

@Composable
internal fun IncomeStreamDialog(
    initial: IncomeStream?,
    funds: List<VirtualFund>,
    onSave: (IncomeStream) -> Unit,
    onArchive: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val t = tally
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var emoji by remember(initial) { mutableStateOf(initial?.emoji ?: "💼") }
    val initialMap = remember(initial) {
        initial?.let { TallyRepository.parseSplitBlueprint(it.splitBlueprintJson) }
            .orEmpty()
            .associate { it.fundId to it.percent.toString() }
    }
    val pctInputs = remember(funds, initial) {
        mutableStateMapOf<Long, String>().apply {
            funds.forEach { f -> put(f.id, initialMap[f.id].orEmpty()) }
        }
    }
    val totalPct = pctInputs.values.sumOf { it.toIntOrNull() ?: 0 }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (initial == null) "New Income Stream" else "${initial.emoji} ${initial.name}",
                    modifier = Modifier.weight(1f)
                )
                if (onArchive != null) ConfirmDeleteButton(onConfirmDelete = onArchive)
            }
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = emoji,
                        onValueChange = { emoji = it.take(4) },
                        label = { Text("Icon") },
                        singleLine = true,
                        modifier = Modifier.width(68.dp)
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(30) },
                        label = { Text("Stream name") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                HorizontalDivider(color = t.divider)

                Text(
                    "Auto-Split Blueprint (optional)",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = t.text
                )
                Text(
                    "Set % to move into Purpose Funds whenever you log income on this stream (remainder stays Unallocated).",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted
                )
                if (funds.isEmpty()) {
                    Text(
                        "Create a Purpose Fund on the Vaults tab to use auto-split.",
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted
                    )
                } else {
                    funds.forEach { f ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("${f.emoji} ${f.name}", style = MaterialTheme.typography.titleSmall, color = t.text, modifier = Modifier.weight(1f))
                            OutlinedTextField(
                                value = pctInputs[f.id].orEmpty(),
                                onValueChange = { pctInputs[f.id] = it.filter { ch -> ch.isDigit() }.take(2) },
                                label = { Text("%") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.width(84.dp)
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Allocated: $totalPct% · Unallocated: ${(100 - totalPct).coerceAtLeast(0)}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (totalPct <= 100) t.accentStrong else Palette.danger,
                            modifier = Modifier.weight(1f)
                        )
                        if (totalPct > 0) {
                            TextButton(onClick = { funds.forEach { pctInputs[it.id] = "" } }) {
                                Text("Clear")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = totalPct <= 100 && (initial != null || name.isNotBlank()),
                onClick = {
                    val cleanName = name.trim().ifBlank { initial?.name ?: "Income Stream" }
                    val cleanEmoji = emoji.trim().ifBlank { "💼" }
                    val steps = pctInputs.mapNotNull { (fid, str) ->
                        val p = str.toIntOrNull() ?: 0
                        if (p > 0) SplitAllocationStep(fid, p) else null
                    }
                    val base = initial ?: IncomeStream(name = cleanName, emoji = cleanEmoji, colorIndex = 3)
                    onSave(
                        base.copy(
                            name = cleanName,
                            emoji = cleanEmoji,
                            splitBlueprintJson = TallyRepository.encodeSplitBlueprint(steps),
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Save", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
