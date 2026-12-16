package app.booruhub

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FavoriteStateTest {
    private val state = FavoriteState()
    private val id = 42L

    @Test fun challengedLikeResumesExactlyOnce() = runBlocking<Unit> {
        var calls = 0
        var checks = 0
        state.save(id, true, 5, verify = {
            checks++
            assertEquals(true, state.value(id))
            assertFalse(state.begin(id, false, 4))
        }) {
            if (++calls == 1) throw CloudflareChallenge("danbooru")
        }
        assertEquals(2, calls)
        assertEquals(1, checks)
        assertEquals(true, state.value(id))
        assertEquals(5, state.count(id))
        assertFalse(state.busy(id))
    }

    @Test fun cancelledOrRejectedCheckRollsBackUnlike() = runBlocking<Unit> {
        state.receive(state.startRead(), id, true)
        for (cancel in listOf(true, false)) {
            var calls = 0
            val result = runCatching {
                state.save(id, false, 3, verify = { if (cancel) throw ApiError("cancelled") }) {
                    calls++
                    throw CloudflareChallenge("danbooru")
                }
            }
            assertTrue(result.isFailure)
            assertEquals(if (cancel) 1 else 2, calls)
            assertEquals(true, state.value(id))
            assertFalse(state.busy(id))
        }
    }

    @Test fun lateReadsCannotUndoAWrite() = runBlocking<Unit> {
        val early = state.startRead()
        var during = 0L
        state.save(id, false, 0, verify = { fail() }) { during = state.startRead() }
        state.receive(early, id, true)
        state.receive(during, id, true)
        assertEquals(false, state.value(id))
        state.receive(state.startRead(), id, true)
        assertEquals(true, state.value(id))
    }

    @Test fun ordinaryErrorsNeverReplayWrites() = runBlocking<Unit> {
        var calls = 0
        val failure = runCatching {
            state.save(id, true, 1, verify = { fail() }) { calls++; throw ApiError("denied") }
        }
        assertTrue(failure.exceptionOrNull() is ApiError)
        assertEquals(1, calls)
        assertNull(state.value(id))
        assertFalse(state.busy(id))
    }

    @Test fun olderLookupCannotRestoreAnUnlikedHeart() {
        val ids = listOf(id)
        val first = state.startRead(ids)
        val second = state.startRead(ids)
        state.receive(second, id, false)
        state.endRead(ids)
        state.receive(first, id, true)
        state.endRead(ids)
        assertNotEquals(true, state.value(id))
    }

    @Test fun exhaustedSourcesDoNotChangePageSize() {
        for (total in 1..4) for (active in 1..total) {
            assertEquals(mixLimit(total, total) / total, mixLimit(total, active) / active)
        }
    }
}
