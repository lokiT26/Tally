package com.lokesh.tally.ui.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.DashboardMetrics
import com.lokesh.tally.ui.SessionTabState
import com.lokesh.tally.ui.components.*
import com.lokesh.tally.ui.theme.LocalCurrencySpec
import com.lokesh.tally.ui.theme.Palette
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.MoneyFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun VaultsScreen(
    sessionUi: SessionTabState,
    metrics: DashboardMetrics,
    accounts: List<Account>,
    funds: List<VirtualFund>,
    investments: List<Investment>,
    people: List<Person>,
    emiLoans: List<EmiLoan>,
    smsTrackingEnabled: Boolean = false,
    onSaveAccount: (Account) -> Unit,
    onArchiveAccount: (Account) -> Unit,
    onPayCardBill: (fromLiquidId: Long, card: Account, amountMinor: Long) -> Unit,
    onSaveFund: (VirtualFund) -> Unit,
    onArchiveFund: (VirtualFund) -> Unit,
    onMoveFundAmount: (fund: VirtualFund, amountMinor: Long, isAllocate: Boolean) -> Unit,
    onSaveInvestment: (Investment) -> Unit,
    onArchiveInvestment: (Investment) -> Unit,
    onSavePerson: (Person) -> Unit,
    onArchivePerson: (Person) -> Unit,
    onSettlePerson: (person: Person, accountId: Long, amountMinor: Long, theyPayYou: Boolean) -> Unit,
    onSaveEmiLoan: (EmiLoan) -> Unit,
    onDeleteEmiLoan: (EmiLoan) -> Unit,
    onLogEmiInstallment: (loan: EmiLoan, accountId: Long) -> Unit,
) {
    val t = tally
    val filterTab = sessionUi.vaultsFilterTab // 0=All, 1=Cards & Banks, 2=Funds, 3=Investments, 4=People & Loans
    val showOverviewDetails = sessionUi.vaultsShowOverviewDetails
    var showAddMenu by remember { mutableStateOf(false) }

    val listState = rememberLazyListState()
    var lastHandledScrollTrigger by remember { mutableIntStateOf(sessionUi.vaultsScrollTopTrigger) }
    LaunchedEffect(sessionUi.vaultsScrollTopTrigger) {
        if (sessionUi.vaultsScrollTopTrigger != lastHandledScrollTrigger) {
            lastHandledScrollTrigger = sessionUi.vaultsScrollTopTrigger
            listState.animateScrollToItem(0)
        }
    }

    var editingAccount by remember { mutableStateOf<Account?>(null) }
    var showAccountDialog by remember { mutableStateOf(false) }
    var newAccountKind by remember { mutableStateOf(AccountKind.BANK) }

    var payingCardSummary by remember { mutableStateOf<CreditCardCycleSummary?>(null) }

    var editingFund by remember { mutableStateOf<VirtualFund?>(null) }
    var showFundDialog by remember { mutableStateOf(false) }
    var quickMoveFund by remember { mutableStateOf<VirtualFund?>(null) }

    var editingInvestment by remember { mutableStateOf<Investment?>(null) }
    var showInvestmentDialog by remember { mutableStateOf(false) }

    var showEmiDialog by remember { mutableStateOf(false) }
    var editingEmi by remember { mutableStateOf<EmiLoan?>(null) }
    var confirmingEmiLoan by remember { mutableStateOf<EmiLoan?>(null) }

    var showPersonDialog by remember { mutableStateOf(false) }
    var editingPerson by remember { mutableStateOf<Person?>(null) }
    var settlingPerson by remember { mutableStateOf<Person?>(null) }

    val liquidAccounts = remember(accounts) { accounts.filter { AccountKind.isLiquid(it.kind) } }
    val banksAndUpiMinor = remember(liquidAccounts) {
        liquidAccounts.filter { it.includeInLiquid && it.kind != AccountKind.CASH }.sumOf { it.cachedBalanceMinor }
    }
    val cashInHandMinor = remember(liquidAccounts) {
        liquidAccounts.filter { it.includeInLiquid && it.kind == AccountKind.CASH }.sumOf { it.cachedBalanceMinor }
    }
    val totalActiveEmiRemMinor = remember(emiLoans) {
        emiLoans.filter { it.active }.sumOf { it.remainingPrincipalMinor }
    }
    val emergencyFunds = remember(funds) { funds.filter { it.fundType == FundType.EMERGENCY } }
    val goalFunds = remember(funds) { funds.filter { it.fundType != FundType.EMERGENCY } }
    val hasAdvancedVaults = remember(funds, metrics.creditCards, investments, emiLoans, people) {
        funds.isNotEmpty() ||
            metrics.creditCards.isNotEmpty() ||
            investments.isNotEmpty() ||
            emiLoans.isNotEmpty() ||
            people.isNotEmpty()
    }
    val waitingForFirstSmsAccount = remember(smsTrackingEnabled, accounts) {
        smsTrackingEnabled && accounts.none { it.kind == AccountKind.BANK || it.kind == AccountKind.CREDIT_CARD }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
        contentPadding = tallyMainTabPadding()
    ) {
        // Header + Overview Card + Filter Chips
        item(key = "header") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Vaults", style = MaterialTheme.typography.headlineLarge, color = t.text, modifier = Modifier.weight(1f))
                Box {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(t.accentSoft)
                            .clickable { showAddMenu = true }
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Add, null, tint = t.accentStrong, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("New", style = MaterialTheme.typography.labelLarge, color = t.accentStrong)
                    }
                    DropdownMenu(
                        expanded = showAddMenu,
                        onDismissRequest = { showAddMenu = false },
                        containerColor = t.card
                    ) {
                        DropdownMenuItem(
                            text = { Text("🏦 Bank / Wallet / Cash") },
                            onClick = { showAddMenu = false; editingAccount = null; newAccountKind = AccountKind.BANK; showAccountDialog = true }
                        )
                        DropdownMenuItem(
                            text = { Text("💳 Credit Card") },
                            onClick = { showAddMenu = false; editingAccount = null; newAccountKind = AccountKind.CREDIT_CARD; showAccountDialog = true }
                        )
                        DropdownMenuItem(
                            text = { Text("🎯 Goal / Purpose Fund") },
                            onClick = { showAddMenu = false; editingFund = null; showFundDialog = true }
                        )
                        DropdownMenuItem(
                            text = { Text("📈 Investment Bucket") },
                            onClick = { showAddMenu = false; editingInvestment = null; showInvestmentDialog = true }
                        )
                        DropdownMenuItem(
                            text = { Text("📆 Card EMI / Loan") },
                            onClick = { showAddMenu = false; editingEmi = null; showEmiDialog = true }
                        )
                        DropdownMenuItem(
                            text = { Text("🤝 Person (IOU)") },
                            onClick = { showAddMenu = false; editingPerson = null; showPersonDialog = true }
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))

            // Adaptive Overview Card: Simple "Total Balance" on Day 1 -> Upgrades to "Net Worth & Unallocated" once Funds/Cards/Investments/IOUs exist
            val totalLiabilitiesMinor = metrics.totalCardDuesMinor + totalActiveEmiRemMinor + metrics.totalPayablesMinor
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(t.card)
                    .border(1.dp, t.divider, RoundedCornerShape(24.dp))
                    .clickable { sessionUi.vaultsShowOverviewDetails = !showOverviewDetails }
                    .padding(horizontal = 18.dp, vertical = 15.dp)
                    .animateContentSize(spring(dampingRatio = 0.82f, stiffness = 460f))
            ) {
                if (!hasAdvancedVaults) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Total Balance", style = MaterialTheme.typography.labelMedium, color = t.textMuted)
                            Spacer(Modifier.height(2.dp))
                            MoneyText(
                                amountMinor = metrics.totalLiquidMinor,
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.ExtraBold),
                                color = if (metrics.totalLiquidMinor < 0L) Palette.danger else t.text
                            )
                        }
                        if (liquidAccounts.size > 1) {
                            Text(
                                if (showOverviewDetails) "Hide ▴" else "Breakdown ▾",
                                style = MaterialTheme.typography.labelMedium,
                                color = t.accentStrong
                            )
                        }
                    }
                    if (showOverviewDetails && liquidAccounts.size > 1) {
                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider(color = t.divider)
                        Spacer(Modifier.height(8.dp))
                        OverviewMathRow("🏦 Banks & UPI", banksAndUpiMinor, t.text)
                        OverviewMathRow("💵 Cash in hand", cashInHandMinor, t.text)
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Net Worth", style = MaterialTheme.typography.labelMedium, color = t.textMuted)
                            Spacer(Modifier.height(2.dp))
                            MoneyText(
                                amountMinor = metrics.trueNetWorthMinor,
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.ExtraBold),
                                color = if (metrics.trueNetWorthMinor < 0L) Palette.danger else t.text
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Unallocated", style = MaterialTheme.typography.labelMedium, color = t.textMuted)
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (showOverviewDetails) "▴" else "▾",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = t.accentStrong
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            MoneyText(
                                amountMinor = metrics.freeUnallocatedCashMinor,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = if (metrics.freeUnallocatedCashMinor < 0L) Palette.danger else t.accentStrong
                            )
                        }
                    }

                    if (metrics.freeUnallocatedCashMinor < 0L && metrics.totalReservedFundsMinor > 0L) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Reserved funds exceed free cash by ${fmtMoney(-metrics.freeUnallocatedCashMinor)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.danger,
                        )
                    }

                    if (showOverviewDetails) {
                        Spacer(Modifier.height(12.dp))
                        HorizontalDivider(color = t.divider)
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "HOW UNALLOCATED IS CALCULATED",
                            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp, fontWeight = FontWeight.Bold),
                            color = t.textFaint
                        )
                        Spacer(Modifier.height(6.dp))
                        OverviewMathRow("🏦 Banks & UPI", banksAndUpiMinor, t.text)
                        OverviewMathRow("💵 Cash in hand", cashInHandMinor, t.text)
                        if (metrics.totalReservedFundsMinor > 0L) {
                            OverviewMathRow("− Reserved in Safety & Goals", -metrics.totalReservedFundsMinor, t.textMuted)
                        }
                        if (metrics.totalCardDuesMinor > 0L) {
                            OverviewMathRow("− Unpaid Credit Card Bills", -metrics.totalCardDuesMinor, Palette.warning)
                        }
                        OverviewMathRow(
                            "= Unallocated Balance",
                            metrics.freeUnallocatedCashMinor,
                            if (metrics.freeUnallocatedCashMinor < 0L) Palette.danger else t.accentStrong,
                            bold = true
                        )

                        if (metrics.totalInvestmentsPrincipalMinor > 0L || metrics.totalReceivablesMinor > 0L || metrics.totalCardCreditSurplusMinor > 0L || totalLiabilitiesMinor > 0L) {
                            Spacer(Modifier.height(10.dp))
                            HorizontalDivider(color = t.divider)
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "HOW NET WORTH IS CALCULATED",
                                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp, fontWeight = FontWeight.Bold),
                                color = t.textFaint
                            )
                            Spacer(Modifier.height(6.dp))
                            OverviewMathRow("Banks & Cash", metrics.totalLiquidMinor, t.text)
                            if (metrics.totalInvestmentsPrincipalMinor > 0L) {
                                OverviewMathRow("+ Investments", metrics.totalInvestmentsPrincipalMinor, Palette.invest, showPlus = true)
                            }
                            if (metrics.totalCardCreditSurplusMinor > 0L) {
                                OverviewMathRow("+ Card Credit Balance", metrics.totalCardCreditSurplusMinor, Palette.income, showPlus = true)
                            }
                            if (metrics.totalReceivablesMinor > 0L) {
                                OverviewMathRow("+ People Owe You", metrics.totalReceivablesMinor, Palette.income, showPlus = true)
                            }
                            if (totalLiabilitiesMinor > 0L) {
                                OverviewMathRow("− Card Bills, EMIs & You Owe", -totalLiabilitiesMinor, Palette.danger)
                            }
                        }
                    }
                }
            }

            if (hasAdvancedVaults || filterTab != 0) {
                Spacer(Modifier.height(14.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SelectChip("All", filterTab == 0) { sessionUi.vaultsFilterTab = 0 }
                    SelectChip("Cards & Banks", filterTab == 1, leading = "💳") { sessionUi.vaultsFilterTab = 1 }
                    if (funds.isNotEmpty() || filterTab == 2) {
                        SelectChip("Funds", filterTab == 2, leading = "🎯") { sessionUi.vaultsFilterTab = 2 }
                    }
                    if (investments.isNotEmpty() || filterTab == 3) {
                        SelectChip("Investments", filterTab == 3, leading = "📈") { sessionUi.vaultsFilterTab = 3 }
                    }
                    if (people.isNotEmpty() || emiLoans.isNotEmpty() || filterTab == 4) {
                        SelectChip("People & Loans", filterTab == 4, leading = "🤝") { sessionUi.vaultsFilterTab = 4 }
                    }
                }
            }
        }

        // Calm Zero-Setup SMS Discovery Hint (shown only until first Bank or Card is added)
        if (waitingForFirstSmsAccount && (filterTab == 0 || filterTab == 1)) {
            item(key = "sms_discovery_hint") {
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(t.accentSoft)
                        .border(1.dp, t.accentStrong.copy(alpha = 0.22f), RoundedCornerShape(20.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("💬", fontSize = 18.sp)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Zero-Setup SMS is active",
                            style = MaterialTheme.typography.titleSmall,
                            color = t.text
                        )
                        Text(
                            "Your bank & card accounts will be detected automatically as new SMS arrive — or tap + New above anytime.",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted
                        )
                    }
                }
            }
        }

        // 1. CREDIT CARDS
        if ((filterTab == 0 || filterTab == 1) && metrics.creditCards.isNotEmpty()) {
            item(key = "cc_header") {
                SectionHeader("Credit Cards", count = metrics.creditCards.size)
            }
            items(metrics.creditCards, key = { "cc_${it.account.id}" }) { cs ->
                CreditCardVaultCard(
                    summary = cs,
                    onEdit = { editingAccount = cs.account; newAccountKind = AccountKind.CREDIT_CARD; showAccountDialog = true },
                    onPayBill = { payingCardSummary = cs },
                )
                Spacer(Modifier.height(10.dp))
            }
        }

        // 2. LIQUID ACCOUNTS (Banks, UPI, Cash)
        if ((filterTab == 0 || filterTab == 1) && liquidAccounts.isNotEmpty()) {
            item(key = "liq_header") {
                SectionHeader(
                    title = "Banks & Wallets",
                    count = liquidAccounts.size,
                    trailing = {
                        Text(
                            "Total ${fmtMoney(metrics.totalLiquidMinor)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = t.textMuted
                        )
                    }
                )
            }
            items(liquidAccounts, key = { "acc_${it.id}" }) { acc ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(t.card)
                        .clickable { editingAccount = acc; newAccountKind = acc.kind; showAccountDialog = true }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(t.accentSoft),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(acc.emoji, fontSize = 19.sp)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            acc.name + (acc.last4Digits.takeIf { it.isNotBlank() && !acc.name.contains(it) }?.let { " •• $it" } ?: ""),
                            style = MaterialTheme.typography.titleMedium,
                            color = t.text
                        )
                        Text(
                            acc.kind.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() },
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted
                        )
                    }
                    MoneyText(
                        amountMinor = acc.cachedBalanceMinor,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = if (acc.cachedBalanceMinor < 0L) Palette.danger else t.text
                    )
                }
            }
        }

        // 3. SAFETY & GOAL FUNDS
        if ((filterTab == 0 || filterTab == 2) && funds.isNotEmpty()) {
            item(key = "funds_header") {
                SectionHeader(
                    title = "Safety & Goals",
                    count = funds.size,
                    trailing = {
                        Text(
                            "Reserved ${fmtMoney(metrics.totalReservedFundsMinor, compact = true)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = t.textMuted
                        )
                    }
                )
            }

            // Emergency Fund Runway Card
            items(emergencyFunds, key = { "ef_${it.id}" }) { ef ->
                val targetMonths = ef.targetRunwayMonths.coerceAtLeast(1f)
                val runwayProgress = (metrics.emergencyRunwayMonths / targetMonths).coerceIn(0f, 1f)
                val monthsStr = String.format(Locale.US, "%.1f", metrics.emergencyRunwayMonths)
                val targetStr = if (targetMonths % 1f == 0f) targetMonths.toInt().toString() else String.format(Locale.US, "%.1f", targetMonths)

                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(t.card)
                        .border(1.dp, t.divider, RoundedCornerShape(24.dp))
                        .clickable { editingFund = ef; showFundDialog = true }
                        .padding(18.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(ef.emoji, fontSize = 20.sp)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "${ef.name} — ${fmtMoney(ef.allocatedMinor)}",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = t.text,
                            modifier = Modifier.weight(1f)
                        )
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(t.accentSoft)
                                .clickable { quickMoveFund = ef }
                                .padding(horizontal = 11.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("± Move", style = MaterialTheme.typography.labelMedium, color = t.accentStrong)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(50))
                            .background(t.cardAlt)
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(runwayProgress)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(50))
                                .background(t.accentStrong)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (metrics.rollingMonthlyEssentialMinor > 0L) {
                            "Lasts $monthsStr ${if (monthsStr == "1.0") "month" else "months"} · Goal: $targetStr ${if (targetStr == "1") "month" else "months"} (~${fmtMoney(metrics.rollingMonthlyEssentialMinor, compact = true)}/mo essentials)"
                        } else {
                            "Log essential expenses (or set a monthly budget) to calculate runway"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted
                    )
                }
            }

            // 2-Column Goal Fund Progress Cards (Consistent: Tap Card = Edit, Tap ± Move = Add/Release)
            if (goalFunds.isNotEmpty()) {
                item(key = "goal_grid") {
                    Spacer(Modifier.height(8.dp))
                    val pairs = goalFunds.chunked(2)
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        pairs.forEach { rowFunds ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                rowFunds.forEach { gf ->
                                    val tgt = gf.targetMinor ?: 0L
                                    val prog = if (tgt > 0L) (gf.allocatedMinor.toFloat() / tgt.toFloat()).coerceIn(0f, 1f) else 0f
                                    val pct = (prog * 100f).roundToInt()
                                    val ringColor = Palette.vivid.getOrElse(gf.colorIndex) { t.accentStrong }

                                    Row(
                                        Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(24.dp))
                                            .background(t.card)
                                            .border(1.dp, t.divider, RoundedCornerShape(24.dp))
                                            .clickable { editingFund = gf; showFundDialog = true }
                                            .padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                "${gf.emoji} ${gf.name}",
                                                style = MaterialTheme.typography.titleSmall,
                                                color = t.text,
                                                maxLines = 1
                                            )
                                            Spacer(Modifier.height(4.dp))
                                            MoneyText(gf.allocatedMinor, style = MaterialTheme.typography.labelLarge, color = t.text, compact = true)
                                            if (tgt > 0L) {
                                                Text(
                                                    "/ ${fmtMoney(tgt, compact = true)}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = t.textMuted
                                                )
                                            }
                                            Spacer(Modifier.height(6.dp))
                                            Box(
                                                Modifier
                                                    .clip(RoundedCornerShape(50))
                                                    .background(t.accentSoft)
                                                    .clickable { quickMoveFund = gf }
                                                    .padding(horizontal = 9.dp, vertical = 3.5.dp)
                                            ) {
                                                Text(
                                                    "± Move",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = t.accentStrong
                                                )
                                            }
                                        }
                                        if (tgt > 0L) {
                                            Box(Modifier.size(50.dp), contentAlignment = Alignment.Center) {
                                                ProgressRing(
                                                    progress = prog,
                                                    modifier = Modifier.fillMaxSize(),
                                                    stroke = 5.dp,
                                                    track = t.cardAlt,
                                                    colors = listOf(ringColor, ringColor.copy(alpha = 0.7f))
                                                )
                                                Text("$pct%", style = MaterialTheme.typography.labelSmall, color = ringColor)
                                            }
                                        }
                                    }
                                }
                                if (rowFunds.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }

        // 4. INVESTMENTS (Principal-Only Offline Wealth Buckets)
        if ((filterTab == 0 || filterTab == 3) && investments.isNotEmpty()) {
            item(key = "inv_header") {
                SectionHeader(
                    title = "Investments",
                    count = investments.size,
                    trailing = {
                        Text(
                            "Total ${fmtMoney(metrics.totalInvestmentsPrincipalMinor)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = t.textMuted
                        )
                    }
                )
            }

            items(investments, key = { "inv_${it.id}" }) { inv ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .background(t.card)
                        .clickable { editingInvestment = inv; showInvestmentDialog = true }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(Palette.invest.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(inv.emoji, fontSize = 19.sp)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(inv.name, style = MaterialTheme.typography.titleMedium, color = t.text)
                        Text(
                            AssetClass.label(inv.assetClass),
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted
                        )
                    }
                    MoneyText(
                        amountMinor = inv.investedPrincipalMinor,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = t.text
                    )
                }
            }
        }

        // 5. PEOPLE (IOUs) & ACTIVE EMIs / LOANS
        val showPeopleOrLoans = (filterTab == 0 || filterTab == 4) && (people.isNotEmpty() || emiLoans.isNotEmpty())
        if (showPeopleOrLoans) {
            if (people.isNotEmpty()) {
                item(key = "people_header") {
                    SectionHeader("People & IOUs", count = people.size)
                }
                items(people, key = { "person_${it.id}" }) { p ->
                    val net = p.netBalanceMinor
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .background(t.card)
                            .clickable { editingPerson = p; showPersonDialog = true }
                            .padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(40.dp).clip(CircleShape).background(t.cardAlt), contentAlignment = Alignment.Center) {
                            Text(p.emoji, fontSize = 18.sp)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(p.name, style = MaterialTheme.typography.titleMedium, color = t.text)
                            Text(
                                when {
                                    net > 0L -> "Owes you ${fmtMoney(net)}"
                                    net < 0L -> "You owe ${fmtMoney(-net)}"
                                    else -> "All settled up ✓"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = when {
                                    net > 0L -> Palette.income
                                    net < 0L -> Palette.danger
                                    else -> t.textMuted
                                }
                            )
                        }
                        if (net != 0L && liquidAccounts.isNotEmpty()) {
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(t.accentSoft)
                                    .clickable { settlingPerson = p }
                                    .padding(horizontal = 13.dp, vertical = 7.dp)
                            ) {
                                Text("Settle", style = MaterialTheme.typography.labelLarge, color = t.accentStrong)
                            }
                        }
                    }
                }
            }

            if (emiLoans.isNotEmpty()) {
                item(key = "emi_header") {
                    SectionHeader("EMIs & Loans", count = emiLoans.size)
                }
                items(emiLoans, key = { "emi_${it.id}" }) { loan ->
                    val prog = if (loan.totalMonths > 0) loan.paidMonths.toFloat() / loan.totalMonths.toFloat() else 1f
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .background(t.card)
                            .clickable { editingEmi = loan; showEmiDialog = true }
                            .padding(16.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${loan.emoji} ${loan.title}", style = MaterialTheme.typography.titleMedium, color = t.text, modifier = Modifier.weight(1f))
                            MetaChip("${loan.paidMonths}/${loan.totalMonths} paid")
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "${fmtMoney(loan.monthlyInstallmentMinor)}/mo · Remaining principal ${fmtMoney(loan.remainingPrincipalMinor)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted
                        )
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { prog.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)),
                            color = t.accentStrong,
                            trackColor = t.cardAlt
                        )
                        if (loan.active) {
                            Spacer(Modifier.height(8.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(
                                    onClick = { confirmingEmiLoan = loan },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
                                ) {
                                    Text("Log Next EMI", style = MaterialTheme.typography.labelLarge, color = t.accentStrong)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Contextual Empty States
        val isEmptyForTab = when (filterTab) {
            1 -> metrics.creditCards.isEmpty() && liquidAccounts.isEmpty()
            2 -> funds.isEmpty()
            3 -> investments.isEmpty()
            4 -> people.isEmpty() && emiLoans.isEmpty()
            else -> metrics.creditCards.isEmpty() && liquidAccounts.isEmpty() && funds.isEmpty() && investments.isEmpty() && people.isEmpty() && emiLoans.isEmpty()
        }
        if (isEmptyForTab) {
            item(key = "vaults_empty_$filterTab") {
                val (emoji, title, sub, btnLabel, action) = when (filterTab) {
                    1 -> EmptyVaultAction(
                        "🏦",
                        "No Banks or Cards Yet",
                        "Add your primary bank account, physical wallet cash, or credit card to track live balances.",
                        "+ Add Account / Card"
                    ) { editingAccount = null; newAccountKind = AccountKind.BANK; showAccountDialog = true }
                    2 -> EmptyVaultAction(
                        "🎯",
                        "No Safety or Goal Funds",
                        "Set aside virtual envelopes inside your bank balance for Emergency runway, travel, or big purchases.",
                        "+ New Purpose Fund"
                    ) { editingFund = null; showFundDialog = true }
                    3 -> EmptyVaultAction(
                        "📈",
                        "No Investments Tracked",
                        "Track total invested principal across Mutual Fund SIPs, Stocks, Gold, FDs, or PPF.",
                        "+ New Investment"
                    ) { editingInvestment = null; showInvestmentDialog = true }
                    4 -> EmptyVaultAction(
                        "🤝",
                        "No IOUs or Active EMIs",
                        "Keep track of money lent/borrowed with friends or monthly Card & Loan EMIs.",
                        "+ Add Person"
                    ) { editingPerson = null; showPersonDialog = true }
                    else -> EmptyVaultAction(
                        "🏦",
                        "Your Vaults Are Empty",
                        "Add a bank account, cash wallet, credit card, goal fund, or investment using + New.",
                        "+ Add Account / Card"
                    ) { editingAccount = null; newAccountKind = AccountKind.BANK; showAccountDialog = true }
                }
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    EmptyState(emoji = emoji, title = title, subtitle = sub)
                    Button(
                        onClick = action,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
                    ) {
                        Text(btnLabel, color = Color.White)
                    }
                }
            }
        }
    }

    // ---------- Dialogs ----------

    if (showAccountDialog) {
        AccountEditorDialog(
            initial = editingAccount,
            defaultKind = newAccountKind,
            onSave = { onSaveAccount(it); showAccountDialog = false },
            onArchive = editingAccount?.let { acc -> { onArchiveAccount(acc); showAccountDialog = false } },
            onDismiss = { showAccountDialog = false }
        )
    }

    payingCardSummary?.let { cs ->
        PayCardBillDialog(
            summary = cs,
            liquidAccounts = liquidAccounts,
            onPay = { fromId, amt -> onPayCardBill(fromId, cs.account, amt); payingCardSummary = null },
            onDismiss = { payingCardSummary = null }
        )
    }

    if (showFundDialog) {
        FundEditorDialog(
            initial = editingFund,
            onSave = { onSaveFund(it); showFundDialog = false },
            onArchive = editingFund?.let { f -> { onArchiveFund(f); showFundDialog = false } },
            onDismiss = { showFundDialog = false }
        )
    }

    quickMoveFund?.let { fund ->
        FundQuickAdjustDialog(
            fund = fund,
            onConfirm = { amt, isAlloc -> onMoveFundAmount(fund, amt, isAlloc); quickMoveFund = null },
            onDismiss = { quickMoveFund = null }
        )
    }

    if (showInvestmentDialog) {
        InvestmentEditorDialog(
            initial = editingInvestment,
            onSave = { onSaveInvestment(it); showInvestmentDialog = false },
            onArchive = editingInvestment?.let { inv -> { onArchiveInvestment(inv); showInvestmentDialog = false } },
            onDismiss = { showInvestmentDialog = false }
        )
    }

    if (showEmiDialog) {
        val cardAccounts = accounts.filter { it.kind == AccountKind.CREDIT_CARD }
        EmiLoanEditorDialog(
            initial = editingEmi,
            cardAccounts = cardAccounts,
            onSave = { onSaveEmiLoan(it); showEmiDialog = false },
            onDelete = editingEmi?.let { l -> { onDeleteEmiLoan(l); showEmiDialog = false } },
            onDismiss = { showEmiDialog = false }
        )
    }

    if (showPersonDialog) {
        PersonEditorDialog(
            initial = editingPerson,
            onSave = { onSavePerson(it); showPersonDialog = false },
            onArchive = editingPerson?.let { p -> { onArchivePerson(p); showPersonDialog = false } },
            onDismiss = { showPersonDialog = false }
        )
    }

    confirmingEmiLoan?.let { loan ->
        ConfirmEmiInstallmentDialog(
            loan = loan,
            accounts = accounts,
            liquidAccounts = liquidAccounts,
            onConfirm = { accId ->
                onLogEmiInstallment(loan, accId)
                confirmingEmiLoan = null
            },
            onDismiss = { confirmingEmiLoan = null }
        )
    }

    settlingPerson?.let { p ->
        SettlePersonDialog(
            person = p,
            liquidAccounts = liquidAccounts,
            onSettle = { accId, amt, theyPayYou -> onSettlePerson(p, accId, amt, theyPayYou); settlingPerson = null },
            onDismiss = { settlingPerson = null }
        )
    }
}

@Composable
private fun CreditCardVaultCard(
    summary: CreditCardCycleSummary,
    onEdit: () -> Unit,
    onPayBill: () -> Unit,
) {
    val t = tally
    val card = summary.account
    val utilRatio = (summary.utilizationPercent / 100f).coerceIn(0f, 1f)
    val utilHealthy = summary.utilizationPercent <= 30.5f
    val utilColor = when {
        summary.utilizationPercent <= 30.5f -> Palette.income
        summary.utilizationPercent <= 65f -> Palette.warning
        else -> Palette.danger
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(26.dp))
            .background(t.card)
            .border(1.dp, t.divider, RoundedCornerShape(26.dp))
            .clickable(onClick = onEdit)
            .padding(18.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${card.name}${card.last4Digits.takeIf { it.isNotBlank() && !card.name.contains(it) }?.let { " •• $it" } ?: ""}",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = t.text,
                modifier = Modifier.weight(1f)
            )
            if (summary.activeEmiCount > 0) {
                MetaChip("${summary.activeEmiCount} Active EMI")
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column {
                val dueLabel = summary.nextDueEpochDay?.let { due ->
                    val dLeft = summary.daysUntilDue ?: 0L
                    when {
                        summary.statementDueMinor <= 0L -> "Statement Due · Settled"
                        dLeft < 0L -> "Statement Due · Overdue (${Dates.formatDayLabel(due)})"
                        dLeft == 0L -> "Statement Due · Due Today"
                        else -> "Statement Due · Due ${Dates.formatDayLabel(due)}"
                    }
                } ?: "Statement Due"
                val dueLabelColor = if (summary.statementDueMinor > 0L && (summary.daysUntilDue ?: 1L) <= 0L) {
                    Palette.danger
                } else {
                    t.textMuted
                }
                Text(dueLabel, style = MaterialTheme.typography.bodySmall, color = dueLabelColor)
                MoneyText(
                    summary.statementDueMinor,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = if (summary.statementDueMinor > 0L) t.text else Palette.income
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                if (summary.creditSurplusMinor > 0L) {
                    Text("Credit Balance", style = MaterialTheme.typography.bodySmall, color = Palette.income)
                    MoneyText(
                        summary.creditSurplusMinor,
                        showPlus = true,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = Palette.income
                    )
                } else {
                    Text("Unbilled", style = MaterialTheme.typography.bodySmall, color = t.textMuted)
                    MoneyText(
                        summary.unbilledMinor,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = t.text
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "Available: ${fmtMoney(summary.availableLimitMinor)} / ${fmtMoney(card.creditLimitMinor)}",
            style = MaterialTheme.typography.bodySmall,
            color = t.textMuted
        )
        Spacer(Modifier.height(6.dp))
        // Utilization bar with subtle 30% credit-health marker
        Box(
            Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(50))
                .background(t.cardAlt)
        ) {
            Box(
                Modifier
                    .fillMaxWidth(utilRatio)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(utilColor)
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${summary.utilizationPercent.roundToInt()}% utilization (${if (utilHealthy) "Safe <30%" else "Above 30% CIBIL ideal"})",
                style = MaterialTheme.typography.bodySmall,
                color = if (utilHealthy) utilColor else Palette.warning,
                modifier = Modifier.weight(1f)
            )
            if (card.cachedBalanceMinor > 0L) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(t.accentSoft)
                        .clickable(onClick = onPayBill)
                        .padding(horizontal = 13.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Pay Bill", style = MaterialTheme.typography.labelLarge, color = t.accentStrong)
                }
            }
        }
    }
}

private data class EmptyVaultAction(
    val emoji: String,
    val title: String,
    val subtitle: String,
    val buttonLabel: String,
    val onClick: () -> Unit,
)

@Composable
private fun OverviewMathRow(
    label: String,
    amountMinor: Long,
    amountColor: Color,
    showPlus: Boolean = false,
    bold: Boolean = false,
) {
    val t = tally
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = if (bold) MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold) else MaterialTheme.typography.bodySmall,
            color = if (bold) t.text else t.textMuted
        )
        MoneyText(
            amountMinor = amountMinor,
            style = if (bold) MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold) else MaterialTheme.typography.labelMedium,
            color = amountColor,
            showPlus = showPlus
        )
    }
}

