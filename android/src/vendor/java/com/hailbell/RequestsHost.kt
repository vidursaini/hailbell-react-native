package com.hailbell

import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** A screen inside the Requests screen. */
internal sealed class RequestsRoute {
    object Board : RequestsRoute()
    object Chat : RequestsRoute()
    data class Detail(val id: String) : RequestsRoute()

    /** For the saved state of the activity: "board", "chat" or "detail:<id>". */
    fun encode(): String = when (this) {
        Board -> "board"
        Chat -> "chat"
        is Detail -> "detail:$id"
    }

    companion object {
        fun decode(s: String): RequestsRoute? = when {
            s == "board" -> Board
            s == "chat" -> Chat
            s.startsWith("detail:") -> Detail(s.removePrefix("detail:"))
            else -> null
        }

        /** The screens a plan starts with: its first screen, and the one request it was opened for. */
        fun start(launch: RequestsLaunch): List<RequestsRoute> {
            val root = if (launch.root == RequestsLaunch.Root.BOARD) Board else Chat
            return if (launch.requestId == null) listOf(root) else board(root) + Detail(launch.requestId)
        }

        /**
         * `open` was called with the screen already up. It keeps the plan it opened with ([current])
         * and only moves: to a request, to the chat, to the board, or back to its first screen.
         */
        fun move(wanted: RequestsLaunch, current: RequestsLaunch): List<RequestsRoute> {
            val root = if (current.root == RequestsLaunch.Root.BOARD) Board else Chat
            return when {
                // A request lives on the board, so the board goes under it.
                wanted.requestId != null -> board(root) + Detail(wanted.requestId)
                wanted.root != current.root && wanted.root == RequestsLaunch.Root.CHAT && current.chatButton -> listOf(Board, Chat)
                wanted.root != current.root && wanted.root == RequestsLaunch.Root.BOARD && current.requestsButton -> listOf(Chat, Board)
                else -> listOf(root)
            }
        }

        /**
         * A request opened from a push turned out to be gone (deleted, or merged away and hidden):
         * the screens without it, which leaves the board's list on top. Null when it is not on
         * screen any more, so nothing moves.
         */
        fun withoutGone(stack: List<RequestsRoute>, id: String): List<RequestsRoute>? {
            if (stack.lastOrNull() != Detail(id)) return null
            return stack.dropLast(1).ifEmpty { listOf(Board) }
        }

        private fun board(root: RequestsRoute): List<RequestsRoute> = if (root == Board) listOf(Board) else listOf(root, Board)
    }
}

/**
 * Follows the load of a request that a tapped push opened, to see whether it is gone. What the
 * store already holds may be an older answer, so only a state seen after a load began counts.
 */
internal class PushedRequest {
    private var asked = false

    /** True once the load this open started has ended; [state] is then its answer. */
    fun ended(state: RequestsStore.DetailState): Boolean {
        if (state.loading || !state.loaded) asked = true
        return asked && state.loaded && !state.loading
    }
}

/** The screens that are up, first to last, and whether the new request sheet is over them. */
internal class RequestsNavigator(start: List<RequestsRoute>, composing: Boolean = false) {
    var stack by mutableStateOf(start)
        private set
    var composing by mutableStateOf(composing)

    /** True while the last move went deeper, so the new screen slides in from the end. */
    var forward by mutableStateOf(true)
        private set

    fun push(route: RequestsRoute) {
        if (stack.lastOrNull() == route) return
        forward = true
        stack = stack + route
    }

    /** False when only the first screen is left. */
    fun pop(): Boolean {
        if (stack.size <= 1) return false
        forward = false
        stack = stack.dropLast(1)
        return true
    }

    fun show(routes: List<RequestsRoute>) {
        composing = false
        forward = routes.size >= stack.size
        stack = routes
    }

    companion object {
        /** Keeps the screens and the open sheet across a rotation, for a board the app placed itself. */
        val Saver = listSaver<RequestsNavigator, String>(
            save = { listOf(it.composing.toString()) + it.stack.map(RequestsRoute::encode) },
            restore = { saved ->
                val routes = saved.drop(1).mapNotNull(RequestsRoute::decode)
                if (routes.isEmpty()) null else RequestsNavigator(routes, saved.first() == "true")
            },
        )
    }
}

/**
 * The Requests screens and the moves between them: the board or the chat first, as [launch] says,
 * then a request, the chat or the board on top, and the sheet for a new request. [onClose] closes
 * the whole thing from its first screen; null when it is part of the app's own screen.
 */
