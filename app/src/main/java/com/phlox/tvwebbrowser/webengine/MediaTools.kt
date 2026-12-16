package com.phlox.tvwebbrowser.webengine

import android.content.Context
import org.json.JSONObject

/**
 * Smart skip and No music of TV Akhi are in its closed-source core and aren't part of this build.
 * This stand-in keeps the event names the app knows and injects nothing.
 */
object MediaTools {
    const val EVENT_INTRO_SKIPPED = "introSkipped"
    const val EVENT_CREDITS_SKIPPED = "creditsSkipped"
    const val EVENT_SKIP_LEARNING = "skipLearning"
    const val EVENT_SKIP_BLIND = "skipBlind"
    const val EVENT_NEXT_EPISODE = "nextEpisode"
    const val EVENT_RECAP_SKIPPED = "recapSkipped"
    const val EVENT_NO_MUSIC_UNAVAILABLE = "noMusicUnavailable"
    const val EVENT_NO_MUSIC_SLOW = "noMusicSlow"
    const val EVENT_ADULT_BLOCKED = "adultBlocked"
    const val EVENT_HARAM_BLOCKED = "haramBlocked"
    const val EVENT_SEARCH_BLOCKED = "searchBlocked"
    const val EVENT_ADULT_PAGE = "adultPage"

    val EVENTS = setOf(EVENT_INTRO_SKIPPED, EVENT_CREDITS_SKIPPED, EVENT_SKIP_LEARNING, EVENT_SKIP_BLIND,
        EVENT_NEXT_EPISODE, EVENT_RECAP_SKIPPED, EVENT_NO_MUSIC_UNAVAILABLE, EVENT_NO_MUSIC_SLOW, EVENT_ADULT_BLOCKED,
        EVENT_HARAM_BLOCKED, EVENT_SEARCH_BLOCKED, EVENT_ADULT_PAGE)

    fun settings(): JSONObject = JSONObject().put("smartSkip", false).put("noMusic", false)

    fun modelBase64(context: Context): String = ""

    fun denoiserBase64(context: Context): String = ""

    fun engineScript(context: Context): String = ""

    /** the script injected at document start in WebView: nothing in this build */
    fun webViewScript(context: Context): String = ""

    fun blockedEvent(url: String): String = EVENT_ADULT_BLOCKED
}
