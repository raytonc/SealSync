package com.junkfood.seal

import android.net.Uri
import android.util.Log
import androidx.annotation.CheckResult
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.documentfile.provider.DocumentFile
import com.junkfood.seal.App.Companion.applicationScope
import com.junkfood.seal.App.Companion.context
import com.junkfood.seal.App.Companion.startService
import com.junkfood.seal.App.Companion.stopService
import com.junkfood.seal.database.objects.PlaylistEntry
import com.junkfood.seal.database.objects.TrackTag
import com.junkfood.seal.player.PlayerLibrary
import com.junkfood.seal.util.AUDIO_DIRECTORY_URI
import com.junkfood.seal.util.AUDIO_EXTENSIONS
import com.junkfood.seal.util.AudioFileData
import com.junkfood.seal.util.DatabaseUtil
import com.junkfood.seal.util.DownloadUtil
import com.junkfood.seal.util.FileUtil
import com.junkfood.seal.util.NotificationUtil
import com.junkfood.seal.util.TagUtil
import com.junkfood.seal.util.PlaylistResult
import com.junkfood.seal.util.RETAG_TEMP_PREFIX
import com.junkfood.seal.util.APPROVED_DELETIONS
import com.junkfood.seal.util.PLAYLIST_ORDER
import com.junkfood.seal.util.PreferenceUtil.updateString
import com.junkfood.seal.util.PreferenceUtil.getString
import com.junkfood.seal.util.PreferenceUtil.getInt
import com.junkfood.seal.util.PreferenceUtil.updateInt
import com.junkfood.seal.util.TAG_FORMAT_VERSION_KEY
import com.junkfood.seal.util.MERGED_LIBRARY
import com.junkfood.seal.util.PreferenceUtil.getBoolean
import com.junkfood.seal.util.ToastUtil
import com.junkfood.seal.util.VideoInfo
import com.junkfood.seal.util.YOUTUBE_API_KEY
import com.junkfood.seal.util.YouTubeApiService
import com.junkfood.seal.util.clearCachedDataForAudio
import com.junkfood.seal.util.scanAudioFilesWithDocumentFile
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Singleton state holder that runs playlist syncs. Owned by the UI and by
 * [DownloadService], which keeps the process alive while a sync is in flight.
 */
object Downloader {

    private const val TAG = "Downloader"

    /**
     * How many videos download at once.
     *
     * A sync used to run strictly one at a time, which left the device idle for most of
     * the run: each item spends its first seconds in extractor round trips and its last
     * in an ffmpeg transcode, and neither saturates a phone's network or its cores alone.
     * Overlapping them hides one item's latency behind another's transfer.
     *
     * Kept deliberately small rather than unbounded. Every concurrent item is a separate
     * Python process that imports yt-dlp (tens of MB resident) and then forks ffmpeg, so
     * the ceiling here is memory and the background-process limits Android enforces on a
     * foreground service, not bandwidth -- and yt-dlp already fans out
     * [DownloadUtil.CONCURRENT_FRAGMENTS] connections per item on top of this. Three is
     * enough to keep the pipe busy through the serial phases without risking the
     * low-memory killer mid-sync.
     */
    private const val MAX_CONCURRENT_DOWNLOADS = 3

    /**
     * How many times one item is attempted before the run gives up on it.
     *
     * A download is a single yt-dlp process against a network that a phone is unusually
     * good at losing: a cell handover, a wifi roam, or a throttled extractor response all
     * surface as one item throwing while the rest of the run is fine. That item used to be
     * lost for the whole sync -- the only recovery was running the entire thing again,
     * re-listing every playlist and re-scanning the folder, to retry the one track.
     *
     * Three attempts total, not more: a genuinely unavailable video (deleted, private,
     * region-blocked) fails identically every time, and retrying it is pure cost. The
     * classifier in [isTransient] is what keeps those out of the retry path in the first
     * place.
     */
    private const val MAX_ATTEMPTS = 3

    /**
     * Base backoff between attempts, doubled each time (2s, then 4s).
     *
     * Short on purpose. This is a foreground service the user is often watching, and the
     * failures worth retrying are the ones that clear in seconds -- yt-dlp already does
     * its own [DownloadUtil.LISTING_RETRIES]-style retrying inside a single attempt for
     * anything shorter than that.
     */
    private const val RETRY_BACKOFF_MS = 2_000L

    /**
     * Failure messages that mean "try again", as substrings of the reason yt-dlp reports.
     *
     * Matched against the message rather than an exception type because everything below
     * arrives as the same wrapper throwable out of the yt-dlp process -- the distinction
     * only exists in its stderr. Kept lowercase; the match lowercases the message first.
     *
     * Deliberately a list of *retryable* patterns rather than a list of fatal ones. An
     * unrecognised failure is treated as permanent, so a new kind of hard error costs one
     * attempt, not three.
     *
     * Kept narrow for the same reason. Two earlier entries had to go: a bare `fragment`
     * matched "fragment not found" and "giving up after N fragment retries" -- the latter
     * being yt-dlp reporting that it has *already* exhausted its own retries -- and
     * `unable to download` is the prefix of "unable to download video data" for a private
     * or deleted video. Both turned a permanently dead item into three process launches
     * and six seconds of backoff on every sync, forever.
     */
    private val TRANSIENT_FAILURE_PATTERNS = listOf(
        "timed out",
        "timeout",
        "connection reset",
        "connection refused",
        "connection aborted",
        "connection error",
        "temporary failure",
        "temporarily unavailable",
        "network is unreachable",
        "read operation",
        "incomplete read",
        "content too short",
        "remote end closed",
        "http error 429",
        "http error 500",
        "http error 502",
        "http error 503",
        "http error 504",
        "unable to connect",
        "urlopen error",
        "handshake",
        "broken pipe",
    )

    /**
     * Matches the `[videoId]` yt-dlp appends via the output template, which always sits
     * immediately before the extension. Anchored to the end rather than matching the
     * first bracket group: titles routinely carry their own tags (`[Official Video]`,
     * `[Remix_2024]`), and picking one of those up yields an id no playlist can claim,
     * so the file would be deleted and re-downloaded on every sync.
     */
    private val VIDEO_ID_PATTERN = Regex("\\[([a-zA-Z0-9_-]{6,50})]\\.[^.]+$")

    /**
     * Everything [normalizeName] strips out.
     *
     * Compiled once. It used to be built inline in that function, which a sync calls for
     * every remote video *and* every local file -- so a library of a few thousand tracks
     * paid for a few thousand `Pattern.compile` calls per run to apply the same pattern
     * each time.
     */
    private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")

    /** Makes each download launch's process id unique. See [downloadVideo]. */
    private val downloadCounter = java.util.concurrent.atomic.AtomicLong()

    /**
     * Which step of the sync is running, for the card on the home screen.
     *
     * A sync is not only downloads. It lists every playlist, scans the folder, deletes what
     * no longer belongs, and only then downloads -- and the first three take real time on a
     * large library. The card used to have no way to say so: with nothing queued yet its
     * item count was zero, so every one of those steps rendered as the same "Preparing"
     * placeholder, and a run that spent a minute deleting files looked stalled.
     */
    enum class Phase {
        /** Listing every playlist's videos. One line, however many playlists there are. */
        Fetching,

        /** Reading the destination folder to see what is already there. */
        Scanning,

        /** Removing local files that no longer belong to any playlist. */
        Deleting,

        /** Rewriting album and track tags on files whose playlist position has changed. */
        Tagging,

        /** Downloading what is missing. The only phase with a per-item queue behind it. */
        Downloading,
    }

    sealed class State {
        /**
         * [currentItem] counts items that have *finished* (successfully or not) plus those
         * in flight, so the "n of m" it drives still advances monotonically now that
         * several items download at once. [itemCount] is the total the run set out to do.
         *
         * [phase] is which step is running and [deleted] how many files have been removed
         * so far, both so the card can describe the run before any download starts.
         */
        data class DownloadingPlaylist(
            val currentItem: Int = 0,
            val itemCount: Int = 0,
            val phase: Phase = Phase.Fetching,
            val deleted: Int = 0,
        ) : State()

        data object Idle : State()

        /**
         * A cancelled run whose last downloads are still landing.
         *
         * [cancelSync] deliberately does not kill the in-flight yt-dlp processes, so the
         * run keeps writing files and reporting into the queue for a few seconds after
         * the user taps cancel. Going straight to [Idle] there published "nothing is
         * running" while that was still false, and since [claimDownloader] only requires
         * Idle, a second run could take the downloader mid-drain: it cleared the queue
         * rows the draining run was still reporting into, and when that run's last
         * download finally landed, its `finally` block tore down the *new* run's
         * notification, dropped its queued rows and forced the state to Idle -- unbinding
         * the foreground service underneath a live sync.
         *
         * Draining is not [DownloadingPlaylist], so every `!is DownloadingPlaylist` check
         * that already means "stop, this run was cancelled" keeps working unchanged. It
         * is not [Idle] either, so the claim stays held until the draining run's own
         * `finally` releases it.
         */
        data object Draining : State()

        data object Updating : State()
    }

    /**
     * The most recent item failure, for the banner on the home screen.
     *
     * Only downloads report here now. A failed *listing* aborts the whole run instead of
     * failing one item, and says so through the summary card, so the second variant this
     * used to carry was unreachable.
     */
    sealed class ErrorState(
        open val url: String = "",
        open val report: String = "",
    ) {
        data class DownloadError(override val url: String, override val report: String) :
            ErrorState(url = url, report = report)

        data object None : ErrorState()

        val title: String
            @Composable get() = when (this) {
                is DownloadError -> stringResource(id = R.string.download_error_msg)
                None -> ""
            }
    }

