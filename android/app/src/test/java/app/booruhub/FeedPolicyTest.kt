package app.booruhub

import org.junit.Assert.*
import org.junit.Test

class FeedPolicyTest {
    @Test fun secondSourceStartsAMixAndLastSourceStaysOn() {
        val single = listOf("danbooru")
        assertEquals(single, toggleSource(single, "danbooru", false))
        val both = toggleSource(single, "e621", true)
        assertEquals(listOf("e621", "danbooru"), both)
        assertEquals(both, toggleSource(both, "e621", true))
        assertEquals(single, toggleSource(both, "e621", false))
        val three = toggleSource(both, "konachan", true)
        assertEquals(listOf("e621", "konachan"), toggleSource(three, "danbooru", false))
    }

    @Test fun scrollingCannotRestartAnActiveRefresh() {
        for (stale in listOf(false, true)) {
            assertFalse(canLoadPage(reset = false, loading = true, end = false, stale = stale))
        }
        assertTrue(canLoadPage(reset = true, loading = true, end = true, stale = true))
        assertFalse(canLoadPage(reset = false, loading = false, end = true, stale = false))
        assertTrue(canLoadPage(reset = false, loading = false, end = false, stale = true))
    }

    @Test fun poolPagesAreBoundedOrderedAndIndependent() {
        val ids = (0..PAGE * 2).toMutableList()
        val middle = ids.pageFrom(PAGE)
        assertEquals(listOf(PAGE * 2), ids.pageFrom(PAGE * 2))
        assertTrue(ids.pageFrom(ids.size).isEmpty())
        ids.clear()
        assertEquals((PAGE until PAGE * 2).toList(), middle)
    }

    @Test fun dragCanReverseAndCrossItsAnchorWithoutLosingExistingPicks() {
        val before = setOf(1, 5, 8)
        for (adding in listOf(false, true)) {
            val anchor = if (adding) 4 else 5
            val picked = before.toMutableSet()
            if (adding) picked.add(anchor) else picked.remove(anchor)
            var last = anchor
            for (next in listOf(8, 8, 6, 1, 3, 7, anchor)) {
                val range = minOf(anchor, next)..maxOf(anchor, next)
                for (i in changedTiles(last, next)) {
                    if (if (i in range) adding else i in before) picked.add(i) else picked.remove(i)
                }
                assertEquals(if (adding) before + range else before - range, picked)
                last = next
            }
        }
    }

    @Test fun synchronizedRulesAreNormalizedAndDeduplicatedInOrder() {
        assertEquals(listOf("fox solo", "blue"), newBlockRules(listOf("red"),
            listOf(" RED ", "Fox   solo", "", "blue", "fox solo")))
    }
}
