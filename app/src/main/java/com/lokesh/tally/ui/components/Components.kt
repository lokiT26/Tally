package com.lokesh.tally.ui.components

import android.app.KeyguardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lokesh.tally.data.*
import com.lokesh.tally.ui.theme.LocalCurrencySpec
import com.lokesh.tally.ui.theme.LocalHapticsEnabled
import com.lokesh.tally.ui.theme.LocalPrivacyBlur
import com.lokesh.tally.ui.theme.Palette
import com.lokesh.tally.ui.theme.tally
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.MoneyFormat
import com.lokesh.tally.util.ReceiptStorage
import com.lokesh.tally.util.TitleTagParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

@Composable
fun tallyMainTabPadding(isFullScreenOverlay: Boolean = false): PaddingValues {
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val extraBottom = if (isFullScreenOverlay) 28.dp else 112.dp
    return PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = navBottom + extraBottom)
}

@Composable
fun AmbientBackground(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val t = tally
    Box(
        modifier
            .fillMaxSize()
            .background(t.bg)
            .drawBehind {
                drawCircle(
                    Brush.radialGradient(listOf(t.blobA, Color.Transparent), center = Offset(size.width * 0.08f, size.height * 0.02f), radius = size.width * 0.88f),
                    radius = size.width * 0.88f,
                    center = Offset(size.width * 0.08f, size.height * 0.02f)
                )
                drawCircle(
                    Brush.radialGradient(listOf(t.blobB, Color.Transparent), center = Offset(size.width * 0.96f, size.height * 0.14f), radius = size.width * 0.72f),
                    radius = size.width * 0.72f,
                    center = Offset(size.width * 0.96f, size.height * 0.14f)
                )
                drawCircle(
                    Brush.radialGradient(listOf(t.blobA.copy(alpha = t.blobA.alpha * 0.5f), Color.Transparent), center = Offset(size.width * 0.25f, size.height * 0.98f), radius = size.width * 0.78f),
                    radius = size.width * 0.78f,
                    center = Offset(size.width * 0.25f, size.height * 0.98f)
                )
            },
        content = content
    )
}

fun Modifier.glass(
    shape: Shape,
    fill: Color,
    border: Color,
    dark: Boolean,
    elevation: Dp = 18.dp,
): Modifier = this
    .shadow(
        elevation,
        shape,
        ambientColor = Color.Black.copy(alpha = if (dark) 0.50f else 0.10f),
        spotColor = Color.Black.copy(alpha = if (dark) 0.60f else 0.14f)
    )
    .clip(shape)
    .background(fill)
    .background(Brush.verticalGradient(listOf(Color.White.copy(alpha = if (dark) 0.06f else 0.55f), Color.Transparent)))
    .border(1.dp, Brush.verticalGradient(listOf(border, border.copy(alpha = border.alpha * 0.2f))), shape)

@OptIn(ExperimentalFoundationApi::class)
fun Modifier.bouncyClick(
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.96f else 1f, spring(dampingRatio = 0.55f, stiffness = 600f), label = "scale")
    this
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .combinedClickable(interactionSource = src, indication = null, onClick = onClick, onLongClick = onLongClick)
}

@Composable
fun fmtMoney(
    amountMinor: Long,
    showPlus: Boolean = false,
    compact: Boolean = false,
    ignorePrivacy: Boolean = false,
): String {
    val spec = LocalCurrencySpec.current
    val blurred = LocalPrivacyBlur.current && !ignorePrivacy
    return if (compact) {
        MoneyFormat.formatCompact(amountMinor, spec, masked = blurred)
    } else {
        MoneyFormat.format(amountMinor, spec, showPlus = showPlus, masked = blurred)
    }
}

@Composable
fun MoneyText(
    amountMinor: Long,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.titleMedium,
    color: Color = tally.text,
    showPlus: Boolean = false,
    compact: Boolean = false,
) {
    val spec = LocalCurrencySpec.current
    val blurred = LocalPrivacyBlur.current
    val useRealBlur = blurred && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val rendered = if (compact) {
        MoneyFormat.formatCompact(amountMinor, spec, masked = blurred && !useRealBlur)
    } else {
        MoneyFormat.format(amountMinor, spec, showPlus = showPlus, masked = blurred && !useRealBlur)
    }
    Text(
        text = rendered,
        style = style,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = if (useRealBlur) modifier.blur(9.dp) else modifier,
    )
}

