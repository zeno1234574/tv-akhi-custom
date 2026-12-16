package com.phlox.tvwebbrowser.adblock

import org.json.JSONArray
import org.json.JSONObject

/**
 * Element hiding (##), procedural filters (#?#, :has-text(), :upward(), :remove()...) and scriptlets (##+js()).
 * The content script asks for the filters of its frame (pageData) and for the generic filters of the ids and
 * classes it finds on the page (genericCss).
 */
class CosmeticEngine {
    private class Rule(val selector: String, val excludes: Array<String>?)

    //domain or entity ("google.*") -> rules
    private val specificHide = HashMap<String, ArrayList<Rule>>()
    private val specificProcedural = HashMap<String, ArrayList<Rule>>()
    private val specificScriptlets = HashMap<String, ArrayList<Rule>>()
    private val exceptions = HashMap<String, HashSet<String>>() //domain -> selectors (and "+js(...)" texts)
    private val genericKeyed = HashMap<String, ArrayList<String>>() //"#id" or ".class" -> selectors
    private val genericOther = ArrayList<String>() //selectors not starting with an id or a class
    private val genericExcludedOn = ArrayList<Rule>() //"~a.com##.ad": generic but not on some sites
    private val genericScriptlets = ArrayList<String>()
    private val genericExceptions = HashSet<String>()
    var filterCount = 0
        private set

    companion object {
        private val PROCEDURAL_OPS = listOf(":has-text(", ":upward(", ":xpath(", ":matches-css(", ":matches-css-before(",
            ":matches-css-after(", ":min-text-length(", ":watch-attr(", ":matches-path(", ":remove(", ":remove-attr(",
            ":remove-class(", ":others(", ":-abp-contains(", ":-abp-has(", ":contains(", ":matches-attr(",
            ":matches-prop(", ":matches-media(", ":shadow(", ":nth-ancestor(", ":if(", ":if-not(", ":not(:has-text(")
        //"#id", ".class", or a tag with them ("ins.adsbygoogle"): keyed by that id or class
        private val SIMPLE_KEY = Regex("^(?:[a-zA-Z][a-zA-Z0-9]*)?([#.])([A-Za-z_][A-Za-z0-9_-]*)")

        /** where a cosmetic filter's separator is, or -1 */
        fun separatorIndex(line: String): Int {
            var i = line.indexOf('#')
            while (i >= 0) {
                val rest = line.substring(i)
                if (rest.startsWith("##") || rest.startsWith("#@#") || rest.startsWith("#?#") ||
                    rest.startsWith("#@?#") || rest.startsWith("#$#") || rest.startsWith("#@$#") ||
                    rest.startsWith("#%#") || rest.startsWith("#@%#") || rest.startsWith("#$?#")) {
                    //the part before is a domain list, never with a slash or a space
                    val before = line.substring(0, i)
                    if (before.contains('/') || before.contains(' ') || before.contains('$')) return -1
                    return i
                }
                i = line.indexOf('#', i + 1)
            }
            return -1
        }

        fun isProcedural(selector: String): Boolean = PROCEDURAL_OPS.any { selector.contains(it) }

        fun parseScriptlet(body: String): List<String>? {
            //body is "name, arg1, arg2" from +js(...)
            val args = ArrayList<String>()
            val cur = StringBuilder()
            var i = 0
            var quote: Char? = null
            var atStart = true
            while (i < body.length) {
                val c = body[i]
                if (quote != null) {
                    if (c == '\\' && i + 1 < body.length && body[i + 1] == quote) { cur.append(quote); i += 2; continue }
                    if (c == quote) { quote = null; i++; continue }
                    cur.append(c); i++; continue
                }
                if (atStart && (c == '\'' || c == '"' || c == '`')) { quote = c; atStart = false; i++; continue }
                if (c == '\\' && i + 1 < body.length && body[i + 1] == ',') { cur.append(','); i += 2; atStart = false; continue }
                if (c == ',') {
                    args.add(cur.toString().trim()); cur.setLength(0); atStart = true; i++
                    while (i < body.length && body[i] == ' ') i++
                    continue
                }
                if (atStart && c == ' ') { i++; continue }
                atStart = false
                cur.append(c)
                i++
            }
            args.add(cur.toString().trim())
            if (args.isEmpty() || args[0].isEmpty()) return null
            var name = args[0]
            if (name.endsWith(".js")) name = name.substring(0, name.length - 3)
            args[0] = name
            return args
        }
    }

