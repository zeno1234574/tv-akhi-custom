package com.phlox.tvwebbrowser.adblock

/**
 * Network filtering with the Adblock Plus / uBlock Origin filter syntax (the part that makes sense in a WebView):
 * ||host^ anchors, | anchors, * and ^ wildcards, /regex/, exceptions (@@), $important, $badfilter, types,
 * $1p/$3p, $domain=/$from=, $to=, $denyallow=, $popup, $document and the page exceptions ($elemhide, $generichide...).
 * Filters are indexed by one token of their pattern, so a request is only checked against a few of them.
 */
class NetworkEngine {
    companion object {
        const val OTHER = 1
        const val SCRIPT = 2
        const val IMAGE = 4
        const val STYLESHEET = 8
        const val OBJECT = 16
        const val SUBDOCUMENT = 32
        const val XHR = 64
        const val MEDIA = 128
        const val FONT = 256
        const val PING = 512
        const val WEBSOCKET = 1024
        const val DOCUMENT = 2048
        const val POPUP = 4096
        const val ALL_RESOURCES = 2047
        const val UNKNOWN_RESOURCE = SCRIPT or XHR or OTHER or MEDIA or FONT or OBJECT or PING or WEBSOCKET

        //page flags: exceptions that turn off a part of the blocking on a page
        const val PAGE_ALLOW_ALL = 1
        const val PAGE_ELEMHIDE = 2
        const val PAGE_GENERICHIDE = 4
        const val PAGE_SPECIFICHIDE = 8
        const val PAGE_GENERICBLOCK = 16

        private val TYPE_OPTIONS = mapOf(
            "script" to SCRIPT, "image" to IMAGE, "stylesheet" to STYLESHEET, "css" to STYLESHEET,
            "object" to OBJECT, "object-subrequest" to OBJECT, "subdocument" to SUBDOCUMENT, "frame" to SUBDOCUMENT,
            "xmlhttprequest" to XHR, "xhr" to XHR, "fetch" to XHR, "media" to MEDIA, "font" to FONT, "ping" to PING,
            "beacon" to PING, "websocket" to WEBSOCKET, "other" to OTHER, "document" to DOCUMENT, "doc" to DOCUMENT,
            "popup" to POPUP, "popunder" to POPUP
        )

        //options that only change what a matched request gets: the request is blocked like with a plain filter
        private val BLOCK_LIKE_OPTIONS = setOf("redirect", "empty", "mp4", "important", "match-case")

        //tokens too common to be good index keys
        private val BAD_TOKENS = hashSetOf("http", "https", "www", "com", "net", "org", "js", "html", "php", "css",
            "png", "jpg", "gif", "min", "cdn", "static", "assets", "img", "images", "ads", "ad", "api", "v1", "v2")

        fun isSeparator(c: Char): Boolean =
            !(c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c == '%')

        private fun isTokenChar(c: Char) = (c in 'a'..'z') || (c in '0'..'9') || c == '%'
    }

    class Filter(
        val raw: String,
        val pattern: String,
        val regex: String?,
        val anchorHost: Boolean,
        val anchorStart: Boolean,
        val anchorEnd: Boolean,
        val typeMask: Int,
        val party: Int, //0 any, 1 first party only, 2 third party only
        val domains: DomainList?,
        val to: DomainList?,
        val denyallow: DomainList?,
        val important: Boolean,
        val matchCase: Boolean,
        val pageFlags: Int
    ) {
        @Volatile private var compiled: Regex? = null
        @Volatile private var badRegex = false

        fun matchesUrl(url: String, lowerUrl: String, hostStart: Int, hostEnd: Int): Boolean {
            val s = if (matchCase) url else lowerUrl
            if (regex != null) {
                if (badRegex) return false
                val re = compiled ?: try {
                    (if (matchCase) Regex(regex) else Regex(regex, RegexOption.IGNORE_CASE)).also { compiled = it }
                } catch (e: Exception) {
                    badRegex = true
                    return false
                }
                return re.containsMatchIn(url)
            }
            if (anchorHost) {
                var pos = hostStart
                while (pos < hostEnd) {
                    if (pos == hostStart || s[pos - 1] == '.') {
                        if (matchAt(pattern, 0, s, pos)) return true
                    }
                    pos++
                }
                return false
            }
            if (anchorStart) return matchAt(pattern, 0, s, 0)
            //unanchored: start where the first literal part can be
            if (pattern.isEmpty()) return true
            val first = pattern[0]
            if (first == '*' || first == '^') {
                for (i in 0..s.length) if (matchAt(pattern, 0, s, i)) return true
                return false
            }
            var from = 0
            while (true) {
                val i = s.indexOf(first, from)
                if (i < 0) return false
                if (matchAt(pattern, 0, s, i)) return true
                from = i + 1
            }
        }

        private fun matchAt(p: String, pi0: Int, s: String, si0: Int): Boolean {
            var i = pi0
            var j = si0
            while (i < p.length) {
                val c = p[i]
                if (c == '*') {
                    while (i < p.length && p[i] == '*') i++
                    if (i == p.length) return true
                    for (k in j..s.length) if (matchAt(p, i, s, k)) return true
                    return false
                }
                if (c == '^') {
                    if (j == s.length) { i++; continue }
                    if (isSeparator(s[j])) { i++; j++; continue }
                    return false
                }
                if (j >= s.length || s[j] != c) return false
                i++
                j++
            }
            return !anchorEnd || j == s.length
        }
    }