@Composable
internal fun RequestsHost(
    launch: RequestsLaunch, navigator: RequestsNavigator, onClose: (() -> Unit)?, modifier: Modifier = Modifier, fullScreen: Boolean,
    /** How the screen that opened this one looked ([Look.opened]). Null inside the app's own screen, which it follows. */
    night: Boolean? = null,
) {
    val store = Hailbell.requests
    val chat = Hailbell.chat
    val appearance by chat.appearance.collectAsState()
    val theme = ChatTheme(appearance, Look.dark(Hailbell.darkMode, appearance.scheme, night ?: isSystemInDarkTheme()), raised = false)
    // In a screen of its own the bars are Hailbell's; inside the app's screen they stay the app's.
    if (fullScreen) HailbellBars(theme)
    // The name this person would post under, once their session has said: the new request form
    // offers to leave it off. It follows the session, not the plan the screen opened with.
    val postingName by Hailbell.postingName.state.collectAsState()
    val holder = rememberSaveableStateHolder()
    val current = navigator.stack.last()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    BackHandler(navigator.composing || navigator.stack.size > 1) {
        if (navigator.composing) navigator.composing = false else navigator.pop()
    }

    RequestsMaterial(theme) {
        CompositionLocalProvider(LocalContentColor provides theme.primary) {
            Box(modifier.fillMaxSize().backdrop(theme)) {
                Hailbell.supportBackground?.invoke(theme.dark)
                Box(Modifier.then(if (fullScreen) Modifier.systemBarsPadding() else Modifier).imePadding()) {
                    AnimatedContent(
                        current, label = "requests screen",
                        transitionSpec = {
                            // Deeper screens come in from the end of the line and leave back to it.
                            val way = (if (navigator.forward) 1 else -1) * (if (rtl) -1 else 1)
                            (slideInHorizontally(tween(280)) { it * way / 3 } + fadeIn(tween(220))) togetherWith
                                (slideOutHorizontally(tween(280)) { -it * way / 3 } + fadeOut(tween(160)))
                        },
                    ) { route ->
                        holder.SaveableStateProvider(route.encode()) {
                            val isRoot = navigator.stack.firstOrNull() == route
                            when (route) {
                                RequestsRoute.Board -> RequestsBoard(
                                    store, theme, launch.label,
                                    // Pushed from the chat, the chat is one step back: no button to it. Under
                                    // the new request sheet it would show its shadow through the sheet.
                                    chatButton = launch.chatButton && isRoot && !navigator.composing,
                                    onClose = if (isRoot) onClose else null,
                                    onBack = if (isRoot) null else ({ navigator.pop() }),
                                    onOpen = { navigator.push(RequestsRoute.Detail(it)) },
                                    onChat = { navigator.push(RequestsRoute.Chat) },
                                    onCompose = { navigator.composing = true },
                                )
                                is RequestsRoute.Detail -> RequestDetailScreen(route.id, store, chat, theme) { navigator.pop() }
                                RequestsRoute.Chat -> BoardChat(
                                    chat, theme,
                                    if (isRoot) ChatChrome(
                                        onRequests = if (launch.requestsButton) ({ navigator.push(RequestsRoute.Board) }) else null,
                                        requestsLabel = launch.label, teamIntro = true,
                                    ) else ChatChrome(back = true, teamIntro = true),
                                    onClose = { if (!navigator.pop()) onClose?.invoke() },
                                )
                            }
                        }
                    }
                    NewRequestSheet(navigator.composing, theme, { navigator.composing = false }) {
                        NewRequestScreen(
                            store, theme, (postingName as? PostingName.Known)?.name, (postingName as? PostingName.Known)?.photo,
                            onOpen = { id -> navigator.show(navigator.stack.takeWhile { it !is RequestsRoute.Detail } + RequestsRoute.Detail(id)) },
                            onDone = { navigator.composing = false },
                        )
                    }
                }
            }
        }
    }
}

/** The new request form, sliding up over the board with the board dimmed behind it. */
@Composable
private fun NewRequestSheet(visible: Boolean, theme: ChatTheme, dismiss: () -> Unit, content: @Composable () -> Unit) {
    AnimatedVisibility(visible, enter = fadeIn(tween(200)), exit = fadeOut(tween(200))) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.4f)).clickable(interactionSource = null, indication = null, onClick = dismiss))
    }
    AnimatedVisibility(visible, enter = slideInVertically(tween(300)) { it }, exit = slideOutVertically(tween(240)) { it }) {
        val shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
        Box(
            Modifier.fillMaxSize().padding(top = 12.dp).clip(shape).backdrop(theme)
                // Taps on the sheet's own background must not fall through to the dimmed board.
                .clickable(interactionSource = null, indication = null) {},
        ) {
            Hailbell.supportBackground?.invoke(theme.dark)
            Column { content() }
        }
    }
}

