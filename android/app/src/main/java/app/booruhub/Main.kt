package app.booruhub

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics

import androidx.compose.ui.input.pointer.pointerInput

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.ui.unit.Dp
import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.gif.AnimatedImageDecoder
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade

class BooruApp : Application(), SingletonImageLoader.Factory {
    override fun onCreate() {
        super.onCreate()
        Net.init(this)
        Core.start(this)
        Downloads.init(this)
    }

    // Pictures go through the same client, so Cloudflare's cookie and the
    // agent that earned it reach the image servers too.
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { Net.client }))
                add(AnimatedImageDecoder.Factory())
            }
            .crossfade(true)
            .build()
}

class MainActivity : ComponentActivity() {
    override fun onStart() {
        super.onStart()
        Downloads.shown = true
    }

    override fun onStop() {
        Downloads.shown = false
        super.onStop()
    }

    private val hub: Hub by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent { HubTheme { App(hub) } }
        // Recreated (a rotation) or reopened from Recents: the notification's
        // intent comes back with it, and was opened already.
        val fromHistory = (intent?.flags ?: 0) and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) openFrom(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    private fun openFrom(intent: android.content.Intent?) {
        if (intent == null) return
        if (intent.action == android.content.Intent.ACTION_SEND) {
            val link = BooruLink.fromShare(intent.getCharSequenceExtra(android.content.Intent.EXTRA_TEXT))
            if (link != null) hub.openLink(link)
            else hub.say("Не удалось найти поддерживаемую ссылку на буру")
            return
        }
        if (intent.action == android.content.Intent.ACTION_VIEW) {
            val uri = intent.data ?: return
            val link = BooruLink.parse(uri.toString())
            if (link != null) hub.openLink(link)
            else if (uri.scheme == "https" || uri.scheme == "http") {
                runCatching { openOutsideBooruHub(this, uri) }.onFailure { hub.say("Не удалось открыть ссылку") }
            }
            return
        }
        val id = intent.getLongExtra(Watch.EXTRA_SAVED, 0L)
        if (id != 0L) {
            intent.removeExtra(Watch.EXTRA_SAVED)
            hub.closeDirectVideo()
            hub.openSavedById(id)
        }
    }
}

