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

    /** Returns a short note saying where the original went. */
    fun discard(ctx: Context, item: Item): String {
        val cr = ctx.contentResolver
        try {
            val n = cr.update(item.uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }, null, null)
            val trashed = cr.query(item.uri, arrayOf(MediaStore.MediaColumns.IS_TRASHED), android.os.Bundle().apply {
                putInt("android:query-arg-match-trashed", 1) }, null)?.use { it.moveToFirst() && it.getInt(0) == 1 } ?: false
            if (n > 0 && trashed) return "original in system trash"
        } catch (e: Exception) { android.util.Log.w("GMTrash", "system trash failed", e) }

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
            val d = cr.delete(item.uri, null, null)
            return if (d > 0) "original in app trash (30 days)" else "copied to app trash but gallery delete removed $d rows"
        } catch (e: Exception) {
            f.delete()
            android.util.Log.w("GMTrash", "app trash failed", e); return "original NOT removed (${e.javaClass.simpleName}: ${e.message})"
        }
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
