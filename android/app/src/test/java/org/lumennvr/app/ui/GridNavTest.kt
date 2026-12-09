package org.lumennvr.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.lumennvr.app.data.ArchiveRange
import java.time.LocalDate
import java.time.LocalDateTime

class GridNavTest {
    /** Mirrors the desktop test: 4-tile layout, 9 cameras, arrow keys cross pages. */
    @Test
    fun arrowKeysMoveSelectionAcrossPages() {
        var selected = 0
        val count = 9
        val layout = 4
        val columns = GridNav.columns(layout)
        // (horizontal, delta, expected)
        val steps = listOf(
            Triple(true, 1, 1), Triple(false, 1, 3), Triple(true, -1, 2), Triple(false, -1, 0),
            Triple(false, -1, 0), Triple(true, 1, 1), Triple(true, 1, 4), Triple(true, 1, 5),
            Triple(false, 1, 7), Triple(false, 1, 7), Triple(true, -1, 6),
        )
        for ((horizontal, delta, expected) in steps) {
            selected = GridNav.move(selected, count, layout, columns, horizontal, delta) ?: selected
            assertEquals("h=$horizontal d=$delta", expected, selected)
        }
    }

    @Test
    fun upFromTheTopRowReportsTheEdge() {
        assertNull(GridNav.move(1, 4, 4, 2, horizontal = false, delta = -1))
    }

    @Test
    fun turnPageClampsAtTheEnds() {
        assertEquals(4, GridNav.turnPage(1, 9, 4, 1))
        assertEquals(8, GridNav.turnPage(4, 9, 4, 1))
        assertNull(GridNav.turnPage(8, 9, 4, 1))
        assertNull(GridNav.turnPage(0, 9, 4, -1))
    }

    @Test
    fun archiveStartKeepsTheClockTimeInsideFootageAndFallsBackOtherwise() {
        val day = LocalDate.of(2026, 12, 5)
        val full = listOf(ArchiveRange(day.atStartOfDay(), day.atTime(23, 59, 59)))
        val now = day.atTime(14, 0)
        assertEquals(14 * 3600 - 60, ArchiveStart.pick(day, full, now))
        val morning = listOf(ArchiveRange(day.atTime(8, 0), day.atTime(9, 0)))
        assertEquals(8 * 3600, ArchiveStart.pick(day, morning, now))
        assertEquals(8 * 3600, ArchiveStart.pick(day, morning, LocalDateTime.of(2026, 12, 6, 1, 0)))
        assertNull(ArchiveStart.pick(day, emptyList(), now))
    }
}
