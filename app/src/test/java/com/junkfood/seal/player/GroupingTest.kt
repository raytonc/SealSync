package com.junkfood.seal.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupingTest {

    private fun inputs(n: Int) = List(n) { GeminiGrouper.Input("Track $it", "Artist") }

    @Test
    fun `every track gets exactly one assignment, in order`() {
        val answer = """
            {"pieces":[
              {"title":"Bach: Partita No. 3","performer":"Hahn","tracks":[{"i":0,"part":"I. Preludio"},{"i":1,"part":"II. Loure"}]},
              {"title":"Song","performer":"Someone","tracks":[{"i":2,"part":""}]}
            ]}
        """.trimIndent()
        val result = GeminiGrouper.parse(inputs(3), answer)
        assertEquals(3, result.size)
        assertEquals(result[0].pieceIndex, result[1].pieceIndex)
        assertTrue(result[1].pieceIndex != result[2].pieceIndex)
        assertEquals("II. Loure", result[1].part)
        assertEquals("Bach: Partita No. 3", result[0].pieceTitle)
    }

    @Test
    fun `a missed track becomes its own piece and bad indices are ignored`() {
        val answer = """
            {"pieces":[
              {"title":"A","performer":"P","tracks":[{"i":0,"part":"x"},{"i":0,"part":"dup"},{"i":99,"part":"out of range"}]}
            ]}
        """.trimIndent()
        val result = GeminiGrouper.parse(inputs(2), answer)
        assertEquals(2, result.size)
        assertEquals("x", result[0].part)
        assertEquals("Track 1", result[1].pieceTitle)
        assertTrue(result[0].pieceIndex != result[1].pieceIndex)
    }

    @Test(expected = GeminiGrouper.GroupingException::class)
    fun `an unreadable answer throws rather than guessing`() {
        GeminiGrouper.parse(inputs(2), "not json")
    }

    private fun track(id: String, key: String?, part: String? = null) = Track(
        videoId = id,
        uri = "content://test/$id",
        title = "Title $id",
        artist = "Artist",
        durationMs = 1000,
        pieceKey = key,
        pieceTitle = key?.let { "Piece $it" },
        piecePerformer = key?.let { "Perf" },
        partLabel = part,
    )

    @Test
    fun `only adjacent tracks with the same key collapse`() {
        val tracks = listOf(
            track("a", "k1", "I"), track("b", "k1", "II"),
            track("c", null),
            track("d", "k1", "III"),
            track("e", "k2", "I"), track("f", "k2", "II"), track("g", "k2", "III"),
        )
        val pieces = buildPieces(tracks)
        assertEquals(listOf(2, 1, 1, 3), pieces.map { it.tracks.size })
        assertEquals(listOf(0, 2, 3, 4), pieces.map { it.startIndex })
        assertEquals("Piece k1", pieces[0].title)
        assertEquals(listOf("I", "II"), pieces[0].partLabels)
        // A one-track piece shows the track's own title, not the piece name.
        assertEquals("Title d", pieces[2].title)
        assertEquals(listOf("a", "c", "d", "e"), pieces.map { it.id })
    }

    @Test
    fun `rows show headers collapsed and parts only when expanded`() {
        val pieces = buildPieces(
            listOf(track("a", "k", "I"), track("b", "k", "II"), track("c", null))
        )
        val collapsed = buildRows(pieces, emptySet())
        assertEquals(2, collapsed.size)
        assertTrue(collapsed[0] is PlayerRow.Header)
        assertTrue(collapsed[1] is PlayerRow.Single)

        val open = buildRows(pieces, setOf("a"))
        assertEquals(4, open.size)
        assertEquals(1, (open[2] as PlayerRow.Part).queueIndex)
    }

    private fun part(id: String, key: String, title: String, performer: String) = Track(
        videoId = id,
        uri = "content://test/$id",
        title = "Track $id",
        artist = "Artist",
        durationMs = 1000,
        pieceKey = key,
        pieceTitle = title,
        piecePerformer = performer,
        partLabel = id,
    )

    @Test
    fun `pieces sort A to Z, ignoring accents and case, and keep their parts in order`() {
        val playlistOrder = listOf(
            part("m1", "mozart", "Mozart: Symphony No. 40", "Gardiner"),
            part("m2", "mozart", "Mozart: Symphony No. 40", "Gardiner"),
            part("d1", "dvorak", "Dvořák: Symphony No. 9", "Abbado"),
            part("d2", "dvorak", "Dvořák: Symphony No. 9", "Abbado"),
            part("b1", "beethoven", "beethoven: Symphony No. 5", "Bernstein"),
            // Same work, second recording: performer breaks the tie.
            part("g1", "gould", "Bach: Goldberg Variations", "Glenn Gould"),
            part("p1", "perahia", "Bach: Goldberg Variations", "Andras Perahia"),
        )
        val (queue, pieces) = arrangeAlphabetically(playlistOrder)
        assertEquals(
            listOf("p1", "g1", "b1", "d1", "d2", "m1", "m2"),
            queue.map { it.videoId },
        )
        assertEquals(listOf(1, 1, 1, 2, 2), pieces.map { it.tracks.size })
        // startIndex points into the sorted queue, which is what the player plays.
        pieces.forEach { assertEquals(it.tracks.first(), queue[it.startIndex]) }
    }

    @Test
    fun `numbers in titles sort by value`() {
        val titles = listOf(
            "Haydn: Symphony No. 104", "Haydn: Symphony No. 70", "Haydn: Symphony No. 9",
            "Mozart: Piano Concerto No. 27", "Mozart: Piano Concerto No. 9",
            "Dvořák: Symphony No. 9", "dvorak: Symphony No. 8",
        )
        assertEquals(
            listOf(
                "dvorak: Symphony No. 8", "Dvořák: Symphony No. 9",
                "Haydn: Symphony No. 9", "Haydn: Symphony No. 70", "Haydn: Symphony No. 104",
                "Mozart: Piano Concerto No. 9", "Mozart: Piano Concerto No. 27",
            ),
            titles.sortedWith(NaturalOrder),
        )
    }

    private val library = listOf(
        part("m1", "m", "Mozart: Symphony No. 40", "Gardiner"),
        part("b1", "b", "Beethoven: Symphony No. 5", "Bernstein"),
        part("b2", "b", "Beethoven: Symphony No. 5", "Bernstein"),
    )

    @Test
    fun `an exported layout loads back unchanged`() {
        val (queue, pieces) = arrangeAlphabetically(library)
        val places = LibraryLayout.decode(
            LibraryLayout.encode(pieces), queue.map { it.videoId }.toSet()
        )
        assertEquals(listOf("b1", "b2", "m1"), places.keys.toList())
        assertEquals(places["b1"]!!.pieceKey, places["b2"]!!.pieceKey)
        assertEquals("Beethoven: Symphony No. 5", places["b1"]!!.pieceTitle)
        assertEquals("b2", places["b2"]!!.part)
    }

    @Test
    fun `a layout keeps its order and new pieces are placed by letter`() {
        val placed = listOf("m1", "b2", "b1")
        val tracks = library.map { it.copy(position = placed.indexOf(it.videoId)) } +
                part("a1", "a", "Bach: Partita", "Hahn") + part("z1", "z", "Zelenka: Trio", "X")
        assertEquals(
            listOf("a1", "m1", "b2", "b1", "z1"),
            arrangeAlphabetically(tracks).first.map { it.videoId },
        )
    }

    @Test
    fun `a layout skips unknown tracks and refuses a repeated one`() {
        fun file(vararg ids: String) =
            ids.joinToString(",", """[{"title":"T","tracks":[""", "]}]") { """{"id":"$it"}""" }
        assertEquals(setOf("a"), LibraryLayout.decode(file("a", "gone"), setOf("a")).keys)
        assertTrue(runCatching { LibraryLayout.decode(file("a", "a"), setOf("a")) }.isFailure)
        assertTrue(runCatching { LibraryLayout.decode(file("gone"), setOf("a")) }.isFailure)
        assertTrue(runCatching { LibraryLayout.decode("not json", setOf("a")) }.isFailure)
    }

    private fun answer(vararg pieces: Int) = pieces.mapIndexed { i, p ->
        GeminiGrouper.Assignment(pieceIndex = p, pieceTitle = "New $p", performer = "P$p", part = "part $i")
    }

    @Test
    fun `new tracks are looked at with the piece on either side only`() {
        val order = listOf(
            track("a1", "a"), track("b1", "b"), track("b2", "b"), track("n", null),
            track("c1", "c"), track("c2", "c"), track("d1", "d"), track("e1", "e"), track("m", null),
        )
        assertEquals(
            listOf(listOf("b1", "b2", "n", "c1", "c2"), listOf("e1", "m")),
            NewTrackGrouping.windows(order).map { w -> w.map { it.videoId } },
        )
        assertTrue(NewTrackGrouping.windows(order.filter { it.pieceKey != null }).isEmpty())
    }

    @Test
    fun `a late movement joins its piece under the name it has`() {
        val window = listOf(track("b1", "b", "I"), track("n", null), track("b3", "b", "III"), track("x", null))
        val changed = NewTrackGrouping.apply(window, answer(0, 0, 0, 1)).associateBy { it.videoId }
        assertEquals(setOf("n", "x"), changed.keys)
        assertEquals("b", changed["n"]!!.pieceKey)
        assertEquals("Piece b", changed["n"]!!.pieceTitle)
        assertEquals("part 1", changed["n"]!!.partLabel)
        assertEquals("New 1", changed["x"]!!.pieceTitle)
        val (queue, pieces) = arrangeAlphabetically(window.map { changed[it.videoId] ?: it })
        assertEquals(listOf(1, 3), pieces.map { it.tracks.size }.sorted())
        assertEquals(listOf("b1", "n", "b3"), queue.map { it.videoId }.filter { it != "x" })
    }

    @Test
    fun `an answer that disagrees with grouped pieces cannot change them`() {
        // It splits piece b and merges b's end with c.
        val window = listOf(track("b1", "b", "I"), track("b2", "b", "II"), track("n", null), track("c1", "c", "I"))
        val changed = NewTrackGrouping.apply(window, answer(0, 1, 1, 1))
        assertEquals(listOf("n"), changed.map { it.videoId })
        val after = arrangeAlphabetically(window.map { t -> changed.find { it.videoId == t.videoId } ?: t }).second
        assertEquals(1, after.count { p -> p.tracks.map { it.videoId }.containsAll(listOf("b1", "b2")) })
        assertEquals(1, after.count { p -> p.tracks.any { it.videoId == "c1" } })
    }

    @Test
    fun `a stray track dropped into a piece does not break it up`() {
        val order = listOf(track("b1", "b", "I"), track("s", "s"), track("b2", "b", "II"))
        assertEquals(listOf(2, 1), arrangeAlphabetically(order).second.map { it.tracks.size })
    }

    @Test
    fun `a late movement finds its place in a layout loaded by hand`() {
        val order = listOf(
            track("b1", "b", "I").copy(position = 1), track("n", "b", "II"),
            track("b3", "b", "III").copy(position = 2), track("z", "z").copy(position = 0),
        )
        assertEquals(listOf("z", "b1", "n", "b3"), arrangeAlphabetically(order).first.map { it.videoId })
    }

    @Test
    fun `scrambling the playlist changes nothing once a piece is settled`() {
        val order = listOf(
            part("aria", "g", "Bach: Goldberg Variations", "Gould"),
            part("var1", "g", "Bach: Goldberg Variations", "Gould"),
            part("capo", "g", "Bach: Goldberg Variations", "Gould"),
            part("m1", "m", "Mozart: Symphony No. 40", "Gardiner"),
            part("b1", "b", "Beethoven: Symphony No. 5", "Bernstein"),
            part("b2", "b", "Beethoven: Symphony No. 5", "Bernstein"),
        )
        val before = arrangeAlphabetically(order)
        val settled = NewTrackGrouping.settle(order)
        repeat(20) { seed ->
            val after = arrangeAlphabetically(settled.shuffled(kotlin.random.Random(seed)))
            assertEquals(before.first.map { it.videoId }, after.first.map { it.videoId })
            assertEquals(before.second.map { it.partLabels }, after.second.map { it.partLabels })
        }
    }
}