    fun addFilter(line: String, sep: Int) {
        val domainsText = line.substring(0, sep)
        val rest = line.substring(sep)
        val exception = rest.startsWith("#@")
        val marker = when {
            rest.startsWith("##") -> "##"
            rest.startsWith("#@#") -> "#@#"
            rest.startsWith("#?#") -> "#?#"
            rest.startsWith("#@?#") -> "#@?#"
            else -> return //#$#, #%#: AdGuard syntax, not supported
        }
        val selector = rest.substring(marker.length).trim()
        if (selector.isEmpty() || selector.startsWith("^")) return //html filtering isn't possible in a WebView
        val domains = if (domainsText.isEmpty()) null else (DomainList.parse(domainsText, ',') ?: return)
        filterCount++

        if (exception) {
            val key = if (selector.startsWith("+js(")) "+js(" + scriptletKey(selector) + ")" else selector
            if (domains == null || domains.includes.isEmpty()) {
                genericExceptions.add(key)
            } else {
                for (d in domains.includes) exceptions.getOrPut(d) { HashSet() }.add(key)
            }
            return
        }

        if (selector.startsWith("+js(")) {
            if (!selector.endsWith(")")) return
            val key = scriptletKey(selector)
            if (!key.startsWith("[")) return
            if (domains == null || domains.includes.isEmpty()) {
                if (domains == null) genericScriptlets.add(key)
                return
            }
            val rule = Rule(key, domains.excludes.takeIf { it.isNotEmpty() })
            for (d in domains.includes) specificScriptlets.getOrPut(d) { ArrayList(2) }.add(rule)
            return
        }

        //:style() alone is CSS; with procedural operators it's done by the content script
        val procedural = marker == "#?#" || isProcedural(selector)
        if (domains == null || domains.includes.isEmpty()) {
            //generic: plain CSS selectors only (uBO doesn't run generic procedural filters either)
            if (procedural) return
            if (domains != null) {
                genericExcludedOn.add(Rule(selector, domains.excludes))
                return
            }
            val m = SIMPLE_KEY.find(selector)
            if (m != null) {
                val key = m.groupValues[1] + m.groupValues[2]
                genericKeyed.getOrPut(key) { ArrayList(1) }.add(selector)
            } else {
                genericOther.add(selector)
            }
            return
        }
        val rule = Rule(selector, domains.excludes.takeIf { it.isNotEmpty() })
        val map = if (procedural) specificProcedural else specificHide
        for (d in domains.includes) map.getOrPut(d) { ArrayList(2) }.add(rule)
    }

    private fun scriptletKey(selector: String): String {
        val body = selector.substring(4, selector.length - 1)
        val args = parseScriptlet(body) ?: return body
        return JSONArray(args).toString()
    }

    private fun keysOf(host: String): List<String> = Domains.hostAndParents(host) + Domains.entities(host)

    private fun exceptionsOf(host: String): Set<String> {
        val out = HashSet<String>(genericExceptions)
        for (k in keysOf(host)) exceptions[k]?.let { out.addAll(it) }
        return out
    }

    private fun excluded(rule: Rule, host: String): Boolean =
        rule.excludes?.any { DomainList.matchesOne(it, host) } == true

