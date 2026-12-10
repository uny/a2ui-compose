package dev.ynagai.a2ui.material3

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.ynagai.a2ui.compose.ComponentRenderer
import dev.ynagai.a2ui.compose.LayoutTraits
import dev.ynagai.a2ui.compose.RenderChild
import dev.ynagai.a2ui.compose.rememberChildren

/**
 * `Modal` -- a trigger on the surface, and a dialog behind it.
 *
 * Not a container. The guide calls this a "Modal Entry Point": what the surface shows is the
 * `trigger` child, and the `content` child exists only while the dialog is open. So this renderer
 * draws one of its two children and holds the other in reserve, which is why a closed `Modal`
 * composes nothing of its content -- and why an unopened modal's subtree costs no instances.
 *
 * **Activating the trigger opens the dialog, and the trigger's own action does not run** -- with
 * the exceptions the paragraphs below name: a nested trigger `Modal`, a disabled button, and a
 * trigger built on another interactive control. "The modal logic intercepts interactions
 * (taps/clicks) on the `trigger`" is the guide's own sentence. The cost is real and worth naming:
 * a trigger carrying an `action` does not dispatch it, so an agent that wanted to be told the
 * modal opened does not find out.
 *
 * **A `Button` in the trigger opens the modal itself.** [ButtonRenderer] finds [LocalModalTrigger]
 * and runs it in place of its action, so a tap, a keyboard `Enter` and an accessibility service
 * all open the dialog, and a button disabled by a failing `check` opens nothing. Taking the input
 * on a wrapper instead reaches only the pointer: the other two go straight to the button's own
 * click. Where there is such a button it is the one opener, and the space around it inside a
 * larger trigger does nothing. A `Modal` used as another `Modal`'s trigger opens nothing of its
 * own: an enabled button in it opens the outer dialog instead.
 *
 * **A trigger with no [ButtonRenderer] in it is made clickable as a whole** -- a `Text`, an icon.
 * What remains a gap is a trigger built on some other interactive control, such as a host's own
 * renderer registered as `Button` or a `CheckBox`: its tap is intercepted here, but a key or an
 * accessibility service activating it still reaches that control, because only this module's
 * button knows to ask.
 *
 * **Closing is a button, a tap outside, and the platform's back gesture.** The guide asks for a
 * mechanism and offers three; Compose's `Dialog` already carries the second and third, and the
 * explicit control is here because the other two are invisible. Its name comes from
 * [LocalA2uiStrings] -- a `Modal` has no text in the catalog to borrow, which is the same bind a
 * picker's confirm and cancel are in.
 *
 * The dialog is a centred surface rather than a bottom sheet. The guide splits the two by platform
 * -- popup on desktop, sheet on mobile -- and this module draws one surface for every target it
 * publishes to; a host that wants the sheet on Android registers its own `Modal` renderer, which
 * is the same escape hatch `Icon` offers. A renderer arriving as a modal's content once segfaulted
 * Kotlin/Native when it was built on a Material 3 `Surface`, and the `Dialog` did not prevent it;
 * what does is the key on each component's `Render` call, which `ModalScrollSwapTest` holds on
 * this path (#31).
 *
 * **Open-ness is the renderer's state, like `Tabs`'s selected index.** The catalog gives a `Modal`
 * nothing to bind it to, so an agent can neither open one nor learn that it is open.
 */