@Composable
fun ProgressRing(
    progress: Float,
    modifier: Modifier = Modifier,
    stroke: Dp = 10.dp,
    track: Color,
    colors: List<Color>,
) {
    val animated by animateFloatAsState(progress.coerceIn(0f, 1f), spring(dampingRatio = 0.82f, stiffness = 70f), label = "ring")
    Canvas(modifier) {
        val s = stroke.toPx()
        val arcSize = Size(size.width - s, size.height - s)
        val tl = Offset(s / 2, s / 2)
        drawArc(track, 0f, 360f, false, tl, arcSize, style = Stroke(s, cap = StrokeCap.Round))
        if (animated > 0.005f) {
            rotate(-90f) {
                drawArc(
                    Brush.sweepGradient(colors + colors.first()),
                    0f,
                    360f * animated,
                    false,
                    tl,
                    arcSize,
                    style = Stroke(s, cap = StrokeCap.Round)
                )
            }
        }
    }
}

@Composable
fun MetaChip(
    text: String,
    icon: ImageVector? = null,
    tint: Color = tally.textMuted,
    bg: Color = tally.cardAlt,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 3.5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(12.dp))
            if (text.isNotEmpty()) Spacer(Modifier.width(3.dp))
        }
        if (text.isNotEmpty()) {
            Text(text, style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp), color = tint, maxLines = 1)
        }
    }
}

@Composable
fun SectionHeader(
    title: String,
    count: Int? = null,
    color: Color = tally.textMuted,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp, top = 18.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            title.uppercase(),
            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.3.sp, fontWeight = FontWeight.Bold),
            color = color
        )
        if (count != null) {
            Spacer(Modifier.width(7.dp))
            Text("· $count", style = MaterialTheme.typography.labelSmall, color = tally.textFaint)
        }
        Spacer(Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
fun SelectChip(
    text: String,
    selected: Boolean,
    color: Color = tally.accentStrong,
    leading: String? = null,
    onClick: () -> Unit,
) {
    val t = tally
    val bg by animateColorAsState(if (selected) color else t.card, label = "chipBg")
    val fg by animateColorAsState(if (selected) (if (t.dark) Color(0xFF121214) else Color.White) else t.text, label = "chipFg")
    Row(
        Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(50))
            .background(bg)
            .border(1.dp, if (selected) Color.Transparent else t.divider, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 15.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leading != null) {
            Text(leading, fontSize = 13.sp, lineHeight = 16.sp)
            Spacer(Modifier.width(6.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge, color = fg, maxLines = 1)
    }
}

@Composable
fun IconBubble(
    icon: ImageVector,
    onClick: () -> Unit,
    tint: Color = tally.text,
    bg: Color = tally.card,
    size: Dp = 44.dp,
    activeBadge: Boolean = false,
) {
    val t = tally
    Box(
        Modifier
            .size(size)
            .shadow(6.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.05f), spotColor = Color.Black.copy(alpha = 0.08f))
            .clip(CircleShape)
            .background(if (activeBadge) t.accentSoft else bg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, null, tint = if (activeBadge) t.accentStrong else tint, modifier = Modifier.size(size * 0.48f))
    }
}

@Composable
fun ConfirmDeleteButton(
    onConfirmDelete: () -> Unit,
    modifier: Modifier = Modifier,
    iconTint: Color = Palette.danger,
) {
    val haptic = LocalHapticFeedback.current
    val hapticsOn = LocalHapticsEnabled.current
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(3500)
            armed = false
        }
    }
    Row(
        modifier
            .clip(RoundedCornerShape(50))
            .background(if (armed) Palette.danger else Color.Transparent)
            .clickable {
                if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                if (armed) {
                    armed = false
                    onConfirmDelete()
                } else {
                    armed = true
                }
            }
            .padding(horizontal = if (armed) 14.dp else 8.dp, vertical = 8.dp)
            .animateContentSize(spring(dampingRatio = 0.75f, stiffness = 550f)),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.DeleteOutline, "Delete", tint = if (armed) Color.White else iconTint, modifier = Modifier.size(20.dp))
        if (armed) {
            Spacer(Modifier.width(6.dp))
            Text("Tap to delete", style = MaterialTheme.typography.labelLarge, color = Color.White)
        }
    }
}

