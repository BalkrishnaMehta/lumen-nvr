package org.lumennvr.app.ui

import java.time.LocalDate
import java.time.LocalDateTime
import org.lumennvr.app.data.ArchiveRange

/** Grid geometry and remote-control navigation, ported from the desktop viewer. */
object GridNav {
    /** Columns in landscape: 2 for 2 and 4 tiles, 3 for 6, 4 for 8, as on desktop. */
    fun columns(layout: Int): Int = when (layout) {
        1 -> 1
        2, 4 -> 2
        6 -> 3
        else -> 4
    }

    /** (columns, rows). Portrait screens turn the grid on its side. */
    fun shape(layout: Int, portrait: Boolean): Pair<Int, Int> {
        val columns = columns(layout)
        val rows = (layout + columns - 1) / columns
        return if (portrait && layout > 1) rows to columns else columns to rows
    }

    fun pageCount(count: Int, layout: Int) = maxOf(1, (count + layout - 1) / layout)

    /**
     * Moves the selection the way the desktop arrow keys do. Pages sit side by side,
     * so Left/Right continue along the same row into the next page and Up/Down stay
     * in the column, crossing into the next page past the bottom row. Empty tiles are skipped.
     * Returns null when nothing lies in that direction.
     */
    fun move(selected: Int, count: Int, layout: Int, columns: Int, horizontal: Boolean, delta: Int): Int? {
        if (count == 0) return null
        val rows = (layout + columns - 1) / columns
        val page = selected / layout
        val cell = selected % layout
        val row = cell / columns
        val column = cell % columns
        val length = if (horizontal) columns else rows
        val offset = if (horizontal) column else row
        val limit = pageCount(count, layout) * length
        var position = page * length + offset
        while (true) {
            val next = position + delta
            if (next < 0 || next >= limit) return null
            position = next
            val slot = if (horizontal) {
                position / columns * layout + row * columns + position % columns
            } else {
                position * columns + column
            }
            if (slot < count) return slot
        }
    }

    /** First camera on the page [delta] pages away, clamped to the ends; null at the edge. */
    fun turnPage(selected: Int, count: Int, layout: Int, delta: Int): Int? {
        val current = selected / layout
        val page = (current + delta).coerceIn(0, pageCount(count, layout) - 1)
        return if (page == current) null else minOf(page * layout, count - 1)
    }
}

/** Where archive playback should start for a day, as the desktop's archive_start. */
object ArchiveStart {
    fun pick(day: LocalDate, ranges: List<ArchiveRange>, now: LocalDateTime): Int? {
        val spans = ranges.mapNotNull { secondsOf(day, it) }.sortedBy { it.first }
        if (spans.isEmpty()) return null
        val preferred = if (day == now.toLocalDate()) (now.toLocalTime().toSecondOfDay() - 60).coerceAtLeast(0) else 0
        spans.firstOrNull { preferred in it.first until it.second }?.let { return preferred }
        return spans.firstOrNull { it.first >= preferred }?.first ?: spans.last().first
    }

    /** The part of [range] inside [day], as seconds of the day. */
    fun secondsOf(day: LocalDate, range: ArchiveRange): Pair<Int, Int>? {
        val dayStart = day.atStartOfDay()
        val dayEnd = day.plusDays(1).atStartOfDay()
        val start = if (range.start.isBefore(dayStart)) dayStart else range.start
        val end = if (range.end.isAfter(dayEnd)) dayEnd else range.end
        if (!start.isBefore(end)) return null
        val s = java.time.Duration.between(dayStart, start).seconds.toInt()
        val e = java.time.Duration.between(dayStart, end).seconds.toInt()
        return s to e
    }
}

fun clock(seconds: Int): String {
    val s = seconds.coerceIn(0, 86_399)
    return "%02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
}
