package com.lokesh.tally.ui.screens

import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.SessionTabState
import com.lokesh.tally.ui.components.*
import com.lokesh.tally.ui.theme.LocalCurrencySpec
import com.lokesh.tally.ui.theme.Palette
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.CurrencySpec
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.MoneyFormat
import com.lokesh.tally.util.ParsedTitleTags
import com.lokesh.tally.util.TitleTagParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale

private val ledgerWhitespaceRegex = Regex("""\s+""")

private data class DayLedgerGroup(
    val epochDay: Long,
    val items: List<EntryWithItems>,
    val dayIncome: Long,
    val daySpend: Long,
    val dayRefundSurplus: Long,
)

private data class LedgerDerivedState(
    val distinctPlaces: List<String> = emptyList(),
    val distinctPeople: List<String> = emptyList(),
    val dayActivity: Map<Long, DayActivity> = emptyMap(),
    val filtered: List<EntryWithItems> = emptyList(),
    val dayGroups: List<DayLedgerGroup> = emptyList(),
    val filterNetIn: Long = 0L,
    val filterNetRefundSurplus: Long = 0L,
    val filterNetSpent: Long = 0L,
)

internal sealed interface AmountQuery {
    data class Exact(val minor: Long, val toleranceMinor: Long) : AmountQuery
    data class Range(val minMinor: Long, val maxMinor: Long) : AmountQuery
}

internal fun parseAmountQuery(raw: String, spec: CurrencySpec): AmountQuery? {
    val q = raw.trim().replace(",", "").replace(spec.symbol, "").trim()
    if (q.isEmpty()) return null

    if (q.contains("..")) {
        val parts = q.split("..")
        if (parts.size == 2) {
            val lo = MoneyFormat.parseInputToMinor(parts[0], spec) ?: 0L
            val hi = MoneyFormat.parseInputToMinor(parts[1], spec) ?: Long.MAX_VALUE
            return AmountQuery.Range(minOf(lo, hi), maxOf(lo, hi))
        }
    }
    if (q.startsWith(">=") || q.startsWith(">")) {
        val num = q.trimStart('>', '=').trim()
        val lo = MoneyFormat.parseInputToMinor(num, spec) ?: return null
        return AmountQuery.Range(lo, Long.MAX_VALUE)
    }
    if (q.startsWith("<=") || q.startsWith("<")) {
        val num = q.trimStart('<', '=').trim()
        val hi = MoneyFormat.parseInputToMinor(num, spec) ?: return null
        return AmountQuery.Range(0L, hi)
    }
    val exact = MoneyFormat.parseInputToMinor(q, spec) ?: return null
    // Match both exact minor amount and major unit with paise (e.g. searching "1499" matches 1499.00..1499.99)
    val tol = if (q.contains('.')) 0L else (spec.scaleFactor - 1L).coerceAtLeast(0L)
    return AmountQuery.Exact(exact, tol)
}

private enum class LedgerTypeFilter(val chipLabel: String, val menuLabel: String) {
    ALL("Type", "All Types"),
    EXPENSE("Expenses", "Expenses"),
    INCOME("Income", "Income"),
    INVEST("Invest", "Investments"),
    TRANSFERS("Transfers", "Transfers & Bills"),
    SPLITS_AND_IOUS("Splits & IOUs", "Splits & IOUs"),
}

private data class DayActivity(
    val hasExpense: Boolean = false,
    val hasIncome: Boolean = false,
    val hasOther: Boolean = false,
)

