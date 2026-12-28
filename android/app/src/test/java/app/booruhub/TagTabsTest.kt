package app.booruhub

import org.junit.Assert.*
import org.junit.Test

class TagTabsTest {
    @Test fun backClosesOnlyTabsCreatedByTheTransition() {
        val trail = TabTrail<String>()
        trail.follow("home", "artist", created = true)
        trail.follow("artist", "tag", created = true)
        assertTrue(trail.closesOnBack("tag"))
        trail.close("tag")
        assertFalse(trail.closesOnBack("tag"))
        assertTrue(trail.closesOnBack("artist"))
        assertEquals("home", trail.parent("artist"))
        trail.follow("other", "artist", created = false)
        assertFalse(trail.closesOnBack("artist"))
        assertEquals("other", trail.parent("artist"))
    }

    @Test fun closingIntermediateTabSkipsIt() {
        val trail = TabTrail<String>()
        trail.follow("home", "artist")
        trail.follow("artist", "tag", created = true)
        assertEquals("artist", trail.parent("tag"))
        assertEquals("home", trail.parent("artist"))
        trail.close("artist")
        assertTrue(trail.closesOnBack("tag"))
        assertEquals("home", trail.parent("tag"))
        trail.close("home")
        assertFalse(trail.closesOnBack("tag"))
        assertNull(trail.parent("tag"))
    }

    @Test fun reopeningAncestorCannotLoop() {
        val trail = TabTrail<Int>()
        trail.follow(1, 2)
        trail.follow(2, 3)
        trail.follow(3, 1)
        trail.follow(1, 1)
        assertEquals(3, trail.parent(1))
        assertEquals(2, trail.parent(3))
        assertNull(trail.parent(2))
    }

    @Test fun sourceOrderDoesNotMatterButArtistAndSourceSetDo() {
        val q = TagQuery("fox", setOf("e621", "danbooru"), false)
        assertEquals(q, q.copy(sites = setOf("danbooru", "e621")))
        assertNotEquals(q, q.copy(artist = true))
        assertNotEquals(q, q.copy(sites = setOf("e621")))
    }
}