@Composable
fun App(hub: Hub) {
    // Pixel 7's hole-punch sits inside the status bar upright; on its side it
    // would cover the screen's edge, so keep content off it there.
    Box(
        Modifier
            .fillMaxSize()
            .background(C.Bg)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
    ) {
        BackHandler(enabled = hub.tab != Tab.Feed && hub.page == null && hub.viewer == null && hub.web == null) { hub.tab = Tab.Feed }
        BackHandler(enabled = hub.page != null && hub.viewer == null && hub.web == null) { hub.page = null }
        // On the feed, back undoes the last search (a tag tapped in a post, say) before it leaves the app.
        BackHandler(enabled = hub.backDepth > 0 && hub.tab == Tab.Feed && hub.page == null && hub.viewer == null && hub.web == null) { hub.goBack() }
        // Choosing posts: back stops choosing first. Registered last, so it
        // goes before the handlers above (the last enabled one wins).
        BackHandler(enabled = hub.picking && hub.viewer == null && hub.web == null) { hub.clearPicks() }

        AnimatedContent(
            hub.tab,
            // Sideways, the way the pill's buttons lie.
            transitionSpec = {
                val d = if (targetState.ordinal > initialState.ordinal) 1 else -1
                (slideInHorizontally(tween(260)) { d * it / 8 } + fadeIn(tween(200))) togetherWith
                    (slideOutHorizontally(tween(200)) { -d * it / 8 } + fadeOut(tween(140)))
            },
            label = "tab",
        ) { tab ->
            when (tab) {
                Tab.Feed -> AnimatedContent(
                    hub.main,
                    // Search tabs slide in from the side they lie on.
                    transitionSpec = {
                        val d = if (hub.feedTabs.indexOf(targetState) >= hub.feedTabs.indexOf(initialState)) 1 else -1
                        (slideInHorizontally(tween(280)) { d * it / 3 } + fadeIn(tween(220))) togetherWith
                            (slideOutHorizontally(tween(240)) { -d * it / 3 } + fadeOut(tween(160)))
                    },
                    label = "feedTab",
                ) { f ->
                    val artist = f.artistName
                    if (artist == null) FeedScreen(hub, f, empty = "Ничего не нашлось")
                    else ArtistScreen(hub, ArtistTab(artist, f))
                }
                Tab.Search -> SearchScreen(hub)
                Tab.Downloads -> DownloadsScreen(hub)
                Tab.Library -> CollectionsScreen(hub)
                Tab.Settings -> AccountScreen(hub)
            }
        }

        // Pages open over their tab, with a back arrow.
        AnimatedContent(
            hub.page,
            // A page comes in from the right and leaves the same way.
            transitionSpec = {
                when {
                    initialState == null -> (slideInHorizontally(tween(280)) { it / 4 } + fadeIn(tween(220))) togetherWith fadeOut(tween(160))
                    targetState == null -> fadeIn(tween(160)) togetherWith (slideOutHorizontally(tween(240)) { it / 4 } + fadeOut(tween(200)))
                    else -> (slideInHorizontally(tween(260)) { it / 5 } + fadeIn(tween(200))) togetherWith fadeOut(tween(140))
                }.using(null)
            },
            label = "page",
        ) { page ->
            // A page covers its tab: the ground is laid here once, for every page.
            if (page != null) Box(
                Modifier.fillMaxSize().background(C.Bg).pointerInput(Unit) {
                    // Include blank areas of the overlay in hit testing so the tab underneath cannot receive them.
                    awaitPointerEventScope { while (true) awaitPointerEvent() }
                },
            ) {
                when (page) {
                    Page.Saved -> SavedScreen(hub)
                    Page.Blacklist -> BlacklistScreen(hub)
                    Page.Favorites -> FavoritesScreen(hub)
                    is Page.Posts -> FeedScreen(
                        hub, page.feed, empty = page.empty, title = page.title, note = page.note,
                        onBack = { hub.page = null },
                        top = { page.pool?.let { PoolActions(hub, page.feed.site, it) } },
                    )
                    is Page.Collection -> {
                        val c = hub.colls.firstOrNull { it.id == page.id }
                        val feed = hub.collFeed(page.id)
                        if (c != null && feed != null) FeedScreen(
                            hub, feed, empty = "Пусто. Добавить пост — кнопка с папкой у поста.",
                            title = c.name, note = "${c.posts.size} ${plural(c.posts.size, "пост", "поста", "постов")}",
                            onBack = { hub.page = null },
                        )
                    }
                }
            }
        }

        // Choosing posts: the pill sinks and the actions rise in its place.
        AnimatedContent(
            hub.picking && hub.viewer == null,
            Modifier.align(Alignment.BottomCenter),
            transitionSpec = {
                (slideInVertically(spring(dampingRatio = 0.75f, stiffness = 500f)) { it } + fadeIn(tween(160))) togetherWith
                    (slideOutVertically(tween(180)) { it } + fadeOut(tween(140)))
            },
            label = "bar",
        ) { choosing -> if (choosing) PickBar(hub) else AnimatedVisibility(
            visible = hub.tab != Tab.Feed || hub.page != null || !hub.autoHide || !hub.main.barsHidden,
            enter = slideInVertically { it },
            exit = slideOutVertically { it },
        ) { NavPill(hub) } }

        AnimatedVisibility(
            visible = hub.viewer != null,
            enter = fadeIn(tween(180)) + scaleIn(spring(dampingRatio = 0.8f, stiffness = 420f), initialScale = 0.9f),
            exit = fadeOut(tween(150)) + scaleOut(tween(170), targetScale = 0.92f),
        ) {
            // The last viewer stays drawn while it fades out.
            rememberLast(hub.viewer)?.let { (feed, index) -> androidx.compose.runtime.key(feed) { ViewerScreen(hub, feed, index) } }
        }

        hub.directVideo?.let { (site, url) ->
            androidx.compose.runtime.key(url) { DirectVideoScreen(hub, site, url) }
        }

        hub.web?.let { WebScreen(hub, it) }

        Toast(hub.toast, Modifier.align(Alignment.BottomCenter))

        // A newer release on GitHub: looked for once a start (Hub.checkUpdates
        // keeps it to every six hours), and the dialog when there is news.
        androidx.compose.runtime.LaunchedEffect(Unit) { hub.checkUpdates(manual = false) }
        if (hub.updateOpen) UpdateDialog(hub)
    }
}

