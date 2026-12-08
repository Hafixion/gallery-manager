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
}
