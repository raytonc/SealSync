package com.junkfood.seal.player

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.junkfood.seal.App
import com.junkfood.seal.database.objects.TrackMetadata
import com.junkfood.seal.database.objects.TrackTag
import com.junkfood.seal.util.AUDIO_DIRECTORY_URI
import com.junkfood.seal.util.AUDIO_EXTENSIONS
import com.junkfood.seal.util.AudioFileData
import com.junkfood.seal.util.DatabaseUtil
import com.junkfood.seal.util.GEMINI_API_KEY
import com.junkfood.seal.util.PLAYLIST_ORDER
import com.junkfood.seal.util.PLAYER_WIDGET_EXPANDED
import com.junkfood.seal.util.PreferenceUtil.getString
import com.junkfood.seal.util.PreferenceUtil.getStringSet
import com.junkfood.seal.util.PreferenceUtil.updateStringSet
import com.junkfood.seal.util.RETAG_TEMP_PREFIX
import com.junkfood.seal.util.scanAudioFilesWithDocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The downloaded library, grouped into pieces and listed A to Z.
 *
 * One instance per process, shared by the player screen, [PlaybackService] and the
 * widget, so all three show the same list and the same expanded pieces.
 *
 * Tracks are first read in the sync's order: playlists in the order they were added, each
 * in its own order, as the last sync listed them ([PLAYLIST_ORDER]), or failing that from
 * the [TrackTag] rows a sync writes. Files with neither (a fresh install that has not
 * synced yet) are ordered by their album and track-number tags, which earlier syncs wrote
 * into the files themselves, and then by title. Grouping
 * works on that order, because it keeps a piece's parts together. The list and the play
 * queue then put whole pieces A to Z; see [arrangeAlphabetically].
 */
object PlayerLibrary {

    private const val TAG = "PlayerLibrary"

    /** Same pattern the sync uses to find the id in a file name. */
    private val VIDEO_ID_PATTERN = Regex("\\[([a-zA-Z0-9_-]{6,50})]\\.[^.]+$")

    private val mutableState = MutableStateFlow(LibraryState())
    val state: StateFlow<LibraryState> = mutableState.asStateFlow()

    /**
     * At most one piece is open at a time. Held as a set because the list builders take
     * one; trimmed on load because earlier builds allowed several.
     */
    private val mutableExpanded =
        MutableStateFlow(PLAYER_WIDGET_EXPANDED.getStringSet().take(1).toSet())
    val expanded: StateFlow<Set<String>> = mutableExpanded.asStateFlow()

    private val loadMutex = Mutex()
    @Volatile
    private var groupingJob: Job? = null

    /** Called whenever [state] changes, so the widget can redraw its list. */
    @Volatile
    var onChanged: (() -> Unit)? = null

    fun isExpanded(pieceId: String) = pieceId in mutableExpanded.value

    fun setExpanded(pieceId: String, expanded: Boolean) {
        // Opening a piece closes whichever one was open before.
        mutableExpanded.update { if (expanded) setOf(pieceId) else it - pieceId }
        PLAYER_WIDGET_EXPANDED.updateStringSet(mutableExpanded.value)
        onChanged?.invoke()
    }

    /** Loads the library if nothing has loaded it yet in this process. */
    suspend fun ensureLoaded() {
        if (mutableState.value.loaded) return
        loadMutex.withLock { if (!mutableState.value.loaded) reloadLocked() }
    }

    /** Fire-and-forget [reload], for callers outside a coroutine such as the end of a sync. */
    fun reloadAsync() {
        App.applicationScope.launch(Dispatchers.IO) { runCatching { reload() } }
    }

    /**
     * Rescans the audio folder and rebuilds the list. Starts grouping in the background
     * when some tracks have not been grouped yet and a Gemini key is set.
     */
    suspend fun reload() = loadMutex.withLock { reloadLocked() }

    private suspend fun reloadLocked() {
        withContext(Dispatchers.IO) {
            mutableState.update { it.copy(loading = true, error = null) }
            val tracks = runCatching { loadTracks(App.context) }.getOrElse {
                Log.e(TAG, "reload: failed", it)
                mutableState.update { s ->
                    s.copy(loading = false, loaded = true, error = it.message ?: "Could not read the audio folder")
                }
                onChanged?.invoke()
                return@withContext
            }
            publish(tracks)
            if (tracks.any { it.pieceKey == null }) startGrouping()
        }
    }

    /** The library as shown, as a [LibraryLayout] file. */
    suspend fun exportLayout(): String {
        ensureLoaded()
        return LibraryLayout.encode(mutableState.value.pieces)
    }

