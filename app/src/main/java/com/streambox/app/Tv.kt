package com.streambox.app

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.view.KeyEvent
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.onInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Fire TV and Android TV: same app, driven by a remote. Everything TV-specific checks [on]. */
object Tv {
    var on = false
        private set
    var fire = false
        private set

    fun init(ctx: Context) {
        val pm = ctx.packageManager
        fire = pm.hasSystemFeature("amazon.hardware.fire_tv") || (Build.MANUFACTURER == "Amazon" && Build.MODEL.startsWith("AFT"))
        val mode = (ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType
        on = fire || mode == Configuration.UI_MODE_TYPE_TELEVISION || pm.hasSystemFeature("android.software.leanback")
    }

    /** What to call it in messages. */
    val name get() = if (fire) "Fire TV" else "TV"

    fun isOk(key: Int) = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER
}

private val Ring = Color(0xFFFFC107)

/** Outlines whatever the remote is on. Replaces the touch ripple on a TV. */
object TvFocusRing : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = RingNode(interactionSource)
    override fun equals(other: Any?) = other === this
    override fun hashCode() = 31

    private class RingNode(private val source: InteractionSource) : Modifier.Node(), DrawModifierNode {
        private var focused = false
        override fun onAttach() {
            coroutineScope.launch {
                source.interactions.collect {
                    if (it is FocusInteraction.Focus) focused = true else if (it is FocusInteraction.Unfocus) focused = false
                    invalidateDraw()
                }
            }
        }
        override fun ContentDrawScope.draw() {
            if (focused) drawRect(Color.White.copy(alpha = 0.10f))
            drawContent()
            if (focused) {
                val w = 3.dp.toPx()
                drawRoundRect(Ring, Offset(w / 2, w / 2), Size(size.width - w, size.height - w), CornerRadius(8.dp.toPx()), Stroke(w))
            }
        }
    }
}

/** Remembers which item had focus, so coming Back to a screen lands where you were. */
class FocusMemory(key: String? = null) {
    var key: String? = key
    internal var pending = true
}

@Composable
fun rememberFocusMemory(): FocusMemory =
    rememberSaveable(saver = Saver(save = { it.key ?: "" }, restore = { FocusMemory(it.ifEmpty { null }) })) { FocusMemory() }

/** On a TV: takes focus when the screen opens if it's the remembered item, or [first] when there isn't one. */
@Composable
fun Modifier.tvFocus(memory: FocusMemory, key: String, first: Boolean = false): Modifier {
    if (!Tv.on) return this
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (memory.pending && (memory.key == key || (memory.key == null && first))) {
            withFrameNanos { }
            if (runCatching { requester.requestFocus() }.isSuccess) memory.pending = false
        }
    }
    return this.focusRequester(requester).onFocusChanged { if (it.hasFocus) { memory.key = key; memory.pending = false } }
}

/** Yellow outline for solid buttons, whose built-in highlight is easy to miss from the couch. */
@Composable
fun Modifier.tvRing(shape: Shape = CircleShape): Modifier {
    if (!Tv.on) return this
    var focused by remember { mutableStateOf(false) }
    return this.onFocusChanged { focused = it.hasFocus }.then(if (focused) Modifier.border(3.dp, Ring, shape) else Modifier)
}

/** Text on a TV has to be able to take focus, or the remote can't scroll down to it. */
@Composable
fun Modifier.tvReadable(): Modifier {
    if (!Tv.on) return this
    val source = remember { MutableInteractionSource() }
    return this.indication(source, TvFocusRing).focusable(interactionSource = source)
}

/** Remote version of a long press: hold OK. ⏯ does [onFav], and ☰ does the long press too with [menu]. */
@Composable
fun Modifier.remoteLongPress(onLong: (() -> Unit)?, onFav: (() -> Unit)? = null, menu: Boolean = false): Modifier {
    if (!Tv.on || onLong == null) return this
    val act by rememberUpdatedState(onLong)
    val favourite by rememberUpdatedState(onFav)
    val fired = remember { BooleanArray(1) }
    return this.onPreviewKeyEvent { ev ->
        val e = ev.nativeKeyEvent
        val down = e.action == KeyEvent.ACTION_DOWN
        when {
            favourite != null && e.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (down && e.repeatCount == 0) favourite?.invoke(); true }
            menu && e.keyCode == KeyEvent.KEYCODE_MENU -> { if (down && e.repeatCount == 0) act(); true }
            !Tv.isOk(e.keyCode) -> false
            down && e.repeatCount == 0 -> { fired[0] = false; false }
            down -> { if (e.eventTime - e.downTime >= 500) fired[0] = true; true }
            // Acts on release: if a menu opened while OK was still down, letting go would press its first button.
            else -> fired[0].also { if (it) { fired[0] = false; act() } }
        }
    }
}

/** Fast-forward and rewind add something to multiscreen: ⏩ asks where, ⏪ (quick) doesn't. */
@Composable
fun Modifier.multiKeys(onAdd: ((quick: Boolean) -> Unit)?): Modifier {
    if (!Tv.on || onAdd == null) return this
    val act by rememberUpdatedState(onAdd)
    return this.onPreviewKeyEvent { ev ->
        val e = ev.nativeKeyEvent
        if (e.keyCode != KeyEvent.KEYCODE_MEDIA_FAST_FORWARD && e.keyCode != KeyEvent.KEYCODE_MEDIA_REWIND) return@onPreviewKeyEvent false
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) act(e.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND)
        true
    }
}

/**
 * For a text box above a list in a pop-up: on a TV the list should have the remote first. Otherwise the
 * box takes it and the keyboard opens over the list.
 */
@Composable
fun Modifier.notFocusedFirst(): Modifier {
    if (!Tv.on) return this
    var ready by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(600); ready = true }
    return if (ready) this else this.focusProperties { canFocus = false }
}

/**
 * Lets the remote's up and down leave a text box, and OK bring its keyboard back. Back closes the
 * keyboard, then leaves the screen. A search box sets [leaveNow]: true (empty) leaves straight away,
 * false goes to the results first. This is decided
 * before the keyboard sees the key: Fire TV's keeps taking Back, which trapped you in the box.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun Modifier.remoteTextField(leaveNow: Boolean? = null): Modifier {
    if (!Tv.on) return this
    val back = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val leave by rememberUpdatedState(leaveNow)
    val typing = remember { BooleanArray(1) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    return this.onFocusChanged { typing[0] = it.isFocused }.onInterceptKeyBeforeSoftKeyboard { ev ->
        val e = ev.nativeKeyEvent
        if (e.keyCode != KeyEvent.KEYCODE_BACK || back == null) return@onInterceptKeyBeforeSoftKeyboard false
        if (e.action == KeyEvent.ACTION_UP) {
            keyboard?.hide()
            if (typing[0] && leave != true) {
                typing[0] = false
                if (leave == false) focus.moveFocus(FocusDirection.Down) // on to the results, if there are any
            } else back.onBackPressed()
        }
        true
    }.onPreviewKeyEvent { ev ->
        val e = ev.nativeKeyEvent
        val down = e.action == KeyEvent.ACTION_DOWN
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> { if (down) focus.moveFocus(FocusDirection.Up); true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) focus.moveFocus(FocusDirection.Down); true }
            KeyEvent.KEYCODE_DPAD_CENTER -> { if (down) { typing[0] = true; keyboard?.show() }; true }
            else -> false
        }
    }
}