public val ModalRenderer: ComponentRenderer = ComponentRenderer(LayoutTraits.Content) { scope, modifier ->
    var open by remember(scope) { mutableStateOf(false) }
    val trigger = scope.rememberChildren("trigger")
    val strings = LocalA2uiStrings.current
    val own = remember(scope) { ModalTrigger { open = true } }
    // A `Modal` that is itself another's trigger is not an opener: every activation inside it
    // belongs to the outer one, and so do its buttons' claims.
    val enclosing = LocalModalTrigger.current
    val opener = enclosing ?: own
    Box(
        if (enclosing != null || own.isClaimed) {
            modifier
        } else {
            // Nothing in the trigger opens the dialog itself, so this node does: `clickable` for a
            // key or an accessibility service, and the interception ahead of it for a pointer that
            // something underneath would otherwise take.
            modifier
                .interceptTaps { open = true }
                .clickable(role = Role.Button) { open = true }
        },
    ) {
        CompositionLocalProvider(LocalModalTrigger provides opener) {
            trigger.forEach { scope.RenderChild(it) }
        }
    }
    if (!open) return@ComponentRenderer
    Dialog(onDismissRequest = { open = false }) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = DIALOG_ELEVATION) {
            Column(Modifier.padding(DIALOG_PADDING)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    IconButton(onClick = { open = false }) {
                        val vector = remember { ICON_PATHS[CLOSE_GLYPH]?.let { iconVector(it) } }
                        if (vector != null) {
                            Icon(imageVector = vector, contentDescription = strings.close)
                        }
                    }
                }
                // No scrolling wrapper. A `List` inside the content scrolls on its own, and a
                // second scrollable of the same axis around it measures the inner one against an
                // infinite height -- which raises rather than degrades. The dialog's own window
                // bounds the content instead.
                // The dialog gives its content a width of its own, and a column in it fills that
                // width whatever the container around the trigger does with its children.
                CompositionLocalProvider(
                    LocalFillsOfferedWidth provides true,
                    // A `Modal` that is itself inside a trigger must not hand that role on to the
                    // buttons in its own dialog.
                    LocalModalTrigger provides null,
                ) {
                    scope.rememberChildren("content").forEach { scope.RenderChild(it) }
                }
            }
        }
    }
}

/** What a button inside a `Modal`'s trigger runs in place of its action. */
internal class ModalTrigger(val open: () -> Unit) {
    private var claims by mutableIntStateOf(0)

    /** Whether something in the trigger opens the modal itself. */
    val isClaimed: Boolean get() = claims > 0

    /** Held for as long as the caller is composed. */
    @Composable
    fun Claim() {
        DisposableEffect(this) {
            claims++
            onDispose { claims-- }
        }
    }
}

/** The enclosing `Modal`'s trigger, or null everywhere else. */
internal val LocalModalTrigger = compositionLocalOf<ModalTrigger?> { null }

/**
 * Takes the *release* of a tap on this node's subtree before the subtree sees it, calling [onTap].
 *
 * [PointerEventPass.Initial] runs from the root down, so a release consumed here reaches the
 * child's own gesture detector already spent -- and `detectTapGestures`, which is what
 * `Modifier.clickable` runs, reads a consumed release as a cancelled press rather than as a click.
 * That is how the modal opens instead of something clickable underneath firing -- a host's own
 * button, since this module's opens the modal itself and this modifier is then not applied.
 * `Modifier.clickable` on this node could not do it: it works in the `Main` pass, which runs from
 * the leaf up and arrives only after the child has taken the event.
 *
 * **Only the release is taken, and nothing before it.** Consuming the press and every move as well
 * would be simpler and is what this did first, but a consumed move is invisible to an ancestor
 * that wanted to scroll: a `Modal` inside a `List` -- itself a `verticalScroll` -- made the whole
 * area of its trigger unscrollable, and then opened the dialog when the finger that had tried to
 * scroll lifted. Leaving the press and the moves alone costs nothing, because the child cannot
 * complete a click without the release this node takes at the end.
 *
 * [waitForUpOrCancellation] is what decides the gesture stayed a tap, and it is stricter than the
 * loop it replaced in two ways that are both wanted. It yields null the moment anything else
 * consumes a change -- which is precisely the ancestor scrollable claiming the drag -- and again
 * when the pointer leaves this node's bounds. So a press that slides off the trigger before
 * lifting no longer opens the dialog, where the old loop counted any release anywhere. That is
 * the behaviour every other control on the surface already has, the trigger `Button` included.
 *
 * Keyed on nothing and reading [onTap] through a cell, rather than keyed on the lambda: a
 * `pointerInput` restarts its block whenever a key changes, so keying on a lambda the caller
 * rebuilds every recomposition would tear down the gesture mid-press.
 */
@Composable
private fun Modifier.interceptTaps(onTap: () -> Unit): Modifier {
    val latest by rememberUpdatedState(onTap)
    return pointerInput(Unit) {
        awaitEachGesture {
            // Observed rather than claimed. `requireUnconsumed = false` because this runs ahead of
            // everyone, so there is nothing that could have consumed it yet -- the flag is about
            // not caring, not about expecting.
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val up = waitForUpOrCancellation(PointerEventPass.Initial) ?: return@awaitEachGesture
            up.consume()
            latest()
        }
    }
}

private const val CLOSE_GLYPH = "close"

/** Material's own dialog padding, so the content is not against the surface's rounded corner. */
private val DIALOG_PADDING = 16.dp

/** Enough tonal lift to read as a surface above the one behind it. */
private val DIALOG_ELEVATION = 6.dp
