package com.lokesh.tally

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.TallyViewModel
import com.lokesh.tally.ui.components.*
import com.lokesh.tally.ui.screens.*
import com.lokesh.tally.ui.theme.TallyTheme
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.MoneyFormat
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class MainActivity : ComponentActivity() {
    private val vm: TallyViewModel by viewModels()
    private val pendingIntent = mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        pendingIntent.value = intent
        setContent {
            val settings by vm.settings.collectAsStateWithLifecycle()
            val s = settings ?: return@setContent
            TallyTheme(s) {
                val t = tally
                LaunchedEffect(t.dark) {
                    enableEdgeToEdge(
                        statusBarStyle = if (t.dark) {
                            SystemBarStyle.dark(Color.Transparent.toArgb())
                        } else {
                            SystemBarStyle.light(Color.Transparent.toArgb(), Color.Transparent.toArgb())
                        },
                        navigationBarStyle = if (t.dark) {
                            SystemBarStyle.dark(Color.Transparent.toArgb())
                        } else {
                            SystemBarStyle.light(Color.Transparent.toArgb(), Color.Transparent.toArgb())
                        }
                    )
                }
                TallyRootApp(vm, s, pendingIntent)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingIntent.value = intent
    }

    companion object {
        const val EXTRA_ACTION = "tally_action"
        const val ACTION_NEW_EXPENSE = "new_expense"
        const val ACTION_NEW_INCOME = "new_income"
        const val ACTION_VAULTS = "vaults"
    }
}

private enum class TallyOverlay { None, Search, Settings }

@Composable
private fun TallyRootApp(
    vm: TallyViewModel,
    s: AppSettings,
    pendingIntent: MutableState<Intent?>,
) {
    val t = tally
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val lifecycleOwner = LocalLifecycleOwner.current
    var unlockedThisSession by rememberSaveable { mutableStateOf(s.appLockMode == AppLockMode.NONE) }
    var backgroundedAtMillis by rememberSaveable { mutableLongStateOf(0L) }

    LaunchedEffect(s.appLockMode) {
        if (s.appLockMode == AppLockMode.NONE) {
            unlockedThisSession = true
        }
    }

    DisposableEffect(lifecycleOwner, s.appLockMode) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    val changingConfig = (context as? Activity)?.isChangingConfigurations == true
                    if (!changingConfig && s.appLockMode != AppLockMode.NONE && unlockedThisSession) {
                        backgroundedAtMillis = System.currentTimeMillis()
                    }
                }
                Lifecycle.Event.ON_START -> {
                    if (s.appLockMode != AppLockMode.NONE && backgroundedAtMillis > 0L) {
                        val elapsed = System.currentTimeMillis() - backgroundedAtMillis
                        backgroundedAtMillis = 0L
                        if (elapsed >= 60_000L) {
                            unlockedThisSession = false
                        }
                    } else {
                        backgroundedAtMillis = 0L
                    }
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 1. App Lock Gate
    if (s.appLockMode != AppLockMode.NONE && !unlockedThisSession) {
        AppLockScreen(
            mode = s.appLockMode,
            expectedPinHash = s.pinHash,
            onUnlocked = {
                backgroundedAtMillis = 0L
                unlockedThisSession = true
            }
        )
        return
    }

    // 2. First-Launch Onboarding Gate
    if (!s.onboardingCompleted) {
        OnboardingScreen(
            initialUserName = s.userName,
            onExploreSample = { name, enableSms ->
                scope.launch {
                    vm.repo.seedRealisticSampleData(name)
                    if (enableSms) {
                        vm.repo.settings.enableSmsTrackingFromNow(System.currentTimeMillis())
                    }
                }
            },
            onSkipForNow = { name, spec, enableSms ->
                scope.launch {
                    vm.repo.completeQuickSetup(
                        userName = name,
                        currencySpec = spec,
                        primaryBankName = "Primary Bank",
                        primaryBankBalanceMinor = 0L,
                        primaryBankLast4 = "",
                        createPrimaryBank = !enableSms,
                        addCreditCard = false,
                        cardName = "",
                        cardLimitMinor = 0L,
                        cardBillingDay = 18,
                        cardDueDay = 7,
                        cardLast4 = "",
                        emergencyInitialMinor = 0L,
                        monthlySpendCapMinor = 30_000_00L,
                        useMonthlyCap = false,
                    )
                    if (enableSms) {
                        vm.repo.settings.enableSmsTrackingFromNow(System.currentTimeMillis())
                    }
                }
            },
            onCompleteSetup = { name, spec, bankName, bankBal, bankLast4, hasManualBank, cap, useCap, enableSms ->
                scope.launch {
                    vm.repo.completeQuickSetup(
                        userName = name,
                        currencySpec = spec,
                        primaryBankName = bankName,
                        primaryBankBalanceMinor = bankBal,
                        primaryBankLast4 = bankLast4,
                        createPrimaryBank = hasManualBank || !enableSms,
                        addCreditCard = false,
                        cardName = "",
                        cardLimitMinor = 0L,
                        cardBillingDay = 18,
                        cardDueDay = 7,
                        cardLast4 = "",
                        emergencyInitialMinor = 0L,
                        monthlySpendCapMinor = cap,
                        useMonthlyCap = useCap,
                    )
                    if (enableSms) {
                        vm.repo.settings.enableSmsTrackingFromNow(System.currentTimeMillis())
                    }
                }
            }
        )
        return
    }

    val accounts by vm.accounts.collectAsStateWithLifecycle()
    val funds by vm.virtualFunds.collectAsStateWithLifecycle()
    val investments by vm.investments.collectAsStateWithLifecycle()
    val streams by vm.incomeStreams.collectAsStateWithLifecycle()
    val categories by vm.categories.collectAsStateWithLifecycle()
    val people by vm.people.collectAsStateWithLifecycle()
    val emiLoans by vm.emiLoans.collectAsStateWithLifecycle()
    val entries by vm.entriesWithItems.collectAsStateWithLifecycle()
    val rules by vm.recurringRules.collectAsStateWithLifecycle()
    val metrics by vm.metrics.collectAsStateWithLifecycle()
    val pendingSplit by vm.pendingSplitPrompt.collectAsStateWithLifecycle()
    val pendingSmsItems by vm.pendingSmsItems.collectAsStateWithLifecycle()
    val statementImport by vm.statementImportState.collectAsStateWithLifecycle()
    val savedStatementDrafts by vm.savedStatementDrafts.collectAsStateWithLifecycle()
    val timelines by vm.timelines.collectAsStateWithLifecycle()
    val timelineSummaries by vm.timelineSummaries.collectAsStateWithLifecycle()
    val activeTimelineSummary by vm.activeTimelineSummary.collectAsStateWithLifecycle()

    var tab by rememberSaveable { mutableIntStateOf(0) } // 0=Pulse, 1=Ledger, 2=Vaults, 3=Insights
    var overlay by remember { mutableStateOf(TallyOverlay.None) }

    var showQuickLog by remember { mutableStateOf(false) }
    var editingEntry by remember { mutableStateOf<EntryWithItems?>(null) }
    var pendingSmsBeingEdited by remember { mutableStateOf<PendingSmsItem?>(null) }
    var prefillType by remember { mutableStateOf<String?>(null) }

    var showSpendCapEditor by remember { mutableStateOf(false) }
    var showPulseCardEditor by remember { mutableStateOf(false) }
    var showSmsReviewSheet by remember { mutableStateOf(false) }
    var showTripsManager by remember { mutableStateOf(false) }
    var activeTripDetailId by remember { mutableStateOf<Long?>(null) }
    var editingTrip by remember { mutableStateOf<TimelineEvent?>(null) }
    var showTripEditor by remember { mutableStateOf(false) }
    var confirmEndTrip by remember { mutableStateOf<TimelineEvent?>(null) }
    var showResetSampleConfirm by remember { mutableStateOf(false) }
    var previewReceiptPath by remember { mutableStateOf<String?>(null) }

    val snackbar = remember { SnackbarHostState() }
    var snackbarJob by remember { mutableStateOf<Job?>(null) }

    fun showUndoSnackbar(message: String, undoLabel: String = "Undo", onUndo: (() -> Unit)? = null) {
        snackbarJob?.cancel()
        snackbar.currentSnackbarData?.dismiss()
        val timeoutMs = if (onUndo != null) 6500L else 2400L
        snackbarJob = scope.launch {
            // Wait 2 frames so any AlertDialog / ModalBottomSheet opened in the same click mounts its window first,
            // guaranteeing our non-focusable snackbar window stacks on top of it.
            repeat(2) { withFrameNanos { } }
            val result = withTimeoutOrNull(timeoutMs) {
                snackbar.showSnackbar(
                    message = message,
                    actionLabel = if (onUndo != null) undoLabel else null,
                    duration = SnackbarDuration.Indefinite
                )
            }
            if (result == null) {
                snackbar.currentSnackbarData?.dismiss()
            } else if (result == SnackbarResult.ActionPerformed && onUndo != null) {
                onUndo()
            }
        }
    }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val pdfStatementLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val resolvedName = runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                }
            }.getOrNull().orEmpty().ifBlank { "Statement.pdf" }
            vm.startPdfStatementImport(uri, resolvedName) { err ->
                showUndoSnackbar(err)
            }
        }
    }
    fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
    val hasActiveReminders = remember(rules, accounts) {
        rules.any { it.active && !it.isSample } ||
            accounts.any { !it.archived && !it.isSample && it.kind == AccountKind.CREDIT_CARD && it.reminderEnabled && it.dueDayOfMonth != null }
    }
    LaunchedEffect(hasActiveReminders) {
        if (hasActiveReminders) ensureNotificationPermission()
    }

    LaunchedEffect(s.smsTrackingEnabled, s.smsEnabledAnchorMillis) {
        if (s.smsTrackingEnabled && s.smsEnabledAnchorMillis > 0L) {
            vm.syncFutureSmsFromSystemInbox()
        }
    }

    DisposableEffect(lifecycleOwner, s.smsTrackingEnabled) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                vm.refreshAutoEndedTimelines()
                if (s.smsTrackingEnabled) {
                    vm.syncFutureSmsFromSystemInbox()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Handle Launcher Shortcuts
    val curIntent = pendingIntent.value
    LaunchedEffect(curIntent) {
        val i = curIntent ?: return@LaunchedEffect
        when (i.getStringExtra(MainActivity.EXTRA_ACTION)) {
            MainActivity.ACTION_NEW_EXPENSE -> {
                prefillType = EntryType.EXPENSE
                showQuickLog = true
            }
            MainActivity.ACTION_NEW_INCOME -> {
                prefillType = EntryType.INCOME
                showQuickLog = true
            }
            MainActivity.ACTION_VAULTS -> {
                tab = 2
                overlay = TallyOverlay.None
            }
        }
        pendingIntent.value = null
    }

    fun deleteEntryWithUndo(item: EntryWithItems) {
        vm.deleteEntry(item.entry) { deletedLinkedAllocations ->
            val msg = if (deletedLinkedAllocations.isNotEmpty()) {
                "Entry & linked fund split deleted"
            } else "Entry deleted"
            showUndoSnackbar(msg) { vm.restoreEntry(item, deletedLinkedAllocations) }
        }
    }

    AmbientBackground {
        AnimatedContent(
            targetState = tab,
            transitionSpec = {
                (fadeIn(tween(180)) + scaleIn(initialScale = 0.98f, animationSpec = tween(180))) togetherWith fadeOut(tween(100))
            },
            label = "main_tabs"
        ) { currentTab ->
            when (currentTab) {
                0 -> PulseScreen(
                    sessionUi = vm.sessionUi,
                    settings = s,
                    userName = s.userName,
                    hasSampleData = s.hasSampleData,
                    privacyBlur = s.privacyBlur,
                    metrics = metrics,
                    entries = entries,
                    accounts = accounts,
                    categories = categories,
                    streams = streams,
                    funds = funds,
                    investments = investments,
                    people = people,
                    timelines = timelines,
                    activeTimelineSummary = activeTimelineSummary,
                    pendingSmsCount = pendingSmsItems.size,
                    onOpenSmsReview = { showSmsReviewSheet = true },
                    onOpenActiveTimeline = { activeTripDetailId = it.timeline.id },
                    onRequestEndTimeline = { confirmEndTrip = it },
                    onClearSampleData = {
                        showResetSampleConfirm = true
                    },
                    onTogglePrivacyBlur = {
                        if (s.haptics) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        vm.togglePrivacyBlur()
                    },
                    onOpenSearch = { overlay = TallyOverlay.Search },
                    onOpenSettings = { overlay = TallyOverlay.Settings },
                    onEditSpendCap = { showSpendCapEditor = true },
                    onCustomizeHeroCard = { showPulseCardEditor = true },
                    onPayUpcoming = { up ->
                        if (s.haptics) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        when {
                            up.isCreditCardBill && up.cardId != null -> {
                                val card = accounts.firstOrNull { it.id == up.cardId }
                                val liq = accounts.firstOrNull { AccountKind.isLiquid(it.kind) }
                                if (card != null && liq != null) {
                                    vm.payCardBill(liq.id, card, up.amountMinor)
                                    showUndoSnackbar("Paid ${card.name} bill from ${liq.name}")
                                } else {
                                    tab = 2
                                }
                            }
                            up.ruleId != null -> {
                                vm.executeRecurringRule(up.ruleId)
                                showUndoSnackbar("Logged ${up.title}")
                            }
                            up.emiLoanId != null -> {
                                val loan = emiLoans.firstOrNull { it.id == up.emiLoanId }
                                val fallback = loan?.linkedCardAccountId ?: accounts.firstOrNull()?.id
                                if (loan != null && fallback != null) {
                                    vm.logEmiInstallment(loan, fallback)
                                    showUndoSnackbar("Logged ${loan.title} installment")
                                }
                            }
                        }
                    },
                    onOpenEntry = { editingEntry = it },
                    onDeleteEntry = ::deleteEntryWithUndo,
                    onPreviewReceipt = { previewReceiptPath = it },
                )

                1 -> LedgerScreen(
                    sessionUi = vm.sessionUi,
                    entries = entries,
                    accounts = accounts,
                    categories = categories,
                    streams = streams,
                    funds = funds,
                    investments = investments,
                    people = people,
                    timelines = timelines,
                    onOpenTimelineDetail = { activeTripDetailId = it },
                    onOpenTimelinesManager = { showTripsManager = true },
                    onOpenEntry = { editingEntry = it },
                    onDeleteEntry = ::deleteEntryWithUndo,
                    onPreviewReceipt = { previewReceiptPath = it },
                )

                2 -> VaultsScreen(
                    sessionUi = vm.sessionUi,
                    metrics = metrics,
                    accounts = accounts,
                    funds = funds,
                    investments = investments,
                    people = people,
                    emiLoans = emiLoans,
                    smsTrackingEnabled = s.smsTrackingEnabled,
                    onSaveAccount = { acc ->
                        if (acc.kind == AccountKind.CREDIT_CARD && acc.reminderEnabled && acc.dueDayOfMonth != null) {
                            ensureNotificationPermission()
                        }
                        vm.saveAccount(acc)
                    },
                    onArchiveAccount = { acc ->
                        vm.removeAccount(acc) { res ->
                            val msg = if (res.keptHistory) "Removed ${acc.name} · past transactions kept" else "Removed ${acc.name}"
                            showUndoSnackbar(msg) { vm.restoreAccount(acc, res.keptHistory) }
                        }
                    },
                    onPayCardBill = { fromId, card, amt ->
                        vm.payCardBill(fromId, card, amt)
                        showUndoSnackbar("Paid ${card.name} bill")
                    },
                    onSaveFund = { vm.saveVirtualFund(it) },
                    onArchiveFund = { fund ->
                        vm.removeVirtualFund(fund) { res ->
                            val msg = if (res.keptHistory) "Removed ${fund.name} · past transactions kept" else "Removed ${fund.name}"
                            showUndoSnackbar(msg) { vm.restoreVirtualFund(fund, res.keptHistory) }
                        }
                    },
                    onMoveFundAmount = { fund, amt, isAlloc ->
                        vm.saveEntryWithOptionalSplitPrompt(
                            entry = LedgerEntry(
                                type = if (isAlloc) EntryType.FUND_ALLOCATION else EntryType.FUND_RELEASE,
                                amountMinor = amt,
                                title = if (isAlloc) "Allocated to ${fund.name}" else "Released from ${fund.name}",
                                epochDay = com.lokesh.tally.util.Dates.todayEpochDay(),
                                timeMinutes = com.lokesh.tally.util.Dates.nowMinutes(),
                                virtualFundId = fund.id,
                            ),
                            items = emptyList()
                        )
                    },
                    onSaveInvestment = { vm.saveInvestment(it) },
                    onArchiveInvestment = { inv ->
                        vm.removeInvestment(inv) { res ->
                            val msg = if (res.keptHistory) "Removed ${inv.name} · past transactions kept" else "Removed ${inv.name}"
                            showUndoSnackbar(msg) { vm.restoreInvestment(inv, res.keptHistory) }
                        }
                    },
                    onSavePerson = { vm.savePerson(it) },
                    onArchivePerson = { person ->
                        vm.removePerson(person) { res ->
                            val msg = if (res.keptHistory) "Removed ${person.name} · past transactions kept" else "Removed ${person.name}"
                            showUndoSnackbar(msg) { vm.restorePerson(person, res.keptHistory) }
                        }
                    },
                    onSettlePerson = { person, accId, amt, theyPayYou ->
                        vm.settlePerson(person, accId, amt, theyPayYou)
                        showUndoSnackbar("Settled with ${person.name}")
                    },
                    onSaveEmiLoan = { vm.saveEmiLoan(it) },
                    onDeleteEmiLoan = { loan ->
                        vm.removeEmiLoan(loan) { res ->
                            val msg = if (res.keptHistory) "Removed ${loan.title} · past transactions kept" else "Removed ${loan.title}"
                            showUndoSnackbar(msg) { vm.restoreEmiLoan(loan, res.deletedLinkedEmiEntryIds) }
                        }
                    },
                    onLogEmiInstallment = { loan, accId ->
                        vm.logEmiInstallment(loan, accId)
                        showUndoSnackbar("Logged ${loan.title} EMI")
                    },
                )

                else -> InsightsScreen(
                    sessionUi = vm.sessionUi,
                    metrics = metrics,
                    entries = entries,
                    accounts = accounts,
                    categories = categories,
                    streams = streams,
                    funds = funds,
                    onSaveStream = {
                        vm.saveIncomeStream(it)
                        showUndoSnackbar("Saved ${it.name}")
                    },
                    onArchiveStream = {
                        vm.archiveIncomeStream(it)
                        showUndoSnackbar("Archived ${it.name}")
                    }
                )
            }
        }

        // Floating Frosted-Glass Bottom Navigation Pill + Gradient "+" FAB (Exact Tidy Sibling!)
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .height(66.dp)
                    .glass(RoundedCornerShape(33.dp), t.glass, t.glassBorder, t.dark)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                TallyNavItem(Icons.Rounded.Spa, "Pulse", tab == 0) {
                    if (tab == 0) vm.sessionUi.pulseScrollTopTrigger++ else tab = 0
                }
                TallyNavItem(Icons.AutoMirrored.Rounded.ReceiptLong, "Ledger", tab == 1) {
                    if (tab == 1) {
                        if (s.haptics) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        vm.sessionUi.jumpLedgerToToday()
                    } else {
                        tab = 1
                    }
                }
                TallyNavItem(Icons.Rounded.AccountBalanceWallet, "Vaults", tab == 2) {
                    if (tab == 2) vm.sessionUi.vaultsScrollTopTrigger++ else tab = 2
                }
                TallyNavItem(Icons.Rounded.Insights, "Insights", tab == 3) {
                    if (tab == 3) vm.sessionUi.insightsScrollTopTrigger++ else tab = 3
                }
            }
            Spacer(Modifier.width(12.dp))
            Box(
                Modifier
                    .size(66.dp)
                    .shadow(20.dp, CircleShape, ambientColor = t.accentStrong, spotColor = t.accentStrong)
                    .clip(CircleShape)
                    .background(Brush.linearGradient(listOf(t.accentStrong, t.accent.partner)))
                    .clickable {
                        if (s.haptics) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        prefillType = null
                        editingEntry = null
                        showQuickLog = true
                    },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Add, "Quick Log", tint = Color.White, modifier = Modifier.size(30.dp))
            }
        }

        // Fullscreen Search & Settings Overlays
        BackHandler(enabled = overlay != TallyOverlay.None) {
            overlay = TallyOverlay.None
        }
        AnimatedVisibility(
            visible = overlay != TallyOverlay.None,
            enter = slideInVertically(spring(dampingRatio = 0.9f, stiffness = 500f)) { it / 6 } + fadeIn(),
            exit = slideOutVertically(tween(180)) { it / 6 } + fadeOut(tween(180)),
        ) {
            val activeOverlay = remember { mutableStateOf(overlay) }.also { if (overlay != TallyOverlay.None) it.value = overlay }.value
            AmbientBackground {
                when (activeOverlay) {
                    TallyOverlay.Search -> LedgerScreen(
                        entries = entries,
                        accounts = accounts,
                        categories = categories,
                        streams = streams,
                        funds = funds,
                        investments = investments,
                        people = people,
                        timelines = timelines,
                        autoFocusSearch = true,
                        onCloseOverlayIfSearch = { overlay = TallyOverlay.None },
                        onOpenTimelineDetail = { activeTripDetailId = it },
                        onOpenTimelinesManager = { showTripsManager = true },
                        onOpenEntry = { editingEntry = it },
                        onDeleteEntry = ::deleteEntryWithUndo,
                        onPreviewReceipt = { previewReceiptPath = it },
                    )
                    TallyOverlay.Settings -> SettingsScreen(
                        vm = vm,
                        settings = s,
                        accounts = accounts,
                        categories = categories,
                        streams = streams,
                        funds = funds,
                        investments = investments,
                        rules = rules,
                        timelines = timelines,
                        activeTimelineSummary = activeTimelineSummary,
                        onOpenTripsManager = { showTripsManager = true },
                        onImportPdfStatement = { pdfStatementLauncher.launch(arrayOf("application/pdf")) },
                        savedStatementDrafts = savedStatementDrafts,
                        onResumeStatementDraft = { draftId ->
                            vm.resumeStatementDraft(draftId) { err ->
                                showUndoSnackbar(err)
                            }
                        },
                        onDeleteStatementDraft = { draftId ->
                            vm.deleteStatementDraft(draftId) { undo ->
                                if (undo != null) {
                                    showUndoSnackbar("Draft deleted") {
                                        vm.restoreDeletedStatementDraft(undo)
                                    }
                                } else {
                                    showUndoSnackbar("Draft deleted")
                                }
                            }
                        },
                        onEnsureNotificationPermission = ::ensureNotificationPermission,
                        onResetAllData = {
                            tab = 0
                            overlay = TallyOverlay.None
                            vm.resetToFreshSetup()
                        },
                        onShowMessage = { msg -> showUndoSnackbar(msg) },
                        onClose = { overlay = TallyOverlay.None }
                    )
                    else -> {}
                }
            }
        }

        // Full-Screen SMS Review & Confirm Overlay Page (sits above Tabs & Settings/Search; snackbar Dialog floats above it)
        AnimatedVisibility(
            visible = showSmsReviewSheet,
            enter = slideInVertically(spring(dampingRatio = 0.9f, stiffness = 500f)) { it / 6 } + fadeIn(),
            exit = slideOutVertically(tween(180)) { it / 6 } + fadeOut(tween(180)),
        ) {
            SmsReviewSheet(
                pendingItems = pendingSmsItems,
                accounts = accounts,
                categories = categories,
                streams = streams,
                investments = investments,
                emiLoans = emiLoans,
                people = people,
                timelines = timelines,
                activeTimeline = activeTimelineSummary?.timeline,
                existingEntries = entries,
                onUpdateDraft = { vm.updatePendingSmsDraft(it) },
                onLinkLast4ToAccount = { accId, l4, asTarget ->
                    vm.linkLast4ToAccountAndMatchPending(accId, l4, asTarget)
                },
                onCreateAccountFromSms = { pendingId, asTarget, name, kind, last4, openingOrLimitMinor ->
                    vm.createAccountFromSmsReviewAndLink(
                        pendingItemId = pendingId,
                        asTarget = asTarget,
                        name = name,
                        kind = kind,
                        last4Digits = last4,
                        openingOrLimitMinor = openingOrLimitMinor,
                        currencyCode = s.currencyCode,
                    ) { createdName ->
                        showUndoSnackbar("Created & linked $createdName")
                    }
                },
                onCreateInvestmentFromSms = { pendingId, name, assetClass, emoji, existingPrincipalMinor ->
                    vm.createInvestmentFromSmsReviewAndLink(
                        pendingItemId = pendingId,
                        name = name,
                        assetClass = assetClass,
                        emoji = emoji,
                        existingPrincipalMinor = existingPrincipalMinor,
                        currencyCode = s.currencyCode,
                    ) { createdName ->
                        showUndoSnackbar("Created & linked $createdName")
                    }
                },
                onCreatePersonFromSms = { pendingId, name ->
                    vm.createPersonFromSmsReviewAndLink(pendingId, name) { created ->
                        showUndoSnackbar("Added & linked $created")
                    }
                },
                onConfirmItem = { item ->
                    if (pendingSmsItems.size <= 1) {
                        showSmsReviewSheet = false
                    }
                    vm.confirmPendingSmsItem(item) { savedId ->
                        if (savedId != null) {
                            showUndoSnackbar("Confirmed ${item.suggestedTitle}") {
                                vm.undoConfirmedSmsEntry(savedId, item.id)
                            }
                        }
                    }
                },
                onConfirmAllReady = { readyList ->
                    if (readyList.size >= pendingSmsItems.size) {
                        showSmsReviewSheet = false
                    }
                    vm.confirmBatchPendingSmsItems(readyList) { result ->
                        if (result != null && result.confirmedPendingIds.isNotEmpty()) {
                            val n = result.confirmedPendingIds.size
                            showUndoSnackbar("Confirmed $n SMS ${if (n == 1) "entry" else "entries"}") {
                                vm.undoImportBatch(result.batchId, restorePendingSmsIds = result.confirmedPendingIds)
                            }
                        }
                    }
                },
                onEditInQuickLog = { item ->
                    showSmsReviewSheet = false
                    pendingSmsBeingEdited = item
                    val needsFx = item.requiresManualCurrencyConversion(s.currencyCode)
                    val prefillAmount = if (needsFx) 0L else item.amountMinor
                    val isIncomeRefund = item.detectedType == EntryType.INCOME &&
                        (item.isCreditCardHint || item.suggestedStreamId == null)
                    editingEntry = EntryWithItems(
                        entry = LedgerEntry(
                            id = 0L,
                            type = item.detectedType,
                            amountMinor = prefillAmount,
                            currencyCode = s.currencyCode,
                            baseAmountMinor = prefillAmount,
                            title = item.suggestedTitle,
                            merchantOrPerson = if (item.detectedType == EntryType.EXPENSE) {
                                com.lokesh.tally.util.TitleTagParser.extract(item.suggestedTitle).place
                            } else "",
                            referenceId = item.referenceId,
                            rawSms = com.lokesh.tally.util.IndianSmsEngine.formatStoredRawSms(item.sender, item.rawBody),
                            epochDay = item.epochDay,
                            accountId = item.matchedAccountId,
                            targetAccountId = item.matchedTargetAccountId,
                            categoryId = if (item.detectedType == EntryType.EXPENSE || isIncomeRefund) item.suggestedCategoryId else null,
                            incomeStreamId = if (item.detectedType == EntryType.INCOME && !isIncomeRefund) item.suggestedStreamId else null,
                            investmentId = item.suggestedInvestmentId,
                            personId = item.suggestedPersonId,
                            emiLoanId = item.suggestedEmiLoanId,
                            timelineId = item.suggestedTimelineId,
                        )
                    )
                },
                onDismissItem = { item ->
                    if (pendingSmsItems.size <= 1) {
                        showSmsReviewSheet = false
                    }
                    vm.dismissPendingSmsItem(item.id)
                    showUndoSnackbar("Ignored ${item.suggestedTitle.ifBlank { "SMS" }}") {
                        vm.restoreDismissedPendingSmsItem(item.id)
                    }
                },
                onMuteSender = { sender ->
                    vm.muteSmsSenderAndDismissPending(sender)
                    showUndoSnackbar("Muted sender ${com.lokesh.tally.util.IndianSmsEngine.extractSenderCore(sender)}")
                },
                onShowHint = { hint -> showUndoSnackbar(hint) },
                onDismissSheet = { showSmsReviewSheet = false },
            )
        }

        // Full-Screen PDF Statement Review Overlay Page (highest priority overlay; snackbar Dialog floats above it)
        val lastPreparedStmt = remember { mutableStateOf(statementImport.prepared) }.also {
            if (statementImport.prepared != null) it.value = statementImport.prepared
        }.value
        AnimatedVisibility(
            visible = statementImport.prepared != null,
            enter = slideInVertically(spring(dampingRatio = 0.9f, stiffness = 500f)) { it / 6 } + fadeIn(),
            exit = slideOutVertically(tween(180)) { it / 6 } + fadeOut(tween(180)),
        ) {
            if (lastPreparedStmt != null) {
                StatementReviewSheet(
                    fileName = statementImport.fileName,
                    prepared = lastPreparedStmt,
                    isLoading = statementImport.isLoading,
                    accounts = accounts,
                    categories = categories,
                    streams = streams,
                    investments = investments,
                    emiLoans = emiLoans,
                    people = people,
                    timelines = timelines,
                    existingEntries = entries,
                    accountBalanceAdjustedDays = s.accountBalanceAdjustedDays,
                    initialKeepCurrentBalance = statementImport.restoredKeepCurrentBalance,
                    activeDraftId = statementImport.activeDraftId,
                    hasSessionChanges = statementImport.hasSessionChanges,
                    createdAccountIdsInSession = statementImport.createdAccountIdsInSession,
                    onMarkSessionEdited = { vm.markStatementSessionEdited() },
                    onChangeScope = { overrideAccId, fromDay, toDay ->
                        vm.reprepareStatement(overrideAccId, fromDay, toDay)
                    },
                    onCreateAccount = { stmt, name, openingOrLimit ->
                        vm.createAccountForStatement(stmt, name, openingOrLimit) { createdName ->
                            showUndoSnackbar("Created & linked $createdName")
                        }
                    },
                    onCreateInlineAccount = { name, kind, last4, balOrLimit, onCreated ->
                        vm.createInlineAccountForStatement(name, kind, last4, balOrLimit, onCreated)
                    },
                    onCreateCategory = { name, emoji, onCreated ->
                        vm.createCategoryForStatement(name, emoji, onCreated)
                    },
                    onCreateInvestment = { name, assetClass, emoji, principal, onCreated ->
                        vm.createInvestmentForStatement(name, assetClass, emoji, principal, onCreated)
                    },
                    onCreatePerson = { name, onCreated ->
                        vm.createPersonForStatement(name, onCreated)
                    },
                    onSaveDraft = { editedRows, keepCurrent, overwriteDraftId, onResult ->
                        vm.saveStatementDraft(editedRows, keepCurrent, overwriteDraftId, onResult)
                    },
                    onCommit = { statementAccountId, selectedRows, statementLabel, keepCurrentBalances ->
                        vm.commitPreparedStatement(
                            statementAccountId = statementAccountId,
                            selectedRows = selectedRows,
                            statementLabel = statementLabel,
                            keepCurrentBalances = keepCurrentBalances,
                        ) { result, _ ->
                            if (result != null) {
                                val n = selectedRows.size
                                val suffix = if (keepCurrentBalances) " · balance unchanged" else ""
                                showUndoSnackbar("Imported $n statement ${if (n == 1) "entry" else "entries"}$suffix") {
                                    vm.undoImportBatch(
                                        batchId = result.batchId,
                                        restorePendingSmsIds = result.confirmedPendingIds,
                                        revertOpeningAdjustments = result.openingBalanceAdjustments,
                                    )
                                }
                            } else {
                                showUndoSnackbar("Nothing imported")
                            }
                        }
                    },
                    onShowHint = { hint -> showUndoSnackbar(hint) },
                    onDismiss = { discarded -> vm.dismissStatementImport(discarded) },
                )
            }
        }

    }

    // INVARIANT (DO NOT REPLACE WITH SCAFFOLD SNACKBARHOST):
    // Rendered inside a non-focusable, non-touch-modal Dialog window so it ALWAYS floats above
    // Settings, Search, AlertDialogs (e.g. SQLite WAL Ledger), and ModalBottomSheets (e.g. SMS/Statement Review).
    val hasModalOrOverlay = overlay != TallyOverlay.None ||
        showQuickLog || editingEntry != null || showSmsReviewSheet ||
        statementImport.showPasswordDialog || statementImport.prepared != null || statementImport.isLoading ||
        showTripsManager || activeTripDetailId != null || showTripEditor ||
        confirmEndTrip != null || pendingSplit != null ||
        showSpendCapEditor || showPulseCardEditor || showResetSampleConfirm ||
        previewReceiptPath != null
    val activeSnackbarData = snackbar.currentSnackbarData
    if (activeSnackbarData != null) {
        key(activeSnackbarData) {
            Dialog(
                onDismissRequest = { activeSnackbarData.dismiss() },
                properties = DialogProperties(
                    usePlatformDefaultWidth = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                )
            ) {
                val parentView = LocalView.current.parent
                val dialogWindow = (parentView as? DialogWindowProvider)?.window
                val density = LocalDensity.current
                val bottomOffsetPx = with(density) { (if (hasModalOrOverlay) 20.dp else 96.dp).roundToPx() }
                SideEffect {
                    (parentView as? View)?.elevation = 0f
                    dialogWindow?.let { w ->
                        w.setDimAmount(0f)
                        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                        w.addFlags(
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        )
                        w.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
                        w.setWindowAnimations(0)
                        // Lift the Dialog window itself above the bottom navigation bar + "+" FAB so its hit-box
                        // NEVER intercepts taps on bottom navigation items while a snackbar is visible.
                        val lp = w.attributes
                        lp.gravity = Gravity.BOTTOM
                        lp.y = bottomOffsetPx
                        lp.width = WindowManager.LayoutParams.MATCH_PARENT
                        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
                        w.attributes = lp
                    }
                }
                val offsetX = remember(activeSnackbarData) { Animatable(0f) }
                val drag = rememberDraggableState { delta ->
                    scope.launch { offsetX.snapTo(offsetX.value + delta) }
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .wrapContentHeight()
                        .padding(horizontal = 16.dp)
                        .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                        .graphicsLayer { alpha = (1f - abs(offsetX.value) / 420f).coerceIn(0f, 1f) }
                        .draggable(
                            state = drag,
                            orientation = Orientation.Horizontal,
                            onDragStopped = { velocity ->
                                if (abs(offsetX.value) > 110f || abs(velocity) > 900f) {
                                    activeSnackbarData.dismiss()
                                } else {
                                    offsetX.animateTo(0f, spring(stiffness = 500f))
                                }
                            }
                        )
                ) {
                    Snackbar(
                        activeSnackbarData,
                        shape = RoundedCornerShape(18.dp),
                        containerColor = if (t.dark) Color(0xFF2E2E36) else Color(0xFF1E1E24),
                        contentColor = Color.White,
                        actionColor = t.accent.pastel
                    )
                }
            }
        }
    }

    // Quick-Log / Edit Bottom Sheet
    if (showQuickLog || editingEntry != null) {
        fun clearSheet() {
            showQuickLog = false
            editingEntry = null
            pendingSmsBeingEdited = null
            prefillType = null
        }
        QuickLogSheet(
            initialEntry = editingEntry,
            prefillType = prefillType,
            metrics = metrics,
            accounts = accounts,
            categories = categories,
            streams = streams,
            funds = funds,
            investments = investments,
            people = people,
            emiLoans = emiLoans,
            timelines = timelines,
            activeTimeline = activeTimelineSummary?.timeline,
            pastEntries = entries,
            defaultAccountId = s.defaultAccountId,
            lastExpenseAccountId = s.lastExpenseAccountId,
            lastIncomeAccountId = s.lastIncomeAccountId,
            onCreateCategory = { vm.repo.saveCategory(it) },
            onCreateStream = { vm.repo.saveIncomeStream(it) },
            onCreateAccount = { vm.repo.saveAccount(it) },
            onCreateFund = { vm.repo.saveVirtualFund(it) },
            onCreateInvestment = { vm.repo.saveInvestment(it) },
            onSave = { entry, items, newPerson, splitDrafts, keepOpen, isQuickRepeat ->
                vm.saveEntryWithOptionalSplitPrompt(
                    entry = entry,
                    items = items,
                    newSplitPersonName = newPerson,
                    splitDrafts = splitDrafts,
                    onSavedWithId = { savedId ->
                        val confirmedPendingId = pendingSmsBeingEdited?.id
                        pendingSmsBeingEdited?.let { staged ->
                            vm.markPendingSmsConfirmedAfterQuickLog(
                                pendingId = staged.id,
                                chosenAccountId = entry.accountId,
                                savedType = entry.type,
                                savedTitle = entry.title,
                                savedCategoryId = entry.categoryId,
                                savedInvestmentId = entry.investmentId,
                                savedEmiLoanId = entry.emiLoanId,
                                savedStreamId = entry.incomeStreamId,
                            )
                            pendingSmsBeingEdited = null
                        }
                        if (!keepOpen) clearSheet()
                        val undoSaved: () -> Unit = if (confirmedPendingId != null) {
                            { vm.undoConfirmedSmsEntry(savedId, confirmedPendingId) }
                        } else {
                            {
                                scope.launch {
                                    vm.repo.dao.getEntryWithItems(savedId)?.let { vm.deleteEntry(it.entry) }
                                }
                            }
                        }
                        when {
                            isQuickRepeat -> showUndoSnackbar(
                                "Logged ${entry.title} · ${MoneyFormat.format(entry.amountMinor, s.currencySpec)}",
                                onUndo = undoSaved
                            )
                            confirmedPendingId != null -> showUndoSnackbar(
                                "Confirmed ${entry.title}",
                                onUndo = undoSaved
                            )
                            keepOpen -> showUndoSnackbar(
                                "Saved ${entry.title}",
                                onUndo = undoSaved
                            )
                        }
                    }
                )
            },
            onDelete = editingEntry?.takeIf { it.entry.id > 0L }?.let { item ->
                {
                    deleteEntryWithUndo(item)
                    clearSheet()
                }
            },
            onPreviewReceipt = { previewReceiptPath = it },
            onDismiss = ::clearSheet,
        )
    }

    // Unified Interactive Income Split Allocation Pop-up (Manual QuickLog + Single SMS + Batch SMS)
    // Strictly defaults to NO: all fund rows start UNCHECKED; Back / outside tap / Skip / force-close allocates nothing.
    pendingSplit?.let { prompt ->
        val fundsMap = remember(funds) { funds.associateBy { it.id } }
        val allOptions = remember(prompt) { prompt.groups.flatMap { it.options } }
        var selectedKeys by remember(prompt) { mutableStateOf(emptySet<String>()) }
        val selectedTotalMinor = remember(allOptions, selectedKeys) {
            allOptions.filter { it.key in selectedKeys }.sumOf { it.amountMinor }
        }
        val titleText = if (prompt.groups.size == 1) {
            val g = prompt.groups.first()
            "Allocate ${g.stream.emoji} ${g.stream.name}?"
        } else {
            "Allocate ${prompt.groups.size} Income Splits?"
        }
        AlertDialog(
            onDismissRequest = { vm.dismissPendingIncomeSplit() },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text(titleText) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "Select which funds to allocate to:",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted,
                            modifier = Modifier.weight(1f),
                        )
                        if (allOptions.size >= 2) {
                            val allChecked = selectedKeys.size == allOptions.size
                            Text(
                                if (allChecked) "Clear" else "Select all",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = t.accentStrong,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        selectedKeys = if (allChecked) emptySet() else allOptions.map { it.key }.toSet()
                                    }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            )
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        prompt.groups.forEach { group ->
                            val groupKeys = group.options.map { it.key }.toSet()
                            val groupAllSelected = groupKeys.all { it in selectedKeys }
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(t.cardAlt)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "${group.stream.emoji} ${group.incomeTitle}",
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = t.text,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            "${MoneyFormat.format(group.incomeAmountMinor, s.currencySpec)} · ${Dates.formatDayLabel(group.epochDay)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = t.textMuted,
                                        )
                                    }
                                    if (group.options.size >= 2) {
                                        Text(
                                            if (groupAllSelected) "None" else "All",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = t.accentStrong,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .clickable {
                                                    selectedKeys = if (groupAllSelected) {
                                                        selectedKeys - groupKeys
                                                    } else {
                                                        selectedKeys + groupKeys
                                                    }
                                                }
                                                .padding(horizontal = 6.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                                group.options.forEach { opt ->
                                    val fn = fundsMap[opt.fundId] ?: return@forEach
                                    val checked = opt.key in selectedKeys
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (checked) t.accentSoft else t.card)
                                            .clickable {
                                                selectedKeys = if (checked) selectedKeys - opt.key else selectedKeys + opt.key
                                            }
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = { isChecked ->
                                                selectedKeys = if (isChecked) selectedKeys + opt.key else selectedKeys - opt.key
                                            },
                                            colors = CheckboxDefaults.colors(
                                                checkedColor = t.accentStrong,
                                                uncheckedColor = t.textFaint,
                                            ),
                                            modifier = Modifier.size(30.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            "${fn.emoji} ${fn.name} (${opt.percent}%)",
                                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                            color = t.text,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        MoneyText(opt.amountMinor, style = MaterialTheme.typography.labelMedium, color = t.accentStrong)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                val count = selectedKeys.size
                Button(
                    enabled = count > 0,
                    onClick = {
                        vm.confirmSelectedIncomeSplits(selectedKeys) { batchId, totalMinor ->
                            showUndoSnackbar("Allocated ${MoneyFormat.format(totalMinor, s.currencySpec)} to Funds ✓") {
                                vm.undoImportBatch(batchId)
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = t.accentStrong,
                        disabledContainerColor = t.cardAlt,
                    ),
                ) {
                    Text(
                        if (count == 0) "Allocate" else "Allocate ${MoneyFormat.format(selectedTotalMinor, s.currencySpec)} ($count)",
                        color = if (count > 0) Color.White else t.textFaint,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissPendingIncomeSplit() }) { Text("Skip") }
            }
        )
    }

    if (showResetSampleConfirm) {
        AlertDialog(
            onDismissRequest = { showResetSampleConfirm = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Clear & Start Brand New?") },
            text = {
                Text(
                    "This removes all sample data (including any edits or entries you made while exploring) and returns you to the Setup screen.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = t.textMuted
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showResetSampleConfirm = false
                        tab = 0
                        overlay = TallyOverlay.None
                        vm.resetToFreshSetup()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
                ) { Text("Start Brand New", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { showResetSampleConfirm = false }) { Text("Cancel") }
            }
        )
    }

    if (showSpendCapEditor) {
        SpendCapEditorDialog(
            useCap = s.useMonthlySpendCap,
            capMinor = s.monthlySpendCapMinor,
            onSave = { use, minor ->
                scope.launch { vm.repo.settings.setMonthlyCap(use, minor) }
                showSpendCapEditor = false
            },
            onDismiss = { showSpendCapEditor = false }
        )
    }

    if (showPulseCardEditor) {
        PulseCardCustomizationDialog(
            settings = s,
            currentHourlyWorthMinor = metrics.hourlyWorthMinor,
            onSave = { auto, hoursPerMonth, customMinor, showTodaySpend, showHourly, showTodayHrs, showPace, showUnalloc, showSavings, showZeroDays ->
                scope.launch {
                    vm.repo.settings.setPulseCardPreferences(
                        hourlyAuto = auto,
                        workHoursPerMonth = hoursPerMonth,
                        customHourlyMinor = customMinor,
                        showTodaySpend = showTodaySpend,
                        showHourlyWorth = showHourly,
                        showTodayHours = showTodayHrs,
                        showDailyPace = showPace,
                        showUnallocated = showUnalloc,
                        showSavingsRate = showSavings,
                        showZeroSpendDays = showZeroDays,
                    )
                }
                showPulseCardEditor = false
            },
            onDismiss = { showPulseCardEditor = false }
        )
    }

    previewReceiptPath?.let { path ->
        ReceiptPhotoDialog(relativePath = path, onDismiss = { previewReceiptPath = null })
    }

    if (showTripsManager) {
        TripsManagerSheet(
            summaries = timelineSummaries,
            onDismiss = { showTripsManager = false },
            onCreateNew = {
                editingTrip = null
                showTripEditor = true
            },
            onOpenDetail = { sum ->
                showTripsManager = false
                activeTripDetailId = sum.timeline.id
            },
            onRequestEnd = { trip -> confirmEndTrip = trip },
        )
    }

    val selectedTripSummary = activeTripDetailId?.let { id -> timelineSummaries.firstOrNull { it.timeline.id == id } }
    if (selectedTripSummary != null) {
        val accMap = remember(accounts) { accounts.associateBy { it.id } }
        val catMap = remember(categories) { categories.associateBy { it.id } }
        val stMap = remember(streams) { streams.associateBy { it.id } }
        val fundMap = remember(funds) { funds.associateBy { it.id } }
        val invMap = remember(investments) { investments.associateBy { it.id } }
        val peopleMap = remember(people) { people.associateBy { it.id } }
        val tripMap = remember(timelines) { timelines.associateBy { it.id } }
        TripDetailSheet(
            summary = selectedTripSummary,
            allEntries = entries,
            accountsById = accMap,
            categoriesById = catMap,
            streamsById = stMap,
            fundsById = fundMap,
            investmentsById = invMap,
            peopleById = peopleMap,
            timelinesById = tripMap,
            onDismiss = { activeTripDetailId = null },
            onEditTrip = {
                editingTrip = selectedTripSummary.timeline
                showTripEditor = true
            },
            onRequestEndTrip = { confirmEndTrip = selectedTripSummary.timeline },
            onDeleteTrip = {
                vm.deleteTimeline(selectedTripSummary.timeline.id)
                activeTripDetailId = null
                showUndoSnackbar("Deleted trip \"${selectedTripSummary.timeline.name}\"")
            },
            onUpdateEntries = { selectedIds ->
                vm.updateTimelineEntries(selectedTripSummary.timeline.id, selectedIds)
            },
            onOpenEntry = { editingEntry = it },
            onPreviewReceipt = { previewReceiptPath = it },
        )
    }

    if (showTripEditor) {
        val accMap = remember(accounts) { accounts.associateBy { it.id } }
        val catMap = remember(categories) { categories.associateBy { it.id } }
        TripEditorDialog(
            editing = editingTrip,
            allEntries = entries,
            accountsById = accMap,
            categoriesById = catMap,
            onDismiss = {
                showTripEditor = false
                editingTrip = null
            },
            onSave = { event, attachIds, detachIds ->
                val wasCreate = editingTrip == null
                vm.saveTimeline(event, attachIds, detachIds) { savedId ->
                    if (wasCreate && showTripsManager) {
                        showTripsManager = false
                        activeTripDetailId = savedId
                    }
                    showUndoSnackbar(if (wasCreate) "Saved trip \"${event.name}\"" else "Updated \"${event.name}\"")
                }
                showTripEditor = false
                editingTrip = null
            },
        )
    }

    confirmEndTrip?.let { trip ->
        AlertDialog(
            onDismissRequest = { confirmEndTrip = null },
            title = { Text("End \"${trip.name}\"?") },
            text = { Text("It will move to saved Trips history. You can still view its breakdown or attach late refunds anytime.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.endTimelineNow(trip.id)
                        confirmEndTrip = null
                        showUndoSnackbar("Ended \"${trip.name}\"")
                    }
                ) { Text("End Trip") }
            },
            dismissButton = {
                TextButton(onClick = { confirmEndTrip = null }) { Text("Cancel") }
            },
        )
    }

    if (statementImport.isLoading && !statementImport.showPasswordDialog && statementImport.prepared == null) {
        AlertDialog(
            onDismissRequest = {},
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            text = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    CircularProgressIndicator(color = t.accentStrong, strokeWidth = 2.5.dp, modifier = Modifier.size(24.dp))
                    Text("Reading PDF offline...", style = MaterialTheme.typography.titleSmall, color = t.text)
                }
            },
            confirmButton = {},
        )
    }

    if (statementImport.showPasswordDialog) {
        StatementPasswordDialog(
            fileName = statementImport.fileName,
            isLoading = statementImport.isLoading,
            errorText = statementImport.passwordError,
            onUnlock = { pw ->
                vm.unlockPdfStatement(pw) { err ->
                    showUndoSnackbar(err)
                }
            },
            onDismiss = { vm.dismissStatementImport() },
        )
    }
}

@Composable
private fun RowScope.TallyNavItem(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val t = tally
    val bg by animateColorAsState(
        if (selected) t.accentStrong.copy(alpha = if (t.dark) 0.22f else 0.15f) else Color.Transparent,
        label = "navBg"
    )
    val tint by animateColorAsState(if (selected) t.accentStrong else t.textMuted, label = "navTint")
    Row(
        Modifier
            .clip(RoundedCornerShape(24.dp))
            .background(bg)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = if (selected) 13.dp else 11.dp, vertical = 11.dp)
            .animateContentSize(spring(dampingRatio = 0.7f, stiffness = 500f)),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, label, tint = tint, modifier = Modifier.size(22.dp))
        if (selected) {
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, color = tint, maxLines = 1)
        }
    }
}
