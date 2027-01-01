package com.lokesh.tally.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.DashboardMetrics
import com.lokesh.tally.ui.components.ConfirmDeleteButton
import com.lokesh.tally.ui.components.SelectChip
import com.lokesh.tally.ui.components.fmtMoney
import com.lokesh.tally.ui.theme.LocalCurrencySpec
import com.lokesh.tally.ui.theme.LocalHapticsEnabled
import com.lokesh.tally.ui.theme.Palette
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.EntryDraftValidator
import com.lokesh.tally.util.IndianSmsEngine
import com.lokesh.tally.util.MoneyFormat
import com.lokesh.tally.util.ReceiptStorage
import com.lokesh.tally.util.TimelineCalculator
import com.lokesh.tally.util.TitleTagParser
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

private enum class QuickCreateKind { CATEGORY, STREAM, ACCOUNT, FUND, INVESTMENT }

private enum class ActivePicker {
    PRIMARY_TARGET,
    ASSET_OR_ROUTE,
    ACCOUNT,
    WHEN,
    MOOD,
    MORE,
    TRIP,
    QUICK_REPEAT,
}

internal enum class TopTab { EXPENSE, INCOME, TRANSFER, INVEST }

internal class ExpenseTabDraft(
    initTitle: String,
    initCategoryId: Long?,
    initIsLoanEmi: Boolean = false,
    initEmiLoanId: Long? = null,
    initAccountId: Long?,
    initGoalFundId: Long?,
    initTimelineId: Long?,
    initWorthIt: Int,
    initStarred: Boolean,
    initAttachment: String?,
    initNote: String,
    initItems: List<Pair<String, String>>,
    initSplitPersonIds: Set<Long>,
    initCustomSplitInputs: Map<Long, String>,
    initEqualSplit: Boolean,
) {
    var title by mutableStateOf(initTitle)
    var categoryId by mutableStateOf(initCategoryId)
    var isLoanEmi by mutableStateOf(initIsLoanEmi)
    var emiLoanId by mutableStateOf(initEmiLoanId)
    var accountId by mutableStateOf(initAccountId)
    var goalFundId by mutableStateOf(initGoalFundId)
    var timelineId by mutableStateOf(initTimelineId)
    var worthItTag by mutableIntStateOf(initWorthIt)
    var starred by mutableStateOf(initStarred)
    var attachmentPath by mutableStateOf(initAttachment)
    var note by mutableStateOf(initNote)
    var showNote by mutableStateOf(initNote.isNotBlank())
    var showItems by mutableStateOf(initItems.isNotEmpty())
    val lineItems = mutableStateListOf<Pair<String, String>>().apply { addAll(initItems) }

    var showSplit by mutableStateOf(initSplitPersonIds.isNotEmpty())
    var equalSplit by mutableStateOf(initEqualSplit)
    val selectedPersonIds = mutableStateListOf<Long>().apply { addAll(initSplitPersonIds) }
    val customSplitInputs = mutableStateMapOf<Long, String>().apply { putAll(initCustomSplitInputs) }
    val newPeopleRows = mutableStateListOf<Pair<String, String>>() // name to customAmountStr

    fun clearForNextEntry() {
        title = ""
        note = ""
        showNote = false
        starred = false
        worthItTag = WorthItTag.NEUTRAL
        attachmentPath = null
        goalFundId = null
        showItems = false
        lineItems.clear()
        showSplit = false
        selectedPersonIds.clear()
        customSplitInputs.clear()
        newPeopleRows.clear()
        equalSplit = true
    }
}

internal class IncomeTabDraft(
    initTitle: String,
    initIsRefund: Boolean,
    initStreamId: Long?,
    initRefundCategoryId: Long?,
    initUserPickedRefundCat: Boolean,
    initRefundTimelineId: Long?,
    initAccountId: Long?,
    initStarred: Boolean,
    initAttachment: String?,
    initNote: String,
) {
    var title by mutableStateOf(initTitle)
    var isRefund by mutableStateOf(initIsRefund)
    var streamId by mutableStateOf(initStreamId)
    var refundCategoryId by mutableStateOf(initRefundCategoryId)
    var userPickedRefundCategory by mutableStateOf(initUserPickedRefundCat)
    var refundTimelineId by mutableStateOf(initRefundTimelineId)
    var userTouchedRefundTimeline by mutableStateOf(initRefundTimelineId != null)
    var accountId by mutableStateOf(initAccountId)
    var starred by mutableStateOf(initStarred)
    var attachmentPath by mutableStateOf(initAttachment)
    var note by mutableStateOf(initNote)
    var showNote by mutableStateOf(initNote.isNotBlank())

    fun clearForNextEntry() {
        title = ""
        note = ""
        showNote = false
        starred = false
        attachmentPath = null
        userPickedRefundCategory = false
        refundTimelineId = null
        userTouchedRefundTimeline = false
    }
}

internal class TransferTabDraft(
    initSubType: String,
    initTitle: String,
    initFromAccId: Long?,
    initToAccId: Long?,
    initFundId: Long?,
    initPersonId: Long?,
    initStarred: Boolean,
    initAttachment: String?,
    initNote: String,
) {
    var subType by mutableStateOf(initSubType)
    var title by mutableStateOf(initTitle)
    var fromAccountId by mutableStateOf(initFromAccId)
    var toAccountId by mutableStateOf(initToAccId)
    var fundId by mutableStateOf(initFundId)
    var personId by mutableStateOf(initPersonId)
    var newPersonName by mutableStateOf("")
    var starred by mutableStateOf(initStarred)
    var attachmentPath by mutableStateOf(initAttachment)
    var note by mutableStateOf(initNote)
    var showNote by mutableStateOf(initNote.isNotBlank())

    fun clearForNextEntry() {
        title = ""
        note = ""
        showNote = false
        starred = false
        attachmentPath = null
        newPersonName = ""
    }
}

internal class InvestTabDraft(
    initSubType: String,
    initTitle: String,
    initInvestmentId: Long?,
    initAccountId: Long?,
    initStarred: Boolean,
    initAttachment: String?,
    initNote: String,
) {
    var subType by mutableStateOf(initSubType)
    var title by mutableStateOf(initTitle)
    var investmentId by mutableStateOf(initInvestmentId)
    var accountId by mutableStateOf(initAccountId)
    var starred by mutableStateOf(initStarred)
    var attachmentPath by mutableStateOf(initAttachment)
    var note by mutableStateOf(initNote)
    var showNote by mutableStateOf(initNote.isNotBlank())

    fun clearForNextEntry() {
        title = ""
        note = ""
        showNote = false
        starred = false
        attachmentPath = null
    }
}

internal class QuickLogSessionState(
    val sessionKey: String,
    initActiveTopTab: TopTab,
    initExprField: TextFieldValue,
    initEpochDay: Long,
    val expenseDraft: ExpenseTabDraft,
    val incomeDraft: IncomeTabDraft,
    val transferDraft: TransferTabDraft,
    val investDraft: InvestTabDraft,
    initTempCameraPath: String? = null,
) {
    val activeTopTabState = mutableStateOf(initActiveTopTab)
    val exprFieldState = mutableStateOf(initExprField)
    val epochDayState = mutableLongStateOf(initEpochDay)
    var tempCameraPath by mutableStateOf(initTempCameraPath)
    val sessionCreatedReceipts: MutableSet<String> = mutableSetOf()
}

private fun topTabForType(type: String): TopTab = when (type) {
    EntryType.INCOME -> TopTab.INCOME
    EntryType.INVEST_BUY, EntryType.INVEST_SELL -> TopTab.INVEST
    EntryType.ACCOUNT_TRANSFER,
    EntryType.CARD_BILL_PAYMENT,
    EntryType.FUND_ALLOCATION,
    EntryType.FUND_RELEASE,
    EntryType.IOU_LEND,
    EntryType.IOU_BORROW,
    EntryType.IOU_SETTLE_IN,
    EntryType.IOU_SETTLE_OUT -> TopTab.TRANSFER
    else -> TopTab.EXPENSE
}

