package app.booruhub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BooruLinkTest {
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
