package com.hailbell

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Whether Hailbell's screens are light or dark, and what is painted behind them. The same rules as
 * the iOS SDK and the web widget.
 */
internal object Look {
    /**
     * Light or dark, in this order: the app's own setting ([Hailbell.darkMode]), else the
     * dashboard's `appearance.scheme` when it is "light" or "dark", else the look of the screen
     * that opened Hailbell ([openerNight]), which is read once when it opens.
     */
    fun dark(code: Boolean?, scheme: String?, openerNight: Boolean): Boolean = code ?: when (scheme) {
        "dark" -> true
        "light" -> false
        else -> openerNight
    }

    /**
     * True when [context] shows its own screens dark: the phone's setting, or the app's own night
     * mode. One of Hailbell's own screens (the chat opening the bug report) passes on the look it
     * was opened with.
     */
    fun night(context: Context): Boolean = when (context) {
        is ChatActivity -> context.night
        is RequestsActivity -> context.night
        is BugReportActivity -> context.night
        else -> systemNight(context)
    }

    /** The look [context] has by its own configuration: the phone's setting, or the app's own night mode. */
    fun systemNight(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /**
     * Notes on [intent] how the screen that opens Hailbell looks right now. One of the app's own
     * screens is also remembered ([remembered]), for the screens that open with nothing under them.
     */
    fun from(opener: Context, intent: Intent): Intent {
        val night = night(opener)
        if (opener !is ChatActivity && opener !is RequestsActivity && opener !is BugReportActivity) memory(opener).set(night)
        return intent.putExtra(NIGHT, night)
    }

    /**
     * How the opener looked when this screen was opened. It is kept in the screen's saved state, so
     * it stays the same for as long as the screen is up, whatever the phone or the app under it
     * does meanwhile. A screen with no opener (a tapped notification) takes the look the app had
     * the last time one of its screens opened Hailbell, so an app that is dark by its own choice
     * gets the same chat from a push as from `open()`; before any, its own look.
     */
    fun opened(activity: ComponentActivity, saved: Bundle?): Boolean = opened(
        saved?.takeIf { it.containsKey(NIGHT) }?.getBoolean(NIGHT),
        activity.intent?.takeIf { it.hasExtra(NIGHT) }?.getBooleanExtra(NIGHT, false),
        { memory(activity).value }, { systemNight(activity) },
    )

    /** [opened] without Android: the saved state, else the intent, else the remembered look, else the phone's. */
    fun opened(saved: Boolean?, intent: Boolean?, remembered: () -> Boolean?, system: () -> Boolean): Boolean =
        saved ?: intent ?: remembered() ?: system()

    /**
     * The look of the app's screen that last opened Hailbell: in memory, and in the SDK's
     * preferences so it is there after a cold start (a tapped push that starts the app). Null
     * until a screen has opened Hailbell on this phone.
     */
    class Remembered(private val load: () -> Boolean?, private val save: (Boolean) -> Unit) {
        private var read = false
        private var night: Boolean? = null

        val value: Boolean?
            get() {
                if (!read) {
                    read = true
                    night = runCatching(load).getOrNull()
                }
                return night
            }

        fun set(value: Boolean) {
            if (read && night == value) return
            read = true
            night = value
            runCatching { save(value) }
        }
    }

    @Volatile private var remembered: Remembered? = null

    private fun memory(context: Context): Remembered = remembered ?: run {
        val prefs = Client.prefs(context.applicationContext)
        Remembered(
            { if (prefs.contains(REMEMBERED)) prefs.getBoolean(REMEMBERED, false) else null },
            { prefs.edit().putBoolean(REMEMBERED, it).apply() },
        ).also { remembered = it }
    }

    const val NIGHT = "com.hailbell.night"
    private const val REMEMBERED = "look.night"

    /** `backgroundAngle` from the dashboard: a whole number from 0 to 359. Anything else is null. */
    fun angle(value: Any?): Int? {
        val n = value as? Number ?: return null
        val d = n.toDouble()
        if (d.isNaN() || d != Math.floor(d) || d < 0 || d > 359) return null
        return d.toInt()
    }

    const val DEFAULT_ANGLE = 180

    /**
     * Where a CSS `linear-gradient(<angle>deg, …)` starts and ends in a box of [width] by [height]:
     * 180 runs top to bottom, 90 left to right, 135 from the top-left corner to the bottom-right.
     * Returns the start's x and y, then the end's.
     */
    fun line(angle: Int, width: Float, height: Float): FloatArray {
        val a = Math.toRadians(angle.toDouble())
        val dx = sin(a)
        val dy = -cos(a)
        // CSS makes the line just long enough for the corners to get the two end colours.
        val half = (abs(width * dx) + abs(height * dy)) / 2
        val cx = width / 2.0
        val cy = height / 2.0
        return floatArrayOf((cx - dx * half).toFloat(), (cy - dy * half).toFloat(), (cx + dx * half).toFloat(), (cy + dy * half).toFloat())
    }
}

/**
 * What a whole Hailbell screen is painted with, behind everything on it: the dashboard's gradient
 * when it set two colours, else the one background colour. Bars and the composer area paint
 * nothing of their own over a gradient ([ChatTheme.surface] is then clear), so it runs unbroken
 * from the top edge to the bottom one.
 */
internal fun Modifier.backdrop(theme: ChatTheme): Modifier {
    val end = theme.backgroundEnd ?: return background(theme.background)
    val colors = listOf(theme.background, end)
    return drawBehind {
        val l = Look.line(theme.backgroundAngle, size.width, size.height)
        drawRect(Brush.linearGradient(colors, Offset(l[0], l[1]), Offset(l[2], l[3])))
    }
}

/**
 * The status and navigation bars over a Hailbell screen: see-through, with icons that suit the
 * screen's look rather than the phone's.
 */
internal fun ComponentActivity.hailbellBars(theme: ChatTheme) {
    // Nothing set anywhere and the screen follows the phone: exactly what it did before.
    if (Hailbell.supportBackground == null && Hailbell.darkMode == null && theme.backgroundEnd == null && theme.dark == Look.systemNight(this)) {
        enableEdgeToEdge()
        return
    }
    val clear = AndroidColor.TRANSPARENT
    if (theme.dark) enableEdgeToEdge(SystemBarStyle.dark(clear), SystemBarStyle.dark(clear))
    else enableEdgeToEdge(SystemBarStyle.light(clear, clear), SystemBarStyle.light(clear, clear))
}

/** Keeps the bars right when the look changes while the screen is up (the dashboard's answer arrives). */
@Composable
internal fun HailbellBars(theme: ChatTheme) {
    val activity = LocalContext.current as? ComponentActivity ?: return
    LaunchedEffect(theme.dark, theme.backgroundEnd != null) { activity.hailbellBars(theme) }
}
