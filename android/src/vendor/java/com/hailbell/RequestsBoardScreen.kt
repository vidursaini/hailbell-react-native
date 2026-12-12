package com.hailbell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The Requests list: search, the Open and Done tabs, the sort menu, the rows, and the buttons for a
 * new request and for the chat. The same layout and wording as the iOS SDK's RequestsBoard.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun RequestsBoard(
    store: RequestsStore, theme: ChatTheme,
    /** The owner's word for "Requests". */
    label: String?,
    /** The floating button that opens the chat. */
    chatButton: Boolean,
    /** Closes the whole screen (the board is the first screen of `Hailbell.open`). Null when there is nothing to close. */
    onClose: (() -> Unit)?,
    /** Goes back to the chat the board was opened from. */
    onBack: (() -> Unit)?,
    onOpen: (String) -> Unit, onChat: () -> Unit, onCompose: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(RequestsTab.OPEN) }
    var sort by rememberSaveable { mutableStateOf(RequestsSort.VOTES) }
    var query by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }
    val key = RequestsListKey(tab, sort, query)
    // This screen, to the store: what it shows loads again after Hailbell.reset().
    val viewer = remember { Any() }
    val scope = rememberCoroutineScope()
    val lists by store.lists.collectAsState()
    val byId by store.byId.collectAsState()
    val counts by store.counts.collectAsState()
    val state = lists[key] ?: RequestsStore.ListState()
    val rows = state.ids.mapNotNull { byId[it] }
    var confirm by remember { mutableStateOf<PostConfirm?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    val list = rememberLazyListState()

    // What is typed settles for a moment before it is searched.
    LaunchedEffect(search) {
        val q = search.trim()
        if (q == query) return@LaunchedEffect
        delay(350)
        query = q
    }
    LaunchedEffect(key) {
        store.watch(key, viewer)
        store.load(key)
    }
    DisposableEffect(Unit) { onDispose { store.unwatch(viewer) } }
    // A row that arrives above the first one (a request just posted) would sit just off screen:
    // the list holds on to the row it was showing. At the top, it stays at the top.
    val first = rows.firstOrNull()?.id
    LaunchedEffect(first) {
        if (list.firstVisibleItemIndex in 1..2 && !list.isScrollInProgress) list.animateScrollToItem(0)
    }

    Box(Modifier.fillMaxSize().background(theme.surface)) {
        Column(Modifier.fillMaxSize()) {
            RequestsTopBar(
                RequestsConfig.title(label), theme,
                start = {
                    if (onBack != null) BarButton(Icons.AutoMirrored.Filled.ArrowBack, L10n.text("back"), theme, onClick = onBack)
                    else if (onClose != null) BarButton(Icons.Filled.Close, L10n.text("closeRequests"), theme, onClick = onClose)
                },
                end = { BarButton(Icons.Filled.Add, L10n.text("newRequest"), theme, tint = theme.accent, onClick = onCompose) },
            )
            Controls(theme, label, search, { search = it }, tab, { tab = it }, sort, { sort = it }, counts)
            PullToRefreshBox(
                refreshing,
                onRefresh = {
                    scope.launch {
                        refreshing = true
                        store.refresh(key)
                        refreshing = false
                    }
                },
                Modifier.weight(1f).fillMaxWidth(),
            ) {
                LazyColumn(
                    Modifier.fillMaxSize(), state = list,
                    // Room for the floating chat button under the last row.
                    contentPadding = PaddingValues(bottom = if (chatButton) 88.dp else 16.dp),
                ) {
                    if (state.failed != null && rows.isNotEmpty()) item("saved") { SavedCopyNote(theme, Modifier.animateItem()) }
                    if (rows.isEmpty()) {
                        item("placeholder") { Placeholder(state, key, theme, retry = { scope.launch { store.load(key) } }, onCompose) }
                    } else {
                        items(rows, key = { it.id }) { r ->
                            Column(Modifier.animateItem()) {
                                RequestRow(
                                    r, theme, open = { onOpen(r.id) }, vote = { store.toggleVote(r.id) },
                                    onReport = { scope.launch { store.report(RequestsTarget.Request(r.id)) } },
                                    onHide = { confirm = PostConfirm(PostConfirm.Kind.HIDE, RequestsTarget.Request(r.id)) },
                                    onDelete = { confirm = PostConfirm(PostConfirm.Kind.DELETE, RequestsTarget.Request(r.id)) },
                                )
                                Hairline(theme, Modifier.padding(start = 16.dp))
                            }
                        }
                        if (state.next != null) item("more") {
                            Box(Modifier.fillMaxWidth().padding(vertical = 20.dp).animateItem(), Alignment.Center) {
                                if (state.moreFailed) {
                                    // The next page failed: a retry, instead of a spinner nothing is behind.
                                    Text(
                                        L10n.text("retry"), style = ChatType.subheadline.copy(fontWeight = FontWeight.Medium), color = theme.accent,
                                        modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = tapped { store.retryMore(key) }).padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                } else {
                                    CircularProgressIndicator(Modifier.size(22.dp), color = theme.secondary, strokeWidth = 2.dp)
                                }
                            }
                            // Asked again when the first page was reloaded under it, or after a retry.
                            if (!state.moreFailed) LaunchedEffect(key, state.next, state.loading) { store.loadMore(key) }
                        }
                    }
                }
            }
        }
        if (chatButton) ChatFab(theme, onChat, Modifier.align(Alignment.BottomEnd))
        RequestsNotice(store, theme, Modifier.align(Alignment.TopCenter).padding(top = 52.dp))
    }
    PostConfirmDialog(confirm, { confirm = null }) { c ->
        val target = c.target as? RequestsTarget.Request ?: return@PostConfirmDialog
        scope.launch {
            if (c.kind == PostConfirm.Kind.DELETE) store.delete(target, target.id) else store.hideAuthor(target, target.id)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Controls(
    theme: ChatTheme, label: String?, search: String, onSearch: (String) -> Unit,
    tab: RequestsTab, onTab: (RequestsTab) -> Unit, sort: RequestsSort, onSort: (RequestsSort) -> Unit, counts: RequestCounts?,
) {
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    Column(Modifier.fillMaxWidth().background(theme.surface)) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(theme.card)
                    .clickable(interactionSource = null, indication = null) { focus.requestFocus() }
                    .defaultMinSize(minHeight = 40.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Filled.Search, null, Modifier.size(20.dp), tint = theme.secondary)
                Box(Modifier.weight(1f).padding(vertical = 9.dp)) {
                    if (search.isEmpty()) Text(RequestsConfig.searchPrompt(label), style = ChatType.body, color = theme.secondary.copy(alpha = 0.6f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    BasicTextField(
                        search, onSearch, Modifier.fillMaxWidth().focusRequester(focus),
                        textStyle = ChatType.body.copy(color = theme.primary), cursorBrush = SolidColor(theme.accent), singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
                        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                    )
                }
                if (search.isNotEmpty()) {
                    Icon(
                        Icons.Filled.Cancel, L10n.text("cancel"), tint = theme.secondary,
                        modifier = Modifier.size(28.dp).clip(CircleShape).clickable(onClick = tapped { onSearch("") }).padding(4.dp),
                    )
                }
            }
            // Large text: the sort menu takes its own line rather than squeezing the tabs.
            if (LocalDensity.current.fontScale >= 1.3f) {
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Tabs(tab, onTab, counts, theme, Modifier.fillMaxWidth())
                    SortMenu(sort, onSort, theme)
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Tabs(tab, onTab, counts, theme, Modifier.weight(1f))
                    SortMenu(sort, onSort, theme)
                }
            }
        }
        Hairline(theme)
    }
}

/** Open and Done, drawn as one control with two halves, like the iOS segmented picker. */
@Composable
private fun Tabs(tab: RequestsTab, onTab: (RequestsTab) -> Unit, counts: RequestCounts?, theme: ChatTheme, modifier: Modifier) {
    Row(modifier.clip(RoundedCornerShape(9.dp)).background(theme.card).padding(2.dp)) {
        for (t in RequestsTab.entries) {
            val on = t == tab
            val shape = RoundedCornerShape(7.dp)
            Box(
                Modifier.weight(1f)
                    .then(if (on) Modifier.shadow(if (theme.dark) 0.dp else 2.dp, shape).background(if (theme.dark) Color(0xFF636366) else Color.White, shape) else Modifier)
                    .clip(shape)
                    // The tab that is already showing does nothing, so it is not felt either.
                    .clickable(role = Role.Tab, onClick = if (on) ({}) else tapped { onTab(t) })
                    .defaultMinSize(minHeight = 32.dp).padding(horizontal = 6.dp, vertical = 5.dp).semantics { selected = on },
                Alignment.Center,
            ) {
                Text(
                    RequestsText.tabTitle(t, counts), color = theme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = ChatType.footnote.copy(fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium),
                )
            }
        }
    }
}

@Composable
private fun SortMenu(sort: RequestsSort, onSort: (RequestsSort) -> Unit, theme: ChatTheme) {
    var open by remember { mutableStateOf(false) }
    val current = L10n.text(sort.labelKey)
    Box {
        Row(
            Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.DropdownList, onClick = tapped { open = true }).padding(horizontal = 4.dp, vertical = 6.dp)
                .clearAndSetSemantics { contentDescription = L10n.text("sortBy"); stateDescription = current },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(current, style = ChatType.subheadline.copy(fontWeight = FontWeight.Medium), color = theme.accent, maxLines = 1)
            Icon(Icons.Filled.UnfoldMore, null, Modifier.size(16.dp), tint = theme.accent)
        }
        DropdownMenu(open, { open = false }) {
            for (s in RequestsSort.entries) {
                DropdownMenuItem(
                    text = { Text(L10n.text(s.labelKey), style = ChatType.body, fontWeight = if (s == sort) FontWeight.SemiBold else FontWeight.Normal) },
                    onClick = tapped { open = false; onSort(s) },
                    modifier = Modifier.semantics { selected = s == sort },
                )
            }
        }
    }
}

