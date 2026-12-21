package app.booruhub

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class BooruLink(
    val site: Site,
    val postId: Long? = null,
    val tags: String = "",
    val videoUrl: String? = null,
) {
    companion object {
        private val sharedUrl = Regex("""(?:^|\s)(https?://[^\s<>"“”]+)""", RegexOption.IGNORE_CASE)

        fun fromShare(text: CharSequence?): BooruLink? {
            if (text == null || text.length > 32_768) return null
            return sharedUrl.findAll(text).firstNotNullOfOrNull { match ->
                parse(match.groupValues[1])
            }
        }

        fun parse(raw: String): BooruLink? {
            val url = raw.toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            val videoSite = when (url.host) {
                "static1.e621.net" -> Site.E621
                "cdn.donmai.us" -> Site.Danbooru
                "video-cdn1.gelbooru.com" -> Site.Gelbooru
                "aws-mp4.rule34.xxx" -> Site.Rule34
                "konachan.net", "www.konachan.net" -> Site.Konachan
                else -> null
            }
            val extension = url.pathSegments.lastOrNull()?.substringAfterLast('.', "")?.lowercase()
            if (videoSite != null && url.isHttps && url.port == 443 && extension in listOf("mp4", "webm")) {
                return BooruLink(videoSite, videoUrl = url.toString())
            }
            val site = when (url.host) {
                "e621.net" -> Site.E621
                "danbooru.donmai.us" -> Site.Danbooru
                "gelbooru.com", "www.gelbooru.com" -> Site.Gelbooru
                "rule34.xxx", "www.rule34.xxx" -> Site.Rule34
                "konachan.net", "www.konachan.net" -> Site.Konachan
                else -> return null
            }
            val path = url.pathSegments.dropLastWhile(String::isEmpty)
            fun post(id: String?): BooruLink? =
                id?.takeIf { it.all { ch -> ch in '0'..'9' } }?.toLongOrNull()?.takeIf { it > 0 }
                    ?.let { BooruLink(site, postId = it) }
            fun search() = BooruLink(site, tags = url.queryParameter("tags").orEmpty())

            return when (site) {
                Site.E621, Site.Danbooru -> when {
                    path == listOf("posts") || path == listOf("post", "index") -> search()
                    path.size == 2 && path[0] == "posts" -> post(path[1])
                    path.take(2) == listOf("post", "show") -> post(path.getOrNull(2))
                    else -> null
                }
                Site.Konachan -> when {
                    path == listOf("post") || path == listOf("post", "index") -> search()
                    path.take(2) == listOf("post", "show") -> post(path.getOrNull(2))
                    else -> null
                }
                Site.Gelbooru, Site.Rule34 -> {
                    if (path.isNotEmpty() && path != listOf("index.php")) return null
                    if (url.queryParameter("page") != "post") return null
                    when (url.queryParameter("s")) {
                        "view" -> post(url.queryParameter("id"))
                        "list" -> search().let { if (it.tags == "all") it.copy(tags = "") else it }
                        else -> null
                    }
                }
            }
        }
    }
}

internal fun openOutsideBooruHub(context: Context, uri: Uri) {
    val view = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
    val chooser = Intent.createChooser(view, null).putExtra(
        Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)),
    )
    context.startActivity(chooser)
}