    /**
     * Outcome of the last completed sync, for the summary card on the home screen. Null
     * until a run finishes, and cleared once the card is dismissed.
     */
    data class SyncResult(
        val downloaded: Int,
        val deleted: Int,
        val cancelled: Boolean = false,
        /** Downloads that were attempted and threw. */
        val failed: Int = 0,
        /**
         * Set when the run stopped before it could compare anything -- a playlist that
         * would not list, an unreadable folder. Nothing was downloaded and nothing was
         * deleted, but that is emphatically not the same as being up to date, and the
         * card said exactly the wrong thing when it could not tell the two apart.
         */
        val error: String? = null,
        /**
         * Video ids whose files the run would have deleted, when there were too many to
         * delete without asking. The run stopped there and changed nothing.
         */
        val heldDeletions: Set<String> = emptySet(),
    ) {
        /** The card has to stay until the user answers it. */
        val needsAttention: Boolean get() = error != null || heldDeletions.isNotEmpty()
    }

    private val mutableDownloaderState: MutableStateFlow<State> = MutableStateFlow(State.Idle)

    /**
     * Why the last listing or folder scan gave up, set by the step that failed and read by
     * the sync body to phrase its abort message.
     *
     * Out-params rather than richer return types because both helpers already use null as
     * "no result", and only one sync runs at a time -- [claimDownloader] is what
     * guarantees that, so there is no second run to interleave writes with.
     */
    private var failedPlaylists = 0
    private var scanFailure: String? = null

    /**
     * Every track in the current run, keyed by video id, in the order the run enumerated
     * them.
     *
     * Seeded whole and up front rather than grown as items start: several download at
     * once, so "what is happening" is a set, and the queue screen wants the items still
     * waiting as much as the ones in flight. Entries move through their statuses in place
     * and are never removed mid-run, so a finished or failed track stays on screen as the
     * record of what the run did -- the next sync is what clears it.
     *
     * Updates arrive from every download's progress callback on its own thread; a
     * [MutableStateFlow] of an immutable map updated through [MutableStateFlow.update]
     * keeps those read-modify-writes atomic without a lock around the callback.
     */
    private val mutableQueue = MutableStateFlow<Map<String, TrackDownload>>(emptyMap())
    private val mutableErrorState: MutableStateFlow<ErrorState> = MutableStateFlow(ErrorState.None)
    private val mutableSyncResult: MutableStateFlow<SyncResult?> = MutableStateFlow(null)

    val downloaderState = mutableDownloaderState.asStateFlow()
    val errorState = mutableErrorState.asStateFlow()
    val syncResult = mutableSyncResult.asStateFlow()

    /** The run's tracks in enumeration order, for the queue screen. */
    val queue: StateFlow<List<TrackDownload>> = mutableQueue
        .map { it.values.toList() }
        .stateIn(applicationScope, SharingStarted.Eagerly, emptyList())

    /** Tallies over [queue], for the queue header and the home card. */
    val queueSummary: StateFlow<QueueSummary> = mutableQueue
        .map { it.values.toSummary() }
        .stateIn(applicationScope, SharingStarted.Eagerly, QueueSummary())

    /**
     * Titles of the items downloading right now, for the home screen's sync card.
     *
     * Derived here rather than on the card, which used to collect the whole [queue] just to
     * pick these few out of it. That made the home screen recompose against a list of every
     * track in the run on every progress tick of every download -- hundreds of entries, a
     * few times a second, to render at most [MAX_CONCURRENT_DOWNLOADS] lines. [distinctUntilChanged]
     * then holds the emission back entirely while only the progress numbers move, which is
     * most of the time: the set of active titles only changes when an item starts or finishes.
     */
    val activeTitles: StateFlow<List<String>> = mutableQueue
        .map { tracks ->
            tracks.values.mapNotNull { track ->
                // Retrying counts as active, the same way the queue screen groups it.
                // A brief network drop puts every in-flight item into a backoff at once,
                // and filtering on Downloading alone emptied this list for the duration --
                // so the home card showed a sync in progress with no titles under it and a
                // bar that did not move, which reads as a stalled download. That is the
                // exact impression the Retrying status was introduced to prevent.
                track.title.takeIf {
                    track.status is TrackDownload.Status.Downloading ||
                            track.status is TrackDownload.Status.Retrying
                }
            }
        }
        .distinctUntilChanged()
        .stateIn(applicationScope, SharingStarted.Eagerly, emptyList())

    /**
     * The download settings every sync-driven download runs under.
     *
     * One definition for the full sync's step 6 and the failed-item retry both. They held
     * identical literals, which is a drift waiting to happen: the moment either of these
     * becomes user-configurable, whichever call site is forgotten starts producing files
     * that differ from their neighbours with nothing on screen to explain why.
     */
    private fun syncDownloadPreferences() = DownloadUtil.DownloadPreferences(
        embedMetadata = true,
        cropArtwork = true,
    )

    private fun Collection<TrackDownload>.toSummary(): QueueSummary {
        if (isEmpty()) return QueueSummary()
        var done = 0
        var failed = 0
        var skipped = 0
        var downloading = 0
        var queued = 0
        var retrying = 0
        // Finished items count as a whole unit and running ones as their own fraction, so
        // the overall bar advances continuously instead of stepping once per track.
        var completedUnits = 0.0
        forEach { track ->
            when (val status = track.status) {
                is TrackDownload.Status.Queued -> queued++
                is TrackDownload.Status.Downloading -> {
                    downloading++
                    completedUnits += (status.progress / 100f).coerceIn(0f, 1f)
                }

                // Contributes nothing to the bar: the attempt that just failed wrote no
                // usable bytes, and the next one starts from zero.
                is TrackDownload.Status.Retrying -> retrying++

                is TrackDownload.Status.Done -> {
                    done++
                    completedUnits += 1
                }

                is TrackDownload.Status.Failed -> {
                    failed++
                    completedUnits += 1
                }

                // Settled, not pending: a cancelled run should reach the end of the bar
                // rather than sitting short of it forever.
                is TrackDownload.Status.Skipped -> {
                    skipped++
                    completedUnits += 1
                }
            }
        }
        return QueueSummary(
            total = size,
            done = done,
            failed = failed,
            skipped = skipped,
            downloading = downloading,
            queued = queued,
            retrying = retrying,
            progress = (completedUnits / size).toFloat(),
        )
    }

    /** Dismisses the sync summary card. */
    fun clearSyncResult() {
        mutableSyncResult.update { null }
    }

    /** Lets the next sync delete the tracks the last one stopped to ask about. */
    fun approveHeldDeletions() {
        val held = syncResult.value?.heldDeletions.orEmpty()
        APPROVED_DELETIONS.updateString((approvedDeletions() + held).joinToString("\n"))
    }

    private fun approvedDeletions(): Set<String> =
        APPROVED_DELETIONS.getString().lines().filterTo(mutableSetOf()) { it.isNotBlank() }

    /**
     * Stops an in-flight sync. Every queued item checks the state once it takes its
     * download slot, so flipping off [State.DownloadingPlaylist] drains the queue without
     * starting anything new, and the `finally` block reports what the run managed to
     * finish. The already-downloaded files are kept.
     *
     * The handful of items already downloading run to completion -- their yt-dlp
     * processes are not killed -- so the sync ends once the last of them lands rather
     * than instantly. This is the same behaviour as before downloads ran in parallel,
     * only now it can be up to [MAX_CONCURRENT_DOWNLOADS] items instead of one.
     */
    fun cancelSync() {
        // Draining rather than Idle: the run still owns the downloader until its finally
        // block releases it. See [State.Draining] for what handing the claim over
        // mid-drain used to cost. Read-modify-write in one update so a run finishing on
        // its own in this instant is not dragged back out of Idle.
        mutableDownloaderState.update { current ->
            if (current is State.DownloadingPlaylist) State.Draining else current
        }
    }

    init {
        // Keep the foreground service bound exactly while something is running.
        applicationScope.launch {
            downloaderState.collect { state ->
                if (state is State.Idle) stopService() else startService()
            }
        }
    }

    /**
     * Re-runs the binding decision for the run that is going right now, if any.
     *
     * The state collector above binds on the transition out of Idle, and that is normally
     * the only moment the question needs asking. [App.isWorkerForeground] introduces one
     * exception: a scheduled worker raises it just before trying to claim the downloader,
     * so a manual sync that wins the claim in that instant is told, correctly at the time,
     * that a worker is hosting the foreground -- and its startService() returns having
     * done nothing. When the worker then loses the claim and lowers the flag, that answer
     * has gone stale, and the transition that would have re-asked has already happened.
     * This is the worker saying: I am not hosting after all, look again.
     *
     * Idempotent -- startService is a no-op when the service is already bound -- so the
     * common case, where the worker won its claim, costs a flag read.
     */
    fun rebindServiceIfRunning() {
        if (downloaderState.value !is State.Idle) startService()
    }

    /**
     * Takes the downloader for a new run, atomically, or reports that something else has it.
     *
     * This used to be a plain `isDownloaderAvailable()` read followed several statements
     * later by an unconditional write of the running state. Between those two points a
     * second caller could pass the same check -- the retry button and a scheduled sync
     * waking at the same moment is the realistic case -- and both would proceed. The
     * second one's `mutableQueue.update { emptyMap() }` then wiped the rows the first
     * run's coroutines were reporting into, so every [updateTrack] silently became a no-op
     * (it returns the map unchanged for a missing key): one run downloaded files while
     * showing nothing, and both raced to call [finishProcessing].
     *
     * [MutableStateFlow.compareAndSet] closes that: the transition out of [State.Idle] is
     * the claim, so exactly one caller can win it however the two interleave.
     */
    private fun claimDownloader(state: State, silent: Boolean = false): Boolean {
        if (!mutableDownloaderState.compareAndSet(State.Idle, state)) {
            if (!silent) ToastUtil.showToast(context.getString(R.string.task_running))
            return false
        }
        return true
    }

