package com.lokesh.tally.ui.screens

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.components.LedgerEntryCard
import com.lokesh.tally.ui.components.MetaChip
import com.lokesh.tally.ui.components.fmtMoney
import com.lokesh.tally.ui.theme.Palette
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.IndianSmsEngine
import com.lokesh.tally.util.TimelineCalculator
import com.lokesh.tally.util.TimelineSummary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

private val tripEmojis = listOf("🧳", "✈️", "🚗", "🏔️", "🏖️", "🎉", "💼", "🚂", "⛺", "🏠")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TripsManagerSheet(
    summaries: List<TimelineSummary>,
    onDismiss: () -> Unit,
    onCreateNew: () -> Unit,
    onOpenDetail: (TimelineSummary) -> Unit,
    onRequestEnd: (TimelineEvent) -> Unit,
) {
    val t = tally
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val active = summaries.firstOrNull { it.isEffectivelyActive }
    val past = summaries.filter { !it.isEffectivelyActive }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = t.bg,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Trips & Timelines",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = t.text,
                    )
                    Text(
                        "Group cross-month spends & matching refunds",
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted,
                    )
                }
                FilledTonalButton(
                    onClick = onCreateNew,
                    shape = RoundedCornerShape(999.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = t.accentSoft,
                        contentColor = t.accentStrong,
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("New Trip", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(Modifier.height(16.dp))

            if (active == null && past.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(22.dp))
                        .background(t.card)
                        .padding(horizontal = 20.dp, vertical = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("🧳", fontSize = 32.sp)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "No trips yet",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = t.text,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Start a Live Trip to auto-group expenses, or group past dates anytime.",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted,
                        )
                    }
                }
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (active != null) {
                        item(key = "active_header") {
                            Text(
                                "ACTIVE TRIP",
                                style = MaterialTheme.typography.labelSmall,
                                color = t.accentStrong,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                            )
                        }
                        item(key = "trip_${active.timeline.id}") {
                            TripSummaryRowCard(
                                summary = active,
                                isActiveHighlighted = true,
                                onClick = { onOpenDetail(active) },
                                onEndClick = { onRequestEnd(active.timeline) },
                            )
                        }
                    }

                    if (past.isNotEmpty()) {
                        item(key = "past_header") {
                            Text(
                                if (active != null) "SAVED TRIPS" else "TRIPS",
                                style = MaterialTheme.typography.labelSmall,
                                color = t.textMuted,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(start = 4.dp, top = if (active != null) 8.dp else 0.dp, bottom = 2.dp),
                            )
                        }
                        items(past, key = { "trip_${it.timeline.id}" }) { s ->
                            TripSummaryRowCard(
                                summary = s,
                                isActiveHighlighted = false,
                                onClick = { onOpenDetail(s) },
                                onEndClick = null,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TripSummaryRowCard(
    summary: TimelineSummary,
    isActiveHighlighted: Boolean,
    onClick: () -> Unit,
    onEndClick: (() -> Unit)?,
) {
    val t = tally
    val trip = summary.timeline
    val tint = Palette.vivid.getOrElse(trip.colorIndex) { t.accentStrong }

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(t.card)
            .then(
                if (isActiveHighlighted) {
                    Modifier.border(1.5.dp, t.accentStrong.copy(alpha = 0.65f), RoundedCornerShape(22.dp))
                } else Modifier
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = if (t.dark) 0.22f else 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(trip.emoji, fontSize = 19.sp)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    trip.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = t.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isActiveHighlighted) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(Palette.income)
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                "${summary.dateRangeLabel} · ${summary.entryCount} txn${if (summary.entryCount == 1) "" else "s"}",
                style = MaterialTheme.typography.bodySmall,
                color = t.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (summary.isEffectivelyActive && trip.endEpochDay != null) {
                Text(
                    "Auto-ends ${Dates.formatDayLabel(trip.endEpochDay)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = t.accentStrong,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(
                fmtMoney(summary.netSpendMinor),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = t.text,
            )
            if (onEndClick != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "End",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Palette.expense,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Palette.expense.copy(alpha = 0.12f))
                        .clickable(onClick = onEndClick)
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                )
            } else {
                Text(
                    "${fmtMoney(summary.avgPerDayMinor)}/d",
                    style = MaterialTheme.typography.labelSmall,
                    color = t.textMuted,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TripEditorDialog(
    editing: TimelineEvent?,
    allEntries: List<EntryWithItems>,
    accountsById: Map<Long, Account>,
    categoriesById: Map<Long, Category>,
    onDismiss: () -> Unit,
    onSave: (timeline: TimelineEvent, attachIds: List<Long>, detachIds: List<Long>) -> Unit,
) {
    val t = tally
    val today = Dates.todayEpochDay()
    val isEdit = editing != null

    var name by remember(editing?.id) { mutableStateOf(editing?.name.orEmpty()) }
    var emoji by remember(editing?.id) { mutableStateOf(editing?.emoji ?: "🧳") }
    var colorIndex by remember(editing?.id) { mutableIntStateOf(editing?.colorIndex ?: 3) }
    var isLiveMode by remember(editing?.id) { mutableStateOf(editing?.isActive ?: true) }
    var startEpochDay by remember(editing?.id) { mutableLongStateOf(editing?.startEpochDay ?: today) }
    var hasEndDate by remember(editing?.id) {
        mutableStateOf(
            if (editing != null) editing.endEpochDay != null else false
        )
    }
    var endEpochDay by remember(editing?.id) {
        mutableLongStateOf(editing?.endEpochDay ?: today)
    }

    var pickDateFor by remember { mutableStateOf<String?>(null) } // "START" or "END"

    // Live mode: optional backfill of expenses already logged since startEpochDay
    var includeLoggedSinceStart by remember(editing?.id) { mutableStateOf(false) }

    // Past mode: smart checklist with optional +-14d tickets & strict trip-only refund matching
    var includeBuffer14d by remember { mutableStateOf(true) }
    val selectedPastIds = remember(editing?.id) { mutableStateMapOf<Long, Boolean>() }

    val liveEligibleSinceStart = remember(allEntries, accountsById, startEpochDay, editing?.id) {
        allEntries.filter { ew ->
            val e = ew.entry
            e.type == EntryType.EXPENSE &&
                e.epochDay >= startEpochDay &&
                e.timelineId == null &&
                (editing == null || e.timelineId != editing.id)
        }
    }

    val pastCandidateWindow = remember(allEntries, accountsById, startEpochDay, endEpochDay, includeBuffer14d) {
        val lo = minOf(startEpochDay, endEpochDay) - if (includeBuffer14d) 14L else 0L
        val hi = maxOf(startEpochDay, endEpochDay) + if (includeBuffer14d) 14L else 0L
        allEntries.filter { ew ->
            val e = ew.entry
            e.epochDay in lo..hi &&
                TimelineCalculator.isEntryEligibleForTimeline(e, accountsById) &&
                (editing == null || e.timelineId == null || e.timelineId == editing.id)
        }.sortedByDescending { it.entry.epochDay }
    }

    // Recompute smart default checks when switching to Past mode or changing date window (Create only)
    LaunchedEffect(isEdit, isLiveMode, startEpochDay, endEpochDay, includeBuffer14d) {
        if (isEdit || isLiveMode) return@LaunchedEffect
        val lo = minOf(startEpochDay, endEpochDay)
        val hi = maxOf(startEpochDay, endEpochDay)
        val checkedExpenses = pastCandidateWindow
            .map { it.entry }
            .filter { it.type == EntryType.EXPENSE && it.epochDay in lo..hi }
        selectedPastIds.clear()
        for (ew in pastCandidateWindow) {
            val e = ew.entry
            val inCore = e.epochDay in lo..hi
            val isRefund = e.type == EntryType.INCOME && IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)
            selectedPastIds[e.id] = when {
                e.type == EntryType.EXPENSE && inCore -> true
                isRefund -> TimelineCalculator.doesRefundMatchTripPayment(
                    refundAmountMinor = e.baseAmountMinor,
                    refundTitle = e.title,
                    refundMerchant = e.merchantOrPerson,
                    refundRawSms = e.rawSms,
                    refundAccountId = e.accountId,
                    tripExpenses = checkedExpenses,
                )
                else -> false
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 680.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(t.bg)
                .padding(20.dp)
                .animateContentSize()
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
            ) {
                item(key = "trip_form_header", contentType = "form") {
                    Column {
                        Text(
                            if (isEdit) "Edit Trip" else "New Trip",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = t.text,
                        )
                        Spacer(Modifier.height(14.dp))

                        if (!isEdit) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(t.cardAlt)
                                    .padding(4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                ModeTabPill(
                                    label = "🟢 Live Trip",
                                    selected = isLiveMode,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        isLiveMode = true
                                        hasEndDate = false
                                        startEpochDay = today
                                    },
                                )
                                ModeTabPill(
                                    label = "🗓️ Past Dates",
                                    selected = !isLiveMode,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        isLiveMode = false
                                        hasEndDate = true
                                        if (endEpochDay > today) endEpochDay = today
                                        if (startEpochDay > endEpochDay) startEpochDay = (endEpochDay - 3L)
                                    },
                                )
                            }
                            Spacer(Modifier.height(14.dp))
                        }

                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            label = { Text("Trip name") },
                            placeholder = { Text("e.g. Goa, Pune Work Visit") },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(12.dp))

                        // Emoji strip
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            tripEmojis.forEach { em ->
                                val sel = emoji == em
                                Box(
                                    Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(if (sel) t.accentSoft else t.cardAlt)
                                        .then(if (sel) Modifier.border(1.5.dp, t.accentStrong, CircleShape) else Modifier)
                                        .clickable { emoji = em },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(em, fontSize = 18.sp)
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))

                        // Color dots
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Palette.vivid.take(7).forEachIndexed { idx, col ->
                                val sel = colorIndex == idx
                                Box(
                                    Modifier
                                        .size(if (sel) 28.dp else 24.dp)
                                        .clip(CircleShape)
                                        .background(col)
                                        .then(if (sel) Modifier.border(2.dp, t.text, CircleShape) else Modifier)
                                        .clickable { colorIndex = idx }
                                )
                            }
                        }

                        Spacer(Modifier.height(14.dp))

                        // Start date row
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(t.card)
                                .clickable { pickDateFor = "START" }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Start date", style = MaterialTheme.typography.bodyMedium, color = t.textMuted)
                            Text(
                                Dates.formatFullDate(startEpochDay),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = t.text,
                            )
                        }

                        Spacer(Modifier.height(8.dp))

                        // End date row (optional for Live Trip, required for Past Dates)
                        if (isLiveMode) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(t.card)
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        if (hasEndDate) "Auto-end date" else "End date",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = t.textMuted,
                                    )
                                    Text(
                                        if (hasEndDate) Dates.formatFullDate(endEpochDay) else "Until I end it",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (hasEndDate) t.text else t.accentStrong,
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (hasEndDate) {
                                        TextButton(
                                            onClick = { pickDateFor = "END" },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        ) {
                                            Text("Change")
                                        }
                                        TextButton(
                                            onClick = { hasEndDate = false },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        ) {
                                            Text("Clear", color = t.textMuted)
                                        }
                                    } else {
                                        TextButton(
                                            onClick = {
                                                hasEndDate = true
                                                endEpochDay = maxOf(startEpochDay, endEpochDay)
                                                pickDateFor = "END"
                                            },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        ) {
                                            Text("Set optional")
                                        }
                                    }
                                }
                            }
                        } else {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(t.card)
                                    .clickable { pickDateFor = "END" }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("End date", style = MaterialTheme.typography.bodyMedium, color = t.textMuted)
                                Text(
                                    Dates.formatFullDate(endEpochDay),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = t.text,
                                )
                            }
                        }

                        if (isEdit) {
                            Spacer(Modifier.height(10.dp))
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(t.card)
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Active live trip", style = MaterialTheme.typography.bodyMedium, color = t.text)
                                    Text(
                                        "Auto-suggests new expenses & matching refunds",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = t.textMuted,
                                    )
                                }
                                Switch(
                                    checked = isLiveMode,
                                    onCheckedChange = { checked ->
                                        isLiveMode = checked
                                        if (checked && hasEndDate && endEpochDay < today) {
                                            hasEndDate = false
                                        }
                                    },
                                )
                            }
                        }

                        // Live mode backfill checkbox
                        if (!isEdit && isLiveMode && liveEligibleSinceStart.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(t.card)
                                    .clickable { includeLoggedSinceStart = !includeLoggedSinceStart }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = includeLoggedSinceStart,
                                    onCheckedChange = { includeLoggedSinceStart = it },
                                )
                                Text(
                                    "Include ${liveEligibleSinceStart.size} expense${if (liveEligibleSinceStart.size == 1) "" else "s"} already logged since ${Dates.formatDayLabel(startEpochDay)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = t.text,
                                )
                            }
                        }

                        // Past dates smart checklist header
                        if (!isEdit && !isLiveMode) {
                            Spacer(Modifier.height(12.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    "Matching entries",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = t.text,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (includeBuffer14d) t.accentSoft else t.cardAlt)
                                        .clickable { includeBuffer14d = !includeBuffer14d }
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        "±14d tickets & refunds",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (includeBuffer14d) t.accentStrong else t.textMuted,
                                    )
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            if (pastCandidateWindow.isEmpty()) {
                                Text(
                                    "No eligible expenses or refunds found in this date range.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = t.textMuted,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                )
                            }
                        }
                    }
                }

                if (!isEdit && !isLiveMode && pastCandidateWindow.isNotEmpty()) {
                    items(
                        items = pastCandidateWindow,
                        key = { it.entry.id },
                        contentType = { "past_candidate" },
                    ) { ew ->
                        val e = ew.entry
                        val isRef = e.type == EntryType.INCOME &&
                            IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)
                        val checked = selectedPastIds[e.id] == true
                        val cat = e.categoryId?.let { categoriesById[it] }
                        val idx = pastCandidateWindow.indexOfFirst { it.entry.id == e.id }
                        val shape = when {
                            pastCandidateWindow.size == 1 -> RoundedCornerShape(16.dp)
                            idx == 0 -> RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
                            idx == pastCandidateWindow.lastIndex -> RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp)
                            else -> RoundedCornerShape(0.dp)
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(t.card)
                                .clickable { selectedPastIds[e.id] = !checked }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = { selectedPastIds[e.id] = it },
                                modifier = Modifier.size(34.dp),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    e.title,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = t.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    buildString {
                                        append(Dates.formatDayLabel(e.epochDay))
                                        if (isRef) append(" · ↩️ Refund")
                                        else if (cat != null) append(" · ${cat.name}")
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isRef) Palette.income else t.textMuted,
                                )
                            }
                            Text(
                                (if (isRef) "+" else "") + fmtMoney(e.baseAmountMinor),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isRef) Palette.income else t.text,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Cancel")
                }
                Button(
                    onClick = {
                        val finalStart = minOf(startEpochDay, if (hasEndDate) endEpochDay else startEpochDay)
                        val finalEnd = if (isLiveMode) {
                            if (hasEndDate) maxOf(startEpochDay, endEpochDay) else null
                        } else {
                            maxOf(startEpochDay, endEpochDay)
                        }
                        val event = (editing ?: TimelineEvent(name = name, startEpochDay = finalStart)).copy(
                            name = name.trim().ifBlank { "Trip" },
                            emoji = emoji,
                            colorIndex = colorIndex,
                            startEpochDay = finalStart,
                            endEpochDay = finalEnd,
                            isActive = isLiveMode && (finalEnd == null || today <= finalEnd),
                        )
                        val attachIds = when {
                            isEdit -> emptyList()
                            isLiveMode && includeLoggedSinceStart -> liveEligibleSinceStart.map { it.entry.id }
                            !isLiveMode -> selectedPastIds.filterValues { it }.keys.toList()
                            else -> emptyList()
                        }
                        onSave(event, attachIds, emptyList())
                    },
                    enabled = name.trim().isNotEmpty(),
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (isEdit) "Save" else if (isLiveMode) "Start Trip" else "Create Trip")
                }
            }
        }
    }

    if (pickDateFor != null) {
        val initDay = if (pickDateFor == "START") startEpochDay else endEpochDay
        val initMillis = LocalDate.ofEpochDay(initDay)
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()
            .toEpochMilli()
        val dpState = rememberDatePickerState(initialSelectedDateMillis = initMillis)
        DatePickerDialog(
            onDismissRequest = { pickDateFor = null },
            confirmButton = {
                TextButton(
                    onClick = {
                        dpState.selectedDateMillis?.let { ms ->
                            val picked = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
                            if (pickDateFor == "START") {
                                startEpochDay = picked
                                if (hasEndDate && endEpochDay < picked) endEpochDay = picked
                            } else {
                                endEpochDay = maxOf(startEpochDay, picked)
                            }
                        }
                        pickDateFor = null
                    }
                ) { Text("OK") }
            },
            dismissButton = {
                TextButton(onClick = { pickDateFor = null }) { Text("Cancel") }
            },
        ) {
            DatePicker(state = dpState)
        }
    }
}

