package com.lokesh.tally.ui.screens

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.components.MoneyText
import com.lokesh.tally.ui.theme.LocalCurrencySpec
import com.lokesh.tally.ui.theme.Palette
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.MoneyFormat
import com.lokesh.tally.util.ParsedPdfStatement
import com.lokesh.tally.util.PreparedStatementImport
import com.lokesh.tally.util.PreparedStatementRow
import com.lokesh.tally.util.StatementDuplicateStatus
import com.lokesh.tally.util.StatementImportEngine
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@Composable
fun StatementPasswordDialog(
    fileName: String,
    isLoading: Boolean,
    errorText: String?,
    onUnlock: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    var password by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!isLoading) onDismiss() },
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Lock, null, tint = t.accentStrong, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Text("Unlock Statement", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    fileName.ifBlank { "Password-protected PDF" },
                    style = MaterialTheme.typography.titleSmall,
                    color = t.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("PDF password") },
                    singleLine = true,
                    isError = errorText != null,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (password.isNotEmpty() && !isLoading) onUnlock(password)
                        }
                    ),
                    trailingIcon = {
                        IconButton(onClick = { visible = !visible }) {
                            Icon(
                                if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (visible) "Hide password" else "Show password",
                                tint = t.textMuted,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (errorText != null) {
                    Text(
                        errorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.danger,
                    )
                }
                Text(
                    "Unlocked 100% offline in memory. Password is never stored.",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = password.isNotEmpty() && !isLoading,
                onClick = { onUnlock(password) },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong),
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                } else {
                    Text("Unlock", color = Color.White)
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !isLoading, onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

private enum class StmtFilterTab { NEW, DUPLICATES, ALL }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun StatementReviewSheet(
    fileName: String,
    prepared: PreparedStatementImport,
    isLoading: Boolean,
    accounts: List<Account>,
    categories: List<Category>,
    streams: List<IncomeStream>,
    investments: List<Investment>,
    emiLoans: List<EmiLoan>,
    people: List<Person>,
    timelines: List<TimelineEvent>,
    existingEntries: List<EntryWithItems>,
    onChangeScope: (overrideAccountId: Long?, fromEpochDay: Long?, toEpochDay: Long?) -> Unit,
    onCreateAccount: (statement: ParsedPdfStatement, customName: String, openingOrLimitMinor: Long) -> Unit,
    onCreateInvestment: (name: String, assetClass: String, emoji: String, existingPrincipalMinor: Long, onCreated: (Long) -> Unit) -> Unit,
    onCreatePerson: (name: String, onCreated: (Long) -> Unit) -> Unit,
    onCommit: (statementAccountId: Long, selectedRows: List<PreparedStatementRow>, statementLabel: String) -> Unit,
    onShowHint: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val stmt = prepared.statement
    val isCardStmt = stmt.detectedAccountKind == AccountKind.CREDIT_CARD

    val accountsById = remember(accounts) { accounts.associateBy { it.id } }
    val categoriesById = remember(categories) { categories.associateBy { it.id } }
    val streamsById = remember(streams) { streams.associateBy { it.id } }
    val investmentsById = remember(investments) { investments.associateBy { it.id } }
    val loansById = remember(emiLoans) { emiLoans.associateBy { it.id } }
    val peopleById = remember(people) { people.associateBy { it.id } }
    val timelinesById = remember(timelines) { timelines.associateBy { it.id } }
    val rawExistingEntries = remember(existingEntries) { existingEntries.map { it.entry } }

    var rows by remember(prepared) { mutableStateOf(prepared.rows) }
    var expandedRowIndex by remember(prepared) { mutableStateOf<Int?>(null) }
    var activeFilter by remember(prepared) {
        mutableStateOf(if (prepared.newCount > 0) StmtFilterTab.NEW else StmtFilterTab.ALL)
    }

    var showAccountPicker by remember { mutableStateOf(false) }
    var showCreateAccountDialog by remember { mutableStateOf(false) }
    var showFromDatePicker by remember { mutableStateOf(false) }
    var showToDatePicker by remember { mutableStateOf(false) }
    var isCustomRange by remember(prepared.fromEpochDay, prepared.toEpochDay) {
        mutableStateOf(prepared.fromEpochDay != null || prepared.toEpochDay != null)
    }
    var pendingCreateInvRowIdx by remember { mutableStateOf<Int?>(null) }
    var pendingCreatePersonRowIdx by remember { mutableStateOf<Int?>(null) }

    val selectedAccId = prepared.matchedAccountId
    val selectedAcc = selectedAccId?.let { accountsById[it] }

    val liveBalanceCheck = remember(stmt, selectedAcc, rows, rawExistingEntries) {
        if (selectedAcc != null) {
            StatementImportEngine.computeBalanceCheck(stmt, selectedAcc, rows, rawExistingEntries)
        } else null
    }

    val newRowsCount = remember(rows) { rows.count { it.duplicateStatus == StatementDuplicateStatus.NONE } }
    val dupRowsCount = remember(rows) { rows.count { it.duplicateStatus != StatementDuplicateStatus.NONE } }
    val selectedRows = remember(rows) { rows.filter { it.selected } }
    val incompleteCount = remember(selectedRows, selectedAccId, peopleById, spec) {
        selectedRows.count { r ->
            !isStatementRowReadyToConfirm(r, selectedAccId) ||
                validateStatementRowIouError(r, peopleById, spec) != null
        }
    }

    val visibleRows = remember(rows, activeFilter) {
        when (activeFilter) {
            StmtFilterTab.NEW -> rows.filter { it.duplicateStatus == StatementDuplicateStatus.NONE }
            StmtFilterTab.DUPLICATES -> rows.filter { it.duplicateStatus != StatementDuplicateStatus.NONE }
            StmtFilterTab.ALL -> rows
        }
    }

    val stmtMinDay = remember(stmt) { stmt.statementStartEpochDay ?: stmt.rows.minOfOrNull { it.epochDay } ?: Dates.todayEpochDay() }
    val stmtMaxDay = remember(stmt) { stmt.statementEndEpochDay ?: stmt.rows.maxOfOrNull { it.epochDay } ?: Dates.todayEpochDay() }
    val stmtRangeLabel = remember(stmt, stmtMinDay, stmtMaxDay) { Dates.formatDateRange(stmtMinDay, stmtMaxDay) }

    val eligibleAccounts = remember(accounts, isCardStmt) {
        accounts.filter { !it.archived && if (isCardStmt) it.kind == AccountKind.CREDIT_CARD else (AccountKind.isLiquid(it.kind) && it.kind != AccountKind.CASH) }
    }

    fun updateRow(rowIdx: Int, transform: (PreparedStatementRow) -> PreparedStatementRow) {
        rows = rows.map { if (it.rowIndex == rowIdx) transform(it) else it }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = t.bg,
        dragHandle = { BottomSheetDefaults.DragHandle(color = t.textFaint) },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .navigationBarsPadding()
        ) {
            // Header
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp)
                    .padding(bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Review Statement", style = MaterialTheme.typography.headlineSmall, color = t.text)
                        if (stmt.summaryVerified) {
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(Palette.income.copy(alpha = 0.16f))
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    "✓ Verified",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = Palette.income,
                                )
                            }
                        }
                    }
                    val tailStr = stmt.accountLast4.takeIf { it.isNotBlank() }?.let { " ••$it" }.orEmpty()
                    Text(
                        "${stmt.institutionName}$tailStr · $stmtRangeLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, "Close", tint = t.textMuted)
                }
            }

            if (isLoading) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                    color = t.accentStrong,
                    trackColor = t.cardAlt,
                )
                Spacer(Modifier.height(6.dp))
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Account & Date Scope Card
                item(key = "stmt_scope_card") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(t.card)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        // Account Match Row
                        if (selectedAcc != null) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(selectedAcc.emoji, fontSize = 20.sp)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(selectedAcc.name, style = MaterialTheme.typography.titleSmall, color = t.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val accTail = selectedAcc.last4Digits.takeIf { it.isNotBlank() }?.let { "••$it · " }.orEmpty()
                                    Text(
                                        "${accTail}${if (isCardStmt) "Credit Card" else "Bank Account"}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = t.textMuted,
                                    )
                                }
                                TextButton(onClick = { showAccountPicker = true }) {
                                    Text("Change", color = t.accentStrong)
                                }
                            }
                        } else {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Palette.warning.copy(alpha = 0.12f))
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    "No matching ${if (isCardStmt) "credit card" else "bank account"} found in Tally",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = t.text,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { showCreateAccountDialog = true },
                                        colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Text("+ Create Account", color = Color.White, style = MaterialTheme.typography.labelMedium)
                                    }
                                    if (eligibleAccounts.isNotEmpty()) {
                                        OutlinedButton(
                                            onClick = { showAccountPicker = true },
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        ) {
                                            Text("Link Existing", color = t.text, style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = t.divider)

                        // Full Statement vs Custom Range Toggle
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(50))
                                .background(t.cardAlt)
                                .padding(3.dp)
                        ) {
                            listOf(false to "Full Statement", true to "Custom Range").forEach { (custom, label) ->
                                val active = isCustomRange == custom
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(50))
                                        .background(if (active) t.card else Color.Transparent)
                                        .clickable {
                                            isCustomRange = custom
                                            if (!custom) {
                                                onChangeScope(selectedAccId, null, null)
                                            } else {
                                                onChangeScope(
                                                    selectedAccId,
                                                    prepared.fromEpochDay ?: stmtMinDay,
                                                    prepared.toEpochDay ?: stmtMaxDay,
                                                )
                                            }
                                        }
                                        .padding(vertical = 7.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (active) t.text else t.textMuted,
                                    )
                                }
                            }
                        }

                        if (isCustomRange) {
                            val fromDay = prepared.fromEpochDay ?: stmtMinDay
                            val toDay = prepared.toEpochDay ?: stmtMaxDay
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                StmtSmallActionPill(
                                    text = "From: ${Dates.formatFullDate(fromDay)}",
                                    selected = true,
                                    modifier = Modifier.weight(1f),
                                    onClick = { showFromDatePicker = true },
                                )
                                StmtSmallActionPill(
                                    text = "To: ${Dates.formatFullDate(toDay)}",
                                    selected = true,
                                    modifier = Modifier.weight(1f),
                                    onClick = { showToDatePicker = true },
                                )
                            }
                        }

                        // Passive Closing Balance Verification Banner
                        liveBalanceCheck?.let { check ->
                            val bgColor = if (check.isExactMatch) Palette.income.copy(alpha = 0.14f) else t.cardAlt
                            val fgColor = if (check.isExactMatch) Palette.income else t.textMuted
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(bgColor)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    if (check.isExactMatch) Icons.Rounded.Verified else Icons.Rounded.Info,
                                    null,
                                    tint = fgColor,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    if (check.isExactMatch) {
                                        "Matches statement closing balance (${MoneyFormat.format(check.statementClosingBalanceMinor, spec)})"
                                    } else {
                                        "Statement closing: ${MoneyFormat.format(check.statementClosingBalanceMinor, spec)} · Projected Tally: ${MoneyFormat.format(check.projectedBalanceAtStatementEndMinor, spec)}"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (check.isExactMatch) fgColor else t.text,
                                )
                            }
                        }
                    }
                }

                // Filter Tabs + Bulk Selection Row
                item(key = "stmt_filter_bar") {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            StmtFilterChip("New ($newRowsCount)", activeFilter == StmtFilterTab.NEW) { activeFilter = StmtFilterTab.NEW }
                            StmtFilterChip("Already in Tally ($dupRowsCount)", activeFilter == StmtFilterTab.DUPLICATES) { activeFilter = StmtFilterTab.DUPLICATES }
                            StmtFilterChip("All (${rows.size})", activeFilter == StmtFilterTab.ALL) { activeFilter = StmtFilterTab.ALL }
                        }
                        if (visibleRows.isNotEmpty()) {
                            val allVisibleSelected = visibleRows.all { it.selected }
                            Text(
                                if (allVisibleSelected) "Clear" else "Select all",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = t.accentStrong,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        val visIds = visibleRows.map { it.rowIndex }.toSet()
                                        rows = rows.map { r ->
                                            if (r.rowIndex in visIds) r.copy(selected = !allVisibleSelected) else r
                                        }
                                    }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            )
                        }
                    }
                }

                if (visibleRows.isEmpty()) {
                    item(key = "stmt_empty") {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(t.card)
                                .padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                if (activeFilter == StmtFilterTab.NEW) "All entries in this range are already in Tally ✓"
                                else "No rows match this filter",
                                style = MaterialTheme.typography.bodyMedium,
                                color = t.textMuted,
                            )
                        }
                    }
                } else {
                    items(visibleRows, key = { it.rowIndex }) { row ->
                        val isExpanded = expandedRowIndex == row.rowIndex
                        StatementRowCard(
                            row = row,
                            isExpanded = isExpanded,
                            statementAccountId = selectedAccId,
                            accounts = accounts,
                            accountsById = accountsById,
                            categories = categories,
                            categoriesById = categoriesById,
                            streams = streams,
                            streamsById = streamsById,
                            investments = investments,
                            investmentsById = investmentsById,
                            emiLoans = emiLoans,
                            loansById = loansById,
                            people = people,
                            peopleById = peopleById,
                            timelines = timelines,
                            timelinesById = timelinesById,
                            onToggleSelected = { checked ->
                                updateRow(row.rowIndex) { it.copy(selected = checked) }
                            },
                            onToggleExpand = {
                                expandedRowIndex = if (isExpanded) null else row.rowIndex
                            },
                            onUpdateRow = { updated ->
                                updateRow(row.rowIndex) { updated }
                            },
                            onRequestAddInvestment = { pendingCreateInvRowIdx = row.rowIndex },
                            onRequestAddPerson = { pendingCreatePersonRowIdx = row.rowIndex },
                        )
                    }
                }

                item(key = "stmt_bottom_spacer") {
                    Spacer(Modifier.height(8.dp))
                }
            }

            // Sticky Bottom Action Bar
            Surface(
                color = t.card,
                tonalElevation = 0.dp,
                shadowElevation = 6.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                val canCommit = selectedAccId != null && selectedRows.isNotEmpty() && incompleteCount == 0 && !isLoading
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val hintText = when {
                        selectedAccId == null -> "Create or link an account above to import"
                        selectedRows.isEmpty() -> "Select at least one row to import"
                        incompleteCount > 0 -> "$incompleteCount selected ${if (incompleteCount == 1) "row needs" else "rows need"} details — tap to edit"
                        else -> "${selectedRows.size} selected · ${dupRowsCount} skipped as duplicates"
                    }
                    Text(
                        hintText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (incompleteCount > 0 || selectedAccId == null) Palette.warning else t.textMuted,
                    )
                    Button(
                        onClick = {
                            if (canCommit && selectedAccId != null) {
                                val label = "${stmt.institutionName}${stmt.accountLast4.takeIf { it.isNotBlank() }?.let { " ••$it" }.orEmpty()}"
                                onCommit(selectedAccId, selectedRows, label)
                            } else if (hintText.isNotBlank()) {
                                onShowHint(hintText)
                            }
                        },
                        enabled = canCommit,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = t.accentStrong,
                            disabledContainerColor = t.cardAlt,
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp),
                    ) {
                        Text(
                            if (selectedRows.isEmpty()) "Import Selected" else "Import ${selectedRows.size} Selected",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = if (canCommit) Color.White else t.textFaint,
                        )
                    }
                }
            }
        }
    }

    // Account Picker Dialog
    if (showAccountPicker) {
        AlertDialog(
            onDismissRequest = { showAccountPicker = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Choose ${if (isCardStmt) "Credit Card" else "Bank Account"}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    eligibleAccounts.forEach { acc ->
                        val active = acc.id == selectedAccId
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (active) t.accentSoft else t.cardAlt)
                                .clickable {
                                    showAccountPicker = false
                                    onChangeScope(acc.id, prepared.fromEpochDay, prepared.toEpochDay)
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(acc.emoji, fontSize = 18.sp)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(acc.name, style = MaterialTheme.typography.titleSmall, color = t.text)
                                if (acc.last4Digits.isNotBlank()) {
                                    Text("••${acc.last4Digits}", style = MaterialTheme.typography.bodySmall, color = t.textMuted)
                                }
                            }
                            if (active) Icon(Icons.Rounded.CheckCircle, null, tint = t.accentStrong, modifier = Modifier.size(18.dp))
                        }
                    }
                    HorizontalDivider(color = t.divider)
                    TextButton(
                        onClick = {
                            showAccountPicker = false
                            showCreateAccountDialog = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("+ Create New ${if (isCardStmt) "Credit Card" else "Bank Account"}", color = t.accentStrong)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAccountPicker = false }) { Text("Close") }
            },
        )
    }

    // Create Account Dialog
    if (showCreateAccountDialog) {
        val defaultName = remember(stmt) {
            val base = stmt.institutionName.ifBlank { if (isCardStmt) "Credit Card" else "Bank Account" }
            if (stmt.accountLast4.length == 4 && !base.contains(stmt.accountLast4)) "$base ••${stmt.accountLast4}" else base
        }
        var accName by remember { mutableStateOf(defaultName) }
        var balOrLimitInput by remember {
            val prefill = if (isCardStmt) stmt.creditLimitMinor else stmt.openingBalanceMinor
            mutableStateOf(prefill?.let { MoneyFormat.formatPlainInput(it, spec) }.orEmpty())
        }
        AlertDialog(
            onDismissRequest = { showCreateAccountDialog = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Create ${if (isCardStmt) "Credit Card" else "Bank Account"}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = accName,
                        onValueChange = { accName = it },
                        label = { Text("Account name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = balOrLimitInput,
                        onValueChange = { balOrLimitInput = it },
                        label = { Text(if (isCardStmt) "Credit limit (${spec.symbol.trim()})" else "Opening balance (${spec.symbol.trim()})") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (stmt.accountLast4.isNotBlank()) {
                        Text(
                            "Linked last 4 digits: ••${stmt.accountLast4}",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val parsedMinor = MoneyFormat.parseInputToMinor(balOrLimitInput, spec) ?: 0L
                        showCreateAccountDialog = false
                        onCreateAccount(stmt, accName, parsedMinor)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong),
                ) { Text("Create & Link", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { showCreateAccountDialog = false }) { Text("Cancel") }
            },
        )
    }

    // Inline + Add Investment Bucket Dialog
    pendingCreateInvRowIdx?.let { targetRowIdx ->
        var invName by remember { mutableStateOf("") }
        var principalText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pendingCreateInvRowIdx = null },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Add Investment Bucket") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = invName,
                        onValueChange = { invName = it },
                        label = { Text("e.g. Parag Parikh Flexi Cap SIP") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = principalText,
                        onValueChange = { principalText = it },
                        label = { Text("Existing principal before statement (optional)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = invName.isNotBlank(),
                    onClick = {
                        val principal = MoneyFormat.parseInputToMinor(principalText, spec) ?: 0L
                        val nm = invName.trim()
                        pendingCreateInvRowIdx = null
                        onCreateInvestment(nm, AssetClass.MUTUAL_FUND, "📈", principal) { newId ->
                            updateRow(targetRowIdx) { it.copy(suggestedInvestmentId = newId) }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong),
                ) { Text("Add & Link", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { pendingCreateInvRowIdx = null }) { Text("Cancel") }
            },
        )
    }

    // Inline + Add Person Dialog
    pendingCreatePersonRowIdx?.let { targetRowIdx ->
        var pName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pendingCreatePersonRowIdx = null },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Add Person") },
            text = {
                OutlinedTextField(
                    value = pName,
                    onValueChange = { pName = it },
                    label = { Text("Name") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = pName.isNotBlank(),
                    onClick = {
                        val nm = pName.trim()
                        pendingCreatePersonRowIdx = null
                        onCreatePerson(nm) { newId ->
                            updateRow(targetRowIdx) { it.copy(suggestedPersonId = newId) }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong),
                ) { Text("Add & Link", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { pendingCreatePersonRowIdx = null }) { Text("Cancel") }
            },
        )
    }

    // Custom Range Date Pickers
    if (showFromDatePicker) {
        val curFrom = prepared.fromEpochDay ?: stmtMinDay
        val state = rememberDatePickerState(
            initialSelectedDateMillis = LocalDate.ofEpochDay(curFrom).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        )
        DatePickerDialog(
            onDismissRequest = { showFromDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    val millis = state.selectedDateMillis
                    showFromDatePicker = false
                    if (millis != null) {
                        val picked = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
                        val endDay = (prepared.toEpochDay ?: stmtMaxDay).coerceAtLeast(picked)
                        onChangeScope(selectedAccId, picked, endDay)
                    }
                }) { Text("OK", color = t.accentStrong) }
            },
            dismissButton = { TextButton(onClick = { showFromDatePicker = false }) { Text("Cancel") } },
        ) {
            DatePicker(state = state)
        }
    }

    if (showToDatePicker) {
        val curTo = prepared.toEpochDay ?: stmtMaxDay
        val state = rememberDatePickerState(
            initialSelectedDateMillis = LocalDate.ofEpochDay(curTo).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        )
        DatePickerDialog(
            onDismissRequest = { showToDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    val millis = state.selectedDateMillis
                    showToDatePicker = false
                    if (millis != null) {
                        val picked = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
                        val startDay = (prepared.fromEpochDay ?: stmtMinDay).coerceAtMost(picked)
                        onChangeScope(selectedAccId, startDay, picked)
                    }
                }) { Text("OK", color = t.accentStrong) }
            },
            dismissButton = { TextButton(onClick = { showToDatePicker = false }) { Text("Cancel") } },
        ) {
            DatePicker(state = state)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatementRowCard(
    row: PreparedStatementRow,
    isExpanded: Boolean,
    statementAccountId: Long?,
    accounts: List<Account>,
    accountsById: Map<Long, Account>,
    categories: List<Category>,
    categoriesById: Map<Long, Category>,
    streams: List<IncomeStream>,
    streamsById: Map<Long, IncomeStream>,
    investments: List<Investment>,
    investmentsById: Map<Long, Investment>,
    emiLoans: List<EmiLoan>,
    loansById: Map<Long, EmiLoan>,
    people: List<Person>,
    peopleById: Map<Long, Person>,
    timelines: List<TimelineEvent>,
    timelinesById: Map<Long, TimelineEvent>,
    onToggleSelected: (Boolean) -> Unit,
    onToggleExpand: () -> Unit,
    onUpdateRow: (PreparedStatementRow) -> Unit,
    onRequestAddInvestment: () -> Unit,
    onRequestAddPerson: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current

    val isIncomeRefund = row.detectedType == EntryType.INCOME && row.suggestedStreamId == null
    val iouError = validateStatementRowIouError(row, peopleById, spec)
    val isIncomplete = row.selected && (!isStatementRowReadyToConfirm(row, statementAccountId) || iouError != null)

    val typeColor = when {
        row.detectedType == EntryType.INCOME && !isIncomeRefund -> Palette.income
        row.detectedType == EntryType.INCOME && isIncomeRefund -> Palette.income
        row.detectedType == EntryType.ACCOUNT_TRANSFER || row.detectedType == EntryType.CARD_BILL_PAYMENT -> Palette.transfer
        row.detectedType == EntryType.INVEST_BUY || row.detectedType == EntryType.INVEST_SELL -> Palette.invest
        else -> t.text
    }

    val amountPrefix = if (row.rawRow.isCredit) "+" else "−"

    val subLabel = remember(row, categoriesById, streamsById, investmentsById, loansById, peopleById, accountsById, timelinesById) {
        val parts = mutableListOf<String>()
        parts.add(Dates.formatDayLabel(row.rawRow.epochDay))
        when (row.detectedType) {
            EntryType.EXPENSE -> {
                categoriesById[row.suggestedCategoryId]?.let { parts.add("${it.emoji} ${it.name}") } ?: parts.add("Expense")
            }
            EntryType.LOAN_EMI_PAYMENT -> {
                loansById[row.suggestedEmiLoanId]?.let { parts.add("📆 ${it.title}") } ?: parts.add("📆 Loan EMI")
            }
            EntryType.INCOME -> {
                if (row.suggestedStreamId == null) {
                    val catName = categoriesById[row.suggestedCategoryId]?.name
                    parts.add(if (catName != null) "↩️ Refund · $catName" else "↩️ Refund")
                } else {
                    streamsById[row.suggestedStreamId]?.let { parts.add("${it.emoji} ${it.name}") } ?: parts.add("Income")
                }
            }
            EntryType.ACCOUNT_TRANSFER -> {
                val from = accountsById[row.accountId]?.name ?: "Bank"
                val to = accountsById[row.targetAccountId]?.name ?: "Account"
                parts.add("⇄ $from → $to")
            }
            EntryType.CARD_BILL_PAYMENT -> {
                val card = accountsById[row.targetAccountId]?.name ?: "Card"
                parts.add("💳 Bill · $card")
            }
            EntryType.INVEST_BUY -> {
                investmentsById[row.suggestedInvestmentId]?.let { parts.add("📈 ${it.name}") } ?: parts.add("📈 Invest / SIP")
            }
            EntryType.INVEST_SELL -> {
                investmentsById[row.suggestedInvestmentId]?.let { parts.add("↩️ Withdraw · ${it.name}") } ?: parts.add("↩️ Withdraw")
            }
            EntryType.IOU_LEND, EntryType.IOU_BORROW, EntryType.IOU_SETTLE_IN, EntryType.IOU_SETTLE_OUT -> {
                val pName = peopleById[row.suggestedPersonId]?.name
                val dirLabel = EntryType.humanLabel(row.detectedType)
                parts.add(if (pName != null) "$dirLabel · $pName" else dirLabel)
            }
        }
        timelinesById[row.suggestedTimelineId]?.let { parts.add("${it.emoji} ${it.name}") }
        parts.joinToString(" · ")
    }

    val dupLabel = when (row.duplicateStatus) {
        StatementDuplicateStatus.EXACT_REF_MATCH -> "Already in Tally · Ref Match"
        StatementDuplicateStatus.CROSS_ACCOUNT_MATCH -> "Already in Tally · Cross-Account"
        StatementDuplicateStatus.FUZZY_MANUAL_MATCH -> "Possible Duplicate"
        StatementDuplicateStatus.NONE -> null
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(t.card)
            .border(
                width = if (isIncomplete) 1.dp else 0.dp,
                color = if (isIncomplete) Palette.warning.copy(alpha = 0.7f) else Color.Transparent,
                shape = RoundedCornerShape(18.dp),
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpand),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = row.selected,
                onCheckedChange = onToggleSelected,
                colors = CheckboxDefaults.colors(checkedColor = t.accentStrong, uncheckedColor = t.textFaint),
                modifier = Modifier.size(36.dp),
            )
            Spacer(Modifier.width(4.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    row.suggestedTitle.ifBlank { "Transaction" },
                    style = MaterialTheme.typography.titleSmall,
                    color = if (row.selected) t.text else t.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    subLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (dupLabel != null) {
                    Spacer(Modifier.height(3.dp))
                    val pillColor = if (row.duplicateStatus == StatementDuplicateStatus.FUZZY_MANUAL_MATCH) Palette.warning else Palette.income
                    Text(
                        if (row.matchedExistingTitle != null) "$dupLabel (${row.matchedExistingTitle})" else dupLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = pillColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(pillColor.copy(alpha = 0.13f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                } else if (isIncomplete) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        iouError ?: "Tap to select missing account / target",
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.warning,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(amountPrefix, style = MaterialTheme.typography.titleSmall, color = typeColor)
                    MoneyText(row.rawRow.amountMinor, style = MaterialTheme.typography.titleSmall, color = typeColor)
                }
                Icon(
                    if (isExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = t.textFaint,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        AnimatedVisibility(visible = isExpanded) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, start = 6.dp, end = 6.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HorizontalDivider(color = t.divider)

                OutlinedTextField(
                    value = row.suggestedTitle,
                    onValueChange = { onUpdateRow(row.copy(suggestedTitle = it)) },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                // Unified 4 Main Types matching QuickLogSheet & SmsReviewSheet
                val mainGroup = when (row.detectedType) {
                    EntryType.EXPENSE, EntryType.LOAN_EMI_PAYMENT -> 0
                    EntryType.INCOME -> 1
                    EntryType.ACCOUNT_TRANSFER, EntryType.CARD_BILL_PAYMENT,
                    EntryType.IOU_LEND, EntryType.IOU_BORROW,
                    EntryType.IOU_SETTLE_IN, EntryType.IOU_SETTLE_OUT -> 2
                    else -> 3
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        0 to "💸 Expense",
                        1 to "💰 Income",
                        2 to "⇄ Transfer",
                        3 to "📈 Invest",
                    ).forEach { (grp, label) ->
                        StmtFilterChip(label, mainGroup == grp) {
                            when (grp) {
                                0 -> onUpdateRow(
                                    row.copy(
                                        detectedType = EntryType.EXPENSE,
                                        accountId = statementAccountId,
                                        targetAccountId = null,
                                        suggestedCategoryId = row.suggestedCategoryId ?: categories.firstOrNull()?.id,
                                        suggestedStreamId = null,
                                        suggestedInvestmentId = null,
                                        suggestedEmiLoanId = null,
                                        suggestedPersonId = null,
                                    )
                                )
                                1 -> onUpdateRow(
                                    row.copy(
                                        detectedType = EntryType.INCOME,
                                        accountId = statementAccountId,
                                        targetAccountId = null,
                                        suggestedStreamId = row.suggestedStreamId ?: streams.firstOrNull()?.id,
                                        suggestedCategoryId = null,
                                        suggestedInvestmentId = null,
                                        suggestedEmiLoanId = null,
                                        suggestedPersonId = null,
                                    )
                                )
                                2 -> {
                                    val otherLiquid = accounts.firstOrNull { !it.archived && AccountKind.isLiquid(it.kind) && it.kind != AccountKind.CASH && it.id != statementAccountId }
                                    val isCredit = row.rawRow.isCredit
                                    onUpdateRow(
                                        row.copy(
                                            detectedType = EntryType.ACCOUNT_TRANSFER,
                                            accountId = if (isCredit) otherLiquid?.id else statementAccountId,
                                            targetAccountId = if (isCredit) statementAccountId else otherLiquid?.id,
                                            suggestedCategoryId = null,
                                            suggestedStreamId = null,
                                            suggestedInvestmentId = null,
                                            suggestedEmiLoanId = null,
                                            suggestedPersonId = null,
                                        )
                                    )
                                }
                                3 -> {
                                    val tType = if (row.rawRow.isCredit) EntryType.INVEST_SELL else EntryType.INVEST_BUY
                                    onUpdateRow(
                                        row.copy(
                                            detectedType = tType,
                                            accountId = statementAccountId,
                                            targetAccountId = null,
                                            suggestedInvestmentId = row.suggestedInvestmentId ?: investments.firstOrNull()?.id,
                                            suggestedCategoryId = null,
                                            suggestedStreamId = null,
                                            suggestedEmiLoanId = null,
                                            suggestedPersonId = null,
                                        )
                                    )
                                }
                            }
                        }
                    }
                }

                // Sub-Type & Target Controls per Main Group
                when (mainGroup) {
                    0 -> {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            categories.filter { !it.archived }.forEach { cat ->
                                StmtSmallActionPill(
                                    text = "${cat.emoji} ${cat.name}",
                                    selected = row.detectedType == EntryType.EXPENSE && row.suggestedCategoryId == cat.id,
                                ) {
                                    onUpdateRow(row.copy(detectedType = EntryType.EXPENSE, suggestedCategoryId = cat.id, suggestedEmiLoanId = null))
                                }
                            }
                            if (emiLoans.any { it.active }) {
                                StmtSmallActionPill(
                                    text = "📆 Loan EMI",
                                    selected = row.detectedType == EntryType.LOAN_EMI_PAYMENT,
                                ) {
                                    val firstLoan = emiLoans.firstOrNull { it.active }
                                    onUpdateRow(row.copy(detectedType = EntryType.LOAN_EMI_PAYMENT, suggestedCategoryId = null, suggestedEmiLoanId = firstLoan?.id))
                                }
                            }
                        }
                        if (row.detectedType == EntryType.LOAN_EMI_PAYMENT) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                emiLoans.filter { it.active }.forEach { loan ->
                                    StmtSmallActionPill(
                                        text = "${loan.emoji} ${loan.title}",
                                        selected = row.suggestedEmiLoanId == loan.id,
                                    ) {
                                        onUpdateRow(row.copy(suggestedEmiLoanId = loan.id))
                                    }
                                }
                            }
                        }
                    }
                    1 -> {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            StmtSmallActionPill(
                                text = "↩️ Refund",
                                selected = row.suggestedStreamId == null,
                            ) {
                                onUpdateRow(row.copy(suggestedStreamId = null, suggestedCategoryId = row.suggestedCategoryId ?: categories.firstOrNull()?.id))
                            }
                            streams.filter { !it.archived }.forEach { st ->
                                StmtSmallActionPill(
                                    text = "${st.emoji} ${st.name}",
                                    selected = row.suggestedStreamId == st.id,
                                ) {
                                    onUpdateRow(row.copy(suggestedStreamId = st.id, suggestedCategoryId = null))
                                }
                            }
                        }
                        if (row.suggestedStreamId == null) {
                            Text("Refunded category", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                categories.filter { !it.archived }.forEach { cat ->
                                    StmtSmallActionPill(
                                        text = "${cat.emoji} ${cat.name}",
                                        selected = row.suggestedCategoryId == cat.id,
                                    ) {
                                        onUpdateRow(row.copy(suggestedCategoryId = cat.id))
                                    }
                                }
                            }
                        }
                    }
                    2 -> {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                EntryType.ACCOUNT_TRANSFER to "⇄ Account Transfer",
                                EntryType.CARD_BILL_PAYMENT to "💳 Card Bill",
                                EntryType.IOU_SETTLE_IN to "↙ Got Paid Back",
                                EntryType.IOU_LEND to "↗ Lent to",
                                EntryType.IOU_BORROW to "↙ I Borrowed",
                                EntryType.IOU_SETTLE_OUT to "↗ I Repaid",
                            ).forEach { (typeKey, lbl) ->
                                StmtSmallActionPill(lbl, row.detectedType == typeKey) {
                                    when (typeKey) {
                                        EntryType.ACCOUNT_TRANSFER -> {
                                            val other = accounts.firstOrNull { !it.archived && AccountKind.isLiquid(it.kind) && it.kind != AccountKind.CASH && it.id != statementAccountId }
                                            onUpdateRow(
                                                row.copy(
                                                    detectedType = typeKey,
                                                    accountId = if (row.rawRow.isCredit) other?.id else statementAccountId,
                                                    targetAccountId = if (row.rawRow.isCredit) statementAccountId else other?.id,
                                                    suggestedPersonId = null,
                                                )
                                            )
                                        }
                                        EntryType.CARD_BILL_PAYMENT -> {
                                            val isCard = statementAccountId?.let { accountsById[it]?.kind == AccountKind.CREDIT_CARD } == true
                                            val bank = accounts.firstOrNull { !it.archived && AccountKind.isLiquid(it.kind) && it.kind != AccountKind.CASH }
                                            val card = accounts.firstOrNull { !it.archived && it.kind == AccountKind.CREDIT_CARD }
                                            onUpdateRow(
                                                row.copy(
                                                    detectedType = typeKey,
                                                    accountId = if (isCard) bank?.id else statementAccountId,
                                                    targetAccountId = if (isCard) statementAccountId else card?.id,
                                                    suggestedPersonId = null,
                                                )
                                            )
                                        }
                                        else -> {
                                            onUpdateRow(
                                                row.copy(
                                                    detectedType = typeKey,
                                                    accountId = statementAccountId,
                                                    targetAccountId = null,
                                                    suggestedPersonId = row.suggestedPersonId ?: people.firstOrNull { !it.archived }?.id,
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        when (row.detectedType) {
                            EntryType.ACCOUNT_TRANSFER -> {
                                val others = accounts.filter { !it.archived && AccountKind.isLiquid(it.kind) && it.id != statementAccountId }
                                Text(if (row.rawRow.isCredit) "From account" else "To account", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    others.forEach { acc ->
                                        val isChosen = if (row.rawRow.isCredit) row.accountId == acc.id else row.targetAccountId == acc.id
                                        StmtSmallActionPill("${acc.emoji} ${acc.name}", isChosen) {
                                            onUpdateRow(
                                                if (row.rawRow.isCredit) row.copy(accountId = acc.id, targetAccountId = statementAccountId)
                                                else row.copy(accountId = statementAccountId, targetAccountId = acc.id)
                                            )
                                        }
                                    }
                                }
                            }
                            EntryType.CARD_BILL_PAYMENT -> {
                                val isCard = statementAccountId?.let { accountsById[it]?.kind == AccountKind.CREDIT_CARD } == true
                                val pool = accounts.filter { !it.archived && if (isCard) (AccountKind.isLiquid(it.kind) && it.kind != AccountKind.CASH) else it.kind == AccountKind.CREDIT_CARD }
                                Text(if (isCard) "Paid from bank" else "For credit card", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    pool.forEach { acc ->
                                        val isChosen = if (isCard) row.accountId == acc.id else row.targetAccountId == acc.id
                                        StmtSmallActionPill("${acc.emoji} ${acc.name}", isChosen) {
                                            onUpdateRow(
                                                if (isCard) row.copy(accountId = acc.id, targetAccountId = statementAccountId)
                                                else row.copy(accountId = statementAccountId, targetAccountId = acc.id)
                                            )
                                        }
                                    }
                                }
                            }
                            else -> {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    people.filter { !it.archived }.forEach { p ->
                                        StmtSmallActionPill("${p.emoji} ${p.name}", row.suggestedPersonId == p.id) {
                                            onUpdateRow(row.copy(suggestedPersonId = p.id))
                                        }
                                    }
                                    StmtSmallActionPill("+ Add Person", false, onClick = onRequestAddPerson)
                                }
                                if (iouError != null) {
                                    Text(iouError, style = MaterialTheme.typography.labelSmall, color = Palette.warning)
                                }
                            }
                        }
                    }
                    else -> {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            StmtSmallActionPill("📈 Invest / SIP", row.detectedType == EntryType.INVEST_BUY) {
                                onUpdateRow(row.copy(detectedType = EntryType.INVEST_BUY))
                            }
                            StmtSmallActionPill("↩️ Withdraw", row.detectedType == EntryType.INVEST_SELL) {
                                onUpdateRow(row.copy(detectedType = EntryType.INVEST_SELL))
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            investments.filter { !it.archived }.forEach { inv ->
                                StmtSmallActionPill("${inv.emoji} ${inv.name}", row.suggestedInvestmentId == inv.id) {
                                    onUpdateRow(row.copy(suggestedInvestmentId = inv.id))
                                }
                            }
                            StmtSmallActionPill("+ Add Bucket", false, onClick = onRequestAddInvestment)
                        }
                    }
                }

                // Optional Trip attachment for expenses & refunds
                if (timelines.isNotEmpty() && (row.detectedType == EntryType.EXPENSE || isIncomeRefund)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        timelines.filter { !it.archived }.take(4).forEach { trip ->
                            val attached = row.suggestedTimelineId == trip.id
                            StmtSmallActionPill("${trip.emoji} ${trip.name}", attached) {
                                onUpdateRow(row.copy(suggestedTimelineId = if (attached) null else trip.id))
                            }
                        }
                    }
                }

                // Raw Statement Narration Box
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(t.cardAlt)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        row.rawRow.rawNarration,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, lineHeight = 16.sp),
                        color = t.textMuted,
                    )
                    if (row.referenceId.isNotBlank()) {
                        Text(
                            "Ref: ${row.referenceId}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = t.textFaint,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StmtFilterChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val t = tally
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) t.accentSoft else t.cardAlt)
            .border(1.dp, if (selected) t.accentStrong.copy(alpha = 0.45f) else Color.Transparent, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
            color = if (selected) t.accentStrong else t.textMuted,
            maxLines = 1,
        )
    }
}

@Composable
private fun StmtSmallActionPill(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val t = tally
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) t.accentSoft else t.cardAlt)
            .border(1.dp, if (selected) t.accentStrong.copy(alpha = 0.45f) else Color.Transparent, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) t.accentStrong else t.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