private fun Modifier.lockContentScrollFromSheetDismiss(): Modifier =
    this.nestedScroll(
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
                Offset(0f, available.y)

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
                Velocity(0f, available.y)
        }
    )

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun QuickLogSheet(
    initialEntry: EntryWithItems? = null,
    prefillType: String? = null,
    prefillDate: Long? = null,
    metrics: DashboardMetrics,
    accounts: List<Account>,
    categories: List<Category>,
    streams: List<IncomeStream>,
    funds: List<VirtualFund>,
    investments: List<Investment>,
    people: List<Person>,
    emiLoans: List<EmiLoan> = emptyList(),
    timelines: List<TimelineEvent> = emptyList(),
    activeTimeline: TimelineEvent? = null,
    pastEntries: List<EntryWithItems>,
    defaultAccountId: Long?,
    lastExpenseAccountId: Long?,
    lastIncomeAccountId: Long?,
    onCreateCategory: suspend (Category) -> Long,
    onCreateStream: suspend (IncomeStream) -> Long,
    onCreateAccount: suspend (Account) -> Long,
    onCreateFund: suspend (VirtualFund) -> Long,
    onCreateInvestment: suspend (Investment) -> Long,
    onSave: (
        entry: LedgerEntry,
        items: List<EntryLineItem>,
        newSplitPersonName: String?,
        splitDrafts: List<SplitDraftInput>,
        keepOpen: Boolean,
        isQuickRepeat: Boolean,
    ) -> Unit,
    onDelete: (() -> Unit)? = null,
    onPreviewReceipt: (String) -> Unit,
    onDismiss: () -> Unit,
    retainedState: QuickLogSessionState? = null,
    onRetainState: (QuickLogSessionState) -> Unit = {},
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val hapticsOn = LocalHapticsEnabled.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val scrollState: ScrollState = rememberScrollState()

    val existing = initialEntry?.entry
    val isPersistedExisting = existing != null && existing.id > 0L
    val liquidAccounts = remember(accounts) { accounts.filter { AccountKind.isLiquid(it.kind) } }
    val cardAccounts = remember(accounts) { accounts.filter { it.kind == AccountKind.CREDIT_CARD } }
    val goalFunds = remember(funds) { funds.filter { it.fundType != FundType.EMERGENCY } }
    val selectableLoans = remember(emiLoans, existing) { emiLoans.filter { it.active || it.id == existing?.emiLoanId } }

    val startFlowType = remember {
        when {
            existing != null -> existing.type
            prefillType != null -> prefillType
            else -> EntryType.EXPENSE
        }
    }

    val todayEpoch = remember { Dates.todayEpochDay() }
    val validAccIds = remember(accounts) { accounts.map { it.id }.toSet() }
    val validLiquidIds = remember(liquidAccounts) { liquidAccounts.map { it.id }.toSet() }

    val preferredExpenseAccId = remember(validAccIds) {
        lastExpenseAccountId?.takeIf { it in validAccIds }
            ?: defaultAccountId?.takeIf { it in validAccIds }
            ?: accounts.firstOrNull()?.id
    }
    val preferredIncomeAccId = remember(validLiquidIds, validAccIds) {
        lastIncomeAccountId?.takeIf { it in validAccIds }
            ?: defaultAccountId?.takeIf { it in validAccIds }
            ?: liquidAccounts.firstOrNull()?.id
            ?: accounts.firstOrNull()?.id
    }

    val accountsById = remember(accounts) { accounts.associateBy { it.id } }
    val pastRawEntries = remember(pastEntries) { pastEntries.map { it.entry } }
    val sessionKey = remember(existing?.id, prefillType, prefillDate) {
        "${existing?.id ?: "new"}_${prefillType.orEmpty()}_${prefillDate ?: -1L}"
    }

    val sessionState = remember(sessionKey) {
        retainedState?.takeIf { it.sessionKey == sessionKey } ?: run {
            val initTab = topTabForType(startFlowType)
            val initMinor = existing?.amountMinor
            val initialAmountStr = if (initMinor != null && initMinor > 0L) {
                val scale = spec.scaleFactor.toDouble()
                val d = initMinor.toDouble() / scale
                if (initMinor % spec.scaleFactor == 0L) (initMinor / spec.scaleFactor).toString()
                else String.format(Locale.US, "%.${spec.minorDigits}f", d)
            } else ""
            val initEpoch = existing?.epochDay ?: prefillDate ?: todayEpoch

            val isLoan = existing?.type == EntryType.LOAN_EMI_PAYMENT || startFlowType == EntryType.LOAN_EMI_PAYMENT
            val isExp = existing?.type == EntryType.EXPENSE || isLoan || (existing == null && initTab == TopTab.EXPENSE)
            val initItems = if (existing?.type == EntryType.EXPENSE) {
                initialEntry.items.sortedBy { it.sortOrder }.map { li ->
                    val s = if (li.amountMinor > 0L) formatMinorPlain(li.amountMinor, spec) else ""
                    li.title to s
                }
            } else emptyList()
            val existingSplits = if (existing?.type == EntryType.EXPENSE) {
                if (initialEntry.splits.isNotEmpty()) {
                    initialEntry.splits
                } else if (existing.personId != null && existing.splitRecoverableMinor > 0L) {
                    listOf(EntrySplit(personId = existing.personId, amountMinor = existing.splitRecoverableMinor))
                } else emptyList()
            } else emptyList()
            val splitIds = existingSplits.map { it.personId }.toSet()
            val splitCustomMap = existingSplits.associate { it.personId to formatMinorPlain(it.amountMinor, spec) }
            val autoExpTimelineId = existing?.takeIf { isExp && !isLoan }?.timelineId
                ?: if (existing == null && !isLoan && activeTimeline != null && TimelineCalculator.isEpochDayInActiveWindow(activeTimeline, initEpoch)) {
                    activeTimeline.id
                } else null
            val expDraft = ExpenseTabDraft(
                initTitle = if (isExp) existing?.title.orEmpty() else "",
                initCategoryId = existing?.takeIf { isExp && !isLoan }?.categoryId ?: categories.firstOrNull()?.id,
                initIsLoanEmi = isLoan,
                initEmiLoanId = existing?.takeIf { isLoan }?.emiLoanId ?: selectableLoans.firstOrNull()?.id,
                initAccountId = existing?.takeIf { isExp }?.accountId ?: preferredExpenseAccId,
                initGoalFundId = existing?.takeIf { isExp }?.virtualFundId,
                initTimelineId = autoExpTimelineId,
                initWorthIt = existing?.takeIf { isExp }?.worthItTag ?: WorthItTag.NEUTRAL,
                initStarred = existing?.takeIf { isExp }?.pinned ?: false,
                initAttachment = existing?.takeIf { isExp }?.attachmentPath,
                initNote = existing?.takeIf { isExp }?.note.orEmpty(),
                initItems = initItems,
                initSplitPersonIds = splitIds,
                initCustomSplitInputs = splitCustomMap,
                initEqualSplit = existingSplits.isEmpty(),
            )

            val isInc = existing?.type == EntryType.INCOME || (existing == null && initTab == TopTab.INCOME)
            val initIsRefund = existing != null && isInc &&
                IndianSmsEngine.isNonIncomeRefundOrCardCredit(existing, accountsById)
            val initRefundCatId = existing?.takeIf { initIsRefund }?.categoryId
                ?: (if (initIsRefund) {
                    IndianSmsEngine.suggestRefundCategoryId(
                        merchant = "",
                        title = existing?.title.orEmpty(),
                        rawBody = existing?.rawSms.orEmpty(),
                        categories = categories,
                        pastEntries = pastRawEntries,
                    )
                } else null)
                ?: categories.firstOrNull()?.id
            val initStreamId = if (initIsRefund) {
                null
            } else {
                existing?.takeIf { isInc }?.incomeStreamId ?: streams.firstOrNull()?.id
            }
            val incDraft = IncomeTabDraft(
                initTitle = if (isInc) existing?.title.orEmpty() else "",
                initIsRefund = initIsRefund,
                initStreamId = initStreamId,
                initRefundCategoryId = initRefundCatId,
                initUserPickedRefundCat = existing != null && initIsRefund && existing.categoryId != null,
                initRefundTimelineId = existing?.takeIf { initIsRefund }?.timelineId,
                initAccountId = existing?.takeIf { isInc }?.accountId ?: preferredIncomeAccId,
                initStarred = existing?.takeIf { isInc }?.pinned ?: false,
                initAttachment = existing?.takeIf { isInc }?.attachmentPath,
                initNote = existing?.takeIf { isInc }?.note.orEmpty(),
            )

            val isTr = initTab == TopTab.TRANSFER
            val trSub = if (isTr) startFlowType else EntryType.ACCOUNT_TRANSFER
            val fromId = existing?.takeIf { isTr }?.accountId ?: liquidAccounts.firstOrNull()?.id ?: accounts.firstOrNull()?.id
            val toId = existing?.takeIf { isTr }?.targetAccountId
                ?: (if (trSub == EntryType.CARD_BILL_PAYMENT) cardAccounts.firstOrNull()?.id else accounts.firstOrNull { it.id != fromId }?.id)
            val trDraft = TransferTabDraft(
                initSubType = trSub,
                initTitle = if (isTr) existing?.title.orEmpty() else "",
                initFromAccId = fromId,
                initToAccId = toId,
                initFundId = existing?.takeIf { isTr }?.virtualFundId ?: funds.firstOrNull()?.id,
                initPersonId = existing?.takeIf { isTr }?.personId ?: people.firstOrNull()?.id,
                initStarred = existing?.takeIf { isTr }?.pinned ?: false,
                initAttachment = existing?.takeIf { isTr }?.attachmentPath,
                initNote = existing?.takeIf { isTr }?.note.orEmpty(),
            )

            val isInv = initTab == TopTab.INVEST
            val invSub = if (isInv) startFlowType else EntryType.INVEST_BUY
            val invDraft = InvestTabDraft(
                initSubType = invSub,
                initTitle = if (isInv) existing?.title.orEmpty() else "",
                initInvestmentId = existing?.takeIf { isInv }?.investmentId ?: investments.firstOrNull()?.id,
                initAccountId = existing?.takeIf { isInv }?.accountId ?: liquidAccounts.firstOrNull()?.id ?: accounts.firstOrNull()?.id,
                initStarred = existing?.takeIf { isInv }?.pinned ?: false,
                initAttachment = existing?.takeIf { isInv }?.attachmentPath,
                initNote = existing?.takeIf { isInv }?.note.orEmpty(),
            )

            QuickLogSessionState(
                sessionKey = sessionKey,
                initActiveTopTab = initTab,
                initExprField = TextFieldValue(text = initialAmountStr, selection = TextRange(initialAmountStr.length)),
                initEpochDay = initEpoch,
                expenseDraft = expDraft,
                incomeDraft = incDraft,
                transferDraft = trDraft,
                investDraft = invDraft,
            )
        }
    }
    SideEffect { onRetainState(sessionState) }

    var activeTopTab by sessionState.activeTopTabState
    var exprField by sessionState.exprFieldState
    var epochDay by sessionState.epochDayState

    val expenseDraft = sessionState.expenseDraft
    val incomeDraft = sessionState.incomeDraft
    val transferDraft = sessionState.transferDraft
    val investDraft = sessionState.investDraft

    val referenceId = remember { existing?.referenceId.orEmpty() }
    val rawSms = remember { existing?.rawSms.orEmpty() }
    val merchantTag = remember { existing?.merchantOrPerson.orEmpty() }
    var showRawSms by remember { mutableStateOf(false) }

    val amountFocusRequester = remember { FocusRequester() }
    val titleFocusRequester = remember { FocusRequester() }

    var showCalcPad by remember { mutableStateOf(false) }
    var activePicker by remember { mutableStateOf<ActivePicker?>(null) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showPhotoMenu by remember { mutableStateOf(false) }
    var quickCreateKind by remember { mutableStateOf<QuickCreateKind?>(null) }

    var scrollBottomTrigger by remember { mutableIntStateOf(0) }
    LaunchedEffect(scrollBottomTrigger) {
        if (scrollBottomTrigger > 0) {
            delay(140)
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    // Resolve active flowType & current tab's active title/attachment/starred/note
    val currentFlowType = when (activeTopTab) {
        TopTab.EXPENSE -> if (expenseDraft.isLoanEmi) EntryType.LOAN_EMI_PAYMENT else EntryType.EXPENSE
        TopTab.INCOME -> EntryType.INCOME
        TopTab.TRANSFER -> transferDraft.subType
        TopTab.INVEST -> investDraft.subType
    }

    val currentAttachment: String? = when (activeTopTab) {
        TopTab.EXPENSE -> expenseDraft.attachmentPath
        TopTab.INCOME -> incomeDraft.attachmentPath
        TopTab.TRANSFER -> transferDraft.attachmentPath
        TopTab.INVEST -> investDraft.attachmentPath
    }

    fun setCurrentAttachment(v: String?) {
        when (activeTopTab) {
            TopTab.EXPENSE -> expenseDraft.attachmentPath = v
            TopTab.INCOME -> incomeDraft.attachmentPath = v
            TopTab.TRANSFER -> transferDraft.attachmentPath = v
            TopTab.INVEST -> investDraft.attachmentPath = v
        }
    }

    var savedCameraPath by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(sessionState.tempCameraPath)
    }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            val targetTab = activeTopTab
            scope.launch {
                val saved = ReceiptStorage.importAndCompressWebP(context, uri)
                if (saved != null) {
                    sessionState.sessionCreatedReceipts.add(saved)
                    when (targetTab) {
                        TopTab.EXPENSE -> expenseDraft.attachmentPath = saved
                        TopTab.INCOME -> incomeDraft.attachmentPath = saved
                        TopTab.TRANSFER -> transferDraft.attachmentPath = saved
                        TopTab.INVEST -> investDraft.attachmentPath = saved
                    }
                }
            }
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val path = savedCameraPath ?: sessionState.tempCameraPath
        savedCameraPath = null
        sessionState.tempCameraPath = null
        val f = path?.let(::File)
        if (ok && f != null && f.exists()) {
            val targetTab = activeTopTab
            scope.launch {
                val saved = ReceiptStorage.importAndCompressWebP(context, android.net.Uri.fromFile(f))
                runCatching { f.delete() }
                if (saved != null) {
                    sessionState.sessionCreatedReceipts.add(saved)
                    when (targetTab) {
                        TopTab.EXPENSE -> expenseDraft.attachmentPath = saved
                        TopTab.INCOME -> incomeDraft.attachmentPath = saved
                        TopTab.TRANSFER -> transferDraft.attachmentPath = saved
                        TopTab.INVEST -> investDraft.attachmentPath = saved
                    }
                }
            }
        } else {
            runCatching { f?.delete() }
        }
    }

    fun dismissWithTempCleanup() {
        val originalPath = existing?.attachmentPath
        val orphanNewFiles = sessionState.sessionCreatedReceipts
            .filter { it != originalPath }
            .toList()
        sessionState.sessionCreatedReceipts.clear()
        val pendingTemp = savedCameraPath ?: sessionState.tempCameraPath
        savedCameraPath = null
        sessionState.tempCameraPath = null
        if (orphanNewFiles.isNotEmpty() || pendingTemp != null) {
            val appCtx = context.applicationContext
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                pendingTemp?.let { runCatching { File(it).delete() } }
                orphanNewFiles.forEach { path ->
                    ReceiptStorage.deleteIfUnused(appCtx, path)
                }
            }
        }
        onDismiss()
    }

    val activeTitle = when (activeTopTab) {
        TopTab.EXPENSE -> expenseDraft.title
        TopTab.INCOME -> incomeDraft.title
        TopTab.TRANSFER -> transferDraft.title
        TopTab.INVEST -> investDraft.title
    }

    val recallSuggestions = remember(activeTitle, currentFlowType, activeTopTab, incomeDraft.isRefund, pastEntries, accountsById) {
        val q = activeTitle.trim()
        if (q.length < 2 || existing != null) emptyList()
        else {
            pastEntries
                .asSequence()
                .map { it.entry }
                .filter { e ->
                    val matchesType = if (activeTopTab == TopTab.INCOME && incomeDraft.isRefund) {
                        IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById) || e.type == EntryType.EXPENSE
                    } else if (currentFlowType == EntryType.INCOME) {
                        e.type == EntryType.INCOME && !IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)
                    } else {
                        e.type == currentFlowType
                    }
                    matchesType && e.title.contains(q, ignoreCase = true) && !e.title.equals(q, ignoreCase = true)
                }
                .distinctBy { it.title.lowercase(Locale.ROOT) }
                .take(4)
                .toList()
        }
    }

    // Recent distinct Earned Income templates (excludes Refunds; grouped by stream + title, up to 6 templates)
    val quickRepeatIncomes = remember(pastEntries, streams, accountsById) {
        val streamsMap = streams.associateBy { it.id }
        pastEntries
            .asSequence()
            .map { it.entry }
            .filter {
                it.type == EntryType.INCOME &&
                    it.amountMinor > 0L &&
                    !IndianSmsEngine.isNonIncomeRefundOrCardCredit(it, accountsById) &&
                    it.incomeStreamId != null &&
                    streamsMap.containsKey(it.incomeStreamId)
            }
            .distinctBy { (it.incomeStreamId ?: -1L) to it.title.trim().lowercase(Locale.ROOT) }
            .take(6)
            .toList()
    }

    val expr = exprField.text
    val evaluatedMinor = remember(expr, spec) { MoneyFormat.evaluateExpressionToMinor(expr, spec) ?: 0L }
    val hasMathOps = remember(expr) { MoneyFormat.hasOperators(expr) }

    LaunchedEffect(
        existing?.id,
        activeTopTab,
        incomeDraft.isRefund,
        incomeDraft.title,
        evaluatedMinor,
        incomeDraft.accountId,
        activeTimeline?.id,
    ) {
        if (existing == null && activeTopTab == TopTab.INCOME && incomeDraft.isRefund && !incomeDraft.userTouchedRefundTimeline) {
            val matched = if (activeTimeline != null && evaluatedMinor > 0L) {
                val tripExpenses = pastRawEntries.filter {
                    it.timelineId == activeTimeline.id && it.type == EntryType.EXPENSE
                }
                TimelineCalculator.doesRefundMatchTripPayment(
                    refundAmountMinor = evaluatedMinor,
                    refundTitle = incomeDraft.title,
                    refundMerchant = "",
                    refundRawSms = rawSms,
                    refundAccountId = incomeDraft.accountId,
                    tripExpenses = tripExpenses,
                )
            } else false
            incomeDraft.refundTimelineId = if (matched) activeTimeline?.id else null
        }
    }

    // ---------- Validation Rules ----------
    // 1) Expense Receipt Items sum <= Main Amount
    val itemsTotalMinor by remember(expenseDraft, spec) {
        derivedStateOf {
            if (!expenseDraft.showItems) 0L
            else expenseDraft.lineItems.sumOf { MoneyFormat.parseInputToMinor(it.second, spec) ?: 0L }
        }
    }
    val itemsExceedMain = activeTopTab == TopTab.EXPENSE &&
        !expenseDraft.isLoanEmi &&
        expenseDraft.showItems &&
        evaluatedMinor > 0L &&
        itemsTotalMinor > evaluatedMinor

    // 2) Multi-Person Expense Split calculations & sum <= Main Amount
    val validNewPeople = expenseDraft.newPeopleRows.filter { it.first.isNotBlank() }
    val splitFriendCount = expenseDraft.selectedPersonIds.size + validNewPeople.size
    val equalSharePerFriendMinor = if (splitFriendCount > 0 && evaluatedMinor > 0L) {
        evaluatedMinor / (splitFriendCount + 1).toLong()
    } else 0L

    val computedSplitDrafts: List<SplitDraftInput> = if (!expenseDraft.showSplit || splitFriendCount == 0) {
        emptyList()
    } else {
        buildList {
            expenseDraft.selectedPersonIds.forEach { pid ->
                val amt = if (expenseDraft.equalSplit) {
                    equalSharePerFriendMinor
                } else {
                    MoneyFormat.parseInputToMinor(expenseDraft.customSplitInputs[pid].orEmpty(), spec) ?: 0L
                }
                add(SplitDraftInput(personId = pid, amountMinor = amt))
            }
            validNewPeople.forEach { (rawName, customStr) ->
                val amt = if (expenseDraft.equalSplit) {
                    equalSharePerFriendMinor
                } else {
                    MoneyFormat.parseInputToMinor(customStr, spec) ?: 0L
                }
                add(SplitDraftInput(personId = null, newPersonName = rawName.trim(), amountMinor = amt))
            }
        }
    }
    val splitTotalOwedMinor = computedSplitDrafts.sumOf { it.amountMinor }
    val splitExceedsMain = activeTopTab == TopTab.EXPENSE &&
        !expenseDraft.isLoanEmi &&
        expenseDraft.showSplit &&
        splitFriendCount > 0 &&
        evaluatedMinor > 0L &&
        splitTotalOwedMinor > evaluatedMinor

    // 3) Transfer Lend/Borrow Payback Balance Guard (prevents "Got Paid Back" from flipping into "You owe"!)
    val selectedTransferPerson = people.firstOrNull { it.id == transferDraft.personId }
    val iouValidationError: String? = remember(activeTopTab, transferDraft.subType, selectedTransferPerson, evaluatedMinor, spec) {
        if (activeTopTab != TopTab.TRANSFER || evaluatedMinor <= 0L) null
        else when (transferDraft.subType) {
            EntryType.IOU_SETTLE_IN -> {
                val owedToYou = selectedTransferPerson?.netBalanceMinor ?: 0L
                when {
                    selectedTransferPerson == null -> "Select an existing person who owes you money"
                    owedToYou <= 0L -> "${selectedTransferPerson.name} doesn't owe you right now (use 'I Borrowed' or 'Lent to')"
                    evaluatedMinor > owedToYou -> "Exceeds the ${MoneyFormat.format(owedToYou, spec)} ${selectedTransferPerson.name} owes you"
                    else -> null
                }
            }
            EntryType.IOU_SETTLE_OUT -> {
                val youOwe = -(selectedTransferPerson?.netBalanceMinor ?: 0L)
                when {
                    selectedTransferPerson == null -> "Select an existing person you owe"
                    youOwe <= 0L -> "You don't owe ${selectedTransferPerson.name} right now (use 'Lent to' if giving money)"
                    evaluatedMinor > youOwe -> "Exceeds the ${MoneyFormat.format(youOwe, spec)} you owe ${selectedTransferPerson.name}"
                    else -> null
                }
            }
            else -> null
        }
    }

    val fundsById = remember(funds) { funds.associateBy { it.id } }
    val investmentsById = remember(investments) { investments.associateBy { it.id } }
    val peopleById = remember(people) { people.associateBy { it.id } }
    val validLoanIds = remember(selectableLoans) { selectableLoans.map { it.id }.toSet() }
    val draftValidationError: String? = remember(
        activeTopTab,
        currentFlowType,
        evaluatedMinor,
        expenseDraft.accountId,
        expenseDraft.emiLoanId,
        incomeDraft.accountId,
        transferDraft.fromAccountId,
        transferDraft.toAccountId,
        transferDraft.fundId,
        transferDraft.personId,
        transferDraft.newPersonName,
        investDraft.accountId,
        investDraft.investmentId,
        accountsById,
        fundsById,
        investmentsById,
        peopleById,
        validLoanIds,
        spec,
        existing,
        itemsExceedMain,
        splitExceedsMain,
    ) {
        val accId = when (activeTopTab) {
            TopTab.EXPENSE -> expenseDraft.accountId
            TopTab.INCOME -> incomeDraft.accountId
            TopTab.TRANSFER -> transferDraft.fromAccountId
            TopTab.INVEST -> investDraft.accountId
        }
        EntryDraftValidator.validateDraft(
            entryType = currentFlowType,
            amountMinor = evaluatedMinor,
            accountId = accId,
            targetAccountId = if (activeTopTab == TopTab.TRANSFER) transferDraft.toAccountId else null,
            fundId = if (activeTopTab == TopTab.TRANSFER) transferDraft.fundId else null,
            investmentId = if (activeTopTab == TopTab.INVEST) investDraft.investmentId else null,
            personId = if (activeTopTab == TopTab.TRANSFER) transferDraft.personId else null,
            newPersonName = if (activeTopTab == TopTab.TRANSFER) transferDraft.newPersonName else "",
            emiLoanId = if (activeTopTab == TopTab.EXPENSE) expenseDraft.emiLoanId else null,
            accountsById = accountsById,
            fundsById = fundsById,
            investmentsById = investmentsById,
            peopleById = peopleById,
            validLoanIds = validLoanIds,
            spec = spec,
            existingEntry = existing,
            itemsExceedMain = itemsExceedMain,
            splitExceedsMain = splitExceedsMain,
        )
    }
    val canSave = evaluatedMinor > 0L && draftValidationError == null

    fun togglePicker(p: ActivePicker, scrollToBottom: Boolean = false) {
        val next = if (activePicker == p) null else p
        activePicker = next
        if (next != null && scrollToBottom) scrollBottomTrigger++
    }

    fun setAmountMajorValue(minor: Long) {
        val str = if (minor <= 0L) "" else formatMinorPlain(minor, spec)
        exprField = TextFieldValue(text = str, selection = TextRange(str.length))
    }

    fun toggleCalcPad() {
        if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        if (!showCalcPad) {
            keyboardController?.hide()
            showCalcPad = true
            scope.launch {
                delay(40)
                runCatching { amountFocusRequester.requestFocus() }
            }
        } else {
            if (hasMathOps && evaluatedMinor > 0L) setAmountMajorValue(evaluatedMinor)
            showCalcPad = false
            focusManager.clearFocus()
        }
    }

    fun pressCalcKey(key: String) {
        if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        runCatching { amountFocusRequester.requestFocus() }

        val curText = exprField.text
        val selMin = exprField.selection.min.coerceIn(0, curText.length)
        val selMax = exprField.selection.max.coerceIn(0, curText.length)

        when (key) {
            "⌫" -> {
                if (selMin != selMax) {
                    val next = curText.removeRange(selMin, selMax)
                    exprField = TextFieldValue(next, TextRange(selMin))
                } else if (selMin > 0) {
                    val removeStart = if (selMin >= 3 && curText.substring(selMin - 3, selMin).matches(Regex(""" [+\-−×÷] """))) {
                        selMin - 3
                    } else selMin - 1
                    val next = curText.removeRange(removeStart, selMin)
                    exprField = TextFieldValue(next, TextRange(removeStart))
                }
            }
            "=" -> if (evaluatedMinor > 0L) setAmountMajorValue(evaluatedMinor)
            "+", "−", "×", "÷" -> {
                if (curText.isEmpty()) return
                val before = curText.substring(0, selMin).trimEnd()
                val after = curText.substring(selMax).trimStart()
                val cleanedBefore = if (before.lastOrNull() in listOf('+', '−', '-', '×', '*', '÷', '/')) {
                    before.dropLast(1).trimEnd()
                } else before
                if (cleanedBefore.isEmpty()) return
                val inserted = "$cleanedBefore $key "
                val next = inserted + after
                exprField = TextFieldValue(next, TextRange(inserted.length))
            }
            "." -> {
                val before = curText.substring(0, selMin)
                val after = curText.substring(selMax)
                val tokenStart = before.lastIndexOfAny(charArrayOf(' ', '+', '−', '-', '×', '÷')) + 1
                val tokenEndRel = after.indexOfAny(charArrayOf(' ', '+', '−', '-', '×', '÷')).let { if (it < 0) after.length else it }
                val currentNumberToken = before.substring(tokenStart) + after.substring(0, tokenEndRel)
                if (!currentNumberToken.contains('.')) {
                    val ins = if (before.substring(tokenStart).isEmpty()) "0." else "."
                    val next = before + ins + after
                    exprField = TextFieldValue(next, TextRange(before.length + ins.length))
                }
            }
            else -> {
                if (curText.length - (selMax - selMin) + key.length <= 24) {
                    val next = curText.substring(0, selMin) + key + curText.substring(selMax)
                    exprField = TextFieldValue(next, TextRange(selMin + key.length))
                }
            }
        }
    }

    fun submitSave(keepOpen: Boolean) {
        if (!canSave) return
        val finalMinor = evaluatedMinor

        val builtItems = if (activeTopTab == TopTab.EXPENSE && !expenseDraft.isLoanEmi && expenseDraft.showItems) {
            expenseDraft.lineItems.mapNotNull { (itemTitle, itemAmtStr) ->
                val cleanTitle = itemTitle.trim()
                val itemMinor = MoneyFormat.parseInputToMinor(itemAmtStr, spec) ?: 0L
                if (cleanTitle.isBlank() && itemMinor <= 0L) null
                else EntryLineItem(title = cleanTitle.ifBlank { "Item" }, amountMinor = itemMinor)
            }
        } else emptyList()

        val entry: LedgerEntry
        var singleNewIouPerson: String? = null
        var multiSplits: List<SplitDraftInput> = emptyList()

        val knownPeopleNamesLower = people
            .mapNotNull { p -> p.name.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() } }
            .toSet()
        val hadInlinePlaceBefore = existing != null && TitleTagParser.extract(existing.title).place.isNotBlank()
        fun resolveTitleAndMerchant(typedTitle: String, defaultTitle: String, allowFallbackMerchant: Boolean): Pair<String, String> {
            val raw = typedTitle.trim()
            val parsed = TitleTagParser.extract(raw)
            val finalTitle = when {
                raw.isBlank() -> defaultTitle
                parsed.cleanTitle.isBlank() -> "$defaultTitle $raw"
                else -> raw
            }
            val fallbackCandidate = merchantTag.trim()
            val fallbackIsPerson = fallbackCandidate.isNotEmpty() && (
                fallbackCandidate.lowercase(Locale.ROOT) in knownPeopleNamesLower ||
                    parsed.people.any { it.equals(fallbackCandidate, ignoreCase = true) }
                )
            val finalMerchant = when {
                parsed.place.isNotBlank() -> parsed.place
                hadInlinePlaceBefore || !allowFallbackMerchant || fallbackIsPerson || rawSms.isNotBlank() -> ""
                else -> fallbackCandidate
            }
            return finalTitle to finalMerchant
        }

        when (activeTopTab) {
            TopTab.EXPENSE -> {
                if (expenseDraft.isLoanEmi) {
                    val chosenLoan = selectableLoans.firstOrNull { it.id == expenseDraft.emiLoanId }
                    val defaultTitle = chosenLoan?.let { "${it.title} EMI" } ?: "Loan EMI"
                    val (resolvedTitle, resolvedMerchant) = resolveTitleAndMerchant(expenseDraft.title, defaultTitle, allowFallbackMerchant = false)
                    entry = LedgerEntry(
                        id = existing?.id ?: 0L,
                        type = EntryType.LOAN_EMI_PAYMENT,
                        amountMinor = finalMinor,
                        currencyCode = spec.code,
                        baseAmountMinor = finalMinor,
                        title = resolvedTitle,
                        merchantOrPerson = resolvedMerchant,
                        note = if (expenseDraft.showNote) expenseDraft.note.trim() else "",
                        referenceId = referenceId,
                        rawSms = rawSms,
                        epochDay = epochDay,
                        timeMinutes = existing?.timeMinutes ?: Dates.nowMinutes(),
                        accountId = expenseDraft.accountId,
                        categoryId = chosenLoan?.categoryId,
                        emiLoanId = chosenLoan?.id,
                        pinned = expenseDraft.starred,
                        attachmentPath = expenseDraft.attachmentPath,
                        createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                    )
                } else {
                    val defaultTitle = categories.firstOrNull { it.id == expenseDraft.categoryId }?.name ?: "Expense"
                    val (resolvedTitle, resolvedMerchant) = resolveTitleAndMerchant(expenseDraft.title, defaultTitle, allowFallbackMerchant = true)
                    multiSplits = computedSplitDrafts.filter { it.amountMinor > 0L }
                    entry = LedgerEntry(
                        id = existing?.id ?: 0L,
                        type = EntryType.EXPENSE,
                        amountMinor = finalMinor,
                        currencyCode = spec.code,
                        baseAmountMinor = finalMinor,
                        title = resolvedTitle,
                        merchantOrPerson = resolvedMerchant,
                        note = if (expenseDraft.showNote) expenseDraft.note.trim() else "",
                        referenceId = referenceId,
                        rawSms = rawSms,
                        epochDay = epochDay,
                        timeMinutes = existing?.timeMinutes ?: Dates.nowMinutes(),
                        accountId = expenseDraft.accountId,
                        categoryId = expenseDraft.categoryId,
                        virtualFundId = expenseDraft.goalFundId,
                        timelineId = expenseDraft.timelineId,
                        splitRecoverableMinor = multiSplits.sumOf { it.amountMinor },
                        worthItTag = expenseDraft.worthItTag,
                        pinned = expenseDraft.starred,
                        attachmentPath = expenseDraft.attachmentPath,
                        createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                    )
                }
            }

            TopTab.INCOME -> {
                val chosenRefundCatId = if (incomeDraft.isRefund) {
                    incomeDraft.refundCategoryId ?: categories.firstOrNull()?.id
                } else null
                val defaultTitle = if (incomeDraft.isRefund) {
                    val catName = categories.firstOrNull { it.id == chosenRefundCatId }?.name
                    if (catName != null) "Refund · $catName" else "Refund"
                } else {
                    streams.firstOrNull { it.id == incomeDraft.streamId }?.name ?: "Income"
                }
                val (resolvedTitle, resolvedMerchant) = resolveTitleAndMerchant(incomeDraft.title, defaultTitle, allowFallbackMerchant = false)
                entry = LedgerEntry(
                    id = existing?.id ?: 0L,
                    type = EntryType.INCOME,
                    amountMinor = finalMinor,
                    currencyCode = spec.code,
                    baseAmountMinor = finalMinor,
                    title = resolvedTitle,
                    merchantOrPerson = resolvedMerchant,
                    note = if (incomeDraft.showNote) incomeDraft.note.trim() else "",
                    referenceId = referenceId,
                    rawSms = rawSms,
                    epochDay = epochDay,
                    timeMinutes = existing?.timeMinutes ?: Dates.nowMinutes(),
                    accountId = incomeDraft.accountId,
                    categoryId = chosenRefundCatId,
                    incomeStreamId = if (incomeDraft.isRefund) null else (incomeDraft.streamId ?: streams.firstOrNull()?.id),
                    timelineId = if (incomeDraft.isRefund) incomeDraft.refundTimelineId else null,
                    pinned = incomeDraft.starred,
                    attachmentPath = incomeDraft.attachmentPath,
                    createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                )
            }

            TopTab.TRANSFER -> {
                val sub = transferDraft.subType
                val whoName = selectedTransferPerson?.name ?: transferDraft.newPersonName.ifBlank { "Friend" }
                val defaultTitle = when (sub) {
                    EntryType.CARD_BILL_PAYMENT -> "${accounts.firstOrNull { it.id == transferDraft.toAccountId }?.name ?: "Credit Card"} Bill Paid"
                    EntryType.ACCOUNT_TRANSFER -> {
                        val a = accounts.firstOrNull { it.id == transferDraft.fromAccountId }?.name ?: "Account"
                        val b = accounts.firstOrNull { it.id == transferDraft.toAccountId }?.name ?: "Account"
                        "$a → $b"
                    }
                    EntryType.FUND_ALLOCATION -> "Added to ${funds.firstOrNull { it.id == transferDraft.fundId }?.name ?: "Fund"}"
                    EntryType.FUND_RELEASE -> "Released from ${funds.firstOrNull { it.id == transferDraft.fundId }?.name ?: "Fund"}"
                    EntryType.IOU_LEND -> "Lent to $whoName"
                    EntryType.IOU_BORROW -> "Borrowed from $whoName"
                    EntryType.IOU_SETTLE_IN -> "Got paid back by $whoName"
                    EntryType.IOU_SETTLE_OUT -> "Repaid $whoName"
                    else -> "Transfer"
                }
                val isFundOp = sub == EntryType.FUND_ALLOCATION || sub == EntryType.FUND_RELEASE
                val isTwoAcc = sub == EntryType.ACCOUNT_TRANSFER || sub == EntryType.CARD_BILL_PAYMENT
                val isIou = sub.startsWith("IOU_")
                if (isIou && transferDraft.personId == null && transferDraft.newPersonName.isNotBlank()) {
                    singleNewIouPerson = transferDraft.newPersonName.trim()
                }
                val (resolvedTitle, resolvedMerchant) = resolveTitleAndMerchant(transferDraft.title, defaultTitle, allowFallbackMerchant = false)
                entry = LedgerEntry(
                    id = existing?.id ?: 0L,
                    type = sub,
                    amountMinor = finalMinor,
                    currencyCode = spec.code,
                    baseAmountMinor = finalMinor,
                    title = resolvedTitle,
                    merchantOrPerson = resolvedMerchant,
                    note = if (transferDraft.showNote) transferDraft.note.trim() else "",
                    referenceId = referenceId,
                    rawSms = rawSms,
                    epochDay = epochDay,
                    timeMinutes = existing?.timeMinutes ?: Dates.nowMinutes(),
                    accountId = if (isFundOp) null else transferDraft.fromAccountId,
                    targetAccountId = if (isTwoAcc) transferDraft.toAccountId else null,
                    virtualFundId = if (isFundOp) transferDraft.fundId else null,
                    personId = if (isIou) transferDraft.personId else null,
                    pinned = transferDraft.starred,
                    attachmentPath = transferDraft.attachmentPath,
                    createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                )
            }

            TopTab.INVEST -> {
                val sub = investDraft.subType
                val invName = investments.firstOrNull { it.id == investDraft.investmentId }?.name ?: "Investment"
                val defaultTitle = if (sub == EntryType.INVEST_BUY) invName else "Withdrew · $invName"
                val (resolvedTitle, resolvedMerchant) = resolveTitleAndMerchant(investDraft.title, defaultTitle, allowFallbackMerchant = false)
                entry = LedgerEntry(
                    id = existing?.id ?: 0L,
                    type = sub,
                    amountMinor = finalMinor,
                    currencyCode = spec.code,
                    baseAmountMinor = finalMinor,
                    title = resolvedTitle,
                    merchantOrPerson = resolvedMerchant,
                    note = if (investDraft.showNote) investDraft.note.trim() else "",
                    referenceId = referenceId,
                    rawSms = rawSms,
                    epochDay = epochDay,
                    timeMinutes = existing?.timeMinutes ?: Dates.nowMinutes(),
                    accountId = investDraft.accountId,
                    investmentId = investDraft.investmentId,
                    pinned = investDraft.starred,
                    attachmentPath = investDraft.attachmentPath,
                    createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                )
            }
        }

        if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        entry.attachmentPath?.let { sessionState.sessionCreatedReceipts.remove(it) }
        onSave(entry, builtItems, singleNewIouPerson, multiSplits, keepOpen, false)

        if (keepOpen && existing == null) {
            exprField = TextFieldValue("", TextRange(0))
            activePicker = null
            when (activeTopTab) {
                TopTab.EXPENSE -> expenseDraft.clearForNextEntry()
                TopTab.INCOME -> incomeDraft.clearForNextEntry()
                TopTab.TRANSFER -> transferDraft.clearForNextEntry()
                TopTab.INVEST -> investDraft.clearForNextEntry()
            }
        }
    }

    val whenLabel = when (epochDay) {
        todayEpoch -> "Today"
        todayEpoch - 1L -> "Yesterday"
        else -> Dates.formatDayLabel(epochDay)
    }

    ModalBottomSheet(
        onDismissRequest = ::dismissWithTempCleanup,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = t.card,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 12.dp, bottom = 6.dp)
                    .size(40.dp, 5.dp)
                    .clip(CircleShape)
                    .background(t.divider)
            )
        }
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .lockContentScrollFromSheetDismiss()
                .verticalScroll(scrollState)
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 22.dp)
                .padding(bottom = 18.dp)
        ) {
            // =========================================================================
            // LAYER 1: 4 Main Tabs (44.dp — Switching preserves every tab's draft!)
            // =========================================================================
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(50))
                    .background(t.cardAlt)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                listOf(
                    "Expense" to TopTab.EXPENSE,
                    "Income" to TopTab.INCOME,
                    "Transfer" to TopTab.TRANSFER,
                    "Invest" to TopTab.INVEST,
                ).forEach { (label, tab) ->
                    val isSelected = activeTopTab == tab
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(50))
                            .background(if (isSelected) t.accentStrong else Color.Transparent)
                            .clickable {
                                if (!isSelected) {
                                    activeTopTab = tab
                                    activePicker = null // Close dropdown while keeping all per-tab draft values!
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            label,
                            style = MaterialTheme.typography.labelLarge,
                            color = if (isSelected) (if (t.dark) Color(0xFF121214) else Color.White) else t.textMuted
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // =========================================================================
            // LAYER 2: Fixed-Height Borderless Amount Row + Inline Result + Calc Toggle
            // =========================================================================
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    spec.symbol.trim(),
                    style = MaterialTheme.typography.headlineLarge.copy(fontSize = 31.sp, fontWeight = FontWeight.ExtraBold),
                    color = if (evaluatedMinor > 0L) t.accentStrong else t.textFaint
                )
                Spacer(Modifier.width(8.dp))

                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    key(showCalcPad) {
                        InterceptPlatformTextInput(
                            interceptor = { request, nextHandler ->
                                if (showCalcPad) awaitCancellation() else nextHandler.startInputMethod(request)
                            }
                        ) {
                            BasicTextField(
                                value = exprField,
                                onValueChange = { next ->
                                    val filtered = next.text.filter { ch ->
                                        ch.isDigit() || ch in listOf('.', ' ', '+', '−', '-', '×', '÷')
                                    }
                                    exprField = if (filtered == next.text) next else next.copy(text = filtered)
                                },
                                singleLine = true,
                                cursorBrush = SolidColor(t.accentStrong),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Decimal,
                                    imeAction = ImeAction.Next,
                                ),
                                keyboardActions = KeyboardActions(
                                    onNext = { runCatching { titleFocusRequester.requestFocus() } }
                                ),
                                textStyle = MaterialTheme.typography.headlineLarge.copy(
                                    fontSize = if (expr.length > 11) 24.sp else 32.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = t.text,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(amountFocusRequester),
                                decorationBox = { inner ->
                                    if (expr.isEmpty()) {
                                        Text(
                                            "0",
                                            style = MaterialTheme.typography.headlineLarge.copy(
                                                fontSize = 32.sp,
                                                fontWeight = FontWeight.ExtraBold
                                            ),
                                            color = t.textFaint
                                        )
                                    }
                                    inner()
                                }
                            )
                        }
                    }
                }

                if (hasMathOps && evaluatedMinor > 0L) {
                    Text(
                        "= ${MoneyFormat.format(evaluatedMinor, spec)}",
                        style = MaterialTheme.typography.labelLarge,
                        color = t.accentStrong,
                        modifier = Modifier.padding(end = 8.dp)
                    )
                }

                if (existing != null && onDelete != null) {
                    ConfirmDeleteButton(onConfirmDelete = onDelete)
                    Spacer(Modifier.width(4.dp))
                }

                Row(
                    Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (showCalcPad) t.accentStrong else t.cardAlt)
                        .clickable { toggleCalcPad() }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Rounded.Calculate,
                        contentDescription = "Calculator pad",
                        tint = if (showCalcPad) (if (t.dark) Color(0xFF121214) else Color.White) else t.textMuted,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (showCalcPad) "Done" else "Calc",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (showCalcPad) (if (t.dark) Color(0xFF121214) else Color.White) else t.textMuted
                    )
                }
            }

            AnimatedVisibility(visible = showCalcPad) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(t.cardAlt.copy(alpha = 0.65f))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        listOf("7", "8", "9", "÷", "⌫"),
                        listOf("4", "5", "6", "×", "+"),
                        listOf("1", "2", "3", "−", "="),
                    ).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            row.forEach { k ->
                                val isOp = k in listOf("+", "−", "×", "÷", "=", "⌫")
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .height(42.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (isOp) t.accentSoft else t.card)
                                        .clickable { pressCalcKey(k) },
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (k == "⌫") {
                                        Icon(Icons.AutoMirrored.Rounded.Backspace, "Delete", tint = t.accentStrong, modifier = Modifier.size(18.dp))
                                    } else {
                                        Text(k, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = t.text)
                                    }
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("00", "0", ".").forEach { k ->
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(42.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(t.card)
                                    .clickable { pressCalcKey(k) },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(k, style = MaterialTheme.typography.titleMedium, color = t.text)
                            }
                        }
                        Box(
                            Modifier
                                .weight(2f)
                                .height(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(t.accentStrong)
                                .clickable { toggleCalcPad() },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "Apply",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (t.dark) Color(0xFF121214) else Color.White
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = t.divider)
            Spacer(Modifier.height(10.dp))

            // =========================================================================
            // LAYER 3: Single-Line Borderless Title / Memo (Fixed 36.dp across ALL 4 tabs!)
            // =========================================================================
            val titlePlaceholder = when (activeTopTab) {
                TopTab.EXPENSE -> if (expenseDraft.isLoanEmi) "EMI memo (auto-fills loan name if blank)" else "What was this for? (@place, w/ who)"
                TopTab.INCOME -> if (incomeDraft.isRefund) "Refund for what? (e.g. Amazon return)" else "Income title (e.g. Salary @ Company)"
                TopTab.INVEST -> "Memo (auto-fills asset name if blank)"
                TopTab.TRANSFER -> "Transfer memo (optional)"
            }

            Box(
                Modifier
                    .fillMaxWidth()
                    .height(36.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                BasicTextField(
                    value = activeTitle,
                    onValueChange = { v ->
                        val clean = v.take(80)
                        when (activeTopTab) {
                            TopTab.EXPENSE -> expenseDraft.title = clean
                            TopTab.INCOME -> {
                                incomeDraft.title = clean
                                if (incomeDraft.isRefund && !incomeDraft.userPickedRefundCategory && clean.trim().length >= 2) {
                                    IndianSmsEngine.suggestRefundCategoryId(
                                        merchant = "",
                                        title = clean,
                                        rawBody = rawSms,
                                        categories = categories,
                                        pastEntries = pastRawEntries,
                                    )?.let { suggested ->
                                        incomeDraft.refundCategoryId = suggested
                                    }
                                }
                            }
                            TopTab.TRANSFER -> transferDraft.title = clean
                            TopTab.INVEST -> investDraft.title = clean
                        }
                    },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.titleLarge.copy(color = t.text, fontWeight = FontWeight.SemiBold),
                    cursorBrush = SolidColor(t.accentStrong),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(titleFocusRequester)
                        .onFocusChanged { if (it.isFocused) showCalcPad = false },
                    decorationBox = { inner ->
                        if (activeTitle.isEmpty()) {
                            Text(
                                titlePlaceholder,
                                style = MaterialTheme.typography.titleLarge,
                                color = t.textFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        inner()
                    }
                )
            }

            if (recallSuggestions.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    recallSuggestions.forEach { past ->
                        AssistChip(
                            onClick = {
                                when (activeTopTab) {
                                    TopTab.EXPENSE -> {
                                        expenseDraft.title = past.title
                                        if (past.categoryId != null) expenseDraft.categoryId = past.categoryId
                                        if (past.accountId != null) expenseDraft.accountId = past.accountId
                                    }
                                    TopTab.INCOME -> {
                                        if (incomeDraft.isRefund) {
                                            val baseClean = TitleTagParser.extract(past.title).cleanTitle.ifBlank { past.title }
                                            incomeDraft.title = if (past.type == EntryType.EXPENSE && !IndianSmsEngine.isRefundLikeTitle(baseClean)) {
                                                "Refund · $baseClean"
                                            } else past.title
                                            if (past.categoryId != null) {
                                                incomeDraft.refundCategoryId = past.categoryId
                                                incomeDraft.userPickedRefundCategory = true
                                            }
                                        } else {
                                            incomeDraft.title = past.title
                                            if (past.incomeStreamId != null) incomeDraft.streamId = past.incomeStreamId
                                            if (past.accountId != null) incomeDraft.accountId = past.accountId
                                        }
                                    }
                                    TopTab.TRANSFER -> transferDraft.title = past.title
                                    TopTab.INVEST -> investDraft.title = past.title
                                }
                            },
                            label = { Text("↺ ${past.title}", style = MaterialTheme.typography.labelSmall) },
                            shape = RoundedCornerShape(50)
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // =========================================================================
            // LAYER 4: Single Row of Primary Smart Selector Pills (Fixed 38.dp!)
            // =========================================================================
            val expCat = categories.firstOrNull { it.id == expenseDraft.categoryId }
            val expLoan = selectableLoans.firstOrNull { it.id == expenseDraft.emiLoanId }
            val expAcc = accounts.firstOrNull { it.id == expenseDraft.accountId }
            val incStream = streams.firstOrNull { it.id == incomeDraft.streamId }
            val incRefCat = categories.firstOrNull { it.id == incomeDraft.refundCategoryId } ?: categories.firstOrNull()
            val incAcc = accounts.firstOrNull { it.id == incomeDraft.accountId }
            val trFromAcc = accounts.firstOrNull { it.id == transferDraft.fromAccountId }
            val trToAcc = accounts.firstOrNull { it.id == transferDraft.toAccountId }
            val trFund = funds.firstOrNull { it.id == transferDraft.fundId }
            val invAsset = investments.firstOrNull { it.id == investDraft.investmentId }
            val invAcc = accounts.firstOrNull { it.id == investDraft.accountId }

            Row(
                Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (activeTopTab) {
                    TopTab.EXPENSE -> {
                        val catAccent = Palette.vivid.getOrElse(expCat?.colorIndex ?: 3) { t.accentStrong }
                        CompactSelectorPill(
                            text = if (expenseDraft.isLoanEmi) "📆 Loan EMI" else (expCat?.let { "${it.emoji} ${it.name}" } ?: "Category"),
                            expanded = activePicker == ActivePicker.PRIMARY_TARGET,
                            accent = if (expenseDraft.isLoanEmi) Palette.warning else catAccent,
                            onClick = { togglePicker(ActivePicker.PRIMARY_TARGET) }
                        )
                        if (expenseDraft.isLoanEmi) {
                            CompactSelectorPill(
                                text = expLoan?.let { "${it.emoji} ${it.title}" } ?: "Select Loan",
                                expanded = activePicker == ActivePicker.ASSET_OR_ROUTE,
                                accent = Palette.warning,
                                onClick = { togglePicker(ActivePicker.ASSET_OR_ROUTE) }
                            )
                        }
                        CompactSelectorPill(
                            text = expAcc?.let { "${it.emoji} ${it.name}" } ?: "Paid via",
                            expanded = activePicker == ActivePicker.ACCOUNT,
                            accent = if (expAcc?.kind == AccountKind.CREDIT_CARD) Palette.invest else t.accentStrong,
                            onClick = { togglePicker(ActivePicker.ACCOUNT) }
                        )
                        CompactSelectorPill(
                            text = whenLabel,
                            leadingIcon = Icons.Rounded.CalendarToday,
                            expanded = activePicker == ActivePicker.WHEN,
                            accent = t.accentStrong,
                            onClick = { togglePicker(ActivePicker.WHEN) }
                        )
                    }

                    TopTab.INCOME -> {
                        CompactSelectorPill(
                            text = if (incomeDraft.isRefund) "↩️ Refund" else (incStream?.let { "${it.emoji} ${it.name}" } ?: "Stream"),
                            expanded = activePicker == ActivePicker.PRIMARY_TARGET,
                            accent = Palette.income,
                            onClick = { togglePicker(ActivePicker.PRIMARY_TARGET) }
                        )
                        if (incomeDraft.isRefund) {
                            val refCatAccent = Palette.vivid.getOrElse(incRefCat?.colorIndex ?: 3) { Palette.income }
                            CompactSelectorPill(
                                text = incRefCat?.let { "${it.emoji} ${it.name}" } ?: "Category",
                                expanded = activePicker == ActivePicker.ASSET_OR_ROUTE,
                                accent = refCatAccent,
                                onClick = { togglePicker(ActivePicker.ASSET_OR_ROUTE) }
                            )
                        }
                        CompactSelectorPill(
                            text = incAcc?.let { "${it.emoji} ${it.name}" } ?: "Account",
                            expanded = activePicker == ActivePicker.ACCOUNT,
                            accent = if (incAcc?.kind == AccountKind.CREDIT_CARD) Palette.invest else Palette.income,
                            onClick = { togglePicker(ActivePicker.ACCOUNT) }
                        )
                        CompactSelectorPill(
                            text = whenLabel,
                            leadingIcon = Icons.Rounded.CalendarToday,
                            expanded = activePicker == ActivePicker.WHEN,
                            accent = t.accentStrong,
                            onClick = { togglePicker(ActivePicker.WHEN) }
                        )
                    }

                    TopTab.TRANSFER -> {
                        val moveLabel = when (transferDraft.subType) {
                            EntryType.CARD_BILL_PAYMENT -> "💳 Card Bill"
                            EntryType.FUND_ALLOCATION -> "🎯 + To Fund"
                            EntryType.FUND_RELEASE -> "🎯 − From Fund"
                            EntryType.IOU_LEND -> "↗ Lent to"
                            EntryType.IOU_BORROW -> "↙ I Borrowed"
                            EntryType.IOU_SETTLE_IN -> "↙ Got Paid Back"
                            EntryType.IOU_SETTLE_OUT -> "↗ I Repaid"
                            else -> "⇄ Account Transfer"
                        }
                        CompactSelectorPill(
                            text = moveLabel,
                            expanded = activePicker == ActivePicker.PRIMARY_TARGET,
                            accent = Palette.transfer,
                            onClick = { togglePicker(ActivePicker.PRIMARY_TARGET) }
                        )

                        val routeLabel = when (transferDraft.subType) {
                            EntryType.ACCOUNT_TRANSFER, EntryType.CARD_BILL_PAYMENT -> {
                                "${trFromAcc?.name ?: "From"} → ${trToAcc?.name ?: "To"}"
                            }
                            EntryType.FUND_ALLOCATION, EntryType.FUND_RELEASE -> {
                                trFund?.let { "${it.emoji} ${it.name}" } ?: "Pick Fund"
                            }
                            else -> {
                                val who = selectedTransferPerson?.name ?: transferDraft.newPersonName.ifBlank { "Pick Person" }
                                val acc = trFromAcc?.name ?: "Account"
                                "$who · $acc"
                            }
                        }
                        CompactSelectorPill(
                            text = routeLabel,
                            expanded = activePicker == ActivePicker.ASSET_OR_ROUTE,
                            accent = Palette.transfer,
                            onClick = { togglePicker(ActivePicker.ASSET_OR_ROUTE) }
                        )

                        CompactSelectorPill(
                            text = whenLabel,
                            leadingIcon = Icons.Rounded.CalendarToday,
                            expanded = activePicker == ActivePicker.WHEN,
                            accent = t.accentStrong,
                            onClick = { togglePicker(ActivePicker.WHEN) }
                        )
                    }

                    TopTab.INVEST -> {
                        CompactSelectorPill(
                            text = if (investDraft.subType == EntryType.INVEST_BUY) "📈 Invest / SIP" else "↩️ Withdraw",
                            expanded = activePicker == ActivePicker.PRIMARY_TARGET,
                            accent = Palette.invest,
                            onClick = { togglePicker(ActivePicker.PRIMARY_TARGET) }
                        )
                        CompactSelectorPill(
                            text = invAsset?.let { "${it.emoji} ${it.name}" } ?: "+ Pick Asset",
                            expanded = activePicker == ActivePicker.ASSET_OR_ROUTE,
                            accent = Palette.invest,
                            onClick = { togglePicker(ActivePicker.ASSET_OR_ROUTE) }
                        )
                        CompactSelectorPill(
                            text = invAcc?.let { "${it.emoji} ${it.name}" } ?: "Account",
                            expanded = activePicker == ActivePicker.ACCOUNT,
                            accent = t.accentStrong,
                            onClick = { togglePicker(ActivePicker.ACCOUNT) }
                        )
                        CompactSelectorPill(
                            text = whenLabel,
                            leadingIcon = Icons.Rounded.CalendarToday,
                            expanded = activePicker == ActivePicker.WHEN,
                            accent = t.accentStrong,
                            onClick = { togglePicker(ActivePicker.WHEN) }
                        )
                    }
                }
            }

            // Inline Accordion Picker Strip for Layer 4
            AnimatedVisibility(visible = activePicker in listOf(ActivePicker.PRIMARY_TARGET, ActivePicker.ASSET_OR_ROUTE, ActivePicker.ACCOUNT, ActivePicker.WHEN)) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(t.cardAlt.copy(alpha = 0.55f))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when (activePicker) {
                        ActivePicker.PRIMARY_TARGET -> {
                            when (activeTopTab) {
                                TopTab.EXPENSE -> {
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        categories.forEach { cat ->
                                            val c = Palette.vivid.getOrElse(cat.colorIndex) { t.accentStrong }
                                            TidyOptionPill("${cat.emoji} ${cat.name}", !expenseDraft.isLoanEmi && expenseDraft.categoryId == cat.id, c) {
                                                expenseDraft.isLoanEmi = false
                                                expenseDraft.categoryId = cat.id
                                                activePicker = null
                                            }
                                        }
                                        if (selectableLoans.isNotEmpty() || expenseDraft.isLoanEmi) {
                                            TidyOptionPill("📆 Loan EMI", expenseDraft.isLoanEmi, Palette.warning) {
                                                expenseDraft.isLoanEmi = true
                                                expenseDraft.emiLoanId = expenseDraft.emiLoanId?.takeIf { id -> selectableLoans.any { it.id == id } }
                                                    ?: selectableLoans.firstOrNull()?.id
                                                activePicker = if (selectableLoans.size > 1) ActivePicker.ASSET_OR_ROUTE else null
                                            }
                                        }
                                        AddNewPill { quickCreateKind = QuickCreateKind.CATEGORY }
                                    }
                                }
                                TopTab.INCOME -> {
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TidyOptionPill("↩️ Refund", incomeDraft.isRefund, Palette.income) {
                                            incomeDraft.isRefund = true
                                            if (incomeDraft.refundCategoryId == null) {
                                                incomeDraft.refundCategoryId = IndianSmsEngine.suggestRefundCategoryId(
                                                    merchant = "",
                                                    title = incomeDraft.title,
                                                    rawBody = rawSms,
                                                    categories = categories,
                                                    pastEntries = pastRawEntries,
                                                ) ?: categories.firstOrNull()?.id
                                            }
                                            activePicker = ActivePicker.ASSET_OR_ROUTE
                                        }
                                        streams.forEach { st ->
                                            TidyOptionPill("${st.emoji} ${st.name}", !incomeDraft.isRefund && incomeDraft.streamId == st.id, Palette.income) {
                                                incomeDraft.isRefund = false
                                                incomeDraft.streamId = st.id
                                                if (accounts.firstOrNull { it.id == incomeDraft.accountId }?.kind == AccountKind.CREDIT_CARD) {
                                                    incomeDraft.accountId = liquidAccounts.firstOrNull()?.id ?: incomeDraft.accountId
                                                }
                                                activePicker = null
                                            }
                                        }
                                        AddNewPill { quickCreateKind = QuickCreateKind.STREAM }
                                    }
                                }
                                TopTab.TRANSFER -> {
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TidyOptionPill("⇄ Account Transfer", transferDraft.subType == EntryType.ACCOUNT_TRANSFER, Palette.transfer) {
                                            transferDraft.subType = EntryType.ACCOUNT_TRANSFER
                                            if (transferDraft.toAccountId == transferDraft.fromAccountId) {
                                                transferDraft.toAccountId = accounts.firstOrNull { it.id != transferDraft.fromAccountId }?.id
                                            }
                                            activePicker = ActivePicker.ASSET_OR_ROUTE
                                        }
                                        if (cardAccounts.isNotEmpty()) {
                                            TidyOptionPill("💳 Card Bill", transferDraft.subType == EntryType.CARD_BILL_PAYMENT, Palette.invest) {
                                                transferDraft.subType = EntryType.CARD_BILL_PAYMENT
                                                transferDraft.fromAccountId = liquidAccounts.firstOrNull()?.id
                                                transferDraft.toAccountId = cardAccounts.firstOrNull()?.id
                                                activePicker = ActivePicker.ASSET_OR_ROUTE
                                            }
                                        }
                                        TidyOptionPill("🎯 + To Fund", transferDraft.subType == EntryType.FUND_ALLOCATION, Palette.transfer) {
                                            transferDraft.subType = EntryType.FUND_ALLOCATION
                                            if (transferDraft.fundId == null) transferDraft.fundId = funds.firstOrNull()?.id
                                            activePicker = ActivePicker.ASSET_OR_ROUTE
                                        }
                                        TidyOptionPill("🎯 − From Fund", transferDraft.subType == EntryType.FUND_RELEASE, Palette.transfer) {
                                            transferDraft.subType = EntryType.FUND_RELEASE
                                            if (transferDraft.fundId == null) transferDraft.fundId = funds.firstOrNull()?.id
                                            activePicker = ActivePicker.ASSET_OR_ROUTE
                                        }
                                        TidyOptionPill("↗ Lent to", transferDraft.subType == EntryType.IOU_LEND, Palette.warning) {
                                            transferDraft.subType = EntryType.IOU_LEND
                                            activePicker = ActivePicker.ASSET_OR_ROUTE
                                        }
                                        TidyOptionPill("↙ I Borrowed", transferDraft.subType == EntryType.IOU_BORROW, Palette.warning) {
                                            transferDraft.subType = EntryType.IOU_BORROW
                                            activePicker = ActivePicker.ASSET_OR_ROUTE
                                        }
                                        TidyOptionPill("↙ Got Paid Back", transferDraft.subType == EntryType.IOU_SETTLE_IN, Palette.income) {
                                            transferDraft.subType = EntryType.IOU_SETTLE_IN
                                            activePicker = ActivePicker.ASSET_OR_ROUTE
                                        }
                                        TidyOptionPill("↗ I Repaid", transferDraft.subType == EntryType.IOU_SETTLE_OUT, Palette.transfer) {
                                            transferDraft.subType = EntryType.IOU_SETTLE_OUT
                                            activePicker = ActivePicker.ASSET_OR_ROUTE
                                        }
                                    }
                                }
                                TopTab.INVEST -> {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TidyOptionPill("📈 Invest / SIP", investDraft.subType == EntryType.INVEST_BUY, Palette.invest) {
                                            investDraft.subType = EntryType.INVEST_BUY
                                            activePicker = null
                                        }
                                        TidyOptionPill("↩️ Withdraw", investDraft.subType == EntryType.INVEST_SELL, Palette.income) {
                                            investDraft.subType = EntryType.INVEST_SELL
                                            activePicker = null
                                        }
                                    }
                                }
                            }
                        }

                        ActivePicker.ACCOUNT -> {
                            val pool = when {
                                activeTopTab == TopTab.INVEST -> liquidAccounts
                                activeTopTab == TopTab.INCOME && !incomeDraft.isRefund -> liquidAccounts.ifEmpty { accounts }
                                else -> accounts
                            }
                            val curAccId = when (activeTopTab) {
                                TopTab.EXPENSE -> expenseDraft.accountId
                                TopTab.INCOME -> incomeDraft.accountId
                                TopTab.INVEST -> investDraft.accountId
                                TopTab.TRANSFER -> transferDraft.fromAccountId
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                pool.forEach { acc ->
                                    val suffix = if (acc.last4Digits.isNotBlank()) " ••${acc.last4Digits}" else ""
                                    val c = if (acc.kind == AccountKind.CREDIT_CARD) Palette.invest else t.accentStrong
                                    TidyOptionPill("${acc.emoji} ${acc.name}$suffix", curAccId == acc.id, c) {
                                        when (activeTopTab) {
                                            TopTab.EXPENSE -> expenseDraft.accountId = acc.id
                                            TopTab.INCOME -> {
                                                incomeDraft.accountId = acc.id
                                                if (acc.kind == AccountKind.CREDIT_CARD) {
                                                    incomeDraft.isRefund = true
                                                }
                                            }
                                            TopTab.INVEST -> investDraft.accountId = acc.id
                                            TopTab.TRANSFER -> transferDraft.fromAccountId = acc.id
                                        }
                                        activePicker = null
                                    }
                                }
                                AddNewPill { quickCreateKind = QuickCreateKind.ACCOUNT }
                            }
                        }

                        ActivePicker.ASSET_OR_ROUTE -> {
                            when {
                                activeTopTab == TopTab.EXPENSE && expenseDraft.isLoanEmi -> {
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        selectableLoans.forEach { loan ->
                                            TidyOptionPill("${loan.emoji} ${loan.title}", expenseDraft.emiLoanId == loan.id, Palette.warning) {
                                                expenseDraft.emiLoanId = loan.id
                                                activePicker = null
                                            }
                                        }
                                    }
                                }
                                activeTopTab == TopTab.INCOME && incomeDraft.isRefund -> {
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        categories.forEach { cat ->
                                            val c = Palette.vivid.getOrElse(cat.colorIndex) { t.accentStrong }
                                            TidyOptionPill("${cat.emoji} ${cat.name}", (incomeDraft.refundCategoryId ?: categories.firstOrNull()?.id) == cat.id, c) {
                                                incomeDraft.refundCategoryId = cat.id
                                                incomeDraft.userPickedRefundCategory = true
                                                activePicker = null
                                            }
                                        }
                                        AddNewPill { quickCreateKind = QuickCreateKind.CATEGORY }
                                    }
                                }
                                activeTopTab == TopTab.INVEST -> {
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        investments.forEach { inv ->
                                            TidyOptionPill("${inv.emoji} ${inv.name}", investDraft.investmentId == inv.id, Palette.invest) {
                                                investDraft.investmentId = inv.id
                                                activePicker = null
                                            }
                                        }
                                        AddNewPill { quickCreateKind = QuickCreateKind.INVESTMENT }
                                    }
                                }
                                transferDraft.subType == EntryType.ACCOUNT_TRANSFER || transferDraft.subType == EntryType.CARD_BILL_PAYMENT -> {
                                    val fromPool = if (transferDraft.subType == EntryType.CARD_BILL_PAYMENT) liquidAccounts else accounts
                                    val toPool = if (transferDraft.subType == EntryType.CARD_BILL_PAYMENT) cardAccounts else accounts.filter { it.id != transferDraft.fromAccountId }
                                    Text("From", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        fromPool.forEach { acc ->
                                            TidyOptionPill("${acc.emoji} ${acc.name}", transferDraft.fromAccountId == acc.id, t.accentStrong) {
                                                transferDraft.fromAccountId = acc.id
                                                if (transferDraft.toAccountId == acc.id) {
                                                    transferDraft.toAccountId = accounts.firstOrNull { it.id != acc.id }?.id
                                                }
                                            }
                                        }
                                    }
                                    Text("To", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        toPool.forEach { acc ->
                                            TidyOptionPill("${acc.emoji} ${acc.name}", transferDraft.toAccountId == acc.id, Palette.transfer) {
                                                transferDraft.toAccountId = acc.id
                                                activePicker = null
                                            }
                                        }
                                    }
                                }
                                transferDraft.subType == EntryType.FUND_ALLOCATION || transferDraft.subType == EntryType.FUND_RELEASE -> {
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        funds.forEach { f ->
                                            TidyOptionPill("${f.emoji} ${f.name}", transferDraft.fundId == f.id, Palette.transfer) {
                                                transferDraft.fundId = f.id
                                                activePicker = null
                                            }
                                        }
                                        AddNewPill { quickCreateKind = QuickCreateKind.FUND }
                                    }
                                }
                                else -> { // IOU person + live balance preview + account
                                    Text("Person", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        people.forEach { p ->
                                            TidyOptionPill("${p.emoji} ${p.name}", transferDraft.personId == p.id, Palette.warning) {
                                                transferDraft.personId = p.id
                                            }
                                        }
                                        if (transferDraft.subType == EntryType.IOU_LEND || transferDraft.subType == EntryType.IOU_BORROW) {
                                            TidyOptionPill("+ New person", transferDraft.personId == null, Palette.warning) {
                                                transferDraft.personId = null
                                            }
                                        }
                                    }
                                    if (selectedTransferPerson != null) {
                                        val net = selectedTransferPerson.netBalanceMinor
                                        val balLine = when {
                                            net > 0L -> "${selectedTransferPerson.name} currently owes you ${fmtMoney(net)}"
                                            net < 0L -> "You currently owe ${selectedTransferPerson.name} ${fmtMoney(-net)}"
                                            else -> "Current balance with ${selectedTransferPerson.name}: ${fmtMoney(0L)}"
                                        }
                                        Text(
                                            balLine,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = when {
                                                net > 0L -> Palette.income
                                                net < 0L -> Palette.danger
                                                else -> t.textMuted
                                            }
                                        )
                                    } else if (transferDraft.subType == EntryType.IOU_LEND || transferDraft.subType == EntryType.IOU_BORROW) {
                                        OutlinedTextField(
                                            value = transferDraft.newPersonName,
                                            onValueChange = { transferDraft.newPersonName = it.take(30) },
                                            placeholder = { Text("Person's name") },
                                            singleLine = true,
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .onFocusChanged { if (it.isFocused) showCalcPad = false }
                                        )
                                    }
                                    Text("Account", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        liquidAccounts.forEach { acc ->
                                            TidyOptionPill("${acc.emoji} ${acc.name}", transferDraft.fromAccountId == acc.id, t.accentStrong) {
                                                transferDraft.fromAccountId = acc.id
                                                if (transferDraft.personId != null || transferDraft.newPersonName.isNotBlank()) activePicker = null
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        ActivePicker.WHEN -> {
                            val isToday = epochDay == todayEpoch
                            val isYesterday = epochDay == todayEpoch - 1L
                            val isCustom = !isToday && !isYesterday
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TidyOptionPill("Today", isToday, t.accentStrong) {
                                    epochDay = todayEpoch
                                    activePicker = null
                                }
                                TidyOptionPill("Yesterday", isYesterday, t.accentStrong) {
                                    epochDay = todayEpoch - 1L
                                    activePicker = null
                                }
                                TidyOptionPill(
                                    text = if (isCustom) Dates.formatDayLabel(epochDay) else "Pick date…",
                                    selected = isCustom,
                                    accent = t.accentStrong,
                                    onClick = { showDatePicker = true }
                                )
                            }
                        }

                        else -> {}
                    }
                }
            }

            if (activeTopTab == TopTab.INCOME && incomeDraft.isRefund) {
                Spacer(Modifier.height(8.dp))
                val hintCatName = incRefCat?.name ?: "spending"
                val isCardRefund = incAcc?.kind == AccountKind.CREDIT_CARD
                Text(
                    if (isCardRefund) "↩️ Reduces your card bill & $hintCatName spending · not counted as income"
                    else "↩️ Refunds reduce your $hintCatName spending · not counted as income",
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.income
                )
            }

            if (iouValidationError != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "⚠ $iouValidationError",
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.danger
                )
            }

            Spacer(Modifier.height(12.dp))

            // =========================================================================
            // LAYER 5: Uniform 34.dp Secondary Extras Row
            // =========================================================================
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (activeTopTab == TopTab.EXPENSE && !expenseDraft.isLoanEmi) {
                    UniformSecondaryPill(
                        text = if (expenseDraft.lineItems.isEmpty()) "Items" else "Items (${expenseDraft.lineItems.size})",
                        icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                        active = expenseDraft.showItems,
                        onClick = {
                            val opening = !expenseDraft.showItems
                            expenseDraft.showItems = opening
                            if (opening) {
                                if (expenseDraft.lineItems.isEmpty()) expenseDraft.lineItems.add("" to "")
                                scrollBottomTrigger++
                            }
                        }
                    )
                    UniformSecondaryPill(
                        text = if (splitFriendCount > 0 && expenseDraft.showSplit) "Split ($splitFriendCount)" else "Split",
                        icon = Icons.AutoMirrored.Rounded.CallSplit,
                        active = expenseDraft.showSplit,
                        onClick = {
                            val opening = !expenseDraft.showSplit
                            expenseDraft.showSplit = opening
                            if (opening) {
                                if (expenseDraft.selectedPersonIds.isEmpty() && expenseDraft.newPeopleRows.isEmpty() && people.isNotEmpty()) {
                                    expenseDraft.selectedPersonIds.add(people.first().id)
                                }
                                scrollBottomTrigger++
                            }
                        }
                    )
                    Box {
                        UniformSecondaryPill(
                            text = if (expenseDraft.attachmentPath != null) "Bill ✓" else "Bill",
                            icon = Icons.Rounded.PhotoCamera,
                            active = expenseDraft.attachmentPath != null,
                            onClick = { showPhotoMenu = true }
                        )
                        PhotoSourceDropdown(
                            expanded = showPhotoMenu,
                            hasExisting = currentAttachment != null,
                            onDismiss = { showPhotoMenu = false },
                            onPickGallery = {
                                showPhotoMenu = false
                                photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            },
                            onTakeCamera = {
                                showPhotoMenu = false
                                val (file, uri) = ReceiptStorage.createTempCameraUri(context)
                                savedCameraPath = file.absolutePath
                                sessionState.tempCameraPath = file.absolutePath
                                cameraLauncher.launch(uri)
                            },
                            onPreview = { showPhotoMenu = false; currentAttachment?.let(onPreviewReceipt) },
                            onRemove = { showPhotoMenu = false; setCurrentAttachment(null) }
                        )
                    }
                    val moodLabel = when (expenseDraft.worthItTag) {
                        WorthItTag.WORTH_IT -> "Worth it"
                        WorthItTag.IMPULSE -> "Impulse"
                        else -> "Mood"
                    }
                    UniformSecondaryPill(
                        text = moodLabel,
                        icon = Icons.Rounded.AutoAwesome,
                        active = expenseDraft.worthItTag != WorthItTag.NEUTRAL || activePicker == ActivePicker.MOOD,
                        hasChevron = true,
                        onClick = { togglePicker(ActivePicker.MOOD, scrollToBottom = true) }
                    )
                    val attachedExpTrip = timelines.firstOrNull { it.id == expenseDraft.timelineId }
                    if (activeTimeline != null || attachedExpTrip != null) {
                        val chipTrip = attachedExpTrip ?: activeTimeline
                        UniformSecondaryPill(
                            text = if (attachedExpTrip != null) "${attachedExpTrip.emoji} ${attachedExpTrip.name}" else "Trip",
                            icon = Icons.Rounded.Luggage,
                            active = attachedExpTrip != null || activePicker == ActivePicker.TRIP,
                            hasChevron = timelines.size > 1,
                            onClick = {
                                if (timelines.size <= 1 && chipTrip != null) {
                                    expenseDraft.timelineId = if (expenseDraft.timelineId == chipTrip.id) null else chipTrip.id
                                } else {
                                    togglePicker(ActivePicker.TRIP, scrollToBottom = true)
                                }
                            }
                        )
                    }
                    UniformSecondaryPill(
                        text = "More",
                        icon = Icons.Rounded.Tune,
                        active = activePicker == ActivePicker.MORE || expenseDraft.starred || expenseDraft.showNote || expenseDraft.goalFundId != null || (activeTimeline == null && expenseDraft.timelineId != null),
                        hasChevron = true,
                        onClick = { togglePicker(ActivePicker.MORE, scrollToBottom = true) }
                    )
                } else {
                    val tabStarred = when (activeTopTab) {
                        TopTab.EXPENSE -> expenseDraft.starred
                        TopTab.INCOME -> incomeDraft.starred
                        TopTab.TRANSFER -> transferDraft.starred
                        else -> investDraft.starred
                    }
                    val tabShowNote = when (activeTopTab) {
                        TopTab.EXPENSE -> expenseDraft.showNote
                        TopTab.INCOME -> incomeDraft.showNote
                        TopTab.TRANSFER -> transferDraft.showNote
                        else -> investDraft.showNote
                    }

                    if (activeTopTab == TopTab.INCOME && incomeDraft.isRefund && timelines.isNotEmpty()) {
                        val attachedRefTrip = timelines.firstOrNull { it.id == incomeDraft.refundTimelineId }
                        UniformSecondaryPill(
                            text = if (attachedRefTrip != null) "${attachedRefTrip.emoji} ${attachedRefTrip.name}" else "Trip",
                            icon = Icons.Rounded.Luggage,
                            active = attachedRefTrip != null || activePicker == ActivePicker.TRIP,
                            hasChevron = timelines.size > 1,
                            onClick = {
                                if (timelines.size == 1) {
                                    val onlyTrip = timelines.first()
                                    incomeDraft.userTouchedRefundTimeline = true
                                    incomeDraft.refundTimelineId = if (incomeDraft.refundTimelineId == onlyTrip.id) null else onlyTrip.id
                                } else {
                                    togglePicker(ActivePicker.TRIP, scrollToBottom = true)
                                }
                            }
                        )
                    }
                    if (activeTopTab == TopTab.INCOME && !incomeDraft.isRefund && existing == null && quickRepeatIncomes.isNotEmpty()) {
                        UniformSecondaryPill(
                            text = "Repeat",
                            icon = Icons.Rounded.Bolt,
                            active = activePicker == ActivePicker.QUICK_REPEAT,
                            hasChevron = true,
                            onClick = { togglePicker(ActivePicker.QUICK_REPEAT, scrollToBottom = true) }
                        )
                    }

                    if (activeTopTab == TopTab.TRANSFER && transferDraft.subType == EntryType.CARD_BILL_PAYMENT) {
                        val cardSummary = remember(transferDraft.toAccountId, metrics.creditCards) {
                            metrics.creditCards.firstOrNull { it.account.id == transferDraft.toAccountId }
                        }
                        if (cardSummary != null && cardSummary.account.cachedBalanceMinor > 0L) {
                            val fillAmt = if (cardSummary.statementDueMinor > 0L) cardSummary.statementDueMinor else cardSummary.account.cachedBalanceMinor
                            UniformSecondaryPill(
                                text = "Fill ${fmtMoney(fillAmt)}",
                                icon = Icons.Rounded.Check,
                                active = true,
                                onClick = { setAmountMajorValue(fillAmt) }
                            )
                        }
                    }
                    if (activeTopTab == TopTab.TRANSFER && (transferDraft.subType == EntryType.IOU_SETTLE_IN || transferDraft.subType == EntryType.IOU_SETTLE_OUT)) {
                        val settleFull = if (transferDraft.subType == EntryType.IOU_SETTLE_IN) {
                            (selectedTransferPerson?.netBalanceMinor ?: 0L).coerceAtLeast(0L)
                        } else {
                            (-(selectedTransferPerson?.netBalanceMinor ?: 0L)).coerceAtLeast(0L)
                        }
                        if (settleFull > 0L) {
                            UniformSecondaryPill(
                                text = "Full ${fmtMoney(settleFull)}",
                                icon = Icons.Rounded.Check,
                                active = true,
                                onClick = { setAmountMajorValue(settleFull) }
                            )
                        }
                    }

                    Box {
                        UniformSecondaryPill(
                            text = if (currentAttachment != null) "Proof ✓" else "Proof",
                            icon = Icons.Rounded.PhotoCamera,
                            active = currentAttachment != null,
                            onClick = { showPhotoMenu = true }
                        )
                        PhotoSourceDropdown(
                            expanded = showPhotoMenu,
                            hasExisting = currentAttachment != null,
                            onDismiss = { showPhotoMenu = false },
                            onPickGallery = {
                                showPhotoMenu = false
                                photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            },
                            onTakeCamera = {
                                showPhotoMenu = false
                                val (file, uri) = ReceiptStorage.createTempCameraUri(context)
                                savedCameraPath = file.absolutePath
                                sessionState.tempCameraPath = file.absolutePath
                                cameraLauncher.launch(uri)
                            },
                            onPreview = { showPhotoMenu = false; currentAttachment?.let(onPreviewReceipt) },
                            onRemove = { showPhotoMenu = false; setCurrentAttachment(null) }
                        )
                    }
                    UniformSecondaryPill(
                        text = "Star",
                        icon = if (tabStarred) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                        active = tabStarred,
                        onClick = {
                            when (activeTopTab) {
                                TopTab.EXPENSE -> expenseDraft.starred = !expenseDraft.starred
                                TopTab.INCOME -> incomeDraft.starred = !incomeDraft.starred
                                TopTab.TRANSFER -> transferDraft.starred = !transferDraft.starred
                                TopTab.INVEST -> investDraft.starred = !investDraft.starred
                            }
                        }
                    )
                    UniformSecondaryPill(
                        text = "Note",
                        icon = Icons.AutoMirrored.Rounded.Notes,
                        active = tabShowNote,
                        onClick = {
                            val opening = !tabShowNote
                            when (activeTopTab) {
                                TopTab.EXPENSE -> expenseDraft.showNote = opening
                                TopTab.INCOME -> incomeDraft.showNote = opening
                                TopTab.TRANSFER -> transferDraft.showNote = opening
                                TopTab.INVEST -> investDraft.showNote = opening
                            }
                            if (opening) scrollBottomTrigger++
                        }
                    )
                }
                if (rawSms.isNotBlank()) {
                    UniformSecondaryPill(
                        text = "Raw SMS",
                        icon = Icons.Rounded.Sms,
                        active = showRawSms,
                        hasChevron = true,
                        onClick = {
                            val opening = !showRawSms
                            showRawSms = opening
                            if (opening) scrollBottomTrigger++
                        }
                    )
                }
            }

            // Inline Picker for Mood (Expense)
            AnimatedVisibility(visible = activeTopTab == TopTab.EXPENSE && !expenseDraft.isLoanEmi && activePicker == ActivePicker.MOOD) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(t.cardAlt.copy(alpha = 0.55f))
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TidyOptionPill("Normal", expenseDraft.worthItTag == WorthItTag.NEUTRAL, t.accentStrong) {
                        expenseDraft.worthItTag = WorthItTag.NEUTRAL
                        activePicker = null
                    }
                    TidyOptionPill("✨ Worth it", expenseDraft.worthItTag == WorthItTag.WORTH_IT, Color(0xFFD99A00)) {
                        expenseDraft.worthItTag = WorthItTag.WORTH_IT
                        activePicker = null
                    }
                    TidyOptionPill("😅 Impulse", expenseDraft.worthItTag == WorthItTag.IMPULSE, Palette.expense) {
                        expenseDraft.worthItTag = WorthItTag.IMPULSE
                        activePicker = null
                    }
                }
            }

            // Inline Picker for Quick Repeat (Income — Equal initial tab height + explicit Edit vs 1-Tap Log!)
            AnimatedVisibility(visible = activeTopTab == TopTab.INCOME && existing == null && activePicker == ActivePicker.QUICK_REPEAT) {
                val streamsMap = remember(streams) { streams.associateBy { it.id } }
                val accountsMap = remember(accounts) { accounts.associateBy { it.id } }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(t.cardAlt.copy(alpha = 0.55f))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Tap an income to pre-fill & edit · or tap Log for $whenLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = t.textMuted,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    quickRepeatIncomes.forEach { tmpl ->
                        val st = streamsMap[tmpl.incomeStreamId]
                        val acc = tmpl.accountId?.let { accountsMap[it] }
                        val labelName = tmpl.title.ifBlank { st?.name ?: "Income" }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(t.card)
                                .clickable {
                                    if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    setAmountMajorValue(tmpl.amountMinor)
                                    incomeDraft.title = labelName
                                    if (tmpl.incomeStreamId != null) incomeDraft.streamId = tmpl.incomeStreamId
                                    if (tmpl.accountId != null && acc != null) incomeDraft.accountId = tmpl.accountId
                                    activePicker = null
                                }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(st?.emoji ?: "💰", fontSize = 18.sp)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(labelName, style = MaterialTheme.typography.titleSmall, color = t.text, maxLines = 1)
                                Text(
                                    "${fmtMoney(tmpl.amountMinor)}${acc?.let { " · ${it.name}" }.orEmpty()}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = t.textMuted,
                                    maxLines = 1
                                )
                            }
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(Palette.income.copy(alpha = if (t.dark) 0.24f else 0.15f))
                                    .clickable {
                                        if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        val quickEntry = LedgerEntry(
                                            type = EntryType.INCOME,
                                            amountMinor = tmpl.amountMinor,
                                            currencyCode = spec.code,
                                            baseAmountMinor = tmpl.amountMinor,
                                            title = labelName,
                                            epochDay = epochDay,
                                            timeMinutes = Dates.nowMinutes(),
                                            accountId = (tmpl.accountId?.takeIf { accountsMap.containsKey(it) }) ?: incomeDraft.accountId,
                                            incomeStreamId = tmpl.incomeStreamId,
                                        )
                                        onSave(quickEntry, emptyList(), null, emptyList(), false, true)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Bolt, null, tint = Palette.income, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("Log", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold), color = Palette.income)
                            }
                        }
                    }
                }
            }

            // Inline Picker for Trip (Expense & Income Refund)
            AnimatedVisibility(visible = activePicker == ActivePicker.TRIP && ((activeTopTab == TopTab.EXPENSE && !expenseDraft.isLoanEmi) || (activeTopTab == TopTab.INCOME && incomeDraft.isRefund))) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(t.cardAlt.copy(alpha = 0.55f))
                        .horizontalScroll(rememberScrollState())
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val currentId = if (activeTopTab == TopTab.EXPENSE) expenseDraft.timelineId else incomeDraft.refundTimelineId
                    TidyOptionPill("No trip", currentId == null, t.accentStrong) {
                        if (activeTopTab == TopTab.EXPENSE && !expenseDraft.isLoanEmi) {
                            expenseDraft.timelineId = null
                        } else {
                            incomeDraft.userTouchedRefundTimeline = true
                            incomeDraft.refundTimelineId = null
                        }
                        activePicker = null
                    }
                    timelines.forEach { tr ->
                        val c = Palette.vivid.getOrElse(tr.colorIndex) { t.accentStrong }
                        TidyOptionPill("${tr.emoji} ${tr.name}", currentId == tr.id, c) {
                            if (activeTopTab == TopTab.EXPENSE && !expenseDraft.isLoanEmi) {
                                expenseDraft.timelineId = tr.id
                            } else {
                                incomeDraft.userTouchedRefundTimeline = true
                                incomeDraft.refundTimelineId = tr.id
                            }
                            activePicker = null
                        }
                    }
                }
            }

            // Inline Picker for More (Expense — "+ Note" unified naming!)
            AnimatedVisibility(visible = activeTopTab == TopTab.EXPENSE && !expenseDraft.isLoanEmi && activePicker == ActivePicker.MORE) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(t.cardAlt.copy(alpha = 0.55f))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TidyOptionPill("⭐ Star", expenseDraft.starred, Color(0xFFD99A00)) {
                            expenseDraft.starred = !expenseDraft.starred
                        }
                        TidyOptionPill("Note", expenseDraft.showNote, t.accentStrong) {
                            val opening = !expenseDraft.showNote
                            expenseDraft.showNote = opening
                            if (opening) scrollBottomTrigger++
                        }
                    }
                    if (goalFunds.isNotEmpty()) {
                        Text("Pay from a saved Goal Fund?", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TidyOptionPill("Normal budget", expenseDraft.goalFundId == null, t.accentStrong) {
                                expenseDraft.goalFundId = null
                                activePicker = null
                            }
                            goalFunds.forEach { gf ->
                                TidyOptionPill("${gf.emoji} ${gf.name}", expenseDraft.goalFundId == gf.id, Palette.transfer) {
                                    expenseDraft.goalFundId = gf.id
                                    activePicker = null
                                }
                            }
                        }
                    }
                    if (timelines.isNotEmpty() && activeTimeline == null) {
                        Text("Group into a Trip?", style = MaterialTheme.typography.labelSmall, color = t.textMuted)
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TidyOptionPill("None", expenseDraft.timelineId == null, t.accentStrong) {
                                expenseDraft.timelineId = null
                                activePicker = null
                            }
                            timelines.forEach { tr ->
                                val c = Palette.vivid.getOrElse(tr.colorIndex) { t.accentStrong }
                                TidyOptionPill("${tr.emoji} ${tr.name}", expenseDraft.timelineId == tr.id, c) {
                                    expenseDraft.timelineId = tr.id
                                    activePicker = null
                                }
                            }
                        }
                    }
                }
            }

            // Expandable Receipt Items Section (with Total <= Main Amount rule!)
            AnimatedVisibility(visible = activeTopTab == TopTab.EXPENSE && !expenseDraft.isLoanEmi && expenseDraft.showItems) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(t.cardAlt.copy(alpha = 0.6f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Receipt items", style = MaterialTheme.typography.labelLarge, color = t.text, modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                if (itemsTotalMinor > 0L) setAmountMajorValue(itemsTotalMinor)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) { Text("Sum → Total", style = MaterialTheme.typography.labelSmall, color = t.accentStrong) }
                        TextButton(
                            onClick = {
                                expenseDraft.lineItems.add("" to "")
                                scrollBottomTrigger++
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) { Text("+ Add", style = MaterialTheme.typography.labelMedium, color = t.accentStrong) }
                    }
                    expenseDraft.lineItems.forEachIndexed { idx, (liTitle, liAmt) ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = liTitle,
                                onValueChange = { expenseDraft.lineItems[idx] = it.take(50) to liAmt },
                                placeholder = { Text("Item ${idx + 1}") },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1.5f)
                                    .onFocusChanged { if (it.isFocused) showCalcPad = false }
                            )
                            OutlinedTextField(
                                value = liAmt,
                                onValueChange = { expenseDraft.lineItems[idx] = liTitle to it.filter { ch -> ch.isDigit() || ch == '.' } },
                                placeholder = { Text(spec.symbol.trim()) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(0.9f)
                                    .onFocusChanged { if (it.isFocused) showCalcPad = false }
                            )
                            IconButton(onClick = { expenseDraft.lineItems.removeAt(idx) }, modifier = Modifier.size(30.dp)) {
                                Icon(Icons.Rounded.Close, "Remove", tint = t.textMuted, modifier = Modifier.size(17.dp))
                            }
                        }
                    }
                    if (itemsExceedMain) {
                        Text(
                            "⚠ Items total (${fmtMoney(itemsTotalMinor)}) cannot exceed main amount (${fmtMoney(evaluatedMinor)}) — tap 'Sum → Total' or reduce.",
                            style = MaterialTheme.typography.labelSmall,
                            color = Palette.danger
                        )
                    }
                }
            }

            // Expandable Multi-Person Expense Split Section (with Equal/Custom & Owed <= Main Amount rule!)
            AnimatedVisibility(visible = activeTopTab == TopTab.EXPENSE && !expenseDraft.isLoanEmi && expenseDraft.showSplit) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(t.cardAlt.copy(alpha = 0.6f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Split with people", style = MaterialTheme.typography.labelLarge, color = t.text, modifier = Modifier.weight(1f))
                        TidyOptionPill(
                            text = if (expenseDraft.equalSplit) "Equal ✓" else "Custom",
                            selected = expenseDraft.equalSplit,
                            accent = t.accentStrong,
                            onClick = {
                                val nextEqual = !expenseDraft.equalSplit
                                if (!nextEqual && equalSharePerFriendMinor > 0L) {
                                    // Seed custom fields with current equal shares so tweaking one person is effortless!
                                    val shareStr = formatMinorPlain(equalSharePerFriendMinor, spec)
                                    expenseDraft.selectedPersonIds.forEach { pid ->
                                        if (expenseDraft.customSplitInputs[pid].isNullOrBlank()) {
                                            expenseDraft.customSplitInputs[pid] = shareStr
                                        }
                                    }
                                    expenseDraft.newPeopleRows.indices.forEach { idx ->
                                        val row = expenseDraft.newPeopleRows[idx]
                                        if (row.second.isBlank()) expenseDraft.newPeopleRows[idx] = row.first to shareStr
                                    }
                                }
                                expenseDraft.equalSplit = nextEqual
                            }
                        )
                    }

                    // Multi-select existing people + "+ New person"
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        people.forEach { p ->
                            val isChosen = p.id in expenseDraft.selectedPersonIds
                            TidyOptionPill("${p.emoji} ${p.name}", isChosen, t.accentStrong) {
                                if (isChosen) expenseDraft.selectedPersonIds.remove(p.id)
                                else expenseDraft.selectedPersonIds.add(p.id)
                            }
                        }
                        AddNewPill {
                            expenseDraft.newPeopleRows.add("" to "")
                            scrollBottomTrigger++
                        }
                    }

                    // Selected existing people share rows
                    val peopleById = remember(people) { people.associateBy { it.id } }
                    expenseDraft.selectedPersonIds.forEach { pid ->
                        val p = peopleById[pid] ?: return@forEach
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("${p.emoji} ${p.name}", style = MaterialTheme.typography.bodyMedium, color = t.text, modifier = Modifier.weight(1f))
                            if (expenseDraft.equalSplit) {
                                Text(
                                    "Owes ${fmtMoney(equalSharePerFriendMinor)}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = Palette.income
                                )
                            } else {
                                OutlinedTextField(
                                    value = expenseDraft.customSplitInputs[pid].orEmpty(),
                                    onValueChange = { expenseDraft.customSplitInputs[pid] = it.filter { ch -> ch.isDigit() || ch == '.' } },
                                    placeholder = { Text("Owed (${spec.symbol.trim()})") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .width(128.dp)
                                        .onFocusChanged { if (it.isFocused) showCalcPad = false }
                                )
                            }
                        }
                    }

                    // Newly added inline people rows
                    expenseDraft.newPeopleRows.forEachIndexed { idx, (newName, customAmt) ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = newName,
                                onValueChange = { expenseDraft.newPeopleRows[idx] = it.take(28) to customAmt },
                                placeholder = { Text("New person") },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .onFocusChanged { if (it.isFocused) showCalcPad = false }
                            )
                            if (expenseDraft.equalSplit) {
                                Text(
                                    if (newName.isNotBlank()) fmtMoney(equalSharePerFriendMinor) else "—",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = Palette.income
                                )
                            } else {
                                OutlinedTextField(
                                    value = customAmt,
                                    onValueChange = { expenseDraft.newPeopleRows[idx] = newName to it.filter { ch -> ch.isDigit() || ch == '.' } },
                                    placeholder = { Text(spec.symbol.trim()) },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .width(110.dp)
                                        .onFocusChanged { if (it.isFocused) showCalcPad = false }
                                )
                            }
                            IconButton(onClick = { expenseDraft.newPeopleRows.removeAt(idx) }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Rounded.Close, "Remove", tint = t.textMuted, modifier = Modifier.size(16.dp))
                            }
                        }
                    }

                    if (splitFriendCount > 0 && evaluatedMinor > 0L) {
                        if (splitExceedsMain) {
                            Text(
                                "⚠ Total owed (${fmtMoney(splitTotalOwedMinor)}) cannot exceed main amount (${fmtMoney(evaluatedMinor)}).",
                                style = MaterialTheme.typography.labelSmall,
                                color = Palette.danger
                            )
                        } else {
                            val yourShare = (evaluatedMinor - splitTotalOwedMinor).coerceAtLeast(0L)
                            Text(
                                "Your share: ${fmtMoney(yourShare)} · Others owe: ${fmtMoney(splitTotalOwedMinor)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = t.textMuted
                            )
                        }
                    }
                }
            }

            // Shared Multi-Line Note Box (bound to active tab's own draft!)
            val activeShowNote = when (activeTopTab) {
                TopTab.EXPENSE -> expenseDraft.showNote
                TopTab.INCOME -> incomeDraft.showNote
                TopTab.TRANSFER -> transferDraft.showNote
                TopTab.INVEST -> investDraft.showNote
            }
            val activeNoteVal = when (activeTopTab) {
                TopTab.EXPENSE -> expenseDraft.note
                TopTab.INCOME -> incomeDraft.note
                TopTab.TRANSFER -> transferDraft.note
                TopTab.INVEST -> investDraft.note
            }
            AnimatedVisibility(visible = activeShowNote) {
                OutlinedTextField(
                    value = activeNoteVal,
                    onValueChange = { v ->
                        val c = v.take(300)
                        when (activeTopTab) {
                            TopTab.EXPENSE -> expenseDraft.note = c
                            TopTab.INCOME -> incomeDraft.note = c
                            TopTab.TRANSFER -> transferDraft.note = c
                            TopTab.INVEST -> investDraft.note = c
                        }
                    },
                    placeholder = { Text("Add extra details…") },
                    maxLines = 3,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .onFocusChanged { if (it.isFocused) showCalcPad = false }
                )
            }

            AnimatedVisibility(visible = rawSms.isNotBlank() && showRawSms) {
                val (smsSender, smsBody) = remember(rawSms) { IndianSmsEngine.splitStoredRawSms(rawSms) }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(t.cardAlt.copy(alpha = 0.65f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (smsSender.isNotBlank()) "Sender: $smsSender" else "Original Bank SMS",
                            style = MaterialTheme.typography.labelMedium,
                            color = t.textMuted
                        )
                        if (referenceId.isNotBlank()) {
                            Text(
                                text = "Ref: $referenceId",
                                style = MaterialTheme.typography.labelSmall,
                                color = t.textFaint
                            )
                        }
                    }
                    SelectionContainer {
                        Text(
                            text = smsBody,
                            style = MaterialTheme.typography.bodySmall,
                            color = t.text
                        )
                    }
                }
            }

            if (evaluatedMinor > 0L &&
                draftValidationError != null &&
                iouValidationError == null &&
                !itemsExceedMain &&
                !splitExceedsMain
            ) {
                Text(
                    "⚠ $draftValidationError",
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.danger,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }

            Spacer(Modifier.height(16.dp))

            // =========================================================================
            // LAYER 6: Save Button (Tap = Save & Close · Hold = Save & Log Another!)
            // =========================================================================
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (canSave) t.accentStrong else t.cardAlt)
                    .combinedClickable(
                        enabled = canSave,
                        onClick = { submitSave(keepOpen = false) },
                        onLongClick = {
                            if (!isPersistedExisting) submitSave(keepOpen = true) else submitSave(keepOpen = false)
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        if (isPersistedExisting) "Update" else "Save",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = if (canSave) (if (t.dark) Color(0xFF121214) else Color.White) else t.textMuted
                    )
                    if (canSave && !isPersistedExisting) {
                        Text(
                            "Hold to save & log another",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
                            color = (if (t.dark) Color(0xFF121214) else Color.White).copy(alpha = 0.78f)
                        )
                    }
                }
            }
        }
    }

    // Inline "+ New" Dialog
    quickCreateKind?.let { kind ->
        InlineQuickCreateDialog(
            kind = kind,
            onDismiss = { quickCreateKind = null },
            onCreated = { name, emoji, extraKind ->
                scope.launch {
                    when (kind) {
                        QuickCreateKind.CATEGORY -> {
                            val newCatId = onCreateCategory(Category(name = name, emoji = emoji.ifBlank { "🏷️" }, colorIndex = 3, isEssential = false))
                            if (activeTopTab == TopTab.INCOME && incomeDraft.isRefund) {
                                incomeDraft.refundCategoryId = newCatId
                                incomeDraft.userPickedRefundCategory = true
                            } else {
                                expenseDraft.categoryId = newCatId
                            }
                        }
                        QuickCreateKind.STREAM -> {
                            incomeDraft.isRefund = false
                            incomeDraft.streamId = onCreateStream(IncomeStream(name = name, emoji = emoji.ifBlank { "💼" }, colorIndex = 3))
                        }
                        QuickCreateKind.ACCOUNT -> {
                            val accKind = extraKind.ifBlank { AccountKind.BANK }
                            val newId = onCreateAccount(
                                Account(
                                    name = name,
                                    kind = accKind,
                                    emoji = emoji.ifBlank { if (accKind == AccountKind.CREDIT_CARD) "💳" else "🏦" },
                                    includeInLiquid = AccountKind.isLiquid(accKind),
                                )
                            )
                            when (activeTopTab) {
                                TopTab.EXPENSE -> expenseDraft.accountId = newId
                                TopTab.INCOME -> incomeDraft.accountId = newId
                                TopTab.TRANSFER -> transferDraft.fromAccountId = newId
                                TopTab.INVEST -> investDraft.accountId = newId
                            }
                        }
                        QuickCreateKind.FUND -> {
                            transferDraft.fundId = onCreateFund(VirtualFund(name = name, emoji = emoji.ifBlank { "🎯" }, fundType = FundType.GOAL))
                        }
                        QuickCreateKind.INVESTMENT -> {
                            val ac = extraKind.ifBlank { AssetClass.MUTUAL_FUND }
                            investDraft.investmentId = onCreateInvestment(
                                Investment(
                                    name = name,
                                    assetClass = ac,
                                    emoji = emoji.ifBlank { AssetClass.defaultEmoji(ac) },
                                )
                            )
                        }
                    }
                    activePicker = null
                    quickCreateKind = null
                }
            }
        )
    }

    if (showDatePicker) {
        val initMillis = LocalDate.ofEpochDay(epochDay)
            .atStartOfDay(ZoneId.of("UTC"))
            .toInstant()
            .toEpochMilli()
        val dpState = rememberDatePickerState(initialSelectedDateMillis = initMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        dpState.selectedDateMillis?.let { millis ->
                            epochDay = Instant.ofEpochMilli(millis).atZone(ZoneId.of("UTC")).toLocalDate().toEpochDay()
                        }
                        showDatePicker = false
                        activePicker = null
                    }
                ) { Text("Select") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("Cancel") }
            }
        ) {
            DatePicker(state = dpState)
        }
    }
}

