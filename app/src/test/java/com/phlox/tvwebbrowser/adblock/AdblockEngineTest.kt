package com.phlox.tvwebbrowser.adblock

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/** The ad blocker with the real filter lists of the app */
class AdblockEngineTest {
    companion object {
        private lateinit var engine: FilterListParser.Engine
        private val NAMES = listOf("ubo-filters", "ubo-badware", "ubo-privacy", "ubo-quick-fixes", "ubo-unbreak",
            "ubo-resource-abuse", "ubo-annoyances-cookies", "ubo-annoyances-others", "easylist", "easylist-germany",
            "easyprivacy", "peterlowe", "urlhaus")

        @BeforeClass
        @JvmStatic
        fun load() {
            val dir = listOf(File("src/main/assets/adblock/lists"), File("app/src/main/assets/adblock/lists")).first { it.exists() }
            val t = System.currentTimeMillis()
            engine = FilterListParser.build(NAMES.map { FilterListParser.ListSource(it, it == "peterlowe") }) {
                File(dir, "$it.txt").bufferedReader()
            }
            println("loaded ${engine.network.filterCount} network, ${engine.cosmetic.filterCount} cosmetic filters " +
                    "in ${System.currentTimeMillis() - t} ms")
        }
    }

    private fun blocked(url: String, type: Int, page: String): Boolean {
        val r = NetworkEngine.Request(url, type, page)
        return engine.network.shouldBlock(r, type, engine.network.pageFlags(page))
    }

    @Test
    fun blocksAds() {
        val page = "https://www.example.com/article"
        assertTrue(blocked("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", NetworkEngine.SCRIPT, page))
        assertTrue(blocked("https://securepubads.g.doubleclick.net/tag/js/gpt.js", NetworkEngine.SCRIPT, page))
        assertTrue(blocked("https://www.google-analytics.com/analytics.js", NetworkEngine.SCRIPT, page))
        assertTrue(blocked("https://www.googletagmanager.com/gtag/js?id=G-XXXX", NetworkEngine.SCRIPT, page))
        assertTrue(blocked("https://c.amazon-adsystem.com/aax2/apstag.js", NetworkEngine.SCRIPT, page))
        assertTrue(blocked("https://cdn.taboola.com/libtrc/site/loader.js", NetworkEngine.SCRIPT, page))
        assertTrue(blocked("https://ad.doubleclick.net/ddm/adj/N123/B456", NetworkEngine.UNKNOWN_RESOURCE, page))
        assertTrue(blocked("https://www.example.com/ads/banners/top.gif", NetworkEngine.IMAGE, page))
    }

    @Test
    fun letsSitesWork() {
        val page = "https://aniworld.to/anime/stream/baki/staffel-4/episode-10"
        assertFalse(blocked("https://aniworld.to/anime/stream/baki/staffel-4/episode-10", NetworkEngine.DOCUMENT, page))
        assertFalse(blocked("https://aniworld.to/public/js/main.js", NetworkEngine.SCRIPT, page))
        assertFalse(blocked("https://voe.sx/e/abcdef123", NetworkEngine.SUBDOCUMENT, page))
        assertFalse(blocked("https://code.jquery.com/jquery-3.7.1.min.js", NetworkEngine.SCRIPT, page))
        assertFalse(blocked("https://www.google.com/search?q=baki", NetworkEngine.DOCUMENT, "https://www.google.com/"))
        assertFalse(blocked("https://www.youtube.com/watch?v=abc", NetworkEngine.DOCUMENT, "https://www.youtube.com/"))
        assertFalse(blocked("https://i.ytimg.com/vi/abc/hqdefault.jpg", NetworkEngine.IMAGE, "https://www.youtube.com/"))
        assertFalse(blocked("https://cdnjs.cloudflare.com/ajax/libs/hls.js/1.5.0/hls.min.js", NetworkEngine.SCRIPT, "https://voe.sx/e/x"))
        //the "prepare player" check of aniworld (Cloudflare Turnstile) and its scripts
        assertFalse(blocked("https://challenges.cloudflare.com/turnstile/v0/api.js", NetworkEngine.SCRIPT, page))
        assertFalse(blocked("https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b/turnstile/if/ov2/av0/rcv/abc", NetworkEngine.SUBDOCUMENT, page))
        assertFalse(blocked("https://aniworld.to/build/assets/episode-redirect-gate-CbJMfMvp.js", NetworkEngine.SCRIPT, page))
        assertFalse(blocked("https://aniworld.to/r?t=abc", NetworkEngine.SUBDOCUMENT, page))
        for (main in listOf("https://www.netflix.com/", "https://www.amazon.de/", "https://de.wikipedia.org/wiki/Baki",
                "https://www.reddit.com/", "https://www.twitch.tv/", "https://s.to/", "https://www.crunchyroll.com/de/")) {
            assertFalse(main, blocked(main, NetworkEngine.DOCUMENT, main))
        }
    }

