package com.junkfood.seal.player

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import com.junkfood.seal.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * The player's grouping and order as one [LibraryLayout] file, for use over adb:
 *
 * ```
 * adb shell content read --uri content://com.junkfood.seal.library/layout > layout.json
 * adb shell content write --uri content://com.junkfood.seal.library/layout < layout.json
 * ```
 *
 * A write is applied once the whole file has arrived. A bad file is logged and changes
 * nothing. The manifest limits this to callers holding DUMP.
 */
class LibraryProvider : ContentProvider() {

    private companion object {
        const val TAG = "LibraryProvider"
    }

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = File.createTempFile("layout", ".json", requireNotNull(context).cacheDir)
        if (mode == "r") {
            file.writeText(runBlocking { PlayerLibrary.exportLayout() })
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                // The open descriptor keeps the contents readable.
                .also { file.delete() }
        }
        return ParcelFileDescriptor.open(
            file, ParcelFileDescriptor.MODE_WRITE_ONLY, Handler(Looper.getMainLooper())
        ) { error ->
            App.applicationScope.launch(Dispatchers.IO) {
                runCatching {
                    error?.let { throw it }
                    PlayerLibrary.importLayout(file.readText())
                }.onFailure { Log.e(TAG, "layout not loaded: ${it.message}") }
                file.delete()
            }
        }
    }

    override fun getType(uri: Uri) = "application/json"
    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?,
    ) = 0
}
