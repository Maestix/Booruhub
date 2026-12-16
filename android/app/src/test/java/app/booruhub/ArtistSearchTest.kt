package app.booruhub

import org.junit.Assert.assertEquals
import org.junit.Test

class ArtistSearchTest {
    private fun order(tags: String, current: String = "order:hot") =
        searchOrder(current, tags) { it == "butterchalk" }

    @Test fun artistDoesNotInheritTheFeedOrder() {
        for (sort in listOf("order:hot", "order:random", "best:day", "order:comment_bumped")) {
            assertEquals("", order("butterchalk", sort))
        }
        assertEquals("", order("butterchalk rating:s type:gif"))
    }

    @Test fun otherSearchesKeepTheirOrder() {
        for (query in listOf("", "landscape", "-butterchalk", "fav:butterchalk")) {
            assertEquals("order:hot", order(query))
        }
    }
}