private fun formatMinorPlain(minor: Long, spec: com.lokesh.tally.util.CurrencySpec): String {
    if (minor % spec.scaleFactor == 0L) return (minor / spec.scaleFactor).toString()
    return String.format(Locale.US, "%.${spec.minorDigits}f", minor.toDouble() / spec.scaleFactor.toDouble())
        .trimEnd('0').trimEnd('.')
}

@Composable
private fun CompactSelectorPill(
    text: String,
    expanded: Boolean,
    accent: Color,
    leadingIcon: ImageVector? = null,
    onClick: () -> Unit,
) {
    val t = tally
    Row(
        Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(50))
            .background(if (expanded) accent.copy(alpha = if (t.dark) 0.24f else 0.16f) else t.cardAlt)
            .border(1.5.dp, if (expanded) accent else Color.Transparent, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(start = 13.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, null, tint = if (expanded) accent else t.textMuted, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, color = t.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(3.dp))
        Icon(
            if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
            contentDescription = null,
            tint = if (expanded) accent else t.textMuted,
            modifier = Modifier.size(17.dp)
        )
    }
}

@Composable
private fun TidyOptionPill(
    text: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val t = tally
    Row(
        Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(50))
            .background(if (selected) accent.copy(alpha = if (t.dark) 0.24f else 0.16f) else t.card)
            .border(1.5.dp, if (selected) accent else t.divider, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) (if (t.dark) Color.White else t.text) else t.textMuted,
            maxLines = 1
        )
    }
}

