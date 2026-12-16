package com.phlox.tvwebbrowser.adblock

import android.content.Context
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The ad blocker of the WebView engine. It's always on, with all the lists (the strongest setting of uBlock Origin
 * and more): uBlock filters (ads, badware, privacy, quick fixes, unbreak, resource abuse, cookie notices and other
 * annoyances), EasyList, EasyList Germany, EasyPrivacy, Peter Lowe's list and URLhaus.
 * The lists are in the app (assets/adblock/lists) and are updated from the internet every 4 days.
 */
object WebViewAdBlock {
    private const val TAG = "WebViewAdBlock"
    private const val UPDATE_INTERVAL_MS = 4L * 24 * 60 * 60 * 1000
    private const val PREFS = "adblock"
    private const val PREF_UPDATED = "lists_updated"

    private class FilterList(val name: String, val url: String, val hosts: Boolean = false)

    private val LISTS = listOf(
        FilterList("ubo-filters", "https://ublockorigin.github.io/uAssets/filters/filters.min.txt"),
        FilterList("ubo-badware", "https://ublockorigin.github.io/uAssets/filters/badware.min.txt"),
        FilterList("ubo-privacy", "https://ublockorigin.github.io/uAssets/filters/privacy.min.txt"),
        FilterList("ubo-quick-fixes", "https://ublockorigin.github.io/uAssets/filters/quick-fixes.min.txt"),
        FilterList("ubo-unbreak", "https://ublockorigin.github.io/uAssets/filters/unbreak.min.txt"),
        FilterList("ubo-resource-abuse", "https://ublockorigin.github.io/uAssets/filters/resource-abuse.txt"),
        FilterList("ubo-annoyances-cookies", "https://ublockorigin.github.io/uAssets/filters/annoyances-cookies.txt"),
        FilterList("ubo-annoyances-others", "https://ublockorigin.github.io/uAssets/filters/annoyances-others.txt"),
        FilterList("easylist", "https://easylist.to/easylist/easylist.txt"),
        FilterList("easylist-germany", "https://easylist.to/easylistgermany/easylistgermany.txt"),
        FilterList("easyprivacy", "https://easylist.to/easylist/easyprivacy.txt"),
        FilterList("peterlowe", "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext", hosts = true),
        FilterList("urlhaus", "https://malware-filter.gitlab.io/malware-filter/urlhaus-filter-agh-online.txt")
    )


    @Volatile var engine: FilterListParser.Engine? = null
        private set
    private val ready = CountDownLatch(1)
    @Volatile private var started = false
    @Volatile private var contentScriptText: String? = null

    //1x1 transparent GIF for blocked images
    private val EMPTY_GIF: ByteArray = Base64.decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", Base64.DEFAULT)

    fun start(context: Context) {
        synchronized(this) {
            if (started) return
            started = true
        }
        val appContext = context.applicationContext
        Thread({
            try {
                val t = System.currentTimeMillis()
                engine = build(appContext)
                Log.i(TAG, "ad blocker ready: ${engine?.network?.filterCount} network and " +
                        "${engine?.cosmetic?.filterCount} cosmetic filters in ${System.currentTimeMillis() - t} ms")
            } catch (e: Throwable) {
                Log.e(TAG, "can't load the filter lists", e)
            } finally {
                ready.countDown()
            }
            updateListsIfNeeded(appContext)
        }, "adblock-loader").apply { priority = Thread.NORM_PRIORITY }.start()
    }

