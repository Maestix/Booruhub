package app.booruhub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DownloadTest {
    @Test fun poolNamesStayWithinOneFolder() {
        assertEquals("Comic _ Part 1", poolFolder("Comic / Part 1"))
        assertEquals("Пул", poolFolder(".."))
        assertEquals("Глава 1", poolFolder("  Глава 1  "))
        assertEquals(64, poolFolder("a".repeat(80)).length)
    }

    @Test fun completeFileAndUnknownLength() {
        assertEquals(248001L, downloadSize(200, null, 0, 248001, 248001))
        assertEquals(248001L, downloadSize(200, null, 0, -1, 248001))
        assertEquals(0L, downloadSize(200, null, 0, -1, 0))
    }

    @Test fun resumeCountsBytesAlreadyOnDisk() {
        assertEquals(1000L, downloadSize(206, "bytes 300-999/1000", 300, 700, 1000))
    }

    @Test fun refuseWrongOffsetsAndIncompleteOriginals() {
        for (range in listOf(null, "bytes 0-699/1000", "bytes 300-800/1000", "bytes 300-999/999")) {
            assertThrows(ApiError::class.java) { downloadSize(206, range, 300, 700, 1000) }
        }
        assertThrows(ApiError::class.java) { downloadSize(200, null, 0, 100, 1000) }
        assertThrows(ApiError::class.java) { downloadSize(200, null, 0, 0, 0) }
    }
}
