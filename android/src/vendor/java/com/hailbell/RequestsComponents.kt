package com.hailbell

import android.icu.text.CompactDecimalFormat
import android.text.format.DateUtils
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Construction
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.RemoveCircle
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.util.Locale

// The small pieces the Requests screens share: the status chip, the vote buttons, the Team badge,
// the menu on someone's post and the line that reports a failed action.

/** The surface of a card on the board: one step up from the background. */
internal val ChatTheme.card: Color get() = incoming
internal val ChatTheme.hairline: Color get() = primary.copy(alpha = 0.09f)

internal val REQUEST_CARD = RoundedCornerShape(20.dp)

/**
 * Material's own pieces (menus, dialogs, the pull-to-refresh mark, ripples) in the chat's colors,
 * so they match the board in light and dark.
 */
@Composable
internal fun RequestsMaterial(theme: ChatTheme, content: @Composable () -> Unit) {
    val base = if (theme.dark) darkColorScheme() else lightColorScheme()
    val raised = if (theme.dark) Color(0xFF2C2C2E) else Color.White
    MaterialTheme(
        colorScheme = base.copy(
            primary = theme.accent, onPrimary = theme.onAccent,
            background = theme.background, onBackground = theme.primary,
            surface = raised, onSurface = theme.primary, onSurfaceVariant = theme.secondary,
            surfaceContainer = raised, surfaceContainerHigh = raised, surfaceContainerHighest = raised,
            surfaceContainerLow = raised, surfaceContainerLowest = raised, surfaceTint = Color.Transparent,
            error = RED,
        ),
        content = content,
    )
}

internal val RED = Color(0xFFFF3B30)
internal val REQUEST_GREEN = Color(0xFF34C759)

internal val RequestStatus.icon: ImageVector
    get() = when (this) {
        RequestStatus.IN_REVIEW -> Icons.Filled.Visibility
        RequestStatus.PLANNED -> Icons.Filled.Event
        RequestStatus.IN_PROGRESS -> Icons.Filled.Construction
        RequestStatus.COMPLETED -> Icons.Filled.CheckCircle
        RequestStatus.NOT_PLANNED -> Icons.Filled.RemoveCircle
    }

/**
 * Each status has its own tint, dark enough to read on its own pale fill in light mode and light
 * enough on a dark one. The same values as the iOS SDK.
 */
internal fun RequestStatus.tint(dark: Boolean): Color = when (this) {
    RequestStatus.IN_REVIEW -> if (dark) Color(0xFFB0ABFF) else Color(0xFF4A45BD)
    RequestStatus.PLANNED -> if (dark) Color(0xFF73B5FF) else Color(0xFF0A5EC7)
    RequestStatus.IN_PROGRESS -> if (dark) Color(0xFFFFAD54) else Color(0xFFA84D00)
    RequestStatus.COMPLETED -> if (dark) Color(0xFF66D482) else Color(0xFF177533)
    RequestStatus.NOT_PLANNED -> if (dark) Color(0xFFADB0B8) else Color(0xFF5C6169)
}