    /**
     * Replaces the grouping and order with those in a [LibraryLayout] file, without Gemini.
     *
     * Tracks the file does not mention keep their grouping and are listed A to Z among the
     * rest. Throws [IllegalArgumentException], changing nothing, when the file is not usable.
     */
    suspend fun importLayout(text: String) {
        ensureLoaded()
        loadMutex.withLock {
            val known = mutableState.value.tracks.mapTo(mutableSetOf()) { it.videoId }
            val places = LibraryLayout.decode(text, known)
            // A request already running would overwrite the layout when it finishes. Not
            // joined: the network call only notices once Gemini answers.
            groupingJob?.cancel()
            val rows = DatabaseUtil.getAllTrackMetadata().map { row ->
                val place = places[row.videoId]
                    ?: return@map row.copy(position = null)
                row.copy(
                    pieceKey = place.pieceKey,
                    pieceTitle = place.pieceTitle,
                    piecePerformer = place.performer,
                    partLabel = place.part,
                    position = place.position,
                )
            }
            DatabaseUtil.upsertTrackMetadata(rows)
            mutableState.update { it.copy(grouping = GroupingStatus.Idle) }
            Log.d(TAG, "importLayout: placed ${places.size} of ${known.size} tracks")
            reloadLocked()
        }
    }

    /** [tracks] is in playlist order; the published queue and pieces are A to Z. */
    private fun publish(tracks: List<Track>) {
        val (queue, pieces) = arrangeAlphabetically(tracks)
        mutableState.update {
            it.copy(
                loaded = true,
                loading = false,
                tracks = queue,
                playlistOrder = tracks,
                pieces = pieces,
                error = null,
            )
        }
        onChanged?.invoke()
    }

    // --- Loading ---

    private suspend fun loadTracks(context: Context): List<Track> {
        val files = scanFiles(context)
        val cached = DatabaseUtil.getAllTrackMetadata().associateBy { it.videoId }

        // Tags are read once per file and cached: opening hundreds of files on every load
        // would make the player take seconds to appear.
        val fileById = files.associateBy { videoIdOf(it) }
        val missing = fileById.filterKeys { it !in cached }
        val fresh = readMetadata(context, missing)
        if (fresh.isNotEmpty()) DatabaseUtil.upsertTrackMetadata(fresh)

        // Rows for files that are gone would otherwise pile up after every sync deletes.
        val stale = cached.keys - fileById.keys
        if (stale.isNotEmpty()) DatabaseUtil.deleteTrackMetadata(stale.toList())

        val metadata = cached + fresh.associateBy { it.videoId }
        val order = playOrder()
        val listed = PLAYLIST_ORDER.getString().lineSequence()
            .withIndex().associate { (i, id) -> id to i }

        return fileById.mapNotNull { (videoId, file) ->
            val meta = metadata[videoId] ?: return@mapNotNull null
            Track(
                videoId = videoId,
                uri = file.uri.toString(),
                title = meta.title,
                artist = meta.artist,
                durationMs = meta.durationMs,
                album = meta.album,
                trackNumber = meta.trackNumber,
                pieceKey = meta.pieceKey,
                pieceTitle = meta.pieceTitle,
                piecePerformer = meta.piecePerformer,
                partLabel = meta.partLabel,
                position = meta.position,
            )
        }.sortedWith(
            // The last sync's listing first, then recorded positions, then the file's own
            // album and track tags, which a sync from another install of the app (or an
            // older version) wrote.
            compareBy<Track> { listed[it.videoId] ?: Int.MAX_VALUE }
                .thenBy { order[it.videoId]?.first ?: Int.MAX_VALUE }
                .thenBy { order[it.videoId]?.second ?: 0 }
                .thenBy { it.album.orEmpty().lowercase() }
                .thenBy { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE }
                .thenBy { it.title.lowercase() }
        )
    }

    /** videoId -> (playlist position, track number), from what the last sync tagged. */
    private suspend fun playOrder(): Map<String, Pair<Int, Int>> {
        val playlists = DatabaseUtil.getPlaylists()
        val playlistRank = buildMap {
            playlists.forEachIndexed { i, p ->
                p.playlistId?.let { put(it, i) }
                put(p.url, i)
            }
        }
        return DatabaseUtil.getAllTrackTags().associate { tag ->
            // The merged-library owner is not a playlist; its numbering already runs
            // through every playlist in order.
            tag.videoId to Pair(playlistRank[tag.playlistId] ?: -1, tag.trackNumber)
        }
    }

    private fun scanFiles(context: Context): List<AudioFileData> {
        val treeUri = AUDIO_DIRECTORY_URI.getString()
        if (treeUri.isNotEmpty()) {
            return scanAudioFilesWithDocumentFile(context, Uri.parse(treeUri))
        }
        val dir = File(App.audioDownloadDir)
        return dir.walkTopDown()
            .filter {
                it.isFile && it.extension.lowercase() in AUDIO_EXTENSIONS &&
                        !it.name.startsWith(".trashed-") && !it.name.startsWith(RETAG_TEMP_PREFIX)
            }
            .map { AudioFileData(Uri.fromFile(it), it.name, it.length(), it.lastModified()) }
            .toList()
    }