@Composable
fun LedgerScreen(
    sessionUi: SessionTabState? = null,
    entries: List<EntryWithItems>,
    accounts: List<Account>,
    categories: List<Category>,
    streams: List<IncomeStream>,
    funds: List<VirtualFund>,
    investments: List<Investment>,
    people: List<Person>,
    timelines: List<TimelineEvent> = emptyList(),
    knownPeopleLower: Set<String> = emptySet(),
    autoFocusSearch: Boolean = false,
    onCloseOverlayIfSearch: (() -> Unit)? = null,
    onOpenTimelineDetail: (Long) -> Unit = {},
    onOpenTimelinesManager: () -> Unit = {},
    onOpenEntry: (EntryWithItems) -> Unit,
    onDeleteEntry: (EntryWithItems) -> Unit,
    onPreviewReceipt: (String) -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    val backing = remember(sessionUi) { sessionUi ?: SessionTabState() }

    val query = backing.ledgerQuery
    val monthExpanded = backing.ledgerMonthExpanded
    val selectedEpochDay = backing.ledgerSelectedEpochDay
    val filterByDateMode = backing.ledgerFilterDateMode // 0=All History, 1=Selected Month, 2=Selected Day
    val onlyPinnedWarranty = backing.ledgerOnlyStarred
    val onlyWithReceipt = backing.ledgerOnlyReceipts
    val selectedAccountFilter = backing.ledgerAccountFilter
    var showAccountFilterMenu by remember { mutableStateOf(false) }
    val selectedPlaceFilter = backing.ledgerPlaceFilter
    var showPlaceFilterMenu by remember { mutableStateOf(false) }
    val selectedPersonFilter = backing.ledgerPersonFilter
    var showPersonFilterMenu by remember { mutableStateOf(false) }
    val selectedTimelineFilter = backing.ledgerTimelineFilter
    var showTimelineFilterMenu by remember { mutableStateOf(false) }
    val selectedTypeFilter = LedgerTypeFilter.entries.getOrElse(backing.ledgerTypeFilterOrdinal) { LedgerTypeFilter.ALL }
    var showTypeFilterMenu by remember { mutableStateOf(false) }

    val listState = rememberLazyListState()
    var lastHandledScrollTrigger by remember { mutableIntStateOf(backing.ledgerScrollTopTrigger) }
    LaunchedEffect(backing.ledgerScrollTopTrigger) {
        if (backing.ledgerScrollTopTrigger != lastHandledScrollTrigger) {
            lastHandledScrollTrigger = backing.ledgerScrollTopTrigger
            listState.animateScrollToItem(0)
        }
    }

    val searchFocusRequester = remember { FocusRequester() }
    LaunchedEffect(autoFocusSearch) {
        if (autoFocusSearch) {
            searchFocusRequester.requestFocus()
        }
    }

    val selectedDate = remember(selectedEpochDay) { LocalDate.ofEpochDay(selectedEpochDay) }
    val viewingMonth = backing.ledgerViewingMonth

    val accountsById = remember(accounts) { accounts.associateBy { it.id } }
    val categoriesById = remember(categories) { categories.associateBy { it.id } }
    val streamsById = remember(streams) { streams.associateBy { it.id } }
    val fundsById = remember(funds) { funds.associateBy { it.id } }
    val investmentsById = remember(investments) { investments.associateBy { it.id } }
    val peopleById = remember(people) { people.associateBy { it.id } }
    val timelinesById = remember(timelines) { timelines.associateBy { it.id } }

    var debouncedQuery by remember { mutableStateOf(query) }
    LaunchedEffect(query) {
        if (query.isEmpty()) {
            debouncedQuery = ""
        } else {
            delay(180L)
            debouncedQuery = query
        }
    }

    val derived by produceState(
        initialValue = LedgerDerivedState(),
        entries, debouncedQuery, filterByDateMode, selectedEpochDay, viewingMonth,
        onlyPinnedWarranty, onlyWithReceipt, selectedAccountFilter, selectedPlaceFilter, selectedPersonFilter,
        selectedTimelineFilter, selectedTypeFilter, knownPeopleLower, people,
        accountsById, categoriesById, streamsById, fundsById, investmentsById, peopleById, timelinesById, spec,
    ) {
        value = withContext(Dispatchers.Default) {
            val parsedTagsByEntryId = HashMap<Long, ParsedTitleTags>(entries.size)
            val placeCounts = LinkedHashMap<String, Pair<String, Int>>()
            val peopleCounts = LinkedHashMap<String, Pair<String, Int>>()
            fun bumpPerson(rawName: String, weight: Int) {
                val n = rawName.trim()
                if (n.isEmpty()) return
                val key = n.lowercase(Locale.ROOT)
                val prev = peopleCounts[key]
                peopleCounts[key] = (prev?.first ?: n) to ((prev?.second ?: 0) + weight)
            }
            people.forEach { bumpPerson(it.name, 0) }
            val dayActivityMap = HashMap<Long, DayActivity>()

            for (item in entries) {
                val e = item.entry
                val tags = TitleTagParser.extractForEntry(
                    entryType = e.type,
                    rawTitle = e.title,
                    fallbackMerchant = e.merchantOrPerson,
                    knownPeopleLower = knownPeopleLower,
                )
                parsedTagsByEntryId[e.id] = tags
                val p = tags.place.trim()
                if (p.isNotEmpty()) {
                    val key = p.lowercase(Locale.ROOT)
                    val prev = placeCounts[key]
                    placeCounts[key] = (prev?.first ?: p) to ((prev?.second ?: 0) + 1)
                }
                e.personId?.let { peopleById[it]?.name }?.let { bumpPerson(it, 1) }
                item.splits.forEach { sp -> peopleById[sp.personId]?.name?.let { bumpPerson(it, 1) } }
                tags.people.forEach { bumpPerson(it, 1) }

                val d = e.epochDay
                val cur = dayActivityMap[d] ?: DayActivity()
                val isRefund = com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)
                val isExp = e.type == EntryType.EXPENSE
                val isInc = e.type == EntryType.INCOME && !isRefund
                dayActivityMap[d] = DayActivity(
                    hasExpense = cur.hasExpense || isExp,
                    hasIncome = cur.hasIncome || isInc,
                    hasOther = cur.hasOther || (!isExp && !isInc),
                )
            }

            val distinctPlaces = placeCounts.values
                .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase(Locale.ROOT) })
                .map { it.first }
            val distinctPeople = peopleCounts.values
                .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase(Locale.ROOT) })
                .map { it.first }

            val trimmed = debouncedQuery.trim()
            val amtQuery = parseAmountQuery(trimmed, spec)
            val tokens = if (trimmed.isNotEmpty()) {
                trimmed.lowercase(Locale.ROOT).split(ledgerWhitespaceRegex).filter { it.isNotBlank() }
            } else emptyList()

            fun matchesAmount(minor: Long, q: AmountQuery): Boolean = when (q) {
                is AmountQuery.Exact -> minor in q.minor..(q.minor + q.toleranceMinor)
                is AmountQuery.Range -> minor in q.minMinor..q.maxMinor
            }

            val monthStart = viewingMonth.atDay(1).toEpochDay()
            val monthEnd = viewingMonth.atEndOfMonth().toEpochDay()

            val filteredList = entries.filter { item ->
                val e = item.entry
                if (onlyPinnedWarranty && !e.pinned) return@filter false
                if (onlyWithReceipt && e.attachmentPath.isNullOrBlank()) return@filter false
                if (selectedAccountFilter != null && e.accountId != selectedAccountFilter && e.targetAccountId != selectedAccountFilter) {
                    return@filter false
                }
                val parsedTags = parsedTagsByEntryId[e.id]
                if (selectedPlaceFilter != null) {
                    val entryPlace = parsedTags?.place.orEmpty()
                    if (!entryPlace.equals(selectedPlaceFilter, ignoreCase = true)) return@filter false
                }
                if (selectedPersonFilter != null) {
                    val matchesEntityPerson = e.personId?.let { peopleById[it]?.name }?.equals(selectedPersonFilter, ignoreCase = true) == true
                    val matchesSplitPerson = item.splits.any { sp -> peopleById[sp.personId]?.name?.equals(selectedPersonFilter, ignoreCase = true) == true }
                    val matchesInlinePerson = parsedTags?.people?.any { it.equals(selectedPersonFilter, ignoreCase = true) } == true
                    if (!matchesEntityPerson && !matchesSplitPerson && !matchesInlinePerson) return@filter false
                }
                if (selectedTimelineFilter != null && e.timelineId != selectedTimelineFilter) {
                    return@filter false
                }
                val isRefund = com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)
                when (selectedTypeFilter) {
                    LedgerTypeFilter.ALL -> Unit
                    LedgerTypeFilter.EXPENSE -> if (e.type != EntryType.EXPENSE && !isRefund) return@filter false
                    LedgerTypeFilter.INCOME -> if (e.type != EntryType.INCOME || isRefund) return@filter false
                    LedgerTypeFilter.INVEST -> if (e.type != EntryType.INVEST_BUY && e.type != EntryType.INVEST_SELL) return@filter false
                    LedgerTypeFilter.TRANSFERS -> if (e.type != EntryType.CARD_BILL_PAYMENT && e.type != EntryType.ACCOUNT_TRANSFER && e.type != EntryType.FUND_ALLOCATION && e.type != EntryType.FUND_RELEASE && e.type != EntryType.LOAN_EMI_PAYMENT) return@filter false
                    LedgerTypeFilter.SPLITS_AND_IOUS -> {
                        val isSplitOrIou = e.splitRecoverableMinor > 0L ||
                            item.splits.isNotEmpty() ||
                            e.type == EntryType.IOU_LEND ||
                            e.type == EntryType.IOU_BORROW ||
                            e.type == EntryType.IOU_SETTLE_IN ||
                            e.type == EntryType.IOU_SETTLE_OUT
                        if (!isSplitOrIou) return@filter false
                    }
                }
                when (filterByDateMode) {
                    1 -> if (e.epochDay !in monthStart..monthEnd) return@filter false
                    2 -> if (e.epochDay != selectedEpochDay) return@filter false
                }
                if (trimmed.isNotEmpty()) {
                    val catName = e.categoryId?.let { categoriesById[it]?.name?.lowercase(Locale.ROOT) }.orEmpty()
                    val accName = e.accountId?.let { accountsById[it]?.name?.lowercase(Locale.ROOT) }.orEmpty()
                    val targetAccName = e.targetAccountId?.let { accountsById[it]?.name?.lowercase(Locale.ROOT) }.orEmpty()
                    val stName = e.incomeStreamId?.let { streamsById[it]?.name?.lowercase(Locale.ROOT) }.orEmpty()
                    val fnName = e.virtualFundId?.let { fundsById[it]?.name?.lowercase(Locale.ROOT) }.orEmpty()
                    val invName = e.investmentId?.let { investmentsById[it]?.name?.lowercase(Locale.ROOT) }.orEmpty()
                    val personName = e.personId?.let { peopleById[it]?.name?.lowercase(Locale.ROOT) }.orEmpty()
                    val worthLabel = when (e.worthItTag) {
                        WorthItTag.WORTH_IT -> "worth it"
                        WorthItTag.IMPULSE -> "impulse"
                        else -> ""
                    }
                    val placeLower = parsedTags?.place?.lowercase(Locale.ROOT).orEmpty()
                    val placeSearchTokens = if (placeLower.isNotBlank()) "@$placeLower @${placeLower.replace(" ", "")}" else ""
                    val allEntryPeople = buildList {
                        if (personName.isNotBlank()) add(personName)
                        item.splits.forEach { sp -> peopleById[sp.personId]?.name?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let(::add) }
                        parsedTags?.people?.forEach { add(it.lowercase(Locale.ROOT)) }
                    }
                    val peopleSearchTokens = allEntryPeople.joinToString(" ") { p -> "$p w/$p w/${p.replace(" ", "")}" }
                    val refundToken = if (isRefund) "refund" else ""
                    val tripName = e.timelineId?.let { timelinesById[it]?.name?.lowercase(Locale.ROOT) }.orEmpty()
                    val hay = "${e.searchableText} $catName $accName $targetAccName $stName $fnName $invName $worthLabel $refundToken $tripName $placeSearchTokens $peopleSearchTokens"
                    val matchesText = tokens.isNotEmpty() && tokens.all { hay.contains(it) }

                    val matchesAmt = if (amtQuery != null) {
                        matchesAmount(e.amountMinor, amtQuery) ||
                            matchesAmount(e.baseAmountMinor, amtQuery) ||
                            (e.type == EntryType.EXPENSE && e.splitRecoverableMinor > 0L && matchesAmount(e.personalExpenseMinor, amtQuery)) ||
                            item.items.any { li -> matchesAmount(li.amountMinor, amtQuery) } ||
                            item.splits.any { sp -> matchesAmount(sp.amountMinor, amtQuery) }
                    } else false

                    if (!matchesAmt && !matchesText) return@filter false
                }
                true
            }

            var grossSpentAll = 0L
            var refundsAll = 0L
            var netInAll = 0L
            val byDay = LinkedHashMap<Long, MutableList<EntryWithItems>>()
            for (ew in filteredList) {
                val e = ew.entry
                val isRef = com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)
                when {
                    e.type == EntryType.EXPENSE -> grossSpentAll += e.personalExpenseMinor
                    isRef -> refundsAll += e.baseAmountMinor
                    e.type == EntryType.INCOME -> netInAll += e.baseAmountMinor
                }
                byDay.getOrPut(e.epochDay) { ArrayList() }.add(ew)
            }
            val dayGroups = byDay.entries
                .sortedByDescending { it.key }
                .map { (dayEpoch, dayItems) ->
                    var dGross = 0L
                    var dRef = 0L
                    var dInc = 0L
                    for (ew in dayItems) {
                        val e = ew.entry
                        val isRef = com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)
                        when {
                            e.type == EntryType.EXPENSE -> dGross += e.personalExpenseMinor
                            isRef -> dRef += e.baseAmountMinor
                            e.type == EntryType.INCOME -> dInc += e.baseAmountMinor
                        }
                    }
                    DayLedgerGroup(
                        epochDay = dayEpoch,
                        items = dayItems,
                        dayIncome = dInc,
                        daySpend = (dGross - dRef).coerceAtLeast(0L),
                        dayRefundSurplus = (dRef - dGross).coerceAtLeast(0L),
                    )
                }

            LedgerDerivedState(
                distinctPlaces = distinctPlaces,
                distinctPeople = distinctPeople,
                dayActivity = dayActivityMap,
                filtered = filteredList,
                dayGroups = dayGroups,
                filterNetIn = netInAll,
                filterNetRefundSurplus = (refundsAll - grossSpentAll).coerceAtLeast(0L),
                filterNetSpent = (grossSpentAll - refundsAll).coerceAtLeast(0L),
            )
        }
    }

    val distinctPlaces = derived.distinctPlaces
    val distinctPeople = derived.distinctPeople
    val dayActivity = derived.dayActivity
    val filtered = derived.filtered
    val dayGroups = derived.dayGroups
    val hasAnyStarred = remember(entries) { entries.any { it.entry.pinned } }
    val hasAnyReceipts = remember(entries) { entries.any { !it.entry.attachmentPath.isNullOrBlank() } }
    val hasActiveLedgerFilter = filterByDateMode != 0 ||
        selectedTypeFilter != LedgerTypeFilter.ALL ||
        selectedAccountFilter != null ||
        selectedPlaceFilter != null ||
        selectedPersonFilter != null ||
        selectedTimelineFilter != null ||
        onlyPinnedWarranty ||
        onlyWithReceipt

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
        contentPadding = tallyMainTabPadding(isFullScreenOverlay = onCloseOverlayIfSearch != null)
    ) {
        // Header + Search Bar
        item(key = "search_header") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (onCloseOverlayIfSearch != null) {
                    IconButton(onClick = onCloseOverlayIfSearch) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = t.text)
                    }
                } else {
                    Text("Ledger", style = MaterialTheme.typography.headlineLarge, color = t.text, modifier = Modifier.weight(1f))
                }
            }
            Spacer(Modifier.height(10.dp))

            // Rounded Pill Search Bar (Exact Mockup #3!)
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .clip(RoundedCornerShape(50))
                    .background(t.card)
                    .border(1.dp, t.divider, RoundedCornerShape(50))
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Search, null, tint = t.textMuted, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text(
                            "Search amount (1499, >500), @place, w/name...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = t.textFaint,
                            maxLines = 1
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { backing.ledgerQuery = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = t.text),
                        cursorBrush = SolidColor(t.accentStrong),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(searchFocusRequester)
                    )
                }
                if (query.isNotEmpty()) {
                    IconButton(onClick = { backing.ledgerQuery = "" }, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Rounded.Close, "Clear", tint = t.textMuted, modifier = Modifier.size(18.dp))
                    }
                }
            }
            Spacer(Modifier.height(10.dp))

            // Quick Filter Chips (Hidden when empty; extra chips reveal progressively as features are used)
            if (entries.isNotEmpty() || hasActiveLedgerFilter) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SelectChip("All Time", filterByDateMode == 0) { backing.ledgerFilterDateMode = 0 }
                    SelectChip(Dates.formatShortMonth(viewingMonth), filterByDateMode == 1, leading = "🗓️") {
                        backing.ledgerFilterDateMode = if (filterByDateMode == 1) 0 else 1
                    }
                    if (filterByDateMode == 2) {
                        SelectChip("${Dates.formatDayLabel(selectedEpochDay)} ✕", true, leading = "📍") {
                            backing.ledgerFilterDateMode = 0
                        }
                    }
                    Box {
                        SelectChip(
                            selectedTypeFilter.chipLabel,
                            selectedTypeFilter != LedgerTypeFilter.ALL,
                            leading = if (selectedTypeFilter == LedgerTypeFilter.SPLITS_AND_IOUS) "🤝" else "🏷️"
                        ) {
                            showTypeFilterMenu = true
                        }
                        DropdownMenu(
                            expanded = showTypeFilterMenu,
                            onDismissRequest = { showTypeFilterMenu = false },
                            containerColor = t.card
                        ) {
                            LedgerTypeFilter.entries.forEach { tf ->
                                DropdownMenuItem(
                                    text = { Text(tf.menuLabel) },
                                    onClick = { backing.ledgerTypeFilterOrdinal = tf.ordinal; showTypeFilterMenu = false }
                                )
                            }
                        }
                    }
                    if (accounts.size > 1 || selectedAccountFilter != null) {
                        Box {
                            val accFilterLabel = selectedAccountFilter?.let { accountsById[it]?.name } ?: "Account"
                            SelectChip(accFilterLabel, selectedAccountFilter != null, leading = "🏦") {
                                showAccountFilterMenu = true
                            }
                            DropdownMenu(
                                expanded = showAccountFilterMenu,
                                onDismissRequest = { showAccountFilterMenu = false },
                                containerColor = t.card
                            ) {
                                DropdownMenuItem(
                                    text = { Text("All Accounts & Cards") },
                                    onClick = { backing.ledgerAccountFilter = null; showAccountFilterMenu = false }
                                )
                                accounts.forEach { a ->
                                    DropdownMenuItem(
                                        text = { Text("${a.emoji} ${a.name}") },
                                        onClick = { backing.ledgerAccountFilter = a.id; showAccountFilterMenu = false }
                                    )
                                }
                            }
                        }
                    }
                    if (distinctPlaces.isNotEmpty() || selectedPlaceFilter != null) {
                        Box {
                            val placeChipLabel = selectedPlaceFilter ?: "Place"
                            SelectChip(placeChipLabel, selectedPlaceFilter != null, leading = "📍") {
                                showPlaceFilterMenu = true
                            }
                            DropdownMenu(
                                expanded = showPlaceFilterMenu,
                                onDismissRequest = { showPlaceFilterMenu = false },
                                containerColor = t.card
                            ) {
                                DropdownMenuItem(
                                    text = { Text("All Places") },
                                    onClick = { backing.ledgerPlaceFilter = null; showPlaceFilterMenu = false }
                                )
                                distinctPlaces.forEach { place ->
                                    DropdownMenuItem(
                                        text = { Text("📍 $place") },
                                        onClick = { backing.ledgerPlaceFilter = place; showPlaceFilterMenu = false }
                                    )
                                }
                            }
                        }
                    }
                    if ((distinctPeople.isNotEmpty() && entries.isNotEmpty()) || selectedPersonFilter != null) {
                        Box {
                            val personChipLabel = selectedPersonFilter ?: "Person"
                            SelectChip(personChipLabel, selectedPersonFilter != null, leading = "👤") {
                                showPersonFilterMenu = true
                            }
                            DropdownMenu(
                                expanded = showPersonFilterMenu,
                                onDismissRequest = { showPersonFilterMenu = false },
                                containerColor = t.card
                            ) {
                                DropdownMenuItem(
                                    text = { Text("All People") },
                                    onClick = { backing.ledgerPersonFilter = null; showPersonFilterMenu = false }
                                )
                                distinctPeople.forEach { who ->
                                    DropdownMenuItem(
                                        text = { Text("👤 $who") },
                                        onClick = { backing.ledgerPersonFilter = who; showPersonFilterMenu = false }
                                    )
                                }
                            }
                        }
                    }
                    if (hasAnyStarred || onlyPinnedWarranty) {
                        SelectChip("Starred", onlyPinnedWarranty, leading = "⭐", color = Color(0xFFD99A00)) {
                            backing.ledgerOnlyStarred = !onlyPinnedWarranty
                        }
                    }
                    if (hasAnyReceipts || onlyWithReceipt) {
                        SelectChip("Receipts", onlyWithReceipt, leading = "📷") {
                            backing.ledgerOnlyReceipts = !onlyWithReceipt
                        }
                    }
                    if (timelines.isNotEmpty() || selectedTimelineFilter != null) {
                        Box {
                            val activeTripChip = selectedTimelineFilter?.let { timelinesById[it] }
                            SelectChip(
                                text = activeTripChip?.name ?: "Trip",
                                selected = activeTripChip != null,
                                leading = activeTripChip?.emoji ?: "🧳",
                            ) {
                                showTimelineFilterMenu = true
                            }
                            DropdownMenu(
                                expanded = showTimelineFilterMenu,
                                onDismissRequest = { showTimelineFilterMenu = false },
                                containerColor = t.card,
                            ) {
                                DropdownMenuItem(
                                    text = { Text("All Entries") },
                                    onClick = {
                                        backing.ledgerTimelineFilter = null
                                        showTimelineFilterMenu = false
                                    },
                                )
                                timelines.forEach { tr ->
                                    DropdownMenuItem(
                                        text = { Text("${tr.emoji} ${tr.name}") },
                                        onClick = {
                                            backing.ledgerTimelineFilter = tr.id
                                            // Switch to All Time so cross-month/cross-year trip entries appear immediately
                                            backing.ledgerFilterDateMode = 0
                                            showTimelineFilterMenu = false
                                        },
                                    )
                                }
                                HorizontalDivider(color = t.divider)
                                DropdownMenuItem(
                                    text = { Text("Manage Trips…", color = t.accentStrong, fontWeight = FontWeight.SemiBold) },
                                    onClick = {
                                        showTimelineFilterMenu = false
                                        onOpenTimelinesManager()
                                    },
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            } else {
                Spacer(Modifier.height(6.dp))
            }
        }

        // Expandable Week <-> Month Calendar Strip
        if (onCloseOverlayIfSearch == null) {
            item(key = "calendar_card") {
                CalendarTimeMachineCard(
                    viewingMonth = viewingMonth,
                    selectedDate = selectedDate,
                    isDayFilterActive = filterByDateMode == 2,
                    expanded = monthExpanded,
                    dayActivity = dayActivity,
                    onToggleExpand = { backing.ledgerMonthExpanded = !monthExpanded },
                    onChangeMonth = { ym ->
                        backing.ledgerViewingMonth = ym
                        if (filterByDateMode == 0 || filterByDateMode == 2) backing.ledgerFilterDateMode = 1
                    },
                    onSelectDate = { d ->
                        val targetEpoch = d.toEpochDay()
                        val wasSameDaySelected = filterByDateMode == 2 && selectedEpochDay == targetEpoch
                        backing.ledgerSelectedEpochDay = targetEpoch
                        backing.ledgerViewingMonth = YearMonth.from(d)
                        backing.ledgerFilterDateMode = if (wasSameDaySelected) 0 else 2
                    },
                    onJumpToToday = {
                        val today = LocalDate.now()
                        backing.ledgerSelectedEpochDay = today.toEpochDay()
                        backing.ledgerViewingMonth = YearMonth.from(today)
                    }
                )
                Spacer(Modifier.height(10.dp))
            }
        }

        // Results Summary Pill when filtering/searching
        val hasActiveFilters = query.isNotBlank() || filterByDateMode != 0 || onlyPinnedWarranty ||
            onlyWithReceipt || selectedAccountFilter != null || selectedPlaceFilter != null ||
            selectedPersonFilter != null || selectedTimelineFilter != null || selectedTypeFilter != LedgerTypeFilter.ALL
        if (hasActiveFilters) {
            item(key = "filter_summary", contentType = "filter_summary") {
                val netSpent = derived.filterNetSpent
                val netRefundSurplus = derived.filterNetRefundSurplus
                val netIn = derived.filterNetIn
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(t.cardAlt)
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${filtered.size} records",
                        style = MaterialTheme.typography.labelLarge,
                        color = t.text,
                        modifier = Modifier.weight(1f)
                    )
                    if (netIn > 0L) {
                        Text("+${fmtMoney(netIn, compact = true)}  ", style = MaterialTheme.typography.labelMedium, color = Palette.income)
                    }
                    if (netRefundSurplus > 0L) {
                        Text("↩️ +${fmtMoney(netRefundSurplus, compact = true)}  ", style = MaterialTheme.typography.labelMedium, color = Palette.income)
                    }
                    if (netSpent > 0L) {
                        Text("-${fmtMoney(netSpent, compact = true)}  ", style = MaterialTheme.typography.labelMedium, color = Palette.expense)
                    }
                    if (selectedTimelineFilter != null) {
                        Text(
                            "Breakdown →",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = t.accentStrong,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onOpenTimelineDetail(selectedTimelineFilter) }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        "Clear",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = t.accentStrong,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                backing.ledgerQuery = ""
                                backing.ledgerFilterDateMode = 0
                                backing.ledgerOnlyStarred = false
                                backing.ledgerOnlyReceipts = false
                                backing.ledgerAccountFilter = null
                                backing.ledgerPlaceFilter = null
                                backing.ledgerPersonFilter = null
                                backing.ledgerTimelineFilter = null
                                backing.ledgerTypeFilterOrdinal = LedgerTypeFilter.ALL.ordinal
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }

        // Chronological Date-Grouped Ledger
        dayGroups.forEach { group ->
            val dayEpoch = group.epochDay
            val dayItems = group.items
            val daySpend = group.daySpend
            val dayRefundSurplus = group.dayRefundSurplus
            val dayIncome = group.dayIncome
            item(key = "hdr_$dayEpoch", contentType = "day_header") {
                SectionHeader(
                    title = Dates.formatDayLabel(dayEpoch),
                    count = dayItems.size,
                    trailing = if (dayIncome > 0L || daySpend > 0L || dayRefundSurplus > 0L) {
                        {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (dayIncome > 0L) {
                                    Text(
                                        "+${fmtMoney(dayIncome, compact = daySpend > 0L || dayRefundSurplus > 0L)}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = Palette.income
                                    )
                                }
                                if (dayRefundSurplus > 0L) {
                                    Text(
                                        "↩️ +${fmtMoney(dayRefundSurplus, compact = dayIncome > 0L)}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = Palette.income
                                    )
                                }
                                if (daySpend > 0L) {
                                    Text(
                                        "-${fmtMoney(daySpend, compact = dayIncome > 0L)}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = t.textMuted
                                    )
                                }
                            }
                        }
                    } else null
                )
            }
            items(dayItems, key = { "led_${it.entry.id}" }, contentType = { "entry" }) { item ->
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

        if (dayGroups.isEmpty()) {
            item(key = "empty_ledger", contentType = "empty") {
                if (entries.isEmpty()) {
                    EmptyState(
                        emoji = "📒",
                        title = "No entries logged yet",
                        subtitle = "Tap + below to record your first expense, income, transfer, or investment."
                    )
                } else {
                    EmptyState(
                        emoji = "🔍",
                        title = "No matching entries",
                        subtitle = "Try clearing a filter or searching by title, item, person, or amount."
                    )
                }
            }
        }
    }
}

@Composable
private fun CalendarTimeMachineCard(
    viewingMonth: YearMonth,
    selectedDate: LocalDate,
    isDayFilterActive: Boolean,
    expanded: Boolean,
    dayActivity: Map<Long, DayActivity>,
    onToggleExpand: () -> Unit,
    onChangeMonth: (YearMonth) -> Unit,
    onSelectDate: (LocalDate) -> Unit,
    onJumpToToday: () -> Unit,
) {
    val t = tally
    val today = LocalDate.now()
    val showTodayPill = viewingMonth != YearMonth.from(today) || (isDayFilterActive && selectedDate != today)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(t.card)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .animateContentSize()
    ) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Row(
                Modifier.align(Alignment.CenterStart),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { onChangeMonth(viewingMonth.minusMonths(1)) }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Rounded.ChevronLeft, "Previous month", tint = t.text)
                }
                if (showTodayPill) {
                    Text(
                        "Today",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = t.accentStrong,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(t.accentSoft)
                            .clickable(onClick = onJumpToToday)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            Text(
                Dates.formatMonthYear(viewingMonth),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = t.text,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onToggleExpand)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
            Row(
                Modifier.align(Alignment.CenterEnd),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { onChangeMonth(viewingMonth.plusMonths(1)) }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Rounded.ChevronRight, "Next month", tint = t.text)
                }
                IconButton(onClick = onToggleExpand, modifier = Modifier.size(32.dp)) {
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, "Expand", tint = t.textMuted)
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        val dowLabels = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        Row(Modifier.fillMaxWidth()) {
            dowLabels.forEach { lbl ->
                Text(
                    lbl,
                    style = MaterialTheme.typography.labelSmall,
                    color = t.textMuted,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        Spacer(Modifier.height(6.dp))

        if (!expanded) {
            // Compact Week Strip centered around selectedDate (or today / 1st of viewingMonth)
            val anchor = when {
                isDayFilterActive && YearMonth.from(selectedDate) == viewingMonth -> selectedDate
                YearMonth.from(today) == viewingMonth -> today
                else -> viewingMonth.atDay(1)
            }
            val mondayOffset = (anchor.dayOfWeek.value - DayOfWeek.MONDAY.value).toLong()
            val monday = anchor.minusDays(mondayOffset)
            Row(Modifier.fillMaxWidth()) {
                repeat(7) { i ->
                    val d = monday.plusDays(i.toLong())
                    DayCell(
                        date = d,
                        isCurrentMonth = YearMonth.from(d) == viewingMonth,
                        isSelected = isDayFilterActive && d == selectedDate,
                        activity = dayActivity[d.toEpochDay()],
                        onClick = { onSelectDate(d) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        } else {
            val firstOfMonth = viewingMonth.atDay(1)
            val leadingBlanks = firstOfMonth.dayOfWeek.value - DayOfWeek.MONDAY.value
            val totalDays = viewingMonth.lengthOfMonth()
            val cells = leadingBlanks + totalDays
            val rows = (cells + 6) / 7
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(rows) { r ->
                    Row(Modifier.fillMaxWidth()) {
                        repeat(7) { c ->
                            val idx = r * 7 + c - leadingBlanks + 1
                            if (idx in 1..totalDays) {
                                val d = viewingMonth.atDay(idx)
                                DayCell(
                                    date = d,
                                    isCurrentMonth = true,
                                    isSelected = isDayFilterActive && d == selectedDate,
                                    activity = dayActivity[d.toEpochDay()],
                                    onClick = { onSelectDate(d) },
                                    modifier = Modifier.weight(1f)
                                )
                            } else {
                                Spacer(Modifier.weight(1f).height(40.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DayCell(
    date: LocalDate,
    isCurrentMonth: Boolean,
    isSelected: Boolean,
    activity: DayActivity?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = tally
    val isToday = date == LocalDate.now()
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (isSelected) t.accentStrong else if (isToday) t.accentSoft else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            date.dayOfMonth.toString(),
            style = MaterialTheme.typography.labelLarge,
            color = when {
                isSelected -> if (t.dark) Color(0xFF121214) else Color.White
                !isCurrentMonth -> t.textFaint
                else -> t.text
            },
            fontSize = 13.sp
        )
        Spacer(Modifier.height(3.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(2.5.dp), modifier = Modifier.height(5.dp)) {
            val selectedDotColor = if (t.dark) Color(0xFF121214) else Color.White
            if (activity?.hasIncome == true) {
                Box(Modifier.size(4.5.dp).clip(CircleShape).background(if (isSelected) selectedDotColor else Palette.income))
            }
            if (activity?.hasExpense == true) {
                Box(Modifier.size(4.5.dp).clip(CircleShape).background(if (isSelected) selectedDotColor else Palette.expense))
            }
            if (activity?.hasOther == true) {
                Box(Modifier.size(4.5.dp).clip(CircleShape).background(if (isSelected) selectedDotColor else Palette.invest))
            }
        }
    }
}
