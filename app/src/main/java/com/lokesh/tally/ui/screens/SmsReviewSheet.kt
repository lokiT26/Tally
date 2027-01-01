package com.lokesh.tally.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.components.MoneyText
import com.lokesh.tally.ui.components.fmtMoney
import com.lokesh.tally.ui.theme.LocalCurrencySpec
import com.lokesh.tally.ui.theme.Palette
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.IndianSmsEngine
import com.lokesh.tally.util.MoneyFormat

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SmsReviewSheet(
    pendingItems: List<PendingSmsItem>,
    accounts: List<Account>,
    categories: List<Category>,
    streams: List<IncomeStream>,
    investments: List<Investment>,
    emiLoans: List<EmiLoan>,
    people: List<Person> = emptyList(),
    timelines: List<TimelineEvent> = emptyList(),
    activeTimeline: TimelineEvent? = null,
    existingEntries: List<EntryWithItems>,
    onUpdateDraft: (PendingSmsItem) -> Unit,
    onLiveTitleChange: (String?) -> Unit = {},
    onLinkLast4ToAccount: (accountId: Long, last4: String, asTarget: Boolean) -> Unit,
    onCreateAccountFromSms: (
        pendingItemId: Long,
        asTarget: Boolean,
        name: String,
        kind: String,
        last4Digits: String,
        openingOrLimitMinor: Long,
    ) -> Unit,
    onCreateInvestmentFromSms: (
        pendingItemId: Long,
        name: String,
        assetClass: String,
        emoji: String,
        existingPrincipalMinor: Long,
    ) -> Unit = { _, _, _, _, _ -> },
    onCreatePersonFromSms: (pendingItemId: Long, name: String) -> Unit = { _, _ -> },
    onConfirmItem: (PendingSmsItem) -> Unit,
    onConfirmAllReady: (List<PendingSmsItem>) -> Unit,
    onEditInQuickLog: (PendingSmsItem) -> Unit,
    onDismissItem: (PendingSmsItem) -> Unit,
    onMuteSender: (String) -> Unit,
    onShowHint: (String) -> Unit = {},
    onDismissSheet: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current

    val accountsById = remember(accounts) { accounts.associateBy { it.id } }
    val categoriesById = remember(categories) { categories.associateBy { it.id } }
    val streamsById = remember(streams) { streams.associateBy { it.id } }
    val investmentsById = remember(investments) { investments.associateBy { it.id } }
    val loansById = remember(emiLoans) { emiLoans.associateBy { it.id } }
    val peopleById = remember(people) { people.associateBy { it.id } }
    val timelinesById = remember(timelines) { timelines.associateBy { it.id } }

    val readyItems = remember(pendingItems, spec.code, investmentsById, loansById, peopleById) {
        pendingItems.filter { item ->
            isPendingSmsReadyToConfirm(item, spec.code) &&
                ((item.detectedType != EntryType.INVEST_BUY && item.detectedType != EntryType.INVEST_SELL) || investmentsById.containsKey(item.suggestedInvestmentId)) &&
                (item.detectedType != EntryType.LOAN_EMI_PAYMENT || loansById.containsKey(item.suggestedEmiLoanId)) &&
                (!item.detectedType.startsWith("IOU_") || (peopleById.containsKey(item.suggestedPersonId) && TallyRepository.validatePendingSmsIouError(item, peopleById, spec) == null))
        }
    }
    val pastEntriesRaw = remember(existingEntries) { existingEntries.map { it.entry } }
    val duplicateWarningsById by produceState(
        initialValue = emptyMap<Long, String>(),
        pendingItems, pastEntriesRaw, spec.code,
    ) {
        value = withContext(Dispatchers.Default) {
            TallyRepository.computePendingSmsDuplicateWarnings(pendingItems, pastEntriesRaw, spec.code)
        }
    }
    val smsCardMetaById by produceState(
        initialValue = emptyMap<Long, Pair<String, com.lokesh.tally.util.SmsReviewAssessment>>(),
        pendingItems, spec,
    ) {
        value = withContext(Dispatchers.Default) {
            pendingItems.associate { item ->
                val origTitle = IndianSmsEngine.parse(
                    sender = item.sender,
                    body = item.rawBody,
                    smsTimestampMillis = item.smsTimestampMillis,
                    spec = spec,
                )?.suggestedTitle?.trim()?.takeIf { it.isNotEmpty() }
                    ?: item.merchant.trim().ifBlank { item.suggestedTitle }
                item.id to (origTitle to IndianSmsEngine.assessPendingSms(item))
            }
        }
    }
    var pendingMuteSender by remember { mutableStateOf<String?>(null) }
    var pendingCreateAccountReq by remember { mutableStateOf<SmsNewAccountRequest?>(null) }
    var pendingCreateInvReq by remember { mutableStateOf<SmsNewInvestmentRequest?>(null) }
    var pendingCreatePersonItemId by remember { mutableStateOf<Long?>(null) }
    val liveTitleDrafts = remember { mutableStateMapOf<Long, String>() }

    fun resolveItemWithLiveTitle(item: PendingSmsItem): PendingSmsItem {
        val raw = liveTitleDrafts.remove(item.id) ?: return item
        val cleaned = raw.trim().take(80)
        return if (cleaned.isNotEmpty() && cleaned != item.suggestedTitle) {
            item.copy(suggestedTitle = cleaned)
        } else item
    }

    // Auto-close page once user finishes reviewing everything
    LaunchedEffect(pendingItems.size) {
        if (pendingItems.isEmpty()) {
            onDismissSheet()
        }
    }

    BackHandler { onDismissSheet() }

    Box(
        Modifier
            .fillMaxSize()
            .background(t.bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {}
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 6.dp, end = 14.dp, top = 8.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onDismissSheet) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = t.text)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        "SMS Review & Confirm",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = t.text
                    )
                    Text(
                        "Nothing changes in Tally until you confirm",
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted
                    )
                }
                if (pendingItems.isNotEmpty()) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(t.card)
                            .border(1.dp, t.divider, RoundedCornerShape(50))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            "${pendingItems.size}",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = t.textMuted,
                        )
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(pendingItems, key = { "sms_${it.id}" }, contentType = { "pending_sms" }) { item ->
                    val possibleDup = duplicateWarningsById[item.id]
                    val meta = smsCardMetaById[item.id]
                    PendingSmsReviewCard(
                        item = item,
                        accounts = accounts,
                        accountsById = accountsById,
                        categories = categories,
                        categoriesById = categoriesById,
                        streams = streams,
                        streamsById = streamsById,
                        investments = investments,
                        investmentsById = investmentsById,
                        loansById = loansById,
                        people = people,
                        peopleById = peopleById,
                        timelinesById = timelinesById,
                        activeTimeline = activeTimeline,
                        pastEntries = pastEntriesRaw,
                        possibleDuplicateTitle = possibleDup,
                        precomputedOriginalTitle = meta?.first,
                        precomputedAssessment = meta?.second,
                        onUpdateDraft = onUpdateDraft,
                        onLiveTitleChange = { draft ->
                            if (draft == null) liveTitleDrafts.remove(item.id)
                            else liveTitleDrafts[item.id] = draft
                        },
                        onLinkLast4ToAccount = onLinkLast4ToAccount,
                        onRequestCreateAccount = { asTarget ->
                            val assessment = smsCardMetaById[item.id]?.second ?: IndianSmsEngine.assessPendingSms(item)
                            val isCardDefault = if (asTarget) {
                                item.detectedType == EntryType.CARD_BILL_PAYMENT
                            } else {
                                item.isCreditCardHint
                            }
                            val rawInst = assessment.institutionName
                            val suggestedName = when {
                                asTarget && isCardDefault -> "Credit Card"
                                asTarget -> "Bank Account"
                                isCardDefault && rawInst.isNotBlank() && !rawInst.contains("card", ignoreCase = true) ->
                                    "$rawInst Card"
                                rawInst.isNotBlank() -> rawInst
                                isCardDefault -> "Credit Card"
                                else -> "Bank Account"
                            }
                            val l4 = if (asTarget) item.targetAccountLast4 else item.accountLast4
                            var latestAvlMinor: Long? = null
                            val preTxnOpeningSuggestion = if (!asTarget && !isCardDefault) {
                                val sameAccountPending = if (l4.length >= 2) {
                                    pendingItems.filter { !it.isCreditCardHint && it.accountLast4 == l4 }
                                } else {
                                    listOf(item)
                                }
                                val anchor = sameAccountPending
                                    .filter { it.reportedAvlBalanceMinor != null }
                                    .maxByOrNull { it.smsTimestampMillis }
                                if (anchor?.reportedAvlBalanceMinor != null) {
                                    val avl = anchor.reportedAvlBalanceMinor
                                    latestAvlMinor = avl
                                    val reversedDelta = sameAccountPending
                                        .filter { it.smsTimestampMillis <= anchor.smsTimestampMillis }
                                        .sumOf { pending ->
                                            when (pending.detectedType) {
                                                EntryType.INCOME -> -pending.amountMinor
                                                else -> pending.amountMinor
                                            }
                                        }
                                    (avl + reversedDelta).coerceAtLeast(0L)
                                } else null
                            } else null
                            pendingCreateAccountReq = SmsNewAccountRequest(
                                pendingItemId = item.id,
                                asTarget = asTarget,
                                initialKind = if (isCardDefault) AccountKind.CREDIT_CARD else AccountKind.BANK,
                                suggestedName = suggestedName,
                                suggestedLast4 = l4,
                                suggestedPreTxnOpeningMinor = preTxnOpeningSuggestion,
                                latestSmsAvlMinor = latestAvlMinor,
                                suggestedCardLimitMinor = item.reportedAvlLimitMinor,
                            )
                        },
                        onRequestCreateInvestment = {
                            val genericClearing = item.merchant.lowercase()
                            val cleanSuggested = if (
                                item.merchant.isBlank() ||
                                genericClearing.contains("clearing") ||
                                genericClearing.contains("iccl") ||
                                genericClearing.contains("bse") ||
                                genericClearing.contains("nse") ||
                                genericClearing.contains("cams") ||
                                genericClearing.contains("kfintech")
                            ) "" else item.merchant
                            pendingCreateInvReq = SmsNewInvestmentRequest(
                                pendingItemId = item.id,
                                suggestedName = cleanSuggested,
                            )
                        },
                        onRequestCreatePerson = {
                            pendingCreatePersonItemId = item.id
                        },
                        onConfirm = {
                            val resolved = resolveItemWithLiveTitle(item)
                            if (resolved != item) onUpdateDraft(resolved)
                            onConfirmItem(resolved)
                        },
                        onShowUnreadyHint = onShowHint,
                        onEditInQuickLog = { onEditInQuickLog(item) },
                        onDismiss = { onDismissItem(item) },
                        onRequestMuteSender = { pendingMuteSender = item.sender },
                    )
                }
            }

            if (readyItems.size >= 2) {
                Surface(
                    color = t.card,
                    tonalElevation = 0.dp,
                    shadowElevation = 6.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 12.dp)
                    ) {
                        Button(
                            onClick = {
                                val resolvedList = readyItems.map { readyItem ->
                                    val resolved = resolveItemWithLiveTitle(readyItem)
                                    if (resolved != readyItem) onUpdateDraft(resolved)
                                    resolved
                                }
                                onConfirmAllReady(resolvedList)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
                        ) {
                            Icon(Icons.Rounded.DoneAll, contentDescription = null, tint = Color.White, modifier = Modifier.size(19.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "Confirm All Ready (${readyItems.size})",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = Color.White
                            )
                        }
                    }
                }
            }
        }
    }

    pendingMuteSender?.let { rawSender ->
        val core = IndianSmsEngine.extractSenderCore(rawSender)
        AlertDialog(
            onDismissRequest = { pendingMuteSender = null },
            containerColor = t.card,
            shape = RoundedCornerShape(26.dp),
            title = { Text("Mute Sender \"$core\"?") },
            text = {
                Text(
                    "Future SMS messages from $core ($rawSender) will be ignored by Tally, and any pending items from this sender will be dismissed. You can unmute senders anytime in Settings.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = t.textMuted
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onMuteSender(rawSender)
                        pendingMuteSender = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.danger)
                ) { Text("Mute Sender", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { pendingMuteSender = null }) { Text("Cancel") }
            }
        )
    }

    pendingCreateAccountReq?.let { req ->
        CreateAccountFromSmsDialog(
            req = req,
            onConfirm = { name, kind, last4, openingOrLimitMinor ->
                onCreateAccountFromSms(
                    req.pendingItemId,
                    req.asTarget,
                    name,
                    kind,
                    last4,
                    openingOrLimitMinor,
                )
                pendingCreateAccountReq = null
            },
            onDismiss = { pendingCreateAccountReq = null },
        )
    }

    pendingCreateInvReq?.let { req ->
        CreateInvestmentFromSmsDialog(
            req = req,
            onConfirm = { name, assetClass, emoji, existingPrincipalMinor ->
                onCreateInvestmentFromSms(
                    req.pendingItemId,
                    name,
                    assetClass,
                    emoji,
                    existingPrincipalMinor,
                )
                pendingCreateInvReq = null
            },
            onDismiss = { pendingCreateInvReq = null },
        )
    }

    pendingCreatePersonItemId?.let { pendingId ->
        CreatePersonFromSmsDialog(
            onConfirm = { name ->
                onCreatePersonFromSms(pendingId, name)
                pendingCreatePersonItemId = null
            },
            onDismiss = { pendingCreatePersonItemId = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PendingSmsReviewCard(
    item: PendingSmsItem,
    accounts: List<Account>,
    accountsById: Map<Long, Account>,
    categories: List<Category>,
    categoriesById: Map<Long, Category>,
    streams: List<IncomeStream>,
    streamsById: Map<Long, IncomeStream>,
    investments: List<Investment>,
    investmentsById: Map<Long, Investment>,
    loansById: Map<Long, EmiLoan>,
    people: List<Person>,
    peopleById: Map<Long, Person>,
    timelinesById: Map<Long, TimelineEvent> = emptyMap(),
    activeTimeline: TimelineEvent? = null,
    pastEntries: List<LedgerEntry>,
    possibleDuplicateTitle: String?,
    precomputedOriginalTitle: String? = null,
    precomputedAssessment: com.lokesh.tally.util.SmsReviewAssessment? = null,
    onUpdateDraft: (PendingSmsItem) -> Unit,
    onLiveTitleChange: (String?) -> Unit = {},
    onLinkLast4ToAccount: (accountId: Long, last4: String, asTarget: Boolean) -> Unit,
    onRequestCreateAccount: (asTarget: Boolean) -> Unit,
    onRequestCreateInvestment: () -> Unit,
    onRequestCreatePerson: () -> Unit,
    onConfirm: () -> Unit,
    onShowUnreadyHint: (String) -> Unit,
    onEditInQuickLog: () -> Unit,
    onDismiss: () -> Unit,
    onRequestMuteSender: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    val focusManager = LocalFocusManager.current
    val titleFocusRequester = remember { FocusRequester() }
    var showRawSms by remember { mutableStateOf(false) }
    var showTypeMenu by remember { mutableStateOf(false) }
    var showAccountMenu by remember { mutableStateOf(false) }
    var showTargetMenu by remember { mutableStateOf(false) }
    var showCategoryMenu by remember { mutableStateOf(false) }
    var showSubDetailMenu by remember { mutableStateOf(false) }
    var isEditingTitle by remember(item.id) { mutableStateOf(false) }
    var draftTitle by remember(item.id) { mutableStateOf(item.suggestedTitle) }
    var hasFocusedOnce by remember(item.id, isEditingTitle) { mutableStateOf(false) }

    val originalParsedTitle = remember(item.id, precomputedOriginalTitle, item.merchant, item.suggestedTitle) {
        precomputedOriginalTitle
            ?: item.merchant.trim().ifBlank { item.suggestedTitle }
    }

    LaunchedEffect(item.suggestedTitle) {
        if (!isEditingTitle) {
            draftTitle = item.suggestedTitle
        }
    }

    LaunchedEffect(isEditingTitle) {
        if (isEditingTitle) {
            runCatching { titleFocusRequester.requestFocus() }
        }
    }

    DisposableEffect(item.id) {
        onDispose { onLiveTitleChange(null) }
    }

    val assessment = remember(
        precomputedAssessment,
        item.sender,
        item.rawBody,
        item.detectedType,
        item.accountLast4,
        item.targetAccountLast4,
        item.merchant,
        item.referenceId,
        item.reportedAvlBalanceMinor,
        item.reportedAvlLimitMinor,
    ) {
        precomputedAssessment ?: IndianSmsEngine.assessPendingSms(item)
    }

    val matchedAcc = item.matchedAccountId?.let { accountsById[it] }
    val matchedTargetAcc = item.matchedTargetAccountId?.let { accountsById[it] }
    val matchedCat = item.suggestedCategoryId?.let { categoriesById[it] }
    val matchedStream = item.suggestedStreamId?.let { streamsById[it] }
    val matchedInv = item.suggestedInvestmentId?.let { investmentsById[it] }
    val matchedLoan = item.suggestedEmiLoanId?.let { loansById[it] }
    val matchedPerson = item.suggestedPersonId?.let { peopleById[it] }
    val isIouType = item.detectedType.startsWith("IOU_")
    val isInvestType = item.detectedType == EntryType.INVEST_BUY || item.detectedType == EntryType.INVEST_SELL
    val iouError = remember(item.detectedType, item.suggestedPersonId, item.amountMinor, peopleById, spec) {
        TallyRepository.validatePendingSmsIouError(item, peopleById, spec)
    }
    val needsFxConversion = item.requiresManualCurrencyConversion(spec.code)
    val ready = isPendingSmsReadyToConfirm(item, spec.code) &&
        (!isInvestType || matchedInv != null) &&
        (item.detectedType != EntryType.LOAN_EMI_PAYMENT || matchedLoan != null) &&
        (!isIouType || (matchedPerson != null && iouError == null))
    val isCardCredit = item.detectedType == EntryType.INCOME &&
        (item.isCreditCardHint || matchedAcc?.kind == AccountKind.CREDIT_CARD)
    val isRefundMode = item.detectedType == EntryType.INCOME && (isCardCredit || item.suggestedStreamId == null)
    val effectiveRefundCat = if (isRefundMode) (matchedCat ?: categories.firstOrNull()) else null

    // Backfill auto-suggested category on any staged Refund SMS that has no category yet
    LaunchedEffect(item.id, isRefundMode, item.suggestedCategoryId, categories.size) {
        if (isRefundMode && item.suggestedCategoryId == null && categories.isNotEmpty()) {
            val autoCat = IndianSmsEngine.suggestRefundCategoryId(
                merchant = item.merchant,
                title = item.suggestedTitle,
                rawBody = item.rawBody,
                categories = categories,
                pastEntries = pastEntries,
            ) ?: categories.first().id
            onUpdateDraft(item.copy(suggestedStreamId = null, suggestedCategoryId = autoCat))
        }
    }

    fun persistTitle(raw: String) {
        val cleaned = raw.trim().take(80)
        if (cleaned.isNotEmpty() && cleaned != item.suggestedTitle) {
            val updatedCatId = if (item.detectedType == EntryType.EXPENSE || isRefundMode) {
                val hasDirectMatch = IndianSmsEngine.matchesKnownRetailMerchant(cleaned) ||
                    pastEntries.any { e ->
                        e.type == EntryType.EXPENSE &&
                            e.categoryId != null &&
                            e.title.equals(cleaned, ignoreCase = true)
                    }
                if (hasDirectMatch) {
                    IndianSmsEngine.suggestRefundCategoryId(
                        merchant = cleaned,
                        title = cleaned,
                        rawBody = "",
                        categories = categories,
                        pastEntries = pastEntries,
                    ) ?: item.suggestedCategoryId
                } else item.suggestedCategoryId
            } else item.suggestedCategoryId

            onUpdateDraft(
                item.copy(
                    suggestedTitle = cleaned,
                    suggestedCategoryId = updatedCatId,
                )
            )
        }
    }

    fun finishInlineTitleEdit() {
        val cleaned = draftTitle.trim().take(80)
        val target = cleaned.ifEmpty { originalParsedTitle }
        draftTitle = target
        persistTitle(target)
        onLiveTitleChange(null)
        isEditingTitle = false
        focusManager.clearFocus()
    }

    LaunchedEffect(isEditingTitle, draftTitle) {
        if (isEditingTitle) {
            onLiveTitleChange(draftTitle)
            delay(300L)
            if (draftTitle.trim().isNotEmpty()) {
                persistTitle(draftTitle)
            }
        }
    }

    val mainGroup = when (item.detectedType) {
        EntryType.INCOME -> "INCOME"
        EntryType.CARD_BILL_PAYMENT,
        EntryType.ACCOUNT_TRANSFER,
        EntryType.IOU_LEND,
        EntryType.IOU_BORROW,
        EntryType.IOU_SETTLE_IN,
        EntryType.IOU_SETTLE_OUT -> "TRANSFER"
        EntryType.INVEST_BUY, EntryType.INVEST_SELL -> "INVEST"
        else -> "EXPENSE"
    }
    val isMoneyIn = item.detectedType == EntryType.INCOME ||
        item.detectedType == EntryType.INVEST_SELL ||
        item.detectedType == EntryType.IOU_BORROW ||
        item.detectedType == EntryType.IOU_SETTLE_IN
    val (typeLabel, typeTint, signedMinor, showPlus) = when (mainGroup) {
        "INCOME" -> Quad("💰 Income", Palette.income, item.amountMinor, true)
        "TRANSFER" -> Quad(
            "⇄ Transfer",
            Palette.transfer,
            item.amountMinor,
            isMoneyIn
        )
        "INVEST" -> Quad(
            "📈 Invest",
            Palette.invest,
            item.amountMinor,
            item.detectedType == EntryType.INVEST_SELL
        )
        else -> Quad("💸 Expense", Palette.expense, -item.amountMinor, false)
    }
    val amountColor = if (isMoneyIn) Palette.income else t.text

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(t.card)
            .border(1.dp, t.divider, RoundedCornerShape(22.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        // Top Header: Type Selector + Date + Amount
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(typeTint.copy(alpha = 0.14f))
                            .clickable { showTypeMenu = true }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(typeLabel, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), color = typeTint)
                        Spacer(Modifier.width(3.dp))
                        Icon(Icons.Rounded.KeyboardArrowDown, null, tint = typeTint, modifier = Modifier.size(14.dp))
                    }
                    DropdownMenu(
                        expanded = showTypeMenu,
                        onDismissRequest = { showTypeMenu = false },
                        containerColor = t.card
                    ) {
                        val mainTypeOptions = listOf(
                            "EXPENSE" to "💸 Expense",
                            "INCOME" to "💰 Income",
                            "TRANSFER" to "⇄ Transfer",
                            "INVEST" to "📈 Invest",
                        )
                        mainTypeOptions.forEach { (groupCode, tName) ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        tName,
                                        fontWeight = if (mainGroup == groupCode) FontWeight.Bold else FontWeight.Normal,
                                        color = if (mainGroup == groupCode) t.accentStrong else t.text,
                                    )
                                },
                                onClick = {
                                    if (groupCode == mainGroup) {
                                        showTypeMenu = false
                                        return@DropdownMenuItem
                                    }
                                    val looksRefund = isCardCredit ||
                                        IndianSmsEngine.isRefundLikeTitle(item.suggestedTitle) ||
                                        IndianSmsEngine.isRefundOrWaiverBody(item.rawBody)
                                    val targetType = when (groupCode) {
                                        "INCOME" -> EntryType.INCOME
                                        "TRANSFER" -> when {
                                            item.matchedTargetAccountId != null &&
                                                accountsById[item.matchedTargetAccountId]?.kind == AccountKind.CREDIT_CARD ->
                                                EntryType.CARD_BILL_PAYMENT
                                            item.detectedType == EntryType.INCOME && people.any {
                                                it.name.isNotBlank() && (
                                                    item.merchant.contains(it.name, ignoreCase = true) ||
                                                        item.suggestedTitle.contains(it.name, ignoreCase = true)
                                                    )
                                            } -> EntryType.IOU_SETTLE_IN
                                            else -> EntryType.ACCOUNT_TRANSFER
                                        }
                                        "INVEST" -> if (item.detectedType == EntryType.INCOME) EntryType.INVEST_SELL else EntryType.INVEST_BUY
                                        else -> EntryType.EXPENSE
                                    }
                                    val pickRefund = targetType == EntryType.INCOME && looksRefund
                                    val defCat = when {
                                        targetType == EntryType.EXPENSE ->
                                            item.suggestedCategoryId ?: categories.firstOrNull()?.id
                                        pickRefund ->
                                            item.suggestedCategoryId ?: IndianSmsEngine.suggestRefundCategoryId(
                                                merchant = item.merchant,
                                                title = item.suggestedTitle,
                                                rawBody = item.rawBody,
                                                categories = categories,
                                                pastEntries = pastEntries,
                                            ) ?: categories.firstOrNull()?.id
                                        else -> null
                                    }
                                    val defStream = if (targetType == EntryType.INCOME && !pickRefund) {
                                        item.suggestedStreamId ?: streams.firstOrNull()?.id
                                    } else null
                                    val defInv = if (targetType == EntryType.INVEST_BUY || targetType == EntryType.INVEST_SELL) {
                                        item.suggestedInvestmentId?.takeIf { investmentsById.containsKey(it) }
                                            ?: investments.firstOrNull {
                                                item.suggestedTitle.contains(it.name, ignoreCase = true) ||
                                                    item.rawBody.contains(it.name, ignoreCase = true)
                                            }?.id
                                            ?: investments.firstOrNull()?.id
                                    } else null
                                    val defPerson = if (targetType.startsWith("IOU_")) {
                                        people.firstOrNull {
                                            it.name.isNotBlank() && (
                                                item.merchant.contains(it.name, ignoreCase = true) ||
                                                    item.suggestedTitle.contains(it.name, ignoreCase = true)
                                                )
                                        }?.id ?: people.firstOrNull()?.id
                                    } else null
                                    val defTarget = when (targetType) {
                                        EntryType.CARD_BILL_PAYMENT -> item.matchedTargetAccountId
                                            ?: accounts.firstOrNull { it.kind == AccountKind.CREDIT_CARD && it.id != item.matchedAccountId }?.id
                                        EntryType.ACCOUNT_TRANSFER -> item.matchedTargetAccountId
                                            ?: accounts.firstOrNull { AccountKind.isLiquid(it.kind) && it.id != item.matchedAccountId }?.id
                                        else -> null
                                    }
                                    val requiresLiquidSource = targetType == EntryType.INVEST_BUY ||
                                        targetType == EntryType.INVEST_SELL ||
                                        targetType.startsWith("IOU_") ||
                                        (targetType == EntryType.INCOME && !pickRefund)
                                    val nextAccId = if (requiresLiquidSource && matchedAcc?.kind == AccountKind.CREDIT_CARD) {
                                        accounts.firstOrNull { AccountKind.isLiquid(it.kind) }?.id
                                    } else {
                                        item.matchedAccountId
                                    }
                                    val nextIsCardHint = if (requiresLiquidSource) false else item.isCreditCardHint
                                    val keepTimeline = targetType == EntryType.EXPENSE || pickRefund
                                    onUpdateDraft(
                                        item.copy(
                                            detectedType = targetType,
                                            matchedAccountId = nextAccId,
                                            isCreditCardHint = nextIsCardHint,
                                            suggestedCategoryId = defCat,
                                            suggestedStreamId = defStream,
                                            suggestedInvestmentId = defInv,
                                            suggestedEmiLoanId = null,
                                            suggestedPersonId = defPerson,
                                            suggestedTimelineId = if (keepTimeline) item.suggestedTimelineId else null,
                                            matchedTargetAccountId = defTarget,
                                        )
                                    )
                                    showTypeMenu = false
                                }
                            )
                        }
                    }
                }
                Text(
                    Dates.formatDayLabel(item.epochDay),
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted
                )
            }

            if (needsFxConversion) {
                val fxLabel = item.foreignAmountDisplay.ifBlank { item.detectedCurrencyCode }
                Text(
                    text = fxLabel,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                    color = Palette.warning
                )
            } else {
                MoneyText(
                    amountMinor = signedMinor,
                    showPlus = showPlus,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                    color = amountColor
                )
            }
        }

        // Inline Editable Title + Institution / Confidence / Reference Strip
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (isEditingTitle) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(t.cardAlt)
                        .border(1.dp, t.accentStrong.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    BasicTextField(
                        value = draftTitle,
                        onValueChange = {
                            val next = it.take(80)
                            draftTitle = next
                            onLiveTitleChange(next)
                        },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.titleMedium.copy(color = t.text),
                        cursorBrush = SolidColor(t.accentStrong),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { finishInlineTitleEdit() }),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(titleFocusRequester)
                            .onFocusChanged { state ->
                                if (state.isFocused) {
                                    hasFocusedOnce = true
                                } else if (hasFocusedOnce && isEditingTitle) {
                                    val cleaned = draftTitle.trim().take(80)
                                    val target = cleaned.ifEmpty { originalParsedTitle }
                                    draftTitle = target
                                    persistTitle(target)
                                    onLiveTitleChange(null)
                                    isEditingTitle = false
                                }
                            },
                        decorationBox = { inner ->
                            if (draftTitle.isEmpty()) {
                                Text(
                                    "Transaction title (e.g. Tea @Tapri)",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = t.textFaint,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            inner()
                        }
                    )
                    if (draftTitle.trim() != originalParsedTitle.trim()) {
                        Icon(
                            Icons.Rounded.RestartAlt,
                            contentDescription = "Reset title to SMS default",
                            tint = t.textMuted,
                            modifier = Modifier
                                .size(19.dp)
                                .clip(CircleShape)
                                .clickable {
                                    draftTitle = originalParsedTitle
                                    persistTitle(originalParsedTitle)
                                    onLiveTitleChange(null)
                                }
                        )
                    }
                }
            } else {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            draftTitle = item.suggestedTitle
                            isEditingTitle = true
                        }
                        .padding(vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        item.suggestedTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = t.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Icon(
                        Icons.Rounded.Edit,
                        contentDescription = "Rename title inline",
                        tint = t.textFaint,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }

            // Detected Institution + Reference ID (clean & minimalist — no cryptic "5/5" score pill)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val instIcon = if (item.isCreditCardHint || matchedAcc?.kind == AccountKind.CREDIT_CARD) "💳" else "🏦"
                val instLabel = buildString {
                    append(instIcon)
                    append(' ')
                    append(assessment.displayInstitution)
                    if (assessment.isPairedTwoSms) append(" · Paired 2 SMS")
                }
                Text(
                    text = instLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                    color = t.textMuted,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(t.cardAlt)
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                )

                if (item.referenceId.isNotBlank()) {
                    Text(
                        "Ref: ${item.referenceId}",
                        style = MaterialTheme.typography.labelSmall,
                        color = t.textFaint,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
            }
        }

        if (needsFxConversion) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.warning.copy(alpha = 0.15f))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.CurrencyExchange, null, tint = Palette.warning, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    "Foreign currency (${item.foreignAmountDisplay.ifBlank { item.detectedCurrencyCode }}) — tap Edit to enter billed ${spec.code} amount",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.text
                )
            }
        }

        if (possibleDuplicateTitle != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Palette.warning.copy(alpha = 0.13f))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.WarningAmber, null, tint = Palette.warning, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    "Similar amount (\"$possibleDuplicateTitle\") already logged on this date",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.text
                )
            }
        }

        // Unified Left-to-Right Chip Order (Matches Quick-Log!): Sub-Type → Extra Target → Account → Trip → Raw SMS
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // 1. Sub-Type & Optional 2nd Target Chip
            when (mainGroup) {
                "EXPENSE" -> {
                    val isLoan = item.detectedType == EntryType.LOAN_EMI_PAYMENT
                    Box {
                        val chipText = if (isLoan) "📆 Loan EMI" else (matchedCat?.let { "${it.emoji} ${it.name}" } ?: "Category")
                        val chipBg = if (isLoan) Palette.warning.copy(alpha = 0.14f) else t.cardAlt
                        val chipTint = if (isLoan) Palette.warning else t.text
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(chipBg)
                                .clickable { showCategoryMenu = true }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(chipText, style = MaterialTheme.typography.labelMedium, color = chipTint)
                            Spacer(Modifier.width(3.dp))
                            Icon(Icons.Rounded.KeyboardArrowDown, null, tint = chipTint, modifier = Modifier.size(14.dp))
                        }
                        DropdownMenu(
                            expanded = showCategoryMenu,
                            onDismissRequest = { showCategoryMenu = false },
                            containerColor = t.card
                        ) {
                            categories.forEach { cat ->
                                DropdownMenuItem(
                                    text = { Text("${cat.emoji} ${cat.name}") },
                                    onClick = {
                                        onUpdateDraft(
                                            item.copy(
                                                detectedType = EntryType.EXPENSE,
                                                suggestedCategoryId = cat.id,
                                                suggestedEmiLoanId = null,
                                            )
                                        )
                                        showCategoryMenu = false
                                    }
                                )
                            }
                            if (loansById.isNotEmpty() || isLoan) {
                                HorizontalDivider(color = t.divider)
                                DropdownMenuItem(
                                    text = { Text("📆 Loan EMI", color = Palette.warning, fontWeight = FontWeight.SemiBold) },
                                    onClick = {
                                        val defLoan = item.suggestedEmiLoanId?.takeIf { loansById.containsKey(it) }
                                            ?: loansById.values.firstOrNull { it.monthlyInstallmentMinor == item.amountMinor }?.id
                                            ?: loansById.keys.firstOrNull()
                                        onUpdateDraft(
                                            item.copy(
                                                detectedType = EntryType.LOAN_EMI_PAYMENT,
                                                suggestedCategoryId = null,
                                                suggestedEmiLoanId = defLoan,
                                                suggestedTimelineId = null,
                                            )
                                        )
                                        showCategoryMenu = false
                                    }
                                )
                            }
                        }
                    }
                    if (isLoan && loansById.isNotEmpty()) {
                        Box {
                            val loanMissing = matchedLoan == null
                            val loanChipBg = if (loanMissing) Palette.warning.copy(alpha = 0.14f) else t.cardAlt
                            val loanChipColor = if (loanMissing) Palette.warning else t.text
                            val loanText = matchedLoan?.let { "${it.emoji} ${it.title}" } ?: "Select Loan"
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(loanChipBg)
                                    .clickable { showSubDetailMenu = true }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(loanText, style = MaterialTheme.typography.labelMedium, color = loanChipColor)
                                Spacer(Modifier.width(3.dp))
                                Icon(Icons.Rounded.KeyboardArrowDown, null, tint = loanChipColor, modifier = Modifier.size(14.dp))
                            }
                            DropdownMenu(
                                expanded = showSubDetailMenu,
                                onDismissRequest = { showSubDetailMenu = false },
                                containerColor = t.card
                            ) {
                                loansById.values.forEach { loan ->
                                    DropdownMenuItem(
                                        text = { Text("${loan.emoji} ${loan.title}") },
                                        onClick = {
                                            onUpdateDraft(item.copy(suggestedEmiLoanId = loan.id))
                                            showSubDetailMenu = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                "INCOME" -> {
                    Box {
                        val primaryText = if (isRefundMode) "↩️ Refund" else (matchedStream?.let { "${it.emoji} ${it.name}" } ?: "Stream")
                        val chipBg = if (isRefundMode) Palette.income.copy(alpha = 0.14f) else t.cardAlt
                        val chipTint = if (isRefundMode) Palette.income else t.text
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(chipBg)
                                .clickable { showCategoryMenu = true }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(primaryText, style = MaterialTheme.typography.labelMedium, color = chipTint)
                            Spacer(Modifier.width(3.dp))
                            Icon(Icons.Rounded.KeyboardArrowDown, null, tint = chipTint, modifier = Modifier.size(14.dp))
                        }
                        DropdownMenu(
                            expanded = showCategoryMenu,
                            onDismissRequest = { showCategoryMenu = false },
                            containerColor = t.card
                        ) {
                            DropdownMenuItem(
                                text = { Text("↩️ Refund", color = Palette.income, fontWeight = FontWeight.SemiBold) },
                                onClick = {
                                    val autoCat = item.suggestedCategoryId ?: IndianSmsEngine.suggestRefundCategoryId(
                                        merchant = item.merchant,
                                        title = item.suggestedTitle,
                                        rawBody = item.rawBody,
                                        categories = categories,
                                        pastEntries = pastEntries,
                                    ) ?: categories.firstOrNull()?.id
                                    onUpdateDraft(item.copy(suggestedStreamId = null, suggestedCategoryId = autoCat))
                                    showCategoryMenu = false
                                }
                            )
                            HorizontalDivider(color = t.divider)
                            streams.forEach { st ->
                                DropdownMenuItem(
                                    text = { Text("${st.emoji} ${st.name}") },
                                    onClick = {
                                        val nextAcc = if (matchedAcc?.kind == AccountKind.CREDIT_CARD) {
                                            accounts.firstOrNull { AccountKind.isLiquid(it.kind) }?.id
                                        } else item.matchedAccountId
                                        onUpdateDraft(
                                            item.copy(
                                                matchedAccountId = nextAcc,
                                                isCreditCardHint = if (matchedAcc?.kind == AccountKind.CREDIT_CARD) false else item.isCreditCardHint,
                                                suggestedStreamId = st.id,
                                                suggestedCategoryId = null,
                                                suggestedTimelineId = null,
                                            )
                                        )
                                        showCategoryMenu = false
                                    }
                                )
                            }
                        }
                    }
                    if (isRefundMode) {
                        Box {
                            val catText = effectiveRefundCat?.let { "${it.emoji} ${it.name}" } ?: "Category"
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(t.cardAlt)
                                    .clickable { showSubDetailMenu = true }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(catText, style = MaterialTheme.typography.labelMedium, color = t.text)
                                Spacer(Modifier.width(3.dp))
                                Icon(Icons.Rounded.KeyboardArrowDown, null, tint = t.textMuted, modifier = Modifier.size(14.dp))
                            }
                            DropdownMenu(
                                expanded = showSubDetailMenu,
                                onDismissRequest = { showSubDetailMenu = false },
                                containerColor = t.card
                            ) {
                                categories.forEach { cat ->
                                    DropdownMenuItem(
                                        text = { Text("${cat.emoji} ${cat.name}") },
                                        onClick = {
                                            onUpdateDraft(item.copy(suggestedStreamId = null, suggestedCategoryId = cat.id))
                                            showSubDetailMenu = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                "TRANSFER" -> {
                    val trLabel = when (item.detectedType) {
                        EntryType.CARD_BILL_PAYMENT -> "💳 Card Bill"
                        EntryType.IOU_SETTLE_IN -> "↙ Got Paid Back"
                        EntryType.IOU_LEND -> "↗ Lent to"
                        EntryType.IOU_BORROW -> "↙ I Borrowed"
                        EntryType.IOU_SETTLE_OUT -> "↗ I Repaid"
                        else -> "⇄ Account Transfer"
                    }
                    Box {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Palette.transfer.copy(alpha = 0.14f))
                                .clickable { showCategoryMenu = true }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(trLabel, style = MaterialTheme.typography.labelMedium, color = Palette.transfer)
                            Spacer(Modifier.width(3.dp))
                            Icon(Icons.Rounded.KeyboardArrowDown, null, tint = Palette.transfer, modifier = Modifier.size(14.dp))
                        }
                        DropdownMenu(
                            expanded = showCategoryMenu,
                            onDismissRequest = { showCategoryMenu = false },
                            containerColor = t.card
                        ) {
                            val trOptions = listOf(
                                EntryType.ACCOUNT_TRANSFER to "⇄ Account Transfer",
                                EntryType.CARD_BILL_PAYMENT to "💳 Card Bill",
                                EntryType.IOU_SETTLE_IN to "↙ Got Paid Back",
                                EntryType.IOU_LEND to "↗ Lent to",
                                EntryType.IOU_BORROW to "↙ I Borrowed",
                                EntryType.IOU_SETTLE_OUT to "↗ I Repaid",
                            )
                            trOptions.forEach { (code, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        val isNowIou = code.startsWith("IOU_")
                                        val nextTarget = when (code) {
                                            EntryType.CARD_BILL_PAYMENT -> item.matchedTargetAccountId
                                                ?: accounts.firstOrNull { it.kind == AccountKind.CREDIT_CARD && it.id != item.matchedAccountId }?.id
                                            EntryType.ACCOUNT_TRANSFER -> item.matchedTargetAccountId
                                                ?: accounts.firstOrNull { AccountKind.isLiquid(it.kind) && it.id != item.matchedAccountId }?.id
                                            else -> null
                                        }
                                        val nextPerson = if (isNowIou) {
                                            item.suggestedPersonId?.takeIf { peopleById.containsKey(it) }
                                                ?: people.firstOrNull {
                                                    it.name.isNotBlank() && (
                                                        item.merchant.contains(it.name, ignoreCase = true) ||
                                                            item.suggestedTitle.contains(it.name, ignoreCase = true)
                                                        )
                                                }?.id
                                                ?: when (code) {
                                                    EntryType.IOU_SETTLE_IN -> people.firstOrNull { it.netBalanceMinor > 0L }?.id
                                                    EntryType.IOU_SETTLE_OUT -> people.firstOrNull { it.netBalanceMinor < 0L }?.id
                                                    else -> null
                                                }
                                                ?: people.firstOrNull()?.id
                                        } else null
                                        val nextAcc = if (isNowIou && matchedAcc?.kind == AccountKind.CREDIT_CARD) {
                                            accounts.firstOrNull { AccountKind.isLiquid(it.kind) }?.id
                                        } else item.matchedAccountId
                                        onUpdateDraft(
                                            item.copy(
                                                detectedType = code,
                                                matchedAccountId = nextAcc,
                                                isCreditCardHint = if (isNowIou) false else item.isCreditCardHint,
                                                matchedTargetAccountId = nextTarget,
                                                suggestedPersonId = nextPerson,
                                                suggestedCategoryId = null,
                                                suggestedStreamId = null,
                                                suggestedInvestmentId = null,
                                                suggestedEmiLoanId = null,
                                                suggestedTimelineId = null,
                                            )
                                        )
                                        showCategoryMenu = false
                                    }
                                )
                            }
                        }
                    }
                    if (isIouType) {
                        if (people.isEmpty()) {
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(t.accentSoft)
                                    .border(1.dp, t.accentStrong.copy(alpha = 0.35f), RoundedCornerShape(50))
                                    .clickable(onClick = onRequestCreatePerson)
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Add, null, tint = t.accentStrong, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Add Person", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), color = t.accentStrong)
                            }
                        } else {
                            Box {
                                val pMissing = matchedPerson == null
                                val pBg = if (pMissing) Palette.warning.copy(alpha = 0.14f) else t.cardAlt
                                val pTint = if (pMissing) Palette.warning else t.text
                                val pText = matchedPerson?.let { "${it.emoji} ${it.name}" } ?: "Select Person"
                                Row(
                                    Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(pBg)
                                        .clickable { showSubDetailMenu = true }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(pText, style = MaterialTheme.typography.labelMedium, color = pTint)
                                    Spacer(Modifier.width(3.dp))
                                    Icon(Icons.Rounded.KeyboardArrowDown, null, tint = pTint, modifier = Modifier.size(14.dp))
                                }
                                DropdownMenu(
                                    expanded = showSubDetailMenu,
                                    onDismissRequest = { showSubDetailMenu = false },
                                    containerColor = t.card
                                ) {
                                    people.forEach { person ->
                                        DropdownMenuItem(
                                            text = { Text("${person.emoji} ${person.name}") },
                                            onClick = {
                                                onUpdateDraft(item.copy(suggestedPersonId = person.id))
                                                showSubDetailMenu = false
                                            }
                                        )
                                    }
                                    HorizontalDivider(color = t.divider)
                                    DropdownMenuItem(
                                        text = { Text("+ Add Person", color = t.accentStrong, fontWeight = FontWeight.SemiBold) },
                                        onClick = {
                                            showSubDetailMenu = false
                                            onRequestCreatePerson()
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                "INVEST" -> {
                    val invActionLabel = if (item.detectedType == EntryType.INVEST_SELL) "↩️ Withdraw" else "📈 Invest / SIP"
                    Box {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Palette.invest.copy(alpha = 0.14f))
                                .clickable { showCategoryMenu = true }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(invActionLabel, style = MaterialTheme.typography.labelMedium, color = Palette.invest)
                            Spacer(Modifier.width(3.dp))
                            Icon(Icons.Rounded.KeyboardArrowDown, null, tint = Palette.invest, modifier = Modifier.size(14.dp))
                        }
                        DropdownMenu(
                            expanded = showCategoryMenu,
                            onDismissRequest = { showCategoryMenu = false },
                            containerColor = t.card
                        ) {
                            DropdownMenuItem(
                                text = { Text("📈 Invest / SIP") },
                                onClick = {
                                    onUpdateDraft(item.copy(detectedType = EntryType.INVEST_BUY))
                                    showCategoryMenu = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("↩️ Withdraw") },
                                onClick = {
                                    onUpdateDraft(item.copy(detectedType = EntryType.INVEST_SELL))
                                    showCategoryMenu = false
                                }
                            )
                        }
                    }
                    if (investments.isEmpty()) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(t.accentSoft)
                                .border(1.dp, t.accentStrong.copy(alpha = 0.35f), RoundedCornerShape(50))
                                .clickable(onClick = onRequestCreateInvestment)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.Add, null, tint = t.accentStrong, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "Add Investment Bucket",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = t.accentStrong
                            )
                        }
                    } else {
                        Box {
                            val invMissing = matchedInv == null
                            val invChipBg = if (invMissing) Palette.warning.copy(alpha = 0.14f) else t.cardAlt
                            val invChipColor = if (invMissing) Palette.warning else t.text
                            val invText = matchedInv?.let { "${it.emoji} ${it.name}" } ?: "Select Investment"
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(invChipBg)
                                    .clickable { showSubDetailMenu = true }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(invText, style = MaterialTheme.typography.labelMedium, color = invChipColor)
                                Spacer(Modifier.width(3.dp))
                                Icon(Icons.Rounded.KeyboardArrowDown, null, tint = invChipColor, modifier = Modifier.size(14.dp))
                            }
                            DropdownMenu(
                                expanded = showSubDetailMenu,
                                onDismissRequest = { showSubDetailMenu = false },
                                containerColor = t.card
                            ) {
                                investments.forEach { inv ->
                                    DropdownMenuItem(
                                        text = { Text("${inv.emoji} ${inv.name}") },
                                        onClick = {
                                            onUpdateDraft(item.copy(suggestedInvestmentId = inv.id))
                                            showSubDetailMenu = false
                                        }
                                    )
                                }
                                HorizontalDivider(color = t.divider)
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            "+ Add Investment Bucket",
                                            color = t.accentStrong,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    },
                                    onClick = {
                                        showSubDetailMenu = false
                                        onRequestCreateInvestment()
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // 2. Source Account Picker (+ 1-tap auto-detected Account/Card creation when unmatched)
            val suggestedSourceAccountLabel = remember(
                assessment.institutionName,
                item.isCreditCardHint,
                item.accountLast4,
            ) {
                buildString {
                    val rawInst = assessment.institutionName
                    when {
                        item.isCreditCardHint && rawInst.isNotBlank() && !rawInst.contains("card", ignoreCase = true) ->
                            append("$rawInst Card")
                        rawInst.isNotBlank() -> append(rawInst)
                        item.isCreditCardHint -> append("Card")
                        else -> append("Account")
                    }
                    if (item.accountLast4.isNotBlank()) append(" ••${item.accountLast4}")
                }
            }
            val selectableSourceAccounts = when {
                matchedAcc == null && (item.isCreditCardHint || isCardCredit) ->
                    accounts.filter { it.kind == AccountKind.CREDIT_CARD }
                matchedAcc == null && item.accountLast4.isNotBlank() ->
                    accounts.filter { it.kind != AccountKind.CASH && it.kind != AccountKind.CREDIT_CARD }
                item.detectedType == EntryType.EXPENSE || isRefundMode || item.isCreditCardHint || isCardCredit ->
                    accounts
                else ->
                    accounts.filter { AccountKind.isLiquid(it.kind) }.ifEmpty { accounts }
            }
            if (matchedAcc == null) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(t.accentSoft)
                        .border(1.dp, t.accentStrong.copy(alpha = 0.35f), RoundedCornerShape(50))
                        .clickable { onRequestCreateAccount(false) }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Rounded.Add,
                        contentDescription = null,
                        tint = t.accentStrong,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "Add $suggestedSourceAccountLabel",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = t.accentStrong
                    )
                }
            }
            if (matchedAcc != null || selectableSourceAccounts.isNotEmpty()) {
                Box {
                    val accMissing = matchedAcc == null
                    val chipBg = if (accMissing) Palette.warning.copy(alpha = 0.14f) else t.cardAlt
                    val chipColor = if (accMissing) Palette.warning else t.text
                    val accText = if (matchedAcc != null) {
                        val l4 = matchedAcc.last4Digits.takeIf { it.isNotBlank() }?.let { " ••$it" }.orEmpty()
                        "${matchedAcc.emoji} ${matchedAcc.name}$l4"
                    } else {
                        "Link existing"
                    }
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(chipBg)
                            .clickable { showAccountMenu = true }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(accText, style = MaterialTheme.typography.labelMedium, color = chipColor)
                        Spacer(Modifier.width(3.dp))
                        Icon(Icons.Rounded.KeyboardArrowDown, null, tint = chipColor, modifier = Modifier.size(14.dp))
                    }
                    DropdownMenu(
                        expanded = showAccountMenu,
                        onDismissRequest = { showAccountMenu = false },
                        containerColor = t.card
                    ) {
                        selectableSourceAccounts.forEach { acc ->
                            val canLinkLast4 = item.accountLast4.length >= 2 && acc.last4Digits.isBlank()
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        if (canLinkLast4) "${acc.emoji} ${acc.name} (save ••${item.accountLast4})"
                                        else "${acc.emoji} ${acc.name}${acc.last4Digits.takeIf { it.isNotBlank() }?.let { " ••$it" }.orEmpty()}"
                                    )
                                },
                                onClick = {
                                    val isCardAcc = acc.kind == AccountKind.CREDIT_CARD
                                    val nextStream = if (isCardAcc) null else item.suggestedStreamId
                                    val nextCat = if (isCardAcc && item.detectedType == EntryType.INCOME && item.suggestedCategoryId == null) {
                                        IndianSmsEngine.suggestRefundCategoryId(
                                            merchant = item.merchant,
                                            title = item.suggestedTitle,
                                            rawBody = item.rawBody,
                                            categories = categories,
                                            pastEntries = pastEntries,
                                        ) ?: categories.firstOrNull()?.id
                                    } else item.suggestedCategoryId
                                    onUpdateDraft(
                                        item.copy(
                                            matchedAccountId = acc.id,
                                            isCreditCardHint = isCardAcc,
                                            suggestedStreamId = nextStream,
                                            suggestedCategoryId = nextCat,
                                        )
                                    )
                                    if (canLinkLast4) {
                                        onLinkLast4ToAccount(acc.id, item.accountLast4, false)
                                    }
                                    showAccountMenu = false
                                }
                            )
                        }
                        if (selectableSourceAccounts.isNotEmpty()) {
                            HorizontalDivider(color = t.divider)
                        }
                        val addSourceHint = item.accountLast4.takeIf { it.isNotBlank() }?.let { " (••$it)" }.orEmpty()
                        val addSourceLabel = if (item.isCreditCardHint) "+ Add New Card$addSourceHint" else "+ Add New Account$addSourceHint"
                        DropdownMenuItem(
                            text = {
                                Text(
                                    addSourceLabel,
                                    color = t.accentStrong,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            },
                            onClick = {
                                showAccountMenu = false
                                onRequestCreateAccount(false)
                            }
                        )
                    }
                }
            }

            // Target Account Picker (for Card Bill Payment or Account Transfer)
            if (item.detectedType == EntryType.CARD_BILL_PAYMENT || item.detectedType == EntryType.ACCOUNT_TRANSFER) {
                val tgtMissing = matchedTargetAcc == null || matchedTargetAcc.id == item.matchedAccountId
                val targets = if (item.detectedType == EntryType.CARD_BILL_PAYMENT) {
                    accounts.filter { it.kind == AccountKind.CREDIT_CARD }
                } else {
                    accounts.filter { it.id != item.matchedAccountId }
                }
                if (tgtMissing && (targets.isEmpty() || item.targetAccountLast4.isNotBlank())) {
                    val quickTgtLabel = buildString {
                        append("Add ")
                        append(if (item.detectedType == EntryType.CARD_BILL_PAYMENT) "Card" else "Account")
                        if (item.targetAccountLast4.isNotBlank()) append(" ••${item.targetAccountLast4}")
                    }
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(t.accentSoft)
                            .border(1.dp, t.accentStrong.copy(alpha = 0.35f), RoundedCornerShape(50))
                            .clickable { onRequestCreateAccount(true) }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "→ ",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = t.accentStrong
                        )
                        Icon(
                            Icons.Rounded.Add,
                            contentDescription = null,
                            tint = t.accentStrong,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            quickTgtLabel,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = t.accentStrong
                        )
                    }
                }
                if (!tgtMissing || targets.isNotEmpty()) {
                    Box {
                        val chipBg = if (tgtMissing) Palette.warning.copy(alpha = 0.14f) else t.cardAlt
                        val chipColor = if (tgtMissing) Palette.warning else t.text
                        val tgtText = if (matchedTargetAcc != null && !tgtMissing) {
                            "→ ${matchedTargetAcc.emoji} ${matchedTargetAcc.name}"
                        } else {
                            "→ Link Target"
                        }
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(chipBg)
                                .clickable { showTargetMenu = true }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(tgtText, style = MaterialTheme.typography.labelMedium, color = chipColor)
                            Spacer(Modifier.width(3.dp))
                            Icon(Icons.Rounded.KeyboardArrowDown, null, tint = chipColor, modifier = Modifier.size(14.dp))
                        }
                        DropdownMenu(
                            expanded = showTargetMenu,
                            onDismissRequest = { showTargetMenu = false },
                            containerColor = t.card
                        ) {
                            targets.forEach { acc ->
                                val canLinkLast4 = item.targetAccountLast4.length >= 2 && acc.last4Digits.isBlank()
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            if (canLinkLast4) "${acc.emoji} ${acc.name} (save ••${item.targetAccountLast4})"
                                            else "${acc.emoji} ${acc.name}"
                                        )
                                    },
                                    onClick = {
                                        onUpdateDraft(item.copy(matchedTargetAccountId = acc.id))
                                        if (canLinkLast4) {
                                            onLinkLast4ToAccount(acc.id, item.targetAccountLast4, true)
                                        }
                                        showTargetMenu = false
                                    }
                                )
                            }
                            if (targets.isNotEmpty()) {
                                HorizontalDivider(color = t.divider)
                            }
                            val addTargetHint = item.targetAccountLast4.takeIf { it.isNotBlank() }?.let { " (••$it)" }.orEmpty()
                            val addTargetLabel = if (item.detectedType == EntryType.CARD_BILL_PAYMENT) {
                                "+ Add New Card$addTargetHint"
                            } else {
                                "+ Add New Account$addTargetHint"
                            }
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        addTargetLabel,
                                        color = t.accentStrong,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                },
                                onClick = {
                                    showTargetMenu = false
                                    onRequestCreateAccount(true)
                                }
                            )
                        }
                    }
                }
            }

            // Optional 1-tap Trip attach/detach chip (shown only when a trip is active or already attached)
            val eligibleForTrip = item.detectedType == EntryType.EXPENSE || isRefundMode
            val attachedTrip = item.suggestedTimelineId?.let { timelinesById[it] }
            if (eligibleForTrip && (activeTimeline != null || attachedTrip != null)) {
                val targetTrip = attachedTrip ?: activeTimeline
                if (targetTrip != null) {
                    val isAttached = item.suggestedTimelineId == targetTrip.id
                    val tripTint = Palette.vivid.getOrElse(targetTrip.colorIndex) { t.accentStrong }
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (isAttached) tripTint.copy(alpha = 0.16f) else t.cardAlt)
                            .clickable {
                                onUpdateDraft(item.copy(suggestedTimelineId = if (isAttached) null else targetTrip.id))
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (isAttached) "${targetTrip.emoji} ${targetTrip.name} ✓" else "${targetTrip.emoji} + Trip",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (isAttached) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isAttached) tripTint else t.textMuted
                        )
                    }
                }
            }

            // Raw SMS Inspect Chip
            Row(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(t.cardAlt)
                    .clickable { showRawSms = !showRawSms }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    if (showRawSms) "Hide SMS ▴" else "Raw SMS ▾",
                    style = MaterialTheme.typography.labelMedium,
                    color = t.textMuted
                )
            }
        }

        if (isRefundMode) {
            val catLabel = effectiveRefundCat?.name ?: "spending"
            Text(
                text = if (isCardCredit) {
                    "↩️ Reduces card bill & $catLabel spend · not counted as income"
                } else {
                    "↩️ Reduces $catLabel spend · not counted as income"
                },
                style = MaterialTheme.typography.labelSmall,
                color = Palette.income
            )
        } else if (isIouType) {
            when {
                iouError != null -> Text(
                    text = "⚠ $iouError",
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.warning
                )
                matchedPerson != null -> {
                    val net = matchedPerson.netBalanceMinor
                    val balLine = when {
                        net > 0L -> "${matchedPerson.name} currently owes you ${MoneyFormat.format(net, spec)}"
                        net < 0L -> "You currently owe ${matchedPerson.name} ${MoneyFormat.format(-net, spec)}"
                        else -> "Current balance with ${matchedPerson.name}: ${MoneyFormat.format(0L, spec)}"
                    }
                    Text(
                        text = balLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = t.textMuted
                    )
                }
            }
        }

        AnimatedVisibility(visible = showRawSms) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(t.cardAlt)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Sender: ${item.sender}",
                        style = MaterialTheme.typography.labelMedium,
                        color = t.textMuted
                    )
                    Text(
                        "Mute sender",
                        style = MaterialTheme.typography.labelMedium,
                        color = Palette.danger,
                        modifier = Modifier.clickable(onClick = onRequestMuteSender)
                    )
                }
                Text(
                    item.rawBody,
                    style = MaterialTheme.typography.bodySmall,
                    color = t.text
                )
            }
        }

        // Action Row: Ignore | Edit / Split | Confirm
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text("Ignore", color = t.textMuted)
            }
            OutlinedButton(
                onClick = onEditInQuickLog,
                shape = RoundedCornerShape(50),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Rounded.Edit, null, modifier = Modifier.size(15.dp), tint = t.text)
                Spacer(Modifier.width(5.dp))
                Text("Edit / Split", style = MaterialTheme.typography.labelLarge, color = t.text)
            }
            val confirmBg = if (ready) t.accentStrong else t.cardAlt
            val confirmContentTint = if (ready) Color.White else t.textMuted
            Row(
                Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(RoundedCornerShape(50))
                    .background(confirmBg)
                    .clickable {
                        if (ready) {
                            onConfirm()
                        } else {
                            val needsTarget = item.detectedType == EntryType.CARD_BILL_PAYMENT ||
                                item.detectedType == EntryType.ACCOUNT_TRANSFER
                            val reason = when {
                                needsFxConversion ->
                                    "Tap Edit / Split to enter billed ${spec.code} amount first"
                                matchedAcc == null -> {
                                    val label = buildString {
                                        val rawInst = assessment.institutionName
                                        when {
                                            item.isCreditCardHint && rawInst.isNotBlank() && !rawInst.contains("card", ignoreCase = true) ->
                                                append("$rawInst Card")
                                            rawInst.isNotBlank() -> append(rawInst)
                                            item.isCreditCardHint -> append("Card")
                                            else -> append("Bank Account")
                                        }
                                        if (item.accountLast4.isNotBlank()) append(" ••${item.accountLast4}")
                                    }
                                    "Add or link $label first"
                                }
                                needsTarget && (matchedTargetAcc == null || matchedTargetAcc.id == item.matchedAccountId) -> {
                                    val tgtHint = item.targetAccountLast4.takeIf { it.isNotBlank() }?.let { " ••$it" }.orEmpty()
                                    if (item.detectedType == EntryType.CARD_BILL_PAYMENT) {
                                        "Add or link target Credit Card$tgtHint first"
                                    } else {
                                        "Select or add target account$tgtHint first"
                                    }
                                }
                                isInvestType && matchedInv == null ->
                                    "Select or add an Investment Bucket first"
                                item.detectedType == EntryType.LOAN_EMI_PAYMENT && matchedLoan == null ->
                                    "Select an active EMI / Loan first"
                                isIouType && iouError != null -> iouError
                                else -> "Select an account first"
                            }
                            onShowUnreadyHint(reason)
                        }
                    }
                    .padding(horizontal = 14.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Check, null, modifier = Modifier.size(16.dp), tint = confirmContentTint)
                Spacer(Modifier.width(5.dp))
                Text(
                    "Confirm",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = confirmContentTint
                )
            }
        }
    }
}