    @Test
    fun cosmeticData() {
        val json = JSONObject(engine.cosmetic.pageData("https://www.spiegel.de/", null, 0))
        assertTrue(json.getString("css").isNotEmpty())
        val generic = engine.cosmetic.genericCss("https://www.example.com/", "[\".adsbygoogle\",\"#ad_banner\"]", 0)
        assertTrue(generic, generic.contains("adsbygoogle"))
        //streaming sites get the shield in the page and in the frames of the hosters
        val ani = JSONObject(engine.cosmetic.pageData("https://aniworld.to/anime/stream/baki", null, 0))
        assertTrue(ani.getJSONArray("scriptlets").toString().contains(StreamSiteShield.SHIELD_SCRIPTLET))
        val frame = JSONObject(engine.cosmetic.pageData("https://voe.sx/e/abc", "https://aniworld.to/", 0))
        assertTrue(frame.getJSONArray("scriptlets").toString().contains(StreamSiteShield.SHIELD_SCRIPTLET))
        val other = JSONObject(engine.cosmetic.pageData("https://www.wikipedia.org/", null, 0))
        assertFalse(other.getJSONArray("scriptlets").toString().contains(StreamSiteShield.SHIELD_SCRIPTLET))
    }

    @Test
    fun streamSiteShield() {
        val ep = "https://aniworld.to/anime/stream/baki/staffel-4/episode-10"
        assertTrue(StreamSiteShield.blocksNavigation(ep, "https://some-ad-network.xyz/click?id=1"))
        assertFalse(StreamSiteShield.blocksNavigation(ep, "https://aniworld.to/anime/stream/baki/staffel-4/episode-11"))
        assertFalse(StreamSiteShield.blocksNavigation(ep, "https://voe.sx/e/abc"))
        assertFalse(StreamSiteShield.blocksNavigation("https://www.wikipedia.org/", "https://www.example.com/"))
        assertTrue(StreamSiteShield.blocksPopup(ep, "https://ads.example.com/pop"))
        assertFalse(StreamSiteShield.blocksPopup(ep, "https://aniworld.to/redirect/123"))
    }

    @Test
    fun speed() {
        val urls = listOf("https://www.example.com/static/js/app.12345.js", "https://cdn.example.net/img/photo_1.jpg",
            "https://api.example.com/v2/items?page=3&sort=new", "https://fonts.gstatic.com/s/roboto/v30/x.woff2",
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js")
        for (name in listOf("blockUntokenized", "allowUntokenized", "pageFlagFilters")) {
            val f = NetworkEngine::class.java.getDeclaredField(name).apply { isAccessible = true }
            println("$name: ${(f.get(engine.network) as List<*>).size}")
        }
        val flags = engine.network.pageFlags("https://www.example.com/")
        val t = System.nanoTime()
        var n = 0
        repeat(4000) { i ->
            for (u in urls) {
                val r = NetworkEngine.Request(u + "&r=$i", NetworkEngine.UNKNOWN_RESOURCE, "https://www.example.com/")
                if (engine.network.shouldBlock(r, NetworkEngine.UNKNOWN_RESOURCE, flags)) n++
            }
        }
        val perRequestUs = (System.nanoTime() - t) / 1000.0 / (4000 * urls.size)
        println("match: $perRequestUs us per request")
        assertTrue(perRequestUs < 500)
    }

    @Test
    fun preprocessor() {
        assertTrue(Preprocessor.eval("env_chromium"))
        assertFalse(Preprocessor.eval("env_firefox"))
        assertTrue(Preprocessor.eval("!cap_html_filtering"))
        assertTrue(Preprocessor.eval("env_firefox || env_chromium"))
        assertFalse(Preprocessor.eval("env_chromium && !env_mobile"))
        assertTrue(Preprocessor.eval("(env_safari || env_chromium) && env_mobile"))
    }

    @Test
    fun domains() {
        assertEquals("example.co.uk", Domains.site("www.example.co.uk"))
        assertEquals("aniworld.to", Domains.site("cdn.aniworld.to"))
        assertTrue(Domains.entities("www.google.de").contains("google.*"))
        assertEquals("voe.sx", Domains.hostOf("https://voe.sx:443/e/abc?x=1"))
    }
}