    private fun updateState(state: State) = mutableDownloaderState.update { state }

    /**
     * Takes the downloader for a yt-dlp update, or reports that something else has it.
     *
     * The update path needs the same claim a sync does, and for the same reason. It used
     * to read the state and then write [State.Updating] unconditionally a few statements
     * later, from a Compose `LaunchedEffect` whose snapshot of the state could be a frame
     * stale to begin with. A scheduled sync claiming in that window was simply overwritten:
     * its [State.DownloadingPlaylist] vanished, so every in-flight `downloadWithRetries`
     * saw a state that was no longer DownloadingPlaylist and settled its item as Skipped,
     * progress updates became no-ops, and the worker's wait for Idle never matched
     * `Updating` -- it hung until its ceiling while the run wrote files underneath it.
     *
     * Silent, unlike a sync's claim: nobody asked for this. It is a background freshness
     * check, and losing the claim means the downloader is busy doing something the user
     * does care about, which is not an occasion for a toast.
     */
    fun claimForUpdate(): Boolean = claimDownloader(State.Updating, silent = true)

    /**
     * Gives the downloader back after [claimForUpdate].
     *
     * Conditional on still holding it. A bare write to Idle here would do to a sync
     * exactly what the old update path did -- forcing Idle underneath a run that claimed
     * the downloader legitimately, tearing down its foreground service mid-download --
     * only from the release side instead of the acquire side.
     */
    fun releaseUpdate() {
        if (!mutableDownloaderState.compareAndSet(State.Updating, State.Idle)) {
            Log.w(TAG, "releaseUpdate: state moved on from Updating, leaving it alone")
        }
    }

    /**
     * Moves the run to its next step, if it is still running, and says so on the ongoing
     * notification as well -- it is the only view of the sync once the app is backgrounded.
     */
    private fun updatePhase(phase: Phase) {
        var moved = false
        mutableDownloaderState.update {
            if (it is State.DownloadingPlaylist) {
                moved = true
                it.copy(phase = phase)
            } else it
        }
        if (moved) NotificationUtil.updateServiceNotificationForPhase(phase)
    }

    private fun clearErrorState() {
        mutableErrorState.update { ErrorState.None }
    }