/**
 * The chat inside the Requests screen: the same chat, with a back button (or the Requests button)
 * in its header and words that say this part is private. It counts as on screen only while the
 * app is, so replies arrive live and are marked read as in the chat's own sheet.
 */
@Composable
private fun BoardChat(model: ChatModel, theme: ChatTheme, chrome: ChatChrome, onClose: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val who = Any()
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) ChatPresence.enter(who)
            if (event == Lifecycle.Event.ON_STOP) ChatPresence.leave(who)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            ChatPresence.leave(who)
        }
    }
    // An app whose screen is not a ComponentActivity can't show the permission prompt from here.
    val permission = if (LocalActivityResultRegistryOwner.current == null) null
    else rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    ChatScreen(
        model, theme, onClose = onClose,
        onAllowNotifications = { ask ->
            val context = Hailbell.context
            if (model.notifyAsk.allow(context, ask) && Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(NotifyAsk.PERMISSION) != PackageManager.PERMISSION_GRANTED
            ) permission?.launch(NotifyAsk.PERMISSION)
        },
        chrome = chrome,
    )
}

/**
 * The Requests board, for apps that want to place it themselves, for example as one of their tabs:
 *
 *     HailbellRequests(Modifier.fillMaxSize())
 *
 * It fills the space it is given and moves between its own screens there (a request, a new
 * request, the chat), so the app's own bars stay in view; the system back button steps back
 * through them. `Hailbell.open(activity)` shows the same board in a screen of its own. Requests is
 * turned on per app in the Hailbell dashboard; until then the board says it could not load.
 */
@Composable
fun HailbellRequests(modifier: Modifier = Modifier) {
    if (!Hailbell.isConfigured) return
    // Placed by the app, it has no moment of opening, so it follows the dashboard as it answers.
    val config by Hailbell.requestsConfig.collectAsState()
    val launch = RequestsLaunch(
        board = true, root = RequestsLaunch.Root.BOARD, requestsButton = false,
        chatButton = config?.hasChat ?: true, requestId = null, label = config?.label,
    )
    val navigator = rememberSaveable(saver = RequestsNavigator.Saver) { RequestsNavigator(listOf(RequestsRoute.Board)) }
    RequestsHost(launch, navigator, onClose = null, modifier = modifier, fullScreen = false)
}

/**
 * Requests in a screen of its own, opened by `Hailbell.open` when the dashboard has Requests on:
 * the board or the chat first, then the rest on top. A chat-only app never sees it; its chat stays
 * the sheet in [ChatActivity].
 */
class RequestsActivity : androidx.activity.ComponentActivity() {
    private var launch: RequestsLaunch? = null
    private var navigator: RequestsNavigator? = null

    /** The request a tapped push opened, until it has loaded: if it is gone, the list shows instead. */
    private var pushed by mutableStateOf<String?>(null)

