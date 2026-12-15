package com.offline.dpadmessenger.backend.signal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/*
 * The look of Signal's setup pages: Smart Txt's sign-in page (Figma
 * "onboarding - 17"), so the two messengers a person sets up on this phone
 * look like one product.
 *
 * The values are copied from `smarttxt/ui/SmartTxtSetupScreen.kt` rather than
 * shared, because this module does not depend on that one (each backend only
 * depends on the UI library) and those declarations are private there. If a
 * third screen wants them, the place to move them is the UI library, which
 * already carries the two font files used here.
 */

internal val SetupPageWhite = Color(0xFFFFFFFF)
internal val SetupInkStrong = Color(0xFF14140C)
internal val SetupInkWeak = Color(0xFF575757)
private val SetupStrokeStrong = Color(0xFF898985)
/** The focused-field blue ("sky / looking"). */
internal val SetupSky = Color(0xFF38ABFC)

private val DisplayExtraBold =
    FontFamily(Font(com.offline.dpadmessenger.R.font.helvetica_now_display_extrabold, FontWeight.ExtraBold))
private val DisplayMedium =
    FontFamily(Font(com.offline.dpadmessenger.R.font.helvetica_now_display_medium, FontWeight.Medium))

/** Page title: Extra Bold 34/34. */
internal val SetupTitleStyle = TextStyle(
    fontFamily = DisplayExtraBold, fontWeight = FontWeight.ExtraBold,
    fontSize = 34.sp, lineHeight = 34.sp, color = SetupInkStrong,
)
/** Body line and field labels: Medium 16/17.6, weak ink. */
internal val SetupBodyStyle = TextStyle(
    fontFamily = DisplayMedium, fontWeight = FontWeight.Medium,
    fontSize = 16.sp, lineHeight = 17.6.sp, color = SetupInkWeak,
)
/** What is typed: Medium 14, strong ink, natural line height (see Smart Txt's SignInInput for why). */
private val SetupInputStyle = SetupBodyStyle.copy(
    fontSize = 14.sp, lineHeight = TextUnit.Unspecified, color = SetupInkStrong,
)
/** A problem with what was typed: Extra Bold 14/18.2. */
internal val SetupErrorStyle = TextStyle(
    fontFamily = DisplayExtraBold, fontWeight = FontWeight.ExtraBold,
    fontSize = 14.sp, lineHeight = 18.2.sp, color = SetupInkStrong,
)
private val SetupButtonStyle = TextStyle(
    fontFamily = DisplayExtraBold, fontWeight = FontWeight.ExtraBold,
    fontSize = 16.sp, lineHeight = 17.6.sp, textAlign = TextAlign.Center,
)

/** Box height and where lowercase text sits in it — Smart Txt's numbers. */
private val SETUP_INPUT_LINE = 33.sp
private const val SETUP_X_MIDDLE_EM = 0.611f

internal fun KeyEvent.isOkKey(): Boolean =
    key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter

/** Whether an input method has a window up right now (then OK may be its key, not ours). */
@Composable
internal fun rememberImeShowing(): () -> Boolean {
    val view = LocalView.current
    return remember(view) {
        {
            androidx.core.view.ViewCompat.getRootWindowInsets(view)
                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
        }
    }
}

/** Put focus on [fr] once it is attached; the node may not be in the tree on the first frame. */
@Composable
internal fun AutoFocus(fr: FocusRequester, key: Any? = Unit) {
    LaunchedEffect(key) {
        repeat(10) {
            if (runCatching { fr.requestFocus() }.isSuccess) return@LaunchedEffect
            delay(16)
        }
    }
}

