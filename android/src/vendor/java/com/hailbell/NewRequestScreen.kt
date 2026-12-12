package com.hailbell

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay

/**
 * The sheet for a new request: a title and optional details. While the title is typed it offers up
 * to three requests that already say the same, each with "Vote for this instead". [onOpen] shows a
 * request on the board (after voting for an existing one instead); [onDone] closes the sheet.
 * [postAs] is the name the board would show for this person, and [postAsPhoto] the picture with it:
 * while the name is set, a switch under the details lets them post this one without either. Until the SDK knows that name (the session has
 * not answered yet for this person), Post waits for it, so a choice to hide the name is never lost.
 */
@Composable
internal fun NewRequestScreen(
    store: RequestsStore, theme: ChatTheme, postAs: String?, postAsPhoto: String?, onOpen: (String) -> Unit, onDone: () -> Unit,
) {
    var title by rememberSaveable { mutableStateOf("") }
    var details by rememberSaveable { mutableStateOf("") }
    var similar by remember { mutableStateOf<List<FeatureRequest>>(emptyList()) }
    // The send itself lives in the store: this sheet can be rebuilt (a rotation) while it is out,
    // and finds it there instead of offering to send the same request again.
    val outgoing by store.requestSend.collectAsState()
    val mine = outgoing?.text == title.trim()
    // Post was tapped before the session said which name this person's request would show.
    var waiting by remember { mutableStateOf(false) }
    var nameError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val sending = outgoing?.busy == true || waiting
    val error = outgoing?.error?.takeIf { mine } ?: nameError
    val byId by store.byId.collectAsState()
    val view = LocalView.current
    val titleFocus = remember { FocusRequester() }
    val detailsFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val canSend = !sending && title.isNotBlank()
    val anonymous by Hailbell.anonymous.on.collectAsState()
    // A refused post is felt once, not again each time the sheet is rebuilt with its error still up.
    var errorFelt by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) { runCatching { titleFocus.requestFocus(); keyboard?.show() } }
    // Look for the same idea once the typing pauses.
    LaunchedEffect(title) {
        val q = title.trim()
        if (q.length < 3) {
            similar = emptyList()
            return@LaunchedEffect
        }
        delay(450)
        similar = store.similar(q)
    }

    // How the send ended. One that ended while the sheet was closed belongs to an earlier sheet:
    // it is only noted, so this one neither closes on it nor shows its error.
    LaunchedEffect(outgoing) {
        val out = outgoing ?: return@LaunchedEffect
        if (out.busy) return@LaunchedEffect
        if (out.sent && mine) {
            store.clearRequestSend()
            view.haptic(Haptic.SUCCESS)
            title = ""
            details = ""
            onDone()
        } else if (!mine) {
            store.clearRequestSend()
        } else if (out.refused && !errorFelt) {
            errorFelt = true
            view.haptic(Haptic.ERROR)
        }
    }

    val ask = rememberPostConsent(store)
    val send = tapped send@{
        if (!canSend) return@send
        errorFelt = false
        nameError = null
        val subject = title.trim()
        val description = details.trim()
        ask { consent ->
            waiting = true
            scope.launch {
                try {
                    // The switch as it stands when the name is known, which is when the request goes.
                    val went = Hailbell.postWhenNameKnown({ Hailbell.anonymous.on.value }) { hidden ->
                        store.sendRequest(subject, description, hidden, consent)
                    }
                    if (!went) nameError = L10n.text("requestsOffline")
                } finally {
                    waiting = false
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().background(theme.surface)) {
        RequestsTopBar(
            L10n.text("newRequest"), theme,
            start = { BarText(L10n.text("cancel"), theme.accent, FontWeight.Normal, enabled = !sending, onClick = tapped(onClick = onDone)) },
            end = {
                // The word and the spinner share one slot, so the bar doesn't shift while it sends.
                Box(contentAlignment = Alignment.Center) {
                    BarText(
                        L10n.text("send"), if (sending) Color.Transparent else if (canSend) theme.accent else theme.secondary.copy(alpha = 0.5f),
                        FontWeight.SemiBold, enabled = canSend, onClick = send,
                    )
                    if (sending) CircularProgressIndicator(Modifier.size(18.dp), color = theme.secondary, strokeWidth = 2.dp)
                }
            },
        )
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp).animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(Modifier.fillMaxWidth().clip(REQUEST_CARD).background(theme.card)) {
                Field(
                    title, L10n.text("requestTitlePrompt"), theme, Modifier.focusRequester(titleFocus), semiBold = true, maxLines = 3,
                    // Return moves on to the details instead of adding a line to the title.
                    options = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
                    actions = KeyboardActions(onNext = { detailsFocus.requestFocus() }),
                ) { value ->
                    if (value.contains('\n')) detailsFocus.requestFocus()
                    title = value.replace('\n', ' ').take(RequestsLimits.TITLE)
                    store.clearRequestSend()
                    nameError = null
                }
                Hairline(theme, Modifier.padding(start = 16.dp))
                Field(
                    details, L10n.text("requestBodyPrompt"), theme, Modifier.focusRequester(detailsFocus).defaultMinSize(minHeight = 110.dp), maxLines = 12,
                    options = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                ) { details = it.take(RequestsLimits.BODY) }
            }
            if (postAs != null) AnonymousRow(anonymous, postAs, postAsPhoto, theme, enabled = !sending) { on ->
                view.haptic(if (on) Haptic.ON else Haptic.OFF)
                Hailbell.anonymous.set(on)
            }
            error?.let { Text(it, style = ChatType.footnote, color = RED, modifier = Modifier.padding(horizontal = 4.dp)) }
            if (similar.isNotEmpty()) {
                Suggestions(similar.map { byId[it.id] ?: it }, theme) { r ->
                    // Their idea is already there: add their vote to it and show it.
                    view.haptic(if (r.voted) Haptic.TAP else Haptic.VOTE)
                    if (!r.voted) store.toggleVote(r.id)
                    onDone()
                    onOpen(r.id)
                }
            }
        }
    }
}