@Composable
private fun UniformSecondaryPill(
    text: String,
    icon: ImageVector,
    active: Boolean,
    hasChevron: Boolean = false,
    onClick: () -> Unit,
) {
    val t = tally
    val fg = if (active) t.accentStrong else t.textMuted
    Row(
        Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) t.accentSoft else Color.Transparent)
            .border(1.dp, if (active) t.accentStrong.copy(alpha = 0.45f) else t.divider, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = fg, maxLines = 1)
        if (hasChevron) {
            Spacer(Modifier.width(2.dp))
            Icon(Icons.Rounded.KeyboardArrowDown, null, tint = fg, modifier = Modifier.size(14.dp))
        }
    }
}

@Composable
private fun AddNewPill(onClick: () -> Unit) {
    val t = tally
    Row(
        Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(50))
            .background(t.accentSoft)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.Add, null, tint = t.accentStrong, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(4.dp))
        Text("New", style = MaterialTheme.typography.labelLarge, color = t.accentStrong)
    }
}

@Composable
private fun PhotoSourceDropdown(
    expanded: Boolean,
    hasExisting: Boolean,
    onDismiss: () -> Unit,
    onPickGallery: () -> Unit,
    onTakeCamera: () -> Unit,
    onPreview: () -> Unit,
    onRemove: () -> Unit,
) {
    val t = tally
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, containerColor = t.card) {
        if (hasExisting) {
            DropdownMenuItem(text = { Text("👁 View attached image") }, onClick = onPreview)
        }
        DropdownMenuItem(text = { Text("🖼️ Choose from Gallery") }, onClick = onPickGallery)
        DropdownMenuItem(text = { Text("📸 Take Photo") }, onClick = onTakeCamera)
        if (hasExisting) {
            DropdownMenuItem(text = { Text("🗑️ Remove attachment", color = Palette.danger) }, onClick = onRemove)
        }
    }
}