/**
 * A labelled text box in Smart Txt's style: label above an 8dp-radius box whose
 * stroke turns blue and thicker when the D-pad is on it.
 *
 * ## Up and down
 *
 * [onDown] / [onUp] are explicit hops to the neighbouring control. They have to
 * be: a text field takes D-pad up/down for itself (cursor to the start / end of
 * the line) and reports the key handled, so focus never leaves it by itself.
 * That is the bug this replaced — on the first version of these pages the D-pad
 * could not get from "ur name" to the number or to "send code" (4058W,
 * 2026-12-15). The hop is taken in `onPreviewKeyEvent`, before the field sees
 * the key.
 *
 * ## OK
 *
 * [onOk] runs for OK when no input method window is up, and for the IME's own
 * Next / Done action. While an IME window is up OK is left to it (TT9 picks the
 * highlighted candidate with OK). Unlike Smart Txt's field there is no timed
 * fallback for an IME that swallows OK, because these pages never depend on OK
 * in a field: every action is also a button one D-pad press below.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun SetupField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    focusRequester: FocusRequester,
    keyboardType: KeyboardType,
    imeAction: ImeAction,
    onOk: () -> Unit,
    onDown: (() -> Unit)?,
    onUp: (() -> Unit)?,
) {
    var focused by remember { mutableStateOf(false) }
    val imeShowing = rememberImeShowing()
    // Keep the caret at the end when the text is replaced from outside (the
    // prefilled number), and where the user put it otherwise.
    var fieldState by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    val fieldValue = if (fieldState.text == value) fieldState else TextFieldValue(value, TextRange(value.length))
    val density = LocalDensity.current
    val boxHeight = with(density) { SETUP_INPUT_LINE.toDp() }
    val textTop = with(density) {
        maxOf(boxHeight / 2 - (SetupInputStyle.fontSize * SETUP_X_MIDDLE_EM).toDp(), 0.dp)
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = SetupBodyStyle, modifier = Modifier.fillMaxWidth())
        BasicTextField(
            value = fieldValue,
            onValueChange = { new ->
                fieldState = new
                if (new.text != value) onValueChange(new.text)
            },
            singleLine = true,
            textStyle = SetupInputStyle,
            cursorBrush = SolidColor(SetupInkStrong),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
            keyboardActions = KeyboardActions(onNext = { onOk() }, onDone = { onOk() }),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .onFocusEvent { focused = it.isFocused }
                .onInterceptKeyBeforeSoftKeyboard { e ->
                    if (!e.isOkKey() || imeShowing()) return@onInterceptKeyBeforeSoftKeyboard false
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) onOk()
                    true
                }
                .onPreviewKeyEvent { e ->
                    when (setupFieldHop(e.key, hasDown = onDown != null, hasUp = onUp != null)) {
                        FieldHop.DOWN -> { if (e.type == KeyEventType.KeyDown) onDown?.invoke(); true }
                        FieldHop.UP -> { if (e.type == KeyEventType.KeyDown) onUp?.invoke(); true }
                        FieldHop.NONE -> false
                    }
                },
            decorationBox = { inner ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(boxHeight)
                        .border(
                            if (focused) 2.dp else 1.dp,
                            if (focused) SetupSky else SetupStrokeStrong,
                            RoundedCornerShape(8.dp),
                        )
                        .padding(horizontal = 8.dp),
                ) {
                    // Pinned by its top, not centred: see Smart Txt's SignInField.
                    Box(
                        modifier = Modifier.fillMaxWidth().fillMaxHeight().padding(top = textTop),
                        contentAlignment = Alignment.TopStart,
                    ) { inner() }
                }
            },
        )
    }
}

internal enum class FieldHop { DOWN, UP, NONE }

/**
 * Which way a key pressed in a text box moves focus. Pulled out of the
 * composable so the rule that fixed the stuck D-pad is a plain function a JVM
 * test can hold: down and up leave the box whenever there is somewhere to go,
 * and every other key (digits, left/right, delete) stays with the box.
 */
internal fun setupFieldHop(key: Key, hasDown: Boolean, hasUp: Boolean): FieldHop = when {
    key == Key.DirectionDown && hasDown -> FieldHop.DOWN
    key == Key.DirectionUp && hasUp -> FieldHop.UP
    else -> FieldHop.NONE
}

/**
 * A full-width button whose focused state cannot be missed.
 *
 * Unfocused it is an outline on the white page. With the D-pad on it, it turns
 * solid ink with white text and a blue ring — the whole button inverts, where
 * the shared `DpadButton` only gains a thin ring around a pill that is already
 * filled (on the phone "done" looked the same focused or not, 2026-12-15).
 *
 * It is always focusable, [dimmed] or not. A button that drops out of the focus
 * order while the form is incomplete is a dead end on a D-pad: there is then
 * nothing below the last field to move to, and no way to find out why. Pressing
 * a dimmed button still calls [onClick]; the page answers by saying what is
 * missing.
 */
@Composable
internal fun SetupButton(
    text: String,
    onClick: () -> Unit,
    focusRequester: FocusRequester,
    onDown: (() -> Unit)?,
    onUp: (() -> Unit)?,
    dimmed: Boolean = false,
    onFocusedChange: (Boolean) -> Unit = {},
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .focusRequester(focusRequester)
            .onFocusEvent {
                if (it.isFocused != focused) onFocusedChange(it.isFocused)
                focused = it.isFocused
            }
            .onPreviewKeyEvent { e ->
                when {
                    e.isOkKey() -> { if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) onClick(); true }
                    e.key == Key.DirectionDown -> { if (e.type == KeyEventType.KeyDown) onDown?.invoke(); true }
                    e.key == Key.DirectionUp -> { if (e.type == KeyEventType.KeyDown) onUp?.invoke(); true }
                    else -> false
                }
            }
            .focusable()
            .then(if (focused) Modifier.border(3.dp, SetupSky, shape) else Modifier.border(1.dp, SetupStrokeStrong, shape))
            .padding(if (focused) 3.dp else 0.dp)
            .clip(RoundedCornerShape(if (focused) 5.dp else 8.dp))
            .background(if (focused) SetupInkStrong else SetupPageWhite),
    ) {
        Text(
            text = text,
            style = SetupButtonStyle,
            color = when {
                focused -> SetupPageWhite
                dimmed -> SetupInkWeak
                else -> SetupInkStrong
            },
        )
    }
}
