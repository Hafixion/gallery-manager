package app.gallerymanager

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class Update(val build: Int, val name: String, val apkUrl: String)

object Updater {
    private const val API = "https://api.github.com/repos/Hafixion/gallery-manager/releases/latest"

    /** Newest published build, or null if none/unreachable. Release tag is "build-<n>". */
    fun latest(): Update? = try {
        val c = URL(API).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        val j = JSONObject(c.inputStream.bufferedReader().readText())
        val build = j.getString("tag_name").removePrefix("build-").toInt()
        val assets = j.getJSONArray("assets")
        var url: String? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.getString("name").endsWith(".apk")) url = a.getString("browser_download_url")
        }
        if (url == null) null else Update(build, j.optString("name"), url)
    } catch (e: Exception) { null }
}
