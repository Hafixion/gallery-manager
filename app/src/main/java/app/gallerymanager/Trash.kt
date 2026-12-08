package app.gallerymanager

import android.content.ContentValues
import android.content.Context
import android.net.Uri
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

    /** One original waiting for the batch delete, plus the compressed row that replaces it (renamed to [rename] after). */
    data class Pend(val orig: String, val new: String?, val rename: String?)

    private fun pendFile(ctx: Context) = File(ctx.filesDir, "pending.jsonl")

    @Synchronized fun pending(ctx: Context): List<Pend> = try {
        pendFile(ctx).readLines().mapNotNull { l -> try {
            JSONObject(l).let { Pend(it.getString("orig"), it.optString("new").ifEmpty { null }, it.optString("rename").ifEmpty { null }) }
        } catch (e: Exception) { null } }
    } catch (e: Exception) { emptyList() }

    @Synchronized private fun savePending(ctx: Context, l: List<Pend>) {
        pendFile(ctx).writeText(l.joinToString("") { JSONObject().apply {
            put("orig", it.orig); put("new", it.new ?: ""); put("rename", it.rename ?: "") }.toString() + "\n" })
    }

    private fun freeBytes(ctx: Context) = android.os.StatFs(ctx.filesDir.path).availableBytes

    /**
     * Copies the original into app trash (size-checked) and queues it for deletion. Android forbids direct delete of
     * files owned by other apps (RecoverableSecurityException); with Media management access the batch
     * MediaStore.createDeleteRequest runs without a prompt, so the caller launches [deleteRequest] once per batch.
     */
    fun discard(ctx: Context, item: Item, newUri: Uri? = null, rename: String? = null): String {
        val cr = ctx.contentResolver
        val f = File(dir(ctx), "${item.id}_${item.name}")
        if (freeBytes(ctx) < item.size * 3 / 2 + (200L shl 20)) return "original NOT removed (not enough free space for trash copy)"
        try {
            val src = cr.openInputStream(MediaStore.setRequireOriginal(item.uri)) ?: return "original NOT removed (cannot read)"
            src.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
            if (f.length() != item.size) { f.delete(); return "original NOT removed (copy size mismatch)" }
            File(dir(ctx), "${item.id}_${item.name}.json").writeText(JSONObject().apply {
                put("name", item.name); put("path", item.path); put("mime", item.mime); put("size", item.size)
                put("dateTaken", item.dateTaken); put("favorite", item.favorite)
                put("deleteAfter", System.currentTimeMillis() + DAYS * 86400_000L)
            }.toString())
            synchronized(this) { savePending(ctx, pending(ctx) + Pend(item.uri.toString(), newUri?.toString(), rename)) }
            return "copied to app trash, delete queued"
        } catch (e: Exception) {
            f.delete()
            android.util.Log.w("GMTrash", "app trash failed", e)
            return "original NOT removed (${e.javaClass.simpleName}: ${e.message})"
        }
    }

    /** One batch delete request for every queued original that still exists; null if nothing to do. */
    fun deleteRequest(ctx: Context): android.content.IntentSender? {
        val uris = pending(ctx).map { Uri.parse(it.orig) }.filter { exists(ctx, it) }.take(200)   // keep each request small
        if (uris.isEmpty()) { finishPending(ctx); return null }
        return MediaStore.createDeleteRequest(ctx.contentResolver, uris).intentSender
    }

    private fun exists(ctx: Context, u: Uri) = try {
        ctx.contentResolver.query(u, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.moveToFirst() } ?: false
    } catch (e: Exception) { false }

    /** After the delete: give the compressed copies their original names, drop finished entries. */
    @Synchronized fun finishPending(ctx: Context) {
        val keep = ArrayList<Pend>()
        for (p in pending(ctx)) {
            if (exists(ctx, Uri.parse(p.orig))) { keep += p; continue }
            if (p.new != null && p.rename != null) try {
                ctx.contentResolver.update(Uri.parse(p.new), ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, p.rename) }, null, null)
            } catch (e: Exception) { android.util.Log.w("GMTrash", "rename failed", e) }
        }
        savePending(ctx, keep)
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
            History.all(ctx).lastOrNull { it.origId == e.origId }?.let { try { cr.delete(android.net.Uri.parse(it.newUri), null, null) } catch (x: Exception) {} }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, e.name)
                put(MediaStore.MediaColumns.MIME_TYPE, e.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, e.path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (e.dateTaken > 0) put(MediaStore.MediaColumns.DATE_TAKEN, e.dateTaken)
            }
            val vol = if (e.mime.startsWith("video")) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = cr.insert(vol, values) ?: return false
            cr.openOutputStream(uri)!!.use { o -> e.file.inputStream().use { it.copyTo(o) } }
            cr.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0); if (e.favorite) put(MediaStore.MediaColumns.IS_FAVORITE, 1)
            }, null, null)
            val ok = cr.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { it.moveToFirst() && it.getLong(0) == e.size } ?: false
            if (!ok) { cr.delete(uri, null, null); return false }
            e.file.delete(); e.meta.delete(); true
        } catch (x: Exception) { false }
    }

    fun emptyAll(ctx: Context) { list(ctx).forEach { it.file.delete(); it.meta.delete() } }
}
