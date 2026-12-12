package com.hailbell

import android.annotation.SuppressLint
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalView

/**
 * The small taps the phone gives under a finger. They go through `View.performHapticFeedback`, so
 * the app needs no vibrate permission and the phone's own "touch feedback" setting decides whether
 * anything is felt. Nothing is given for scrolling, or for a failure other than a refused post.
 */
internal enum class Haptic {
    /** Any control: open, close, back, send, a tab, a menu. */
    TAP,

    /** A vote landing: a little stronger than a tap. */
    VOTE,

    /** A request was posted. */
    SUCCESS,

    /** The server refused a post. */
    ERROR,

    /** A switch turned on, or off. */
    ON, OFF;

    /** The system's constant for this on a phone running Android [sdk]; older phones get the nearest one. */
    @SuppressLint("InlinedApi") // each newer constant is only chosen when [sdk] has it
    fun constant(sdk: Int): Int = when (this) {
        TAP -> HapticFeedbackConstants.CONTEXT_CLICK
        VOTE -> HapticFeedbackConstants.VIRTUAL_KEY
        SUCCESS -> if (sdk >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
        ERROR -> if (sdk >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
        ON -> if (sdk >= 34) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.CONTEXT_CLICK
        OFF -> if (sdk >= 34) HapticFeedbackConstants.TOGGLE_OFF else HapticFeedbackConstants.CONTEXT_CLICK
    }
}

internal fun View.haptic(kind: Haptic) {
    performHapticFeedback(kind.constant(Build.VERSION.SDK_INT))
}

/** [onClick] with the light tap every control gives: `Modifier.clickable(onClick = tapped { … })`. */
@Composable
internal fun tapped(kind: Haptic = Haptic.TAP, onClick: () -> Unit): () -> Unit {
    val view = LocalView.current
    val action = rememberUpdatedState(onClick)
    return {
        view.haptic(kind)
        action.value()
    }
}
