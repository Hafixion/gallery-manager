package app.gallerymanager

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File

/**
 * Originals are kept 30 days, then deleted (user decision). First choice is Android's own MediaStore trash;
 * if the system ignores that (it did on this phone: row stays is_trashed=0), the original is copied byte-for-byte
 * into the app's private trash folder, size-checked, and only then removed from the gallery.
 */
object Trash {
    const val DAYS = 30L

    private fun dir(ctx: Context) = File(ctx.filesDir, "trash").apply { mkdirs() }

    /** Originals waiting for the batch delete request (copied to app trash already). */
    val pending = java.util.Collections.synchronizedList(mutableListOf<android.net.Uri>())

    /**
     * Copies the original into app trash (size-checked) and queues it for deletion. Android forbids direct delete of
     * files owned by other apps (RecoverableSecurityException); with Media management access the batch
     * MediaStore.createDeleteRequest runs without a prompt, so the caller launches [deleteRequest] once per batch.
     */
    fun discard(ctx: Context, item: Item): String {
        val cr = ctx.contentResolver
        val f = File(dir(ctx), "${item.id}_${item.name}")
        try {
            val src = cr.openInputStream(MediaStore.setRequireOriginal(item.uri)) ?: return "original NOT removed (cannot read)"
            src.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
            if (f.length() != item.size) { f.delete(); return "original NOT removed (copy size mismatch)" }
            File(dir(ctx), "${item.id}_${item.name}.json").writeText(JSONObject().apply {
                put("name", item.name); put("path", item.path); put("mime", item.mime); put("size", item.size)
                put("dateTaken", item.dateTaken); put("favorite", item.favorite)
                put("deleteAfter", System.currentTimeMillis() + DAYS * 86400_000L)
            }.toString())
            pending.add(item.uri)
            return "copied to app trash, delete queued"
        } catch (e: Exception) {
            f.delete()
            android.util.Log.w("GMTrash", "app trash failed", e)
            return "original NOT removed (${e.javaClass.simpleName}: ${e.message})"
        }
    }

    /** One batch delete request for everything queued; null if nothing queued. */
    fun deleteRequest(ctx: Context): android.content.IntentSender? {
        val l = synchronized(pending) { pending.toList().also { pending.clear() } }
        if (l.isEmpty()) return null
        return MediaStore.createDeleteRequest(ctx.contentResolver, l).intentSender
    }

    /** Deletes app-trash entries older than 30 days. */
    fun purge(ctx: Context): Int {
        var n = 0
        dir(ctx).listFiles { x -> x.name.endsWith(".json") }?.forEach { m ->
            val after = JSONObject(m.readText()).optLong("deleteAfter")
            if (after in 1..System.currentTimeMillis()) {
                File(m.path.removeSuffix(".json")).delete(); m.delete(); n++
            }
        }
        return n
    }

    data class Entry(
        val file: File, val meta: File, val name: String, val path: String, val mime: String, val size: Long,
        val dateTaken: Long, val favorite: Boolean, val deleteAfter: Long, val origId: Long,
    ) { val daysLeft: Int get() = maxOf(0, ((deleteAfter - System.currentTimeMillis()) / 86400_000L).toInt()) }

    fun list(ctx: Context): List<Entry> = (dir(ctx).listFiles { x -> x.name.endsWith(".json") } ?: emptyArray()).mapNotNull { m ->
        try {
            val j = JSONObject(m.readText()); val f = File(m.path.removeSuffix(".json"))
            if (!f.exists()) return@mapNotNull null
            Entry(f, m, j.getString("name"), j.getString("path"), j.getString("mime"), j.getLong("size"),
                j.optLong("dateTaken"), j.optBoolean("favorite"), j.optLong("deleteAfter"), m.name.substringBefore('_').toLongOrNull() ?: -1)
        } catch (e: Exception) { null }
    }.sortedByDescending { it.deleteAfter }

    /** Puts the original back (same folder, date, favorite) and removes the compressed copy made from it. */
    fun restore(ctx: Context, e: Entry): Boolean {
        val cr = ctx.contentResolver
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, e.name)
                put(MediaStore.MediaColumns.MIME_TYPE, e.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, e.path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (e.dateTaken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, e.dateTaken)
            }
            val uri = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) ?: return false
            cr.openOutputStream(uri)!!.use { o -> e.file.inputStream().use { it.copyTo(o) } }
            cr.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0); if (e.favorite) put(MediaStore.MediaColumns.IS_FAVORITE, 1)
            }, null, null)
            val ok = cr.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { it.moveToFirst() && it.getLong(0) == e.size } ?: false
            if (!ok) { cr.delete(uri, null, null); return false }
            History.all(ctx).lastOrNull { it.origId == e.origId }?.let { try { cr.delete(android.net.Uri.parse(it.newUri), null, null) } catch (x: Exception) {} }
            e.file.delete(); e.meta.delete(); true
        } catch (x: Exception) { false }
    }

    fun emptyAll(ctx: Context) { list(ctx).forEach { it.file.delete(); it.meta.delete() } }
}
