package app.gallerymanager

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

/** One row of MediaStore (images or videos). */
data class Item(
    val id: Long, val uri: Uri, val isVideo: Boolean, val path: String, val name: String,
    val size: Long, val mime: String, val favorite: Boolean, val dateTaken: Long, val durationMs: Long = 0,
)

data class FolderStat(val path: String, val photos: Int, val videos: Int, val bytes: Long)

object MediaScanner {
    const val AUTO_SCOPE = "DCIM/Camera/"   // automatic work only here (user decision)
    const val TEST_SCOPE = "Pictures/GM-Test/"
    const val VIDEO_TEST_SCOPE = "Movies/GM-Test/"

    /** Folders never touched (same exclusions as the overnight run). */
    private val EXCLUDED = listOf("whatsapp", ".thumbnails", ".trash")

    private val VARIANT = Regex(".*_(low|mid|high)\\.mp4")
    /** Files the Test lab works on: photos in GM-Test, videos in Movies/GM-Test (not its own outputs). */
    fun isTest(i: Item) = if (i.isVideo) i.path == VIDEO_TEST_SCOPE && !VARIANT.matches(i.name) else i.path == TEST_SCOPE

    fun excluded(path: String): Boolean = EXCLUDED.any { path.contains(it, ignoreCase = true) }

    fun scan(ctx: Context): List<Item> {
        val out = ArrayList<Item>()
        for (video in listOf(false, true)) {
            val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val cols = arrayOf(
                MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_FAVORITE,
                MediaStore.MediaColumns.DATE_TAKEN,
            ) + (if (video) arrayOf(MediaStore.Video.VideoColumns.DURATION) else emptyArray())
            ctx.contentResolver.query(base, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val path = c.getString(1) ?: ""
                    if (excluded(path)) continue
                    out += Item(
                        c.getLong(0), ContentUris.withAppendedId(base, c.getLong(0)), video, path,
                        c.getString(2) ?: "", c.getLong(3), c.getString(4) ?: "", c.getInt(5) == 1, c.getLong(6), if (video) c.getLong(7) else 0,
                    )
                }
            }
        }
        return out
    }

    fun folders(items: List<Item>): List<FolderStat> =
        items.groupBy { it.path }.map { (p, l) ->
            FolderStat(p, l.count { !it.isVideo }, l.count { it.isVideo }, l.sumOf { it.size })
        }.sortedByDescending { it.bytes }
}
