package com.junkfood.seal

/**
 * Stops a sync from quietly deleting a large part of the library.
 *
 * A sync mirrors its playlists, so a slip on YouTube -- a playlist emptied, a run of tracks
 * removed by accident -- would otherwise take the files with it, on a scheduled run with
 * nobody watching. A few removals are normal upkeep; more than [MAX_UNASKED] is worth a
 * question first.
 */
object DeletionLimit {
    const val MAX_UNASKED = 10

    /**
     * The tracks to ask about before deleting [stale], or empty when the sync may go ahead.
     *
     * [approved] holds tracks the user already agreed to lose. They stay approved while
     * their files are still there, so one Android refuses to delete is not asked about on
     * every sync.
     */
    fun needsApproval(stale: Set<String>, approved: Set<String>): Set<String> =
        (stale - approved).takeIf { it.size > MAX_UNASKED }.orEmpty()
}