    /**
     * Syncs the audio folder against every saved playlist: downloads playlist items that
     * are missing locally, and deletes local files that are no longer in any playlist.
     *
     * [silent] suppresses the run's progress and completion toasts. A scheduled sync sets
     * it: those toasts exist to acknowledge a tap the user just made, and firing them at
     * someone who is in another app entirely -- three times, over several minutes, for
     * work they did not ask for right now -- is how a background feature makes itself
     * unwelcome. The ongoing notification is the right channel for a run nobody started
     * by hand, and it carries the same information.
     *
     * Returns whether this call actually started a run. A caller that needs to wait for
     * the run -- [com.junkfood.seal.util.AutoSyncWorker] does -- must not wait unless it
     * owns one: the downloader state it would watch is global, so a rejected caller that
     * waited anyway would be tracking somebody else's sync. Callers that only fire the
     * sync off -- the UI's buttons -- can ignore it; the toasts already tell the user.
     */
    fun syncPlaylists(playlists: List<PlaylistEntry>, silent: Boolean = false): Boolean {
        // These three rejections are toast-worthy for a tap and never for a scheduled run.
        // The worker checks all three itself before calling, but those checks are a
        // check-then-act: a playlist can be deleted, or a manual sync can start, in the
        // window between them and here. Without honouring silent, that race surfaces as
        // "A sync is already running" popping up over whatever app the user is in.
        // The two cheap rejections first: neither depends on owning the downloader, and
        // failing them should not disturb a run that is already going.
        if (playlists.isEmpty()) {
            if (!silent) ToastUtil.showToast(context.getString(R.string.sync_no_playlists))
            return false
        }

        val apiKey = YOUTUBE_API_KEY.getString()
        if (apiKey.isBlank()) {
            if (!silent) ToastUtil.showToast(context.getString(R.string.sync_no_api_key))
            return false
        }

        // Claim the downloader before touching any shared state. Everything below this
        // line mutates state a concurrent run would also be using, so it must not run
        // until this call has established that there is no concurrent run.
        if (!claimDownloader(State.DownloadingPlaylist(), silent)) return false

        Log.d(TAG, "syncPlaylists: starting sync for ${playlists.size} playlists")
        // Drop the previous run's error and summary now that a new one is starting.
        clearErrorState()
        clearSyncResult()
        // The previous run's rows are the record of that run and stay visible on the
        // queue screen until here -- a new run is what clears them.
        mutableQueue.update { emptyMap() }
        failedPlaylists = 0
        scanFailure = null

        applicationScope.launch(Dispatchers.IO) {
            // Counted outside the body so the finally block can report them on every exit
            // path, cancellation included. Downloads finish on several coroutines at once,
            // so the successes are tallied atomically rather than with `++`, which would
            // drop increments that interleave.
            val downloadedCount = AtomicInteger()
            val failedCount = AtomicInteger()
            var deletedCount = 0
            // Set by whichever early return stopped the run, and read in the finally block.
            // Without it every abort reached the summary card as a plain (0, 0), which the
            // card could only render as "already up to date" -- the most misleading thing
            // it could possibly say about a sync that never got as far as comparing.
            var abortReason: String? = null
            var heldDeletions = emptySet<String>()

            try {
                val preferences = syncDownloadPreferences()

                // Step 1: enumerate every video across every playlist. The metadata refresh
                // only feeds the library UI and nothing below depends on it, so it runs
                // alongside the listing instead of delaying it by a full API round trip per
                // playlist. It is still awaited before the sync ends so a cancelled run
                // does not leave a write racing against the next one.
                updatePhase(Phase.Fetching)
                // Once per run, here rather than inside the per-playlist listing call --
                // that fired one identical toast per saved playlist. A sync can be started
                // from the launcher shortcut with no UI at all, so this is the only
                // acknowledgement that the tap did anything.
                if (!silent) {
                    ToastUtil.showToast(context.getString(R.string.fetching_playlist_info))
                }
                val metadataRefresh = launch {
                    runCatching { refreshPlaylistMetadata(playlists, apiKey) }
                        .onFailure { Log.e(TAG, "syncPlaylists: metadata refresh failed", it) }
                }
                val remote = fetchRemoteVideos(playlists)
                metadataRefresh.join()
                if (remote == null) {
                    // Named counts where we have them: "2 playlists could not be read" is
                    // actionable in a way that a bare failure notice is not.
                    abortReason = failedPlaylists.takeIf { it > 0 }
                        ?.let { context.getString(R.string.sync_fetch_failed, it) }
                        ?: context.getString(R.string.sync_abort_fetch)
                    return@launch
                }

                if (remote.videos.isEmpty()) {
                    Log.e(TAG, "syncPlaylists: abort, no playlist videos fetched")
                    abortReason = context.getString(R.string.sync_no_playlist_data)
                    return@launch
                }

                // Step 2: scan the destination folder.
                updatePhase(Phase.Scanning)
                val existingFiles = scanExistingAudioFiles() ?: run {
                    abortReason = scanFailure?.takeIf { it.isNotBlank() }
                        ?.let { context.getString(R.string.sync_scan_failed, it) }
                        ?: context.getString(R.string.sync_abort_scan)
                    return@launch
                }

                // Step 3: index local files by embedded video id, and by normalized basename
                // so files downloaded before ids were in the template still match.
                //
                // Several files can carry the same id. A re-download that picks a different
                // container leaves the old extension behind ("Song [abc123].opus" beside
                // "Song [abc123].m4a"), and an interrupted run can leave a partial next to
                // the finished file. Keyed by id to a single file, the last one indexed won
                // and the rest became invisible to the delete step below -- so a track
                // dropped from a playlist left its duplicates in the folder permanently,
                // with no way to reach them short of deleting by hand.
                val filesByVideoId = mutableMapOf<String, MutableList<AudioFileData>>()
                val localBasenames = mutableSetOf<String>()
                // The same basenames the presence check uses, but keeping the files rather
                // than only the names: the retag step has to reach a pre-id file, not just
                // know that one exists.
                val filesByNormalizedName = mutableMapOf<String, MutableList<AudioFileData>>()
                existingFiles.forEach { file ->
                    val normalized = normalizeName(file.name.substringBeforeLast('.'))
                    localBasenames.add(normalized)
                    filesByNormalizedName.getOrPut(normalized) { mutableListOf() }.add(file)
                    VIDEO_ID_PATTERN.find(file.name)?.groupValues?.get(1)?.let {
                        filesByVideoId.getOrPut(it) { mutableListOf() }.add(file)
                    }
                }

                // Step 4: a remote video is present if its id matches a file, or its title does.
                val presentVideoIds = remote.videos.keys.filterTo(mutableSetOf()) { videoId ->
                    filesByVideoId.containsKey(videoId) ||
                            remote.normalizedTitles[videoId]?.let(localBasenames::contains) == true
                }

                // Step 5: delete identifiable local files that no longer belong to any playlist.
                // Only files carrying an id are eligible, so untracked files are never touched.
                val filesToDelete = filesByVideoId.filterKeys { it !in remote.videos }
                // Approval lapses once a track is back in a playlist or its file is gone.
                val approved = approvedDeletions().intersect(filesToDelete.keys)
                APPROVED_DELETIONS.updateString(approved.joinToString("\n"))
                heldDeletions = DeletionLimit.needsApproval(filesToDelete.keys, approved)
                if (heldDeletions.isNotEmpty()) {
                    // Stops the downloads too: a listing this far off may be a mistake in
                    // what it adds as well as in what it leaves out.
                    Log.w(TAG, "syncPlaylists: ${heldDeletions.size} deletions need approval")
                    return@launch
                }
                if (filesToDelete.isNotEmpty()) updatePhase(Phase.Deleting)
                // Counts files actually removed, not files attempted. A delete can fail --
                // the provider revokes the grant, the file is gone already, the card is
                // read-only -- and reporting the attempt told the user their folder had
                // been tidied when it had not, which is the one thing the summary card
                // must not get wrong.
                var deletedFiles = 0
                filesToDelete.forEach { (videoId, files) ->
                    files.forEach { file ->
                        runCatching {
                            if (DocumentFile.fromSingleUri(context, file.uri)?.delete() == true) {
                                deletedFiles++
                                // The artwork cache and the download's sidecars sit in app
                                // storage rather than in the synced folder, so removing the
                                // audio leaves both. Over many syncs that is unbounded
                                // growth in the cache dir for tracks that no longer exist.
                                clearCachedDataForAudio(context, file.uri, file.name)
                                Log.d(TAG, "syncPlaylists: deleted ${file.name} ($videoId)")
                            } else {
                                Log.w(
                                    TAG,
                                    "syncPlaylists: failed to delete ${file.name} ($videoId)"
                                )
                            }
                        }.onFailure {
                            Log.e(TAG, "syncPlaylists: failed to delete ${file.name}", it)
                        }
                    }
                }
                deletedCount = deletedFiles
                // The tag rows for those videos describe files that no longer exist. Left
                // behind, they would accumulate for the life of the install, and a video
                // re-added to a playlist later would match a stale row and be skipped by
                // the retag step while carrying whatever tags it had before.
                if (filesToDelete.isNotEmpty()) {
                    runCatching { DatabaseUtil.deleteTrackTags(filesToDelete.keys.toList()) }
                        .onFailure { Log.e(TAG, "syncPlaylists: could not drop tag rows", it) }
                }
                // Published as it lands, so a run whose only work is deletion has something
                // truthful to show instead of sitting on the "preparing" placeholder.
                mutableDownloaderState.update {
                    if (it is State.DownloadingPlaylist) it.copy(deleted = deletedCount) else it
                }
                if (deletedCount > 0) {
                    NotificationUtil.updateServiceNotificationForPhase(
                        Phase.Deleting, deletedCount
                    )
                }

                // Step 6: bring tags on files that are already here up to date.
                //
                // A file's track number is a property of its playlist, not of the video, so
                // reordering a playlist invalidates tags on files the sync would otherwise
                // never look at again -- they are present and correct as far as every other
                // step is concerned. This is also what backfills a library downloaded before
                // any track numbers were written.
                // The player reads the order from here, because a file this install did not
                // download cannot be retagged and so never gets a stored position.
                PLAYLIST_ORDER.updateString(remote.positions.keys.joinToString("\n"))
                retagDriftedFiles(
                    filesByVideoId = filesByVideoId,
                    filesByNormalizedName = filesByNormalizedName,
                    normalizedTitles = remote.normalizedTitles,
                    positions = remote.positions,
                )

                // Step 7: download whatever is still missing.
                val videosToDownload = remote.videos.filterKeys { it !in presentVideoIds }
                val downloadCount = videosToDownload.size
                Log.d(
                    TAG,
                    "syncPlaylists: ${remote.videos.size} remote, ${existingFiles.size} local, " +
                            "$downloadCount to download, $deletedCount deleted"
                )

                if (downloadCount == 0) {
                    // Nothing to download, but not necessarily nothing done -- this run may
                    // have just deleted files. The completion toast in finishProcessing
                    // reports whichever it was, which the old unconditional "already synced"
                    // toast here could not: it fired even for runs that had removed files.
                    return@launch
                }

                updatePhase(Phase.Downloading)
                // The listing, scan and delete steps can run for minutes on a large library,
                // so mark the point where transfers actually begin -- and say how many, which
                // is the first moment the run knows. Shortcut-triggered syncs have no other
                // sign of this, and "fetching" followed by a long silence reads as a stall.
                if (!silent) {
                    ToastUtil.showToast(
                        context.resources.getQuantityString(
                            R.plurals.sync_starting_downloads, downloadCount, downloadCount
                        )
                    )
                }

                // Seed the whole run before any of it starts, so the queue screen can show
                // what is waiting rather than only the handful in flight. Insertion order
                // is preserved, and it is also the order items are picked up in.
                mutableQueue.update {
                    videosToDownload.entries.associate { (videoId, title) ->
                        videoId to TrackDownload(videoId = videoId, title = title)
                    }
                }

                val outcome = runDownloads(
                    videosToDownload, preferences, positions = remote.positions
                )
                downloadedCount.set(outcome.downloaded)
                failedCount.set(outcome.failed)

                // yt-dlp already wrote the right album and track number into everything that
                // downloaded, so record that here. Without it the next sync would find no
                // stored row for these videos, read them as never tagged, and rewrite every
                // file this run just fetched -- turning the drift check into exactly the
                // unconditional retag it exists to avoid.
                if (outcome.downloadedIds.isNotEmpty()) {
                    val tags = outcome.downloadedIds.mapNotNull { videoId ->
                        remote.positions[videoId]?.let { position ->
                            TrackTag(
                                videoId = videoId,
                                playlistId = position.playlistId,
                                album = position.album,
                                trackNumber = position.trackNumber,
                            )
                        }
                    }
                    if (tags.isNotEmpty()) {
                        runCatching { DatabaseUtil.upsertTrackTags(tags) }
                            .onFailure { Log.e(TAG, "syncPlaylists: could not store tags", it) }
                    }
                }

                Log.d(TAG, "syncPlaylists: complete")
                // The summary card on the home screen reports the counts now; a toast on top
                // of it would say the same thing twice.
            } catch (ce: CancellationException) {
                // Cancellation is not a failure, and the finally block already reports it
                // as its own outcome. Rethrown so the coroutine still unwinds normally.
                throw ce
            } catch (th: Throwable) {
                // Anything the steps above did not anticipate. Caught only to label the run
                // as failed -- without this it reached the finally block indistinguishable
                // from a clean no-op run, and the card announced "already up to date" for a
                // sync that had just thrown. Rethrown so the failure is not swallowed.
                Log.e(TAG, "syncPlaylists: failed", th)
                abortReason = th.toReason()
                throw th
            } finally {
                // Every exit path lands here, so a cancelled or failed run still clears the
                // notification and returns to Idle. Without this the state stays
                // DownloadingPlaylist forever, the foreground service is never stopped, and
                // claimDownloader() rejects every later sync until the process dies.
                finishProcessing(
                    downloaded = downloadedCount.get(),
                    deleted = deletedCount,
                    failed = failedCount.get(),
                    // Whoever cancelled flipped the state off DownloadingPlaylist first.
                    cancelled = downloaderState.value !is State.DownloadingPlaylist,
                    error = abortReason,
                    heldDeletions = heldDeletions,
                    silent = silent,
                )
            }
        }

        // The claim above succeeded and the run is launched. Not a claim that it has
        // finished -- it has only just started, on applicationScope.
        return true
    }