@Composable
private fun ModeTabPill(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val t = tally
    Box(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) t.card else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) t.text else t.textMuted,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TripDetailSheet(
    summary: TimelineSummary,
    allEntries: List<EntryWithItems>,
    accountsById: Map<Long, Account>,
    categoriesById: Map<Long, Category>,
    streamsById: Map<Long, IncomeStream>,
    fundsById: Map<Long, VirtualFund>,
    investmentsById: Map<Long, Investment>,
    peopleById: Map<Long, Person>,
    timelinesById: Map<Long, TimelineEvent>,
    onDismiss: () -> Unit,
    onEditTrip: () -> Unit,
    onRequestEndTrip: () -> Unit,
    onDeleteTrip: () -> Unit,
    onUpdateEntries: (Set<Long>) -> Unit,
    onOpenEntry: (EntryWithItems) -> Unit,
    onPreviewReceipt: (String) -> Unit,
) {
    val t = tally
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showPicker by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    val trip = summary.timeline
    val tint = Palette.vivid.getOrElse(trip.colorIndex) { t.accentStrong }
    val linkedEntries = remember(allEntries, trip.id) {
        allEntries
            .filter { it.entry.timelineId == trip.id }
            .sortedWith(compareByDescending<EntryWithItems> { it.entry.epochDay }.thenByDescending { it.entry.timeMinutes ?: 1440 })
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = t.bg,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        LazyColumn(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "header") {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(tint.copy(alpha = if (t.dark) 0.22f else 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(trip.emoji, fontSize = 20.sp)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            trip.name,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = t.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${summary.dateRangeLabel} · ${summary.daySpan} day${if (summary.daySpan == 1L) "" else "s"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted,
                        )
                    }
                    IconButton(onClick = onEditTrip) {
                        Icon(Icons.Rounded.Edit, contentDescription = "Edit trip", tint = t.textMuted)
                    }
                    IconButton(onClick = { confirmDelete = true }) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete trip", tint = Palette.expense)
                    }
                }
            }

            item(key = "hero") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(24.dp))
                        .background(t.card)
                        .border(
                            width = if (summary.isEffectivelyActive) 1.5.dp else 0.dp,
                            color = if (summary.isEffectivelyActive) tint.copy(alpha = 0.55f) else Color.Transparent,
                            shape = RoundedCornerShape(24.dp),
                        )
                        .padding(18.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "NET TRIP SPEND",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = t.textMuted,
                        )
                        if (summary.isEffectivelyActive) {
                            Text(
                                "End Trip",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = Palette.expense,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Palette.expense.copy(alpha = 0.12f))
                                    .clickable(onClick = onRequestEndTrip)
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        fmtMoney(summary.netSpendMinor),
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.ExtraBold,
                        color = t.text,
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        MetaChip("${fmtMoney(summary.avgPerDayMinor)}/day", tint = tint, bg = tint.copy(alpha = 0.12f))
                        if (summary.refundMinor > 0L) {
                            MetaChip("↩️ −${fmtMoney(summary.refundMinor)} trip refunds", tint = Palette.income, bg = Palette.income.copy(alpha = 0.12f))
                        }
                        if (summary.recoverableSplitMinor > 0L) {
                            MetaChip("🤝 ${fmtMoney(summary.recoverableSplitMinor)} friends' split", tint = Palette.warning, bg = Palette.warning.copy(alpha = 0.12f))
                        }
                    }
                }
            }

            if (summary.categoryBreakdown.isNotEmpty()) {
                item(key = "categories") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(22.dp))
                            .background(t.card)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "Category breakdown",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = t.text,
                        )
                        val maxNet = summary.categoryBreakdown.maxOf { it.netMinor }.coerceAtLeast(1L)
                        summary.categoryBreakdown.forEach { slice ->
                            val frac = (slice.netMinor.toFloat() / maxNet.toFloat()).coerceIn(0f, 1f)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        "${slice.emoji} ${slice.name}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = t.text,
                                    )
                                    Text(
                                        fmtMoney(slice.netMinor),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = t.text,
                                    )
                                }
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(t.cardAlt)
                                ) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth(frac)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(tint)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (summary.peopleInvolvedIds.isNotEmpty()) {
                item(key = "people") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        summary.peopleInvolvedIds.mapNotNull { peopleById[it] }.forEach { p ->
                            MetaChip("${p.emoji} ${p.name}", tint = t.text, bg = t.card)
                        }
                    }
                }
            }

            item(key = "tx_header") {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Transactions (${linkedEntries.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = t.text,
                    )
                    TextButton(
                        onClick = { showPicker = true },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text("± Add / Remove", fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (linkedEntries.isEmpty()) {
                item(key = "empty_tx") {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(t.card)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "No transactions linked yet. Tap ± Add / Remove to attach expenses or trip refunds.",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted,
                        )
                    }
                }
            } else {
                items(linkedEntries, key = { "trip_e_${it.entry.id}" }) { ew ->
                    LedgerEntryCard(
                        item = ew,
                        accountsById = accountsById,
                        categoriesById = categoriesById,
                        streamsById = streamsById,
                        fundsById = fundsById,
                        investmentsById = investmentsById,
                        peopleById = peopleById,
                        timelinesById = timelinesById,
                        showDateChip = true,
                        onClick = { onOpenEntry(ew) },
                        onPreviewReceipt = onPreviewReceipt,
                    )
                }
            }
        }
    }

    if (showPicker) {
        TripEntriesPickerDialog(
            timeline = trip,
            allEntries = allEntries,
            accountsById = accountsById,
            categoriesById = categoriesById,
            onDismiss = { showPicker = false },
            onSave = { selected ->
                onUpdateEntries(selected)
                showPicker = false
            },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete \"${trip.name}\"?") },
            text = { Text("Your transactions stay safely in the Ledger. Only the trip grouping is removed.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        onDeleteTrip()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = Palette.expense),
                ) { Text("Delete Trip") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun TripEntriesPickerDialog(
    timeline: TimelineEvent,
    allEntries: List<EntryWithItems>,
    accountsById: Map<Long, Account>,
    categoriesById: Map<Long, Category>,
    onDismiss: () -> Unit,
    onSave: (Set<Long>) -> Unit,
) {
    val t = tally
    var mode by remember { mutableIntStateOf(0) } // 0 = Trip dates (+-14d), 1 = All history
    var query by remember { mutableStateOf("") }
    val checked = remember(timeline.id) {
        mutableStateMapOf<Long, Boolean>().apply {
            allEntries.filter { it.entry.timelineId == timeline.id }.forEach { put(it.entry.id, true) }
        }
    }

    val lo = timeline.startEpochDay - 14L
    val hi = (timeline.endEpochDay ?: Dates.todayEpochDay()) + 14L
    val q = query.trim().lowercase()

    val filtered = remember(allEntries, accountsById, mode, q, timeline.id) {
        allEntries.filter { ew ->
            val e = ew.entry
            if (!TimelineCalculator.isEntryEligibleForTimeline(e, accountsById)) return@filter false
            val inMode = mode == 1 || e.epochDay in lo..hi || e.timelineId == timeline.id
            val inQuery = q.isEmpty() || e.searchableText.contains(q) || e.title.lowercase().contains(q)
            inMode && inQuery
        }.sortedByDescending { it.entry.epochDay }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 640.dp)
                .clip(RoundedCornerShape(26.dp))
                .background(t.bg)
                .padding(18.dp),
        ) {
            Text(
                "Add / Remove Transactions",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = t.text,
            )
            Spacer(Modifier.height(10.dp))

            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(t.cardAlt)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ModeTabPill("Trip dates (±14d)", selected = mode == 0, modifier = Modifier.weight(1f)) { mode = 0 }
                ModeTabPill("All history", selected = mode == 1, modifier = Modifier.weight(1f)) { mode = 1 }
            }
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search expenses or refunds…") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))

            LazyColumn(
                Modifier
                    .weight(1f, fill = false)
                    .heightIn(min = 120.dp, max = 380.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(t.card),
            ) {
                items(filtered, key = { "pick_${it.entry.id}" }) { ew ->
                    val e = ew.entry
                    val isRef = e.type == EntryType.INCOME &&
                        IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)
                    val isSel = checked[e.id] == true
                    val cat = e.categoryId?.let { categoriesById[it] }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { checked[e.id] = !isSel }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = isSel, onCheckedChange = { checked[e.id] = it })
                        Column(Modifier.weight(1f)) {
                            Text(
                                e.title,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = t.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                buildString {
                                    append(Dates.formatDayLabel(e.epochDay))
                                    if (isRef) append(" · ↩️ Refund")
                                    else if (cat != null) append(" · ${cat.name}")
                                    if (e.timelineId != null && e.timelineId != timeline.id) append(" · other trip")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isRef) Palette.income else t.textMuted,
                            )
                        }
                        Text(
                            (if (isRef) "+" else "") + fmtMoney(e.baseAmountMinor),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isRef) Palette.income else t.text,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.weight(1f),
                ) { Text("Cancel") }
                Button(
                    onClick = { onSave(checked.filterValues { it }.keys) },
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    val count = checked.count { it.value }
                    Text("Save ($count)")
                }
            }
        }
    }
}
