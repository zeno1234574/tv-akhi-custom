package com.phlox.tvwebbrowser.adblock

/**
 * Extra protection for streaming sites like aniworld.to, where the player (the "Play" button and the video hosters
 * in their frames) opens ad pop-ups and redirects the page to ads:
 *  - pop-ups to other sites are dropped (see WebViewEx.onCreateWindow),
 *  - the page itself can't be sent to another site, except to the video hosters (WebViewEx.shouldOverrideUrlLoading),
 *  - in the page and in all its frames window.open() does nothing and links to other sites can't open new windows
 *    (the "tvakhi-shield" scriptlet of content.js).
 */
object StreamSiteShield {
    const val SHIELD_SCRIPTLET = "tvakhi-shield"

    private val STREAM_SITES = listOf(
        "aniworld.to", "s.to", "serienstream.to", "serienstream.sx", "serien.sx", "bs.to", "burningseries.co",
        "burningseries.tw"
    )

    //the video hosters these sites embed: the page may go there (some have a "watch on the hoster" link)
    private val HOSTERS = listOf(
        "voe.sx", "vidoza.net", "vidoza.co", "streamtape.com", "streamtape.net", "streamtape.to", "doodstream.com",
        "dood.to", "dood.so", "dood.la", "dood.ws", "dood.pm", "dood.re", "dood.yt", "d0000d.com", "ds2play.com",
        "vidmoly.to", "vidmoly.me", "filemoon.sx", "filemoon.to", "luluvdo.com", "lulustream.com", "speedfiles.net",
        "vidguard.to", "listeamed.net", "loadx.ws", "upstream.to", "mixdrop.co", "mixdrop.ag", "streamwish.to",
        "vidhide.com", "supervideo.cc"
    )

    private fun matches(host: String?, list: List<String>): Boolean {
        if (host.isNullOrEmpty()) return false
        return list.any { DomainList.matchesOne(it, host) }
    }

    fun isStreamSite(host: String?): Boolean = matches(host, STREAM_SITES)

    fun isStreamSiteUrl(url: String?): Boolean = isStreamSite(Domains.hostOf(url))

    /** a pop-up of a streaming site to another site: an ad */
    fun blocksPopup(openerUrl: String?, url: String): Boolean {
        val opener = Domains.hostOf(openerUrl) ?: return false
        if (!isStreamSite(opener)) return false
        val target = Domains.hostOf(url) ?: return true
        return Domains.site(target) != Domains.site(opener)
    }

    /** the page of a streaming site sent to another site: an ad redirect */
    fun blocksNavigation(fromUrl: String?, url: String): Boolean {
        val from = Domains.hostOf(fromUrl) ?: return false
        if (!isStreamSite(from)) return false
        val target = Domains.hostOf(url) ?: return false
        if (Domains.site(target) == Domains.site(from)) return false
        if (isStreamSite(target) || matches(target, HOSTERS)) return false
        return true
    }
}
