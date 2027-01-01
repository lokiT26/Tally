package com.lokesh.tally.ui.screens

import android.Manifest
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.TallyViewModel
import com.lokesh.tally.ui.components.*
import com.lokesh.tally.ui.theme.LocalCurrencySpec
import com.lokesh.tally.ui.theme.LocalHapticsEnabled
import com.lokesh.tally.ui.theme.Palette
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.AiPromptSuite
import com.lokesh.tally.util.AiPromptWindow
import com.lokesh.tally.util.CurrencySpec
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.GroupingStyle
import com.lokesh.tally.util.MoneyFormat
import com.lokesh.tally.util.SavedStatementDraftSummary
import com.lokesh.tally.util.StatementDraftStorage
import com.lokesh.tally.util.TimelineSummary
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

private enum class SettingsSubScreen(val depth: Int) {
    MAIN(0),
    OPTIONAL(1),
    HOME_CARD(2),
    AI_PROMPTS(2),
}

@Composable
fun SettingsScreen(
    vm: TallyViewModel,
    settings: AppSettings,
    accounts: List<Account>,
    categories: List<Category>,
    streams: List<IncomeStream>,
    funds: List<VirtualFund>,
    investments: List<Investment>,
    rules: List<RecurringRule>,
    timelines: List<TimelineEvent> = emptyList(),
    activeTimelineSummary: TimelineSummary? = null,
    onOpenTripsManager: () -> Unit = {},
    onImportPdfStatement: () -> Unit = {},
    savedStatementDrafts: List<SavedStatementDraftSummary> = emptyList(),
    onResumeStatementDraft: (String) -> Unit = {},
    onDeleteStatementDraft: (String) -> Unit = {},
    onEnsureNotificationPermission: () -> Unit,
    onResetAllData: () -> Unit,
    onShowMessage: (String) -> Unit,
    onClose: () -> Unit,
) {
    val t = tally
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val spec = LocalCurrencySpec.current

    // Hoisted outside AnimatedContent so returning from Optional & Advanced preserves exact scroll position!
    val mainSettingsListState = rememberLazyListState()
    val optionalSettingsListState = rememberLazyListState()
    val homeCardListState = rememberLazyListState()
    val aiPromptsListState = rememberLazyListState()

    var nameInput by remember { mutableStateOf(settings.userName) }
    var nameFocused by remember { mutableStateOf(false) }
    LaunchedEffect(settings.userName, nameFocused) {
        if (!nameFocused && nameInput != settings.userName) {
            nameInput = settings.userName
        }
    }
    LaunchedEffect(nameInput) {
        if (nameFocused) {
            kotlinx.coroutines.delay(400L)
            vm.setUserName(nameInput.trim())
        }
    }
    var showCurrencyDialog by remember { mutableStateOf(false) }
    var showSpendCapDialog by remember { mutableStateOf(false) }
    var showPrivacyDialog by remember { mutableStateOf(false) }
    var showPinSetupDialog by remember { mutableStateOf(false) }

    var showCategoriesManager by remember { mutableStateOf(false) }
    var editingCategory by remember { mutableStateOf<Category?>(null) }
    var showCategoryDialog by remember { mutableStateOf(false) }

    var showStreamsManager by remember { mutableStateOf(false) }
    var editingStream by remember { mutableStateOf<IncomeStream?>(null) }
    var showStreamDialog by remember { mutableStateOf(false) }

    var showRecurringManager by remember { mutableStateOf(false) }
    var editingRule by remember { mutableStateOf<RecurringRule?>(null) }
    var showRuleDialog by remember { mutableStateOf(false) }

    var pendingRestoreUri by remember { mutableStateOf<Uri?>(null) }
    var showResetAllConfirm by remember { mutableStateOf(false) }
    var showSmsPermissionGuide by remember { mutableStateOf(false) }
    var showMutedSendersDialog by remember { mutableStateOf(false) }
    var subScreen by remember { mutableStateOf(SettingsSubScreen.MAIN) }
    var showExportPickerDialog by remember { mutableStateOf(false) }
    var showLedgerDetailsDialog by remember { mutableStateOf(false) }
    var ledgerLastCheckedNote by remember { mutableStateOf("Verified just now") }
    var showContactDialog by remember { mutableStateOf(false) }
    val pkgVersion = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "1.0.0"
    }

    var batteryUnrestricted by remember {
        mutableStateOf(
            context.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        )
    }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = context.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(context.packageName) ?: true
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    BackHandler(enabled = subScreen != SettingsSubScreen.MAIN) {
        subScreen = when (subScreen) {
            SettingsSubScreen.HOME_CARD,
            SettingsSubScreen.AI_PROMPTS -> SettingsSubScreen.OPTIONAL
            SettingsSubScreen.OPTIONAL -> SettingsSubScreen.MAIN
            SettingsSubScreen.MAIN -> SettingsSubScreen.MAIN
        }
    }

    val smsPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val readGranted = grants[Manifest.permission.READ_SMS] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        if (readGranted) {
            vm.enableSmsTrackingFromNow()
            onShowMessage("SMS Assistant enabled")
        } else {
            showSmsPermissionGuide = true
        }
    }

    var dbReport by remember { mutableStateOf<DatabaseHealthReport?>(null) }
    val backupBusyMessage by vm.backupBusyMessage.collectAsStateWithLifecycle()

    // SAF Backup & Export Launchers (owned by TallyViewModel so closing Settings or rotation never cancels I/O)
    val exportZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            vm.exportZipBackup(uri) { _, msg -> onShowMessage(msg) }
        }
    }

    val exportJsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            vm.exportJsonBackup(uri) { _, msg -> onShowMessage(msg) }
        }
    }

    val exportCsvLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri != null) {
            vm.exportLedgerCsv(uri) { _, msg -> onShowMessage(msg) }
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            pendingRestoreUri = uri
        }
    }

    fun copyToClipboard(label: String, text: String, toast: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        onShowMessage(toast)
    }

    AnimatedContent(
        targetState = subScreen,
        transitionSpec = {
            if (targetState.depth >= initialState.depth) {
                (slideInHorizontally(tween(220)) { it / 4 } + fadeIn(tween(180))) togetherWith
                    (slideOutHorizontally(tween(180)) { -it / 5 } + fadeOut(tween(140)))
            } else {
                (slideInHorizontally(tween(220)) { -it / 5 } + fadeIn(tween(180))) togetherWith
                    (slideOutHorizontally(tween(180)) { it / 4 } + fadeOut(tween(140)))
            }
        },
        label = "settings_subscreen"
    ) { currentSubScreen ->
        if (currentSubScreen == SettingsSubScreen.AI_PROMPTS) {
            var selectedWindow by rememberSaveable { mutableStateOf(AiPromptWindow.LAST_30_DAYS) }
            var maskNames by rememberSaveable { mutableStateOf(false) }
            var expandedCardId by rememberSaveable { mutableStateOf<String?>(null) }
            var suite by remember { mutableStateOf<AiPromptSuite?>(null) }
            val ledgerEntries by vm.entriesWithItems.collectAsStateWithLifecycle()

            LaunchedEffect(selectedWindow, maskNames, settings, ledgerEntries.size, ledgerEntries.firstOrNull()?.entry?.id) {
                suite = vm.repo.buildAiAdvisorPromptSuite(selectedWindow, maskNames)
            }

            LazyColumn(
                state = aiPromptsListState,
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item(key = "ai_topbar") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBubble(Icons.AutoMirrored.Rounded.ArrowBack, onClick = { subScreen = SettingsSubScreen.OPTIONAL })
                        Spacer(Modifier.width(14.dp))
                        Column {
                            Text("AI Advisor Prompts", style = MaterialTheme.typography.headlineMedium, color = t.text)
                            Text(
                                "100% offline · copy or share into any AI app",
                                style = MaterialTheme.typography.bodySmall,
                                color = t.textMuted
                            )
                        }
                    }
                }

                item(key = "ai_controls") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(t.card)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(50))
                                .background(t.cardAlt)
                                .padding(4.dp)
                        ) {
                            AiPromptWindow.entries.forEach { win ->
                                val active = selectedWindow == win
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(50))
                                        .background(if (active) t.card else Color.Transparent)
                                        .clickable { selectedWindow = win }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        win.label,
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                                        ),
                                        color = if (active) t.text else t.textMuted,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }

                        SettingsCompactToggleRow(
                            icon = Icons.Rounded.PrivacyTip,
                            title = "Hide real account & fund names",
                            checked = maskNames,
                            onCheckedChange = { maskNames = it }
                        )
                    }
                }

                val currentSuite = suite
                currentSuite?.statusBanner?.let { banner ->
                    item(key = "ai_banner") {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(t.accentSoft)
                                .border(1.dp, t.accentStrong.copy(alpha = 0.25f), RoundedCornerShape(18.dp))
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(Icons.Rounded.Info, null, tint = t.accentStrong, modifier = Modifier.size(18.dp))
                            Text(banner, style = MaterialTheme.typography.bodySmall, color = t.text)
                        }
                    }
                }

                if (currentSuite != null) {
                    items(currentSuite.cards, key = { "prompt_${it.id}" }) { card ->
                        val enabled = currentSuite.hasAnyLedgerData
                        val isExpanded = expandedCardId == card.id && enabled
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(24.dp))
                                .background(t.card)
                                .padding(14.dp)
                        ) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .then(
                                        if (enabled) Modifier.clickable {
                                            expandedCardId = if (isExpanded) null else card.id
                                        } else Modifier
                                    ),
                                verticalAlignment = Alignment.Top
                            ) {
                                Box(
                                    Modifier
                                        .size(38.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(t.accentSoft),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(card.emoji, fontSize = 18.sp)
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        card.title,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                        color = if (enabled) t.text else t.textMuted
                                    )
                                    Text(
                                        card.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = t.textMuted
                                    )
                                }
                                IconButton(
                                    enabled = enabled,
                                    onClick = { copyToClipboard(card.title, card.prompt, "${card.title} prompt copied ✓") },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.ContentCopy,
                                        contentDescription = "Copy ${card.title}",
                                        tint = if (enabled) t.accentStrong else t.textFaint,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                if (enabled) {
                                    Icon(
                                        if (isExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                        contentDescription = if (isExpanded) "Collapse" else "Expand",
                                        tint = t.textMuted,
                                        modifier = Modifier
                                            .padding(top = 6.dp)
                                            .size(20.dp)
                                    )
                                }
                            }

                            AnimatedVisibility(visible = isExpanded) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(top = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = 230.dp)
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(t.cardAlt)
                                            .border(1.dp, t.divider, RoundedCornerShape(16.dp))
                                            .verticalScroll(rememberScrollState())
                                            .padding(12.dp)
                                    ) {
                                        Text(
                                            card.prompt,
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                                lineHeight = 18.sp
                                            ),
                                            color = t.text
                                        )
                                    }
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Button(
                                            onClick = { copyToClipboard(card.title, card.prompt, "${card.title} prompt copied ✓") },
                                            modifier = Modifier.weight(1f),
                                            shape = RoundedCornerShape(14.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
                                        ) {
                                            Icon(Icons.Rounded.ContentCopy, null, tint = Color.White, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Copy Prompt", color = Color.White, maxLines = 1)
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/plain"
                                                    putExtra(Intent.EXTRA_TEXT, card.prompt)
                                                }
                                                runCatching {
                                                    context.startActivity(Intent.createChooser(sendIntent, "Share prompt to AI app"))
                                                }
                                            },
                                            modifier = Modifier.weight(1f),
                                            shape = RoundedCornerShape(14.dp),
                                        ) {
                                            Icon(Icons.Rounded.Share, null, tint = t.accentStrong, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Share", color = t.accentStrong, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "ai_footer") {
                    Text(
                        "Tally never sends your data online. Prompts are built privately on your phone — copy or share only what you choose.",
                        style = MaterialTheme.typography.labelSmall,
                        color = t.textFaint,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                }
            }
        } else if (currentSubScreen == SettingsSubScreen.HOME_CARD) {
            val metrics by vm.metrics.collectAsStateWithLifecycle()
            var workHoursStr by remember { mutableStateOf(settings.hourlyWorthWorkHoursPerMonth.toString()) }
            var workHoursFocused by remember { mutableStateOf(false) }
            LaunchedEffect(settings.hourlyWorthWorkHoursPerMonth, workHoursFocused) {
                if (!workHoursFocused) {
                    val target = settings.hourlyWorthWorkHoursPerMonth.toString()
                    if (workHoursStr != target) workHoursStr = target
                }
            }
            var customHourlyStr by remember(spec.code) {
                mutableStateOf(MoneyFormat.formatPlainInput(settings.hourlyWorthCustomMinor, spec))
            }
            var customHourlyFocused by remember { mutableStateOf(false) }
            LaunchedEffect(settings.hourlyWorthCustomMinor, spec.code, customHourlyFocused) {
                if (!customHourlyFocused) {
                    val parsed = MoneyFormat.parseInputToMinor(customHourlyStr, spec)
                    if (parsed != settings.hourlyWorthCustomMinor && customHourlyStr.isNotEmpty()) {
                        customHourlyStr = MoneyFormat.formatPlainInput(settings.hourlyWorthCustomMinor, spec)
                    }
                }
            }

            fun savePulsePrefs(
                hourlyAuto: Boolean = settings.hourlyWorthAuto,
                workHoursPerMonth: Int = settings.hourlyWorthWorkHoursPerMonth,
                customHourlyMinor: Long = settings.hourlyWorthCustomMinor,
                showTodaySpend: Boolean = settings.pulseShowTodaySpend,
                showBudgetBar: Boolean = settings.pulseShowBudgetBar,
                showHourlyWorth: Boolean = settings.pulseShowHourlyWorth,
                showTodayHours: Boolean = settings.pulseShowTodayHours,
                showUnallocated: Boolean = settings.pulseShowUnallocated,
                showSavingsRate: Boolean = settings.pulseShowSavingsRate,
                showZeroSpendDays: Boolean = settings.pulseShowZeroSpendDays,
            ) {
                vm.setPulseCardPreferences(
                    hourlyAuto = hourlyAuto,
                    workHoursPerMonth = workHoursPerMonth,
                    customHourlyMinor = customHourlyMinor,
                    showTodaySpend = showTodaySpend,
                    showBudgetBar = showBudgetBar,
                    showHourlyWorth = showHourlyWorth,
                    showTodayHours = showTodayHours,
                    showUnallocated = showUnallocated,
                    showSavingsRate = showSavingsRate,
                    showZeroSpendDays = showZeroSpendDays,
                )
            }

            LaunchedEffect(workHoursStr, workHoursFocused, settings.hourlyWorthAuto) {
                if (workHoursFocused && settings.hourlyWorthAuto) {
                    kotlinx.coroutines.delay(400L)
                    workHoursStr.toIntOrNull()?.takeIf { it in 1..744 }?.let { hrs ->
                        savePulsePrefs(hourlyAuto = true, workHoursPerMonth = hrs)
                    }
                }
            }
            LaunchedEffect(customHourlyStr, customHourlyFocused, settings.hourlyWorthAuto, spec) {
                if (customHourlyFocused && !settings.hourlyWorthAuto) {
                    kotlinx.coroutines.delay(400L)
                    MoneyFormat.parseInputToMinor(customHourlyStr, spec)?.takeIf { it >= 0L }?.let { parsed ->
                        savePulsePrefs(hourlyAuto = false, customHourlyMinor = parsed)
                    }
                }
            }

            LazyColumn(
                state = homeCardListState,
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)
            ) {
                item(key = "hc_topbar") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBubble(Icons.AutoMirrored.Rounded.ArrowBack, onClick = { subScreen = SettingsSubScreen.OPTIONAL })
                        Spacer(Modifier.width(14.dp))
                        Column {
                            Text("Home Card Insights", style = MaterialTheme.typography.headlineMedium, color = t.text)
                            Text(
                                "Choose what appears on your Home card",
                                style = MaterialTheme.typography.bodySmall,
                                color = t.textMuted
                            )
                        }
                    }
                }

                item(key = "hc_preview") {
                    SectionHeader("Live Preview")
                    PulseHeroCard(
                        metrics = metrics,
                        settings = settings,
                        privacyBlur = false,
                    )
                }

                item(key = "hc_elements") {
                    SectionHeader("Card Elements")
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(t.card)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        CompactInsightToggleRow(
                            emoji = "📅",
                            title = "Today's spend badge",
                            subtitle = "Today · ${spec.symbol.trim()}X pill next to monthly spend",
                            checked = settings.pulseShowTodaySpend,
                            onCheckedChange = { savePulsePrefs(showTodaySpend = it) }
                        )
                        if (settings.useMonthlySpendCap) {
                            CompactInsightToggleRow(
                                emoji = "📊",
                                title = "Monthly budget bar",
                                subtitle = "Progress bar against your monthly budget",
                                checked = settings.pulseShowBudgetBar,
                                onCheckedChange = { savePulsePrefs(showBudgetBar = it) }
                            )
                        }
                        CompactInsightToggleRow(
                            emoji = "💧",
                            title = "Unallocated cash",
                            subtitle = "Liquid cash free after goals & card bills",
                            checked = settings.pulseShowUnallocated,
                            onCheckedChange = { savePulsePrefs(showUnallocated = it) }
                        )
                        CompactInsightToggleRow(
                            emoji = "🌱",
                            title = "Savings rate",
                            subtitle = "Monthly income saved & invested %",
                            checked = settings.pulseShowSavingsRate,
                            onCheckedChange = { savePulsePrefs(showSavingsRate = it) }
                        )
                        CompactInsightToggleRow(
                            emoji = "✨",
                            title = "Zero-spend days",
                            subtitle = "Mindful ${spec.symbol.trim()}0 spend days this month",
                            checked = settings.pulseShowZeroSpendDays,
                            onCheckedChange = { savePulsePrefs(showZeroSpendDays = it) }
                        )
                        HorizontalDivider(color = t.divider, modifier = Modifier.padding(vertical = 4.dp))
                        CompactInsightToggleRow(
                            emoji = "⏱",
                            title = "Hourly work worth",
                            subtitle = "Estimated value of 1 hour of work",
                            checked = settings.pulseShowHourlyWorth,
                            onCheckedChange = { savePulsePrefs(showHourlyWorth = it) }
                        )
                        CompactInsightToggleRow(
                            emoji = "⏳",
                            title = "Today's spend in work hours",
                            subtitle = "How many work hours today's spend equals",
                            checked = settings.pulseShowTodayHours,
                            onCheckedChange = { savePulsePrefs(showTodayHours = it) }
                        )
                    }

                    AnimatedVisibility(visible = settings.pulseShowHourlyWorth || settings.pulseShowTodayHours) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .background(t.card)
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    "Hourly Work Worth",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = t.text
                                )
                                if (metrics.hourlyWorthMinor > 0L) {
                                    Text(
                                        "~${fmtMoney(metrics.hourlyWorthMinor)} / work hr",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = t.accentStrong,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(50))
                                            .background(t.accentSoft)
                                            .padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }

                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(50))
                                    .background(t.cardAlt)
                                    .padding(4.dp)
                            ) {
                                listOf(true to "Auto", false to "Custom").forEach { (isAuto, label) ->
                                    val active = settings.hourlyWorthAuto == isAuto
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(50))
                                            .background(if (active) t.card else Color.Transparent)
                                            .clickable { savePulsePrefs(hourlyAuto = isAuto) }
                                            .padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            label,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (active) t.text else t.textMuted
                                        )
                                    }
                                }
                            }

                            if (settings.hourlyWorthAuto) {
                                OutlinedTextField(
                                    value = workHoursStr,
                                    onValueChange = { raw ->
                                        workHoursStr = raw.filter { ch -> ch.isDigit() }.take(3)
                                    },
                                    label = { Text("Work hours per month") },
                                    placeholder = { Text("160") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = {
                                        workHoursStr.toIntOrNull()?.takeIf { it in 1..744 }?.let { hrs ->
                                            savePulsePrefs(hourlyAuto = true, workHoursPerMonth = hrs)
                                        }
                                    }),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .onFocusChanged { fs ->
                                            val lost = workHoursFocused && !fs.isFocused
                                            workHoursFocused = fs.isFocused
                                            if (lost) {
                                                workHoursStr.toIntOrNull()?.takeIf { it in 1..744 }?.let { hrs ->
                                                    savePulsePrefs(hourlyAuto = true, workHoursPerMonth = hrs)
                                                }
                                            }
                                        }
                                )
                                Text(
                                    "Monthly income ÷ work hours (e.g. 8 hrs × 20 days = 160)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = t.textMuted
                                )
                            } else {
                                OutlinedTextField(
                                    value = customHourlyStr,
                                    onValueChange = { raw ->
                                        customHourlyStr = raw.filter { ch -> ch.isDigit() || ch == '.' }
                                    },
                                    label = { Text("Value of 1 work hour (${spec.symbol.trim()})") },
                                    placeholder = { Text("500") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = {
                                        MoneyFormat.parseInputToMinor(customHourlyStr, spec)?.takeIf { it >= 0L }?.let { parsed ->
                                            savePulsePrefs(hourlyAuto = false, customHourlyMinor = parsed)
                                        }
                                    }),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .onFocusChanged { fs ->
                                            val lost = customHourlyFocused && !fs.isFocused
                                            customHourlyFocused = fs.isFocused
                                            if (lost) {
                                                MoneyFormat.parseInputToMinor(customHourlyStr, spec)?.takeIf { it >= 0L }?.let { parsed ->
                                                    savePulsePrefs(hourlyAuto = false, customHourlyMinor = parsed)
                                                }
                                            }
                                        }
                                )
                                Text(
                                    "Fixed hourly rate used to measure spending in work hours",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = t.textMuted
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(20.dp))
                }
            }
        } else if (currentSubScreen == SettingsSubScreen.OPTIONAL) {
            LaunchedEffect(Unit) {
                if (dbReport == null) {
                    dbReport = vm.repo.getDatabaseSummaryReadOnly()
                }
            }
            LazyColumn(
                state = optionalSettingsListState,
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)
            ) {
                item(key = "opt_topbar") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBubble(Icons.AutoMirrored.Rounded.ArrowBack, onClick = { subScreen = SettingsSubScreen.MAIN })
                        Spacer(Modifier.width(14.dp))
                        Column {
                            Text("Optional & Advanced", style = MaterialTheme.typography.headlineMedium, color = t.text)
                            Text(
                                "Extra tools stay quiet until you turn them on",
                                style = MaterialTheme.typography.bodySmall,
                                color = t.textMuted
                            )
                        }
                    }
                }

                // 1. HOME & BUDGET (Slim 2-row card)
                item(key = "opt_home_budget") {
                    SectionHeader("Home & Budget")
                    val budgetTrailing = if (settings.useMonthlySpendCap && settings.monthlySpendCapMinor > 0L) {
                        "${MoneyFormat.format(settings.monthlySpendCapMinor, spec)}/mo"
                    } else {
                        "Off"
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(t.card)
                            .padding(vertical = 4.dp)
                    ) {
                        SettingsCompactRow(
                            icon = Icons.Rounded.TrackChanges,
                            title = "Monthly Budget",
                            trailingValue = budgetTrailing,
                            onClick = { showSpendCapDialog = true }
                        )
                        SettingsCompactRow(
                            icon = Icons.Rounded.DashboardCustomize,
                            title = "Home Card Insights",
                            trailingValue = "${settings.pulseEnabledInsightCount} shown",
                            onClick = { subScreen = SettingsSubScreen.HOME_CARD }
                        )
                        SettingsCompactRow(
                            icon = Icons.Rounded.Luggage,
                            title = "Trips & Timelines",
                            trailingValue = when {
                                activeTimelineSummary != null -> "${activeTimelineSummary.timeline.emoji} Active"
                                timelines.isNotEmpty() -> "${timelines.size} saved"
                                else -> "None"
                            },
                            onClick = onOpenTripsManager
                        )
                    }
                }

                // 2. IMPORT, SMS & REMINDERS (Compact SMS toggle + PDF import + Recurring manager)
                item(key = "opt_automation") {
                    SectionHeader("Import, SMS & Reminders")
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(t.card)
                            .padding(vertical = 6.dp)
                    ) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            SettingsToggleRow(
                                icon = Icons.Rounded.Sms,
                                title = "SMS Transaction Assistant",
                                subtitle = if (settings.smsTrackingEnabled) {
                                    "Active · Silent confirm queue on Home"
                                } else {
                                    "Off · Detects future bank & UPI SMS"
                                },
                                checked = settings.smsTrackingEnabled,
                                onCheckedChange = { wantEnabled ->
                                    if (!wantEnabled) {
                                        vm.disableSmsTracking()
                                        onShowMessage("SMS Assistant off")
                                    } else {
                                        val hasRead = ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.READ_SMS
                                        ) == PackageManager.PERMISSION_GRANTED
                                        val hasReceive = ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.RECEIVE_SMS
                                        ) == PackageManager.PERMISSION_GRANTED
                                        if (hasRead && hasReceive) {
                                            vm.enableSmsTrackingFromNow()
                                            onShowMessage("SMS Assistant enabled")
                                        } else {
                                            smsPermLauncher.launch(
                                                arrayOf(
                                                    Manifest.permission.READ_SMS,
                                                    Manifest.permission.RECEIVE_SMS,
                                                )
                                            )
                                        }
                                    }
                                }
                            )
                            if (settings.smsMutedSenders.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(t.cardAlt)
                                        .clickable { showMutedSendersDialog = true }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        "Muted senders (${settings.smsMutedSenders.size})",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = t.textMuted
                                    )
                                    Text(
                                        "Manage",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = t.accentStrong
                                    )
                                }
                            }
                        }
                        HorizontalDivider(color = t.divider, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
                        if (savedStatementDrafts.isEmpty()) {
                            SettingsCompactRow(
                                icon = Icons.Rounded.PictureAsPdf,
                                title = "Import PDF Statement",
                                trailingValue = "Select PDF",
                                onClick = onImportPdfStatement
                            )
                        } else {
                            var draftsExpanded by rememberSaveable { mutableStateOf(false) }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    Modifier
                                        .weight(1f)
                                        .clickable(
                                            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                            indication = null,
                                        ) { draftsExpanded = !draftsExpanded },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        Modifier
                                            .size(34.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(t.accentSoft),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(Icons.Rounded.PictureAsPdf, null, tint = t.accentStrong, modifier = Modifier.size(18.dp))
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text(
                                            "Import PDF Statement",
                                            style = MaterialTheme.typography.titleSmall,
                                            color = t.text,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row(
                                            Modifier
                                                .clip(RoundedCornerShape(50))
                                                .border(1.dp, t.divider, RoundedCornerShape(50))
                                                .padding(horizontal = 8.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                "${savedStatementDrafts.size}/${StatementDraftStorage.MAX_DRAFTS} saved",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = t.textMuted,
                                                maxLines = 1,
                                            )
                                            Icon(
                                                if (draftsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                                contentDescription = if (draftsExpanded) "Hide drafts" else "Show drafts",
                                                tint = t.textMuted,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        }
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                Row(
                                    Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(onClick = onImportPdfStatement)
                                        .padding(vertical = 4.dp, horizontal = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "Select PDF",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                        color = t.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Icon(Icons.Rounded.ChevronRight, null, tint = t.textFaint, modifier = Modifier.size(18.dp))
                                }
                            }
                            AnimatedVisibility(visible = draftsExpanded) {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp)
                                        .padding(bottom = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    savedStatementDrafts.forEach { draft ->
                                        val tail = draft.accountLast4.takeIf { it.isNotBlank() && !draft.institutionName.contains(it) }?.let { " ••$it" }.orEmpty()
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(14.dp))
                                                .background(t.cardAlt)
                                                .clickable { onResumeStatementDraft(draft.id) }
                                                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(
                                                Icons.Rounded.Bookmark,
                                                null,
                                                tint = t.accentStrong,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    "${draft.institutionName.ifBlank { draft.fileName }}$tail",
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = t.text,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                Text(
                                                    "${draft.dateRangeLabel} · ${draft.selectedRows}/${draft.totalRows} selected",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = t.textMuted,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Text(
                                                "Resume",
                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                                color = t.accentStrong,
                                                modifier = Modifier.padding(horizontal = 6.dp),
                                            )
                                            IconButton(
                                                onClick = { onDeleteStatementDraft(draft.id) },
                                                modifier = Modifier.size(32.dp),
                                            ) {
                                                Icon(
                                                    Icons.Rounded.DeleteOutline,
                                                    "Delete draft",
                                                    tint = t.textMuted,
                                                    modifier = Modifier.size(17.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        HorizontalDivider(color = t.divider, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
                        val activeRuleCount = rules.count { it.active }
                        SettingsCompactRow(
                            icon = Icons.Rounded.EventRepeat,
                            title = "Recurring Reminders",
                            trailingValue = if (activeRuleCount > 0) "$activeRuleCount active" else "None",
                            onClick = { showRecurringManager = true }
                        )
                    }
                }

                // 3. TOOLS & DIAGNOSTICS (Slim 2-row card)
                item(key = "opt_tools") {
                    SectionHeader("Tools & Diagnostics")
                    val rep = dbReport
                    val dbTrailing = when {
                        rep == null -> "Verify"
                        !rep.isIntegrityChecked -> "${rep.entryCount} entries · Verify"
                        rep.verifiedOk -> "${rep.entryCount} entries · Verified ✓"
                        else -> "Reconcile"
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(t.card)
                            .padding(vertical = 4.dp)
                    ) {
                        SettingsCompactRow(
                            icon = Icons.Rounded.AutoAwesome,
                            title = "AI Advisor Prompts",
                            trailingValue = "4 prompts",
                            onClick = { subScreen = SettingsSubScreen.AI_PROMPTS }
                        )
                        SettingsCompactRow(
                            icon = Icons.Rounded.Verified,
                            title = "SQLite WAL Ledger",
                            trailingValue = dbTrailing,
                            onClick = {
                                scope.launch {
                                    val report = vm.repo.auditAndReconcileDatabase()
                                    dbReport = report
                                    ledgerLastCheckedNote = "Verified just now"
                                    showLedgerDetailsDialog = true
                                    onShowMessage(
                                        if (report.verifiedOk) "SQLite WAL verified ✓ · ${report.entryCount} entries"
                                        else "SQLite WAL reconciled ✓"
                                    )
                                }
                            }
                        )
                    }
                    Spacer(Modifier.height(20.dp))
                }
            }
        } else {
            LazyColumn(
                state = mainSettingsListState,
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)
            ) {
                // Top Bar + Sleek Inline Profile Card (Tidy Sibling!)
                item(key = "topbar_profile") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconBubble(Icons.AutoMirrored.Rounded.ArrowBack, onClick = onClose)
                        Spacer(Modifier.width(14.dp))
                        Text("Settings", style = MaterialTheme.typography.headlineMedium, color = t.text)
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(22.dp))
                            .background(t.card)
                            .padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(Brush.linearGradient(listOf(t.accentStrong, t.accent.partner))),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                (nameInput.firstOrNull()?.uppercaseChar() ?: 'T').toString(),
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White
                            )
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Your name",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = t.textMuted,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    "${nameInput.length}/30",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (nameInput.length >= 30) Palette.danger else t.textFaint
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            BasicTextField(
                                value = nameInput,
                                onValueChange = {
                                    if (it.length <= 30) {
                                        nameInput = it
                                    }
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(onDone = { vm.setUserName(nameInput.trim()) }),
                                textStyle = MaterialTheme.typography.titleMedium.copy(color = t.text),
                                cursorBrush = SolidColor(t.accentStrong),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onFocusChanged { fs ->
                                        val lost = nameFocused && !fs.isFocused
                                        nameFocused = fs.isFocused
                                        if (lost) vm.setUserName(nameInput.trim())
                                    },
                                decorationBox = { inner ->
                                    if (nameInput.isEmpty()) {
                                        Text(
                                            "Tap to add",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = t.textFaint
                                        )
                                    }
                                    inner()
                                }
                            )
                        }
                    }
                }

                // 2. COMPACT APPEARANCE CARD
                item(key = "appearance") {
                    SectionHeader("Appearance")
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(t.card)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(50))
                                .background(t.cardAlt)
                                .padding(4.dp)
                        ) {
                            listOf(0 to "System", 1 to "Light", 2 to "Dark").forEach { (mode, label) ->
                                val active = settings.themeMode == mode
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(50))
                                        .background(if (active) t.card else Color.Transparent)
                                        .clickable { scope.launch { vm.repo.settings.setThemeMode(mode) } }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        label,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (active) t.text else t.textMuted
                                    )
                                }
                            }
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Palette.accents.forEachIndexed { idx, acc ->
                                val selected = settings.accentIndex == idx
                                Box(
                                    Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(Brush.linearGradient(listOf(acc.strong, acc.partner)))
                                        .border(if (selected) 2.5.dp else 0.dp, t.text, CircleShape)
                                        .clickable { scope.launch { vm.repo.settings.setAccentIndex(idx) } },
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (selected) Icon(Icons.Rounded.Check, null, tint = Color.White, modifier = Modifier.size(17.dp))
                                }
                            }
                        }

                        if (settings.themeMode != 1) {
                            SettingsCompactToggleRow(
                                icon = Icons.Rounded.DarkMode,
                                title = "Pure black (AMOLED)",
                                checked = settings.amoled,
                                onCheckedChange = { scope.launch { vm.repo.settings.setAmoled(it) } }
                            )
                        }
                        SettingsCompactToggleRow(
                            icon = Icons.Rounded.Vibration,
                            title = "Tactile Haptics",
                            checked = settings.haptics,
                            onCheckedChange = { scope.launch { vm.repo.settings.setHaptics(it) } }
                        )
                    }
                }

                // 3. SLIM GENERAL CARD (Single-line trailing-value rows)
                item(key = "general_section") {
                    SectionHeader("General")
                    val catPreview = remember(categories) {
                        val shown = categories.take(3).joinToString(" ") { it.emoji }
                        val rem = (categories.size - 3).coerceAtLeast(0)
                        if (rem > 0) "$shown +$rem" else shown.ifBlank { "${categories.size}" }
                    }
                    val streamPreview = remember(streams) {
                        val shown = streams.take(3).joinToString(" ") { it.emoji }
                        val rem = (streams.size - 3).coerceAtLeast(0)
                        if (rem > 0) "$shown +$rem" else shown.ifBlank { "${streams.size}" }
                    }
                    val lockLabel = when (settings.appLockMode) {
                        AppLockMode.PIN -> "PIN"
                        AppLockMode.DEVICE_CREDENTIAL -> "Biometric"
                        else -> "Off"
                    }
                    val privacySummary = when {
                        settings.appLockMode != AppLockMode.NONE && settings.blurOnStartup -> "$lockLabel · Blur"
                        settings.blurOnStartup -> "Blur ON"
                        else -> lockLabel
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(t.card)
                            .padding(vertical = 4.dp)
                    ) {
                        SettingsCompactRow(
                            icon = Icons.Rounded.CurrencyRupee,
                            title = "Currency",
                            trailingValue = "${settings.currencySymbol.trim()} ${settings.currencyCode}",
                            onClick = { showCurrencyDialog = true }
                        )
                        SettingsCompactRow(
                            icon = Icons.Rounded.Category,
                            title = "Expense Categories",
                            trailingValue = catPreview,
                            onClick = { showCategoriesManager = true }
                        )
                        SettingsCompactRow(
                            icon = Icons.Rounded.AccountBalanceWallet,
                            title = "Income Streams",
                            trailingValue = streamPreview,
                            onClick = { showStreamsManager = true }
                        )
                        SettingsCompactRow(
                            icon = Icons.Rounded.Lock,
                            title = "App Lock & Privacy",
                            trailingValue = privacySummary,
                            onClick = { showPrivacyDialog = true }
                        )
                    }
                }

                // 4. OPTIONAL & ADVANCED HUB (1 slim row)
                item(key = "optional_features_hub") {
                    Spacer(Modifier.height(12.dp))
                    val activeFlags = buildList {
                        if (settings.smsTrackingEnabled) add("SMS ON")
                        if (settings.useMonthlySpendCap) add("Budget")
                        if (activeTimelineSummary != null) add("Trip active")
                        val activeRulesCount = rules.count { it.active }
                        if (activeRulesCount > 0) add("$activeRulesCount ${if (activeRulesCount == 1) "rule" else "rules"}")
                    }
                    val hubTrailing = when {
                        activeFlags.isEmpty() -> "More"
                        activeFlags.size == 1 -> activeFlags.first()
                        else -> "${activeFlags.size} active"
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(t.card)
                            .padding(vertical = 4.dp)
                    ) {
                        SettingsCompactRow(
                            icon = Icons.Rounded.Extension,
                            title = "Optional & Advanced",
                            trailingValue = hubTrailing,
                            onClick = { subScreen = SettingsSubScreen.OPTIONAL }
                        )
                    }
                }

                // 5. COMPACT BACKUP & DATA (Side-by-side Export/Restore + slim Reset row)
                item(key = "database_backup") {
                    SectionHeader("Data & Backup")
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(t.card)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(t.cardAlt)
                                    .clickable { showExportPickerDialog = true }
                                    .padding(vertical = 10.dp, horizontal = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    Icon(Icons.Rounded.FolderZip, null, tint = t.accentStrong, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Backup / Export", style = MaterialTheme.typography.labelLarge, color = t.text, maxLines = 1)
                                }
                                Text(
                                    ".zip · .json · .csv",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = t.textMuted,
                                    maxLines = 1
                                )
                            }
                            Column(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(t.cardAlt)
                                    .clickable {
                                        restoreLauncher.launch(
                                            arrayOf("application/zip", "application/json", "application/octet-stream", "*/*")
                                        )
                                    }
                                    .padding(vertical = 10.dp, horizontal = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    Icon(Icons.Rounded.Download, null, tint = t.accentStrong, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Restore", style = MaterialTheme.typography.labelLarge, color = t.text, maxLines = 1)
                                }
                                Text(
                                    "From .zip or .json",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = t.textMuted,
                                    maxLines = 1
                                )
                            }
                        }

                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { showResetAllConfirm = true }
                                .padding(horizontal = 4.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.RestartAlt, null, tint = Palette.danger, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "Reset All Data & Start Fresh",
                                style = MaterialTheme.typography.labelLarge,
                                color = Palette.danger,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(Icons.Rounded.ChevronRight, null, tint = t.textFaint, modifier = Modifier.size(18.dp))
                        }
                    }

                    val footerTextColor = t.textMuted.copy(alpha = 0.80f)
                    val separatorDotColor = t.accentStrong.copy(alpha = if (t.dark) 0.90f else 0.82f)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 18.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Tally $pkgVersion",
                            style = MaterialTheme.typography.labelSmall,
                            color = footerTextColor
                        )
                        Box(
                            Modifier
                                .padding(horizontal = 8.dp)
                                .size(3.5.dp)
                                .clip(CircleShape)
                                .background(separatorDotColor)
                        )
                        Text(
                            "100% offline",
                            style = MaterialTheme.typography.labelSmall,
                            color = footerTextColor
                        )
                        Box(
                            Modifier
                                .padding(horizontal = 8.dp)
                                .size(3.5.dp)
                                .clip(CircleShape)
                                .background(separatorDotColor)
                        )
                        Text(
                            text = "Contact & feedback",
                            style = MaterialTheme.typography.labelSmall,
                            color = footerTextColor,
                            modifier = Modifier
                                .clickable { showContactDialog = true }
                                .padding(bottom = 3.dp)
                                .drawBehind {
                                    val y = size.height + 1.5.dp.toPx()
                                    drawLine(
                                        color = footerTextColor.copy(alpha = 0.72f),
                                        start = Offset(1.dp.toPx(), y),
                                        end = Offset(size.width - 1.dp.toPx(), y),
                                        strokeWidth = 1.5.dp.toPx(),
                                        cap = StrokeCap.Round,
                                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(0.3.dp.toPx(), 3.6.dp.toPx()), 0f)
                                    )
                                }
                        )
                    }
                }
            }
        }
    }

    if (showContactDialog) {
        ContactFeedbackDialog(
            pkgVersion = pkgVersion,
            onShowMessage = onShowMessage,
            onDismiss = { showContactDialog = false }
        )
    }

    if (showExportPickerDialog) {
        AlertDialog(
            onDismissRequest = { showExportPickerDialog = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Backup & Export") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialogOptionRow(
                        icon = Icons.Rounded.FolderZip,
                        title = "Full Backup (.zip)",
                        subtitle = "All accounts, entries + receipt photos",
                        onClick = {
                            showExportPickerDialog = false
                            exportZipLauncher.launch("Tally_Backup_${LocalDate.now()}.zip")
                        }
                    )
                    DialogOptionRow(
                        icon = Icons.Rounded.UploadFile,
                        title = "Lightweight Backup (.json)",
                        subtitle = "Complete data without receipt photos",
                        onClick = {
                            showExportPickerDialog = false
                            exportJsonLauncher.launch("Tally_Backup_${LocalDate.now()}.json")
                        }
                    )
                    DialogOptionRow(
                        icon = Icons.Rounded.TableChart,
                        title = "Spreadsheet (.csv)",
                        subtitle = "Open ledger in Excel or Google Sheets",
                        onClick = {
                            showExportPickerDialog = false
                            exportCsvLauncher.launch("Tally_Ledger_${LocalDate.now()}.csv")
                        }
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showExportPickerDialog = false }) { Text("Close") }
            }
        )
    }

    if (showPrivacyDialog) {
        AlertDialog(
            onDismissRequest = { showPrivacyDialog = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("App Lock & Privacy") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    SettingsToggleRow(
                        icon = Icons.Rounded.VisibilityOff,
                        title = "Privacy Blur on Launch",
                        subtitle = "Start with amounts masked until you tap the eye icon",
                        checked = settings.blurOnStartup,
                        onCheckedChange = { scope.launch { vm.repo.settings.setBlurOnStartup(it) } }
                    )
                    HorizontalDivider(color = t.divider)
                    Text("App Lock", style = MaterialTheme.typography.labelLarge, color = t.textMuted)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            Triple(AppLockMode.NONE, "Off", "Open Tally immediately"),
                            Triple(AppLockMode.PIN, "4-Digit PIN", "Unlock with a private 4-digit PIN"),
                            Triple(AppLockMode.DEVICE_CREDENTIAL, "Biometric / Device Lock", "Fingerprint, face or phone screen lock"),
                        ).forEach { (mode, label, desc) ->
                            val selected = settings.appLockMode == mode
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (selected) t.accentSoft else t.cardAlt)
                                    .border(
                                        1.dp,
                                        if (selected) t.accentStrong.copy(alpha = 0.45f) else Color.Transparent,
                                        RoundedCornerShape(14.dp)
                                    )
                                    .clickable {
                                        when (mode) {
                                            AppLockMode.NONE -> {
                                                if (settings.appLockMode != AppLockMode.NONE) {
                                                    scope.launch { vm.repo.settings.setAppLock(AppLockMode.NONE) }
                                                    onShowMessage("App lock off")
                                                }
                                            }
                                            AppLockMode.PIN -> {
                                                showPinSetupDialog = true
                                            }
                                            AppLockMode.DEVICE_CREDENTIAL -> {
                                                val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                                                if (!km.isDeviceSecure) {
                                                    onShowMessage("Set a phone screen lock first")
                                                } else {
                                                    scope.launch {
                                                        vm.repo.settings.setAppLock(AppLockMode.DEVICE_CREDENTIAL)
                                                        onShowMessage("Biometric lock enabled")
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(label, style = MaterialTheme.typography.titleSmall, color = t.text)
                                    Text(desc, style = MaterialTheme.typography.bodySmall, color = t.textMuted)
                                }
                                if (selected) {
                                    Icon(Icons.Rounded.CheckCircle, null, tint = t.accentStrong, modifier = Modifier.size(19.dp))
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPrivacyDialog = false }) { Text("Done", color = t.accentStrong) }
            }
        )
    }

    if (showRecurringManager) {
        AlertDialog(
            onDismissRequest = { showRecurringManager = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Recurring Reminders", modifier = Modifier.weight(1f))
                    TextButton(onClick = { editingRule = null; showRuleDialog = true }) {
                        Text("+ Add", color = t.accentStrong, fontWeight = FontWeight.SemiBold)
                    }
                }
            },
            text = {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (rules.any { it.active } && !batteryUnrestricted) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Palette.warning.copy(alpha = 0.14f))
                                .clickable {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                    }.onFailure {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                Uri.fromParts("package", context.packageName, null)
                                            )
                                        )
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.BatteryChargingFull, null, tint = Palette.warning, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text("Allow unrestricted background", style = MaterialTheme.typography.labelLarge, color = t.text)
                                Text("Prevents phone battery saver from delaying reminders", style = MaterialTheme.typography.bodySmall, color = t.textMuted)
                            }
                            Icon(Icons.Rounded.ChevronRight, null, tint = t.textMuted, modifier = Modifier.size(18.dp))
                        }
                    }

                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(t.accentSoft)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.NotificationsActive, null, tint = t.accentStrong, modifier = Modifier.size(17.dp))
                        Text(
                            "Reminder alerts only — Tally notifies you around due dates and never auto-logs transactions or changes your balances.",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.text
                        )
                    }

                    if (rules.isEmpty()) {
                        Text(
                            "No recurring reminders yet. Tap + Add to get quiet due-date alerts for bills, SIPs, or salary.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = t.textMuted
                        )
                    } else {
                        rules.forEach { r ->
                            val typeBadge = when (r.entryType) {
                                EntryType.INVEST_BUY -> "📈 SIP"
                                EntryType.INCOME -> "💰 Income"
                                else -> "💸 Bill"
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(t.cardAlt)
                                    .clickable { editingRule = r; showRuleDialog = true }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(r.title, style = MaterialTheme.typography.titleSmall, color = t.text)
                                    Text(
                                        "$typeBadge · ${r.frequency.lowercase().replaceFirstChar { it.uppercase() }} · Next ${Dates.formatDayLabel(r.nextEpochDay)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = t.textMuted
                                    )
                                }
                                if (r.amountMinor > 0L) {
                                    MoneyText(r.amountMinor, style = MaterialTheme.typography.labelLarge, color = t.text)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showRecurringManager = false }) { Text("Done", color = t.accentStrong) }
            }
        )
    }

    if (showLedgerDetailsDialog) {
        val rep = dbReport
        AlertDialog(
            onDismissRequest = { showLedgerDetailsDialog = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("SQLite WAL Ledger") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Palette.income.copy(alpha = 0.14f))
                            .border(1.dp, Palette.income.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Verified, null, tint = Palette.income, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                when {
                                    rep == null || !rep.isIntegrityChecked -> "Tap Re-Verify to check integrity"
                                    rep.verifiedOk -> "100% Verified & Reconciled ✓"
                                    else -> "Integrity issue detected"
                                },
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = t.text
                            )
                            Text(
                                "All balances match deterministic ledger history · $ledgerLastCheckedNote",
                                style = MaterialTheme.typography.bodySmall,
                                color = t.textMuted
                            )
                        }
                    }

                    if (rep != null) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(t.cardAlt)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            LedgerDetailRow(
                                label = "Ledger Entries",
                                value = "${rep.entryCount} ${if (rep.entryCount == 1) "entry" else "entries"} · ${rep.lineItemCount} ${if (rep.lineItemCount == 1) "item" else "items"}"
                            )
                            HorizontalDivider(color = t.divider)
                            LedgerDetailRow(
                                label = "Accounts & Cards",
                                value = "${rep.accountCount} active"
                            )
                            HorizontalDivider(color = t.divider)
                            LedgerDetailRow(
                                label = "Funds & Investments",
                                value = "${rep.fundCount} ${if (rep.fundCount == 1) "fund" else "funds"} · ${rep.investmentCount} ${if (rep.investmentCount == 1) "investment" else "investments"}"
                            )
                            HorizontalDivider(color = t.divider)
                            LedgerDetailRow(
                                label = "Database File (WAL)",
                                value = formatStorageBytes(rep.dbSizeBytes)
                            )
                            HorizontalDivider(color = t.divider)
                            LedgerDetailRow(
                                label = "Receipt Photos",
                                value = "${rep.receiptPhotoCount} WebP · ${formatStorageBytes(rep.receiptBytes)}"
                            )
                            HorizontalDivider(color = t.divider)
                            LedgerDetailRow(
                                label = "Storage Engine",
                                value = "Room SQLite v${rep.schemaVersion} · 100% Offline"
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { showLedgerDetailsDialog = false },
                    colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
                ) { Text("Done", color = Color.White) }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            dbReport = vm.repo.auditAndReconcileDatabase()
                            ledgerLastCheckedNote = "Re-verified just now ✓"
                            onShowMessage("SQLite WAL re-verified ✓")
                        }
                    }
                ) { Text("Re-Verify", color = t.accentStrong) }
            }
        )
    }

    // ---------- Dialogs ----------

    if (showCurrencyDialog) {
        AdaptiveCurrencyDialog(
            current = settings.currencySpec,
            onSave = { newSpec ->
                vm.setCurrencySpec(newSpec)
                showCurrencyDialog = false
            },
            onDismiss = { showCurrencyDialog = false }
        )
    }

    if (showSpendCapDialog) {
        SpendCapEditorDialog(
            useCap = settings.useMonthlySpendCap,
            capMinor = settings.monthlySpendCapMinor,
            onSave = { use, minor ->
                scope.launch { vm.repo.settings.setMonthlyCap(use, minor) }
                showSpendCapDialog = false
            },
            onDismiss = { showSpendCapDialog = false }
        )
    }

    if (showCategoriesManager) {
        val catRows = remember(categories, spec) {
            categories.map { c ->
                val sub = buildString {
                    append(if (c.isEssential) "Essential" else "Lifestyle")
                    c.monthlyBudgetMinor?.takeIf { it > 0L }?.let {
                        append(" · ${MoneyFormat.format(it, spec)}/mo")
                    }
                }
                ReorderableRowItem(
                    id = c.id,
                    emoji = c.emoji,
                    title = c.name,
                    subtitle = sub,
                )
            }
        }
        ReorderableEntityManagerDialog(
            title = "Expense Categories",
            items = catRows,
            onAdd = { editingCategory = null; showCategoryDialog = true },
            onEdit = { id ->
                categories.firstOrNull { it.id == id }?.let {
                    editingCategory = it
                    showCategoryDialog = true
                }
            },
            onReorder = { orderedIds -> vm.reorderCategories(orderedIds) },
            onDismiss = { showCategoriesManager = false }
        )
    }

    if (showStreamsManager) {
        val streamRows = remember(streams) {
            streams.map { st ->
                val steps = TallyRepository.parseSplitBlueprint(st.splitBlueprintJson)
                val sub = if (steps.isEmpty()) {
                    "100% Unallocated"
                } else {
                    "${steps.sumOf { it.percent }}% auto-split (${steps.size} ${if (steps.size == 1) "fund" else "funds"})"
                }
                ReorderableRowItem(
                    id = st.id,
                    emoji = st.emoji,
                    title = st.name,
                    subtitle = sub,
                )
            }
        }
        ReorderableEntityManagerDialog(
            title = "Income Streams",
            items = streamRows,
            onAdd = { editingStream = null; showStreamDialog = true },
            onEdit = { id ->
                streams.firstOrNull { it.id == id }?.let {
                    editingStream = it
                    showStreamDialog = true
                }
            },
            onReorder = { orderedIds -> vm.reorderIncomeStreams(orderedIds) },
            onDismiss = { showStreamsManager = false }
        )
    }

    if (showPinSetupDialog) {
        var pinInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPinSetupDialog = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Set 4-Digit PIN") },
            text = {
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { pinInput = it.filter { ch -> ch.isDigit() }.take(4) },
                    label = { Text("4-digit PIN") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = pinInput.length == 4,
                    onClick = {
                        scope.launch { vm.repo.settings.setAppLock(AppLockMode.PIN, pinInput) }
                        showPinSetupDialog = false
                        onShowMessage("PIN lock enabled")
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
                ) { Text("Enable PIN", color = Color.White) }
            },
            dismissButton = { TextButton(onClick = { showPinSetupDialog = false }) { Text("Cancel") } }
        )
    }

    if (showCategoryDialog) {
        CategoryEditorDialog(
            initial = editingCategory,
            onSave = { vm.saveCategory(it); showCategoryDialog = false },
            onArchive = editingCategory?.let { c -> { vm.archiveCategory(c); showCategoryDialog = false } },
            onDismiss = { showCategoryDialog = false }
        )
    }

    if (showStreamDialog) {
        IncomeStreamDialog(
            initial = editingStream,
            funds = funds,
            onSave = { vm.saveIncomeStream(it); showStreamDialog = false },
            onArchive = editingStream?.let { st -> { vm.archiveIncomeStream(st); showStreamDialog = false } },
            onDismiss = { showStreamDialog = false }
        )
    }

    if (showRuleDialog) {
        RecurringRuleDialog(
            initial = editingRule,
            onSave = {
                onEnsureNotificationPermission()
                vm.saveRecurringRule(it)
                showRuleDialog = false
            },
            onDelete = editingRule?.let { r -> { vm.deleteRecurringRule(r); showRuleDialog = false } },
            onDismiss = { showRuleDialog = false }
        )
    }

    pendingRestoreUri?.let { uri ->
        AlertDialog(
            onDismissRequest = { pendingRestoreUri = null },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Replace Current Data with Backup?") },
            text = {
                Text(
                    "Restoring this backup will overwrite all current accounts, entries, funds, and investments on this phone. Export a backup first if you want to keep your current data.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = t.textMuted
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingRestoreUri = null
                        vm.restoreBackup(uri) { ok, report, msg ->
                            if (ok && report != null) dbReport = report
                            onShowMessage(msg)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.danger)
                ) { Text("Restore Backup", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestoreUri = null }) { Text("Cancel") }
            }
        )
    }

    if (showResetAllConfirm) {
        AlertDialog(
            onDismissRequest = { showResetAllConfirm = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Wipe All Data & Start Fresh?") },
            text = {
                Text(
                    "This permanently deletes every entry, account, card, fund, investment, and receipt photo on this phone and returns you to the initial Setup screen.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = t.textMuted
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showResetAllConfirm = false
                        onResetAllData()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.danger)
                ) { Text("Wipe & Start Fresh", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { showResetAllConfirm = false }) { Text("Cancel") }
            }
        )
    }

    if (showSmsPermissionGuide) {
        AlertDialog(
            onDismissRequest = { showSmsPermissionGuide = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Allow SMS Permission") },
            text = {
                Text(
                    "To detect future bank & UPI alerts offline, grant SMS permission in App Info.\n\nTip for Android 13+: If the SMS permission is greyed out (" +
                        "\"Restricted setting\"), tap the ⋮ menu at the top-right of App Info → \"Allow restricted settings\", then enable SMS and flip the toggle here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = t.textMuted
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showSmsPermissionGuide = false
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)
                        )
                        runCatching { context.startActivity(intent) }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
                ) { Text("Open App Info", color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { showSmsPermissionGuide = false }) { Text("Not Now") }
            }
        )
    }

    if (showMutedSendersDialog) {
        AlertDialog(
            onDismissRequest = { showMutedSendersDialog = false },
            containerColor = t.card,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Muted SMS Senders") },
            text = {
                val sortedSenders = remember(settings.smsMutedSenders) { settings.smsMutedSenders.sorted() }
                if (sortedSenders.isEmpty()) {
                    Text("No muted senders.", style = MaterialTheme.typography.bodyMedium, color = t.textMuted)
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(sortedSenders, key = { it }, contentType = { "muted_sender" }) { core ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(core, style = MaterialTheme.typography.titleSmall, color = t.text)
                                TextButton(onClick = { scope.launch { vm.repo.settings.unmuteSmsSenderCore(core) } }) {
                                    Text("Unmute", color = t.accentStrong)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showMutedSendersDialog = false }) { Text("Done", color = t.accentStrong) }
            }
        )
    }

    backupBusyMessage?.let { busyMsg ->
        Dialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = t.card,
                tonalElevation = 6.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(26.dp),
                        strokeWidth = 2.8.dp,
                        color = t.accentStrong,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(busyMsg, style = MaterialTheme.typography.titleSmall, color = t.text)
                        Text("Please wait…", style = MaterialTheme.typography.bodySmall, color = t.textMuted)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsToggleRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val t = tally
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(t.accentSoft), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = t.accentStrong, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = t.text)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = t.textMuted)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SettingsCompactToggleRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val t = tally
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(t.accentSoft), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = t.accentStrong, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.titleSmall, color = t.text, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SettingsCompactRow(
    icon: ImageVector,
    title: String,
    trailingValue: String,
    onClick: () -> Unit,
) {
    val t = tally
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(t.accentSoft), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = t.accentStrong, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = t.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            trailingValue,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
            color = t.textMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(4.dp))
        Icon(Icons.Rounded.ChevronRight, null, tint = t.textFaint, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun DialogOptionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    val t = tally
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(t.cardAlt)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(t.accentSoft), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = t.accentStrong, modifier = Modifier.size(19.dp))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = t.text)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = t.textMuted)
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = t.textFaint, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun LedgerDetailRow(label: String, value: String) {
    val t = tally
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = t.textMuted)
        Spacer(Modifier.width(12.dp))
        Text(
            value,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = t.text
        )
    }
}