    /** The id embedded in the file name, or the name itself for a file without one. */
    private fun videoIdOf(file: AudioFileData): String =
        VIDEO_ID_PATTERN.find(file.name)?.groupValues?.get(1) ?: file.name

    private suspend fun readMetadata(
        context: Context,
        files: Map<String, AudioFileData>,
    ): List<TrackMetadata> = coroutineScope {
        if (files.isEmpty()) return@coroutineScope emptyList()
        Log.d(TAG, "readMetadata: reading tags from ${files.size} files")
        val permits = Semaphore(4)
        files.map { (videoId, file) ->
            async { permits.withPermit { readOne(context, videoId, file) } }
        }.awaitAll()
    }

    private fun readOne(context: Context, videoId: String, file: AudioFileData): TrackMetadata {
        val fallbackTitle = file.name.substringBeforeLast('.')
            .replace(Regex("\\s*\\[[a-zA-Z0-9_-]{6,50}]$"), "")
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, file.uri)
            TrackMetadata(
                videoId = videoId,
                title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() } ?: fallbackTitle,
                artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    .orEmpty(),
                durationMs = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L,
                album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                // "433" or "433/464".
                trackNumber = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                    ?.substringBefore('/')?.trim()?.toIntOrNull() ?: 0,
            )
        } catch (e: Exception) {
            Log.w(TAG, "readOne: could not read tags of ${file.name}", e)
            TrackMetadata(videoId = videoId, title = fallbackTitle, artist = "", durationMs = 0L)
        } finally {
            runCatching { retriever.release() }
        }
    }

    // --- Grouping ---

    /**
     * Groups the tracks that have no piece yet with Gemini, in the background. Pieces
     * already grouped stay as they are; see [NewTrackGrouping].
     */
    private fun startGrouping() {
        if (groupingJob?.isActive == true) return
        val apiKey = GEMINI_API_KEY.getString()
        if (apiKey.isBlank()) {
            mutableState.update { it.copy(grouping = GroupingStatus.NoApiKey) }
            onChanged?.invoke()
            return
        }
        groupingJob = App.applicationScope.launch(Dispatchers.IO) {
            val order = mutableState.value.playlistOrder
            val new = order.count { it.pieceKey == null }
            if (new == 0) return@launch
            val windows = NewTrackGrouping.windows(order)
            Log.d(TAG, "grouping $new new tracks, looking at ${windows.sumOf { it.size }}")
            mutableState.update { it.copy(grouping = GroupingStatus.Running(new)) }
            onChanged?.invoke()
            runCatching {
                val assignments = assign(windows.flatten(), apiKey).iterator()
                windows.flatMap { window ->
                    NewTrackGrouping.apply(window, window.map { assignments.next() })
                }
            }.onSuccess { changed ->
                val new = changed.associateBy { it.videoId }
                val settled = NewTrackGrouping.settle(
                    mutableState.value.playlistOrder.map { new[it.videoId] ?: it }
                )
                val byId = settled.associateBy { it.videoId }
                DatabaseUtil.upsertTrackMetadata(
                    DatabaseUtil.getAllTrackMetadata().mapNotNull { row ->
                        byId[row.videoId]?.let {
                            row.copy(
                                pieceKey = it.pieceKey,
                                pieceTitle = it.pieceTitle,
                                piecePerformer = it.piecePerformer,
                                partLabel = it.partLabel,
                                position = it.position,
                            )
                        }
                    }
                )
                mutableState.update { it.copy(grouping = GroupingStatus.Idle) }
                publish(settled)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                Log.e(TAG, "grouping failed", e)
                mutableState.update {
                    it.copy(grouping = GroupingStatus.Failed(e.message ?: "Grouping failed"))
                }
                onChanged?.invoke()
            }
        }
    }

    /** Asks Gemini about [tracks], in as many requests as it takes. One answer per track. */
    private suspend fun assign(
        tracks: List<Track>,
        apiKey: String,
    ): List<GeminiGrouper.Assignment> {
        val result = mutableListOf<GeminiGrouper.Assignment>()
        tracks.chunked(GeminiGrouper.CHUNK_SIZE).forEach { chunk ->
            val answer = GeminiGrouper.group(
                chunk.map { GeminiGrouper.Input(it.title, it.artist) }, apiKey
            )
            // Each request numbers its pieces from zero. A piece cut in two by the boundary
            // comes back as two, which the same title and performer put back together.
            val last = result.lastOrNull()
            val first = answer.first()
            val offset = (result.maxOfOrNull { it.pieceIndex } ?: -1) + 1
            val continues = last != null && last.pieceTitle == first.pieceTitle &&
                    last.performer == first.performer
            result += answer.map {
                val index = if (continues && it.pieceIndex == first.pieceIndex) last!!.pieceIndex
                else it.pieceIndex + offset
                it.copy(pieceIndex = index)
            }
        }
        return result
    }
}