@Composable
internal fun StatusChip(status: RequestStatus, theme: ChatTheme, modifier: Modifier = Modifier) {
    val tint = status.tint(theme.dark)
    val label = L10n.text(status.labelKey)
    Row(
        modifier.clip(CircleShape).background(tint.copy(alpha = if (theme.dark) 0.2f else 0.12f))
            .padding(horizontal = 8.dp, vertical = 4.dp).clearAndSetSemantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(status.icon, null, Modifier.size(13.dp), tint = tint)
        Text(label, style = ChatType.caption.copy(fontWeight = FontWeight.SemiBold), color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** "Team", beside the name of someone who answers for the app. */
@Composable
internal fun TeamBadge(theme: ChatTheme) {
    Text(
        L10n.text("team"), style = ChatType.caption2.copy(fontWeight = FontWeight.Bold), color = theme.accent, maxLines = 1,
        modifier = Modifier.clip(CircleShape).background(theme.accent.copy(alpha = 0.14f)).padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** The picture's size beside a name. The iOS SDK draws the same. */
internal val AUTHOR_PHOTO = 22.dp

/**
 * A person's public picture, round, before their name. Nothing at all without an address, and
 * nothing again once it fails to load, so those posts look as they did before pictures. While it
 * loads the circle is already there, so the name never moves when the picture arrives. It is
 * loaded with Hailbell's own loader ([Photos]), at the size it is drawn.
 */
@Composable
internal fun AuthorPhoto(url: String?, theme: ChatTheme, modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = AUTHOR_PHOTO) {
    url ?: return
    // After a refresh forgot the failures, a row on screen tries again.
    val forgotten by FailedPhotos.forgotten.collectAsState()
    var failed by androidx.compose.runtime.remember(url, forgotten) { androidx.compose.runtime.mutableStateOf(FailedPhotos.has(url)) }
    if (failed) return
    coil.compose.AsyncImage(
        url, null, Photos.loader(androidx.compose.ui.platform.LocalContext.current),
        modifier.size(size).clip(CircleShape).background(theme.hairline).border(0.5.dp, theme.hairline, CircleShape),
        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
        onError = {
            // Hidden in this row either way; remembered only when the server said there is none.
            FailedPhotos.failed(url, it.result.throwable)
            failed = true
        },
    )
}

/** "Waiting for review", on a post only its author can see yet. */
@Composable
internal fun PendingNote(theme: ChatTheme) {
    Row(
        Modifier.semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(Icons.Filled.Schedule, null, Modifier.size(13.dp), tint = theme.secondary)
        Text(L10n.text("waitingReview"), style = ChatType.caption.copy(fontWeight = FontWeight.Medium), color = theme.secondary)
    }
}

/** How the screens write numbers and times, in the phone's own format. */
internal object RequestsText {
    private var compactLocale: Locale? = null
    private var compact: CompactDecimalFormat? = null

    /** 351, then 1.2K (or the phone's own short form, such as "1,2 mil"). */
    fun count(n: Int): String = RequestsFormat.count(n) {
        runCatching {
            val locale = Locale.getDefault()
            if (compact == null || compactLocale != locale) {
                compactLocale = locale
                compact = CompactDecimalFormat.getInstance(locale, CompactDecimalFormat.CompactStyle.SHORT).apply { maximumFractionDigits = 1 }
            }
            compact!!.format(it.toLong())
        }.getOrElse { _ -> RequestsFormat.plainCompact(it) }
    }

    private fun number(n: Int): String = NumberFormat.getIntegerInstance().format(n)

    fun votes(n: Int): String = RequestsFormat.votes(n, ::number)

    fun comments(n: Int): String = RequestsFormat.comments(n, ::number)

    fun voteLabel(votes: Int, voted: Boolean): String = RequestsFormat.voteLabel(votes, voted, ::number)

    fun tabTitle(tab: RequestsTab, counts: RequestCounts?): String = RequestsFormat.tabTitle(tab, counts, ::count)

    /** "2 hr. ago". Nothing in the future: a phone clock a little behind the server's still reads as just now. */
    fun age(createdAt: Double, now: Long = System.currentTimeMillis()): String =
        DateUtils.getRelativeTimeSpanString(minOf(createdAt.toLong(), now - 1000), now, DateUtils.SECOND_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()
}

/** [RequestsText.age] that keeps up while it is on screen, so "57 sec. ago" doesn't stay for minutes. */
@Composable
internal fun rememberAge(createdAt: Double): String {
    val age by androidx.compose.runtime.produceState(RequestsText.age(createdAt), createdAt) {
        while (true) {
            value = RequestsText.age(createdAt)
            kotlinx.coroutines.delay(30_000)
        }
    }
    return age
}

/** The vote box at the end of a row: an up chevron over the count, tinted once I voted. */
@Composable
internal fun VoteBox(votes: Int, voted: Boolean, theme: ChatTheme, modifier: Modifier = Modifier, onVote: () -> Unit) {
    val view = LocalView.current
    val shape = RoundedCornerShape(12.dp)
    val fill by animateColorAsState(if (voted) theme.accent.copy(alpha = 0.16f) else theme.card, label = "vote fill")
    val ink by animateColorAsState(if (voted) theme.accent else theme.primary, label = "vote ink")
    val label = RequestsText.voteLabel(votes, voted)
    Column(
        modifier.clip(shape).background(fill).border(1.dp, if (voted) theme.accent.copy(alpha = 0.5f) else Color.Transparent, shape)
            .clickable {
                view.haptic(Haptic.VOTE)
                onVote()
            }
            .defaultMinSize(minWidth = 52.dp, minHeight = 50.dp).padding(horizontal = 4.dp, vertical = 4.dp)
            .clearAndSetSemantics { contentDescription = label; role = Role.Button; selected = voted },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Filled.KeyboardArrowUp, null, Modifier.size(20.dp), tint = ink)
        RollingCount(votes) { Text(RequestsText.count(it), style = ChatType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = ink, maxLines = 1) }
    }
}

/** The larger vote button on a request's own screen: filled with the accent once I voted. */
@Composable
internal fun VoteButton(votes: Int, voted: Boolean, theme: ChatTheme, onVote: () -> Unit) {
    val view = LocalView.current
    val fill by animateColorAsState(if (voted) theme.accent else theme.accent.copy(alpha = 0.14f), label = "vote fill")
    val ink by animateColorAsState(if (voted) theme.onAccent else theme.accent, label = "vote ink")
    val label = RequestsText.voteLabel(votes, voted)
    Row(
        Modifier.clip(CircleShape).background(fill)
            .clickable {
                view.haptic(Haptic.VOTE)
                onVote()
            }
            .defaultMinSize(minHeight = 44.dp).padding(horizontal = 16.dp)
            .clearAndSetSemantics { contentDescription = label; role = Role.Button; selected = voted },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Filled.KeyboardArrowUp, null, Modifier.size(20.dp), tint = ink)
        RollingCount(votes) { Text(RequestsText.count(it), style = ChatType.headline, color = ink, maxLines = 1) }
        // Both words share one slot, so the button keeps its width when it flips.
        Box(contentAlignment = Alignment.Center) {
            val style = ChatType.subheadline.copy(fontWeight = FontWeight.SemiBold)
            Text(L10n.text("vote"), style = style, color = ink.copy(alpha = if (voted) 0f else ink.alpha), maxLines = 1)
            Text(L10n.text("voted"), style = style, color = ink.copy(alpha = if (voted) ink.alpha else 0f), maxLines = 1)
        }
    }
}

/** A count that rolls up or down to its new value. */
@Composable
private fun RollingCount(n: Int, content: @Composable (Int) -> Unit) {
    AnimatedContent(
        n, label = "count",
        transitionSpec = {
            if (targetState > initialState) (slideInVertically { it / 2 } + fadeIn()) togetherWith (slideOutVertically { -it / 2 } + fadeOut())
            else (slideInVertically { -it / 2 } + fadeIn()) togetherWith (slideOutVertically { it / 2 } + fadeOut())
        },
    ) { content(it) }
}

/**
 * What can be done to a post: Delete when it is mine, Report and "Hide this person" when it is not
 * (Google Play and the App Store ask for both on anything users write). The team's posts can be
 * reported but not hidden. Goes inside a DropdownMenu; [close] shuts it.
 */
@Composable
internal fun PostMenuItems(mine: Boolean, team: Boolean, close: () -> Unit, onReport: () -> Unit, onHide: () -> Unit, onDelete: () -> Unit) {
    @Composable
    fun item(text: String, icon: ImageVector, destructive: Boolean, action: () -> Unit) {
        val color = if (destructive) RED else MaterialTheme.colorScheme.onSurface
        val view = LocalView.current
        DropdownMenuItem(
            text = { Text(text, style = ChatType.body, color = color) },
            leadingIcon = { Icon(icon, null, Modifier.size(20.dp), tint = color) },
            onClick = { view.haptic(Haptic.TAP); close(); action() },
        )
    }
    if (mine) {
        item(L10n.text("delete"), Icons.Filled.Delete, true, onDelete)
    } else {
        item(L10n.text("report"), Icons.Filled.Flag, false, onReport)
        if (!team) item(L10n.text("hidePerson"), Icons.Filled.VisibilityOff, true, onHide)
    }
}

/** The question before something is deleted or someone is hidden. */
internal data class PostConfirm(val kind: Kind, val target: RequestsTarget) {
    enum class Kind { DELETE, HIDE }

    val title: String
        get() = when {
            kind == Kind.HIDE -> L10n.text("hidePerson")
            target is RequestsTarget.Request -> L10n.text("deleteRequestConfirm")
            else -> L10n.text("deleteCommentConfirm")
        }

    val message: String? get() = if (kind == Kind.HIDE) L10n.text("hideConfirm") else null
    val action: String get() = if (kind == Kind.HIDE) L10n.text("hidePerson") else L10n.text("delete")
}

/** Asks before deleting or hiding, then runs [perform]. */
@Composable
internal fun PostConfirmDialog(confirm: PostConfirm?, dismiss: () -> Unit, perform: (PostConfirm) -> Unit) {
    confirm ?: return
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(confirm.title, style = ChatType.headline) },
        text = confirm.message?.let { { Text(it, style = ChatType.subheadline) } },
        confirmButton = {
            TextButton(onClick = tapped { dismiss(); perform(confirm) }) { Text(confirm.action, color = RED, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = tapped(onClick = dismiss)) { Text(L10n.text("cancel")) } },
    )
}

/**
 * Shows the store's short line (a failed vote, "Thanks. We'll take a look.") near the top for a few
 * seconds, and reads it to TalkBack. Put it last in the screen's Box.
 */
@Composable
internal fun RequestsNotice(store: RequestsStore, theme: ChatTheme, modifier: Modifier = Modifier) {
    val notice by store.notice.collectAsState()
    LaunchedEffect(notice?.id) {
        val shown = notice ?: return@LaunchedEffect
        delay(3500)
        if (store.notice.value?.id == shown.id) store.notice.value = null
    }
    AnimatedContent(
        notice, modifier.fillMaxWidth(), label = "notice", contentKey = { it?.id },
        transitionSpec = { (slideInVertically { -it } + fadeIn()) togetherWith (slideOutVertically { -it } + fadeOut()) },
    ) { shown ->
        if (shown == null) {
            Spacer(Modifier.fillMaxWidth().height(0.dp))
            return@AnimatedContent
        }
        val shape = RoundedCornerShape(16.dp)
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), Alignment.TopCenter) {
            Row(
                Modifier.shadow(8.dp, shape).clip(shape).background(if (theme.dark) Color(0xFF2C2C2E) else Color.White)
                    .border(1.dp, theme.hairline, shape).clickable(onClick = tapped { store.notice.value = null })
                    .padding(horizontal = 14.dp, vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(if (shown.isError) Icons.Filled.Error else Icons.Filled.CheckCircle, null, Modifier.size(20.dp), tint = if (shown.isError) RED else REQUEST_GREEN)
                Text(shown.text, style = ChatType.subheadline.copy(fontWeight = FontWeight.Medium), color = theme.primary)
            }
        }
    }
}

/** Grey bars where rows will be, at the rows' own size, while the first page loads. */
@Composable
internal fun RequestRowSkeleton(theme: ChatTheme) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp).clearAndSetSemantics {},
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Bar(theme.card, Modifier.size(190.dp, 16.dp))
            Bar(theme.card, Modifier.fillMaxWidth().height(12.dp))
            Bar(theme.card, Modifier.size(84.dp, 20.dp))
        }
        Bar(theme.card, Modifier.size(52.dp, 50.dp), 12.dp)
    }
}