    class Request(
        val url: String,
        val type: Int,
        val pageUrl: String?
    ) {
        val lowerUrl: String = url.lowercase()
        val host: String = Domains.hostOf(url) ?: ""
        val pageHost: String? = Domains.hostOf(pageUrl)
        val thirdParty: Boolean = Domains.isThirdParty(host, pageHost)
        /** the page host, its parents and entities: domain lists are checked against these */
        val pageKeys: Set<String> by lazy(LazyThreadSafetyMode.NONE) { Domains.keysOf(pageHost) }
        val hostKeys: Set<String> by lazy(LazyThreadSafetyMode.NONE) { Domains.keysOf(host) }
        val hostStart: Int
        val hostEnd: Int
        val tokens: List<String>

        init {
            val schemeEnd = lowerUrl.indexOf("://")
            hostStart = if (schemeEnd < 0) 0 else schemeEnd + 3
            var e = lowerUrl.length
            for (i in hostStart until lowerUrl.length) {
                val c = lowerUrl[i]
                if (c == '/' || c == '?' || c == '#' || c == ':') { e = i; break }
            }
            hostEnd = e
            val t = LinkedHashSet<String>()
            var start = -1
            for (i in 0..lowerUrl.length) {
                val c = if (i < lowerUrl.length) lowerUrl[i] else ' '
                if (isTokenChar(c)) {
                    if (start < 0) start = i
                } else if (start >= 0) {
                    if (i - start >= 2) t.add(lowerUrl.substring(start, i))
                    start = -1
                }
            }
            tokens = t.toList()
        }
    }

    private val blockIndex = HashMap<String, ArrayList<Filter>>()
    private val blockUntokenized = ArrayList<Filter>()
    private val allowIndex = HashMap<String, ArrayList<Filter>>()
    private val allowUntokenized = ArrayList<Filter>()
    private val blockHosts = HashSet<String>()
    private val allowHosts = HashSet<String>()
    private val pageFlagFilters = ArrayList<Filter>()
    private val badFilters = HashSet<String>()
    var filterCount = 0
        private set

    // ------------------------------------------------------------------------------------------------- parsing

    /** first pass: the $badfilter filters cancel the filters they name */
    fun collectBadFilter(line: String) {
        val dollar = line.lastIndexOf('$')
        if (dollar < 0) return
        val opts = line.substring(dollar + 1).split(',')
        if (!opts.contains("badfilter")) return
        val rest = opts.filter { it != "badfilter" }
        badFilters.add(if (rest.isEmpty()) line.substring(0, dollar) else line.substring(0, dollar + 1) + rest.joinToString(","))
    }

    fun addHost(host: String) {
        val h = host.trim().lowercase().trimEnd('.')
        if (h.isEmpty() || h == "localhost" || h == "localhost.localdomain" || h == "0.0.0.0" || h == "broadcasthost") return
        blockHosts.add(h)
        filterCount++
    }