@Composable
private fun BalanceChangeConfirmDialog(
    entityLabel: String,
    previousMinor: Long,
    newMinor: Long,
    isCreditCard: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val delta = newMinor - previousMinor
    val spec = LocalCurrencySpec.current
    fun cardBalLabel(bal: Long): String = when {
        bal < 0L -> "+${MoneyFormat.format(-bal, spec)} credit"
        bal > 0L -> "${MoneyFormat.format(bal, spec)} owed"
        else -> "${MoneyFormat.format(0L, spec)} (Settled)"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = { Text("Confirm Balance Update?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "You are updating the balance for $entityLabel:",
                    style = MaterialTheme.typography.bodyMedium,
                    color = t.textMuted
                )
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(t.cardAlt)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (isCreditCard) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Previous", style = MaterialTheme.typography.bodySmall, color = t.textMuted)
                            Text(cardBalLabel(previousMinor), style = MaterialTheme.typography.labelMedium, color = t.textMuted)
                        }
                        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("New", style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold), color = t.text)
                            Text(
                                cardBalLabel(newMinor),
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.ExtraBold),
                                color = if (newMinor < 0L) Palette.income else t.text
                            )
                        }
                        OverviewMathRow(
                            "Net Effect",
                            -delta,
                            if (-delta >= 0L) Palette.income else Palette.danger,
                            showPlus = true
                        )
                    } else {
                        OverviewMathRow("Previous", previousMinor, t.textMuted)
                        OverviewMathRow("New", newMinor, t.text, bold = true)
                        OverviewMathRow(
                            "Adjustment",
                            delta,
                            if (delta >= 0L) Palette.income else Palette.danger,
                            showPlus = true
                        )
                    }
                }
                Text(
                    "Past transactions will remain untouched.",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textFaint
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Confirm Update", color = Color.White) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun AccountEditorDialog(
    initial: Account?,
    defaultKind: String,
    onSave: (Account) -> Unit,
    onArchive: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var kind by remember { mutableStateOf(initial?.kind ?: defaultKind) }
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var emoji by remember {
        mutableStateOf(
            initial?.emoji ?: when (defaultKind) {
                AccountKind.CREDIT_CARD -> "💳"
                AccountKind.CASH -> "💵"
                AccountKind.UPI_WALLET -> "⚡"
                else -> "🏦"
            }
        )
    }
    var last4 by remember { mutableStateOf(initial?.last4Digits.orEmpty()) }
    var cardIsCreditSurplus by remember {
        mutableStateOf(initial?.kind == AccountKind.CREDIT_CARD && initial.cachedBalanceMinor < 0L)
    }
    var balanceStr by remember {
        mutableStateOf(
            when {
                initial == null -> ""
                initial.kind == AccountKind.CREDIT_CARD -> MoneyFormat.formatPlainInput(abs(initial.cachedBalanceMinor), spec)
                else -> MoneyFormat.formatPlainInput(initial.cachedBalanceMinor, spec)
            }
        )
    }
    var limitStr by remember {
        mutableStateOf(
            initial?.takeIf { it.creditLimitMinor > 0L }?.let { MoneyFormat.formatPlainInput(it.creditLimitMinor, spec) } ?: "150000"
        )
    }
    var billDayStr by remember { mutableStateOf((initial?.billingDayOfMonth ?: 18).toString()) }
    var dueDayStr by remember { mutableStateOf((initial?.dueDayOfMonth ?: 7).toString()) }

    var pendingConfirmAccount by remember { mutableStateOf<Pair<Account, Long>?>(null) }

    val parsedTargetMinor = remember(balanceStr, kind, cardIsCreditSurplus, spec, initial) {
        if (kind == AccountKind.CREDIT_CARD) {
            val mag = (MoneyFormat.parseInputToMinor(balanceStr, spec) ?: abs(initial?.cachedBalanceMinor ?: 0L)).coerceAtLeast(0L)
            if (cardIsCreditSurplus && mag > 0L) -mag else mag
        } else {
            MoneyFormat.parseInputToMinor(balanceStr, spec) ?: (initial?.cachedBalanceMinor ?: 0L)
        }
    }
    val liveDelta = if (initial != null) parsedTargetMinor - initial.cachedBalanceMinor else 0L

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (initial == null) "Add Account / Card" else "Edit ${initial.name}", modifier = Modifier.weight(1f))
                if (onArchive != null) ConfirmDeleteButton(onConfirmDelete = onArchive)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (initial == null) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SelectChip("Bank", kind == AccountKind.BANK, leading = "🏦") { kind = AccountKind.BANK; emoji = "🏦" }
                        SelectChip("Card", kind == AccountKind.CREDIT_CARD, leading = "💳") { kind = AccountKind.CREDIT_CARD; emoji = "💳" }
                        SelectChip("UPI", kind == AccountKind.UPI_WALLET, leading = "⚡") { kind = AccountKind.UPI_WALLET; emoji = "⚡" }
                        SelectChip("Cash", kind == AccountKind.CASH, leading = "💵") { kind = AccountKind.CASH; emoji = "💵" }
                    }
                }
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
                        onValueChange = { name = it.take(32) },
                        label = { Text("Name") },
                        placeholder = { Text(if (kind == AccountKind.CREDIT_CARD) "HDFC Millennia" else "SBI Bank") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (kind == AccountKind.CREDIT_CARD) {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SelectChip("You Owe", !cardIsCreditSurplus) { cardIsCreditSurplus = false }
                        SelectChip("+ Credit Balance", cardIsCreditSurplus) { cardIsCreditSurplus = true }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = balanceStr,
                        onValueChange = {
                            balanceStr = it.filter { ch ->
                                ch.isDigit() || ch == '.' || (kind != AccountKind.CREDIT_CARD && ch == '-')
                            }
                        },
                        label = {
                            Text(
                                when {
                                    kind == AccountKind.CREDIT_CARD && cardIsCreditSurplus -> "Credit balance"
                                    kind == AccountKind.CREDIT_CARD -> "Current owed"
                                    else -> "Current balance"
                                }
                            )
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1.3f)
                    )
                    OutlinedTextField(
                        value = last4,
                        onValueChange = { last4 = it.filter { ch -> ch.isDigit() }.take(4) },
                        label = { Text("Last 4") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(0.9f)
                    )
                }
                if (initial != null && liveDelta != 0L) {
                    val previewText = if (kind == AccountKind.CREDIT_CARD) {
                        val wasLabel = when {
                            initial.cachedBalanceMinor < 0L -> "+${fmtMoney(-initial.cachedBalanceMinor)} credit"
                            initial.cachedBalanceMinor > 0L -> "${fmtMoney(initial.cachedBalanceMinor)} owed"
                            else -> "${fmtMoney(0L)} settled"
                        }
                        val nextLabel = when {
                            parsedTargetMinor < 0L -> "+${fmtMoney(-parsedTargetMinor)} credit"
                            parsedTargetMinor > 0L -> "${fmtMoney(parsedTargetMinor)} owed"
                            else -> "${fmtMoney(0L)} settled"
                        }
                        "Was $wasLabel → $nextLabel"
                    } else {
                        "Was ${fmtMoney(initial.cachedBalanceMinor)} · Change: ${fmtMoney(liveDelta, showPlus = true)}"
                    }
                    Text(
                        previewText,
                        style = MaterialTheme.typography.bodySmall,
                        color = t.accentStrong
                    )
                }
                if (kind == AccountKind.CREDIT_CARD) {
                    OutlinedTextField(
                        value = limitStr,
                        onValueChange = { limitStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("Total Credit Limit (${spec.symbol.trim()})") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = billDayStr,
                            onValueChange = { billDayStr = it.filter { ch -> ch.isDigit() }.take(2) },
                            label = { Text("Statement Day") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = dueDayStr,
                            onValueChange = { dueDayStr = it.filter { ch -> ch.isDigit() }.take(2) },
                            label = { Text("Due Day") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanName = name.trim().ifBlank { if (kind == AccountKind.CREDIT_CARD) "Credit Card" else "Account" }
                    val limMinor = if (kind == AccountKind.CREDIT_CARD) (MoneyFormat.parseInputToMinor(limitStr, spec) ?: 0L) else 0L
                    val newOpenMinor = if (initial != null) {
                        initial.openingBalanceMinor + liveDelta
                    } else {
                        parsedTargetMinor
                    }
                    val updated = (initial ?: Account(name = cleanName)).copy(
                        name = cleanName,
                        kind = kind,
                        emoji = emoji.ifBlank { "🏦" },
                        last4Digits = last4,
                        openingBalanceMinor = newOpenMinor,
                        creditLimitMinor = limMinor,
                        billingDayOfMonth = if (kind == AccountKind.CREDIT_CARD) (billDayStr.toIntOrNull()?.coerceIn(1, 28) ?: 18) else null,
                        dueDayOfMonth = if (kind == AccountKind.CREDIT_CARD) (dueDayStr.toIntOrNull()?.coerceIn(1, 28) ?: 7) else null,
                        includeInLiquid = AccountKind.isLiquid(kind),
                    )
                    if (initial != null && liveDelta != 0L) {
                        pendingConfirmAccount = updated to parsedTargetMinor
                    } else {
                        onSave(updated)
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Save", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )

    pendingConfirmAccount?.let { (accToSave, newMinor) ->
        val prev = initial?.cachedBalanceMinor ?: 0L
        BalanceChangeConfirmDialog(
            entityLabel = "${accToSave.emoji} ${accToSave.name}",
            previousMinor = prev,
            newMinor = newMinor,
            isCreditCard = accToSave.kind == AccountKind.CREDIT_CARD,
            onConfirm = {
                pendingConfirmAccount = null
                onSave(accToSave)
            },
            onDismiss = { pendingConfirmAccount = null }
        )
    }
}

@Composable
private fun PayCardBillDialog(
    summary: CreditCardCycleSummary,
    liquidAccounts: List<Account>,
    onPay: (fromLiquidId: Long, amountMinor: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    val defaultPay = if (summary.statementDueMinor > 0L) summary.statementDueMinor else summary.account.cachedBalanceMinor
    var amtStr by remember { mutableStateOf(MoneyFormat.formatPlainInput(defaultPay, spec)) }
    var fromId by remember { mutableStateOf(liquidAccounts.firstOrNull()?.id ?: -1L) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = { Text("Pay ${summary.account.name} Bill") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Statement Due: ${fmtMoney(summary.statementDueMinor)} · Total Owed: ${fmtMoney(summary.account.cachedBalanceMinor)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted
                )
                OutlinedTextField(
                    value = amtStr,
                    onValueChange = { amtStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("Payment Amount (${spec.symbol.trim()})") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Pay From Bank / Wallet:", style = MaterialTheme.typography.labelMedium, color = t.textMuted)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    liquidAccounts.forEach { acc ->
                        SelectChip("${acc.emoji} ${acc.name}", fromId == acc.id) { fromId = acc.id }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val minor = MoneyFormat.parseInputToMinor(amtStr, spec) ?: 0L
                    if (minor > 0L && fromId > 0L) onPay(fromId, minor)
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Record Bill Payment", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun FundEditorDialog(
    initial: VirtualFund?,
    onSave: (VirtualFund) -> Unit,
    onArchive: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var fundType by remember { mutableStateOf(initial?.fundType ?: FundType.GOAL) }
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var emoji by remember { mutableStateOf(initial?.emoji ?: "🎯") }
    var colorIdx by remember { mutableIntStateOf(initial?.colorIndex ?: 3) }
    var reservedStr by remember {
        mutableStateOf(initial?.let { MoneyFormat.formatPlainInput(it.allocatedMinor, spec) }.orEmpty())
    }
    var targetStr by remember {
        mutableStateOf(initial?.targetMinor?.let { MoneyFormat.formatPlainInput(it, spec) }.orEmpty())
    }
    var runwayMonthsStr by remember { mutableStateOf((initial?.targetRunwayMonths ?: 6f).toInt().toString()) }

    var pendingConfirmFund by remember { mutableStateOf<Pair<VirtualFund, Long>?>(null) }
    val parsedReserved = remember(reservedStr, spec, initial) {
        (MoneyFormat.parseInputToMinor(reservedStr, spec) ?: (initial?.allocatedMinor ?: 0L)).coerceAtLeast(0L)
    }
    val liveDelta = if (initial != null) parsedReserved - initial.allocatedMinor else 0L

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (initial == null) "New Purpose Fund" else "Edit ${initial.name}", modifier = Modifier.weight(1f))
                if (onArchive != null) ConfirmDeleteButton(onConfirmDelete = onArchive)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectChip("Goal Fund", fundType == FundType.GOAL, leading = "🎯") { fundType = FundType.GOAL; if (initial == null) emoji = "🎯" }
                    SelectChip("Emergency", fundType == FundType.EMERGENCY, leading = "🛡️") { fundType = FundType.EMERGENCY; if (initial == null) emoji = "🛡️" }
                }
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
                        onValueChange = { name = it.take(32) },
                        label = { Text("Fund name") },
                        placeholder = { Text("Goa Trip, Laptop...") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = reservedStr,
                    onValueChange = { reservedStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text(if (initial == null) "Starting reserved amount (${spec.symbol.trim()})" else "Current reserved amount (${spec.symbol.trim()})") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
                if (initial != null && liveDelta != 0L) {
                    Text(
                        "Was ${fmtMoney(initial.allocatedMinor)} · Change: ${fmtMoney(liveDelta, showPlus = true)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = t.accentStrong
                    )
                }
                if (fundType == FundType.EMERGENCY) {
                    OutlinedTextField(
                        value = runwayMonthsStr,
                        onValueChange = { runwayMonthsStr = it.filter { ch -> ch.isDigit() }.take(2) },
                        label = { Text("Target Runway (Months of essentials)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    OutlinedTextField(
                        value = targetStr,
                        onValueChange = { targetStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("Target Goal Amount (${spec.symbol.trim()})") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (1..6).forEach { idx ->
                        val c = Palette.vivid[idx]
                        Box(
                            Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(c)
                                .border(if (colorIdx == idx) 2.5.dp else 0.dp, t.text, CircleShape)
                                .clickable { colorIdx = idx }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanName = name.trim().ifBlank { if (fundType == FundType.EMERGENCY) "Emergency Fund" else "Goal Fund" }
                    val newOpenMinor = if (initial != null) {
                        initial.openingAllocatedMinor + liveDelta
                    } else {
                        parsedReserved
                    }
                    val updated = (initial ?: VirtualFund(name = cleanName)).copy(
                        name = cleanName,
                        fundType = fundType,
                        emoji = emoji.ifBlank { "🎯" },
                        colorIndex = colorIdx,
                        openingAllocatedMinor = newOpenMinor,
                        targetMinor = if (fundType == FundType.EMERGENCY) null else MoneyFormat.parseInputToMinor(targetStr, spec),
                        targetRunwayMonths = (runwayMonthsStr.toFloatOrNull() ?: 6f).coerceIn(1f, 36f),
                    )
                    if (initial != null && liveDelta != 0L) {
                        pendingConfirmFund = updated to parsedReserved
                    } else {
                        onSave(updated)
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Save", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )

    pendingConfirmFund?.let { (fundToSave, newMinor) ->
        BalanceChangeConfirmDialog(
            entityLabel = "${fundToSave.emoji} ${fundToSave.name}",
            previousMinor = initial?.allocatedMinor ?: 0L,
            newMinor = newMinor,
            onConfirm = {
                pendingConfirmFund = null
                onSave(fundToSave)
            },
            onDismiss = { pendingConfirmFund = null }
        )
    }
}

@Composable
private fun FundQuickAdjustDialog(
    fund: VirtualFund,
    onConfirm: (amountMinor: Long, isAllocate: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var isAlloc by remember { mutableStateOf(true) }
    var amtStr by remember { mutableStateOf("") }
    val parsedMinor = MoneyFormat.parseInputToMinor(amtStr, spec) ?: 0L
    val maxRelease = fund.allocatedMinor.coerceAtLeast(0L)
    val exceedsRelease = !isAlloc && parsedMinor > maxRelease

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = { Text("${fund.emoji} ${fund.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Current reserved: ${fmtMoney(fund.allocatedMinor)}", style = MaterialTheme.typography.bodySmall, color = t.textMuted)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SelectChip("+ Add to Fund", isAlloc) { isAlloc = true }
                    SelectChip("− Release to Unallocated", !isAlloc) { isAlloc = false }
                }
                OutlinedTextField(
                    value = amtStr,
                    onValueChange = { amtStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("Amount (${spec.symbol.trim()})") },
                    isError = exceedsRelease,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
                if (exceedsRelease) {
                    Text(
                        "Cannot release more than ${fmtMoney(maxRelease)} reserved in this fund.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.danger
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = parsedMinor > 0L && !exceedsRelease,
                onClick = { onConfirm(parsedMinor, isAlloc) },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Confirm", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun InvestmentEditorDialog(
    initial: Investment?,
    onSave: (Investment) -> Unit,
    onArchive: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var assetClass by remember { mutableStateOf(initial?.assetClass ?: AssetClass.MUTUAL_FUND) }
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var emoji by remember { mutableStateOf(initial?.emoji ?: "📈") }
    var prinStr by remember {
        mutableStateOf(initial?.let { MoneyFormat.formatPlainInput(it.investedPrincipalMinor, spec) }.orEmpty())
    }

    var pendingConfirmInv by remember { mutableStateOf<Pair<Investment, Long>?>(null) }
    val parsedPrin = remember(prinStr, spec, initial) {
        (MoneyFormat.parseInputToMinor(prinStr, spec) ?: (initial?.investedPrincipalMinor ?: 0L)).coerceAtLeast(0L)
    }
    val liveDelta = if (initial != null) parsedPrin - initial.investedPrincipalMinor else 0L

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (initial == null) "New Investment" else "Edit ${initial.name}", modifier = Modifier.weight(1f))
                if (onArchive != null) ConfirmDeleteButton(onConfirmDelete = onArchive)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssetClass.all.forEach { ac ->
                        SelectChip(AssetClass.label(ac), assetClass == ac) {
                            assetClass = ac
                            if (initial == null) emoji = AssetClass.defaultEmoji(ac)
                        }
                    }
                }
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
                        onValueChange = { name = it.take(36) },
                        label = { Text("Asset name") },
                        placeholder = { Text("Nifty 50 SIP, Gold...") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = prinStr,
                    onValueChange = { prinStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = {
                        Text(
                            if (initial == null) "Existing Invested Principal (${spec.symbol.trim()}, optional)"
                            else "Total Invested Principal (${spec.symbol.trim()})"
                        )
                    },
                    placeholder = { Text("0") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
                if (initial != null && liveDelta != 0L) {
                    Text(
                        "Was ${fmtMoney(initial.investedPrincipalMinor)} · Change: ${fmtMoney(liveDelta, showPlus = true)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = t.accentStrong
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanName = name.trim().ifBlank { AssetClass.label(assetClass) }
                    val newOpenPrin = if (initial != null) (initial.openingInvestedMinor + liveDelta) else parsedPrin
                    val updated = (initial ?: Investment(name = cleanName)).copy(
                        name = cleanName,
                        assetClass = assetClass,
                        emoji = emoji.ifBlank { "📈" },
                        openingInvestedMinor = newOpenPrin,
                    )
                    if (initial != null && liveDelta != 0L) {
                        pendingConfirmInv = updated to parsedPrin
                    } else {
                        onSave(updated)
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Save", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )

    pendingConfirmInv?.let { (invToSave, newMinor) ->
        BalanceChangeConfirmDialog(
            entityLabel = "${invToSave.emoji} ${invToSave.name} Principal",
            previousMinor = initial?.investedPrincipalMinor ?: 0L,
            newMinor = newMinor,
            onConfirm = {
                pendingConfirmInv = null
                onSave(invToSave)
            },
            onDismiss = { pendingConfirmInv = null }
        )
    }
}

@Composable
private fun EmiLoanEditorDialog(
    initial: EmiLoan?,
    cardAccounts: List<Account>,
    onSave: (EmiLoan) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var kind by remember { mutableStateOf(initial?.kind ?: if (cardAccounts.isNotEmpty()) "CARD_EMI" else "STANDALONE_LOAN") }
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var cardId by remember { mutableStateOf(initial?.linkedCardAccountId ?: cardAccounts.firstOrNull()?.id) }
    var principalStr by remember { mutableStateOf(initial?.let { MoneyFormat.formatPlainInput(it.principalMinor, spec) }.orEmpty()) }
    var monthlyStr by remember { mutableStateOf(initial?.let { MoneyFormat.formatPlainInput(it.monthlyInstallmentMinor, spec) }.orEmpty()) }
    var totalMonthsStr by remember { mutableStateOf((initial?.totalMonths ?: 6).toString()) }
    var paidMonthsStr by remember { mutableStateOf((initial?.initialPaidMonths ?: 0).toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (initial == null) "Add EMI / Loan" else "Edit ${initial.title}", modifier = Modifier.weight(1f))
                if (onDelete != null) ConfirmDeleteButton(onConfirmDelete = onDelete)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (cardAccounts.isNotEmpty()) {
                        SelectChip("💳 Card EMI", kind == "CARD_EMI") { kind = "CARD_EMI" }
                    }
                    SelectChip("🏦 Standalone Loan", kind == "STANDALONE_LOAN") { kind = "STANDALONE_LOAN" }
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it.take(36) },
                    label = { Text("Item / Loan title") },
                    placeholder = { Text("Monitor EMI, Bike Loan...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (kind == "CARD_EMI" && cardAccounts.isNotEmpty()) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        cardAccounts.forEach { c ->
                            SelectChip(c.name, cardId == c.id) { cardId = c.id }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = principalStr,
                        onValueChange = { principalStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("Total Principal") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = monthlyStr,
                        onValueChange = { monthlyStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("Monthly EMI") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = totalMonthsStr,
                        onValueChange = { totalMonthsStr = it.filter { ch -> ch.isDigit() }.take(3) },
                        label = { Text("Total Months") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = paidMonthsStr,
                        onValueChange = { paidMonthsStr = it.filter { ch -> ch.isDigit() }.take(3) },
                        label = { Text("Already Paid") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val prin = MoneyFormat.parseInputToMinor(principalStr, spec) ?: return@Button
                    val totalM = (totalMonthsStr.toIntOrNull() ?: 6).coerceAtLeast(1)
                    val initPaid = (paidMonthsStr.toIntOrNull() ?: 0).coerceIn(0, totalM)
                    val monthly = MoneyFormat.parseInputToMinor(monthlyStr, spec) ?: (prin / totalM)
                    onSave(
                        (initial ?: EmiLoan(
                            title = title.ifBlank { "EMI Plan" },
                            principalMinor = prin,
                            remainingPrincipalMinor = prin,
                            monthlyInstallmentMinor = monthly,
                            totalMonths = totalM,
                            nextDueEpochDay = Dates.todayEpochDay() + 15L,
                        )).copy(
                            title = title.trim().ifBlank { "EMI Plan" },
                            kind = kind,
                            linkedCardAccountId = if (kind == "CARD_EMI") cardId else null,
                            principalMinor = prin,
                            monthlyInstallmentMinor = monthly,
                            totalMonths = totalM,
                            initialPaidMonths = initPaid,
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Save", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun ConfirmEmiInstallmentDialog(
    loan: EmiLoan,
    accounts: List<Account>,
    liquidAccounts: List<Account>,
    onConfirm: (accountId: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val selectableAccounts = remember(loan, accounts, liquidAccounts) {
        if (loan.kind == "CARD_EMI") {
            val linked = accounts.filter { it.id == loan.linkedCardAccountId }
            linked.ifEmpty { accounts.filter { it.kind == AccountKind.CREDIT_CARD }.ifEmpty { accounts } }
        } else {
            liquidAccounts.ifEmpty { accounts }
        }
    }
    var selectedAccId by remember(selectableAccounts) {
        mutableStateOf(loan.linkedCardAccountId ?: selectableAccounts.firstOrNull()?.id ?: -1L)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = { Text("Log ${loan.title} EMI?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Installment #${loan.paidMonths + 1} of ${loan.totalMonths} · ${fmtMoney(loan.monthlyInstallmentMinor)}",
                    style = MaterialTheme.typography.titleSmall,
                    color = t.text
                )
                Text(
                    if (loan.kind == "CARD_EMI") "Billed to Credit Card:" else "Pay from Bank / Wallet:",
                    style = MaterialTheme.typography.labelMedium,
                    color = t.textMuted
                )
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    selectableAccounts.forEach { acc ->
                        SelectChip("${acc.emoji} ${acc.name}", selectedAccId == acc.id) { selectedAccId = acc.id }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = selectedAccId > 0L,
                onClick = { onConfirm(selectedAccId) },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Log Installment", color = Color.White) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun PersonEditorDialog(
    initial: Person?,
    onSave: (Person) -> Unit,
    onArchive: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var emoji by remember { mutableStateOf(initial?.emoji ?: "🤝") }
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    // 0 = Settled, 1 = Owes me (+), -1 = I owe (−)
    var dir by remember {
        mutableIntStateOf(
            when {
                (initial?.netBalanceMinor ?: 0L) > 0L -> 1
                (initial?.netBalanceMinor ?: 0L) < 0L -> -1
                else -> 0
            }
        )
    }
    var amtStr by remember {
        mutableStateOf(
            initial?.takeIf { it.netBalanceMinor != 0L }?.let { MoneyFormat.formatPlainInput(abs(it.netBalanceMinor), spec) }.orEmpty()
        )
    }

    var pendingConfirmPerson by remember { mutableStateOf<Pair<Person, Long>?>(null) }

    val parsedTargetNet = remember(dir, amtStr, spec) {
        if (dir == 0) 0L else {
            val mag = (MoneyFormat.parseInputToMinor(amtStr, spec) ?: 0L).coerceAtLeast(0L)
            if (dir > 0) mag else -mag
        }
    }
    val liveDelta = if (initial != null) parsedTargetNet - initial.netBalanceMinor else 0L

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (initial == null) "Add Person" else "Edit ${initial.name}", modifier = Modifier.weight(1f))
                if (onArchive != null) ConfirmDeleteButton(onConfirmDelete = onArchive)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                        onValueChange = { name = it.take(32) },
                        label = { Text("Name") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Text(
                    if (initial == null) "Starting IOU Balance (optional):" else "Current IOU Balance:",
                    style = MaterialTheme.typography.labelMedium,
                    color = t.textMuted
                )
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SelectChip("Settled", dir == 0) { dir = 0; amtStr = "" }
                    SelectChip("Owes me", dir == 1) { dir = 1 }
                    SelectChip("I owe", dir == -1) { dir = -1 }
                }
                if (dir != 0) {
                    OutlinedTextField(
                        value = amtStr,
                        onValueChange = { amtStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text(if (dir > 0) "Amount they owe you (${spec.symbol.trim()})" else "Amount you owe (${spec.symbol.trim()})") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (initial != null && liveDelta != 0L) {
                    Text(
                        "Direct adjustment: ${fmtMoney(liveDelta, showPlus = true)} (prefer Settle button for real bank payments)",
                        style = MaterialTheme.typography.bodySmall,
                        color = t.accentStrong
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank(),
                onClick = {
                    val cleanName = name.trim()
                    val newOpenNet = if (initial != null) (initial.openingNetMinor + liveDelta) else parsedTargetNet
                    val updated = (initial ?: Person(name = cleanName)).copy(
                        name = cleanName,
                        emoji = emoji.ifBlank { "🤝" },
                        openingNetMinor = newOpenNet,
                    )
                    if (initial != null && liveDelta != 0L) {
                        pendingConfirmPerson = updated to parsedTargetNet
                    } else {
                        onSave(updated)
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text(if (initial == null) "Add" else "Save", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )

    pendingConfirmPerson?.let { (personToSave, newNet) ->
        BalanceChangeConfirmDialog(
            entityLabel = "${personToSave.emoji} ${personToSave.name}",
            previousMinor = initial?.netBalanceMinor ?: 0L,
            newMinor = newNet,
            onConfirm = {
                pendingConfirmPerson = null
                onSave(personToSave)
            },
            onDismiss = { pendingConfirmPerson = null }
        )
    }
}

@Composable
private fun SettlePersonDialog(
    person: Person,
    liquidAccounts: List<Account>,
    onSettle: (accountId: Long, amountMinor: Long, theyPayYou: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    val theyOwe = person.netBalanceMinor > 0L
    val maxOwed = abs(person.netBalanceMinor)
    var amtStr by remember { mutableStateOf(MoneyFormat.formatPlainInput(maxOwed, spec)) }
    var accId by remember { mutableStateOf(liquidAccounts.firstOrNull()?.id ?: -1L) }

    val parsedMinor = MoneyFormat.parseInputToMinor(amtStr, spec) ?: 0L
    val exceedsOwed = parsedMinor > maxOwed

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = { Text("Settle with ${person.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (theyOwe) "${person.name} owes you ${fmtMoney(person.netBalanceMinor)}"
                    else "You owe ${person.name} ${fmtMoney(-person.netBalanceMinor)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted
                )
                OutlinedTextField(
                    value = amtStr,
                    onValueChange = { amtStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("Settlement Amount (${spec.symbol.trim()})") },
                    isError = exceedsOwed,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
                if (exceedsOwed) {
                    Text(
                        "Cannot exceed ${fmtMoney(maxOwed)} owed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.danger
                    )
                }
                Text(
                    if (theyOwe) "Receive into Bank / Wallet:" else "Pay from Bank / Wallet:",
                    style = MaterialTheme.typography.labelMedium,
                    color = t.textMuted
                )
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    liquidAccounts.forEach { a ->
                        SelectChip("${a.emoji} ${a.name}", accId == a.id) { accId = a.id }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = parsedMinor > 0L && !exceedsOwed && accId > 0L,
                onClick = { onSettle(accId, parsedMinor, theyOwe) },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Record Settlement", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