@Composable
private fun SavedCopyNote(theme: ChatTheme, modifier: Modifier) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Filled.WifiOff, null, Modifier.size(15.dp), tint = theme.secondary)
        Text(L10n.text("showingSaved"), style = ChatType.footnote, color = theme.secondary)
    }
}

/** What shows instead of rows: the loading bars, "no results", the empty board, or a retry. */
@Composable
private fun Placeholder(state: RequestsStore.ListState, key: RequestsListKey, theme: ChatTheme, retry: () -> Unit, onCompose: () -> Unit) {
    when {
        state.failed != null -> EmptyNote(Icons.Filled.WifiOff, L10n.text("requestsOffline"), theme, button = L10n.text("retry"), action = retry)
        !state.loaded -> Column {
            repeat(6) {
                RequestRowSkeleton(theme)
                Hairline(theme, Modifier.padding(start = 16.dp))
            }
        }
        key.query.isNotEmpty() -> EmptyNote(Icons.Filled.Search, L10n.text("noResults"), theme)
        key.tab == RequestsTab.DONE -> EmptyNote(Icons.Filled.CheckCircleOutline, L10n.text("emptyDone"), theme)
        else -> EmptyNote(Icons.Outlined.Lightbulb, L10n.text("emptyBoard"), theme, button = L10n.text("newRequest"), prominent = true, action = onCompose)
    }
}

