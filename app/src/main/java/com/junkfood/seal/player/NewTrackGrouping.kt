package com.junkfood.seal.player

import java.util.UUID

/**
 * Groups new tracks without touching what is already grouped. A piece is decided once, its
 * order included, so moving things around in the playlist later cannot scramble it.
 *
 * The one thing a new track can change is a piece right beside it in the playlist, which it
 * may be a missing part of. So the new tracks are looked at together with the piece on
 * either side, and everything else is left out.
 */
internal object NewTrackGrouping {

    /**
     * The stretches of [playlistOrder] to look at: each run of ungrouped tracks, plus the
     * whole of the piece just before it and just after it.
     */
    fun windows(playlistOrder: List<Track>): List<List<Track>> {
        val wanted = BooleanArray(playlistOrder.size) { playlistOrder[it].pieceKey == null }
        fun takePiece(from: Int, step: Int) {
            val key = playlistOrder.getOrNull(from)?.pieceKey ?: return
            var i = from
            while (playlistOrder.getOrNull(i)?.pieceKey == key) {
                wanted[i] = true
                i += step
            }
        }
        playlistOrder.forEachIndexed { i, track ->
            if (track.pieceKey == null) {
                takePiece(i - 1, -1)
                takePiece(i + 1, 1)
            }
        }
        val windows = mutableListOf<MutableList<Track>>()
        playlistOrder.forEachIndexed { i, track ->
            if (!wanted[i]) return@forEachIndexed
            if (i == 0 || !wanted[i - 1]) windows += mutableListOf<Track>()
            windows.last() += track
        }
        return windows
    }

    /**
     * Applies [assignments], one per track of [window], and returns the tracks that changed.
     *
     * A new track the answer puts with a grouped neighbour joins that piece, under the name
     * it already has. The rest form new pieces. Grouped tracks are never moved, split or
     * merged; the most that happens to one is that a lone track gets its part name when it
     * gains company.
     */
    fun apply(window: List<Track>, assignments: List<GeminiGrouper.Assignment>): List<Track> {
        val changed = mutableListOf<Track>()
        var start = 0
        while (start < window.size) {
            var end = start + 1
            while (end < window.size &&
                assignments[end].pieceIndex == assignments[start].pieceIndex
            ) end++

            val run = start until end
            val grouped = run.filter { window[it].pieceKey != null }
            val newKey = UUID.randomUUID().toString()
            val joined = mutableSetOf<String?>()
            run.filter { window[it].pieceKey == null }.forEach { i ->
                val neighbour = grouped.minByOrNull { kotlin.math.abs(it - i) }?.let(window::get)
                joined += neighbour?.pieceKey
                changed += window[i].copy(
                    pieceKey = neighbour?.pieceKey ?: newKey,
                    pieceTitle = neighbour?.pieceTitle ?: assignments[i].pieceTitle,
                    piecePerformer = neighbour?.piecePerformer ?: assignments[i].performer,
                    partLabel = assignments[i].part,
                )
            }
            grouped.filter { window[it].pieceKey in joined && window[it].partLabel.isNullOrBlank() }
                .forEach { changed += window[it].copy(partLabel = assignments[it].part) }
            start = end
        }
        return changed
    }

    /**
     * Records where every grouped track of [playlistOrder] now stands, so that is where it
     * stays whatever happens to the playlist.
     */
    fun settle(playlistOrder: List<Track>): List<Track> {
        val place = arrangeAlphabetically(playlistOrder).first.withIndex()
            .associate { (i, track) -> track.videoId to i }
        return playlistOrder.map {
            if (it.pieceKey == null) it else it.copy(position = place.getValue(it.videoId))
        }
    }
}
