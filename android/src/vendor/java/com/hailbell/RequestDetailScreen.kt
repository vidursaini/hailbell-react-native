package com.hailbell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One request: its card with the full text, status and vote button, then the comments, with the
 * field for a new comment pinned above the keyboard. [id] is the id it was opened with; the server
 * may answer with the request this one was merged into.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RequestDetailScreen(id: String, store: RequestsStore, chat: ChatModel, theme: ChatTheme, onBack: () -> Unit) {
    val byId by store.byId.collectAsState()
    val details by store.details.collectAsState()
    val merged by store.merged.collectAsState()
    val appName by chat.appName.collectAsState()
    val requestId = merged[id] ?: id
    val state = details[requestId] ?: RequestsStore.DetailState()
    val request = byId[requestId]
    // This screen, to the store: what it shows loads again after Hailbell.reset().
    val viewer = remember { Any() }
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    var draft by rememberSaveable { mutableStateOf("") }
    var replyingToId by rememberSaveable { mutableStateOf<String?>(null) }
    val replyingTo = replyingToId?.let { parent -> state.comments.firstOrNull { it.id == parent } }
    // The send itself lives in the store: this screen can be rebuilt (a rotation) or left while it
    // is out, and finds it there instead of offering to send the same comment again.
    val sends by store.commentSends.collectAsState()
    val outgoing = sends[requestId] ?: sends[id]
    val sending = outgoing?.busy == true
    val sendError = outgoing?.error
    // Set once I delete this request or hide its author: the screen closes when that is done.
    var leaving by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<PostConfirm?>(null) }
    var menu by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var composing by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(id) {
        store.watchDetail(id, viewer)
        store.loadDetail(id)
    }
    DisposableEffect(Unit) { onDispose { store.unwatch(viewer) } }
    // A comment I just sent: bring it into view.
    LaunchedEffect(state.comments.size) {
        if (!sending && !composing) return@LaunchedEffect
        delay(80) // the column only knows its new height after the next layout pass
        scroll.animateScrollTo(scroll.maxValue)
    }

    // My comment landed: empty the field, unless something else was typed there meanwhile. When it
    // failed the text stays in the field, so nothing typed is lost.
    LaunchedEffect(outgoing) {
        val out = outgoing ?: return@LaunchedEffect
        if (!out.sent) return@LaunchedEffect
        if (draft.trim() == out.text) {
            draft = ""
            replyingToId = null
        }
        store.clearCommentSend(requestId)
        store.clearCommentSend(id)
    }
    LaunchedEffect(leaving, state.gone) { if (leaving && state.gone) onBack() }

    val ask = rememberPostConsent(store)
    val send = send@{
        val text = draft.trim()
        if (text.isEmpty() || sending) return@send
        ask { consent -> store.sendComment(requestId, text, replyingTo, consent) }
    }

    Box(Modifier.fillMaxSize().background(theme.surface)) {
        Column(Modifier.fillMaxSize()) {
            RequestsTopBar(
                "", theme,
                start = { BarButton(Icons.AutoMirrored.Filled.ArrowBack, L10n.text("back"), theme, onClick = onBack) },
                end = {
                    if (request != null) Box {
                        BarButton(Icons.Filled.MoreHoriz, L10n.text("more"), theme, tint = theme.accent) { menu = true }
                        DropdownMenu(menu, { menu = false }) {
                            val target = RequestsTarget.Request(request.id)
                            PostMenuItems(
                                request.mine, request.team, { menu = false },
                                onReport = { scope.launch { store.report(target) } },
                                onHide = { confirm = PostConfirm(PostConfirm.Kind.HIDE, target) },
                                onDelete = { confirm = PostConfirm(PostConfirm.Kind.DELETE, target) },
                            )
                        }
                    }
                },
            )
            PullToRefreshBox(
                refreshing,
                onRefresh = {
                    scope.launch {
                        refreshing = true
                        store.refreshDetail(id)
                        refreshing = false
                    }
                },
                Modifier.weight(1f).fillMaxWidth(),
            ) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    when {
                        request != null -> {
                            RequestCard(request, appName, theme) { store.toggleVote(request.id) }
                            Comments(
                                state, appName, theme, retry = { scope.launch { store.loadDetail(id) } },
                                onReply = {
                                    replyingToId = it.id
                                    runCatching { focus.requestFocus(); keyboard?.show() }
                                },
                                onReport = { scope.launch { store.report(RequestsTarget.Comment(it.id)) } },
                                onHide = { confirm = PostConfirm(PostConfirm.Kind.HIDE, RequestsTarget.Comment(it.id)) },
                                onDelete = { confirm = PostConfirm(PostConfirm.Kind.DELETE, RequestsTarget.Comment(it.id)) },
                            )
                        }
                        state.gone -> EmptyNote(Icons.Filled.Inbox, L10n.text("requestGone"), theme)
                        state.failed != null -> EmptyNote(Icons.Filled.WifiOff, L10n.text("requestsOffline"), theme, button = L10n.text("retry")) {
                            scope.launch { store.loadDetail(id) }
                        }
                        else -> LoadingCard(theme)
                    }
                }
            }
            if (request != null) {
                CommentField(
                    draft, { draft = it.take(RequestsLimits.COMMENT); store.clearCommentSend(requestId); store.clearCommentSend(id) }, sending, sendError,
                    replyingTo?.author?.displayName(appName), { replyingToId = null }, focus, { composing = it }, theme, send,
                )
            }
        }
        RequestsNotice(store, theme, Modifier.align(Alignment.TopCenter).padding(top = 52.dp))
    }
    PostConfirmDialog(confirm, { confirm = null }) { c ->
        // The request itself going leaves nothing to show here. The store does the work and marks
        // it gone, so the screen closes even if it was rebuilt while the call was out.
        val whole = c.target is RequestsTarget.Request
        if (whole) leaving = true
        scope.launch {
            val done = if (c.kind == PostConfirm.Kind.DELETE) store.delete(c.target, requestId) else store.hideAuthor(c.target, requestId)
            if (!done && whole) leaving = false
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RequestCard(r: FeatureRequest, appName: String, theme: ChatTheme, vote: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(REQUEST_CARD).background(theme.card).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(r.title, style = ChatType.title3, color = theme.primary, modifier = Modifier.semantics { heading() })
        if (r.body.isNotEmpty()) {
            SelectionContainer { Text(r.body, style = ChatType.body, color = theme.primary.copy(alpha = 0.85f)) }
        }
        Byline(r.author, r.createdAt, appName, theme)
        if (r.pending) PendingNote(theme)
        // Large text: the vote button drops under the status rather than squeezing it.
        FlowRow(
            Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.align(Alignment.CenterVertically)) { StatusChip(r.status, theme) }
            VoteButton(r.votes, r.voted, theme, vote)
        }
    }
}