private fun formatStorageBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 KB"
    val kb = bytes / 1024.0
    return if (kb >= 1024.0) {
        String.format(java.util.Locale.US, "%.2f MB", kb / 1024.0)
    } else {
        String.format(java.util.Locale.US, "%.0f KB", kb.coerceAtLeast(1.0))
    }
}

@Composable
fun SpendCapEditorDialog(
    useCap: Boolean,
    capMinor: Long,
    onSave: (Boolean, Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var enabled by remember { mutableStateOf(useCap) }
    var capStr by remember { mutableStateOf(MoneyFormat.formatPlainInput(capMinor, spec)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = { Text("Monthly Budget") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Enable Monthly Budget", style = MaterialTheme.typography.titleSmall, color = t.text)
                        Text("Set a monthly spending limit to track progress", style = MaterialTheme.typography.bodySmall, color = t.textMuted)
                    }
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                if (enabled) {
                    OutlinedTextField(
                        value = capStr,
                        onValueChange = { capStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = { Text("Monthly Budget (${spec.symbol.trim()})") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val minor = MoneyFormat.parseInputToMinor(capStr, spec) ?: capMinor
                    onSave(enabled, minor)
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Save", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

private data class ReorderableRowItem(
    val id: Long,
    val emoji: String,
    val title: String,
    val subtitle: String,
)

@Composable
private fun ReorderableEntityManagerDialog(
    title: String,
    items: List<ReorderableRowItem>,
    onAdd: () -> Unit,
    onEdit: (Long) -> Unit,
    onReorder: (List<Long>) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val haptic = LocalHapticFeedback.current
    val hapticsEnabled = LocalHapticsEnabled.current
    var localItems by remember { mutableStateOf(items) }
    var isDraggingAny by remember { mutableStateOf(false) }

    LaunchedEffect(items, isDraggingAny) {
        if (!isDraggingAny) {
            localItems = items
        }
    }

    val listState = rememberLazyListState()
    val reorderState = rememberReorderableLazyListState(lazyListState = listState) { from, to ->
        val fromIdx = localItems.indexOfFirst { it.id == from.key }
        val toIdx = localItems.indexOfFirst { it.id == to.key }
        if (fromIdx >= 0 && toIdx >= 0 && fromIdx != toIdx) {
            localItems = localItems.toMutableList().apply { add(toIdx, removeAt(fromIdx)) }
            if (hapticsEnabled) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(title, modifier = Modifier.weight(1f))
                TextButton(onClick = onAdd) {
                    Text("+ Add", color = t.accentStrong, fontWeight = FontWeight.SemiBold)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Tap any item to edit · Hold & drag (or grab ≡) to rearrange everywhere in Tally",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted
                )
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 390.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(localItems, key = { it.id }) { item ->
                        ReorderableItem(state = reorderState, key = item.id) { isDragging ->
                            val rowBg = if (isDragging) t.accentSoft else t.cardAlt
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        scaleX = if (isDragging) 1.02f else 1f
                                        scaleY = if (isDragging) 1.02f else 1f
                                    }
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(rowBg)
                                    .then(
                                        if (isDragging) Modifier.border(1.5.dp, t.accentStrong, RoundedCornerShape(18.dp))
                                        else Modifier
                                    )
                                    .clickable { onEdit(item.id) }
                                    .longPressDraggableHandle(
                                        onDragStarted = {
                                            isDraggingAny = true
                                            if (hapticsEnabled) {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            }
                                        },
                                        onDragStopped = {
                                            isDraggingAny = false
                                            onReorder(localItems.map { it.id })
                                        }
                                    )
                                    .padding(start = 12.dp, end = 6.dp, top = 9.dp, bottom = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(t.card),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(item.emoji, fontSize = 17.sp)
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        item.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = t.text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        item.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = t.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Box(
                                    Modifier
                                        .size(36.dp)
                                        .draggableHandle(
                                            onDragStarted = {
                                                isDraggingAny = true
                                                if (hapticsEnabled) {
                                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                }
                                            },
                                            onDragStopped = {
                                                isDraggingAny = false
                                                onReorder(localItems.map { it.id })
                                            }
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Rounded.DragIndicator,
                                        contentDescription = "Drag to reorder",
                                        tint = if (isDragging) t.accentStrong else t.textMuted,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Done", color = Color.White) }
        }
    )
}

@Composable
private fun CompactInsightToggleRow(
    emoji: String,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val t = tally
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(t.accentSoft),
            contentAlignment = Alignment.Center
        ) {
            Text(emoji, fontSize = 15.sp)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = t.text)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = t.textMuted)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun AdaptiveCurrencyDialog(
    current: CurrencySpec,
    onSave: (CurrencySpec) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    var code by remember { mutableStateOf(current.code) }
    var symbol by remember { mutableStateOf(current.symbol) }
    var minorDigits by remember { mutableIntStateOf(current.minorDigits) }
    var grouping by remember { mutableStateOf(current.grouping) }
    var prefix by remember { mutableStateOf(current.symbolPrefix) }

    val safeCode = code.trim().ifBlank { current.code }
    val safeSymbol = symbol.takeIf { it.isNotBlank() } ?: current.symbol
    val previewSpec = CurrencySpec(safeCode, safeCode, safeSymbol, minorDigits, grouping, prefix)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = { Text("Adaptive Currency & Grouping") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CurrencySpec.presets.forEach { p ->
                        SelectChip("${p.symbol.trim()} ${p.code}", code == p.code) {
                            code = p.code
                            symbol = p.symbol
                            minorDigits = p.minorDigits
                            grouping = p.grouping
                            prefix = p.symbolPrefix
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = code,
                        onValueChange = { code = it.uppercase().take(5) },
                        label = { Text("ISO Code") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = symbol,
                        onValueChange = { symbol = it.take(5) },
                        label = { Text("Symbol") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectChip("Indian (1,85,000)", grouping == GroupingStyle.INDIAN) { grouping = GroupingStyle.INDIAN }
                    SelectChip("Standard (185,000)", grouping == GroupingStyle.INTERNATIONAL) { grouping = GroupingStyle.INTERNATIONAL }
                }
                Text(
                    "Live Preview: ${MoneyFormat.format(1_85_000L * previewSpec.scaleFactor, previewSpec)}",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = t.accentStrong
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(previewSpec) },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Apply Instantly", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun CategoryEditorDialog(
    initial: Category?,
    onSave: (Category) -> Unit,
    onArchive: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var emoji by remember { mutableStateOf(initial?.emoji ?: "🍜") }
    var isEssential by remember { mutableStateOf(initial?.isEssential ?: false) }
    var budgetStr by remember {
        mutableStateOf(
            initial?.monthlyBudgetMinor
                ?.takeIf { it > 0L }
                ?.let { MoneyFormat.formatPlainInput(it, spec) }
                .orEmpty()
        )
    }
    var colorIdx by remember { mutableIntStateOf(initial?.colorIndex ?: 3) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (initial == null) "New Category" else "Edit ${initial.name}", modifier = Modifier.weight(1f))
                if (onArchive != null) ConfirmDeleteButton(onConfirmDelete = onArchive)
            }
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = emoji, onValueChange = { emoji = it.take(4) }, label = { Text("Icon") }, singleLine = true, modifier = Modifier.width(68.dp))
                    OutlinedTextField(value = name, onValueChange = { name = it.take(28) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Essential Expense?", style = MaterialTheme.typography.titleSmall, color = t.text)
                        Text("Included in Emergency Fund runway baseline (off = Lifestyle)", style = MaterialTheme.typography.bodySmall, color = t.textMuted)
                    }
                    Switch(checked = isEssential, onCheckedChange = { isEssential = it })
                }
                OutlinedTextField(
                    value = budgetStr,
                    onValueChange = { budgetStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("Optional Monthly Soft Budget (${spec.symbol.trim()})") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (1..6).forEach { idx ->
                        Box(
                            Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(Palette.vivid[idx])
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
                    val clean = name.trim().ifBlank { "Category" }
                    onSave(
                        (initial ?: Category(name = clean)).copy(
                            name = clean,
                            emoji = emoji.ifBlank { "🏷️" },
                            colorIndex = colorIdx,
                            isEssential = isEssential,
                            monthlyBudgetMinor = MoneyFormat.parseInputToMinor(budgetStr, spec)?.takeIf { it > 0L },
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Save", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecurringRuleDialog(
    initial: RecurringRule?,
    onSave: (RecurringRule) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var entryType by remember { mutableStateOf(initial?.entryType ?: EntryType.EXPENSE) }
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var amtStr by remember {
        mutableStateOf(
            initial?.amountMinor
                ?.takeIf { it > 0L }
                ?.let { MoneyFormat.formatPlainInput(it, spec) }
                .orEmpty()
        )
    }
    var freq by remember { mutableStateOf(initial?.frequency ?: "MONTHLY") }
    var nextEpochDay by remember {
        mutableLongStateOf(initial?.nextEpochDay ?: (Dates.todayEpochDay() + 7L))
    }
    var showDatePicker by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (initial == null) "New Reminder" else "Edit ${initial.title}",
                    modifier = Modifier.weight(1f)
                )
                if (onDelete != null) ConfirmDeleteButton(onConfirmDelete = onDelete)
            }
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "Alerts you on the due date · never changes balances",
                    style = MaterialTheme.typography.bodySmall,
                    color = t.textMuted
                )

                // Type Selector: Bill · SIP · Income
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SelectChip("💸 Bill", entryType == EntryType.EXPENSE) { entryType = EntryType.EXPENSE }
                    SelectChip("📈 SIP", entryType == EntryType.INVEST_BUY) { entryType = EntryType.INVEST_BUY }
                    SelectChip("💰 Income", entryType == EntryType.INCOME) { entryType = EntryType.INCOME }
                }

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it.take(36) },
                    label = {
                        Text(
                            when (entryType) {
                                EntryType.INVEST_BUY -> "Title (e.g. Nifty 50 SIP)"
                                EntryType.INCOME -> "Title (e.g. Monthly Salary)"
                                else -> "Title (e.g. Broadband, Rent)"
                            }
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = amtStr,
                    onValueChange = { amtStr = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text("Amount, optional (${spec.symbol.trim()})") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )

                // Next Due Date (Calendar Picker) & Frequency
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(t.cardAlt)
                        .clickable { showDatePicker = true }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("📅 Next due date", style = MaterialTheme.typography.bodySmall, color = t.textMuted, modifier = Modifier.weight(1f))
                    Text(
                        Dates.formatDayLabel(nextEpochDay),
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = t.accentStrong
                    )
                }

                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("MONTHLY", "WEEKLY", "YEARLY").forEach { f ->
                        SelectChip(f.lowercase().replaceFirstChar { it.uppercase() }, freq == f) { freq = f }
                    }
                }
            }
        },
        confirmButton = {
            val parsedAmt = (MoneyFormat.parseInputToMinor(amtStr, spec) ?: 0L).coerceAtLeast(0L)
            val canSave = title.trim().isNotBlank() || parsedAmt > 0L
            Button(
                enabled = canSave,
                onClick = {
                    val fallbackTitle = when (entryType) {
                        EntryType.INVEST_BUY -> "SIP Reminder"
                        EntryType.INCOME -> "Income Reminder"
                        else -> "Bill Reminder"
                    }
                    val cleanTitle = title.trim().ifBlank { fallbackTitle }
                    onSave(
                        (initial ?: RecurringRule(title = cleanTitle, amountMinor = parsedAmt, nextEpochDay = nextEpochDay)).copy(
                            title = cleanTitle,
                            entryType = entryType,
                            amountMinor = parsedAmt,
                            frequency = freq,
                            nextEpochDay = nextEpochDay,
                            accountId = null,
                            targetAccountId = null,
                            categoryId = null,
                            investmentId = null,
                            incomeStreamId = null,
                            virtualFundId = null,
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) { Text("Save Reminder", color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )

    if (showDatePicker) {
        val initialMillis = remember(nextEpochDay) {
            LocalDate.ofEpochDay(nextEpochDay).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { millis ->
                            nextEpochDay = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
                        }
                        showDatePicker = false
                    }
                ) { Text("OK", color = t.accentStrong) }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("Cancel") }
            }
        ) {
            DatePicker(state = pickerState)
        }
    }
}

@Composable
private fun ContactFeedbackDialog(
    pkgVersion: String,
    onShowMessage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val ctx = LocalContext.current
    val deviceInfo = remember(pkgVersion) {
        "Tally $pkgVersion · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}"
    }
    fun openUrl(url: String) {
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            onShowMessage("Couldn't open browser")
        }
    }

    val bugColor = if (t.dark) Color(0xFFFF6B6B) else Color(0xFFE5484D)
    val ideaColor = if (t.dark) Color(0xFFFFA94D) else Color(0xFFE67700)
    val starColor = if (t.dark) Color(0xFFFFD43B) else Color(0xFFD99B00)
    val releaseColor = if (t.dark) Color(0xFF3DD68C) else Color(0xFF189A5E)
    val shareColor = if (t.dark) Color(0xFF66A8FF) else Color(0xFF1C7ED6)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = {
            Column {
                Text("Contact & feedback", style = MaterialTheme.typography.titleLarge, color = t.text)
                Spacer(Modifier.height(2.dp))
                Text("Tally v$pkgVersion · 100% offline", style = MaterialTheme.typography.labelSmall, color = t.accentStrong)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ContactOptionRow(
                    icon = Icons.Rounded.BugReport,
                    iconColor = bugColor,
                    title = "Report a bug",
                    subtitle = "Found something broken or unexpected?"
                ) {
                    onDismiss()
                    val encDevice = Uri.encode(deviceInfo)
                    openUrl("https://github.com/lokiT26/Tally/issues/new?template=bug.yml&title=%5BBug%5D+&device=$encDevice")
                }
                ContactOptionRow(
                    icon = Icons.Rounded.Lightbulb,
                    iconColor = ideaColor,
                    title = "Suggest an idea",
                    subtitle = "Share a feature request or feedback"
                ) {
                    onDismiss()
                    openUrl("https://github.com/lokiT26/Tally/issues/new?template=idea.yml&title=%5BIdea%5D+")
                }
                ContactOptionRow(
                    icon = Icons.Rounded.Star,
                    iconColor = starColor,
                    title = "Star Tally on GitHub",
                    subtitle = "Help others discover Tally"
                ) {
                    onDismiss()
                    openUrl("https://github.com/lokiT26/Tally")
                }
                ContactOptionRow(
                    icon = Icons.Rounded.NewReleases,
                    iconColor = releaseColor,
                    title = "Releases & updates",
                    subtitle = "Current: v$pkgVersion · Check latest APK"
                ) {
                    onDismiss()
                    openUrl("https://github.com/lokiT26/Tally/releases/latest")
                }
                ContactOptionRow(
                    icon = Icons.Rounded.Share,
                    iconColor = shareColor,
                    title = "Share Tally",
                    subtitle = "Send download link to a friend"
                ) {
                    onDismiss()
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(
                            Intent.EXTRA_TEXT,
                            "Check out Tally — a calm, minimal, 100% offline Personal Finance app for Android: https://github.com/lokiT26/Tally"
                        )
                    }
                    runCatching { ctx.startActivity(Intent.createChooser(shareIntent, "Share Tally")) }
                        .onFailure { onShowMessage("Couldn't open share menu") }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    "Note: A GitHub account is required to submit issues, ideas, or star the repo (downloading updates from Releases does not require an account).",
                    style = MaterialTheme.typography.labelSmall,
                    color = t.textMuted,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun ContactOptionRow(
    icon: ImageVector,
    iconColor: Color,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    val t = tally
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(t.cardAlt)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(iconColor.copy(alpha = if (t.dark) 0.18f else 0.13f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, tint = iconColor, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = t.text)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = t.textMuted)
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = t.textFaint, modifier = Modifier.size(18.dp))
    }
}