    /**
     * Re-attempts just the tracks the last run failed on, without touching anything else.
     *
     * A full sync to recover a handful of failures is disproportionate: it re-lists every
     * playlist, re-scans the folder and re-runs the delete pass, all to arrive back at the
     * same short list of items. It is also *riskier* than the retry itself -- a listing
     * that fails in the meantime aborts the whole thing, and the failures stay unfixed.
     *
     * So this skips straight to step 6. It downloads by video id, which the failed rows
     * already carry, and deliberately performs no deletion: this run has no picture of
     * what the playlists currently hold, and the one rule the delete step must never break
     * is acting on a partial picture.
     *
     * Rows that succeed are dropped by [retainFailedTracks] at the end, so the queue empties
     * as failures are cleared and keeps whatever is still broken.
     */
    fun retryFailedDownloads() {
        // Cheap check first, before the claim, the same way syncPlaylists rejects an empty
        // playlist list before taking the downloader. Claiming first meant a tap with
        // nothing to retry -- the button's `enabled` gate reads a StateFlow snapshot that
        // can be one frame stale -- moved the state off Idle and straight back, which
        // Downloader's collector answers by starting and binding the foreground service
        // and then tearing it down milliseconds later, posting and cancelling an ongoing
        // notification for work that never existed. On Android 12+ that startForegroundService
        // can also throw outright if the app happens to be backgrounded in that instant.
        //
        // Racy in the harmless direction: a sync starting between here and the claim wins
        // the claim, and this call is rejected below without having touched anything.
        if (mutableQueue.value.values.none { it.status is TrackDownload.Status.Failed }) {
            ToastUtil.showToast(context.getString(R.string.retry_nothing_to_retry))
            return
        }

        // The itemCount is filled in below once the snapshot is known; what matters at
        // this point is only that the transition out of Idle has been won.
        if (!claimDownloader(State.DownloadingPlaylist(phase = Phase.Downloading))) return

        // Re-read under the claim, which is what actually makes the snapshot safe: nothing
        // else can be mutating the queue behind this. The check above is only an
        // optimisation, and the list it saw may already be gone.
        val failed = mutableQueue.value.values
            .filter { it.status is TrackDownload.Status.Failed }
        if (failed.isEmpty()) {
            // A sync claimed and cleared the queue between the check and here. Give the
            // downloader straight back -- without this the claim would strand the state in
            // DownloadingPlaylist with no run behind it, and every later sync would be
            // rejected until the process died.
            updateState(State.Idle)
            ToastUtil.showToast(context.getString(R.string.retry_nothing_to_retry))
            return
        }

        // Captured before the rows are reset to Queued, which erases the counts. Carried
        // into the run so a retried item's tally continues from where the last one left
        // off rather than restarting at one -- five taps of Retry on a genuinely dead
        // video should not keep reporting the same three attempts.
        val priorAttempts = failed.associate { track ->
            track.videoId to ((track.status as? TrackDownload.Status.Failed)?.attempts ?: 0)
        }

        Log.d(TAG, "retryFailedDownloads: retrying ${failed.size} item(s)")
        clearErrorState()
        clearSyncResult()
        // Back to Queued so the rows read as pending work rather than as the previous
        // run's wreckage, and so the summary's progress bar starts from zero.
        mutableQueue.update { tracks ->
            tracks.mapValues { (_, track) ->
                if (track.status is TrackDownload.Status.Failed) {
                    track.copy(status = TrackDownload.Status.Queued)
                } else track
            }
        }
        // Now that the snapshot is known, publish how many items this run covers. Already
        // in the downloading phase from the claim above: there is nothing to fetch, scan
        // or delete.
        mutableDownloaderState.update {
            if (it is State.DownloadingPlaylist) it.copy(itemCount = failed.size) else it
        }

        applicationScope.launch(Dispatchers.IO) {
            var downloaded = 0
            var failedItems = 0
            var abortReason: String? = null

            try {
                // Same runner and the same settings as a full sync's download step, so
                // the two cannot drift.
                val outcome = runDownloads(
                    items = failed.associate { it.videoId to it.title },
                    preferences = syncDownloadPreferences(),
                    priorAttempts = priorAttempts,
                )
                downloaded = outcome.downloaded
                failedItems = outcome.failed

                Log.d(TAG, "retryFailedDownloads: complete")
            } catch (ce: CancellationException) {
                throw ce
            } catch (th: Throwable) {
                Log.e(TAG, "retryFailedDownloads: failed", th)
                abortReason = th.toReason()
                throw th
            } finally {
                finishProcessing(
                    downloaded = downloaded,
                    deleted = 0,
                    failed = failedItems,
                    cancelled = downloaderState.value !is State.DownloadingPlaylist,
                    error = abortReason,
                )
            }
        }
    }

    /**
     * Where one video sits in the playlist that owns it, which is what a music player needs
     * to play a playlist back in its intended order.
     *
     * [album] is the owning playlist's title rather than anything from the video: YouTube
     * videos have no album, and grouping every track of a playlist under one album name is
     * what lets a player sort within it at all.
     */
    /** Album written to every track when [MERGED_LIBRARY] is on. */
    private const val MERGED_ALBUM_NAME = "SealSync"
    private const val MERGED_OWNER_ID = "sealsync:merged"

    private data class TrackPosition(
        val playlistId: String,
        val album: String,
        val trackNumber: Int,
    )

    /**
     * Every video across every playlist, as videoId -> title.
     *
     * This used to carry the owning playlist URL and the video's 1-based index within it,
     * which existed only to address the video as `--playlist-items N` of that playlist.
     * Downloads now go straight to the video by id, so that addressing is gone -- but the
     * position came back for a different reason: it is the track number written into the
     * file's tags, and nothing else knows it. yt-dlp cannot supply it, because a download
     * is addressed by video id with `--no-playlist` and never sees a playlist at all.
     */
    private data class RemoteVideos(
        val videos: Map<String, String>,
        /** videoId -> normalized title, for matching files downloaded without an id suffix. */
        val normalizedTitles: Map<String, String>,
        /**
         * videoId -> its position in the playlist that owns it.
         *
         * A video in several playlists is on disk once and can carry only one album and
         * track number, so the first playlist that lists it wins and keeps winning: the
         * owner is recorded in [com.junkfood.seal.database.objects.TrackTag] and compared
         * against on later syncs, so two playlists containing the same video cannot take
         * turns retagging the same file on every run.
         */
        val positions: Map<String, TrackPosition>,
    )

    /**
     * Refreshes stored playlist metadata; failures for one playlist don't stop the rest.
     *
     * One independent YouTube API round trip per playlist, so they go out together rather
     * than serially.
     */
    private suspend fun refreshPlaylistMetadata(
        playlists: List<PlaylistEntry>,
        apiKey: String,
    ): Unit = coroutineScope {
        Log.d(TAG, "refreshPlaylistMetadata: refreshing ${playlists.size} playlists")
        playlists.map { playlist ->
            async {
                runCatching {
                    val playlistId = playlist.playlistId
                        ?: YouTubeApiService.extractPlaylistId(playlist.url)
                        ?: return@runCatching
                    val info = YouTubeApiService.getPlaylistInfo(playlistId, apiKey)
                        ?: return@runCatching
                    DatabaseUtil.updatePlaylist(
                        playlist.copy(
                            title = info.title,
                            thumbnailUrl = info.thumbnailUrl,
                            videoCount = info.videoCount,
                            channelTitle = info.channelTitle,
                            description = info.description,
                            lastSynced = System.currentTimeMillis(),
                            playlistId = playlistId
                        )
                    )
                }.onFailure {
                    Log.e(TAG, "refreshPlaylistMetadata: failed for ${playlist.title}", it)
                }
            }
        }.awaitAll()
    }

    /**
     * Enumerates every video in every playlist. Returns null if any playlist failed to
     * fetch: a partial listing would make step 5 delete files that are still wanted.
     *
     * Each listing is a yt-dlp launch that spends most of its wall time blocked on the
     * network, so they run concurrently rather than one after another -- a sync of several
     * playlists used to pay the full round trip once per playlist before it could start.
     * The results are merged on this coroutine afterwards, so the maps stay single-threaded.
     */
    private suspend fun fetchRemoteVideos(playlists: List<PlaylistEntry>): RemoteVideos? =
        coroutineScope {
            val results = playlists
                .map { entry -> entry to async { DownloadUtil.getPlaylistOrVideoInfo(entry.url) } }
                .map { (entry, deferred) -> entry to deferred.await() }

            val videos = mutableMapOf<String, String>()
            val normalizedTitles = mutableMapOf<String, String>()
            val positions = mutableMapOf<String, TrackPosition>()
            var failures = 0

            results.forEach { (entry, result) ->
                result.onSuccess { info ->
                    // Counted per playlist, because an empty listing is the dangerous case
                    // below and only this scope knows which playlist it came from.
                    var listed = 0
                    // Identifies the playlist that owns a video's tags. The stored playlist
                    // id is preferred over the URL because it survives a URL being re-saved
                    // in a different form, which would otherwise read as a change of owner
                    // and retag every one of its files.
                    val ownerId = entry.playlistId ?: entry.url
                    when (info) {
                        is PlaylistResult -> info.entries.orEmpty().forEach entries@{ item ->
                            val videoId = item.id ?: return@entries
                            val title = item.title.orEmpty()
                            videos[videoId] = title
                            // Counted before the null check below so a position is the
                            // video's real place in the playlist, gaps included: a
                            // deleted or private entry still occupies a slot the user can
                            // see, and skipping it would shift every later track by one.
                            listed++
                            if (title.isNotEmpty()) normalizedTitles[videoId] = normalizeName(title)
                            // First playlist to list a video owns it; a later one listing
                            // the same video leaves the existing entry alone.
                            positions.getOrPut(videoId) {
                                TrackPosition(
                                    playlistId = ownerId,
                                    album = entry.title,
                                    trackNumber = listed,
                                )
                            }
                        }

                        is VideoInfo -> {
                            videos[info.id] = info.title
                            listed++
                            info.title.takeIf { it.isNotEmpty() }
                                ?.let { normalizedTitles[info.id] = normalizeName(it) }
                            positions.getOrPut(info.id) {
                                TrackPosition(
                                    playlistId = ownerId,
                                    album = entry.title,
                                    trackNumber = listed,
                                )
                            }
                        }
                    }

                    // A listing that succeeds but yields nothing is treated as a failure,
                    // not as "this playlist is now empty". yt-dlp exits 0 with no entries
                    // for a playlist that has gone private, is region-blocked, or whose
                    // page it could not parse -- and the delete step cannot tell that
                    // apart from a genuine emptying, so it would remove every file the
                    // playlist owns. Deleting a whole playlist's worth of audio because a
                    // listing came back thin is exactly the failure the abort-on-error
                    // rule above exists to prevent; this is the same rule for the case
                    // that reports success.
                    //
                    // Genuinely emptying a playlist is rare, and recoverable: the user can
                    // remove it here and the files go with it. A wrong bulk delete is not.
                    if (listed == 0) {
                        failures++
                        Log.e(
                            TAG,
                            "fetchRemoteVideos: '${entry.title}' listed 0 videos, treating " +
                                    "as a failure rather than deleting its files"
                        )
                    }
                }.onFailure {
                    failures++
                    Log.e(TAG, "fetchRemoteVideos: failed for '${entry.title}': ${it.message}")
                }
            }

            if (failures > 0) {
                // No toast: the caller turns this into the summary card's message, which
                // stays put until dismissed rather than fading before it can be read.
                Log.e(TAG, "fetchRemoteVideos: $failures playlist(s) failed, aborting sync")
                failedPlaylists = failures
                return@coroutineScope null
            }
            RemoteVideos(
                videos,
                normalizedTitles,
                if (MERGED_LIBRARY.getBoolean()) mergePositions(positions) else positions,
            )
        }