    private fun awaitEngine(timeoutMs: Long): FilterListParser.Engine? {
        engine?.let { return it }
        try { ready.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { }
        return engine
    }

    // ---------------------------------------------------------------------------------------------- the lists

    private fun listsDir(context: Context) = File(context.filesDir, "adblock").apply { mkdirs() }

    private fun openList(context: Context, list: FilterList): BufferedReader? {
        val file = File(listsDir(context), list.name + ".txt")
        return try {
            if (file.exists() && file.length() > 0) file.bufferedReader()
            else BufferedReader(InputStreamReader(context.assets.open("adblock/lists/${list.name}.txt"), Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "no list ${list.name}", e)
            null
        }
    }

    private fun build(context: Context): FilterListParser.Engine =
        FilterListParser.build(LISTS.map { FilterListParser.ListSource(it.name, it.hosts) }) { name ->
            openList(context, LISTS.first { it.name == name })
        }

    private fun updateListsIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = prefs.getLong(PREF_UPDATED, 0)
        if (System.currentTimeMillis() - updated < UPDATE_INTERVAL_MS) return
        var changed = 0
        for (list in LISTS) {
            try {
                val conn = URL(list.url).openConnection() as HttpURLConnection
                conn.connectTimeout = 20000
                conn.readTimeout = 60000
                conn.instanceFollowRedirects = true
                if (conn.responseCode != 200) continue
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                //an error page isn't a filter list
                if (text.length < 1000 || text.trimStart().startsWith("<")) continue
                val tmp = File(listsDir(context), list.name + ".tmp")
                tmp.writeText(text)
                tmp.renameTo(File(listsDir(context), list.name + ".txt"))
                changed++
            } catch (e: Exception) {
                Log.w(TAG, "can't update ${list.name}", e)
            }
        }
        if (changed > 0) {
            prefs.edit().putLong(PREF_UPDATED, System.currentTimeMillis()).apply()
            try {
                engine = build(context)
                Log.i(TAG, "filter lists updated ($changed)")
            } catch (e: Throwable) {
                Log.e(TAG, "can't load the updated lists", e)
            }
        }
    }

    // ----------------------------------------------------------------------------------------------- requests

    private fun typeOf(request: WebResourceRequest): Int {
        if (request.isForMainFrame) return NetworkEngine.DOCUMENT
        val url = request.url
        val path = (url.path ?: "").lowercase()
        val scheme = url.scheme?.lowercase()
        if (scheme == "ws" || scheme == "wss") return NetworkEngine.WEBSOCKET
        val ext = path.substringAfterLast('/').substringAfterLast('.', "")
        when (ext) {
            "js", "mjs" -> return NetworkEngine.SCRIPT
            "css" -> return NetworkEngine.STYLESHEET
            "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif", "bmp" -> return NetworkEngine.IMAGE
            "woff", "woff2", "ttf", "otf", "eot" -> return NetworkEngine.FONT
            "mp4", "webm", "m3u8", "ts", "mp3", "m4a", "m4s", "mpd", "ogg" -> return NetworkEngine.MEDIA
        }
        val accept = request.requestHeaders?.entries?.firstOrNull { it.key.equals("Accept", true) }?.value ?: ""
        return when {
            accept.startsWith("text/html") -> NetworkEngine.SUBDOCUMENT
            accept.startsWith("text/css") -> NetworkEngine.STYLESHEET
            accept.startsWith("image/") -> NetworkEngine.IMAGE
            accept.startsWith("video/") || accept.startsWith("audio/") -> NetworkEngine.MEDIA
            else -> NetworkEngine.UNKNOWN_RESOURCE
        }
    }

    /** the response for a blocked request, or null */
    fun interceptRequest(request: WebResourceRequest, pageUrl: String?, pageFlags: Int): WebResourceResponse? {
        val url = request.url.toString()
        if (!(url.startsWith("http:") || url.startsWith("https:") || url.startsWith("ws"))) return null
        val e = awaitEngine(4000) ?: return null
        val type = typeOf(request)
        val r = NetworkEngine.Request(url, type, if (type == NetworkEngine.DOCUMENT) url else pageUrl)
        if (!e.network.shouldBlock(r, type, pageFlags)) return null
        return when (type) {
            NetworkEngine.DOCUMENT -> WebResourceResponse("text/html", "utf-8", 200, "OK", emptyMap(),
                ByteArrayInputStream(blockedPage(r.host).toByteArray()))
            NetworkEngine.IMAGE -> WebResourceResponse("image/gif", null, 200, "OK", emptyMap(), ByteArrayInputStream(EMPTY_GIF))
            NetworkEngine.SCRIPT -> WebResourceResponse("text/javascript", "utf-8", 200, "OK", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            NetworkEngine.SUBDOCUMENT -> WebResourceResponse("text/html", "utf-8", 200, "OK", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            else -> WebResourceResponse("text/plain", "utf-8", 200, "OK", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
    }

    /** a main-frame navigation (link, redirect) to an ad or a malware site: the page stays where it is */
    fun isBlockedNavigation(url: String, pageUrl: String?): Boolean {
        val e = engine ?: return false
        val r = NetworkEngine.Request(url, NetworkEngine.DOCUMENT, url)
        if (e.network.shouldBlock(r, NetworkEngine.DOCUMENT, 0)) return true
        val pop = NetworkEngine.Request(url, NetworkEngine.POPUP, pageUrl)
        return e.network.shouldBlock(pop, NetworkEngine.POPUP, pageFlags(pageUrl))
    }

    /** a pop-up (new window) that is an ad */
    fun isBlockedPopup(url: String, openerUrl: String?, pageFlags: Int): Boolean {
        val e = engine ?: return false
        val r = NetworkEngine.Request(url, NetworkEngine.POPUP, openerUrl)
        if (e.network.shouldBlock(r, NetworkEngine.POPUP, pageFlags)) return true
        return r.thirdParty && e.network.isBlockedHost(r.host)
    }

    fun pageFlags(pageUrl: String?): Int {
        if (pageUrl == null) return 0
        return engine?.network?.pageFlags(pageUrl) ?: 0
    }

    private fun blockedPage(host: String) = """<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width">
        <style>body{font-family:sans-serif;background:#1e2122;color:#f8f9fa;display:flex;align-items:center;
        justify-content:center;height:90vh;text-align:center}button{font-size:1.2em;padding:.5em 1.5em;margin-top:1em}</style>
        </head><body><div><h2>&#128737; Blocked</h2><p>${host.replace("<", "")} is an ad or malware site.</p>
        <button onclick="history.back()">Back</button></div></body></html>"""

    fun contentScript(context: Context): String {
        contentScriptText?.let { return it }
        val text = context.assets.open("adblock/content.js").bufferedReader().use { it.readText() }
        contentScriptText = text
        return text
    }

    /** the content script's bridge (window.TVBroAdblock), in every frame */
    class JSInterface {
        @JavascriptInterface
        fun getPageData(url: String?, topUrl: String?): String {
            if (url == null || !url.startsWith("http")) return "null"
            val e = awaitEngine(3000) ?: return "null"
            var flags = e.network.pageFlags(url)
            if (topUrl != null && topUrl != url && topUrl.startsWith("http")) {
                flags = flags or (e.network.pageFlags(topUrl) and NetworkEngine.PAGE_ALLOW_ALL)
            }
            return e.cosmetic.pageData(url, topUrl, flags)
        }

        @JavascriptInterface
        fun getGenericCss(url: String?, keysJson: String?): String {
            if (url == null || keysJson == null) return ""
            val e = engine ?: return ""
            return e.cosmetic.genericCss(url, keysJson, e.network.pageFlags(url))
        }
    }
}
