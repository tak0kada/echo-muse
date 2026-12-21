package jp.nuits.echomuse.device

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Saves captures in MediaStore and keeps only the newest few of each kind. */
internal object CaptureStorage {
    private const val TAG = "EchoMuse"
    private const val MAX_SAVED_PHOTOS = 20
    private const val MAX_SAVED_VIDEOS = 5
    // pruneCaptures finds captures by this prefix.
    private const val CAPTURE_PREFIX = "echomuse-"

    data class SavedFile(val uri: String, val path: String)

    fun savePhoto(ctx: Context, jpeg: ByteArray): SavedFile =
        save(
            ctx,
            "jpg",
            "image/jpeg",
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "${Environment.DIRECTORY_PICTURES}/EchoMuse",
            MAX_SAVED_PHOTOS,
        ) { it.write(jpeg) } ?: throw CaptureException("storage_failed", "could not save the photo to Pictures/EchoMuse")

    fun saveVideo(ctx: Context, mp4: File): SavedFile =
        save(
            ctx,
            "mp4",
            "video/mp4",
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            "${Environment.DIRECTORY_MOVIES}/EchoMuse",
            MAX_SAVED_VIDEOS,
        ) { out -> mp4.inputStream().use { it.copyTo(out) } }
            ?: throw CaptureException("storage_failed", "could not save the video to Movies/EchoMuse")

    /** Saves one capture and prunes old ones beyond [keep]. Returns null if it could not be saved. */
    @Suppress("DEPRECATION")
    private fun save(
        ctx: Context,
        extension: String,
        mime: String,
        collection: Uri,
        relativePath: String,
        keep: Int,
        write: (OutputStream) -> Unit,
    ): SavedFile? {
        val name = "$CAPTURE_PREFIX${System.currentTimeMillis()}.$extension"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(collection, values) ?: return null
        return try {
            ctx.contentResolver.openOutputStream(uri)?.use(write)
                ?: throw IOException("openOutputStream returned null")
            markComplete(ctx, uri)
            pruneCaptures(ctx, collection, keep)
            SavedFile(uri.toString(), File(Environment.getExternalStorageDirectory(), "$relativePath/$name").absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "Could not save capture ($mime)", e)
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            null
        }
    }

    private fun markComplete(ctx: Context, uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, values, null, null)
    }

    private fun pruneCaptures(ctx: Context, collection: Uri, keep: Int) {
        runCatching {
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("$CAPTURE_PREFIX%")
            val ids = mutableListOf<Long>()
            ctx.contentResolver.query(
                collection,
                projection,
                selection,
                args,
                "${MediaStore.MediaColumns.DATE_ADDED} ASC",
            )?.use { cursor ->
                while (cursor.moveToNext()) ids.add(cursor.getLong(0))
            }
            for (id in captureIdsToPrune(ids, keep)) {
                val uri = ContentUris.withAppendedId(collection, id)
                ctx.contentResolver.delete(uri, null, null)
            }
        }.onFailure { Log.w(TAG, "Could not prune old captures", it) }
    }
}
