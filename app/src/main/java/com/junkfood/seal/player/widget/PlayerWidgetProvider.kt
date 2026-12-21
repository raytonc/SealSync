package com.junkfood.seal.player.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import com.junkfood.seal.App
import com.junkfood.seal.MainActivity
import com.junkfood.seal.R
import com.junkfood.seal.player.Artwork
import com.junkfood.seal.player.NowPlaying
import com.junkfood.seal.player.PlayerLibrary
import com.junkfood.seal.player.formatDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The home-screen player: what is playing, transport controls, and the library as one
 * scrollable list with each multi-part piece collapsed to a single row.
 *
 * The list itself comes from [PlayerWidgetService]. Every tap goes to
 * [PlayerWidgetReceiver], which is not exported, so no other app can drive playback
 * through it.
 */
class PlayerWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { update(context, manager, it) }
        refreshArt(context, manager, ids)
        @Suppress("DEPRECATION")
        manager.notifyAppWidgetViewDataChanged(ids, R.id.widget_list)
    }

    /** A resize can cross [COMPACT_BELOW_DP], so the widget is rebuilt in its new layout. */
    override fun onAppWidgetOptionsChanged(
        context: Context, manager: AppWidgetManager, widgetId: Int, newOptions: Bundle,
    ) {
        update(context, manager, widgetId)
        @Suppress("DEPRECATION")
        manager.notifyAppWidgetViewDataChanged(widgetId, R.id.widget_list)
        refreshArt(context, manager, intArrayOf(widgetId))
    }

    companion object {

        /**
         * Below this height (dp, as placed in portrait) the widget uses its compact layouts.
         * On a Pixel 9a a 2-row widget is about 200dp and a 3-row one about 300dp; at those
         * heights the top bar left the list one to three rows, so the compact layout drops it
         * for a side panel of controls.
         */
        private const val COMPACT_BELOW_DP = 360

        /** Whether this widget is short enough for [R.layout.widget_player_compact]. */
        fun isCompact(context: Context, widgetId: Int): Boolean {
            val height = AppWidgetManager.getInstance(context).getAppWidgetOptions(widgetId)
                .getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
            // 0 before the launcher has reported a size.
            return height in 1 until COMPACT_BELOW_DP
        }

        private fun layout(compact: Boolean): Int =
            if (compact) R.layout.widget_player_compact else R.layout.widget_player

        /**
         * Rebuilds every placed widget from scratch, click handlers included.
         *
         * Force-stopping the app cancels every PendingIntent it owns, which leaves the
         * widget drawn but dead to taps until something sends new ones. Called on every
         * process start, so opening the app is enough to bring it back.
         */
        fun rebind(context: Context) {
            val ids = ids(context)
            if (ids.isEmpty()) return
            val manager = AppWidgetManager.getInstance(context)
            ids.forEach { update(context, manager, it) }
            @Suppress("DEPRECATION")
            manager.notifyAppWidgetViewDataChanged(ids, R.id.widget_list)
            refreshArt(context, manager, ids)
        }

        /**
         * Sends the full widget. The header goes first because the full update waits for the
         * list to load, and a reload in the meantime must find live tap handlers.
         */
        private fun update(context: Context, manager: AppWidgetManager, widgetId: Int) {
            manager.partiallyUpdateAppWidget(widgetId, header(context, isCompact(context, widgetId)))
            manager.updateAppWidget(widgetId, build(context, widgetId))
        }

        fun ids(context: Context): IntArray =
            AppWidgetManager.getInstance(context)
                .getAppWidgetIds(ComponentName(context, PlayerWidgetProvider::class.java))

        /**
         * Redraws every placed widget. [listChanged] also reloads the list; leave it off
         * for a play/pause, which only changes the header.
         */
        fun refresh(context: Context, listChanged: Boolean = true) {
            val ids = ids(context)
            if (ids.isEmpty()) return
            val manager = AppWidgetManager.getInstance(context)
            ids.forEach { manager.partiallyUpdateAppWidget(it, header(context, isCompact(context, it))) }
            refreshArt(context, manager, ids)
            // The list keeps its scroll position. It used to jump to the playing row, but
            // that row's position was read before the list had redrawn, so it landed
            // somewhere unrelated, and a tap is made on a row already on screen anyway.
            if (listChanged) {
                @Suppress("DEPRECATION")
                manager.notifyAppWidgetViewDataChanged(ids, R.id.widget_list)
            }
        }

        /** Loads the header's artwork off the main thread, then patches it in. */
        private fun refreshArt(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val uri = PlayerLibrary.state.value.track(NowPlaying.status.value.videoId)?.uri
            App.applicationScope.launch(Dispatchers.IO) {
                val px = dp(context, 48)
                val art = uri?.let { Artwork.load(context, it, px, dp(context, 10).toFloat()) }
                ids.forEach {
                    val views = RemoteViews(context.packageName, layout(isCompact(context, it)))
                    if (art == null) {
                        views.setViewVisibility(R.id.widget_art, View.GONE)
                    } else {
                        views.setImageViewBitmap(R.id.widget_art, art)
                        views.setViewVisibility(R.id.widget_art, View.VISIBLE)
                    }
                    manager.partiallyUpdateAppWidget(it, views)
                }
            }
        }

        private fun dp(context: Context, value: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics
        ).toInt()

        private fun build(context: Context, widgetId: Int): RemoteViews {
            val compact = isCompact(context, widgetId)
            val views = header(context, compact)

            val serviceIntent = Intent(context, PlayerWidgetService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                // Makes each widget's intent distinct, so the system keeps one factory each.
                data = Uri.parse(toUri(Intent.URI_INTENT_SCHEME))
            }
            @Suppress("DEPRECATION")
            views.setRemoteAdapter(R.id.widget_list, serviceIntent)
            views.setEmptyView(R.id.widget_list, R.id.widget_empty)
            return views
        }

        /**
         * Attaches every tap handler. Part of each header update, not just the full one:
         * reloading the list makes Android read back the widget it has stored and later
         * write that whole copy again, so a reload that overlaps [rebind] would otherwise
         * restore handlers a force-stop had cancelled, leaving the widget dead to taps.
         */
        private fun bindTaps(context: Context, views: RemoteViews, compact: Boolean) {
            // Mutable because each row fills in which piece or track it is.
            views.setPendingIntentTemplate(
                R.id.widget_list,
                PendingIntent.getBroadcast(
                    context, 0,
                    Intent(context, PlayerWidgetReceiver::class.java)
                        .setAction(PlayerWidgetReceiver.ACTION_ROW),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
            )
            views.setOnClickPendingIntent(R.id.widget_previous, action(context, PlayerWidgetReceiver.ACTION_PREVIOUS))
            views.setOnClickPendingIntent(R.id.widget_play_pause, action(context, PlayerWidgetReceiver.ACTION_TOGGLE))
            views.setOnClickPendingIntent(R.id.widget_next, action(context, PlayerWidgetReceiver.ACTION_NEXT))
            // The compact layout has no progress bar to seek on.
            if (!compact) SEEK_ZONES.forEachIndexed { i, zone ->
                // Each zone seeks to its own centre, so the last one is just short of the end
                // rather than at it, which would skip straight to the next track.
                val fraction = (i + 0.5f) / SEEK_ZONES.size
                views.setOnClickPendingIntent(
                    zone,
                    PendingIntent.getBroadcast(
                        context, SEEK_REQUEST_BASE + i,
                        Intent(context, PlayerWidgetReceiver::class.java)
                            .setAction(PlayerWidgetReceiver.ACTION_SEEK)
                            .putExtra(PlayerWidgetReceiver.EXTRA_FRACTION, fraction),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                )
            }
            views.setOnClickPendingIntent(
                R.id.widget_now_playing,
                PendingIntent.getActivity(
                    context, 0,
                    Intent(context, MainActivity::class.java)
                        .setAction(MainActivity.ACTION_OPEN_PLAYER)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
        }

        private val SEEK_ZONES = intArrayOf(
            R.id.widget_seek_0, R.id.widget_seek_1, R.id.widget_seek_2, R.id.widget_seek_3,
            R.id.widget_seek_4, R.id.widget_seek_5, R.id.widget_seek_6, R.id.widget_seek_7,
            R.id.widget_seek_8, R.id.widget_seek_9, R.id.widget_seek_10, R.id.widget_seek_11,
            R.id.widget_seek_12, R.id.widget_seek_13, R.id.widget_seek_14, R.id.widget_seek_15,
            R.id.widget_seek_16, R.id.widget_seek_17, R.id.widget_seek_18, R.id.widget_seek_19,
        )

        /** Request codes for the seek zones, clear of the transport buttons' hash codes. */
        private const val SEEK_REQUEST_BASE = 1_000

        /**
         * Redraws only the progress bar and times, which change every few seconds. The
         * compact layout has neither.
         */
        fun refreshProgress(context: Context) {
            val ids = ids(context)
            if (ids.isEmpty()) return
            val status = NowPlaying.status.value
            val track = PlayerLibrary.state.value.track(status.videoId)
            val manager = AppWidgetManager.getInstance(context)
            ids.filterNot { isCompact(context, it) }.forEach {
                val views = RemoteViews(context.packageName, R.layout.widget_player)
                setProgress(views, status, track?.durationMs ?: 0L)
                manager.partiallyUpdateAppWidget(it, views)
            }
        }

        /**
         * The service reports a duration once the file is open; before that, and while the
         * service is not running, the duration read from the file's tags stands in.
         */
        private fun setProgress(views: RemoteViews, status: NowPlaying.Status, tagged: Long) {
            val duration = status.durationMs.takeIf { it > 0 } ?: tagged
            val position = status.positionMs.coerceIn(0L, duration.coerceAtLeast(0L))
            views.setTextViewText(R.id.widget_elapsed, formatDuration(position))
            views.setTextViewText(R.id.widget_duration, formatDuration(duration))
            views.setProgressBar(
                R.id.widget_progress, 1000,
                if (duration > 0) (position * 1000 / duration).toInt() else 0,
                false,
            )
        }

        /** The now-playing text, the progress, the play/pause icon and the tap handlers. */
        private fun header(context: Context, compact: Boolean): RemoteViews {
            val views = RemoteViews(context.packageName, layout(compact))
            val status = NowPlaying.status.value
            val library = PlayerLibrary.state.value
            val track = library.track(status.videoId)
            val piece = library.pieceOf(status.videoId)

            if (compact) {
                // No now-playing text or progress bar in the side panel.
            } else if (track == null) {
                views.setTextViewText(R.id.widget_title, context.getString(R.string.player_nothing_playing))
                views.setTextViewText(R.id.widget_subtitle, "")
            } else if (piece == null || piece.isSingle) {
                views.setTextViewText(R.id.widget_title, track.title)
                views.setTextViewText(R.id.widget_subtitle, track.artist)
            } else {
                val position = piece.tracks.indexOfFirst { it.videoId == track.videoId }
                views.setTextViewText(R.id.widget_title, piece.partLabels[position])
                views.setTextViewText(
                    R.id.widget_subtitle,
                    listOf(piece.title, piece.performer).filter { it.isNotBlank() }.joinToString(" · ")
                )
            }

            if (!compact) setProgress(views, status, track?.durationMs ?: 0L)
            views.setImageViewResource(
                R.id.widget_play_pause,
                if (status.isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
            )
            views.setContentDescription(
                R.id.widget_play_pause,
                context.getString(if (status.isPlaying) R.string.player_pause else R.string.player_play)
            )
            bindTaps(context, views, compact)
            return views
        }

        private fun action(context: Context, action: String): PendingIntent =
            PendingIntent.getBroadcast(
                context, action.hashCode(),
                Intent(context, PlayerWidgetReceiver::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
    }
}