@Composable
fun EmptyState(emoji: String, title: String, subtitle: String, modifier: Modifier = Modifier) {
    val t = tally
    val inf = rememberInfiniteTransition(label = "float")
    val dy by inf.animateFloat(-5f, 5f, infiniteRepeatable(tween(1900, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "dy")
    Column(
        modifier
            .fillMaxWidth()
            .padding(vertical = 42.dp, horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .size(88.dp)
                .graphicsLayer { translationY = dy }
                .clip(CircleShape)
                .background(t.accentSoft),
            contentAlignment = Alignment.Center
        ) {
            Text(emoji, fontSize = 38.sp)
        }
        Spacer(Modifier.height(14.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, color = t.text, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = t.textMuted, textAlign = TextAlign.Center)
    }
}

@Composable
fun SwipeableEntryCard(
    item: EntryWithItems,
    accountsById: Map<Long, Account>,
    categoriesById: Map<Long, Category>,
    streamsById: Map<Long, IncomeStream>,
    fundsById: Map<Long, VirtualFund>,
    investmentsById: Map<Long, Investment>,
    peopleById: Map<Long, Person>,
    timelinesById: Map<Long, TimelineEvent> = emptyMap(),
    knownPeopleLower: Set<String> = emptySet(),
    showDateChip: Boolean = false,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onPreviewReceipt: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val hapticsOn = LocalHapticsEnabled.current
    val scope = rememberCoroutineScope()
    val deleteRevealPx = with(density) { -122.dp.toPx() }
    val maxLeftPx = with(density) { -152.dp.toPx() }

    val offsetX = remember(item.entry.id) { Animatable(0f) }
    var deleteRevealed by remember(item.entry.id) { mutableStateOf(false) }

    val dragState = rememberDraggableState { delta ->
        val next = (offsetX.value + delta).coerceIn(maxLeftPx, 0f)
        scope.launch { offsetX.snapTo(next) }
    }

    val showDeleteBg by remember(item.entry.id) { derivedStateOf { offsetX.value < -2f } }

    Box(modifier.fillMaxWidth()) {
        if (showDeleteBg) {
            val dx = offsetX.value
            val progress = (-dx / -deleteRevealPx).coerceIn(0f, 1f)
            Box(
                Modifier
                    .matchParentSize()
                    .clip(RoundedCornerShape(24.dp))
                    .background(Palette.danger.copy(alpha = 0.14f + 0.16f * progress))
                    .padding(end = 10.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(Palette.danger)
                        .clickable {
                            if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            deleteRevealed = false
                            scope.launch { offsetX.snapTo(0f) }
                            onDelete()
                        }
                        .padding(horizontal = 15.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.DeleteOutline, "Delete", tint = Color.White, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Delete", style = MaterialTheme.typography.labelLarge, color = Color.White)
                }
            }
        }

        Box(
            Modifier
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    onDragStopped = { velocity ->
                        val cur = offsetX.value
                        if (cur <= deleteRevealPx * 0.55f || (cur < -24f && velocity < -700f)) {
                            if (!deleteRevealed && hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            deleteRevealed = true
                            offsetX.animateTo(deleteRevealPx, spring(dampingRatio = 0.8f, stiffness = 520f))
                        } else {
                            deleteRevealed = false
                            offsetX.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 520f))
                        }
                    }
                )
        ) {
            LedgerEntryCard(
                item = item,
                accountsById = accountsById,
                categoriesById = categoriesById,
                streamsById = streamsById,
                fundsById = fundsById,
                investmentsById = investmentsById,
                peopleById = peopleById,
                timelinesById = timelinesById,
                knownPeopleLower = knownPeopleLower,
                showDateChip = showDateChip,
                onClick = {
                    if (deleteRevealed) {
                        deleteRevealed = false
                        scope.launch { offsetX.animateTo(0f, spring(stiffness = 520f)) }
                    } else onOpen()
                },
                onPreviewReceipt = onPreviewReceipt,
            )
        }
    }
}

@Composable
fun LedgerEntryCard(
    item: EntryWithItems,
    accountsById: Map<Long, Account>,
    categoriesById: Map<Long, Category>,
    streamsById: Map<Long, IncomeStream>,
    fundsById: Map<Long, VirtualFund>,
    investmentsById: Map<Long, Investment>,
    peopleById: Map<Long, Person>,
    timelinesById: Map<Long, TimelineEvent> = emptyMap(),
    knownPeopleLower: Set<String> = emptySet(),
    showDateChip: Boolean,
    onClick: () -> Unit,
    onPreviewReceipt: (String) -> Unit,
) {
    val t = tally
    val e = item.entry
    // 0 = None, 1 = Split details, 2 = Line items, 3 = Note
    var expandedSection by rememberSaveable(e.id) { mutableIntStateOf(0) }
    fun toggleSection(sec: Int) {
        expandedSection = if (expandedSection == sec) 0 else sec
    }

    val category = e.categoryId?.let { categoriesById[it] }
    val stream = e.incomeStreamId?.let { streamsById[it] }
    val account = e.accountId?.let { accountsById[it] }
    val targetAcc = e.targetAccountId?.let { accountsById[it] }
    val fund = e.virtualFundId?.let { fundsById[it] }
    val inv = e.investmentId?.let { investmentsById[it] }
    val person = e.personId?.let { peopleById[it] }
    val timeline = e.timelineId?.let { timelinesById[it] }

    val isCardCredit = e.type == EntryType.INCOME && account?.kind == AccountKind.CREDIT_CARD
    val isRefundEntry = com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)

    val (badgeEmoji, badgeColor, signedAmount, amountColor, showPlus) = when (e.type) {
        EntryType.EXPENSE -> Tuple5(
            category?.emoji ?: "💸",
            Palette.vivid.getOrElse(category?.colorIndex ?: 2) { Palette.expense },
            -e.baseAmountMinor,
            t.text,
            false
        )
        EntryType.INCOME -> Tuple5(
            if (isRefundEntry) "↩️" else (stream?.emoji ?: "💰"),
            Palette.income,
            e.baseAmountMinor,
            Palette.income,
            true
        )
        EntryType.INVEST_BUY -> Tuple5(
            inv?.emoji ?: "📈",
            Palette.invest,
            e.baseAmountMinor,
            Palette.invest,
            false
        )
        EntryType.INVEST_SELL -> Tuple5(
            inv?.emoji ?: "📈",
            Palette.income,
            e.baseAmountMinor,
            Palette.income,
            true
        )
        EntryType.CARD_BILL_PAYMENT -> Tuple5(
            "💳",
            Palette.transfer,
            e.baseAmountMinor,
            t.textMuted,
            false
        )
        EntryType.FUND_ALLOCATION, EntryType.FUND_RELEASE -> Tuple5(
            fund?.emoji ?: "🎯",
            Palette.transfer,
            e.baseAmountMinor,
            Palette.transfer,
            false
        )
        EntryType.IOU_LEND, EntryType.IOU_SETTLE_OUT -> Tuple5(
            person?.emoji ?: "🤝",
            Palette.warning,
            -e.baseAmountMinor,
            Palette.warning,
            false
        )
        EntryType.IOU_BORROW, EntryType.IOU_SETTLE_IN -> Tuple5(
            person?.emoji ?: "🤝",
            Palette.income,
            e.baseAmountMinor,
            Palette.income,
            true
        )
        else -> Tuple5(
            "⇄",
            Palette.transfer,
            e.baseAmountMinor,
            t.textMuted,
            false
        )
    }

    val effectiveKnownPeopleLower = remember(knownPeopleLower, peopleById) {
        if (knownPeopleLower.isNotEmpty()) {
            knownPeopleLower
        } else {
            peopleById.values.mapNotNull { p -> p.name.trim().lowercase().takeIf { it.isNotEmpty() } }.toSet()
        }
    }
    val parsedTags = remember(e.type, e.title, e.merchantOrPerson, effectiveKnownPeopleLower) {
        TitleTagParser.extractForEntry(
            entryType = e.type,
            rawTitle = e.title,
            fallbackMerchant = e.merchantOrPerson,
            knownPeopleLower = effectiveKnownPeopleLower,
        )
    }
    val titleDisplay = parsedTags.cleanTitle.ifBlank { parsedTags.place.ifBlank { e.title } }
    val existingCardPeople = remember(person, item.splits, peopleById) {
        buildSet {
            person?.name?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let(::add)
            item.splits.forEach { sp ->
                peopleById[sp.personId]?.name?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
    }
    val inlinePeopleToDisplay = remember(parsedTags.people, existingCardPeople) {
        parsedTags.people.filter { it.lowercase() !in existingCardPeople }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(t.card)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .animateContentSize(spring(stiffness = 500f))
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(badgeColor.copy(alpha = if (t.dark) 0.22f else 0.13f)),
                contentAlignment = Alignment.Center
            ) {
                Text(badgeEmoji, fontSize = 19.sp)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    titleDisplay,
                    style = MaterialTheme.typography.titleMedium,
                    color = t.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(6.dp))
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    if (showDateChip) {
                        MetaChip(Dates.formatDayLabel(e.epochDay), Icons.Rounded.CalendarToday)
                    }
                    if (isRefundEntry) {
                        val prefix = if (isCardCredit) "↩️ Card Refund" else "↩️ Refund"
                        val refundChipText = if (category != null) "$prefix · ${category.emoji} ${category.name}" else prefix
                        MetaChip(refundChipText, tint = Palette.income, bg = Palette.income.copy(alpha = 0.13f))
                    } else {
                        if (category != null) {
                            val c = Palette.vivid.getOrElse(category.colorIndex) { Palette.vivid[0] }
                            MetaChip("${category.emoji} ${category.name}", tint = c, bg = c.copy(alpha = 0.13f))
                        }
                        if (stream != null) {
                            MetaChip("${stream.emoji} ${stream.name}", tint = Palette.income, bg = Palette.income.copy(alpha = 0.13f))
                        }
                    }
                    if (account != null) {
                        val suffix = if (account.last4Digits.isNotBlank()) " ${account.last4Digits}" else ""
                        val accLabel = if (targetAcc != null) "${account.name} → ${targetAcc.name}" else "${account.emoji} ${account.name}$suffix"
                        MetaChip(accLabel, tint = if (account.kind == AccountKind.CREDIT_CARD) Palette.invest else t.textMuted, bg = if (account.kind == AccountKind.CREDIT_CARD) Palette.invest.copy(alpha = 0.12f) else t.cardAlt)
                    }
                    if (fund != null) {
                        MetaChip("${fund.emoji} ${fund.name}", tint = Palette.transfer, bg = Palette.transfer.copy(alpha = 0.12f))
                    }
                    if (inv != null) {
                        MetaChip("${inv.emoji} ${inv.name}", tint = Palette.invest, bg = Palette.invest.copy(alpha = 0.12f))
                    }
                    if (timeline != null) {
                        val tripTint = Palette.vivid.getOrElse(timeline.colorIndex) { t.accentStrong }
                        MetaChip("${timeline.emoji} ${timeline.name}", tint = tripTint, bg = tripTint.copy(alpha = 0.13f))
                    }
                    if (parsedTags.place.isNotBlank() && !titleDisplay.equals(parsedTags.place, ignoreCase = true)) {
                        MetaChip("📍 ${parsedTags.place}", tint = t.textMuted, bg = t.cardAlt)
                    }
                    if (inlinePeopleToDisplay.isNotEmpty()) {
                        MetaChip("👤 ${inlinePeopleToDisplay.joinToString(", ")}", tint = t.textMuted, bg = t.cardAlt)
                    }
                    when (e.type) {
                        EntryType.IOU_LEND -> MetaChip(
                            "↗ Lent to ${person?.name ?: "Person"}",
                            tint = Palette.warning,
                            bg = Palette.warning.copy(alpha = 0.14f)
                        )
                        EntryType.IOU_BORROW -> MetaChip(
                            "↙ I Borrowed · ${person?.name ?: "Person"}",
                            tint = Palette.income,
                            bg = Palette.income.copy(alpha = 0.14f)
                        )
                        EntryType.IOU_SETTLE_IN -> MetaChip(
                            "↙ Got Paid Back · ${person?.name ?: "Person"}",
                            tint = Palette.income,
                            bg = Palette.income.copy(alpha = 0.14f)
                        )
                        EntryType.IOU_SETTLE_OUT -> MetaChip(
                            "↗ I Repaid · ${person?.name ?: "Person"}",
                            tint = Palette.warning,
                            bg = Palette.warning.copy(alpha = 0.14f)
                        )
                    }
                    if (e.splitRecoverableMinor > 0L || item.splits.isNotEmpty()) {
                        val splitNames = item.splits.mapNotNull { peopleById[it.personId]?.name }.distinct()
                        val who = when {
                            splitNames.size > 1 -> "${splitNames.size} people"
                            splitNames.size == 1 -> splitNames.first()
                            else -> person?.name ?: "friend"
                        }
                        val splitOpen = expandedSection == 1
                        MetaChip(
                            "🤝 ${fmtMoney(e.splitRecoverableMinor)} owed ($who) ${if (splitOpen) "▴" else "▾"}",
                            tint = Palette.income,
                            bg = if (splitOpen) Palette.income.copy(alpha = 0.24f) else Palette.income.copy(alpha = 0.14f),
                            onClick = { toggleSection(1) }
                        )
                    }
                    if (e.worthItTag == WorthItTag.WORTH_IT) {
                        MetaChip("✨ Worth it", tint = Color(0xFFC28200), bg = Color(0xFFFFEBA8).copy(alpha = if (t.dark) 0.2f else 0.65f))
                    } else if (e.worthItTag == WorthItTag.IMPULSE) {
                        MetaChip("😅 Impulse", tint = Palette.expense, bg = Palette.expense.copy(alpha = 0.12f))
                    }
                    if (e.pinned) {
                        MetaChip("⭐ Starred", tint = Color(0xFFC28200), bg = Color(0xFFFFEBA8).copy(alpha = if (t.dark) 0.22f else 0.65f))
                    }
                    if (!e.attachmentPath.isNullOrBlank()) {
                        MetaChip(
                            "📷 Bill",
                            tint = t.text,
                            bg = t.cardAlt,
                            onClick = { onPreviewReceipt(e.attachmentPath) }
                        )
                    }
                    if (item.items.isNotEmpty()) {
                        val itemsOpen = expandedSection == 2
                        val itemWord = if (item.items.size == 1) "item" else "items"
                        MetaChip(
                            "${item.items.size} $itemWord ${if (itemsOpen) "▴" else "▾"}",
                            icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                            tint = t.accentStrong,
                            bg = if (itemsOpen) t.accentStrong.copy(alpha = 0.22f) else t.accentSoft,
                            onClick = { toggleSection(2) }
                        )
                    }
                    if (e.note.isNotBlank()) {
                        val noteOpen = expandedSection == 3
                        MetaChip(
                            "Note ${if (noteOpen) "▴" else "▾"}",
                            icon = Icons.Rounded.EditNote,
                            tint = if (noteOpen) t.accentStrong else t.textMuted,
                            bg = if (noteOpen) t.accentSoft else t.cardAlt,
                            onClick = { toggleSection(3) }
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                MoneyText(
                    amountMinor = signedAmount,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = amountColor,
                    showPlus = showPlus,
                )
                if (e.timeMinutes != null) {
                    Text(Dates.formatTime(e.timeMinutes), style = MaterialTheme.typography.bodySmall, color = t.textFaint)
                }
            }
        }

        if (expandedSection == 1 && (item.splits.isNotEmpty() || e.splitRecoverableMinor > 0L)) {
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = t.divider, modifier = Modifier.padding(start = 54.dp))
            Column(Modifier.padding(start = 54.dp, top = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (item.splits.isNotEmpty()) {
                    item.splits.forEach { sp ->
                        val p = peopleById[sp.personId]
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                "${p?.emoji ?: "🤝"} ${p?.name ?: "Person"} owes",
                                style = MaterialTheme.typography.bodySmall,
                                color = t.textMuted,
                                modifier = Modifier.weight(1f)
                            )
                            MoneyText(sp.amountMinor, style = MaterialTheme.typography.labelMedium, color = Palette.income)
                        }
                    }
                } else if (e.splitRecoverableMinor > 0L) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            "${person?.emoji ?: "🤝"} ${person?.name ?: "Friend"} owes",
                            style = MaterialTheme.typography.bodySmall,
                            color = t.textMuted,
                            modifier = Modifier.weight(1f)
                        )
                        MoneyText(e.splitRecoverableMinor, style = MaterialTheme.typography.labelMedium, color = Palette.income)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Your share", style = MaterialTheme.typography.bodySmall, color = t.textFaint, modifier = Modifier.weight(1f))
                    MoneyText(e.personalExpenseMinor, style = MaterialTheme.typography.labelMedium, color = t.text)
                }
            }
        }

        if (expandedSection == 2 && item.items.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = t.divider, modifier = Modifier.padding(start = 54.dp))
            Column(Modifier.padding(start = 54.dp, top = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                item.items.sortedBy { it.sortOrder }.forEach { li ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("• ${li.title}", style = MaterialTheme.typography.bodySmall, color = t.textMuted, modifier = Modifier.weight(1f))
                        if (li.amountMinor > 0L) {
                            MoneyText(li.amountMinor, style = MaterialTheme.typography.labelMedium, color = t.text)
                        }
                    }
                }
            }
        }

        if (expandedSection == 3 && e.note.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            HorizontalDivider(color = t.divider, modifier = Modifier.padding(start = 54.dp))
            Text(
                e.note,
                style = MaterialTheme.typography.bodySmall,
                color = t.textMuted,
                modifier = Modifier.padding(start = 54.dp, top = 6.dp)
            )
        }
    }
}