    private fun cssRule(selector: String): String {
        //each selector in its own rule: one selector the WebView doesn't know doesn't drop the others
        val styleAt = selector.lastIndexOf(":style(")
        if (styleAt > 0 && selector.endsWith(")")) {
            val decls = selector.substring(styleAt + 7, selector.length - 1).split(';').filter { it.isNotBlank() }
                .joinToString(";") { if (it.contains("!important")) it else "$it !important" }
            return selector.substring(0, styleAt) + "{" + decls + "}\n"
        }
        //"[href…]" alone is checked against every element of the page on each style change; links are
        //all <a> (and <area>), so "a[href…]" is only checked against links
        if (selector.startsWith("[href") && !selector.contains(',')) return "a$selector,area$selector{display:none!important}\n"
        return "$selector{display:none!important}\n"
    }

    /** the cosmetic filters of a frame, as JSON for the content script */
    fun pageData(url: String, topUrl: String?, pageFlags: Int): String {
        val host = Domains.hostOf(url) ?: return "null"
        if (pageFlags and NetworkEngine.PAGE_ALLOW_ALL != 0) return "null"
        val except = exceptionsOf(host)
        val css = StringBuilder()
        val procedural = JSONArray()
        val scriptlets = JSONArray()
        val keys = keysOf(host)
        val elemhide = pageFlags and NetworkEngine.PAGE_ELEMHIDE != 0
        val specific = !elemhide && pageFlags and NetworkEngine.PAGE_SPECIFICHIDE == 0
        val generic = !elemhide && pageFlags and NetworkEngine.PAGE_GENERICHIDE == 0

        if (specific) {
            for (k in keys) {
                specificHide[k]?.forEach { if (it.selector !in except && !excluded(it, host)) css.append(cssRule(it.selector)) }
                specificProcedural[k]?.forEach {
                    if (it.selector !in except && !excluded(it, host)) procedural.put(it.selector)
                }
            }
        }
        if (generic) {
            for (s in genericOther) if (s !in except) css.append(cssRule(s))
            for (r in genericExcludedOn) if (r.selector !in except && !excluded(r, host)) css.append(cssRule(r.selector))
        }
        //scriptlets: #@#+js() turns them all off on a site
        if (!except.contains("+js()") && !except.contains("+js([\"\"])")) {
            val added = HashSet<String>()
            for (k in keys) {
                specificScriptlets[k]?.forEach {
                    if ("+js(${it.selector})" !in except && !excluded(it, host) && added.add(it.selector)) {
                        scriptlets.put(JSONArray(it.selector))
                    }
                }
            }
            for (s in genericScriptlets) if ("+js($s)" !in except && added.add(s)) scriptlets.put(JSONArray(s))
        }
        //strict mode for streaming sites: extra scriptlets against pop-ups and redirects
        if (StreamSiteShield.isStreamSite(host) || StreamSiteShield.isStreamSite(Domains.hostOf(topUrl))) {
            scriptlets.put(JSONArray(listOf(StreamSiteShield.SHIELD_SCRIPTLET)))
        }

        return JSONObject()
            .put("css", css.toString())
            .put("generic", generic)
            .put("procedural", procedural)
            .put("scriptlets", scriptlets)
            .toString()
    }

    /** generic filters for the ids and classes ("#id", ".class") the content script found on the page */
    fun genericCss(url: String, keysJson: String, pageFlags: Int): String {
        if (pageFlags and (NetworkEngine.PAGE_ALLOW_ALL or NetworkEngine.PAGE_ELEMHIDE or NetworkEngine.PAGE_GENERICHIDE) != 0) return ""
        val host = Domains.hostOf(url) ?: return ""
        val keys = try { JSONArray(keysJson) } catch (e: Exception) { return "" }
        val except = exceptionsOf(host)
        val css = StringBuilder()
        for (i in 0 until keys.length()) {
            val list = genericKeyed[keys.optString(i)] ?: continue
            for (s in list) if (s !in except) css.append(cssRule(s))
        }
        return css.toString()
    }
}
