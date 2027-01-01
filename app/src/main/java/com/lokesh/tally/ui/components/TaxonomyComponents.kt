package com.lokesh.tally.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lokesh.tally.data.AccountKind
import com.lokesh.tally.data.AssetClass
import com.lokesh.tally.data.EntryType
import com.lokesh.tally.ui.theme.LocalCurrencySpec
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.MoneyFormat
import kotlin.math.pow

/**
 * Unified 4-group top-level taxonomy shared across QuickLogSheet, SmsReviewSheet,
 * and StatementReviewSheet (without merging their distinct sheet state machines).
 */
enum class TaxonomyGroup(
    val label: String,
    val shortLabel: String,
) {
    EXPENSE("💸 Expense", "Expense"),
    INCOME("💰 Income", "Income"),
    TRANSFER("⇄ Transfer", "Transfer"),
    INVEST("📈 Invest", "Invest"),
    ;

    companion object {
        fun fromEntryType(type: String): TaxonomyGroup = when (type) {
            EntryType.INCOME -> INCOME
            EntryType.ACCOUNT_TRANSFER,
            EntryType.CARD_BILL_PAYMENT,
            EntryType.FUND_ALLOCATION,
            EntryType.FUND_RELEASE,
            EntryType.IOU_LEND,
            EntryType.IOU_BORROW,
            EntryType.IOU_SETTLE_IN,
            EntryType.IOU_SETTLE_OUT,
            -> TRANSFER
            EntryType.INVEST_BUY, EntryType.INVEST_SELL -> INVEST
            else -> EXPENSE
        }
    }
}

object TaxonomyLabels {
    const val LOAN_EMI = "📆 Loan EMI"
    const val REFUND = "↩️ Refund"
    const val ACCOUNT_TRANSFER = "⇄ Account Transfer"
    const val CARD_BILL = "💳 Card Bill"
    const val GOT_PAID_BACK = "↙ Got Paid Back"
    const val LENT_TO = "↗ Lent to"
    const val I_BORROWED = "↙ I Borrowed"
    const val I_REPAID = "↗ I Repaid"
    const val INVEST_BUY = "📈 Invest / SIP"
    const val INVEST_SELL = "↩️ Withdraw"
}

@Composable
fun TaxonomySegmentedStrip(
    selected: TaxonomyGroup,
    onSelect: (TaxonomyGroup) -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = tally
    Row(
        modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(50))
            .background(t.cardAlt)
            .padding(4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        TaxonomyGroup.entries.forEach { group ->
            val isSelected = selected == group
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(50))
                    .background(if (isSelected) t.accentStrong else Color.Transparent)
                    .clickable {
                        if (!isSelected) onSelect(group)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    group.shortLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isSelected) (if (t.dark) Color(0xFF121214) else Color.White) else t.textMuted,
                )
            }
        }
    }
}

@Composable
fun TaxonomyChipStrip(
    selected: TaxonomyGroup,
    onSelect: (TaxonomyGroup) -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = tally
    Row(
        modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        TaxonomyGroup.entries.forEach { group ->
            val isSelected = selected == group
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (isSelected) t.accentStrong.copy(alpha = 0.16f) else t.cardAlt)
                    .border(
                        1.dp,
                        if (isSelected) t.accentStrong else t.divider,
                        RoundedCornerShape(50),
                    )
                    .clickable { onSelect(group) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(
                    group.label,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                    ),
                    color = if (isSelected) t.accentStrong else t.textMuted,
                )
            }
        }
    }
}