    fun addFilter(line: String) {
        if (badFilters.contains(line)) return
        var text = line
        val exception = text.startsWith("@@")
        if (exception) text = text.substring(2)

        //the options: after the last $, or after the end of a /regex/
        var optionsText: String? = null
        var patternText = text
        val regexEnd = if (text.startsWith("/")) text.lastIndexOf("/$") else -1
        if (regexEnd > 0) {
            optionsText = text.substring(regexEnd + 2)
            patternText = text.substring(0, regexEnd + 1)
        } else if (!(text.length > 2 && text.startsWith("/") && text.endsWith("/"))) {
            val dollar = text.lastIndexOf('$')
            if (dollar >= 0) {
                optionsText = text.substring(dollar + 1)
                patternText = text.substring(0, dollar)
            }
        }

        var typeMask = 0
        var negTypeMask = 0
        var party = 0
        var domains: DomainList? = null
        var to: DomainList? = null
        var denyallow: DomainList? = null
        var important = false
        var matchCase = false
        var pageFlags = 0

        if (optionsText != null) {
            for (o in optionsText.split(',')) {
                val opt = o.trim()
                if (opt.isEmpty()) continue
                val eq = opt.indexOf('=')
                val name = (if (eq >= 0) opt.substring(0, eq) else opt).lowercase()
                val value = if (eq >= 0) opt.substring(eq + 1) else ""
                val negated = name.startsWith("~")
                val n = if (negated) name.substring(1) else name
                when {
                    TYPE_OPTIONS.containsKey(n) -> {
                        val t = TYPE_OPTIONS.getValue(n)
                        if (negated) negTypeMask = negTypeMask or t else typeMask = typeMask or t
                    }
                    n == "all" -> typeMask = typeMask or ALL_RESOURCES or DOCUMENT or POPUP
                    n == "third-party" || n == "3p" || n == "strict3p" -> party = if (negated) 1 else 2
                    n == "first-party" || n == "1p" || n == "strict1p" -> party = if (negated) 2 else 1
                    n == "domain" || n == "from" -> domains = DomainList.parse(value, '|') ?: return
                    n == "to" -> to = DomainList.parse(value, '|') ?: return
                    n == "denyallow" -> denyallow = DomainList.parse(value, '|') ?: return
                    n == "important" -> important = true
                    n == "match-case" -> matchCase = true
                    n == "elemhide" || n == "ehide" -> pageFlags = pageFlags or PAGE_ELEMHIDE
                    n == "generichide" || n == "ghide" -> pageFlags = pageFlags or PAGE_GENERICHIDE
                    n == "specifichide" || n == "shide" -> pageFlags = pageFlags or PAGE_SPECIFICHIDE
                    n == "genericblock" -> pageFlags = pageFlags or PAGE_GENERICBLOCK
                    n == "redirect" || n == "redirect-rule" -> {
                        //redirect-rule only redirects what another filter blocks: nothing to do alone
                        if (n == "redirect-rule") return
                    }
                    n in BLOCK_LIKE_OPTIONS -> {}
                    else -> return //$csp, $removeparam, $replace, $header, $method... aren't supported: drop the filter
                }
            }
        }
        if (pageFlags != 0 && !exception) return
        if (pageFlags != 0 && typeMask == 0) typeMask = DOCUMENT

        var mask = if (typeMask == 0) ALL_RESOURCES else typeMask
        if (negTypeMask != 0) mask = (if (typeMask == 0) ALL_RESOURCES else mask) and negTypeMask.inv()
        //an exception for $document allows the whole page
        if (exception && (typeMask and DOCUMENT) != 0 && pageFlags == 0) {
            pageFlags = PAGE_ALLOW_ALL
        }

        //the pattern
        var p = patternText
        var regex: String? = null
        var anchorHost = false
        var anchorStart = false
        var anchorEnd = false
        if (p.length > 2 && p.startsWith("/") && p.endsWith("/")) {
            regex = p.substring(1, p.length - 1)
            p = ""
        } else {
            if (p.startsWith("||")) { anchorHost = true; p = p.substring(2) }
            else if (p.startsWith("|")) { anchorStart = true; p = p.substring(1) }
            if (p.endsWith("|")) { anchorEnd = true; p = p.substring(0, p.length - 1) }
            //"*" around the pattern means nothing
            while (p.startsWith("*") && !anchorHost && !anchorStart) p = p.substring(1)
            while (p.endsWith("*") && !anchorEnd) p = p.substring(0, p.length - 1)
            if (!matchCase) p = p.lowercase()
        }
        if (p.isEmpty() && regex == null && domains == null && to == null && pageFlags == 0) {
            //"$popup" or "*$script" alone: matches everything, too broad
            if (!exception) return
        }

        //plain ||host^: a host set lookup
        if (regex == null && anchorHost && optionsText == null && !matchCase) {
            val host = if (p.endsWith("^")) p.substring(0, p.length - 1) else null
            if (host != null && host.isNotEmpty() && host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) {
                if (exception) allowHosts.add(host) else blockHosts.add(host)
                filterCount++
                return
            }
        }

        val filter = Filter(line, p, regex, anchorHost, anchorStart, anchorEnd, mask, party, domains, to, denyallow,
            important, matchCase, pageFlags)
        filterCount++
        if (pageFlags != 0) {
            pageFlagFilters.add(filter)
            if (pageFlags != PAGE_ALLOW_ALL) return
        }
        val token = if (regex == null) bestToken(p, anchorHost, anchorStart, anchorEnd) else null
        if (exception) {
            if (token == null) allowUntokenized.add(filter) else allowIndex.getOrPut(token) { ArrayList(2) }.add(filter)
        } else {
            if (token == null) blockUntokenized.add(filter) else blockIndex.getOrPut(token) { ArrayList(2) }.add(filter)
        }
    }

