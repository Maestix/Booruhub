package app.booruhub

enum class TagTarget(val title: String) {
    New("В новой вкладке"), Current("В текущей вкладке"), Background("В фоне")
}

/** Source order is cosmetic, but changing one source changes the result. */
internal data class TagQuery(val tags: String, val sites: Set<String>, val artist: Boolean)

/** One return path per open tab. Following a link to an ancestor must not form a loop. */
internal class TabTrail<T : Any> {
    private data class Link<T>(val parent: T, val closeOnBack: Boolean)
    private val parents = mutableMapOf<T, Link<T>>()

    fun parent(tab: T): T? = parents[tab]?.parent

    fun closesOnBack(tab: T): Boolean = parents[tab]?.closeOnBack == true

    fun follow(from: T, to: T, created: Boolean = false) {
        if (from == to) return
        var cursor = from
        while (true) {
            val next = parent(cursor) ?: break
            if (next == to) {
                parents.remove(cursor)
                break
            }
            cursor = next
        }
        parents[to] = Link(from, closeOnBack = created)
    }

    fun close(tab: T) {
        val previous = parents.remove(tab)?.parent
        for ((child, link) in parents.filterValues { it.parent == tab }) {
            if (previous == null) parents.remove(child) else parents[child] = link.copy(parent = previous)
        }
    }

    fun clear() = parents.clear()
}
