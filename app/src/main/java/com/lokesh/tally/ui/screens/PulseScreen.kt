package com.lokesh.tally.ui.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.DashboardMetrics
import com.lokesh.tally.ui.SessionTabState
import com.lokesh.tally.ui.UpcomingDueItem
import com.lokesh.tally.ui.components.*
import com.lokesh.tally.ui.theme.LocalCurrencySpec
import com.lokesh.tally.ui.theme.Palette
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.HourlyWorth
import com.lokesh.tally.util.MoneyFormat
import com.lokesh.tally.util.TimelineSummary
import com.lokesh.tally.util.TitleTagParser
import java.time.YearMonth
import java.time.format.TextStyle as JTextStyle
import java.util.Locale

@Composable
fun PulseScreen(
    sessionUi: SessionTabState,
    settings: AppSettings,
    userName: String,
    hasSampleData: Boolean,
    privacyBlur: Boolean,
    metrics: DashboardMetrics,
    entries: List<EntryWithItems>,
    accounts: List<Account>,
    categories: List<Category>,
    streams: List<IncomeStream>,
    funds: List<VirtualFund>,
    investments: List<Investment>,
    people: List<Person>,
    timelines: List<TimelineEvent> = emptyList(),
    activeTimelineSummary: TimelineSummary? = null,
    pendingSmsCount: Int,
    onOpenSmsReview: () -> Unit,
    onOpenActiveTimeline: (TimelineSummary) -> Unit = {},
    onRequestEndTimeline: (TimelineEvent) -> Unit = {},
    onClearSampleData: () -> Unit,
    onTogglePrivacyBlur: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onEditSpendCap: () -> Unit,
    onCustomizeHeroCard: () -> Unit,
    onPayUpcoming: (UpcomingDueItem) -> Unit,
    onOpenEntry: (EntryWithItems) -> Unit,
    onDeleteEntry: (EntryWithItems) -> Unit,
    onPreviewReceipt: (String) -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    val filterIndex = sessionUi.pulseFilterIndex // 0=All, 1=Expenses, 2=Income, 3=Card Spends, 4=Splits & IOUs
    val showAllUpcoming = sessionUi.pulseShowAllUpcoming
    val listState = rememberLazyListState()
    var lastHandledScrollTrigger by remember { mutableIntStateOf(sessionUi.pulseScrollTopTrigger) }
    LaunchedEffect(sessionUi.pulseScrollTopTrigger) {
        if (sessionUi.pulseScrollTopTrigger != lastHandledScrollTrigger) {
            lastHandledScrollTrigger = sessionUi.pulseScrollTopTrigger
            listState.animateScrollToItem(0)
        }
    }

    val accountsById = remember(accounts) { accounts.associateBy { it.id } }
    val categoriesById = remember(categories) { categories.associateBy { it.id } }
    val streamsById = remember(streams) { streams.associateBy { it.id } }
    val fundsById = remember(funds) { funds.associateBy { it.id } }
    val investmentsById = remember(investments) { investments.associateBy { it.id } }
    val peopleById = remember(people) { people.associateBy { it.id } }
    val timelinesById = remember(timelines) { timelines.associateBy { it.id } }
    val knownPeopleLower = remember(entries, people) {
        TitleTagParser.collectKnownPeopleLower(entries, people)
    }

    val today = Dates.todayEpochDay()

    val hasCardEntriesOrAccounts = remember(metrics.creditCards, entries, accountsById) {
        metrics.creditCards.isNotEmpty() ||
            entries.any { e -> e.entry.accountId?.let { accountsById[it]?.kind == AccountKind.CREDIT_CARD } == true }
    }
    val hasSplitsOrIous = remember(entries, people) {
        people.isNotEmpty() || entries.any { item ->
            val e = item.entry
            e.splitRecoverableMinor > 0L ||
                item.splits.isNotEmpty() ||
                e.type == EntryType.IOU_LEND ||
                e.type == EntryType.IOU_BORROW ||
                e.type == EntryType.IOU_SETTLE_IN ||
                e.type == EntryType.IOU_SETTLE_OUT
        }
    }

    val filteredEntries = remember(entries, filterIndex, accountsById) {
        entries.filter { item ->
            val e = item.entry
            val isRefund = com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)
            when (filterIndex) {
                1 -> e.type == EntryType.EXPENSE || isRefund
                2 -> e.type == EntryType.INCOME && !isRefund
                3 -> e.accountId?.let { accountsById[it]?.kind == AccountKind.CREDIT_CARD } == true
                4 -> e.splitRecoverableMinor > 0L ||
                    item.splits.isNotEmpty() ||
                    e.type == EntryType.IOU_LEND ||
                    e.type == EntryType.IOU_BORROW ||
                    e.type == EntryType.IOU_SETTLE_IN ||
                    e.type == EntryType.IOU_SETTLE_OUT
                else -> true
            }
        }
    }

    val todayEntries = remember(filteredEntries, today) { filteredEntries.filter { it.entry.epochDay == today } }
    val recentOlderEntries = remember(filteredEntries, today) {
        filteredEntries.filter { it.entry.epochDay < today }.take(18)
    }

    val greetingLine = if (userName.isNotBlank()) "${Dates.greeting()}, $userName" else Dates.greeting()

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
        contentPadding = tallyMainTabPadding()
    ) {
        // Header (Top utility row: Date + Action Icons; Full-width greeting line below so words never wrap 1-per-line!)
        item(key = "header") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    Dates.todayHeader(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = t.textMuted,
                    modifier = Modifier.weight(1f),
                    maxLines = 1
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconBubble(Icons.Rounded.Search, onClick = onOpenSearch)
                    IconBubble(
                        icon = if (privacyBlur) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        onClick = onTogglePrivacyBlur,
                        activeBadge = privacyBlur
                    )
                    IconBubble(Icons.Rounded.Tune, onClick = onOpenSettings)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                greetingLine,
                style = MaterialTheme.typography.headlineLarge,
                color = t.text,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(16.dp))
        }

        // Sample Mode Banner
        if (hasSampleData) {
            item(key = "sample_banner") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(t.accentSoft)
                        .border(1.dp, t.accentStrong.copy(alpha = 0.25f), RoundedCornerShape(20.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.AutoAwesome, null, tint = t.accentStrong, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "Viewing sample data",
                        style = MaterialTheme.typography.labelLarge,
                        color = t.text,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onClearSampleData, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                        Text("Clear & Start Fresh", style = MaterialTheme.typography.labelLarge, color = t.accentStrong)
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        // Silent Opt-In SMS Review Queue Banner
        if (pendingSmsCount > 0) {
            item(key = "sms_review_banner") {
                val bannerTint = t.accentStrong
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(t.card)
                        .border(1.dp, bannerTint.copy(alpha = 0.42f), RoundedCornerShape(22.dp))
                        .clickable(onClick = onOpenSmsReview)
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(bannerTint.copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Rounded.MarkChatUnread,
                            contentDescription = null,
                            tint = bannerTint,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "$pendingSmsCount ${if (pendingSmsCount == 1) "transaction" else "transactions"} detected from SMS",
                            style = MaterialTheme.typography.titleSmall,
                            color = t.text
                        )
                        Text(
                            "Nothing saved yet · Tap to review & confirm",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted
                        )
                    }
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(bannerTint.copy(alpha = 0.14f))
                            .padding(horizontal = 11.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Review",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = bannerTint
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        // Slim Active-Trip Strip (vanishes completely when ended!)
        if (activeTimelineSummary != null) {
            item(key = "active_trip_strip") {
                val trip = activeTimelineSummary.timeline
                val tripTint = Palette.vivid.getOrElse(trip.colorIndex) { t.accentStrong }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(t.card)
                        .border(1.2.dp, tripTint.copy(alpha = 0.48f), RoundedCornerShape(20.dp))
                        .clickable { onOpenActiveTimeline(activeTimelineSummary) }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(trip.emoji, fontSize = 18.sp)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                trip.name,
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                color = t.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Box(
                                Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(Palette.income)
                            )
                        }
                        Text(
                            buildString {
                                append(fmtMoney(activeTimelineSummary.netSpendMinor))
                                append(" net · ${activeTimelineSummary.daySpan}d")
                                trip.endEpochDay?.let { append(" · Ends ${Dates.formatDayLabel(it)}") }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        "End",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = Palette.expense,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Palette.expense.copy(alpha = 0.12f))
                            .clickable { onRequestEndTimeline(trip) }
                            .padding(horizontal = 11.dp, vertical = 5.dp),
                    )
                }
                Spacer(Modifier.height(10.dp))
            }
        }

        // Monthly Spend Card (Clean, Private Spending Pulse + Optional Horizontal Budget Bar)
        item(key = "hero_card") {
            val monthName = remember(today) {
                YearMonth.now().month.getDisplayName(JTextStyle.FULL, Locale.ENGLISH)
            }
            val heroBg = if (t.dark) {
                Brush.linearGradient(
                    listOf(
                        t.accentStrong.copy(alpha = 0.22f),
                        t.accent.partner.copy(alpha = 0.14f),
                    )
                )
            } else {
                Brush.linearGradient(
                    listOf(
                        t.accent.pastel.copy(alpha = 0.56f),
                        t.accent.partner.copy(alpha = 0.42f),
                    )
                )
            }
            val pillSurface = if (t.dark) Color.Black.copy(alpha = 0.34f) else Color.White.copy(alpha = 0.84f)

            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(28.dp))
                    .background(t.card)
                    .background(heroBg)
                    .padding(horizontal = 20.dp, vertical = 18.dp)
                    .animateContentSize(spring(dampingRatio = 0.82f, stiffness = 460f))
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "Spent in $monthName",
                        style = MaterialTheme.typography.labelLarge,
                        color = t.textMuted
                    )
                    if (metrics.useMonthlyBudget) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(pillSurface)
                                .clickable(onClick = onEditSpendCap)
                                .padding(horizontal = 11.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.Edit,
                                contentDescription = "Monthly budget",
                                tint = t.accentStrong,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "Budget",
                                style = MaterialTheme.typography.labelMedium,
                                color = t.text
                            )
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MoneyText(
                        amountMinor = metrics.totalSpentThisMonthMinor,
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.ExtraBold),
                        color = t.text,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (settings.pulseShowTodaySpend) {
                        Spacer(Modifier.width(12.dp))
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(pillSurface)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Today · ",
                                style = MaterialTheme.typography.labelMedium,
                                color = t.textMuted
                            )
                            MoneyText(
                                amountMinor = metrics.spentTodayMinor,
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                color = t.text
                            )
                        }
                    }
                }

                if (metrics.useMonthlyBudget) {
                    val budgetCap = metrics.monthlyBudgetMinor.coerceAtLeast(1L)
                    val budgetSpent = metrics.routineSpentThisMonthMinor
                    val goalSpent = (metrics.totalSpentThisMonthMinor - metrics.routineSpentThisMonthMinor).coerceAtLeast(0L)
                    val rawRatio = (budgetSpent.toFloat() / budgetCap.toFloat()).coerceIn(0f, 1f)
                    val animatedRatio by animateFloatAsState(
                        targetValue = rawRatio,
                        animationSpec = spring(dampingRatio = 0.82f, stiffness = 90f),
                        label = "budgetRatio"
                    )
                    val overBudget = budgetSpent > budgetCap
                    val nearLimit = !overBudget && rawRatio >= 0.88f
                    val barBrush = when {
                        overBudget -> Brush.horizontalGradient(listOf(Palette.danger, Palette.danger))
                        nearLimit -> Brush.horizontalGradient(listOf(Palette.warning, Palette.danger))
                        else -> Brush.horizontalGradient(listOf(t.accentStrong, t.accent.partner))
                    }

                    Spacer(Modifier.height(14.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(50))
                            .background((if (t.dark) Color.White else Color.Black).copy(alpha = 0.11f))
                    ) {
                        if (animatedRatio > 0.004f) {
                            Box(
                                Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(animatedRatio)
                                    .clip(RoundedCornerShape(50))
                                    .background(barBrush)
                            )
                        }
                    }
                    Spacer(Modifier.height(7.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val goalHint = if (goalSpent > 0L) " (excl. goal spend)" else ""
                        Text(
                            "${fmtMoney(budgetSpent)} / ${fmtMoney(budgetCap)} budget$goalHint",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted
                        )
                        Text(
                            if (overBudget) "${fmtMoney(budgetSpent - budgetCap)} over" else "${fmtMoney(budgetCap - budgetSpent)} left",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (overBudget) FontWeight.Bold else FontWeight.Medium
                            ),
                            color = if (overBudget) Palette.danger else t.text
                        )
                    }
                }

                // Customizable Hero Card Vibe Sub-Lines (Hourly Worth, Today in Hours, Pace, Unallocated, Savings, Zero-Spend)
                val otherSubLineEnabled = settings.pulseShowTodayHours ||
                    settings.pulseShowDailyPace ||
                    settings.pulseShowUnallocated ||
                    settings.pulseShowSavingsRate ||
                    settings.pulseShowZeroSpendDays

                val heroChips = buildList<Pair<String, Boolean>> {
                    if (settings.pulseShowHourlyWorth) {
                        if (metrics.hourlyWorthMinor > 0L) {
                            val label = if (!otherSubLineEnabled) {
                                "⏱ Your hour is worth ~${fmtMoney(metrics.hourlyWorthMinor)}"
                            } else {
                                "⏱ Your hour ≈ ${fmtMoney(metrics.hourlyWorthMinor)}"
                            }
                            add(label to false)
                        } else {
                            add("⏱ Tap to set your hourly worth" to true)
                        }
                    }
                    if (settings.pulseShowTodayHours) {
                        val hrsText = HourlyWorth.formatSpendInHours(
                            spendMinor = metrics.spentTodayMinor,
                            hourlyWorthMinor = metrics.hourlyWorthMinor,
                            masked = privacyBlur,
                        )
                        if (hrsText != null) {
                            add("⏳ Today ≈ $hrsText" to false)
                        } else if (!settings.pulseShowHourlyWorth) {
                            add("⏳ Set hourly worth for Today hrs" to true)
                        }
                    }
                    if (settings.pulseShowDailyPace) {
                        val paceText = if (metrics.useMonthlyBudget && metrics.safeToSpendRemainingMinor < 0L) {
                            "🎯 Over budget pace"
                        } else {
                            "🎯 ${fmtMoney(metrics.dailyPaceMinor)}/day left"
                        }
                        add(paceText to false)
                    }
                    if (settings.pulseShowUnallocated) {
                        add("💧 ${fmtMoney(metrics.freeUnallocatedCashMinor)} unallocated" to false)
                    }
                    if (settings.pulseShowSavingsRate) {
                        val savText = when {
                            privacyBlur -> "🌱 ••% saved"
                            metrics.savingsRatePercent != null -> "🌱 ${metrics.savingsRatePercent}% saved"
                            else -> "🌱 —% saved"
                        }
                        add(savText to false)
                    }
                    if (settings.pulseShowZeroSpendDays) {
                        val d = metrics.zeroSpendDaysThisMonth
                        add("✨ $d zero-spend ${if (d == 1) "day" else "days"}" to false)
                    }
                }

                if (heroChips.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        heroChips.forEach { (label, isActionPrompt) ->
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(pillSurface)
                                    .clickable(onClick = onCustomizeHeroCard)
                                    .padding(horizontal = 11.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = if (isActionPrompt) FontWeight.SemiBold else FontWeight.Medium
                                    ),
                                    color = if (isActionPrompt) t.accentStrong else t.text.copy(alpha = 0.90f),
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }

        // Filter Chips (Hidden when empty; progressive chips appear only when relevant data exists)
        if (entries.isNotEmpty() || filterIndex != 0) {
            item(key = "filter_chips") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SelectChip("All", filterIndex == 0) { sessionUi.pulseFilterIndex = 0 }
                    SelectChip("Expenses", filterIndex == 1, leading = "💸") { sessionUi.pulseFilterIndex = 1 }
                    SelectChip("Income", filterIndex == 2, leading = "💰") { sessionUi.pulseFilterIndex = 2 }
                    if (hasCardEntriesOrAccounts || filterIndex == 3) {
                        SelectChip("Card Spends", filterIndex == 3, leading = "💳") { sessionUi.pulseFilterIndex = 3 }
                    }
                    if (hasSplitsOrIous || filterIndex == 4) {
                        SelectChip("Splits & IOUs", filterIndex == 4, leading = "🤝") { sessionUi.pulseFilterIndex = 4 }
                    }
                }
            }
        }

        // Upcoming Bills, SIPs & Credit Card Dues (Smart-capped at 3 like Tidy!)
        if (metrics.upcomingItems.isNotEmpty() && (filterIndex == 0 || filterIndex == 3)) {
            val allUpcoming = metrics.upcomingItems
            val visibleUpcoming = if (showAllUpcoming) allUpcoming else allUpcoming.take(3)
            item(key = "upcoming_header") {
                SectionHeader(
                    title = "Upcoming",
                    count = allUpcoming.size,
                    trailing = if (allUpcoming.size > 3) {
                        {
                            Text(
                                if (showAllUpcoming) "Show less" else "Show all (${allUpcoming.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = t.accentStrong,
                                modifier = Modifier.clickable { sessionUi.pulseShowAllUpcoming = !showAllUpcoming }
                            )
                        }
                    } else null
                )
            }
            items(visibleUpcoming, key = { it.key }) { up ->
                val daysLeft = Dates.daysUntil(up.dueEpochDay, today)
                val dueBadgeText = when {
                    daysLeft < 0L -> "Overdue"
                    daysLeft == 0L -> "Due Today"
                    daysLeft <= 4L -> "In ${daysLeft}d"
                    else -> "Due ${Dates.formatDayLabel(up.dueEpochDay)}"
                }
                val urgent = daysLeft <= 3L

                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(t.card)
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${up.title} · ${fmtMoney(up.amountMinor)}",
                            style = MaterialTheme.typography.titleMedium,
                            color = t.text
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            MetaChip(
                                dueBadgeText,
                                tint = if (urgent) Palette.danger else t.textMuted,
                                bg = if (urgent) Palette.danger.copy(alpha = 0.14f) else t.cardAlt
                            )
                            MetaChip(up.subtitle)
                        }
                    }
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(t.accentSoft)
                            .clickable { onPayUpcoming(up) }
                            .padding(horizontal = 13.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Check, null, tint = t.accentStrong, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            if (up.isCreditCardBill) "Pay" else "Log",
                            style = MaterialTheme.typography.labelLarge,
                            color = t.accentStrong
                        )
                    }
                }
            }
        }

        // Today's Entries
        if (todayEntries.isNotEmpty()) {
            item(key = "today_header") {
                SectionHeader(
                    title = "Today",
                    count = todayEntries.size
                )
            }
            items(todayEntries, key = { "td_${it.entry.id}" }) { item ->
                SwipeableEntryCard(
                    item = item,
                    accountsById = accountsById,
                    categoriesById = categoriesById,
                    streamsById = streamsById,
                    fundsById = fundsById,
                    investmentsById = investmentsById,
                    peopleById = peopleById,
                    timelinesById = timelinesById,
                    knownPeopleLower = knownPeopleLower,
                    showDateChip = false,
                    onOpen = { onOpenEntry(item) },
                    onDelete = { onDeleteEntry(item) },
                    onPreviewReceipt = onPreviewReceipt,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            }
        }

        // Recent Entries
        if (recentOlderEntries.isNotEmpty()) {
            item(key = "recent_header") {
                SectionHeader("Recent", count = recentOlderEntries.size)
            }
            items(recentOlderEntries, key = { "rc_${it.entry.id}" }) { item ->
                SwipeableEntryCard(
                    item = item,
                    accountsById = accountsById,
                    categoriesById = categoriesById,
                    streamsById = streamsById,
                    fundsById = fundsById,
                    investmentsById = investmentsById,
                    peopleById = peopleById,
                    timelinesById = timelinesById,
                    knownPeopleLower = knownPeopleLower,
                    showDateChip = true,
                    onOpen = { onOpenEntry(item) },
                    onDelete = { onDeleteEntry(item) },
                    onPreviewReceipt = onPreviewReceipt,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            }
        }

        if (todayEntries.isEmpty() && recentOlderEntries.isEmpty()) {
            item(key = "empty") {
                EmptyState(
                    emoji = "🌿",
                    title = "Calm & Clear",
                    subtitle = "Tap + on the bottom right to log an expense, income, transfer, or investment in 3 seconds."
                )
            }
        }
    }
}