private data class Tuple5<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

@Composable
fun ReceiptPhotoDialog(relativePath: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var bitmap by remember(relativePath) { mutableStateOf<ImageBitmap?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(relativePath) {
        bitmap = withContext(Dispatchers.IO) {
            val file = ReceiptStorage.resolveFile(context, relativePath) ?: return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (maxDim > 0 && (maxDim / sampleSize) > 2048) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)?.asImageBitmap()
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.92f))
                .pointerInput(Unit) {
                    detectTransformGestures { _, panChange, zoomChange, _ ->
                        scale = (scale * zoomChange).coerceIn(1f, 4f)
                        pan = if (scale > 1f) pan + panChange else Offset.Zero
                    }
                }
        ) {
            val bmp = bitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = "Receipt photo",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp)
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = pan.x
                            translationY = pan.y
                        }
                )
            } else {
                CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            }

            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(16.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.16f))
            ) {
                Icon(Icons.Rounded.Close, "Close", tint = Color.White)
            }
        }
    }
}

@Composable
fun AppLockScreen(
    mode: Int,
    expectedPinHash: String,
    pinSalt: String = "",
    onMigrateLegacyPin: (String) -> Unit = {},
    onUnlocked: () -> Unit,
) {
    val t = tally
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val hapticsOn = LocalHapticsEnabled.current
    var enteredPin by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var failedAttempts by rememberSaveable { mutableIntStateOf(0) }
    var lockoutUntilMillis by rememberSaveable { mutableLongStateOf(0L) }
    var remainingCooldownSec by remember { mutableIntStateOf(0) }

    LaunchedEffect(lockoutUntilMillis) {
        while (true) {
            val remMs = lockoutUntilMillis - System.currentTimeMillis()
            if (remMs <= 0L) {
                remainingCooldownSec = 0
                break
            }
            remainingCooldownSec = ((remMs + 999L) / 1000L).toInt()
            kotlinx.coroutines.delay(500L)
        }
    }

    val credLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == android.app.Activity.RESULT_OK) {
            onUnlocked()
        } else {
            errorMsg = "Unlock cancelled"
        }
    }

    fun launchSystemCredential() {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        @Suppress("DEPRECATION")
        val intent = km.createConfirmDeviceCredentialIntent("Unlock Tally", "Verify identity to view your finances")
        if (intent != null) {
            credLauncher.launch(intent)
        } else {
            // No device lock screen configured; unlock gracefully
            onUnlocked()
        }
    }

    LaunchedEffect(mode) {
        if (mode == AppLockMode.DEVICE_CREDENTIAL) {
            launchSystemCredential()
        }
    }

    AmbientBackground {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(
                Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(t.accentSoft),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Lock, null, tint = t.accentStrong, modifier = Modifier.size(34.dp))
            }
            Spacer(Modifier.height(18.dp))
            Text("Tally is Locked", style = MaterialTheme.typography.headlineSmall, color = t.text)
            Spacer(Modifier.height(6.dp))
            Text(
                if (mode == AppLockMode.PIN) "Enter your 4-digit PIN" else "Use your device fingerprint or screen lock",
                style = MaterialTheme.typography.bodyMedium,
                color = t.textMuted
            )

            val statusText = if (remainingCooldownSec > 0) {
                "Too many attempts. Try again in ${remainingCooldownSec}s"
            } else {
                errorMsg
            }
            if (statusText != null) {
                Spacer(Modifier.height(10.dp))
                Text(statusText, style = MaterialTheme.typography.labelLarge, color = Palette.danger)
            }

            if (mode == AppLockMode.PIN) {
                Spacer(Modifier.height(24.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    repeat(4) { idx ->
                        val filled = idx < enteredPin.length
                        Box(
                            Modifier
                                .size(16.dp)
                                .clip(CircleShape)
                                .background(if (filled) t.accentStrong else t.divider)
                        )
                    }
                }
                Spacer(Modifier.height(32.dp))
                val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("", "0", "⌫"))
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    rows.forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            row.forEach { key ->
                                if (key.isEmpty()) {
                                    Spacer(Modifier.size(68.dp))
                                } else {
                                    val keypadEnabled = remainingCooldownSec <= 0
                                    Box(
                                        Modifier
                                            .size(68.dp)
                                            .clip(CircleShape)
                                            .background(if (keypadEnabled) t.card else t.cardAlt)
                                            .clickable(enabled = keypadEnabled) {
                                                if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                errorMsg = null
                                                if (key == "⌫") {
                                                    if (enteredPin.isNotEmpty()) enteredPin = enteredPin.dropLast(1)
                                                } else if (enteredPin.length < 4) {
                                                    val next = enteredPin + key
                                                    enteredPin = next
                                                    if (next.length == 4) {
                                                        if (SettingsStore.verifyPin(next, expectedPinHash, pinSalt)) {
                                                            failedAttempts = 0
                                                            lockoutUntilMillis = 0L
                                                            if (SettingsStore.needsPinSaltMigration(pinSalt)) {
                                                                onMigrateLegacyPin(next)
                                                            }
                                                            onUnlocked()
                                                        } else {
                                                            if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                            failedAttempts++
                                                            val cooldownSec = SettingsStore.computePinCooldownSeconds(failedAttempts)
                                                            if (cooldownSec > 0) {
                                                                lockoutUntilMillis = System.currentTimeMillis() + cooldownSec * 1000L
                                                                remainingCooldownSec = cooldownSec
                                                                errorMsg = null
                                                            } else {
                                                                errorMsg = "Incorrect PIN"
                                                            }
                                                            enteredPin = ""
                                                        }
                                                    }
                                                }
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (key == "⌫") {
                                            Icon(Icons.AutoMirrored.Rounded.Backspace, "Delete", tint = t.text)
                                        } else {
                                            Text(key, style = MaterialTheme.typography.headlineSmall, color = t.text)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Spacer(Modifier.height(28.dp))
                Button(
                    onClick = ::launchSystemCredential,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(containerColor = t.accentStrong)
                ) {
                    Icon(Icons.Rounded.Fingerprint, null, tint = Color.White)
                    Spacer(Modifier.width(8.dp))
                    Text("Unlock Now", color = Color.White)
                }
            }
        }
    }
}