/** A newer release: what is in it, and fetching and installing it. */
@Composable
fun UpdateDialog(hub: Hub) {
    val state = hub.update
    val r = state?.release ?: return
    androidx.compose.material3.AlertDialog(
        onDismissRequest = { hub.updateOpen = false },
        containerColor = C.Surface,
        shape = S.card,
        title = { Text("BooruHub ${r.version}", style = T.card.copy(fontSize = 18.sp)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Сейчас у вас ${BuildConfig.VERSION_NAME}.", style = T.small.copy(color = C.N500))
                if (r.notes.isNotBlank()) Text(
                    r.notes.replace("**", "").replace("`", ""),
                    style = T.small,
                    modifier = Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                )
                when (state) {
                    is UpdateState.Downloading -> {
                        androidx.compose.material3.LinearProgressIndicator(
                            progress = { state.progress },
                            color = C.Accent,
                            trackColor = C.Tint,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text("Скачиваю… ${(state.progress * 100).toInt()}%" + if (r.size > 0) " из ${bytes(r.size)}" else "", style = T.tiny)
                    }
                    is UpdateState.Ready -> Text("Скачано и проверено: подпись та же, что у этой версии.", style = T.tiny.copy(color = C.Violet300))
                    is UpdateState.Failed -> Text(state.error, style = T.small.copy(color = C.Bad))
                    else -> if (r.size > 0) Text("Размер ${bytes(r.size)}", style = T.tiny)
                }
            }
        },
        confirmButton = {
            val (label, action) = when (state) {
                is UpdateState.Ready -> "Установить" to { hub.installUpdate() }
                is UpdateState.Downloading -> "Скачивается…" to {}
                else -> "Скачать и установить" to { hub.downloadUpdate() }
            }
            Text(label, style = T.body.copy(color = C.Accent, fontWeight = FontWeight.Bold),
                modifier = Modifier.clip(S.pill).clickable(enabled = state !is UpdateState.Downloading, onClick = action).padding(12.dp))
        },
        dismissButton = {
            Row {
                Text("Пропустить", style = T.body.copy(color = C.N500), modifier = Modifier.clip(S.pill).clickable { hub.skipUpdate() }.padding(12.dp))
                Text("Позже", style = T.body.copy(color = C.N400), modifier = Modifier.clip(S.pill).clickable { hub.updateOpen = false }.padding(12.dp))
            }
        },
    )
}

private data class NavItem(val tab: Tab, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

private val navItems = listOf(
    NavItem(Tab.Feed, "Лента", Icons.Grid),
    NavItem(Tab.Search, "Поиск", Icons.Search),
    NavItem(Tab.Library, "Библиотека", Icons.Folder),
    NavItem(Tab.Downloads, "Загрузки", Icons.Download),
    NavItem(Tab.Settings, "Настройки", Icons.Gear),
)

private val PillHeight = 52.dp
private val PillGap = 2.dp

/** How much of the screen the floating pill takes above the system bar. */
val PillSpace = PillHeight + PillGap

/** Keeps something clear of the floating pill: the system bar, the pill, then [gap]. */
fun Modifier.abovePill(gap: Dp = 8.dp) = navigationBarsPadding().padding(bottom = PillSpace + gap)

/** The same room as a number, for a list's content padding or a spacer. */
@Composable
fun pillClearance(gap: Dp = 12.dp): Dp =
    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + PillSpace + gap

/** The floating pill from the design: everything pressed lives at the bottom. */
@Composable
fun NavPill(hub: Hub, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(30.dp)
    BoxWithConstraints(
        modifier
            .windowInsetsPadding(WindowInsets.navigationBars)
            // Close to the screen's edge, as in the design.
            .padding(start = 8.dp, end = 8.dp, bottom = PillGap)
            .fillMaxWidth()
            .height(PillHeight)
            .clip(shape)
            .background(if (C.amoled) C.Surface else Color(0xFF231D2F))
            .border(1.dp, Color(0x14FFFFFF), shape)
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val gap = 1.dp
        val w = (maxWidth - gap * (navItems.size - 1)) / navItems.size
        val showLabels = androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.15f && w >= 60.dp
        val at = navItems.indexOfFirst { it.tab == hub.tab }.coerceAtLeast(0)
        // The highlight slides to the chosen button and settles with a little give.
        val x by animateDpAsState((w + gap) * at, spring(dampingRatio = 0.68f, stiffness = 420f), label = "pill")
        Box(
            Modifier
                .offset { androidx.compose.ui.unit.IntOffset(x.roundToPx(), 0) }
                .width(w)
                .height(42.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(C.Accent.copy(alpha = 0.16f)),
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(gap)) {
            for (item in navItems) {
                val on = hub.tab == item.tab
                val fg by animateColorAsState(if (on) C.Accent else C.N500, tween(220), label = "navfg")
                val pop by animateFloatAsState(if (on) 1.14f else 1f, spring(dampingRatio = 0.35f, stiffness = 450f), label = "pop")
                val src = remember { MutableInteractionSource() }
                Column(
                    Modifier
                        .width(w)
                        .height(48.dp)
                        .semantics { contentDescription = item.label; selected = on }
                        .pressable(src, 0.88f)
                        .clip(RoundedCornerShape(24.dp))
                        .clickable(src, indication = null) {
                            if (hub.tab == item.tab && item.tab == Tab.Feed && hub.page == null) hub.load(hub.main, reset = true)
                            hub.page = null
                            if (item.tab == Tab.Settings) hub.settingsSection = null
                            hub.tab = item.tab
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(Modifier.graphicsLayer { scaleX = pop; scaleY = pop }) { Ico(item.icon, fg, size = 18.dp) }
                    if (showLabels) Text(item.label, style = T.tiny.copy(color = fg, fontSize = if (w < 66.dp) 9.sp else 10.5.sp, lineHeight = 13.sp), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** While posts are picked the pill holds what to do with them. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun PickBar(hub: Hub, modifier: Modifier = Modifier) {
    var collect by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val shape = RoundedCornerShape(30.dp)
    Row(
        modifier
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(start = 16.dp, end = 16.dp, bottom = PillGap)
            .fillMaxWidth()
            .height(PillHeight)
            .clip(shape)
            .background(if (C.amoled) C.Surface else Color(0xFF231D2F))
            .border(1.dp, C.Accent.copy(alpha = 0.35f), shape)
            .padding(horizontal = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        PickAction(Icons.Download, "Скачать", Modifier.weight(1f)) { hub.downloadPicked() }
        PickAction(Icons.Folder, "В папку", Modifier.weight(1f)) { collect = true }
        PickAction(Icons.Heart, "В избранное", Modifier.weight(1f)) { hub.favPicked() }
    }
    if (collect) androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = { collect = false },
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = C.Surface,
        shape = S.sheet,
    ) { CollectionPicker(hub, hub.picked.values.toList()) }
}

@Composable
private fun PickAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.height(48.dp).clip(RoundedCornerShape(24.dp)).springClick(0.88f, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Ico(icon, C.Violet300, size = 20.dp)
        Text(label, style = T.tiny.copy(color = C.Violet300, fontSize = 10.5.sp))
    }
}

@Composable
fun Toast(text: String?, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = text != null,
        modifier = modifier.abovePill(gap = 12.dp),
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
    ) {
        val last = rememberLast(text)
        Box(
            Modifier
                .padding(horizontal = 24.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(C.Raised)
                .border(1.dp, C.Accent.copy(alpha = 0.3f), RoundedCornerShape(16.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) { Text(last.orEmpty(), style = T.body.copy(fontSize = 14.sp)) }
    }
}
