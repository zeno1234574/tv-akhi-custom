package com.phlox.tvwebbrowser.webengine

/**
 * The family filter (adult/haram site lists) of TV Akhi is in its closed-source core and isn't part of this build.
 * This stand-in lets every site through.
 */
object ContentFilter {
    /** the url to load (the same one), or null when it's blocked */
    fun check(url: String): String? = url

    /** the filter category of a page url, or null */
    fun categoryOfUrl(url: String?): String? = null

    /** the filter category of a host, or null */
    fun blockedCategory(host: String?): String? = null

    fun preload() {}
}
