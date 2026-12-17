package app.booruhub

import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryTest {
    private val items = listOf(
        Coll(1, "Пейзажи", 0, updatedAt = 20),
        Coll(2, "Архив", 1, updatedAt = 10),
        Coll(3, "Эскизы", 2, updatedAt = 5, pinned = true),
    )

    @Test fun pathsRespectParentsAndStopAtCycles() {
        val child = items[1].copy(parent = 1)
        val leaf = items[2].copy(parent = 2)
        assertEquals(listOf(1L, 2L, 3L), leaf.lineage(listOf(items.first(), child, leaf)).map { it.id })
        assertEquals(listOf(3L), leaf.lineage(emptyList()).map { it.id })
        assertEquals(3, leaf.lineage(listOf(items.first().copy(parent = 3), child, leaf)).size)
    }

    @Test fun pinnedCollectionsComeFirst() {
        assertEquals(listOf(3L, 1L, 2L), items.visibleCollections("", CollectionSort.Recent).map { it.id })
        assertEquals(listOf(3L, 2L, 1L), items.visibleCollections("", CollectionSort.Name).map { it.id })
    }

    @Test fun searchIgnoresCaseAndWhitespace() {
        assertEquals(listOf(items.first()), items.visibleCollections("  ПЕЙЗ ", CollectionSort.Size))
        assertEquals(emptyList<Coll>(), items.visibleCollections("нет", CollectionSort.Recent))
    }
}
