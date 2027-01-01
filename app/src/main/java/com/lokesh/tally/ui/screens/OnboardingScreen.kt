package com.lokesh.tally.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.lokesh.tally.ui.components.AmbientBackground
import com.lokesh.tally.ui.theme.LocalCurrencySpec
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.CurrencySpec
import com.lokesh.tally.util.MoneyFormat

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnboardingScreen(
    initialUserName: String = "",
    isSubmitting: Boolean = false,
    onExploreSample: (userName: String, enableSms: Boolean) -> Unit,
    onSkipForNow: (userName: String, spec: CurrencySpec, enableSms: Boolean) -> Unit,
    onCompleteSetup: (
        userName: String,
        spec: CurrencySpec,
        bankName: String,
        bankBalMinor: Long,
        bankLast4: String,
        hasManualBank: Boolean,
        monthlyCapMinor: Long,
        useCap: Boolean,
        enableSms: Boolean,
    ) -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    val context = LocalContext.current

    var userName by remember { mutableStateOf(initialUserName) }
    var bankName by remember { mutableStateOf("") }
    var bankLast4 by remember { mutableStateOf("") }
    var bankBalanceInput by remember { mutableStateOf("") }
    var useMonthlyCap by remember { mutableStateOf(false) }
    var monthlyCapInput by remember { mutableStateOf("30000") }
    var budgetRowExpanded by remember { mutableStateOf(false) }
    var manualZoneExpandedWhenSmsOn by remember { mutableStateOf(false) }
    var enableSmsAssistant by remember { mutableStateOf(false) }
    var smsPermDeniedHint by remember { mutableStateOf(false) }

    val smsPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val readGranted = grants[Manifest.permission.READ_SMS] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        val receiveGranted = grants[Manifest.permission.RECEIVE_SMS] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        val granted = readGranted && receiveGranted
        enableSmsAssistant = granted
        smsPermDeniedHint = !granted
    }

    val hasManualBankInput = bankName.isNotBlank() || bankLast4.isNotBlank() || bankBalanceInput.isNotBlank()
    val showManualFields = !enableSmsAssistant || manualZoneExpandedWhenSmsOn || hasManualBankInput || useMonthlyCap

    AmbientBackground {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp)
        ) {
            // Top bar: Brand Badge on left + "Skip for now" aligned horizontally on right
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Box(
                    Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(17.dp))
                        .background(Brush.linearGradient(listOf(t.accentStrong, t.accent.partner))),
                    contentAlignment = Alignment.Center
                ) {
                    Text(spec.symbol.trim(), color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold)
                }

                TextButton(
                    enabled = !isSubmitting,
                    onClick = { onSkipForNow(userName, spec, enableSmsAssistant) },
                    shape = RoundedCornerShape(50),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        "Skip for now",
                        style = MaterialTheme.typography.labelLarge,
                        color = t.textMuted
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            Text("Welcome to Tally", style = MaterialTheme.typography.headlineLarge, color = t.text)
            Spacer(Modifier.height(6.dp))
            Text(
                "Calm, minimalist money tracking. Zero internet permission, zero background surprises — nothing is ever saved without your confirmation.",
                style = MaterialTheme.typography.bodyMedium,
                color = t.textMuted
            )
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf("🔒 100% Offline", "⚡ 3-Sec Log", "✓ User-Confirmed").forEach { pill ->
                    Text(
                        text = pill,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = t.textMuted,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(t.card)
                            .border(1.dp, t.divider, RoundedCornerShape(50))
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            // Decision Step 1: Compact Sample Data Strip (Always accessible)
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(t.accentSoft)
                    .border(1.dp, t.accentStrong.copy(alpha = 0.24f), RoundedCornerShape(20.dp))
                    .clickable(enabled = !isSubmitting) { onExploreSample(userName, enableSmsAssistant) }
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = t.accentStrong,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "Just exploring? Try Sample Data",
                        style = MaterialTheme.typography.titleSmall,
                        color = t.text
                    )
                    Text(
                        "Preview demo entries & insights first — 1 tap clears everything back to Setup.",
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted
                    )
                }
                Icon(
                    Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = t.accentStrong,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(Modifier.height(16.dp))

            // Decision Step 2: Single Unified Calm Setup Card (Subtle Two-Zone Differentiation)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(26.dp))
                    .background(t.card)
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                OutlinedTextField(
                    value = userName,
                    onValueChange = { userName = it.take(30) },
                    label = { Text("Your name (optional)") },
                    placeholder = { Text("e.g. Aarav") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                    modifier = Modifier.fillMaxWidth()
                )

                // Zone 1: Recommended Zero-Setup SMS Auto-Detection
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(t.accentSoft.copy(alpha = if (t.dark) 0.72f else 0.85f))
                        .border(
                            width = 1.dp,
                            color = if (enableSmsAssistant) t.accentStrong.copy(alpha = 0.55f) else t.accentStrong.copy(alpha = 0.22f),
                            shape = RoundedCornerShape(20.dp)
                        )
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // Own micro-header row so "Recommended" never wraps or splits across lines
                    Text(
                        text = "✨ Recommended",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = t.accentStrong,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(t.card.copy(alpha = 0.86f))
                            .padding(horizontal = 9.dp, vertical = 3.dp)
                    )

                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "💬 Zero-Setup via SMS",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = t.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = enableSmsAssistant,
                            onCheckedChange = { wantOn ->
                                smsPermDeniedHint = false
                                if (!wantOn) {
                                    enableSmsAssistant = false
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
                                        enableSmsAssistant = true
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
                    }

                    Text(
                        text = "The only way to save you from typing every bank, UPI & card spend by hand. Tally ignores personal texts & OTPs — only future transaction alerts are checked, always confirmed by you, and you can still log manually anytime.",
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted
                    )

                    AnimatedVisibility(visible = smsPermDeniedHint) {
                        Text(
                            "SMS permission wasn't granted. You can enable it anytime in Settings → Optional & Advanced.",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted
                        )
                    }
                }

                // Subtle inline divider between Recommended SMS zone and Manual zone
                if (!enableSmsAssistant || showManualFields) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        HorizontalDivider(modifier = Modifier.weight(1f), color = t.divider)
                        Text(
                            if (enableSmsAssistant) "optional manual details" else "or without SMS permission",
                            style = MaterialTheme.typography.labelSmall,
                            color = t.textFaint
                        )
                        HorizontalDivider(modifier = Modifier.weight(1f), color = t.divider)
                    }
                } else {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { manualZoneExpandedWhenSmsOn = true }
                            .padding(vertical = 4.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "Manual bank & monthly budget (optional)",
                            style = MaterialTheme.typography.labelMedium,
                            color = t.textMuted
                        )
                        Icon(
                            Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "Expand manual setup",
                            tint = t.textMuted,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                // Zone 2: Manual Bank Setup + Collapsed Monthly Budget Row
                AnimatedVisibility(visible = showManualFields) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (!enableSmsAssistant) {
                            Text(
                                "Prefer not to grant SMS access? Add your bank below and type transactions yourself — you can still turn SMS on later anytime.",
                                style = MaterialTheme.typography.bodySmall,
                                color = t.textMuted
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "🏦 Main Bank Account (optional)",
                                style = MaterialTheme.typography.titleSmall,
                                color = t.text
                            )
                            if (enableSmsAssistant && !hasManualBankInput && !useMonthlyCap) {
                                Text(
                                    "Hide",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = t.textMuted,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { manualZoneExpandedWhenSmsOn = false }
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = bankName,
                                onValueChange = { bankName = it.take(30) },
                                label = { Text("Bank name") },
                                placeholder = { Text("HDFC / SBI / BoM") },
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1.35f)
                            )
                            OutlinedTextField(
                                value = bankLast4,
                                onValueChange = { bankLast4 = it.filter { ch -> ch.isDigit() }.take(4) },
                                label = { Text("Last 4 digits") },
                                placeholder = { Text("1234") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(0.85f)
                            )
                        }
                        OutlinedTextField(
                            value = bankBalanceInput,
                            onValueChange = { bankBalanceInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                            label = { Text("Current balance (${spec.symbol.trim()})") },
                            placeholder = { Text("0") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth()
                        )

                        // Collapsed Monthly Spending Budget Row
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(t.cardAlt.copy(alpha = 0.65f))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { budgetRowExpanded = !budgetRowExpanded },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "🎯 Monthly Spending Budget (optional)",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = t.text
                                    )
                                    val capPreviewMinor = MoneyFormat.parseInputToMinor(monthlyCapInput, spec) ?: 30_000_00L
                                    Text(
                                        if (useMonthlyCap) "Enabled · ${MoneyFormat.format(capPreviewMinor, spec)}/month"
                                        else "Off by default · Tap to set a monthly spend cap",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (useMonthlyCap) t.accentStrong else t.textMuted
                                    )
                                }
                                Icon(
                                    if (budgetRowExpanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = "Toggle monthly budget setup",
                                    tint = t.textMuted,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            AnimatedVisibility(visible = budgetRowExpanded) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            "Enable Monthly Spending Budget",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = t.textMuted,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Switch(
                                            checked = useMonthlyCap,
                                            onCheckedChange = { useMonthlyCap = it }
                                        )
                                    }
                                    AnimatedVisibility(visible = useMonthlyCap) {
                                        OutlinedTextField(
                                            value = monthlyCapInput,
                                            onValueChange = { monthlyCapInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                                            label = { Text("Monthly budget (${spec.symbol.trim()})") },
                                            placeholder = { Text("30000") },
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))

            // Primary Action
            Button(
                enabled = !isSubmitting,
                onClick = {
                    onCompleteSetup(
                        userName,
                        spec,
                        bankName.trim().ifBlank { "Primary Bank" },
                        MoneyFormat.parseInputToMinor(bankBalanceInput, spec) ?: 0L,
                        bankLast4,
                        hasManualBankInput,
                        MoneyFormat.parseInputToMinor(monthlyCapInput, spec) ?: 30_000_00L,
                        useMonthlyCap,
                        enableSmsAssistant,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
            ) {
                if (isSubmitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.4.dp,
                        color = if (t.dark) Color(0xFF121214) else Color.White,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "Setting up…",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (t.dark) Color(0xFF121214) else Color.White
                    )
                } else {
                    Icon(
                        Icons.Rounded.Check,
                        null,
                        tint = if (t.dark) Color(0xFF121214) else Color.White
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Get Started",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (t.dark) Color(0xFF121214) else Color.White
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
        }
    }
}
