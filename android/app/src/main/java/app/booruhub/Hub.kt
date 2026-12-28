package app.booruhub

import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.edit

import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import android.app.Application
import android.content.Context
import android.webkit.CookieManager
import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

enum class Tab { Feed, Search, Library, Downloads, Settings }

/** A screen opened over a tab, with a back arrow. */
sealed interface Page {
    data object Saved : Page
    data object Blacklist : Page
    data object Favorites : Page
    data class Collection(val id: Long) : Page
    /** A pool's posts in reading order, or a post's family. */
    class Posts(
        val title: String, val note: String, val feed: Feed,
        val empty: String = "Пусто", val pool: Pool? = null,
    ) : Page
}

class ArtistTab(val name: String, val feed: Feed)

/** A list of posts for one query, paged as the person scrolls. */
class Feed(tags: String = "") {
    var searchDraft by mutableStateOf<androidx.compose.ui.text.input.TextFieldValue?>(null)
    var artistName by mutableStateOf<String?>(null)
    var tags by mutableStateOf(tags)
    val posts = mutableStateListOf<Post>()
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var end by mutableStateOf(false)
    var page = 1
    var job: Job? = null
    var barsHidden by mutableStateOf(false)
    val grid = LazyStaggeredGridState()
    /** A collection's posts, kept on the phone: nothing to load. */
    var local = false
    /** One of [ORDERS]' keys: the sort tab under the header. */
    var order by mutableStateOf("order:hot")
    /** A [Site.code], or [MIX]. */
    var site by mutableStateOf("e621")
    /** The sources a mixed feed takes from, in the list's order: each tab its own. */
    val mix = mutableStateListOf<String>()
    /** A pool's posts by id, in order: the feed pages through these instead of a query. */
    var ids: List<Long>? = null
    var openFirstFromLink = false
    /**
     * A reset asked for but not yet done (it failed or was cancelled): the
     * posts on screen belong to the old query, so the next load starts over
     * instead of appending to them.
     */
    var stale = false
    /** The site whose Cloudflare check stopped the last load, if one did. */
    var cfSite by mutableStateOf<String?>(null)
    var moreHidden by mutableStateOf(false)
    /** A mixed feed's next page on each site; a site missing starts at 1. */
    val mixPages = HashMap<String, Int>()
    /** A mixed feed's sites that have nothing more. */
    val mixDone = HashSet<String>()
    /**
     * The posts on show are the first page kept from the last launch, shown
     * while the fresh one comes; that one replaces them (see [Hub.load]).
     */
    var kept = false
}

/** How many posts a page of a feed asks for. */
const val PAGE = 60

/** Rust divides the total by the active sources. Keep each site's page size stable. */
internal fun mixLimit(total: Int, active: Int) = (PAGE / total).coerceAtLeast(20) * active

/** The sort tabs from the original design, as e621 order tags. */
val ORDERS = listOf("order:hot" to "Популярное", "" to "Новое", "order:random" to "Случайное", "order:comment_bumped" to "Обсуждаемое")

// An artist's catalogue should include older works, even when opened from Hot.
internal fun searchOrder(current: String, tags: String, isArtist: (String) -> Boolean): String =
    if (tags.split(' ').any { it.isNotEmpty() && !it.startsWith('-') && ':' !in it && isArtist(it.removePrefix("~")) }) "" else current

/** The site's own best-of page, by span: a tab of its own where the site has one. */
const val BEST = "best:"
val BEST_SCALES = listOf("day" to "день", "week" to "неделя", "month" to "месяц")

/** Sites with a best-of page. */
fun hasBest(site: String) = site == "e621" || site == "danbooru"

enum class WebPurpose { Cloudflare, ApiKey }

data class Web(val url: String, val purpose: WebPurpose, val site: String = "e621")

fun humanError(e: Exception): String {
    android.util.Log.w("booruhub", "request failed", e)
    return when (e) {
    is CloudflareChallenge -> "Cloudflare просит проверку"
    is ApiError -> e.message.orEmpty()
    is java.net.UnknownHostException -> "Нет сети: e621.net не находится"
    is java.net.SocketTimeoutException, is java.net.ConnectException -> "e621 не отвечает — проверьте сеть"
    is javax.net.ssl.SSLException -> "Не удалось установить защищённое соединение"
    else -> e.message ?: e.javaClass.simpleName
    }
}