    /**
     * Renumbers every track as one album, 1..N straight through, so a player sorting its
     * whole library by track number plays each playlist in full, one after another.
     *
     * [positions] is insertion-ordered: playlists in the order they are listed, each one's
     * videos in playlist order, and a video shared by two playlists only at its first. So
     * walking it in order and counting gives that sequence with nothing repeated or
     * skipped. Track numbers here are a running count of the videos actually present,
     * not playlist slots, because a gap would break the continuous sequence.
     *
     * The owner is a fixed id rather than a playlist, so the drift check in
     * [retagDriftedFiles] sees every file change owner when this is switched on or off,
     * and retags the library once.
     */
    private fun mergePositions(positions: Map<String, TrackPosition>): Map<String, TrackPosition> {
        var track = 0
        return positions.mapValuesTo(LinkedHashMap()) {
            TrackPosition(
                playlistId = MERGED_OWNER_ID,
                album = MERGED_ALBUM_NAME,
                trackNumber = ++track,
            )
        }
    }

    /**
     * The local files belonging to one video, by whichever of the two routes finds them.
     *
     * A sync recognises a file either by the video id embedded in its name or, for files
     * downloaded before the id was part of the output template, by its normalised title --
     * and the retag step has to use both for the same reason the presence check does.
     * Keying it on the id map alone silently skipped every pre-id file, which is exactly
     * the oldest part of a library and the part most in need of a backfill: no error, no
     * log line, just nothing done.
     */
    private fun filesFor(
        videoId: String,
        filesByVideoId: Map<String, List<AudioFileData>>,
        filesByNormalizedName: Map<String, List<AudioFileData>>,
        normalizedTitles: Map<String, String>,
    ): List<AudioFileData> {
        filesByVideoId[videoId]?.takeIf { it.isNotEmpty() }?.let { return it }
        val normalized = normalizedTitles[videoId] ?: return emptyList()
        // Only when the title picks out exactly one file. A title matching several is
        // ambiguous -- there is nothing to say which of them is this video -- and tagging
        // the wrong file is worse than leaving both alone for a human to sort out.
        return filesByNormalizedName[normalized]?.takeIf { it.size == 1 }.orEmpty()
    }

    /**
     * Rewrites album and track tags on files whose playlist position no longer matches what
     * was last written, and records what it wrote.
     *
     * Retagging is deliberately not unconditional. ffmpeg cannot rewrite a container's
     * metadata in place, so every file it touches is read and written in full; doing that
     * to the whole library on every sync would push gigabytes through flash storage on a
     * schedule, including on the unattended runs [com.junkfood.seal.util.AutoSyncWorker]
     * starts. Comparing against the stored tags instead means a steady-state sync -- where
     * nothing has been reordered -- opens no files at all, and only genuine drift costs
     * anything.
     *
     * The first run after this feature ships is the exception: no file has a stored row, so
     * every one of them is tagged once. That is the backfill for libraries downloaded when
     * nothing wrote track numbers.
     *
     * Failures here are logged and skipped rather than aborting: a file that cannot be
     * retagged is still a correct download, and losing the sync over a cosmetic tag would
     * cost the user the downloads that ran with it.
     */
    private suspend fun retagDriftedFiles(
        filesByVideoId: Map<String, List<AudioFileData>>,
        filesByNormalizedName: Map<String, List<AudioFileData>>,
        normalizedTitles: Map<String, String>,
        positions: Map<String, TrackPosition>,
    ) {
        invalidateStaleTagRows()
        val stored = runCatching { DatabaseUtil.getAllTrackTags() }
            .getOrElse {
                Log.e(TAG, "retagDriftedFiles: could not read stored tags, skipping", it)
                return
            }
            .associateBy { it.videoId }

        // Only files that are actually here can be retagged; a video still downloading gets
        // its tags from yt-dlp at fetch time instead.
        Log.d(
            TAG,
            "retagDriftedFiles: ${positions.size} remote position(s), " +
                    "${stored.size} stored tag row(s)"
        )

        val drifted = positions.filter { (videoId, position) ->
            if (filesFor(videoId, filesByVideoId, filesByNormalizedName, normalizedTitles)
                    .isEmpty()
            ) {
                return@filter false
            }
            val current = stored[videoId]
            current == null ||
                    current.playlistId != position.playlistId ||
                    current.album != position.album ||
                    current.trackNumber != position.trackNumber
        }

        if (drifted.isEmpty()) return

        Log.d(TAG, "retagDriftedFiles: ${drifted.size} file(s) need new tags")
        updatePhase(Phase.Tagging)
        NotificationUtil.updateServiceNotificationForPhase(Phase.Tagging)

        val written = mutableListOf<TrackTag>()
        val rescanPaths = mutableListOf<String>()

        withContext(Dispatchers.IO) {
            drifted.forEach { (videoId, position) ->
                // Serial rather than concurrent: each retag is bound by reading and writing
                // one whole file, so running several at once contends for the same storage
                // instead of overlapping with anything.
                if (!currentCoroutineContext().isActive) return@withContext

                val files =
                    filesFor(videoId, filesByVideoId, filesByNormalizedName, normalizedTitles)
                var taggedAny = false
                files.forEach files@{ audio ->
                    val path = FileUtil.resolveRealPath(audio.uri)
                    if (path == null) {
                        Log.w(TAG, "retagDriftedFiles: no filesystem path for ${audio.name}")
                        return@files
                    }
                    if (TagUtil.retag(path, position.album, position.trackNumber)) {
                        taggedAny = true
                        rescanPaths.add(path.absolutePath)
                    }
                }

                // Recorded only when something was actually rewritten, so a file that failed
                // is retried on the next sync rather than being remembered as done.
                if (taggedAny) {
                    written.add(
                        TrackTag(
                            videoId = videoId,
                            playlistId = position.playlistId,
                            album = position.album,
                            trackNumber = position.trackNumber,
                        )
                    )
                }
            }
        }

        if (written.isNotEmpty()) {
            runCatching { DatabaseUtil.upsertTrackTags(written) }
                .onFailure { Log.e(TAG, "retagDriftedFiles: could not store tags", it) }
        }
        // Without this the rewritten tags stay invisible to every player on the device,
        // which would look exactly like the retag not having happened.
        TagUtil.notifyMediaScanner(context, rescanPaths)
        // Logged as a mismatch rather than a bare count: a run that finds drift and then
        // rewrites none of it has failed at something, and the counts are the only way to
        // tell that from a run that genuinely had nothing to do.
        if (written.size < drifted.size) {
            Log.w(
                TAG,
                "retagDriftedFiles: retagged only ${written.size} of ${drifted.size} " +
                        "-- the rest could not be resolved to a file or failed to rewrite"
            )
        } else {
            Log.d(TAG, "retagDriftedFiles: retagged ${written.size} of ${drifted.size}")
        }
    }

    /**
     * Drops every stored tag row once when [TagUtil.TAG_FORMAT_VERSION] goes up, so the
     * next comparison treats the whole library as untagged and rewrites it.
     *
     * The rows written before version 2 cannot be trusted: 1.16.x recorded rows for fresh
     * downloads whose album yt-dlp had written as "NA", and those rows say the file is
     * already correct. The version is stored only after the clear succeeds, so a failure
     * here is retried on the next sync instead of being skipped for good.
     */
    private suspend fun invalidateStaleTagRows() {
        if (TAG_FORMAT_VERSION_KEY.getInt(0) >= TagUtil.TAG_FORMAT_VERSION) return
        runCatching { DatabaseUtil.clearTrackTags() }
            .onSuccess {
                TAG_FORMAT_VERSION_KEY.updateInt(TagUtil.TAG_FORMAT_VERSION)
                Log.d(TAG, "invalidateStaleTagRows: cleared, full retag this run")
            }
            .onFailure { Log.e(TAG, "invalidateStaleTagRows: could not clear", it) }
    }

    /** Lists audio files in the configured folder, preferring the SAF tree when set. */
    private fun scanExistingAudioFiles(): List<AudioFileData>? {
        val uriString = AUDIO_DIRECTORY_URI.getString()
        if (uriString.isNotEmpty()) {
            return runCatching {
                scanAudioFilesWithDocumentFile(context, Uri.parse(uriString))
                    .filter {
                        !it.name.startsWith(".trashed-") &&
                        !it.name.startsWith(RETAG_TEMP_PREFIX) &&
                                !it.name.startsWith(RETAG_TEMP_PREFIX)
                    }
            }.getOrElse {
                Log.e(TAG, "scanExistingAudioFiles: SAF scan failed", it)
                scanFailure = it.message.orEmpty()
                null
            }
        }

        // Legacy path for installs that predate the folder picker.
        Log.w(TAG, "scanExistingAudioFiles: no SAF URI set, falling back to the File API")
        val audioDir = File(App.audioDownloadDir).apply { mkdirs() }
        return audioDir.walkTopDown()
            .filter {
                it.isFile &&
                        it.extension.lowercase() in AUDIO_EXTENSIONS &&
                        !it.name.startsWith(".trashed-") &&
                        !it.name.startsWith(RETAG_TEMP_PREFIX)
            }
            .map {
                AudioFileData(
                    uri = Uri.fromFile(it),
                    name = it.name,
                    size = it.length(),
                    lastModified = it.lastModified()
                )
            }
            .toList()
    }

    /** Strips case and punctuation so titles and filenames can be compared. */
    private fun normalizeName(s: String): String =
        s.lowercase(Locale.US).replace(NON_ALPHANUMERIC, "")