    /** How the screen that opened this one looked at that moment (see [Look.opened]). */
    internal var night = false
        private set

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        night = Look.opened(this, savedInstanceState)
        val appearance = Hailbell.chat.appearance.value
        hailbellBars(ChatTheme(appearance, Look.dark(Hailbell.darkMode, appearance.scheme, night), raised = false))
        super.onCreate(savedInstanceState)
        // Brought back by the system before the app configured Hailbell: nothing to show.
        if (!Hailbell.isConfigured) {
            finish()
            return
        }
        val plan = savedInstanceState?.let(::restoredLaunch) ?: wanted(intent)
        // Requests was turned off between the call and this screen.
        if (!plan.board) {
            when (whenBoardOff(fromPush = intent.getBooleanExtra(FROM_PUSH, false))) {
                BoardOff.CHAT -> startActivity(android.content.Intent(this, ChatActivity::class.java).putExtra(Look.NIGHT, night))
                // The app, when this screen is all there is of it; otherwise what was under it.
                BoardOff.LEAVE -> if (isTaskRoot) packageManager.getLaunchIntentForPackage(packageName)?.let { runCatching { startActivity(it) } }
            }
            finish()
            return
        }
        val saved = savedInstanceState?.getStringArrayList(STACK)?.mapNotNull(RequestsRoute::decode)?.takeIf { it.isNotEmpty() }
        // The new request sheet comes back open after a rotation, with what was typed in it.
        val nav = RequestsNavigator(saved ?: RequestsRoute.start(plan), composing = savedInstanceState?.getBoolean(COMPOSING) ?: false)
        launch = plan
        navigator = nav
        if (savedInstanceState == null) pushed = pushedRequest(intent)
        setContent {
            // Under the host's own back handling, which steps through its screens first.
            BackHandler(onBack = ::close)
            RequestsHost(plan, nav, onClose = ::close, fullScreen = true, night = night)
            val id = pushed
            LaunchedEffect(id) {
                if (id == null) return@LaunchedEffect
                val store = Hailbell.requests
                val load = PushedRequest()
                val state = store.details.map { store.detail(id) }.first(load::ended)
                pushed = null
                if (!state.gone) return@LaunchedEffect
                val without = RequestsRoute.withoutGone(nav.stack, id) ?: return@LaunchedEffect
                nav.show(without)
                store.say(L10n.text("requestGone"))
            }
        }
    }

    /**
     * Opened from a notification with the app closed, this screen is the only one: leaving it lands
     * in the app, not on the home screen, as the chat does.
     */
    private fun close() {
        if (isTaskRoot) packageManager.getLaunchIntentForPackage(packageName)?.let { runCatching { startActivity(it) } }
        finish()
    }

    /** `open` again with this screen already up: keep the plan, and move to what was asked for. */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val current = launch ?: return
        val next = wanted(intent)
        if (!next.board) return
        val nav = navigator ?: return
        val id = pushedRequest(intent)
        // A push about the request that is already on screen: nothing moves, so load it again here.
        if (id != null && nav.stack.lastOrNull() == RequestsRoute.Detail(id)) Hailbell.scope.launch { Hailbell.requests.loadDetail(id) }
        nav.show(RequestsRoute.move(next, current))
        pushed = id
    }

    override fun onSaveInstanceState(outState: android.os.Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(Look.NIGHT, night)
        val plan = launch ?: return
        outState.putBoolean(ROOT_BOARD, plan.root == RequestsLaunch.Root.BOARD)
        outState.putBoolean(REQUESTS_BUTTON, plan.requestsButton)
        outState.putBoolean(CHAT_BUTTON, plan.chatButton)
        outState.putString(LABEL, plan.label)
        navigator?.let {
            outState.putStringArrayList(STACK, ArrayList(it.stack.map(RequestsRoute::encode)))
            outState.putBoolean(COMPOSING, it.composing)
        }
    }

    private fun restoredLaunch(state: android.os.Bundle): RequestsLaunch? {
        if (!state.containsKey(ROOT_BOARD)) return null
        return RequestsLaunch(
            board = true, root = if (state.getBoolean(ROOT_BOARD)) RequestsLaunch.Root.BOARD else RequestsLaunch.Root.CHAT,
            requestsButton = state.getBoolean(REQUESTS_BUTTON), chatButton = state.getBoolean(CHAT_BUTTON),
            requestId = null, label = state.getString(LABEL),
        )
    }

    private fun wanted(intent: android.content.Intent): RequestsLaunch {
        val surface = when (intent.getStringExtra(SURFACE)) {
            "requests" -> HailbellSurface.REQUESTS
            "chat" -> HailbellSurface.CHAT
            else -> null
        }
        return RequestsLaunch.resolve(Hailbell.requestsConfig.value, surface, intent.getStringExtra(REQUEST))
    }

    private fun pushedRequest(intent: android.content.Intent): String? =
        intent.getStringExtra(REQUEST)?.takeIf { intent.getBooleanExtra(FROM_PUSH, false) }

    /** What this screen does when it finds the app's board off. */
    internal enum class BoardOff { CHAT, LEAVE }

    internal companion object {
        /**
         * `open` from the app shows the chat instead, as a chat-only app has it. A tapped push
         * about a request never opens the chat: the screen just leaves.
         */
        fun whenBoardOff(fromPush: Boolean): BoardOff = if (fromPush) BoardOff.LEAVE else BoardOff.CHAT

        private const val SURFACE = "com.hailbell.surface"
        private const val REQUEST = "com.hailbell.request"
        private const val FROM_PUSH = "com.hailbell.fromPush"
        private const val ROOT_BOARD = "rootBoard"
        private const val REQUESTS_BUTTON = "requestsButton"
        private const val CHAT_BUTTON = "chatButton"
        private const val LABEL = "label"
        private const val STACK = "stack"
        private const val COMPOSING = "composing"

        /** [fromPush]: a tapped notification asked for [requestId], so a request that is gone gives way to the list. */
        fun intent(context: android.content.Context, surface: HailbellSurface?, requestId: String?, fromPush: Boolean = false): android.content.Intent =
            android.content.Intent(context, RequestsActivity::class.java).apply {
                if (fromPush) putExtra(FROM_PUSH, true)
                when (surface) {
                    HailbellSurface.REQUESTS -> putExtra(SURFACE, "requests")
                    HailbellSurface.CHAT -> putExtra(SURFACE, "chat")
                    null -> {}
                }
                requestId?.let { putExtra(REQUEST, it) }
            }
    }
}