@Composable
fun InlineCreatePersonDialog(
    title: String = "Add Person",
    fieldLabel: String = "Name",
    confirmLabel: String = "Add & Link",
    maxLength: Int = 30,
    onConfirm: (name: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(26.dp),
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(maxLength) },
                label = { Text(fieldLabel) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                enabled = name.trim().isNotEmpty(),
                onClick = {
                    val clean = name.trim()
                    if (clean.isNotEmpty()) onConfirm(clean)
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong),
            ) {
                Text(confirmLabel, color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun InlineCreateCategoryDialog(
    title: String = "New Expense Category",
    confirmLabel: String = "Create & Use",
    onConfirm: (name: String, emoji: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    var catName by remember { mutableStateOf("") }
    var catEmoji by remember { mutableStateOf("🏷️") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(28.dp),
        title = { Text(title) },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = catEmoji,
                    onValueChange = { catEmoji = it.take(2) },
                    label = { Text("Icon") },
                    singleLine = true,
                    modifier = Modifier.width(68.dp),
                )
                OutlinedTextField(
                    value = catName,
                    onValueChange = { catName = it },
                    label = { Text("Category name") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                    modifier = Modifier.weight(1f),
                )
            }
        },
        confirmButton = {
            Button(
                enabled = catName.isNotBlank(),
                onClick = { onConfirm(catName.trim(), catEmoji.ifBlank { "🏷️" }) },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong),
            ) {
                Text(confirmLabel, color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun InlineCreateInvestmentDialog(
    initialName: String = "",
    subtitle: String? = null,
    showAssetClassPicker: Boolean = true,
    nameLabel: String = "Bucket name",
    principalLabel: String = "Existing invested principal (optional)",
    confirmLabel: String = "Add & Link",
    allowBlankNameFallback: Boolean = false,
    onConfirm: (name: String, assetClass: String, emoji: String, existingPrincipalMinor: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    var assetClass by remember(initialName) { mutableStateOf(AssetClass.MUTUAL_FUND) }
    var emoji by remember(initialName) { mutableStateOf(AssetClass.defaultEmoji(AssetClass.MUTUAL_FUND)) }
    var name by remember(initialName) { mutableStateOf(initialName) }
    var principalInput by remember(initialName) { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(26.dp),
        title = {
            Text(
                "Add Investment Bucket",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = t.text,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted,
                    )
                }
                if (showAssetClassPicker) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                                        RoundedCornerShape(50),
                                    )
                                    .clickable {
                                        assetClass = ac
                                        emoji = AssetClass.defaultEmoji(ac)
                                    }
                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    AssetClass.label(ac),
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    ),
                                    color = if (selected) t.accentStrong else t.textMuted,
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
                            modifier = Modifier.width(68.dp),
                        )
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it.take(36) },
                            label = { Text(nameLabel) },
                            placeholder = { Text("e.g. Parag Parikh SIP") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f),
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(nameLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = principalInput,
                    onValueChange = { principalInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                    label = { Text(principalLabel) },
                    placeholder = { Text("0") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                enabled = allowBlankNameFallback || name.isNotBlank(),
                onClick = {
                    val minor = MoneyFormat.parseInputToMinor(principalInput, spec) ?: 0L
                    onConfirm(
                        name.trim().ifBlank { AssetClass.label(assetClass) },
                        assetClass,
                        emoji.ifBlank { AssetClass.defaultEmoji(assetClass) },
                        minor,
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong),
            ) {
                Text(confirmLabel, color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun InlineCreateAccountDialog(
    initialKind: String,
    initialName: String = "",
    initialLast4: String = "",
    allowKindPicker: Boolean = false,
    subtitle: String? = null,
    suggestedPreTxnOpeningMinor: Long? = null,
    latestSmsAvlMinor: Long? = null,
    suggestedCardLimitMinor: Long? = null,
    confirmLabel: String = "Add & Link",
    allowBlankNameFallback: Boolean = false,
    onConfirm: (name: String, kind: String, last4: String, openingOrLimitMinor: Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val t = tally
    val spec = LocalCurrencySpec.current
    val prefillOpeningStr = remember(initialKind, suggestedPreTxnOpeningMinor, spec) {
        if (
            allowKindPicker &&
            initialKind != AccountKind.CREDIT_CARD &&
            suggestedPreTxnOpeningMinor != null &&
            suggestedPreTxnOpeningMinor >= 0L
        ) {
            MoneyFormat.formatPlainInput(suggestedPreTxnOpeningMinor, spec)
        } else {
            ""
        }
    }
    var kind by remember(initialKind, initialName, initialLast4) { mutableStateOf(initialKind) }
    var name by remember(initialKind, initialName, initialLast4) { mutableStateOf(initialName) }
    var last4 by remember(initialKind, initialName, initialLast4) { mutableStateOf(initialLast4) }
    var amountInput by remember(initialKind, initialName, initialLast4, prefillOpeningStr) { mutableStateOf(prefillOpeningStr) }

    val isCard = kind == AccountKind.CREDIT_CARD
    val title = when {
        allowKindPicker -> if (isCard) "Add Credit Card" else "Add Bank / Wallet"
        isCard -> "Add Credit Card"
        else -> "Add Bank Account"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = t.card,
        shape = RoundedCornerShape(26.dp),
        title = {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = t.text,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = t.textMuted,
                    )
                }
                if (allowKindPicker) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                                        RoundedCornerShape(50),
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
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    kLabel,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    ),
                                    color = if (selected) t.accentStrong else t.textMuted,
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
                            modifier = Modifier.weight(1.35f),
                        )
                        OutlinedTextField(
                            value = last4,
                            onValueChange = { last4 = it.filter { ch -> ch.isDigit() }.take(4) },
                            label = { Text("Last 4") },
                            placeholder = { Text("1234") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(0.85f),
                        )
                    }
                    OutlinedTextField(
                        value = amountInput,
                        onValueChange = { amountInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                        label = {
                            Text(
                                if (isCard) "Credit limit (${spec.symbol.trim()}, optional)"
                                else "Balance before this SMS (${spec.symbol.trim()}, optional)",
                            )
                        },
                        placeholder = { Text("0") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (!isCard && suggestedPreTxnOpeningMinor != null && suggestedPreTxnOpeningMinor >= 0L) {
                        val plainStr = MoneyFormat.formatPlainInput(suggestedPreTxnOpeningMinor, spec)
                        val avlNote = latestSmsAvlMinor?.let { " → ${fmtMoney(it)} after confirm" }.orEmpty()
                        Text(
                            if (amountInput == plainStr) {
                                "Auto-filled from SMS Avl Bal (${fmtMoney(suggestedPreTxnOpeningMinor)} before SMS$avlNote)"
                            } else {
                                "Tap to restore ${fmtMoney(suggestedPreTxnOpeningMinor)} from SMS$avlNote"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = t.accentStrong,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { amountInput = plainStr }
                                .padding(vertical = 2.dp),
                        )
                    } else if (isCard && suggestedCardLimitMinor != null && suggestedCardLimitMinor > 0L) {
                        val divisor = 10.0.pow(spec.minorDigits.toDouble()).toLong().coerceAtLeast(1L)
                        val plainStr = (suggestedCardLimitMinor / divisor).toString()
                        Text(
                            "SMS reported available limit: ${fmtMoney(suggestedCardLimitMinor)} (tap to use)",
                            style = MaterialTheme.typography.labelSmall,
                            color = t.accentStrong,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { amountInput = plainStr }
                                .padding(vertical = 2.dp),
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(if (isCard) "Card name (e.g. HDFC Millennia)" else "Bank name (e.g. SBI Savings)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = last4,
                            onValueChange = { last4 = it.filter { ch -> ch.isDigit() }.take(4) },
                            label = { Text("Last 4 (opt)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(0.9f),
                        )
                        OutlinedTextField(
                            value = amountInput,
                            onValueChange = { amountInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                            label = { Text(if (isCard) "Limit (${spec.symbol.trim()})" else "Balance (${spec.symbol.trim()})") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1.2f),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = allowBlankNameFallback || name.isNotBlank(),
                onClick = {
                    val minor = MoneyFormat.parseInputToMinor(amountInput, spec) ?: 0L
                    onConfirm(
                        name.trim().ifBlank { if (isCard) "Credit Card" else "Bank Account" },
                        kind,
                        last4,
                        minor,
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong),
            ) {
                Text(confirmLabel, color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