    /**
     * Marks one track in the run, if it is still part of it. A no-op once the next sync
     * has cleared the map, so a late callback from a process still winding down cannot
     * resurrect a row that belongs to a finished run.
     */
    private fun updateTrack(videoId: String, transform: (TrackDownload) -> TrackDownload) {
        mutableQueue.update { tracks ->
            val track = tracks[videoId] ?: return@update tracks
            tracks + (videoId to transform(track))
        }
    }

    /** A failure message worth showing on a queue row; some throwables carry none. */
    private fun Throwable.toReason(): String =
        message?.takeIf { it.isNotBlank() }?.trim()?.lines()?.last()
            ?: this::class.simpleName.orEmpty()

    /** What a download pass managed to do, for the caller's summary. */
    private data class DownloadOutcome(
        val downloaded: Int,
        val failed: Int,
        /**
         * Ids of the items that actually landed, so the caller can record the tags yt-dlp
         * wrote for them. A count alone cannot say *which* files are now correctly tagged.
         */
        val downloadedIds: Set<String> = emptySet(),
    )

    /**
     * How one item ended.
     *
     * [Skipped] is deliberately not a kind of failure: it means the run was cancelled
     * before the item ever got a download slot, which is the user's doing and does not
     * belong in the failed tally, the error banner, or the retry queue.
     */
    private enum class ItemOutcome { Downloaded, Failed, Skipped }

    /**
     * Downloads [items] (videoId -> title), [MAX_CONCURRENT_DOWNLOADS] at a time, and
     * returns once every one of them has settled.
     *
     * The single download loop for the whole app: a full sync's step 6 and the failed-item
     * retry both run through here. They were separate copies that had already drifted --
     * only one logged its position, only one tallied atomically -- and every future fix to
     * the loop would have had to be made twice.
     *
     * Each item blocks a thread for its whole life (yt-dlp is an external process the
     * wrapper waits on), so they are launched on [Dispatchers.IO], whose pool is sized for
     * exactly that; the semaphore is what actually caps how many run. `coroutineScope`
     * makes this the join point, so a caller's `finally` cannot report the run as over
     * while downloads are still writing files.
     *
     * Every item is launched immediately and then waits its turn for a slot, so this
     * function does no cancellation checking itself: at the point the coroutines start,
     * nothing has been cancelled yet. [downloadWithRetries] checks once it holds a permit,
     * which is the moment an item would otherwise begin transferring.
     */
    private suspend fun runDownloads(
        items: Map<String, String>,
        preferences: DownloadUtil.DownloadPreferences,
        priorAttempts: Map<String, Int> = emptyMap(),
        /**
         * Album and track number to tag each item with as it downloads. Empty for a retry
         * run, which has no playlist listing behind it -- those items are picked up by the
         * retag step of the next sync instead.
         */
        positions: Map<String, TrackPosition> = emptyMap(),
    ): DownloadOutcome {
        val total = items.size
        // Downloads finish on several coroutines at once, so the tallies are atomic rather
        // than `++`, which would drop increments that interleave.
        val downloaded = AtomicInteger()
        val failed = AtomicInteger()
        val startedItems = AtomicInteger()
        val finishedItems = AtomicInteger()
        val semaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)
        // Written from several download coroutines at once, so it cannot be a plain set.
        val downloadedIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        coroutineScope {
            items.forEach { (videoId, title) ->
                launch(Dispatchers.IO) {
                    val outcome = downloadWithRetries(
                        videoId, title, preferences, semaphore, total, startedItems,
                        priorAttempts[videoId] ?: 0, positions[videoId],
                    )
                    when (outcome) {
                        ItemOutcome.Downloaded -> {
                            downloaded.incrementAndGet()
                            downloadedIds.add(videoId)
                        }
                        ItemOutcome.Failed -> failed.incrementAndGet()
                        // Never ran, so it is neither a success nor a failure. Counting a
                        // cancelled item as failed would put the run's own cancellation in
                        // the failure tally and light up the error banner for it.
                        //
                        // It is still *settled*, though, so it falls through to the
                        // progress update below. Returning early here left the ongoing
                        // notification frozen at whatever it read when the run was
                        // cancelled -- "Synced 5 of 20", bar at a quarter -- while
                        // toSummary counts a Skipped item as a completed unit and drove
                        // the queue screen's bar to 100%. Two views of the same run
                        // disagreeing about how far it got.
                        ItemOutcome.Skipped -> Unit
                    }

                    // Counted on the way out, not on the way in: with several running at
                    // once, reporting "n of m" as each one *starts* jumps straight to 3
                    // while nothing has actually landed. Settled items are what the
                    // number is claiming to mean.
                    val done = finishedItems.incrementAndGet()
                    mutableDownloaderState.update {
                        if (it is State.DownloadingPlaylist) {
                            it.copy(currentItem = done, itemCount = total)
                        } else it
                    }
                    NotificationUtil.updateServiceNotificationForPlaylist(
                        done, total, queueSummary.value.downloading
                    )
                }
            }
        }