@Composable
internal fun Bar(color: Color, modifier: Modifier, corner: Dp = 5.dp) {
    Box(modifier.clip(RoundedCornerShape(corner)).background(color))
}

@Composable
internal fun Hairline(theme: ChatTheme, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(theme.hairline))
}

/** A symbol, a line and maybe a button, where a list has nothing to show. */
@Composable
internal fun EmptyNote(
    icon: ImageVector, title: String, theme: ChatTheme, modifier: Modifier = Modifier,
    button: String? = null, prominent: Boolean = false, action: () -> Unit = {},
) {
    Column(
        modifier.fillMaxWidth().padding(start = 32.dp, end = 32.dp, top = 72.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(64.dp).background(theme.accent.copy(alpha = 0.12f), CircleShape), Alignment.Center) {
            Icon(icon, null, Modifier.size(30.dp), tint = theme.accent)
        }
        Text(title, style = ChatType.headline, color = theme.primary, textAlign = TextAlign.Center)
        if (button != null) {
            Row(
                Modifier.clip(CircleShape).background(if (prominent) theme.accent else theme.accent.copy(alpha = 0.14f))
                    .clickable(role = Role.Button, onClick = tapped(onClick = action)).defaultMinSize(minHeight = 44.dp).padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val ink = if (prominent) theme.onAccent else theme.accent
                if (prominent) Icon(Icons.Filled.Add, null, Modifier.size(18.dp), tint = ink)
                Text(button, style = ChatType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = ink)
            }
        }
    }
}

/** A round button in a top bar: close, back, new request, more. */
@Composable
internal fun BarButton(icon: ImageVector, label: String, theme: ChatTheme, tint: Color = theme.primary, onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button, onClick = tapped(onClick = onClick)).semantics { contentDescription = label },
        Alignment.Center,
    ) {
        Box(Modifier.size(36.dp).background(theme.card, CircleShape), Alignment.Center) {
            Icon(icon, null, Modifier.size(20.dp), tint = tint)
        }
    }
}

/** The bar at the top of a Requests screen: a button at each end and the title between them. */
@Composable
internal fun RequestsTopBar(title: String, theme: ChatTheme, start: @Composable () -> Unit = {}, end: @Composable () -> Unit = {}) {
    Box(Modifier.fillMaxWidth().background(theme.surface).padding(horizontal = 8.dp).defaultMinSize(minHeight = 52.dp), Alignment.Center) {
        Text(
            title, style = ChatType.headline, color = theme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(horizontal = 56.dp),
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            start()
            Spacer(Modifier.weight(1f))
            end()
        }
    }
}