/**
 * One request in the list: its title, two lines of its text, its status and comments, and the vote
 * box. A long press opens what can be done to it (report, hide its author, or delete my own).
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun RequestRow(
    request: FeatureRequest, theme: ChatTheme, open: () -> Unit, vote: () -> Unit,
    onReport: () -> Unit, onHide: () -> Unit, onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.weight(1f)) {
            Column(
                Modifier.fillMaxWidth().combinedClickable(onClick = tapped(onClick = open), onLongClick = { menu = true }, onLongClickLabel = L10n.text("more"))
                    .padding(start = 16.dp, top = 14.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(request.title, style = ChatType.body.copy(fontWeight = FontWeight.SemiBold), color = theme.primary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (request.body.isNotEmpty()) {
                    Text(request.body, style = ChatType.subheadline, color = theme.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                FlowRow(
                    Modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StatusChip(request.status, theme)
                    if (request.comments > 0) {
                        val label = RequestsText.comments(request.comments)
                        Row(
                            Modifier.align(Alignment.CenterVertically).clearAndSetSemantics { contentDescription = label },
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Filled.ChatBubble, null, Modifier.size(13.dp), tint = theme.secondary)
                            Text(RequestsText.count(request.comments), style = ChatType.caption.copy(fontWeight = FontWeight.Medium), color = theme.secondary)
                        }
                    }
                    if (request.pending) PendingNote(theme)
                }
            }
            DropdownMenu(menu, { menu = false }) {
                PostMenuItems(request.mine, request.team, { menu = false }, onReport, onHide, onDelete)
            }
        }
        VoteBox(request.votes, request.voted, theme, Modifier.padding(top = 14.dp, end = 16.dp), vote)
    }
}

/** The round button at the bottom corner that opens the private chat, with the unread count. */
@Composable
private fun ChatFab(theme: ChatTheme, onChat: () -> Unit, modifier: Modifier) {
    val unread by Hailbell.unreadCount.collectAsState()
    val label = L10n.text("messageUs")
    Box(modifier.padding(end = 20.dp, bottom = 16.dp)) {
        Box(
            Modifier.shadow(8.dp, CircleShape).size(56.dp).clip(CircleShape).background(theme.accent)
                .clickable(role = Role.Button, onClick = tapped(onClick = onChat))
                .semantics { contentDescription = label; if (unread > 0) stateDescription = unread.toString() },
            Alignment.Center,
        ) { Icon(Icons.Filled.Forum, null, Modifier.size(24.dp), tint = theme.onAccent) }
        AnimatedVisibility(unread > 0, Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-4).dp), enter = fadeIn() + scaleIn(), exit = fadeOut() + scaleOut()) {
            Box(
                Modifier.defaultMinSize(minWidth = 20.dp, minHeight = 20.dp).border(2.dp, theme.background, CircleShape)
                    .background(RED, CircleShape).padding(horizontal = 5.dp).clearAndSetSemantics {},
                Alignment.Center,
            ) { Text(RequestsText.count(unread), style = ChatType.caption2.copy(fontWeight = FontWeight.Bold), color = Color.White) }
        }
    }
}