        return DownloadOutcome(downloaded.get(), failed.get(), downloadedIds.toSet())
    }

    /**
     * Whether a failure is worth another attempt.
     *
     * A cancellation never is -- the run is over and retrying would fight it. Everything
     * else is matched against [TRANSIENT_FAILURE_PATTERNS], and anything unrecognised is
     * treated as permanent: a video that is private, deleted, region-blocked or
     * age-gated fails the same way on every attempt, so retrying it only spends the
     * user's battery and the run's time to arrive at the same answer.
     */
    private fun Throwable.isTransient(): Boolean {
        if (this is YoutubeDL.CanceledException) return false
        val text = (message ?: return false).lowercase(Locale.US)
        return TRANSIENT_FAILURE_PATTERNS.any { it in text }
    }

    /**
     * Downloads one item, retrying transient failures up to [MAX_ATTEMPTS] times, and
     * reports how it ended.
     *
     * Settles the item's queue row on every path -- Done, Failed carrying the attempt
     * count, or Skipped -- so the caller only has to tally the outcome. Between attempts
     * the row goes to [TrackDownload.Status.Retrying] and the coroutine sleeps out a
     * doubling backoff, which is also a cancellation point: a run cancelled while an item
     * is waiting stops there instead of burning the rest of its attempts.
     *
     * Takes a download slot from [semaphore] for each attempt and does its cancellation
     * check while holding it, which is what lets a cancellation stop the items still
     * queued behind the ones in flight.
     *
     * [priorAttempts] is how many times an earlier run already tried this item, so a
     * user-driven retry reports a running total rather than restarting the count. It only
     * shifts what the settled row *says*; this run still gets its full [MAX_ATTEMPTS].
     */
    private suspend fun downloadWithRetries(
        videoId: String,
        title: String,
        preferences: DownloadUtil.DownloadPreferences,
        semaphore: Semaphore,
        total: Int,
        startedItems: AtomicInteger,
        priorAttempts: Int = 0,
        position: TrackPosition? = null,
    ): ItemOutcome {
        var attempt = 1
        while (true) {
            // One permit per attempt, taken here and released before any backoff, rather
            // than one permit held across the whole item.
            //
            // The permit cannot span the backoff. Releasing it around a `delay` and
            // reacquiring in a `finally` looks symmetric but is not: a cancelled coroutine
            // resuming from `Semaphore.acquire()` throws without taking a permit, and the
            // enclosing `withPermit` would then release one it does not hold -- which
            // kotlinx's Semaphore answers with `error("The number of released permits
            // cannot be greater than N")` from inside a finally block, replacing the
            // cancellation and unwinding the whole run's accounting. Scoping the permit to
            // a single attempt removes the asymmetry instead of trying to balance it.
            val result = semaphore.withPermit {
                // Cancellation is checked here, holding the permit, and not by the caller
                // before it launches us.
                //
                // A run's items are all launched in one tight loop, so a check made out
                // there runs for every item within milliseconds of the run starting --
                // while only MAX_CONCURRENT_DOWNLOADS are actually downloading and the
                // rest are parked in `acquire()`. It would pass for the whole run at once
                // and stop nothing: a cancellation arriving a minute later would find no
                // check between a waiting item and its download, and all of them would go
                // on to transfer. Checking at the point the slot is granted is what makes
                // cancelling actually stop the items still queued behind it.
                if (downloaderState.value !is State.DownloadingPlaylist) {
                    Log.d(TAG, "downloadWithRetries: cancelled, skipping $videoId")
                    // Marked rather than dropped, so the queue screen says the run was cut
                    // short instead of leaving rows that look like they are still waiting
                    // their turn. On a retry attempt this replaces the Retrying row, which
                    // is equally true: the item is not coming back either way.
                    updateTrack(videoId) { it.copy(status = TrackDownload.Status.Skipped) }
                    return ItemOutcome.Skipped
                }

                // Logged from inside the permit for the same reason: this is the moment the
                // item actually starts, so "[n/total]" tracks real progress through the run
                // instead of racing to total in the first milliseconds. Counted once per
                // item, not once per attempt -- a retry is the same item having another go.
                if (attempt == 1) {
                    val startIndex = startedItems.incrementAndGet()
                    Log.d(TAG, "downloadWithRetries: [$startIndex/$total] $videoId")
                }

                downloadVideo(videoId, title, preferences, position)
            }
            result.onSuccess {
                updateTrack(videoId) { it.copy(status = TrackDownload.Status.Done) }
                return ItemOutcome.Downloaded
            }
            val th = result.exceptionOrNull() ?: IllegalStateException("unknown failure")

            // yt-dlp itself reporting that it was stopped. Not a failure on the item's own
            // merits under any reading, and not something the give-up test below should
            // ever see -- it is non-transient, so it would settle as Failed.
            if (th is YoutubeDL.CanceledException) {
                Log.d(TAG, "downloadWithRetries: yt-dlp cancelled, skipping $videoId")
                updateTrack(videoId) { it.copy(status = TrackDownload.Status.Skipped) }
                return ItemOutcome.Skipped
            }

            // Out of attempts, or not worth retrying: settle as failed.
            //
            // Tested before the cancellation check below, deliberately. A permanent
            // failure -- a deleted or private video -- failed on its own merits and is
            // worth recording whether or not the user happened to cancel in the same
            // instant; the two are distinguishable precisely because `isTransient` is
            // false here. Checking cancellation first discarded that: the row became
            // Skipped, retainFailedTracks dropped it, and the user was left with no
            // record at all of why the item did not arrive.
            val giveUp = !th.isTransient() || attempt >= MAX_ATTEMPTS
            if (giveUp) {
                // Reported as cancelled only when the item ran out of *attempts* during a
                // cancellation -- there the failure genuinely is the run being stopped.
                if (th.isTransient() && downloaderState.value !is State.DownloadingPlaylist) {
                    Log.d(TAG, "downloadWithRetries: cancelled mid-attempt, skipping $videoId")
                    updateTrack(videoId) { it.copy(status = TrackDownload.Status.Skipped) }
                    return ItemOutcome.Skipped
                }
                updateTrack(videoId) {
                    it.copy(
                        status = TrackDownload.Status.Failed(
                            th.toReason(), attempts = priorAttempts + attempt
                        )
                    )
                }
                reportItemError(th, videoId)
                return ItemOutcome.Failed
            }

            // Transient and attempts left, but the run is over: nothing to retry into.
            // Skipped rather than failed -- the download did not fail on its own merits,
            // and settling it as Failed would leave a phantom failure that the error
            // banner counts and the Retry button re-downloads, for something the user
            // chose to stop.
            if (downloaderState.value !is State.DownloadingPlaylist) {
                Log.d(TAG, "downloadWithRetries: cancelled mid-attempt, skipping $videoId")
                updateTrack(videoId) { it.copy(status = TrackDownload.Status.Skipped) }
                return ItemOutcome.Skipped
            }

            val backoff = RETRY_BACKOFF_MS shl (attempt - 1)
            Log.w(
                TAG,
                "downloadWithRetries: $videoId attempt $attempt/$MAX_ATTEMPTS failed " +
                        "(${th.toReason()}), retrying in ${backoff}ms"
            )
            updateTrack(videoId) {
                it.copy(
                    status = TrackDownload.Status.Retrying(
                        // The running total, matching what the Failed row will say if this
                        // item ends up settling there -- a row that reports "attempt 2"
                        // and then "after 5 attempts" is just confusing.
                        attempt = priorAttempts + attempt, reason = th.toReason()
                    )
                )
            }
            // Waits outside the permit, so a backing-off item does not idle a download
            // slot -- three of them at once would otherwise stop the run dead.
            delay(backoff)
            attempt++
        }
    }

    /**
     * Downloads one video, publishing its progress into [mutableQueue] for as long as it
     * runs. Safe to call from several coroutines at once: the entry is keyed by [videoId],
     * so concurrent items report side by side instead of overwriting one shared slot.
     *
     * The row is left in place on the way out rather than removed -- the caller settles it
     * as Done or Failed, and it stays on the queue screen as the record of the run.
     */
    @CheckResult
    private fun downloadVideo(
        videoId: String,
        title: String,
        preferences: DownloadUtil.DownloadPreferences,
        position: TrackPosition?,
    ): Result<List<String>> {
        updateTrack(videoId) { it.copy(status = TrackDownload.Status.Downloading()) }
        // Unique per launch, not per video.
        //
        // The wrapper keys its process map on this and throws outright on a duplicate, and
        // it is only guaranteed to have evicted the previous entry once that process has
        // fully exited. A retry re-launches the same video seconds after its last attempt
        // died, so a lingering entry would fail the new attempt with an internal error --
        // which is not in [TRANSIENT_FAILURE_PATTERNS], so the item would settle as
        // permanently failed and the retry would have converted a network blip into a hard
        // failure. The counter makes the collision impossible rather than unlikely.
        val taskId = "$videoId:${preferences.hashCode()}:${downloadCounter.getAndIncrement()}"
        Log.d(TAG, "downloadVideo: $videoId $title")

        return DownloadUtil.downloadVideoById(
            videoId = videoId,
            downloadPreferences = preferences,
            taskId = taskId,
            album = position?.album,
            trackNumber = position?.trackNumber,
        ) { progress, _, line ->
            // Per-item progress goes to the shared service notification counter, not to
            // a notification of its own, so a sync doesn't spam one per video.
            updateTrack(videoId) { track ->
                // Guarded: a callback arriving after the item was settled must not drag
                // the row back into Downloading.
                if (track.status is TrackDownload.Status.Downloading) {
                    track.copy(status = TrackDownload.Status.Downloading(progress, line))
                } else track
            }
        }
    }

    /**
     * Ends the run: clears the ongoing notification (leaving a summary when anything
     * happened) and returns to Idle, which unbinds the foreground service.
     */
    private fun finishProcessing(
        downloaded: Int = 0,
        deleted: Int = 0,
        failed: Int = 0,
        cancelled: Boolean = false,
        error: String? = null,
        heldDeletions: Set<String> = emptySet(),
        silent: Boolean = false,
    ) {
        // No early return on a non-running state: a cancelled sync reaches here in
        // [State.Draining], with the ongoing notification still posted. Both steps below
        // are idempotent, so running them twice is harmless. The [updateState] at the end
        // is what releases the claim the draining run was still holding.
        NotificationUtil.finishPlaylistNotification(
            downloaded, deleted, failed, cancelled, error, heldDeletions.size
        )
        // Said once, whatever the outcome. The summary card covers the app, but a sync
        // started from the launcher shortcut never shows it, and the run would otherwise
        // finish in complete silence. A scheduled run is the exception: it has the
        // completion notification just below, and nobody is waiting on a toast for work
        // they did not start.
        if (!silent) {
            ToastUtil.showToast(
                syncOutcomeText(
                    downloaded, deleted, failed, cancelled, error, heldDeletions.size
                )
            )
        }
        // A finished run leaves only what still needs attention.
        retainFailedTracks()
        // Publish the outcome for the summary card. This is the in-app replacement for the
        // completion toast, which was the only sign a sync had ever finished.
        mutableSyncResult.update {
            SyncResult(downloaded, deleted, cancelled, failed, error, heldDeletions)
        }
        updateState(State.Idle)
        // The player's track list and order come from the folder and the tags this run
        // may have just changed. Reloading also groups any new tracks into pieces.
        PlayerLibrary.reloadAsync()
        // Deliberately not clearing the error state: any item that failed during the run
        // is the one thing worth showing once it ends. Clearing here wiped the banner
        // before it could render. The next sync clears it on the way in instead.
    }

    /**
     * One sentence describing how the run ended, for the completion toast.
     *
     * Deliberately mirrors the summary card's cases: an abort, a cancellation, a run that
     * changed something, and a genuine no-op are four different outcomes, and collapsing
     * any of them into "already synced" is what made the old toast lie.
     */
    private fun syncOutcomeText(
        downloaded: Int,
        deleted: Int,
        failed: Int,
        cancelled: Boolean,
        error: String?,
        held: Int,
    ): String {
        if (error != null) return error
        if (held > 0) {
            return context.getString(R.string.sync_result_held) + ": " +
                    context.getString(R.string.sync_held_deletions, held)
        }

        val parts = listOfNotNull(
            downloaded.takeIf { it > 0 }?.let { context.getString(R.string.sync_downloaded, it) },
            deleted.takeIf { it > 0 }?.let { context.getString(R.string.sync_deleted, it) },
            failed.takeIf { it > 0 }
                ?.let { context.getString(R.string.sync_result_failed_count, it) },
        ).joinToString(", ")

        val prefix = when {
            cancelled -> context.getString(R.string.sync_result_cancelled)
            parts.isEmpty() -> return context.getString(R.string.sync_result_up_to_date)
            else -> context.getString(R.string.sync_complete)
        }
        return if (parts.isEmpty()) prefix else "$prefix: $parts"
    }

    /**
     * Drops every row the run settled successfully, keeping only the failures.
     *
     * A finished sync has nothing to say about the tracks that worked -- the summary card
     * already gives the count, and a list of them is just the queue screen refusing to
     * empty. What does not survive a toast is *why* something failed, so those rows stay
     * until the next sync clears them.
     *
     * Cancelled and still-unstarted items go too: cancelling was deliberate, and an item
     * that never ran is not a problem to report. Anything left mid-flight is swept up here
     * as well -- the normal path settles every item, but a throw out of the sync body skips
     * the download loop entirely, and a row frozen mid-download would otherwise read as
     * live work on a screen the run has already left.
     */
    private fun retainFailedTracks() {
        mutableQueue.update { tracks ->
            tracks.filterValues { it.status is TrackDownload.Status.Failed }
        }
    }

    /**
     * Records a failure for one playlist item. The sync keeps going: one unavailable
     * video should not abandon the rest of the run.
     */
    private fun reportItemError(th: Throwable, url: String?) {
        if (th is YoutubeDL.CanceledException) return
        th.printStackTrace()
        // No toast per failure. Items download several at a time and a bad playlist can
        // fail dozens of them, which queued dozens of identical toasts that then outlived
        // the run they described. The banner below holds the latest reason, the summary
        // card carries the count, and the queue screen keeps every one of them with its
        // own message.

        mutableErrorState.update {
            ErrorState.DownloadError(url.toString(), th.message.toString())
        }
    }
}
