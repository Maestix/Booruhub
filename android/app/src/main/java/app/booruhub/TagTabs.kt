package app.booruhub

enum class TagTarget(val title: String) {
    New("В новой вкладке"), Current("В текущей вкладке"), Background("В фоне")
}

/** Source order is cosmetic, but changing one source changes the result. */
internal data class TagQuery(val tags: String, val sites: Set<String>, val artist: Boolean)

/** One return path per open tab. Following a link to an ancestor must not form a loop. */
internal class TabTrail<T : Any> {
    private val parents = mutableMapOf<T, T>()

    fun parent(tab: T): T? = parents[tab]

    fun follow(from: T, to: T) {
        if (from == to) return
        var cursor = from
        while (true) {
            val next = parents[cursor] ?: break
            if (next == to) {
                parents.remove(cursor)
                break
            }
            cursor = next
        }
        parents[to] = from
    }

    fun close(tab: T) {
        val previous = parents.remove(tab)
        for (child in parents.filterValues { it == tab }.keys) {
            if (previous == null) parents.remove(child) else parents[child] = previous
        }
    }

    fun clear() = parents.clear()
}