@Composable
private fun InlineQuickCreateDialog(
    kind: QuickCreateKind,
    onDismiss: () -> Unit,
    onCreated: (name: String, emoji: String, extraKind: String) -> Unit,
) {
    val t = tally
    val (dialogTitle, defaultEmoji, placeholder) = when (kind) {
        QuickCreateKind.CATEGORY -> Triple("New Category", "🏷️", "e.g. Coffee, Books")
        QuickCreateKind.STREAM -> Triple("New Income Stream", "💼", "e.g. Bonus, Rental")
        QuickCreateKind.ACCOUNT -> Triple("New Account / Card", "🏦", "e.g. HDFC Bank")
        QuickCreateKind.FUND -> Triple("New Purpose Fund", "🎯", "e.g. Goa Trip")
        QuickCreateKind.INVESTMENT -> Triple("New Investment Asset", "📈", "e.g. Nifty 50 SIP, Gold")
    }
    var name by remember { mutableStateOf("") }
    var emoji by remember { mutableStateOf(defaultEmoji) }
    var subKind by remember {
        mutableStateOf(
            when (kind) {
                QuickCreateKind.ACCOUNT -> AccountKind.BANK
                QuickCreateKind.INVESTMENT -> AssetClass.MUTUAL_FUND
                else -> ""
            }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = { Text(dialogTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (kind == QuickCreateKind.ACCOUNT) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SelectChip("Bank", subKind == AccountKind.BANK, leading = "🏦") { subKind = AccountKind.BANK; emoji = "🏦" }
                        SelectChip("Card", subKind == AccountKind.CREDIT_CARD, leading = "💳") { subKind = AccountKind.CREDIT_CARD; emoji = "💳" }
                        SelectChip("UPI", subKind == AccountKind.UPI_WALLET, leading = "⚡") { subKind = AccountKind.UPI_WALLET; emoji = "⚡" }
                        SelectChip("Cash", subKind == AccountKind.CASH, leading = "💵") { subKind = AccountKind.CASH; emoji = "💵" }
                    }
                } else if (kind == QuickCreateKind.INVESTMENT) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AssetClass.all.take(4).forEach { ac ->
                            SelectChip(AssetClass.label(ac), subKind == ac) {
                                subKind = ac
                                emoji = AssetClass.defaultEmoji(ac)
                            }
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
                        onValueChange = { name = it.take(32) },
                        label = { Text("Name") },
                        placeholder = { Text(placeholder) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank(),
                onClick = { onCreated(name.trim(), emoji.trim(), subKind) },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Add", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