    /** the longest run of token characters that is a whole token of every url the pattern matches */
    private fun bestToken(p: String, anchorHost: Boolean, anchorStart: Boolean, anchorEnd: Boolean): String? {
        var best: String? = null
        var i = 0
        while (i < p.length) {
            if (!isTokenChar(p[i])) { i++; continue }
            val start = i
            while (i < p.length && isTokenChar(p[i])) i++
            val end = i
            val before = if (start == 0) null else p[start - 1]
            val after = if (end == p.length) null else p[end]
            val okBefore = if (before == null) anchorHost || anchorStart else before != '*'
            val okAfter = if (after == null) anchorEnd else after != '*'
            if (okBefore && okAfter && end - start >= 2) {
                val t = p.substring(start, end)
                if (t !in BAD_TOKENS && (best == null || t.length > best.length)) best = t
                else if (best == null && end - start >= 2 && t in BAD_TOKENS) { /* keep looking */ }
            }
        }
        return best
    }

    // ------------------------------------------------------------------------------------------------ matching

    private fun hostIn(set: Set<String>, host: String): Boolean {
        if (set.isEmpty() || host.isEmpty()) return false
        var h = host
        while (true) {
            if (set.contains(h)) return true
            val dot = h.indexOf('.')
            if (dot < 0) return false
            h = h.substring(dot + 1)
        }
    }

    private fun applies(f: Filter, r: Request, type: Int): Boolean {
        if (f.typeMask and type == 0) return false
        when (f.party) {
            1 -> if (r.thirdParty) return false
            2 -> if (!r.thirdParty) return false
        }
        if (f.domains != null && !f.domains.matchesKeys(r.pageKeys)) return false
        if (f.to != null && !f.to.matchesKeys(r.hostKeys)) return false
        if (f.denyallow != null && f.denyallow.includes.any { it in r.hostKeys }) return false
        return f.matchesUrl(r.url, r.lowerUrl, r.hostStart, r.hostEnd)
    }

    private fun find(index: Map<String, List<Filter>>, untokenized: List<Filter>, r: Request, type: Int,
                     importantOnly: Boolean = false): Filter? {
        var found: Filter? = null
        for (t in r.tokens) {
            val list = index[t] ?: continue
            for (f in list) {
                if (importantOnly && !f.important) continue
                if (applies(f, r, type)) {
                    if (f.important) return f
                    if (found == null) found = f
                }
            }
        }
        for (f in untokenized) {
            if (importantOnly && !f.important) continue
            if (found != null && !f.important) continue
            if (applies(f, r, type)) {
                if (f.important) return f
                if (found == null) found = f
            }
        }
        return found
    }

    /** true: the request is blocked */
    fun shouldBlock(r: Request, type: Int, pageFlags: Int): Boolean {
        if (r.host.isEmpty()) return false
        if (pageFlags and PAGE_ALLOW_ALL != 0) {
            //only $important filters still block on an allowed page
            return find(blockIndex, blockUntokenized, r, type, importantOnly = true) != null
        }
        val blocked = find(blockIndex, blockUntokenized, r, type)
        if (blocked?.important == true) return true
        val hostBlocked = blocked == null && hostIn(blockHosts, r.host)
        if (blocked == null && !hostBlocked) return false
        //exceptions
        if (hostIn(allowHosts, r.host) && type != DOCUMENT && type != POPUP) return false
        if (find(allowIndex, allowUntokenized, r, type) != null) return false
        return true
    }

    /** the PAGE_* exceptions of a page */
    fun pageFlags(pageUrl: String): Int {
        if (!pageUrl.startsWith("http")) return 0
        val r = Request(pageUrl, DOCUMENT, pageUrl)
        var flags = 0
        for (f in pageFlagFilters) {
            if (flags and f.pageFlags == f.pageFlags) continue
            if (applies(f, r, DOCUMENT)) flags = flags or f.pageFlags
        }
        return flags
    }

    /** a host blocked as a whole (plain ||host^ filters, hosts lists) */
    fun isBlockedHost(host: String): Boolean = hostIn(blockHosts, host) && !hostIn(allowHosts, host)
}