class Hub(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("booruhub", Context.MODE_PRIVATE)

    init {
        C.amoled = prefs.getBoolean("amoled", false)
        C.accentIndex = prefs.getInt("accent", 0).coerceIn(C.accents.indices)
    }

    fun chooseTheme(black: Boolean = C.amoled, accent: Int = C.accentIndex) {
        C.amoled = black
        C.accentIndex = accent
        prefs.edit { putBoolean("amoled", black).putInt("accent", accent) }
    }

    var autoHide by mutableStateOf(prefs.getBoolean("autoHide", true))
        private set
    var doubleLike by mutableStateOf(prefs.getBoolean("doubleLike", false))
        private set

    fun chooseAutoHide(on: Boolean) {
        autoHide = on
        feedTabs.forEach { it.barsHidden = false }
        prefs.edit { putBoolean("autoHide", on) }
    }

    fun chooseDoubleLike(on: Boolean) {
        doubleLike = on
        prefs.edit { putBoolean("doubleLike", on) }
    }

    // Keep viewing history out of exported settings and saved searches.
    private val historyStore = app.getSharedPreferences("viewHistory", Context.MODE_PRIVATE)
    var recording by mutableStateOf(historyStore.getBoolean("enabled", false))
        private set
    private var viewed by mutableStateOf(runCatching {
        val a = JSONArray(historyStore.getString("posts", "[]"))
        List(a.length()) { postFromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList()))

    fun recordView(p: Post) {
        if (!recording || p.blocked || viewed.firstOrNull()?.key == p.key) return
        viewed = (listOf(p) + viewed.filterNot { it.key == p.key }).take(100)
        val snapshot = viewed
        viewModelScope.launch {
            val json = withContext(Dispatchers.Default) { JSONArray(snapshot.map { it.toJson() }).toString() }
            // An intervening clear or newer view supersedes this write.
            if (viewed === snapshot) historyStore.edit { putString("posts", json) }
        }
    }

    fun chooseRecording(on: Boolean) {
        recording = on
        historyStore.edit { putBoolean("enabled", on) }
    }

    fun clearViewed() {
        viewed = emptyList()
        historyStore.edit { remove("posts") }
    }

    fun openViewed() {
        val feed = Feed().apply {
            local = true
            end = true
            posts.addAll(viewed.filter { it.rating in ratings })
        }
        page = Page.Posts("История", if (recording) "Последние 100" else "Запись выключена", feed,
            if (recording) "Здесь появятся просмотренные посты" else "Включите историю в разделе «Данные и память»")
    }

    var tab by mutableStateOf(Tab.Feed)
    var settingsSection by mutableStateOf<SettingsSection?>(null)

    fun openAccounts() {
        settingsSection = SettingsSection.Accounts
        page = null
        tab = Tab.Settings
    }
    var page by mutableStateOf<Page?>(null)
    /** Search tabs: each a feed with its own query, sort and source. */
    val feedTabs = mutableStateListOf<Feed>()

    /** The tab on screen. */
    var main by mutableStateOf(Feed())
        private set
    val favs = Feed().apply { order = "" }
    /** Danbooru's favourites, newest first: `ordfav:` the login's name. */
    val danFavs = Feed().apply { order = ""; site = "danbooru" }
    private var danHearts by mutableStateOf(FavoriteState())
    private var e621Hearts by mutableStateOf(FavoriteState())
    private var favoriteCheck: kotlinx.coroutines.CompletableDeferred<Boolean>? = null
    /** Which site's favourites the favourites page shows. */
    var favSite by mutableStateOf(prefs.getString("favSite", "e621")!!)
        private set

    /**
     * Likes kept on the phone, newest first, for the sites whose API takes no
     * favourites (Gelbooru, Rule34). In the prefs, so a backup carries them.
     */
    val likes = mutableStateListOf<Post>().apply {
        val a = runCatching { JSONArray(prefs.getString("likes", "[]")) }.getOrElse { JSONArray() }
        for (i in 0 until a.length()) runCatching { add(postFromJson(a.getJSONObject(i))) }
    }
    private val likeKeys = mutableStateMapOf<String, Boolean>().apply { for (p in likes) put(p.key, true) }
    var viewer by mutableStateOf<Pair<Feed, Int>?>(null)
    var web by mutableStateOf<Web?>(null)
    var toast by mutableStateOf<String?>(null)
    private var toastJob: Job? = null

    var user by mutableStateOf<String?>(null)
        private set
    var ratings by mutableStateOf(prefs.getStringSet("ratings", setOf("s", "q", "e"))!!.toSet())
        private set
    var original by mutableStateOf(prefs.getBoolean("original", false))
        private set
    val recent = mutableStateListOf<String>()

    /** The search screen's chips and filter cards, kept between visits. */
    val searchTokens = mutableStateListOf<String>()
    val filters = searchFilters()

    var squareTiles by mutableStateOf(prefs.getBoolean("square", false))
        private set

    fun chooseSquare(on: Boolean) {
        squareTiles = on
        prefs.edit { putBoolean("square", on) }
    }

    /** e621's tag categories, fetched as posts are viewed (the API gives tags flat). */
    val tagCats = mutableStateMapOf<String, Int>()

    /** Tag names repeat across sites with other meanings: each site keeps its own. */
    private fun catKey(site: String, tag: String) = if (site == "e621") tag else "$site/$tag"

    /** A tag's category on the post's site, once known. */
    fun cat(p: Post, tag: String): Int? = tagCats[catKey(p.site, tag)]

    fun rememberArtist(site: String, tag: String) {
        tagCats[catKey(site, tag)] = 1
    }

    var tagTarget by mutableStateOf(TagTarget.entries.firstOrNull { it.name == prefs.getString("tagTarget", null) } ?: TagTarget.New)
        private set

    fun chooseTagTarget(target: TagTarget) {
        tagTarget = target
        prefs.edit { putString("tagTarget", target.name) }
    }

    private fun Feed.tagQuery() = TagQuery(tags, if (site == MIX) mix.toSet() else setOf(site), artistName != null)

    fun searchTag(site: String, tag: String, category: String, target: TagTarget = tagTarget) {
        val artist = category == "artist"
        if (artist) rememberArtist(site, tag)
        val source = if (this.site == MIX) MIX else site
        val sites = if (source == MIX) mixSites.toList() else listOf(source)
        if (target == TagTarget.Current) {
            search(tag, on = site, keepMix = true)
            if (artist) {
                main.artistName = tag
                saveTabs()
            }
            return
        }
        val query = TagQuery(tag, sites.toSet(), artist)
        val existing = feedTabs.firstOrNull { it.tagQuery() == query }
        if (existing === main) {
            if (target == TagTarget.Background) say("Уже открыто в текущей вкладке")
            else {
                viewer?.let { closeViewer(it.first, viewerPage) }
                viewer = null
                under.clear()
                page = null
                tab = Tab.Feed
            }
            return
        }
        val next = existing ?: Feed(tag).apply {
            this.site = source
            mix.addAll(sites)
            artistName = tag.takeIf { artist }
            order = if (artist) "" else searchOrder(main.order, tag) { tagCats[catKey(site, it)] == 1 }
        }.also { feedTabs.add(feedTabs.indexOf(main) + 1, it) }
        rememberQuery(tag)
        if (target == TagTarget.Background) {
            saveTabs()
            say(if (existing == null) "Вкладка добавлена в фоне" else "Уже открыто во вкладке")
            return
        }
        val shown = viewer
        returns[main] = ReturnView(tab, page, shown?.first, shown?.first?.posts?.getOrNull(viewerPage)?.key,
            viewerPage, under.toList())
        trail.follow(main, next, created = existing == null)
        // Following a tag always shows its results, even when reusing an existing tab.
        returns.remove(next)
        switchTab(feedTabs.indexOf(next))
    }

    /**
     * Runs in the viewer's page effect: swiping on cancels the request, and
     * the next page asks for everything it still lacks.
     */
    suspend fun categorize(p: Post) {
        if (p.tags[E621.FLAT] == null) return
        val missing = p.allTags.filter { catKey(p.site, it) !in tagCats }
        if (missing.isEmpty()) return
        val got = try {
            E621.categories(p.site, missing)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        for (t in missing) tagCats[catKey(p.site, t)] = got[t] ?: 0
    }

    // --- sources (the design's 1a–1c) ------------------------------------------------

    /** The main feed's source: a [Site.code], or [MIX]. */
    var site by mutableStateOf(prefs.getString("site", "e621")!!)
        private set

    /** The sources the tab on screen mixes, in the list's order. */
    val mixSites: androidx.compose.runtime.snapshots.SnapshotStateList<String> get() = main.mix

    /** The mix a new tab starts with: the last one chosen. */
    private fun defaultMix(): List<String> =
        prefs.getStringSet("mixSites", setOf("e621", "danbooru"))!!.sortedBy { Site.of(it).ordinal }

    /** The other boorus' logins by site code: (name or user id, API key). */
    val logins = mutableStateMapOf<String, Pair<String, String>>()
    val siteError = mutableStateMapOf<String, String>()
    var siteBusy by mutableStateOf<String?>(null)
        private set

    /** Where hints for typed tags come from. */
    val hintSite: String get() = if (site == MIX) mixSites.firstOrNull() ?: "e621" else site

    private fun pushLogins() {
        Core.logins = logins.toMap()
    }

    /** Whether the site answers at all: some only with a key. */
    fun ready(s: Site) = !s.keyed || logins[s.code] != null

    fun siteStatus(s: Site): String = when {
        s == Site.E621 -> user?.let { "вход: $it" } ?: "без входа"
        logins[s.code] != null -> "вход: ${logins[s.code]!!.first}"
        s.keyed -> "нужен API-ключ — в настройках"
        s == Site.Danbooru -> "без входа · два тега в поиске"
        else -> "без входа · аниме-обои"
    }

    fun needKey(s: Site) {
        say("${s.title} отвечает только с API-ключом")
        viewer = null; under.clear()
        openAccounts()
    }

    private fun moveTo(code: String) {
        site = code
        main.site = code
        prefs.edit { putString("site", code) }
    }

    // Old versions kept an inactive mix alongside the single site. Only the
    // sources actually on screen should appear checked or enter the next mix.
    val activeSources: List<String>
        get() = if (site == MIX) mixSites.toList() else listOf(site)

    fun chooseSite(code: String) = selectSources(listOf(code))

    fun toggleMix(s: Site, on: Boolean) {
        if (on && !ready(s)) { needKey(s); return }
        val current = activeSources
        val next = toggleSource(current, s.code, on)
        if (next == current) return
        selectSources(next)
    }

    private fun selectSources(next: List<String>) {
        if (next.isEmpty() || next == activeSources) return
        if (!main.stale) keepSpot()
        moveTo(next.singleOrNull() ?: MIX)
        mixSites.clear()
        mixSites.addAll(next)
        prefs.edit { putStringSet("mixSites", next.toSet()) }
        if (main.order.startsWith(BEST) && !hasBest(site) ||
            site == Site.Konachan.code && main.order == "order:comment_bumped") main.order = "order:hot"
        main.posts.clear()
        main.kept = false
        load(main, reset = true)
    }

    /** Signs in to a site after the site itself accepts the pair. */
    fun siteLogin(s: Site, rawUser: String, rawKey: String) {
        if (siteBusy != null) return
        val (u, k) = splitKeyLine(rawUser, rawKey)
        if (u.isEmpty() || k.isEmpty()) { siteError[s.code] = "Нужны ${s.userLabel} и API-ключ"; return }
        siteBusy = s.code
        siteError.remove(s.code)
        viewModelScope.launch {
            try {
                E621.check(s.code, u, k)
                logins[s.code] = u to k
                if (s == Site.Danbooru) resetFavorites(s)
                prefs.edit { putString("login.${s.code}.user", u).putString("login.${s.code}.key", k) }
                pushLogins()
                say("${s.title}: вы вошли")
                reloadAll()
                val pending = linkWaitingForKey
                if (pending?.site == s) {
                    linkWaitingForKey = null
                    if (tab == Tab.Settings && settingsSection == SettingsSection.Accounts && page == null) openLink(pending)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                siteError[s.code] = humanError(e)
            } finally {
                siteBusy = null
            }
        }
    }

    fun siteLogout(s: Site) {
        logins.remove(s.code)
        if (s == Site.Danbooru) resetFavorites(s)
        prefs.edit { remove("login.${s.code}.user").remove("login.${s.code}.key") }
        pushLogins()
        if (s.keyed) {
            for (f in feedTabs) normalizeSources(f)
            site = main.site
            prefs.edit { putStringSet("mixSites", (defaultMix().toSet() - s.code).ifEmpty { setOf("e621") }) }
            saveTabs()
        }
        reloadAll()
        say("${s.title}: вы вышли")
    }


    // --- the core's lists ------------------------------------------------------------

    /** A core call whose answer is read off the main thread; a failure is a toast. */
    private fun savedCall(m: String, vararg args: Pair<String, Any?>, then: (List<Saved>) -> Unit = {}) {
        viewModelScope.launch {
            try {
                val value = withContext(Dispatchers.IO) { savedFrom(Core.ask(m, *args) as JSONArray) }
                showSaved(value)
                then(value)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say(humanError(e))
            } finally {
                if (m == "saved_check") checksInFlight--
            }
        }
    }

    private val collectionLock = kotlinx.coroutines.sync.Mutex()
    private fun collCall(m: String, vararg args: Pair<String, Any?>, then: (List<Coll>) -> Unit = {}) {
        viewModelScope.launch {
            collectionLock.withLock {
                try {
                    val list = withContext(Dispatchers.IO) { collsFrom(Core.ask(m, *args) as JSONArray) }
                    showColls(list)
                    then(list)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    say(humanError(e))
                }
            }
        }
    }

    // --- 1f: saved queries (crates/core: saved_*) --------------------------------------

    val saved = mutableStateListOf<Saved>()

    private fun showSaved(list: List<Saved>) {
        saved.clear(); saved.addAll(list)
        pendingSaved?.let { id -> list.firstOrNull { it.id == id }?.let { pendingSaved = null; openSaved(it) } }
    }

    fun addSaved(name: String, query: String) = savedCall(
        "saved_add", "name" to name, "query" to query, "site" to site,
        "sites" to JSONArray(if (site == MIX) mixSites.toList() else emptyList<String>()),
    ) {
        say("Запрос сохранён")
        checkSaved(only = it.firstOrNull()?.id)
    }

    fun followArtist(artist: ArtistTab) {
        savedCall("saved_add", "name" to artist.name, "query" to artist.name,
            "site" to artist.feed.site, "sites" to JSONArray(if (artist.feed.site == MIX) artist.feed.mix.toList() else emptyList<String>())) {
            say("Подписка добавлена в запросы")
            checkSaved(only = it.firstOrNull()?.id)
        }
    }

    fun removeSaved(q: Saved) = savedCall("saved_remove", "id" to q.id)

    fun watchSaved(q: Saved, on: Boolean) = savedCall("saved_watch", "id" to q.id, "on" to on) {
        if (on) checkSaved(only = q.id)
    }

    private var checksInFlight = 0

    /** The core counts new posts for watched queries not checked in the last minutes. */
    fun checkSaved(only: Long? = null) {
        if (checksInFlight > 0 && only == null) return
        checksInFlight++
        savedCall("saved_check", "only" to only, "rating" to ratingTag())
    }

    /** Opens a saved query in the feed; the core marks everything in it as seen. */
    fun openSaved(q: Saved) {
        val requested = if (q.site == MIX) q.sites.ifEmpty { defaultMix() } else listOf(q.site)
        val available = requested.distinct().filter { code -> Site.entries.any { it.code == code && ready(it) } }
        if (available.isEmpty()) { say("Для источников запроса нужны API-ключи"); return }
        page = null
        search(q.query, on = available.singleOrNull() ?: MIX, savedMix = available.takeIf { it.size > 1 })
        savedCall("saved_open", "id" to q.id, "rating" to ratingTag())
    }

    // --- 1g: collections (crates/core: coll_*) -------------------------------------------

    val colls = mutableStateListOf<Coll>()

    private fun showColls(list: List<Coll>) {
        colls.clear(); colls.addAll(list)
        // The open feeds keep their grid (and its scroll) and take the new posts.
        collFeeds.keys.retainAll(list.map { it.id }.toSet())
        for (c in list) collFeeds[c.id]?.let { refill(it, c.posts) }
    }

    /** A local feed's posts replaced in place, so its grid stays where it was. */
    private fun refill(f: Feed, posts: List<Post>) {
        if (f.posts.map { it.key } == posts.map { it.key }) return
        f.posts.clear(); f.posts.addAll(posts)
    }

    fun addColl(name: String, first: Post? = null, more: List<Post> = emptyList(), parent: Long? = null) = collCall("coll_add", "parent" to parent, "name" to name, "post" to first?.toJson()) { list ->
        if (more.isNotEmpty()) list.lastOrNull { it.name == name }?.let { putInColl(it, more, true, already = if (first != null) 1 else 0) }
        else say(if (first != null) "Добавлено в «$name»" else "Коллекция «$name» создана")
    }

    fun removeColl(c: Coll) = collCall("coll_remove", "id" to c.id)
    fun renameColl(c: Coll, name: String) = collCall("coll_edit", "id" to c.id, "name" to name)
    fun moveColl(c: Coll, parent: Long?) = collCall("coll_edit", "id" to c.id, "parent" to (parent ?: 0L))
    fun pinColl(c: Coll) = collCall("coll_edit", "id" to c.id, "pinned" to !c.pinned)
    var collectionSort by mutableStateOf(CollectionSort.entries.firstOrNull { it.name == prefs.getString("collectionSort", null) } ?: CollectionSort.Recent)
        private set

    fun sortCollections(order: CollectionSort) {
        collectionSort = order
        prefs.edit { putString("collectionSort", order.name) }
    }

    fun toggleInColl(c: Coll, p: Post) {
        val inside = c.posts.any { it.key == p.key }
        collCall("coll_toggle", "id" to c.id, "post" to p.toJson()) {
            say(if (inside) "Убрано из «${c.name}»" else "Добавлено в «${c.name}»")
        }
    }

    fun quickCollect(p: Post, choose: () -> Unit) {
        val last = colls.maxByOrNull { it.updatedAt } ?: return choose()
        if (last.posts.any { it.key == p.key }) {
            say("Уже в «${last.name}»")
        } else {
            putInColl(last, listOf(p), true)
        }
    }

    /** Several posts into a collection at once (or out, with [on] false). */
    fun putInColl(c: Coll, posts: List<Post>, on: Boolean, already: Int = 0) {
        collCall("coll_put", "id" to c.id, "on" to on, "posts" to JSONArray(posts.map { it.toJson() })) {
            val n = posts.size + already
            say((if (on) "В «${c.name}»: " else "Из «${c.name}» убрано: ") + "$n ${plural(n, "пост", "поста", "постов")}")
        }
    }

    // --- e621's sets ------------------------------------------------------------------

    val sets = mutableStateListOf<PostSet>()
    var setsLoaded by mutableStateOf(false)
        private set

    fun loadSets() {
        val u = user ?: return
        viewModelScope.launch {
            try {
                val got = E621.sets(u)
                sets.clear(); sets.addAll(got); setsLoaded = true
            } catch (e: Exception) {
                say(humanError(e))
            }
        }
    }

    /** Puts the posts into the set, or takes them out when all are in it already. */
    fun toggleInSet(s: PostSet, posts: List<Post>) {
        val mine = posts.filter { it.site == "e621" }
        if (mine.isEmpty()) return
        val on = !mine.all { it.id in s.posts }
        val i = sets.indexOfFirst { it.id == s.id }
        if (i >= 0) sets[i] = s.copy(posts = if (on) s.posts + mine.map { it.id } else s.posts - mine.map { it.id }.toSet())
        viewModelScope.launch {
            // The posts the site has taken: a failure midway undoes only the rest.
            val done = ArrayList<Long>()
            try {
                for (p in mine) if ((p.id in s.posts) != on) { E621.setPost(s.id, p.id, on); done.add(p.id) }
                say(if (on) "В сете «${s.name}»" else "Убрано из «${s.name}»")
            } catch (e: Exception) {
                val j = sets.indexOfFirst { it.id == s.id }
                if (j >= 0) sets[j] = s.copy(posts = if (on) s.posts + done else s.posts - done.toSet())
                if (e is CloudflareChallenge) openCloudflare(e.site) else say(humanError(e))
            }
        }
    }

    // --- choosing several posts (a long press on a tile) -----------------------------------

    /** The posts picked, by key, in the order picked; empty when not choosing. */
    val picked = mutableStateMapOf<String, Post>()
    val picking: Boolean get() = picked.isNotEmpty()

    fun togglePick(p: Post) { if (picked.remove(p.key) == null) picked[p.key] = p }

    fun pickAll(feed: Feed) {
        val all = feed.posts.filter { !it.blocked || !blockHide }
        if (all.all { it.key in picked }) picked.clear() else all.forEach { picked[it.key] = it }
    }

    fun clearPicks() = picked.clear()

    fun downloadPicked() {
        val list = picked.values.toList()
        val added = list.count { it.fileUrl != null && Downloads.add(it) }
        say(if (added > 0) "В загрузках: $added ${plural(added, "пост", "поста", "постов")}" else "Уже в загрузках")
        picked.clear()
    }

    fun favPicked() {
        val local = picked.values.filter { !it.source.favs }
        if (local.isNotEmpty()) like(local, true)
        val list = picked.values.filter { it.source.favs && !faved(it) }
        if (list.isEmpty()) {
            picked.clear()
            say(if (local.isNotEmpty()) "В лайках: ${local.size}" else "Уже в избранном"); return
        }
        if (list.any { if (it.source == Site.E621) user == null else logins[it.site] == null }) { say("Избранное — после входа на сайт"); return }
        val accounts = list.associate { it.site to hearts(it.source) }
        picked.clear()
        viewModelScope.launch {
            var done = 0
            var failed: Exception? = null
            for (p in list) {
                try {
                    if (accounts[p.site] !== hearts(p.source)) throw ApiError("Аккаунт изменился")
                    saveFavorite(p, true)
                    done++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Only what the site took gets the heart.
                    failed = e
                    if (e is CloudflareChallenge || e is FavoriteCheckCancelled) break
                    continue
                }
            }
            val missed = list.size - done
            say("В избранном: ${done + local.size}" + if (missed > 0) " · не вышло: $missed (${humanError(failed!!)})" else "")
        }
    }

    // Kept across changes: showColls refills them in place.
    private val collFeeds = HashMap<Long, Feed>()

    /** A collection as a feed the grid and the viewer can show; it never loads. */
    fun collFeed(id: Long): Feed? {
        val c = colls.firstOrNull { it.id == id } ?: return null
        return collFeeds.getOrPut(id) {
            Feed().apply { local = true; end = true; posts.addAll(c.posts) }
        }
    }

    // --- 1i: the blacklist (the core matches it: crates/core/src/blacklist.rs) ----------

    val blacklist = mutableStateListOf<String>().apply {
        addAll(prefs.getString("blacklist", "")!!.split('\n').filter { it.isNotBlank() })
    }
    var blockHide by mutableStateOf(prefs.getBoolean("blockHide", true))
        private set
    var blockInSearch by mutableStateOf(prefs.getBoolean("blockInSearch", true))
        private set
    var blockSync by mutableStateOf(prefs.getBoolean("blockSync", false))
        private set

    // One update at a time, in order: two sent side by side could land the older last.
    private val blocksLock = kotlinx.coroutines.sync.Mutex()

    private fun persistBlocks() {
        prefs.edit { putString("blacklist", blacklist.joinToString("\n")) }
        viewModelScope.launch {
            blocksLock.withLock {
                // The rules as they are now, then every post in every feed marked again.
                val lines = JSONArray(blacklist.toList())
                val feeds = (feedTabs + listOf(main, favs, danFavs)).distinct()
                val shown = feeds.flatMap { it.posts.toList() }.distinctBy { it.key }
                val marks = withContext(Dispatchers.IO) {
                    runCatching { Core.request("blacklist", "lines" to lines) }
                    val flags = runCatching { Core.request("blocked", "posts" to JSONArray(shown.map { it.toJson() })) }.getOrNull() as? JSONArray
                    shown.indices.associate { i -> shown[i].key to (flags?.optBoolean(i) ?: shown[i].blocked) }
                }
                for (f in feeds) f.posts.replaceAll { p -> marks[p.key]?.let { p.copy(blocked = it) } ?: p }
            }
        }
    }

    fun addBlock(rule: String) = addBlocks(listOf(rule))

    private fun addBlocks(rules: Iterable<String>) {
        val added = newBlockRules(blacklist, rules)
        if (added.isEmpty()) return
        blacklist.addAll(added)
        persistBlocks()
    }

    fun removeBlock(rule: String) { blacklist.remove(rule); persistBlocks() }

    fun chooseBlockHide(on: Boolean) {
        if (on == blockHide) return
        blockHide = on
        prefs.edit { putBoolean("blockHide", on) }
        reloadAll()
    }

    fun chooseBlockInSearch(on: Boolean) {
        blockInSearch = on; prefs.edit { putBoolean("blockInSearch", on) }
        reloadAll()
    }

    fun chooseBlockSync(on: Boolean) {
        if (on && user == null) { say("Сначала войдите в e621"); return }
        blockSync = on; prefs.edit { putBoolean("blockSync", on) }
        if (on) syncBlacklist(loud = true)
    }

    private fun syncBlacklist(loud: Boolean) {
        val u = user ?: return
        viewModelScope.launch {
            try {
                val rules = E621.accountBlacklist(u)
                val before = blacklist.size
                if (user != u || !blockSync) return@launch
                addBlocks(rules)
                if (loud) say("С аккаунта: ${blacklist.size - before} ${plural(blacklist.size - before, "новое правило", "новых правила", "новых правил")}")
            } catch (e: Exception) {
                if (loud) say(humanError(e))
            }
        }
    }

    fun isBlocked(p: Post) = p.blocked

    /** Plain single tags the core adds as minus-tags where a site has room (e621 takes 40 tags in all). */
    private fun blockTags(): List<String> =
        if (!blockInSearch) emptyList() else blacklist
            .filter { ' ' !in it && '*' !in it && '~' !in it && !it.startsWith("-") && ':' !in it }
            .take(12)

    // The login form's fields, so the WebView can fill them in.
    var draftUser by mutableStateOf("")
    var draftKey by mutableStateOf("")

    init {
        val u = prefs.getString("user", null)
        val k = prefs.getString("key", null)
        if (!u.isNullOrBlank() && !k.isNullOrBlank()) {
            E621.auth(u, k)
            user = u
            favs.tags = "fav:$u"
        }
        draftUser = u.orEmpty()
        for (s in Site.entries) if (s != Site.E621) {
            val lu = prefs.getString("login.${s.code}.user", null)
            val lk = prefs.getString("login.${s.code}.key", null)
            if (!lu.isNullOrBlank() && !lk.isNullOrBlank()) logins[s.code] = lu to lk
        }
        pushLogins()
        main.site = site
        restoreTabs()
        showKeptPage()
        warmUp()
        // A force-stop or a restored backup leaves the switch on with no job behind it.
        if (prefs.getBoolean("notify", false)) Watch.schedule(app, true, ifMissing = true)
        recent.addAll(prefs.getString("recent", "")!!.split('\n').filter { it.isNotBlank() })
        viewModelScope.launch {
            val (s, c) = withContext(Dispatchers.IO) {
                fun list(v: Any?) = v as? JSONArray ?: JSONArray()
                Core.request("blacklist", "lines" to JSONArray(blacklist.toList()))
                // Lists kept in prefs before the core existed move into it, once.
                val oldColls = app.getSharedPreferences("collections", Context.MODE_PRIVATE).getString("colls", null)
                    ?: prefs.getString("colls", null)
                savedFrom(list(Core.request("saved_import", "list" to JSONArray(prefs.getString("saved", null) ?: "[]")))) to
                    collsFrom(list(Core.request("colls_import", "list" to JSONArray(oldColls ?: "[]"))))
            }
            showSaved(s)
            showColls(c)
            prefs.edit { remove("saved").remove("colls") }
            app.getSharedPreferences("collections", Context.MODE_PRIVATE).edit { clear() }
            if (prefs.getBoolean("blockSync", false) && user != null) syncBlacklist(loud = false)
        }
    }

    // --- search tabs ----------------------------------------------------------------------

    private fun normalizeSources(feed: Feed) {
        val old = if (feed.site == MIX) feed.mix.toList() else listOf(feed.site)
        val available = Site.entries.filter { it.code in old && ready(it) }.map { it.code }.ifEmpty { listOf("e621") }
        feed.mix.clear()
        feed.mix.addAll(available)
        feed.site = available.singleOrNull() ?: MIX
    }

    private fun restoreTabs() {
        val arr = runCatching { JSONArray(prefs.getString("tabs", "[]")) }.getOrDefault(JSONArray())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            feedTabs.add(Feed(o.optString("tags")).apply {
                site = o.optString("site", "e621"); order = o.optString("order", "order:hot")
                artistName = o.optString("artist").takeIf { it.isNotBlank() }
                // Tabs saved before each kept its own mix take the shared one.
                val m = o.optJSONArray("mix")
                mix.addAll(if (m != null) (0 until m.length()).map { m.getString(it) } else defaultMix())
            })
        }
        if (feedTabs.isEmpty()) {
            main.mix.addAll(defaultMix())
            feedTabs.add(main)
        } else {
            main = feedTabs[prefs.getInt("tabIndex", 0).coerceIn(0, feedTabs.lastIndex)]
            site = main.site
        }
        feedTabs.forEach(::normalizeSources)
        site = main.site
        showTokens(main.tags)
    }

    private fun saveTabs() {
        val arr = JSONArray()
        for (f in feedTabs) arr.put(JSONObject().put("tags", f.tags).put("site", f.site).put("order", f.order)
            .put("mix", JSONArray(f.mix.toList())).put("artist", f.artistName))
        prefs.edit { putString("tabs", arr.toString()).putInt("tabIndex", feedTabs.indexOfFirst { it === main }.coerceAtLeast(0)).putString("site", main.site) }
    }

    private data class ReturnView(
        val tab: Tab, val page: Page?, val feed: Feed?, val key: String?, val index: Int, val under: List<Opened>,
    )
    private val returns = mutableMapOf<Feed, ReturnView>()
    private val trail = TabTrail<Feed>()

    fun switchTab(i: Int) {
        val f = feedTabs.getOrNull(i) ?: return
        if (f === main) return
        viewer = null; under.clear(); page = null; tab = Tab.Feed
        reopenComments = false
        main.job?.cancel(); main.loading = false
        // A query changed but never loaded: its old posts must not stay on show.
        if (main.stale) main.posts.clear()
        main = f
        site = f.site
        history.clear()
        updateBackDepth()
        showTokens(f.tags)
        returns.remove(f)?.let { saved ->
            tab = saved.tab
            page = saved.page
            saved.feed?.takeIf { it.posts.isNotEmpty() }?.let { source ->
                val found = source.posts.indexOfFirst { it.key == saved.key }
                viewerPage = if (found >= 0) found else saved.index.coerceIn(source.posts.indices)
                under.addAll(saved.under)
                viewer = source to viewerPage
            }
        }
        saveTabs()
    }

    /** A new tab on the same source, its query to be typed. */
    fun newTab() {
        val f = Feed().apply { site = main.site; order = main.order; mix.addAll(main.mix) }
        feedTabs.add(feedTabs.indexOfFirst { it === main } + 1, f)
        switchTab(feedTabs.indexOfFirst { it === f })
        tab = Tab.Search
    }

    fun closeTab(i: Int) {
        val f = feedTabs.getOrNull(i) ?: return
        if (feedTabs.size == 1) { search(""); return }
        f.job?.cancel()
        val wasMain = f === main
        val parent = trail.parent(f)
        trail.close(f)
        returns.remove(f)
        feedTabs.removeAt(i)
        if (wasMain) switchTab(parent?.let { feedTabs.indexOf(it) } ?: i.coerceAtMost(feedTabs.lastIndex))
        else { updateBackDepth(); saveTabs() }
    }

    // --- notifications ----------------------------------------------------------------

    var notify by mutableStateOf(prefs.getBoolean("notify", false))
        private set

    fun chooseNotify(on: Boolean) {
        notify = on
        prefs.edit { putBoolean("notify", on) }
        Watch.schedule(getApplication(), on)
        say(if (on) "Проверка раз в час — по запросам со слежкой" else "Уведомления выключены")
    }

    /** A notification's saved query, opened once the list is in. */
    private var pendingSaved: Long? = null

    fun openSavedById(id: Long) {
        val q = saved.firstOrNull { it.id == id }
        if (q != null) openSaved(q) else pendingSaved = id
    }

    fun say(text: String) {
        toast = text
        toastJob?.cancel()
        toastJob = viewModelScope.launch { delay(2600); toast = null }
    }

    private fun ratingTag(): String = when (ratings.size) {
        1 -> "rating:${ratings.first()}"
        2 -> "-rating:" + listOf("s", "q", "e").first { it !in ratings }
        else -> ""
    }

    // A sort the person typed wins over the tab.
    private fun query(feed: Feed): String {
        // The best-of tab with tags typed: the best of those, by score.
        val order = (if (feed.order.startsWith(BEST)) "order:score" else feed.order).takeIf { "order:" !in feed.tags }.orEmpty()
        return listOf(feed.tags, order, ratingTag()).filter { it.isNotBlank() }.joinToString(" ")
    }

    fun setOrder(feed: Feed, order: String) {
        if (feed.order == order && order != "order:random") return
        feed.order = order
        load(feed, reset = true)
    }

    /** Whether the post panel is unfolded; kept, so a folded panel stays folded. */
    var panelOpen by mutableStateOf(prefs.getBoolean("panelOpen", true))
        private set

    fun choosePanelOpen(on: Boolean) {
        panelOpen = on
        prefs.edit { putBoolean("panelOpen", on) }
    }

    var columns by mutableIntStateOf(prefs.getInt("columns", 3))
        private set

    // --- updates from GitHub (Updates.kt) -------------------------------------------

    var updateMode by mutableStateOf(UpdateMode.of(prefs.getString("updateMode", null)))
        private set
    /** Where the newest release stands; null when nothing is to be said. */
    var update by mutableStateOf<UpdateState?>(null)
        private set
    /** The update dialog is up. */
    var updateOpen by mutableStateOf(false)
    private var updateJob: Job? = null

    fun chooseUpdateMode(m: UpdateMode) {
        updateMode = m
        prefs.edit { putString("updateMode", m.key) }
        if (m == UpdateMode.Off) { updateJob?.cancel(); if (update !is UpdateState.Ready) update = null }
    }

    /**
     * Looks for a newer release. On its own (at start) it looks at most every
     * six hours and passes over a version the person skipped; asked for, it
     * always looks and says what it found.
     */
    fun checkUpdates(manual: Boolean) {
        if (!manual && updateMode == UpdateMode.Off) return
        val now = System.currentTimeMillis()
        if (!manual && now - prefs.getLong("updateChecked", 0L) < 6 * 3_600_000L) return
        if (updateJob?.isActive == true) return
        if (manual) update = UpdateState.Checking
        updateJob = viewModelScope.launch {
            try {
                val r = Updates.latest()
                prefs.edit { putLong("updateChecked", now) }
                when {
                    r == null -> { update = null; if (manual) say("У вас последняя версия ${BuildConfig.VERSION_NAME}") }
                    !manual && prefs.getString("updateSkip", null) == r.version -> update = null
                    updateMode == UpdateMode.Download && !manual -> fetch(r, show = true)
                    else -> { update = UpdateState.Found(r); updateOpen = true }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                update = null
                if (manual) say("Не удалось проверить обновления: ${humanError(e)}")
            }
        }
    }

    /** Fetches the release's APK; [show] opens the dialog when it is ready. */
    private suspend fun fetch(r: Release, show: Boolean) {
        update = UpdateState.Downloading(r, 0f)
        try {
            val file = Updates.download(getApplication(), r) { p -> update = UpdateState.Downloading(r, p) }
            update = UpdateState.Ready(r, file)
            if (show) updateOpen = true
        } catch (e: kotlinx.coroutines.CancellationException) {
            update = UpdateState.Found(r)
            throw e
        } catch (e: Exception) {
            update = UpdateState.Failed(r, humanError(e))
        }
    }

    fun downloadUpdate() {
        val r = (update as? UpdateState.Found)?.release ?: (update as? UpdateState.Failed)?.release ?: return
        updateJob?.cancel()
        updateJob = viewModelScope.launch { fetch(r, show = false) }
    }

    /** Hands the checked APK to Android's installer, asking for the right first if need be. */
    fun installUpdate() {
        val ready = update as? UpdateState.Ready ?: return
        val ctx = getApplication<Application>()
        if (!Updates.mayInstall(ctx)) {
            say("Разрешите BooruHub устанавливать приложения и нажмите «Установить» ещё раз")
            Updates.askPermission(ctx)
            return
        }
        runCatching { Updates.install(ctx, ready.file) }.onFailure { say("Не открылся установщик: ${humanError(it as? Exception ?: Exception(it))}") }
    }

    /** Not this version: automatic checks keep quiet about it. */
    fun skipUpdate() {
        val r = update?.release ?: return
        prefs.edit { putString("updateSkip", r.version) }
        updateJob?.cancel()
        update = null
        updateOpen = false
    }

    /** How far a tap on a video's side jumps, in seconds: 5, 10 or 15. */
    var seekStep by mutableIntStateOf(prefs.getInt("seekStep", 10))
        private set

    fun chooseSeekStep(s: Int) {
        seekStep = s
        prefs.edit { putInt("seekStep", s) }
    }

    fun chooseColumns(n: Int) {
        columns = n
        prefs.edit { putInt("columns", n) }
    }

    fun load(feed: Feed, reset: Boolean, afterChallenge: Boolean = false) {
        if (feed.local) return
        // A reset that never finished: page 1 of the new query must replace the old posts.
        val fresh = reset || feed.stale
        if (!canLoadPage(reset, feed.loading, feed.end, feed.stale)) return
        feed.job?.cancel()
        if (fresh) {
            feed.barsHidden = false
            feed.page = 1; feed.end = false; feed.stale = true
            feed.mixPages.clear(); feed.mixDone.clear()
        }
        feed.loading = true
        feed.moreHidden = false
        feed.error = null
        feed.cfSite = null
        if (fresh && feedTabs.any { it === feed }) saveTabs()
        // Store the job before it can finish, including a synchronous empty mix.
        feed.job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val me = coroutineContext[Job]
            try {
                val ids = feed.ids
                // Pages whose posts are all hidden (or all seen) add nothing; take
                // the next one instead of stopping, a few at most.
                var tries = 0
                do {
                    val popular = ids == null && feed.order.startsWith(BEST) && feed.tags.isBlank() && hasBest(feed.site)
                    val favorites = when (feed) {
                        danFavs -> danHearts
                        favs -> e621Hearts
                        else -> null
                    }
                    val read = favorites?.startRead()
                    val got = when {
                        ids != null -> E621.byIds(feed.site, ids.pageFrom((feed.page - 1) * PAGE)).also {
                            if (feed.page * PAGE >= ids.size) feed.end = true
                        }
                        // The site's own best-of list knows nothing of the rating
                        // filter: it is applied here.
                        popular -> E621.popular(feed.site, feed.order.removePrefix(BEST), feed.page)
                        feed.site == MIX -> mixRound(feed)
                        else -> E621.posts(feed.site, query(feed), blockTags(), feed.page)
                    }
                    if (feed.stale) {
                        // The kept page from the last launch is replaced by the fresh
                        // one, unless a post of it is open: then the fresh posts go after.
                        if (!(feed.kept && viewer?.first === feed)) feed.posts.clear()
                        feed.stale = false
                        feed.kept = false
                    }
                    val seen = feed.posts.mapTo(HashSet()) { it.key }
                    if (favorites != null && read != null) for (p in got) favorites.receive(read, p.id, true)
                    val added = got.filter {
                        (!popular || it.rating in ratings) && !(blockHide && isBlocked(it)) &&
                            favorites?.value(it.id) != false && seen.add(it.key)
                    }
                    feed.posts.addAll(added)
                    markDanbooruLikes(feed, added)
                    if (feed.openFirstFromLink && feed.posts.isNotEmpty() && (page as? Page.Posts)?.feed === feed) {
                        feed.openFirstFromLink = false
                        open(feed, 0)
                    }
                    feed.page++
                    // A mixed feed ends when every site has; one round may bring nothing while a slow site catches up.
                    if (got.isEmpty() && ids == null && feed.site != MIX) feed.end = true
                } while (added.isEmpty() && !feed.end && ++tries < 5)
                feed.moreHidden = tries >= 5 && !feed.end
                if (fresh) {
                    feed.grid.requestScrollToItem(0)
                    if (feed === main) keepFirstPage(feed)
                }
            } catch (e: CloudflareChallenge) {
                val title = Site.of(e.site).title
                feed.error = when {
                    e.site == Site.Danbooru.code -> "Cloudflare ограничил доступ к API Danbooru. Попробуйте позже или откройте проверку вручную."
                    afterChallenge -> "$title: Cloudflare снова требует проверку. Повторите её вручную."
                    else -> "$title: Cloudflare просит проверку браузера"
                }
                feed.cfSite = e.site
                // A rejected retry must leave the manual controls available, never reopen the WebView.
                if (!afterChallenge && e.site != Site.Danbooru.code) openCloudflare(e.site)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                feed.error = humanError(e)
            } finally {
                // A load cancelled by a newer one must not mark the newer one done.
                if (feed.job === me) feed.loading = false
            }
        }
        feed.job?.start()
    }

    /**
     * One round of a mixed feed: each site at its own page. Only the sites
     * that answered move on (one that ran dry is done), so a slow site's page
     * is asked again next round instead of skipped.
     */
    private suspend fun mixRound(feed: Feed): List<Post> {
        val sources = feed.mix.toList().ifEmpty { defaultMix() }
        val sites = sources.filter { it !in feed.mixDone }
        if (sites.isEmpty()) { feed.end = true; return emptyList() }
        val r = E621.postsMix(sites.associateWith { feed.mixPages[it] ?: 1 }, query(feed), blockTags(), mixLimit(sources.size, sites.size))
        for ((s, n) in r.answered) {
            if (n == 0) feed.mixDone.add(s) else feed.mixPages[s] = (feed.mixPages[s] ?: 1) + 1
        }
        if (sites.all { it in feed.mixDone }) feed.end = true
        return r.posts
    }

    // --- an instant start ------------------------------------------------------------------

    private val keptFile get() = java.io.File(getApplication<Application>().cacheDir, "feed.json")
    private val cacheWrites = Dispatchers.IO.limitedParallelism(1)

    /** What the kept page answers: the same source, query, ratings and mix. */
    private fun keptKey(feed: Feed): String {
        // Best day/week/month share the same query string. Never reuse old
        // blacklist flags or account-specific favorites across sessions.
        val identity = JSONArray()
            .put(feed.site).put(query(feed)).put(feed.order).put(JSONArray(feed.mix.toList()))
            .put(blockHide).put(blockInSearch).put(JSONArray(blacklist.toList()))
            .put(user.orEmpty()).put(JSONArray(Site.entries.map { logins[it.code]?.first.orEmpty() }))
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toString().toByteArray())
        return android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP)
    }

    /** The main feed's first page, kept for the next launch to show at once. */
    private fun keepFirstPage(feed: Feed) {
        val key = keptKey(feed)
        val posts = feed.posts.take(PAGE)
        val cache = keptFile
        viewModelScope.launch(cacheWrites) {
            if (posts.isEmpty()) {
                cache.delete()
                return@launch
            }
            runCatching {
                val arr = JSONArray()
                for (p in posts) arr.put(p.toJson().put("blocked", p.blocked))
                val tmp = java.io.File(cache.path + ".tmp")
                tmp.writeText(JSONObject().put("key", key).put("posts", arr).toString())
                tmp.renameTo(cache)
            }
        }
    }

    /**
     * At launch: the first page kept from last time, on screen at once while
     * the fresh one loads (the feed screen starts that load, seeing [Feed.kept]).
     */
    private fun showKeptPage() {
        val o = runCatching { JSONObject(keptFile.readText()) }.getOrNull() ?: return
        if (o.optString("key") != keptKey(main) || main.posts.isNotEmpty()) return
        val a = o.optJSONArray("posts") ?: return
        val posts = (0 until a.length()).mapNotNull { runCatching { postFromJson(a.getJSONObject(it)) }.getOrNull() }
            .filter { !(blockHide && it.blocked) }
        if (posts.isEmpty()) return
        main.posts.addAll(posts)
        main.stale = true
        main.kept = true
    }

    /**
     * Opens connections to the sites the feed is about to ask, and to their
     * picture servers, while the app draws: over a VPN each TLS handshake is
     * a few hundred milliseconds the first request would otherwise wait.
     */
    private fun warmUp() {
        val sites = if (main.site == MIX) main.mix.toList().ifEmpty { defaultMix() } else listOf(main.site)
        viewModelScope.launch(Dispatchers.IO) { runCatching { E621.warm(sites) } }
        val cdns = sites.mapNotNull {
            when (it) {
                Site.E621.code -> "https://static1.e621.net/"
                Site.Danbooru.code -> "https://cdn.donmai.us/"
                else -> null
            }
        }
        for (url in cdns) {
            Net.client.newCall(okhttp3.Request.Builder().url(url).head().build()).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {}
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) = response.close()
            })
        }
    }

    /**
     * Danbooru's pages carry no "liked by you": that is asked apart, after the
     * page is on screen, and the hearts fill in a moment later.
     */
    private fun markDanbooruLikes(feed: Feed, posts: List<Post>) {
        if (logins[Site.Danbooru.code] == null || feed === danFavs) return
        val ids = posts.filter { it.site == Site.Danbooru.code }.map { it.id }
        if (ids.isEmpty()) return
        val state = danHearts
        val read = state.startRead(ids)
        viewModelScope.launch {
            try {
                for (chunk in ids.distinct().chunked(100)) {
                    if (state !== danHearts) return@launch
                    val liked = runCatching { E621.danbooruFaved(chunk) }.getOrNull() ?: return@launch
                    for (id in chunk) state.receive(read, id, id in liked)
                }
            } finally {
                state.endRead(ids)
            }
        }
    }

    fun loadMore(feed: Feed) {
        if (feed.error == null && !feed.moreHidden) load(feed, reset = false)
    }

    /** Where the person was before a search took them elsewhere: the feed as it was, and what lay open over it. */
    private class Spot(
        val tab: Tab, val page: Page?, val viewer: Pair<Feed, Int>?,
        /** When the viewer was over a collection: which one, since its feed is rebuilt on every change. */
        val coll: Long?,
        val tags: String, val order: String, val posts: List<Post>, val pageNo: Int, val end: Boolean,
        val first: Int, val offset: Int,
        val under: List<Opened>,
        val site: String,
        val mixPages: Map<String, Int>, val mixDone: Set<String>,
        val sources: List<String>,
        val artistName: String?,
    )

    /** A viewer left open under another: its feed, its page, whether its comments were up. */
    class Opened(val feed: Feed, val page: Int, val comments: Boolean)

    /** Viewers under the one on screen, as a post opened from another (an avatar, say) leaves them. */
    private val under = ArrayList<Opened>()

    /** Set when back returns to a viewer whose comments were open; that viewer takes it once. */
    var reopenComments = false

    private val history = ArrayDeque<Spot>()

    /** How many searches back can undo; the back gesture walks them before it leaves the app. */
    var backDepth by mutableIntStateOf(0)
        private set

    /** The viewer's page now; it moves with every swipe, [viewer] keeps where it opened. */
    var viewerPage = 0

    private fun updateBackDepth() {
        backDepth = history.size + if (trail.parent(main) != null) 1 else 0
    }

    private fun keepSpot() {
        if (main.posts.isEmpty() && main.tags.isBlank()) return
        history.addLast(Spot(
            // The post on screen, not the one the viewer was opened at.
            tab, page, viewer?.let { it.first to viewerPage },
            viewer?.first?.let { f -> collFeeds.entries.firstOrNull { it.value === f }?.key },
            main.tags, main.order, if (main.stale) emptyList() else main.posts.toList(), main.page, main.end,
            main.grid.firstVisibleItemIndex, main.grid.firstVisibleItemScrollOffset,
            under.toList(),
            site,
            HashMap(main.mixPages), HashSet(main.mixDone),
            activeSources,
            main.artistName,
        ))
        while (history.size > 30) history.removeFirst()
        updateBackDepth()
    }

    /** Back to before the last search: the same posts, scrolled where they were, the post still open. */
    fun goBack() {
        val s = history.removeLastOrNull()
        if (s == null) {
            if (trail.closesOnBack(main)) closeTab(feedTabs.indexOf(main))
            else trail.parent(main)?.let { switchTab(feedTabs.indexOf(it)) }
            return
        }
        updateBackDepth()
        main.job?.cancel()
        main.loading = false
        main.error = null
        main.cfSite = null
        main.moreHidden = false
        main.kept = false
        main.tags = s.tags
        main.artistName = s.artistName
        main.order = s.order
        main.posts.clear(); main.posts.addAll(s.posts)
        main.page = s.pageNo
        main.end = s.end
        if (s.site != site) moveTo(s.site)
        main.mix.clear()
        main.mix.addAll(s.sources)
        showTokens(s.tags)
        tab = s.tab
        page = s.page
        viewer = when {
            s.coll != null -> s.viewer?.let { (_, i) -> collFeed(s.coll)?.let { it to i.coerceIn(0, (it.posts.size - 1).coerceAtLeast(0)) } }
            else -> s.viewer
        }?.takeIf { it.first.posts.isNotEmpty() }
        under.clear(); if (viewer != null) under.addAll(s.under)
        main.stale = false
        main.mixPages.clear(); main.mixPages.putAll(s.mixPages)
        main.mixDone.clear(); main.mixDone.addAll(s.mixDone)
        saveTabs()
        if (s.posts.isEmpty()) load(main, reset = true)
        else main.grid.requestScrollToItem(s.first, s.offset)
    }

    /**
     * The search screen follows the query: each filter card is set from the
     * words that make one of its options (or back to "any"), and every other
     * word is a chip, so rebuilding the query from the screen loses nothing.
     */
    fun syncQuery() = showTokens(main.tags)

    private fun showTokens(t: String) {
        val words = t.split(' ').filter { it.isNotBlank() }.toMutableList()
        for (f in filters) {
            val pick = f.options.withIndex()
                .filter { (_, o) -> o.first.isNotEmpty() && o.first.split(' ').all { it in words } }
                .maxByOrNull { (_, o) -> o.first.split(' ').size }
            f.index = pick?.index ?: 0
            pick?.value?.first?.split(' ')?.forEach { words.remove(it) }
        }
        searchTokens.clear()
        searchTokens.addAll(words)
    }

    /**
     * The main feed, searching [tags]; [on] moves it to that site first (a
     * saved query's, a tapped tag's post's), unless [keepMix] and the feed is mixed.
     */
    fun search(tags: String, on: String? = null, keepMix: Boolean = false, savedMix: List<String>? = null) {
        val t = tags.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
        val move = on != null && (on != site || savedMix != null && savedMix != activeSources) && !(keepMix && site == MIX)
        if (move || t != main.tags || tab != Tab.Feed || viewer != null || page != null) keepSpot()
        if (move || t != main.tags) {
            main.posts.clear()
            main.kept = false
        }
        if (move) {
            moveTo(on!!)
            main.mix.clear()
            main.mix.addAll(savedMix ?: listOf(site))
        }
        // Save the previous order in history first. A later manual sort still wins.
        val sources = when {
            on != null && on != MIX -> listOf(on)
            site == MIX -> main.mix.toList().ifEmpty { defaultMix() }
            else -> listOf(site)
        }
        main.order = searchOrder(main.order, t) { tag -> sources.any { tagCats[catKey(it, tag)] == 1 } }
        main.tags = t
        main.searchDraft = null
        main.artistName = null
        // The search screen shows what the feed searches, minus its filter cards.
        showTokens(t)
        rememberQuery(t)
        viewer = null
        under.clear()
        page = null
        tab = Tab.Feed
        load(main, reset = true)
    }

    private fun rememberQuery(t: String) {
        if (t.isNotBlank()) {
            recent.remove(t); recent.add(0, t)
            while (recent.size > 20) recent.removeAt(recent.lastIndex)
            prefs.edit { putString("recent", recent.joinToString("\n")) }
        }
    }

    fun forgetRecent() {
        recent.clear(); prefs.edit { remove("recent") }
    }

    private var linkWaitingForKey: BooruLink? = null

    var directVideo by mutableStateOf<Pair<Site, String>?>(null)
        private set

    fun closeDirectVideo() { directVideo = null }

    internal fun openLink(link: BooruLink) {
        linkWaitingForKey = null
        if (web != null) closeWeb(solved = false)
        clearPicks()
        directVideo = link.videoUrl?.let { link.site to it }
        if (directVideo != null) {
            (page as? Page.Posts)?.feed?.openFirstFromLink = false
            viewer = null
            under.clear()
            reopenComments = false
            return
        }
        if (!ready(link.site)) {
            linkWaitingForKey = link
            needKey(link.site)
            return
        }
        viewer = null
        under.clear()
        val feed = Feed(link.tags).apply {
            site = link.site.code
            order = ""
            ids = link.postId?.let(::listOf)
            openFirstFromLink = link.postId != null
        }
        val label = link.postId?.let { "Пост #$it" } ?: link.tags
        page = Page.Posts(link.site.title, label, feed, empty = if (link.postId != null) "Пост недоступен" else "Ничего не нашлось")
    }

    fun open(feed: Feed, index: Int) {
        if (picking) { feed.posts.getOrNull(index)?.let(::togglePick); return }
        if (feed.local) markDanbooruLikes(feed, feed.posts.pageFrom(index))
        under.clear()
        viewer = feed to index
    }

    /** One post over the viewer, back returning to where it was. */
    fun openPost(p: Post, fromComments: Boolean) {
        viewer?.let { under.add(Opened(it.first, viewerPage, fromComments)) }
        while (under.size > 20) under.removeAt(0)
        viewer = Feed().apply { posts.add(p); local = true; end = true } to 0
    }

    /** Posts over the viewer, at [index], back returning to the post under them. */
    fun openOver(feed: Feed, index: Int) {
        markDanbooruLikes(feed, feed.posts)
        viewer?.let { under.add(Opened(it.first, viewerPage, false)) }
        while (under.size > 20) under.removeAt(0)
        viewer = feed to index
    }

    /** A pool from a post: read on from that post, or see all its pages. */
    private var poolJob: Job? = null

    val workingPools = mutableStateListOf<String>()

    fun poolCollection(site: String, pool: Pool): Coll? =
        colls.firstOrNull { it.pool == "$site:${pool.id}" }

    fun exportPool(site: String, pool: Pool, download: Boolean) {
        val key = "$site:${pool.id}"
        if (!download) poolCollection(site, pool)?.let { page = Page.Collection(it.id); return }
        if (key in workingPools) return
        workingPools.add(key)
        viewModelScope.launch {
            try {
                val ids = pool.posts.distinct()
                val found = HashMap<Long, Post>()
                for (chunk in ids.chunked(PAGE)) {
                    for (post in E621.byIds(site, chunk)) found[post.id] = post
                }
                val posts = ids.mapNotNull(found::get)
                val name = pool.name.trim().ifEmpty { "Пул ${pool.id}" }
                if (posts.isEmpty()) {
                    say("В пуле нет доступных постов")
                    return@launch
                }
                if (download) {
                    val indexed = ids.mapIndexedNotNull { index, id ->
                        found[id]?.takeIf { !it.fileUrl.isNullOrBlank() }?.let { index + 1 to it }
                    }
                    val added = Downloads.addPool(key, name, ids.size, indexed)
                    val skipped = ids.size - indexed.size
                    val summary = when {
                        indexed.isEmpty() -> "В пуле нет доступных оригиналов"
                        added == 0 -> "Файлы уже в загрузках"
                        else -> "В очередь добавлено: $added"
                    }
                    say(if (skipped > 0) "$summary · недоступно: $skipped" else summary)
                } else {
                    val list = collectionLock.withLock {
                        withContext(Dispatchers.IO) {
                            collsFrom(Core.ask("coll_from_pool", "pool" to key, "name" to name,
                                "posts" to JSONArray(posts.map { it.toJson() })) as JSONArray)
                        }.also(::showColls)
                    }
                    val saved = list.firstOrNull { it.pool == key }
                    if (saved == null) {
                        say("Коллекция не сохранилась")
                    } else {
                        val missing = ids.size - posts.size
                        say(if (missing > 0) "Коллекция сохранена · недоступно: $missing" else "Коллекция «$name» сохранена")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say(humanError(e))
            } finally {
                workingPools.remove(key)
            }
        }
    }

    fun openPool(pool: Pool, from: Post, read: Boolean) {
        // A second tap while the first loads: the first is dropped, not opened twice.
        poolJob?.cancel()
        val openedOn = viewer
        val ids = pool.posts.distinct()
        if (ids.isEmpty()) { say("В пуле нет постов"); return }
        val feed = Feed().apply { site = from.site; this.ids = ids; order = "" }
        val at = ids.indexOf(from.id).coerceAtLeast(0)
        val n = ids.size
        val title = pool.name
        val note = "$n ${plural(n, "пост", "поста", "постов")}"
        poolJob = viewModelScope.launch {
            try {
                // The pages up to the post, so the viewer can open on it.
                // Count requested IDs, not returned posts. Hidden pages leave gaps.
                while (!feed.end && (feed.posts.isEmpty() || (read && (feed.page - 1) * PAGE <= at))) {
                    val got = E621.byIds(feed.site, ids.pageFrom((feed.page - 1) * PAGE))
                    feed.posts.addAll(got.filter { !(blockHide && isBlocked(it)) })
                    if (feed.page * PAGE >= n) feed.end = true
                    feed.page++
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say(humanError(e)); return@launch
            }
            // Left the post meanwhile: the pool is not opened over whatever is there now.
            if (viewer !== openedOn) return@launch
            if (feed.posts.isEmpty()) { say("В пуле нет доступных постов"); return@launch }
            markDanbooruLikes(feed, feed.posts)
            if (read) {
                val i = feed.posts.indexOfFirst { it.id == from.id }.coerceAtLeast(0)
                openOver(feed, i)
            } else {
                under.clear(); viewer = null
                page = Page.Posts(title, note, feed, pool = pool)
            }
        }
    }

    /** Back in the viewer: to the viewer under it, or out to the feed. */
    fun closeViewer(feed: Feed, index: Int) {
        if (viewer?.first !== feed) return
        val previous = under.removeLastOrNull()
        if (previous != null && previous.feed.posts.isNotEmpty()) {
            reopenComments = previous.comments
            viewer = previous.feed to previous.page.coerceIn(previous.feed.posts.indices)
            return
        }

        val postKey = feed.posts.getOrNull(index)?.key
        reopenComments = false
        under.clear()
        for (list in listOf(favs, danFavs)) list.posts.removeAll { !faved(it) && !hearts(it.source).busy(it.id) }

        if (feed.posts.isNotEmpty()) {
            val currentIndex = feed.posts.indexOfFirst { it.key == postKey }
            val target = if (currentIndex >= 0) currentIndex else index.coerceIn(feed.posts.indices)
            val layout = feed.grid.layoutInfo
            val tile = layout.visibleItemsInfo.firstOrNull { it.key == feed.posts[target].key }
            val visibleTop = if (feed === main && autoHide && !feed.barsHidden) 0 else layout.viewportStartOffset
            val visible = tile != null && tile.offset.y < layout.viewportEndOffset &&
                tile.offset.y + tile.size.height > visibleTop
            if (!visible) feed.grid.requestScrollToItem(target)
        }
        viewer = null
    }

    fun setRating(r: String, on: Boolean) = chooseRatings(if (on) ratings + r else ratings - r)

    fun chooseRatings(next: Set<String>) {
        if (next.isEmpty()) return
        ratings = next
        prefs.edit { putStringSet("ratings", next) }
        reloadAll()
    }

    /** Every remote feed drops its posts and loads again when next on screen. */
    private fun reloadAll() {
        history.clear()
        returns.clear()
        trail.clear()
        backDepth = 0
        for (f in (feedTabs + listOf(main, favs, danFavs)).distinct()) {
            f.job?.cancel(); f.loading = false
            f.posts.clear(); f.error = null; f.stale = false; f.end = false
            f.kept = false; f.moreHidden = false; f.cfSite = null
        }
    }

    fun toggleOriginal(on: Boolean) {
        original = on
        prefs.edit { putBoolean("original", on) }
    }

    // --- account ----------------------------------------------------------------

    var signingIn by mutableStateOf(false)
        private set
    var loginError by mutableStateOf<String?>(null)

    fun login() {
        if (signingIn) return
        val u = draftUser.trim()
        val k = draftKey.trim()
        if (u.isEmpty() || k.isEmpty()) {
            loginError = "Нужны имя и API-ключ"; return
        }
        signingIn = true
        loginError = null
        viewModelScope.launch {
            try {
                E621.check("e621", u, k)
                E621.auth(u, k)
                prefs.edit { putString("user", u).putString("key", k) }
                user = u
                resetFavorites(Site.E621)
                draftKey = ""
                sets.clear(); setsLoaded = false
                favs.tags = "fav:$u"; favs.posts.clear(); favs.error = null
                reloadAll()
                say("Вы вошли как $u")
            } catch (e: CloudflareChallenge) {
                loginError = "Сначала пройдите проверку Cloudflare"
                openCloudflare(e.site)
            } catch (e: Exception) {
                loginError = humanError(e)
            } finally {
                signingIn = false
            }
        }
    }

    fun logout() {
        E621.auth(null, null)
        prefs.edit { remove("user").remove("key") }
        forgetSiteSession(E621.BASE)
        user = null
        resetFavorites(Site.E621)
        sets.clear(); setsLoaded = false
        favs.posts.clear(); favs.tags = ""
        reloadAll()
        say("Вы вышли")
    }

    /**
     * The site's own sign-in (made in the WebView) goes too: its cookies would
     * keep every request signed in. Cloudflare's pass stays.
     */
    private fun forgetSiteSession(url: String) {
        val cm = CookieManager.getInstance()
        val names = cm.getCookie(url).orEmpty().split(';').map { it.substringBefore('=').trim() }
        for (n in names) if (n.isNotEmpty() && !n.startsWith("cf_") && !n.startsWith("__cf")) {
            cm.setCookie(url, "$n=; Max-Age=0; Path=/")
        }
        cm.flush()
    }

    // --- the WebView ---------------------------------------------------------------

    /** Cloudflare's check on the site that asked for it (a [Site.code]). */
    fun openCloudflare(site: String = "e621") {
        val s = Site.of(site)
        if (web != null) return
        val url = when (s) {
            Site.E621 -> E621.BASE + "/posts"
            // The homepage may be public while the posts API is challenged.
            Site.Danbooru -> s.base + "/posts.json?limit=1&only=id"
            Site.Konachan -> s.base + "/post.json?limit=1&tags=rating%3Asafe"
            else -> s.base + "/"
        }
        web = Web(url, WebPurpose.Cloudflare, s.code)
    }

    fun openKeyPage() {
        web = Web(E621.BASE + "/session/new", WebPurpose.ApiKey)
    }

    fun closeWeb(solved: Boolean) {
        val was = web
        web = null
        CookieManager.getInstance().flush()
        favoriteCheck?.let { check ->
            favoriteCheck = null
            check.complete(solved)
            return
        }
        if (was?.purpose == WebPurpose.Cloudflare && solved) {
            if (was.site != Site.Danbooru.code) say("Проверка завершена")
            val feeds = listOfNotNull(main, favs, danFavs, (page as? Page.Posts)?.feed, viewer?.first)
            for (f in (feeds + feedTabs).distinct()) {
                if (f.error == null || f.cfSite != was.site) continue
                if (f === favs && user == null) continue
                load(f, reset = f.posts.isEmpty(), afterChallenge = true)
            }
        }
    }

    fun foundKey(name: String?, key: String) {
        if (!name.isNullOrBlank()) draftUser = name
        draftKey = key
        web = null
        openAccounts()
        say("Ключ найден — нажмите «Войти»")
    }

    // --- post actions ----------------------------------------------------------------

    // --- favourites and likes ----------------------------------------------------------

    private fun hearts(site: Site) = if (site == Site.E621) e621Hearts else danHearts

    private fun resetFavorites(site: Site) {
        val list = if (site == Site.E621) favs else danFavs
        list.job?.cancel()
        list.loading = false
        list.end = false
        list.page = 1
        list.posts.clear()
        list.error = null
        list.cfSite = null
        if (site == Site.E621) e621Hearts = FavoriteState() else danHearts = FavoriteState()
    }

    /** Hearts belong to the account, not the cached copy of a post. */
    fun faved(p: Post): Boolean = when (p.source) {
        Site.Danbooru -> logins[p.site] != null && (danHearts.value(p.id) ?: false)
        Site.E621 -> user != null && (e621Hearts.value(p.id) ?: p.isFav)
        else -> p.key in likeKeys
    }

    fun favoriteCount(p: Post) = hearts(p.source).count(p.id) ?: p.favCount

    fun chooseFavSite(code: String) {
        favSite = code
        prefs.edit { putString("favSite", code) }
    }

    private val likeFeeds = HashMap<String, Feed>()
    private val nobody = Feed().apply { local = true; end = true }

    /** The favourites page's feed for a site; null when the site needs a login first. */
    fun favFeed(code: String): Feed? = when {
        // Read through `likes`, so the page follows every like.
        !Site.of(code).favs -> likeFeeds.getOrPut(code) { Feed().apply { local = true; end = true; site = code; posts.addAll(likes.filter { it.site == code }) } }
        code == "e621" -> favs.takeIf { user != null }
        else -> logins[code]?.first?.let { name ->
            danFavs.also { it.tags = "ordfav:${name.replace(' ', '_')}" }
        }
    }

    /** An empty feed, for a site not signed in to. */
    fun noFeed(): Feed = nobody

    /** Likes on the phone: [on] adds the posts to them, else takes them out. */
    fun like(posts: List<Post>, on: Boolean) {
        for (p in posts) {
            if (on && p.key !in likeKeys) {
                likes.add(0, p.copy(isFav = true, blocked = false)); likeKeys[p.key] = true
            } else if (!on && likeKeys.remove(p.key) != null) {
                likes.removeAll { it.key == p.key }
            }
        }
        for ((code, f) in likeFeeds) refill(f, likes.filter { it.site == code })
        val all = JSONArray(likes.map { it.toJson() })
        prefs.edit { putString("likes", all.toString()) }
    }

    /** Votes being sent, by post: a second tap waits for the first answer. */
    private val voting = HashSet<String>()

    /**
     * Votes a post up ([dir] 1) or down (-1); the same way again takes the
     * vote back. The score moves at once, then takes e621's answer.
     */
    fun vote(feed: Feed, index: Int, dir: Int) {
        val p = feed.posts.getOrNull(index) ?: return
        if (p.source != Site.E621) return
        if (user == null) { say("Голосовать — после входа в e621"); return }
        if (!voting.add(p.key)) return
        val undo = p.vote == dir
        val next = if (undo) 0 else dir
        fun put(post: Post) {
            val i = feed.posts.indexOfFirst { it.key == p.key }
            if (i >= 0) feed.posts[i] = post
        }
        // The old vote leaves its side, the new one joins its own.
        val guess = p.copy(
            vote = next,
            score = p.score - p.vote + next,
            up = p.up - (if (p.vote == 1) 1 else 0) + (if (next == 1) 1 else 0),
            down = p.down - (if (p.vote == -1) 1 else 0) + (if (next == -1) 1 else 0),
        )
        put(guess)
        viewModelScope.launch {
            try {
                val v = E621.vote(p.site, p.id, dir, undo)
                put(guess.copy(vote = v.vote, score = v.score, up = v.up ?: guess.up, down = v.down ?: guess.down))
            } catch (e: Exception) {
                put(p)
                if (e is CloudflareChallenge) openCloudflare(e.site) else say(e.message ?: "Не вышло")
            } finally {
                voting.remove(p.key)
            }
        }
    }

    fun toggleFav(feed: Feed, index: Int) {
        val p = feed.posts.getOrNull(index) ?: return
        val s = p.source
        if (!s.favs) {
            // Kept in [likeKeys], which every feed reads: no copy of the post to fall behind.
            like(listOf(p), p.key !in likeKeys)
            return
        }
        if (if (s == Site.E621) user == null else logins[s.code] == null) {
            say("Избранное — после входа в ${s.title}"); return
        }
        if (hearts(s).busy(p.id)) return
        val on = !faved(p)
        viewModelScope.launch {
            try {
                saveFavorite(p, on)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say(if (e is CloudflareChallenge) "Cloudflare не дал изменить избранное. Попробуйте позже" else humanError(e))
            }
        }
    }

    private suspend fun saveFavorite(p: Post, on: Boolean) {
        val state = hearts(p.source)
        val count = (favoriteCount(p) + if (on) 1 else -1).coerceAtLeast(0)
        state.save(p.id, on, count, verify = { e ->
            if (web != null || e.site != p.site || state !== hearts(p.source)) throw e
            val check = kotlinx.coroutines.CompletableDeferred<Boolean>()
            favoriteCheck = check
            openCloudflare(e.site)
            if (!check.await()) throw FavoriteCheckCancelled()
        }) {
            if (state !== hearts(p.source)) throw ApiError("Аккаунт изменился")
            E621.favorite(p.site, p.id, on)
        }
        if (state !== hearts(p.source)) throw ApiError("Аккаунт изменился")
        val list = if (p.source == Site.E621) favs else danFavs
        // Keep the current pager stable until it closes.
        if (viewer?.first !== list && under.none { it.feed === list }) {
            val loaded = list.posts.isNotEmpty() || list.end
            list.posts.removeAll { it.key == p.key }
            if (on && loaded && p.rating in ratings && !(blockHide && p.blocked)) {
                list.posts.add(0, p.copy(isFav = true, favCount = count))
            }
        }
    }

    private class FavoriteCheckCancelled : Exception("Проверка отменена")

    /** Outlives the settings screen: leaving it mid-restore still ends in the restart. */
    fun restoreBackup(uri: android.net.Uri) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            runCatching { Backup.read(ctx, uri) }
                .onSuccess { Backup.restart(ctx) }
                .onFailure { say(it.message ?: "Не вышло") }
        }
    }

    fun download(p: Post) {
        if (p.fileUrl == null) { say("У поста нет файла"); return }
        if (Downloads.add(p)) say("Скачиваю #${p.id}") else say("Уже в загрузках")
    }
}

/** The newest release as the app sees it. */
sealed interface UpdateState {
    val release: Release? get() = null

    data object Checking : UpdateState
    data class Found(override val release: Release) : UpdateState
    data class Downloading(override val release: Release, val progress: Float) : UpdateState
    data class Ready(override val release: Release, val file: java.io.File) : UpdateState
    data class Failed(override val release: Release, val error: String) : UpdateState
}