/** Who wrote it and how long ago, in one quiet line. */
@Composable
private fun Byline(author: RequestAuthor, createdAt: Double, appName: String, theme: ChatTheme) {
    Row(
        Modifier.semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AuthorPhoto(author.photoUrl, theme)
        Text(author.displayName(appName), style = ChatType.footnote, color = theme.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (author.team) TeamBadge(theme)
        Text("·", style = ChatType.footnote, color = theme.secondary, modifier = Modifier.clearAndSetSemantics {})
        Text(rememberAge(createdAt), style = ChatType.footnote, color = theme.secondary, maxLines = 1)
    }
}

@Composable
private fun LoadingCard(theme: ChatTheme) {
    Column(
        Modifier.fillMaxWidth().clip(REQUEST_CARD).background(theme.card).padding(16.dp).clearAndSetSemantics {},
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Bar(theme.hairline, Modifier.size(220.dp, 20.dp), 6.dp)
        Bar(theme.hairline, Modifier.fillMaxWidth().height(14.dp))
        Bar(theme.hairline, Modifier.fillMaxWidth().height(14.dp))
        Bar(theme.hairline, Modifier.size(160.dp, 14.dp))
    }
}

@Composable
private fun Comments(
    state: RequestsStore.DetailState, appName: String, theme: ChatTheme, retry: () -> Unit,
    onReply: (RequestComment) -> Unit, onReport: (RequestComment) -> Unit, onHide: (RequestComment) -> Unit, onDelete: (RequestComment) -> Unit,
) {
    val threads = remember(state.comments) { CommentThread.build(state.comments) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(L10n.text("comments"), style = ChatType.headline, color = theme.primary, modifier = Modifier.padding(horizontal = 4.dp).semantics { heading() })
        if (threads.isEmpty()) {
            Box(Modifier.fillMaxWidth().clip(REQUEST_CARD).background(theme.card).padding(vertical = 20.dp), Alignment.Center) {
                when {
                    state.loaded -> Text(L10n.text("noComments"), style = ChatType.subheadline, color = theme.secondary)
                    state.failed != null -> Text(
                        L10n.text("retry"), style = ChatType.subheadline.copy(fontWeight = FontWeight.Medium), color = theme.accent,
                        modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = tapped(onClick = retry)).padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                    else -> CircularProgressIndicator(Modifier.size(22.dp), color = theme.secondary, strokeWidth = 2.dp)
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().clip(REQUEST_CARD).background(theme.card)) {
                threads.forEachIndexed { index, thread ->
                    if (index > 0) Hairline(theme, Modifier.padding(start = 16.dp))
                    CommentRow(thread.comment, appName, theme, onReply, onReport, onHide, onDelete)
                    for (reply in thread.replies) {
                        Row(Modifier.height(IntrinsicSize.Min)) {
                            // The line that ties a reply to the comment above it.
                            Box(Modifier.padding(start = 18.dp, top = 8.dp, bottom = 8.dp).width(2.dp).fillMaxHeight().background(theme.hairline, CircleShape))
                            CommentRow(reply, appName, theme, onReply, onReport, onHide, onDelete)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CommentRow(
    c: RequestComment, appName: String, theme: ChatTheme,
    onReply: (RequestComment) -> Unit, onReport: (RequestComment) -> Unit, onHide: (RequestComment) -> Unit, onDelete: (RequestComment) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().combinedClickable(onClick = {}, onLongClick = { menu = true }, onLongClickLabel = L10n.text("more"), indication = null, interactionSource = null)
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // The name and badge take what the time and the menu leave, so those two sit at the end.
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AuthorPhoto(c.author.photoUrl, theme)
                Text(
                    c.author.displayName(appName), style = ChatType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = theme.primary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                if (c.author.team) TeamBadge(theme)
            }
            Text(rememberAge(c.createdAt), style = ChatType.caption, color = theme.secondary, maxLines = 1)
            Box {
                Box(
                    Modifier.size(40.dp, 32.dp).clip(CircleShape).clickable(role = Role.Button, onClick = tapped { menu = true }).semantics { contentDescription = L10n.text("more") },
                    Alignment.Center,
                ) { Icon(Icons.Filled.MoreHoriz, null, Modifier.size(18.dp), tint = theme.secondary) }
                DropdownMenu(menu, { menu = false }) {
                    PostMenuItems(c.author.you, c.author.team, { menu = false }, { onReport(c) }, { onHide(c) }, { onDelete(c) })
                }
            }
        }
        Text(c.body, style = ChatType.subheadline, color = theme.primary, modifier = Modifier.padding(end = 8.dp))
        Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                L10n.text("reply"), style = ChatType.footnote.copy(fontWeight = FontWeight.SemiBold), color = theme.accent,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button, onClick = tapped { onReply(c) }).padding(vertical = 4.dp).padding(end = 8.dp),
            )
            if (c.pending) PendingNote(theme)
        }
    }
}

/** The field for a new comment, with who it answers and why the last send failed above it. */
@Composable
private fun CommentField(
    draft: String, onDraft: (String) -> Unit, sending: Boolean, error: String?, replyingTo: String?, cancelReply: () -> Unit,
    focus: FocusRequester, onFocus: (Boolean) -> Unit, theme: ChatTheme, send: () -> Unit,
) {
    val canSend = !sending && draft.isNotBlank()
    Column(
        Modifier.fillMaxWidth().background(theme.surface).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (error != null) Text(error, style = ChatType.footnote, color = RED, modifier = Modifier.padding(horizontal = 4.dp))
        if (replyingTo != null) {
            Row(Modifier.padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(3.dp, 18.dp).background(theme.accent, CircleShape))
                Text(
                    L10n.text("replyingTo", mapOf("name" to replyingTo)), style = ChatType.footnote.copy(fontWeight = FontWeight.SemiBold),
                    color = theme.accent, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Box(
                    Modifier.size(44.dp, 32.dp).clip(CircleShape).clickable(role = Role.Button, onClick = tapped(onClick = cancelReply))
                        .semantics { contentDescription = L10n.text("cancelReply") },
                    Alignment.Center,
                ) {
                    Box(Modifier.size(24.dp).background(theme.primary.copy(alpha = 0.08f), CircleShape), Alignment.Center) {
                        Icon(Icons.Filled.Close, null, Modifier.size(13.dp), tint = theme.secondary)
                    }
                }
            }
        }
        Row(
            glass(Modifier.fillMaxWidth().heightIn(min = 36.dp), RoundedCornerShape(18.dp), theme)
                .padding(start = 12.dp, end = if (canSend || sending) 4.dp else 12.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Box(Modifier.weight(1f).padding(vertical = 7.dp)) {
                if (draft.isEmpty()) Text(L10n.text("addComment"), style = ChatType.body, color = theme.secondary.copy(alpha = 0.5f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                BasicTextField(
                    draft, onDraft, Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { onFocus(it.isFocused) },
                    textStyle = ChatType.body.copy(color = theme.primary), cursorBrush = SolidColor(theme.accent), maxLines = 5,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                )
            }
            // Like the chat's field: the send button only shows once there is something to send.
            AnimatedVisibility(canSend || sending, enter = fadeIn() + scaleIn(), exit = fadeOut() + scaleOut()) {
                Box(
                    Modifier.padding(start = 6.dp, bottom = 4.dp).size(28.dp).clip(CircleShape).background(theme.accent)
                        .clickable(enabled = canSend, role = Role.Button, onClick = tapped(onClick = send)).semantics { contentDescription = L10n.text("send") },
                    Alignment.Center,
                ) {
                    if (sending) CircularProgressIndicator(Modifier.size(14.dp), color = theme.onAccent, strokeWidth = 2.dp)
                    else Icon(Icons.Filled.ArrowUpward, null, Modifier.size(18.dp), tint = theme.onAccent)
                }
            }
        }
    }
}