/**
 * "Post anonymously", with a line under it that says what the switch does as it stands: the name
 * (and picture) the request would show, or that none will. The whole row is the switch.
 */
@Composable
private fun AnonymousRow(on: Boolean, postAs: String, photo: String?, theme: ChatTheme, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val caption = if (on) L10n.text("postAnonymouslyOn") else L10n.text("postAnonymouslyOff", mapOf("name" to postAs))
    Row(
        Modifier.fillMaxWidth().clip(REQUEST_CARD).background(theme.card)
            .toggleable(on, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp).semantics { stateDescription = caption },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(L10n.text("postAnonymously"), style = ChatType.body, color = theme.primary)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // Switched on, the picture is left off with the name.
                AuthorPhoto(AnonymousChoice.shownPhoto(on, photo), theme)
                Text(caption, style = ChatType.footnote, color = theme.secondary)
            }
        }
        Switch(
            on, onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White, checkedTrackColor = theme.accent, checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = Color.White, uncheckedTrackColor = theme.primary.copy(alpha = 0.16f), uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

@Composable
private fun BarText(text: String, color: Color, weight: FontWeight, enabled: Boolean, onClick: () -> Unit) {
    Text(
        text, style = ChatType.body.copy(fontWeight = weight), color = color, maxLines = 1, textAlign = TextAlign.Center,
        modifier = Modifier.clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

@Composable
private fun Field(
    value: String, prompt: String, theme: ChatTheme, modifier: Modifier, semiBold: Boolean = false, maxLines: Int,
    options: KeyboardOptions, actions: KeyboardActions = KeyboardActions.Default, onChange: (String) -> Unit,
) {
    val style = if (semiBold) ChatType.body.copy(fontWeight = FontWeight.SemiBold) else ChatType.body
    Box(Modifier.fillMaxWidth().padding(16.dp)) {
        if (value.isEmpty()) Text(prompt, style = style, color = theme.secondary.copy(alpha = 0.5f))
        BasicTextField(
            value, onChange, modifier.fillMaxWidth(), textStyle = style.copy(color = theme.primary), cursorBrush = SolidColor(theme.accent),
            maxLines = maxLines, keyboardOptions = options, keyboardActions = actions,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Suggestions(similar: List<FeatureRequest>, theme: ChatTheme, voteInstead: (FeatureRequest) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            L10n.text("similarTitle"), style = ChatType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = theme.secondary,
            modifier = Modifier.padding(horizontal = 4.dp).semantics { heading() },
        )
        Column(Modifier.fillMaxWidth().clip(REQUEST_CARD).background(theme.card)) {
            similar.forEachIndexed { index, r ->
                if (index > 0) Hairline(theme, Modifier.padding(start = 16.dp))
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(r.title, style = ChatType.subheadline.copy(fontWeight = FontWeight.SemiBold), color = theme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    FlowRow(
                        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(RequestsText.votes(r.votes), Modifier.align(Alignment.CenterVertically), style = ChatType.caption.copy(fontWeight = FontWeight.Medium), color = theme.secondary)
                        Box(
                            Modifier.clip(CircleShape).background(theme.accent.copy(alpha = 0.14f)).clickable(role = Role.Button) { voteInstead(r) }
                                .defaultMinSize(minHeight = 32.dp).padding(horizontal = 12.dp),
                            Alignment.Center,
                        ) { Text(L10n.text("voteInstead"), style = ChatType.footnote.copy(fontWeight = FontWeight.SemiBold), color = theme.accent) }
                    }
                }
            }
        }
    }
}
