package com.junkfood.seal.player

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * The player's grouping and order as a JSON file that can be edited by hand: a list of
 * pieces in the order they are listed, each with its tracks in order.
 *
 * ```
 * [{"title": "Beethoven: ...", "performer": "...", "tracks": [{"id": "<video id>", "part": "I. ..."}]}]
 * ```
 */
internal object LibraryLayout {

    @Serializable
    private data class PieceEntry(
        val title: String,
        val performer: String = "",
        val tracks: List<TrackEntry>,
    )

    /** [name] is only there to make an exported file readable; it is ignored on the way in. */
    @Serializable
    private data class TrackEntry(val id: String, val part: String = "", val name: String = "")

    data class Place(
        val position: Int,
        val pieceKey: String,
        val pieceTitle: String,
        val performer: String,
        val part: String,
    )

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun encode(pieces: List<Piece>): String = json.encodeToString(
        pieces.map { piece ->
            PieceEntry(
                title = piece.tracks.first().pieceTitle ?: piece.title,
                performer = piece.performer,
                tracks = piece.tracks.map { TrackEntry(it.videoId, it.partLabel.orEmpty(), it.title) },
            )
        }
    )

    /**
     * Reads a file into one [Place] per track. Tracks not in [known] are skipped, so a file
     * still loads after something it lists was removed.
     */
    fun decode(text: String, known: Set<String>): Map<String, Place> {
        val pieces = json.decodeFromString<List<PieceEntry>>(text)
        val places = LinkedHashMap<String, Place>()
        pieces.forEach { piece ->
            require(piece.title.isNotBlank()) { "a piece has no title" }
            val key = UUID.randomUUID().toString()
            piece.tracks.filter { it.id in known }.forEach { track ->
                val place = Place(places.size, key, piece.title, piece.performer, track.part)
                require(places.put(track.id, place) == null) { "${track.id} is listed twice" }
            }
        }
        require(places.isNotEmpty()) { "no track in the file is in the library" }
        return places
    }
}
