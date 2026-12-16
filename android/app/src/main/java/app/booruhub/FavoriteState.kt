package app.booruhub

import androidx.compose.runtime.mutableStateMapOf

/** One account. The grid, viewer and collections share the same optimistic change. */
internal class FavoriteState {
    private data class Heart(val on: Boolean, val count: Int?, val revision: Long)
    private val confirmed = mutableStateMapOf<Long, Heart>()
    private val pending = mutableStateMapOf<Long, Heart>()
    private class Lookup(var latest: Long, var active: Int = 0)
    private val reading = HashMap<Long, Lookup>()
    private var revision = 0L

    fun value(id: Long) = (pending[id] ?: confirmed[id])?.on
    fun count(id: Long) = (pending[id] ?: confirmed[id])?.count
    fun busy(id: Long) = id in pending

    fun startRead(ids: List<Long> = emptyList()): Long {
        val read = ++revision
        ids.forEach { id ->
            val lookup = reading.getOrPut(id) { Lookup(read) }
            lookup.latest = read
            lookup.active++
        }
        return read
    }

    fun endRead(ids: List<Long>) {
        ids.forEach { id ->
            val lookup = reading[id] ?: return@forEach
            if (--lookup.active == 0) reading.remove(id)
        }
    }

    fun receive(read: Long, id: Long, on: Boolean) {
        val previous = confirmed[id]
        if ((previous != null && previous.revision > read) || (reading[id]?.latest ?: 0L) > read) return
        // Don't retain every unliked post ever scrolled past.
        if (on || previous != null) confirmed[id] = Heart(on, null, read)
    }

    fun begin(id: Long, on: Boolean, count: Int): Boolean {
        if (busy(id)) return false
        pending[id] = Heart(on, count, ++revision)
        return true
    }

    fun finish(id: Long, saved: Boolean) {
        val change = pending.remove(id) ?: return
        if (saved) confirmed[id] = change.copy(revision = ++revision)
    }

    suspend fun save(
        id: Long, on: Boolean, count: Int,
        verify: suspend (CloudflareChallenge) -> Unit,
        write: suspend () -> Unit,
    ) {
        if (!begin(id, on, count)) throw ApiError("Избранное уже обновляется")
        var saved = false
        try {
            try {
                write()
            } catch (e: CloudflareChallenge) {
                verify(e)
                write()
            }
            saved = true
        } finally {
            finish(id, saved)
        }
    }
}