private data class SmsNewAccountRequest(
    val pendingItemId: Long,
    val asTarget: Boolean,
    val initialKind: String,
    val suggestedName: String,
    val suggestedLast4: String,
    val suggestedPreTxnOpeningMinor: Long?,
    val latestSmsAvlMinor: Long? = null,
    val suggestedCardLimitMinor: Long?,
)

@Composable
private fun CreateAccountFromSmsDialog(
    req: SmsNewAccountRequest,
    onConfirm: (name: String, kind: String, last4: String, openingOrLimitMinor: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    val prefillOpeningStr = remember(req, spec) {
        if (req.initialKind != AccountKind.CREDIT_CARD &&
            req.suggestedPreTxnOpeningMinor != null &&
            req.suggestedPreTxnOpeningMinor >= 0L
        ) {
            MoneyFormat.formatPlainInput(req.suggestedPreTxnOpeningMinor, spec)
        } else ""
    }
    var kind by remember(req) { mutableStateOf(req.initialKind) }
    var name by remember(req) { mutableStateOf(req.suggestedName) }
    var last4 by remember(req) { mutableStateOf(req.suggestedLast4) }
    var amountInput by remember(req) { mutableStateOf(prefillOpeningStr) }

    val isCard = kind == AccountKind.CREDIT_CARD

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(26.dp),
        title = {
            Text(
                if (isCard) "Add Credit Card" else "Add Bank / Wallet",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = t.text
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Create this account and link pending SMS${last4.takeIf { it.isNotBlank() }?.let { " ending ••$it" }.orEmpty()} after your confirmation.",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted
                )

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        AccountKind.BANK to "🏦 Bank",
                        AccountKind.CREDIT_CARD to "💳 Card",
                        AccountKind.UPI_WALLET to "📱 Wallet",
                    ).forEach { (kCode, kLabel) ->
                        val selected = kind == kCode
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(50))
                                .background(if (selected) t.accentStrong.copy(alpha = 0.16f) else t.cardAlt)
                                .border(
                                    1.dp,
                                    if (selected) t.accentStrong else Color.Transparent,
                                    RoundedCornerShape(50)
                                )
                                .clickable {
                                    if (kCode == AccountKind.CREDIT_CARD && kind != AccountKind.CREDIT_CARD && amountInput == prefillOpeningStr) {
                                        amountInput = ""
                                    } else if (kCode != AccountKind.CREDIT_CARD && kind == AccountKind.CREDIT_CARD && amountInput.isBlank()) {
                                        amountInput = prefillOpeningStr
                                    }
                                    kind = kCode
                                }
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                kLabel,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                ),
                                color = if (selected) t.accentStrong else t.textMuted
                            )
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(30) },
                        label = { Text("Name") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1.35f)
                    )
                    OutlinedTextField(
                        value = last4,
                        onValueChange = { last4 = it.filter { ch -> ch.isDigit() }.take(4) },
                        label = { Text("Last 4") },
                        placeholder = { Text("1234") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(0.85f)
                    )
                }

                OutlinedTextField(
                    value = amountInput,
                    onValueChange = { amountInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = {
                        Text(
                            if (isCard) "Credit limit (${spec.symbol.trim()}, optional)"
                            else "Balance before this SMS (${spec.symbol.trim()}, optional)"
                        )
                    },
                    placeholder = { Text("0") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                if (!isCard && req.suggestedPreTxnOpeningMinor != null && req.suggestedPreTxnOpeningMinor >= 0L) {
                    val plainStr = MoneyFormat.formatPlainInput(req.suggestedPreTxnOpeningMinor, spec)
                    val avlNote = req.latestSmsAvlMinor?.let { " → ${fmtMoney(it)} after confirm" }.orEmpty()
                    Text(
                        if (amountInput == plainStr) {
                            "Auto-filled from SMS Avl Bal (${fmtMoney(req.suggestedPreTxnOpeningMinor)} before SMS$avlNote)"
                        } else {
                            "Tap to restore ${fmtMoney(req.suggestedPreTxnOpeningMinor)} from SMS$avlNote"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = t.accentStrong,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { amountInput = plainStr }
                            .padding(vertical = 2.dp)
                    )
                } else if (isCard && req.suggestedCardLimitMinor != null && req.suggestedCardLimitMinor > 0L) {
                    val divisor = Math.pow(10.0, spec.minorDigits.toDouble())
                    val plainStr = (req.suggestedCardLimitMinor / divisor.toLong()).toString()
                    Text(
                        "SMS reported available limit: ${fmtMoney(req.suggestedCardLimitMinor)} (tap to use)",
                        style = MaterialTheme.typography.labelSmall,
                        color = t.accentStrong,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { amountInput = plainStr }
                            .padding(vertical = 2.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val minor = MoneyFormat.parseInputToMinor(amountInput, spec) ?: 0L
                    onConfirm(
                        name.trim().ifBlank { if (isCard) "Credit Card" else "Bank Account" },
                        kind,
                        last4,
                        minor,
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) {
                Text("Create & Link", color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

private data class SmsNewInvestmentRequest(
    val pendingItemId: Long,
    val suggestedName: String,
)

@Composable
private fun CreateInvestmentFromSmsDialog(
    req: SmsNewInvestmentRequest,
    onConfirm: (name: String, assetClass: String, emoji: String, existingPrincipalMinor: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var assetClass by remember(req) { mutableStateOf(AssetClass.MUTUAL_FUND) }
    var emoji by remember(req) { mutableStateOf(AssetClass.defaultEmoji(AssetClass.MUTUAL_FUND)) }
    var name by remember(req) { mutableStateOf(req.suggestedName) }
    var principalInput by remember(req) { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(26.dp),
        title = {
            Text(
                "Add Investment Bucket",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = t.text
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Create a bucket to track total invested principal and link this SIP / investment SMS.",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AssetClass.all.forEach { ac ->
                        val selected = assetClass == ac
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(if (selected) t.accentStrong.copy(alpha = 0.16f) else t.cardAlt)
                                .border(
                                    1.dp,
                                    if (selected) t.accentStrong else Color.Transparent,
                                    RoundedCornerShape(50)
                                )
                                .clickable {
                                    assetClass = ac
                                    emoji = AssetClass.defaultEmoji(ac)
                                }
                                .padding(horizontal = 11.dp, vertical = 6.dp)
                        ) {
                            Text(
                                AssetClass.label(ac),
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                ),
                                color = if (selected) t.accentStrong else t.textMuted
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = emoji,
                        onValueChange = { emoji = it.take(4) },
                        label = { Text("Icon") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.width(68.dp)
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(36) },
                        label = { Text("Bucket name") },
                        placeholder = { Text("e.g. Parag Parikh SIP") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = principalInput,
                    onValueChange = { principalInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("Existing invested before this SIP (${spec.symbol.trim()}, optional)") },
                    placeholder = { Text("0") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val minor = MoneyFormat.parseInputToMinor(principalInput, spec) ?: 0L
                    onConfirm(
                        name.trim().ifBlank { AssetClass.label(assetClass) },
                        assetClass,
                        emoji.ifBlank { AssetClass.defaultEmoji(assetClass) },
                        minor,
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) {
                Text("Create & Link", color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun CreatePersonFromSmsDialog(
    onConfirm: (name: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(26.dp),
        title = { Text("Add Person") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(30) },
                label = { Text("Person's name") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = {
                    val clean = name.trim()
                    if (clean.isNotEmpty()) onConfirm(clean)
                },
                enabled = name.trim().isNotEmpty(),
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) {
                Text("Add & Link", color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

private data class Quad(
    val label: String,
    val tint: Color,
    val signedMinor: Long,
    val showPlus: Boolean,
)
