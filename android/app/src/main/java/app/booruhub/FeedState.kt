package app.booruhub

import androidx.compose.foundation.lazy.staggeredgrid.LazyStaggeredGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.Job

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
    var searchDraft by mutableStateOf<TextFieldValue?>(null)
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
