package com.winlator.cmod.runtime.input.ime

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.winlator.cmod.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class GameControlKey {
    BACKSPACE,
    DELETE,
    LEFT,
    RIGHT,
    ENTER,
}

enum class ChineseDeliveryMode(val prefValue: String) {
    DIRECT("direct"),
    CLIPBOARD_PASTE("paste"),
    ;

    companion object {
        const val PREF_KEY = "chinese_input_delivery_mode"
        const val PREF_SEND_ENTER = "chinese_input_send_enter"
        const val PREF_BUILTIN_ZHUYIN = "chinese_input_builtin_zhuyin"

        fun fromPref(value: String?): ChineseDeliveryMode =
            if (value == CLIPBOARD_PASTE.prefValue) CLIPBOARD_PASTE else DIRECT
    }
}

private val BarBg = Color(0xEE181826)
private val BarBorder = Color(0xFF31344A)
private val FieldBg = Color(0xFF10101A)
private val ChipBg = Color(0xFF24263A)
private val ChipActiveBg = Color(0xFF1A9FFF)
private val DangerBg = Color(0x33FF5A5F)
private val DangerBorder = Color(0x99FF5A5F)
private val KeyBg = Color(0xFF232538)
private val TextPrimary = Color(0xFFF2F5FF)
private val TextSecondary = Color(0xFF9AA8C0)
private val AccentBlue = Color(0xFF1A9FFF)

private val ZHUYIN_KEYPAD_ROWS: List<List<Char>> = listOf(
    listOf('ㄅ', 'ㄉ', 'ˇ', 'ˋ', 'ㄓ', 'ˊ', '˙', 'ㄚ', 'ㄞ', 'ㄢ', 'ㄦ'),
    listOf('ㄆ', 'ㄊ', 'ㄍ', 'ㄐ', 'ㄔ', 'ㄗ', 'ㄧ', 'ㄛ', 'ㄟ', 'ㄣ'),
    listOf('ㄇ', 'ㄋ', 'ㄎ', 'ㄑ', 'ㄕ', 'ㄘ', 'ㄨ', 'ㄜ', 'ㄠ', 'ㄤ'),
    listOf('ㄈ', 'ㄌ', 'ㄏ', 'ㄒ', 'ㄖ', 'ㄙ', 'ㄩ', 'ㄝ', 'ㄡ', 'ㄥ'),
)

private val QUICK_PUNCTUATIONS = listOf("，", "。", "！", "？", "、", "：", "「", "」")

