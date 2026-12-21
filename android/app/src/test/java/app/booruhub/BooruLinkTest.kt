package app.booruhub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BooruLinkTest {
    @Test fun opensSharedPostsWithOrWithoutTitle() {
        for (site in Site.entries) {
            val url = site.postUrl(42)
            val expected = BooruLink(site, postId = 42)
            assertEquals(expected, BooruLink.fromShare(url))
            assertEquals(expected, BooruLink.fromShare("Название поста\n$url текст"))
        }
        val video = "https://aws-mp4.rule34.xxx//images/2547/example.mp4?16325579"
        assertEquals(BooruLink(Site.Rule34, videoUrl = video), BooruLink.fromShare("Video $video"))
    }

    @Test fun ignoresUnrelatedShares() {
        assertNull(BooruLink.fromShare(null))
        assertNull(BooruLink.fromShare("Просто текст"))
        assertNull(BooruLink.fromShare("https://e621.net.example.org/posts/42"))
        assertNull(BooruLink.fromShare("https://example.org/?next=https://e621.net/posts/42"))
    }

    @Test fun opensCanonicalPostsOnEverySource() {
        for (site in Site.entries) {
            assertEquals(BooruLink(site, postId = 42), BooruLink.parse(site.postUrl(42)))
        }
        assertEquals(BooruLink(Site.Konachan, postId = 42),
            BooruLink.parse("https://www.konachan.net/post/show/42/title"))
    }

    @Test fun searchesWithDecodedTags() {
        assertEquals(BooruLink(Site.Danbooru, tags = "rating:g +sky"),
            BooruLink.parse("https://danbooru.donmai.us/posts?tags=rating%3Ag+%2Bsky"))
        assertEquals(BooruLink(Site.Rule34, tags = "fox"),
            BooruLink.parse("https://www.rule34.xxx/index.php?s=list&page=post&tags=fox"))
    }

    @Test fun acceptsShortLegacyLinksAndNormalizesTheAllListing() {
        assertEquals(BooruLink(Site.Rule34, postId = 42),
            BooruLink.parse("https://rule34.xxx/?s=view&id=42&page=post"))
        assertEquals(BooruLink(Site.Gelbooru),
            BooruLink.parse("https://gelbooru.com/?page=post&s=list&tags=all"))
        assertNull(BooruLink.parse("https://rule34.xxx/?page=forum&s=view&id=42"))
    }

    @Test fun opensDirectRule34Mp4AndPreservesItsQuery() {
        val url = "https://aws-mp4.rule34.xxx//images/2547/example.mp4?16325579"
        assertEquals(BooruLink(Site.Rule34, videoUrl = url), BooruLink.parse(url))
        assertEquals(BooruLink(Site.Rule34, videoUrl = url.replace("//images", "/images")),
            BooruLink.parse(url.replace("//images", "/images")))
        assertNull(BooruLink.parse(url.replace(".mp4", ".jpg")))
        assertNull(BooruLink.parse(url.replace("https:", "http:")))
        assertNull(BooruLink.parse(url.replace("rule34.xxx", "rule34.xxx.example.org")))
    }

    @Test fun opensMp4AndWebmOnTheOtherMediaHosts() {
        val hosts = mapOf(
            Site.E621 to "static1.e621.net/data/example",
            Site.Danbooru to "cdn.donmai.us/original/example",
            Site.Gelbooru to "video-cdn1.gelbooru.com/video/example",
            Site.Konachan to "konachan.net/image/example",
        )
        for ((site, path) in hosts) for (extension in listOf("mp4", "webm")) {
            val url = "https://$path.$extension"
            assertEquals(BooruLink(site, videoUrl = url), BooruLink.parse(url))
        }
    }

    @Test fun ignoresUnrelatedPagesAndInvalidIds() {
        for (url in listOf(
            "https://e621.net.example.com/posts/42",
            "https://example.com@e621.net/posts/42",
            "ftp://e621.net/posts/42",
            "https://e621.net/posts/0",
            "https://e621.net/posts/999999999999999999999",
            "https://gelbooru.com/index.php?page=account&s=view&id=42",
        )) assertNull(url, BooruLink.parse(url))
    }
}