@Composable
fun ZhuyinInputBarOverlay(
    initialDeliveryMode: ChineseDeliveryMode,
    initialSendEnter: Boolean,
    initialBuiltinZhuyin: Boolean,
    onDeliveryModeChanged: (ChineseDeliveryMode) -> Unit,
    onSendEnterChanged: (Boolean) -> Unit,
    onBuiltinZhuyinChanged: (Boolean) -> Unit,
    onSendText: (text: String, deliveryMode: ChineseDeliveryMode, pressEnter: Boolean) -> Unit,
    onGameControlKey: (GameControlKey) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val composer = remember(context) { ZhuyinComposer(ZhuyinComposer.getDictionary(context)) }

    var textFieldValue by remember { mutableStateOf(TextFieldValue("")) }
    var deliveryMode by remember { mutableStateOf(initialDeliveryMode) }
    var sendEnter by remember { mutableStateOf(initialSendEnter) }
    var builtinZhuyin by remember { mutableStateOf(initialBuiltinZhuyin) }
    var showZhuyinKeypad by remember { mutableStateOf(initialBuiltinZhuyin) }
    var composerTick by remember { mutableIntStateOf(0) }

    // Re-read composing state whenever composerTick increments.
    @Suppress("UNUSED_EXPRESSION")
    composerTick
    val composingReading = composer.composingReading
    val candidates = composer.candidates

    fun insertAtCursor(inserted: String) {
        val cur = textFieldValue.text
        val start = textFieldValue.selection.min.coerceIn(0, cur.length)
        val end = textFieldValue.selection.max.coerceIn(0, cur.length)
        val next = cur.substring(0, start) + inserted + cur.substring(end)
        val cursor = start + inserted.length
        textFieldValue = TextFieldValue(next, TextRange(cursor))
    }

    fun deleteBeforeCursor() {
        val cur = textFieldValue.text
        val start = textFieldValue.selection.min.coerceIn(0, cur.length)
        val end = textFieldValue.selection.max.coerceIn(0, cur.length)
        if (start != end) {
            val next = cur.substring(0, start) + cur.substring(end)
            textFieldValue = TextFieldValue(next, TextRange(start))
        } else if (start > 0) {
            val prevStart = Character.offsetByCodePoints(cur, start, -1)
            val next = cur.substring(0, prevStart) + cur.substring(start)
            textFieldValue = TextFieldValue(next, TextRange(prevStart))
        }
    }

    fun commitAndSend() {
        if (composer.isComposing) {
            composer.selectCandidate(0)?.let { insertAtCursor(it) } ?: composer.clear()
            composerTick++
        }
        val payload = textFieldValue.text
        if (payload.isNotEmpty() || sendEnter) {
            onSendText(payload, deliveryMode, sendEnter)
            textFieldValue = TextFieldValue("")
        }
    }

    LaunchedEffect(builtinZhuyin, showZhuyinKeypad) {
        runCatching { focusRequester.requestFocus() }
        if (builtinZhuyin && showZhuyinKeypad) {
            keyboardController?.hide()
        } else {
            keyboardController?.show()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .safeDrawingPadding()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(BarBg)
                .border(1.dp, BarBorder, RoundedCornerShape(14.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Top controls row: mode toggles & close button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SmallToggleChip(
                    label = if (builtinZhuyin) {
                        stringResource(R.string.zhuyin_bar_mode_builtin)
                    } else {
                        stringResource(R.string.zhuyin_bar_mode_system)
                    },
                    active = builtinZhuyin,
                    onClick = {
                        builtinZhuyin = !builtinZhuyin
                        showZhuyinKeypad = builtinZhuyin
                        composer.clear()
                        composerTick++
                        onBuiltinZhuyinChanged(builtinZhuyin)
                    },
                )
                if (builtinZhuyin) {
                    SmallToggleChip(
                        label = stringResource(R.string.zhuyin_bar_keypad_toggle),
                        active = showZhuyinKeypad,
                        onClick = { showZhuyinKeypad = !showZhuyinKeypad },
                    )
                }
                SmallToggleChip(
                    label = if (deliveryMode == ChineseDeliveryMode.DIRECT) {
                        stringResource(R.string.zhuyin_bar_delivery_direct)
                    } else {
                        stringResource(R.string.zhuyin_bar_delivery_paste)
                    },
                    active = deliveryMode == ChineseDeliveryMode.CLIPBOARD_PASTE,
                    onClick = {
                        deliveryMode = if (deliveryMode == ChineseDeliveryMode.DIRECT) {
                            ChineseDeliveryMode.CLIPBOARD_PASTE
                        } else {
                            ChineseDeliveryMode.DIRECT
                        }
                        onDeliveryModeChanged(deliveryMode)
                    },
                )
                SmallToggleChip(
                    label = stringResource(R.string.zhuyin_bar_send_enter),
                    active = sendEnter,
                    onClick = {
                        sendEnter = !sendEnter
                        onSendEnterChanged(sendEnter)
                    },
                )
                Spacer(Modifier.weight(1f))
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(ChipBg)
                        .clickable {
                            keyboardController?.hide()
                            onDismiss()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.common_ui_close),
                        tint = TextSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            // Input field + Send button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(FieldBg)
                        .border(1.dp, AccentBlue.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (textFieldValue.text.isEmpty() && composingReading.isEmpty()) {
                                Text(
                                    text = if (builtinZhuyin) {
                                        stringResource(R.string.zhuyin_bar_hint_builtin)
                                    } else {
                                        stringResource(R.string.zhuyin_bar_hint_system)
                                    },
                                    color = TextSecondary,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = textFieldValue,
                                onValueChange = { updated ->
                                    if (!builtinZhuyin) {
                                        textFieldValue = updated
                                    } else {
                                        // Allow pasting or editing when hardware keyboard isn't intercepting
                                        textFieldValue = updated
                                    }
                                },
                                singleLine = true,
                                textStyle = TextStyle(color = TextPrimary, fontSize = 14.sp),
                                cursorBrush = SolidColor(AccentBlue),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                keyboardActions = KeyboardActions(onSend = { commitAndSend() }),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester)
                                    .onPreviewKeyEvent { event ->
                                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                        if (event.key == Key.Escape) {
                                            if (composer.isComposing) {
                                                composer.clear()
                                                composerTick++
                                                return@onPreviewKeyEvent true
                                            }
                                            keyboardController?.hide()
                                            onDismiss()
                                            return@onPreviewKeyEvent true
                                        }
                                        if (event.key == Key.Enter || event.key == Key.NumPadEnter) {
                                            if (composer.isComposing) {
                                                composer.selectCandidate(0)?.let { insertAtCursor(it) }
                                                    ?: composer.clear()
                                                composerTick++
                                                return@onPreviewKeyEvent true
                                            }
                                            commitAndSend()
                                            return@onPreviewKeyEvent true
                                        }
                                        if (!builtinZhuyin) return@onPreviewKeyEvent false

                                        if (event.key == Key.Backspace) {
                                            if (composer.backspace()) {
                                                composerTick++
                                                return@onPreviewKeyEvent true
                                            }
                                            return@onPreviewKeyEvent false
                                        }
                                        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
                                            return@onPreviewKeyEvent false
                                        }
                                        val cp = event.utf16CodePoint
                                        if (cp in 'A'.code..'Z'.code) {
                                            if (composer.isComposing) {
                                                composer.selectCandidate(0)?.let { insertAtCursor(it) }
                                                    ?: composer.clear()
                                                composerTick++
                                            }
                                            return@onPreviewKeyEvent false
                                        }
                                        if (cp in 0x20..0x7E) {
                                            when (val res = composer.handleDaqianKey(cp.toChar())) {
                                                ZhuyinComposer.KeyResult.Ignored -> false
                                                ZhuyinComposer.KeyResult.Consumed -> {
                                                    composerTick++
                                                    true
                                                }
                                                is ZhuyinComposer.KeyResult.Committed -> {
                                                    insertAtCursor(res.text)
                                                    composerTick++
                                                    true
                                                }
                                            }
                                        } else {
                                            false
                                        }
                                    },
                            )
                        }
                        if (composingReading.isNotEmpty()) {
                            Spacer(Modifier.width(6.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(AccentBlue.copy(alpha = 0.22f))
                                    .border(1.dp, AccentBlue, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = composingReading,
                                    color = AccentBlue,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }

                RepeatableGameKeyButton(
                    repeatEnabled = true,
                    background = DangerBg,
                    borderColor = DangerBorder,
                    heightDp = 36,
                    horizontalPaddingDp = 10,
                    onTrigger = { onGameControlKey(GameControlKey.BACKSPACE) },
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.Backspace,
                            contentDescription = stringResource(R.string.zhuyin_bar_game_backspace_desc),
                            tint = TextPrimary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = stringResource(R.string.zhuyin_bar_game_backspace),
                            color = TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .height(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(AccentBlue)
                        .clickable { commitAndSend() }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.Send,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = stringResource(R.string.zhuyin_bar_send),
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }

            // Direct game text-field control keys (cursor movement, forward delete, Enter)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = stringResource(R.string.zhuyin_bar_game_controls_label),
                    color = TextSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                RepeatableGameKeyButton(
                    repeatEnabled = true,
                    horizontalPaddingDp = 11,
                    onTrigger = { onGameControlKey(GameControlKey.LEFT) },
                ) {
                    Text(text = "←", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                RepeatableGameKeyButton(
                    repeatEnabled = true,
                    horizontalPaddingDp = 11,
                    onTrigger = { onGameControlKey(GameControlKey.RIGHT) },
                ) {
                    Text(text = "→", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                RepeatableGameKeyButton(
                    repeatEnabled = true,
                    horizontalPaddingDp = 9,
                    onTrigger = { onGameControlKey(GameControlKey.DELETE) },
                ) {
                    Text(
                        text = stringResource(R.string.zhuyin_bar_game_delete),
                        color = TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
                RepeatableGameKeyButton(
                    repeatEnabled = false,
                    horizontalPaddingDp = 10,
                    onTrigger = { onGameControlKey(GameControlKey.ENTER) },
                ) {
                    Text(
                        text = stringResource(R.string.zhuyin_bar_game_enter),
                        color = AccentBlue,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }

            // Candidate strip (visible whenever built-in Zhuyin has candidates)
            if (builtinZhuyin && candidates.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    candidates.take(24).forEachIndexed { index, candidate ->
                        val label = if (index < 9) "${index + 1}.$candidate" else candidate
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (index == 0) AccentBlue.copy(alpha = 0.24f) else KeyBg)
                                .border(
                                    1.dp,
                                    if (index == 0) AccentBlue else BarBorder,
                                    RoundedCornerShape(7.dp),
                                )
                                .clickable {
                                    composer.selectCandidate(index)?.let {
                                        insertAtCursor(it)
                                        composerTick++
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = label,
                                color = TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = if (index == 0) FontWeight.Bold else FontWeight.Medium,
                            )
                        }
                    }
                }
            }

            // On-screen Standard Daqian Zhuyin Keypad
            if (builtinZhuyin && showZhuyinKeypad) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ZHUYIN_KEYPAD_ROWS.forEach { rowChars ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            rowChars.forEach { sym ->
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(32.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(KeyBg)
                                        .border(1.dp, BarBorder, RoundedCornerShape(6.dp))
                                        .clickable {
                                            when (val res = composer.handleBopomofoSymbol(sym)) {
                                                is ZhuyinComposer.KeyResult.Committed -> {
                                                    insertAtCursor(res.text)
                                                    composerTick++
                                                }
                                                ZhuyinComposer.KeyResult.Consumed -> composerTick++
                                                ZhuyinComposer.KeyResult.Ignored -> Unit
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = sym.toString(),
                                        color = TextPrimary,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                        }
                    }

                    // Bottom utility row: 1st tone / space, punctuation, system keyboard, backspace
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(2.2f)
                                .height(32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(AccentBlue.copy(alpha = 0.2f))
                                .border(1.dp, AccentBlue.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                                .clickable {
                                    when (val res = composer.handleBopomofoSymbol(' ')) {
                                        is ZhuyinComposer.KeyResult.Committed -> {
                                            insertAtCursor(res.text)
                                            composerTick++
                                        }
                                        ZhuyinComposer.KeyResult.Consumed -> composerTick++
                                        ZhuyinComposer.KeyResult.Ignored -> Unit
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.zhuyin_bar_first_tone_space),
                                color = TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }

                        Row(
                            modifier = Modifier
                                .weight(3f)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            QUICK_PUNCTUATIONS.forEach { punc ->
                                Box(
                                    modifier = Modifier
                                        .size(width = 30.dp, height = 32.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(KeyBg)
                                        .border(1.dp, BarBorder, RoundedCornerShape(6.dp))
                                        .clickable {
                                            if (composer.isComposing) {
                                                composer.selectCandidate(0)?.let { insertAtCursor(it) }
                                                    ?: composer.clear()
                                                composerTick++
                                            }
                                            insertAtCursor(punc)
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(text = punc, color = TextPrimary, fontSize = 13.sp)
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .size(width = 36.dp, height = 32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(KeyBg)
                                .border(1.dp, BarBorder, RoundedCornerShape(6.dp))
                                .clickable {
                                    showZhuyinKeypad = false
                                    builtinZhuyin = false
                                    composer.clear()
                                    composerTick++
                                    onBuiltinZhuyinChanged(false)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Keyboard,
                                contentDescription = stringResource(R.string.zhuyin_bar_mode_system),
                                tint = TextSecondary,
                                modifier = Modifier.size(16.dp),
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(width = 44.dp, height = 32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(KeyBg)
                                .border(1.dp, BarBorder, RoundedCornerShape(6.dp))
                                .clickable {
                                    if (composer.backspace()) {
                                        composerTick++
                                    } else {
                                        deleteBeforeCursor()
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.Backspace,
                                contentDescription = stringResource(R.string.zhuyin_bar_backspace),
                                tint = TextPrimary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallToggleChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) ChipActiveBg else ChipBg)
            .border(1.dp, if (active) ChipActiveBg else BarBorder, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (active) Color.White else TextPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun RepeatableGameKeyButton(
    repeatEnabled: Boolean,
    background: Color = ChipBg,
    borderColor: Color = BarBorder,
    heightDp: Int = 28,
    horizontalPaddingDp: Int = 9,
    onTrigger: () -> Unit,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val currentOnTrigger by rememberUpdatedState(onTrigger)
    var pressed by remember { mutableStateOf(false) }

    val baseModifier =
        Modifier
            .height(heightDp.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (pressed) AccentBlue.copy(alpha = 0.35f) else background)
            .border(1.dp, if (pressed) AccentBlue else borderColor, RoundedCornerShape(8.dp))
            .then(
                if (repeatEnabled) {
                    Modifier.pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            pressed = true
                            currentOnTrigger()
                            val repeatJob =
                                scope.launch {
                                    delay(360L)
                                    while (true) {
                                        currentOnTrigger()
                                        delay(65L)
                                    }
                                }
                            try {
                                waitForUpOrCancellation()
                            } finally {
                                repeatJob.cancel()
                                pressed = false
                            }
                        }
                    }
                } else {
                    Modifier.clickable { currentOnTrigger() }
                },
            )
            .padding(horizontal = horizontalPaddingDp.dp)

    Box(
        modifier = baseModifier,
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}
