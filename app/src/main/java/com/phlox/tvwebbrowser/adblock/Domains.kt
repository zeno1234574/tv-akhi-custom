package com.phlox.tvwebbrowser.adblock

/** Host name helpers for the filter engine: site of a host, entity names ("google.*"), domain lists. */
object Domains {
    //the common two-part public suffixes; enough to tell first-party from third-party
    private val multiPartSuffixes = hashSetOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "ltd.uk", "plc.uk",
        "com.au", "net.au", "org.au", "edu.au", "co.nz", "org.nz",
        "co.jp", "ne.jp", "or.jp", "ac.jp", "co.kr", "or.kr",
        "com.br", "net.br", "org.br", "com.ar", "com.mx", "com.co", "com.pe", "com.ve",
        "com.tr", "com.cn", "com.tw", "com.hk", "com.sg", "com.my", "com.ph", "com.vn",
        "co.in", "net.in", "org.in", "co.id", "co.th", "co.za", "co.il", "com.ua", "com.ru",
        "com.pl", "com.eg", "com.sa", "com.pk", "com.ng", "com.bd", "co.ke", "com.gt",
        "github.io", "gitlab.io", "blogspot.com", "herokuapp.com", "netlify.app", "vercel.app",
        "pages.dev", "workers.dev", "web.app", "firebaseapp.com", "appspot.com", "cloudfront.net"
    )

    fun isIp(host: String): Boolean {
        if (host.contains(':')) return true
        if (host.isEmpty()) return false
        for (c in host) if (!(c.isDigit() || c == '.')) return false
        return true
    }

    /** example.co.uk for www.example.co.uk */
    fun site(host: String): String {
        val h = host.trimEnd('.')
        if (isIp(h)) return h
        val last = h.lastIndexOf('.')
        if (last <= 0) return h
        val second = h.lastIndexOf('.', last - 1)
        if (second < 0) return h
        val last2 = h.substring(second + 1)
        if (last2 in multiPartSuffixes) {
            val third = h.lastIndexOf('.', second - 1)
            return if (third < 0) h else h.substring(third + 1)
        }
        return last2
    }

    fun isThirdParty(requestHost: String, pageHost: String?): Boolean {
        if (pageHost.isNullOrEmpty()) return false
        return site(requestHost) != site(pageHost)
    }

    /** the host and all its parent domains: a.b.example.com, b.example.com, example.com, com */
    fun hostAndParents(host: String): List<String> {
        val out = ArrayList<String>(5)
        var h = host
        while (true) {
            out.add(h)
            val dot = h.indexOf('.')
            if (dot < 0) break
            h = h.substring(dot + 1)
        }
        return out
    }

    /** the entity names of a host: www.google.co.uk -> www.google.*, google.* */
    fun entities(host: String): List<String> {
        if (isIp(host)) return emptyList()
        val site = site(host)
        val dot = site.indexOf('.')
        if (dot < 0) return emptyList()
        val suffix = site.substring(dot) //".co.uk"
        if (!host.endsWith(suffix)) return emptyList()
        val withoutSuffix = host.substring(0, host.length - suffix.length)
        return hostAndParents(withoutSuffix).map { "$it.*" }
    }

    /** a host, its parent domains and its entity names, for DomainList.matchesKeys */
    fun keysOf(host: String?): Set<String> {
        if (host.isNullOrEmpty()) return emptySet()
        val out = HashSet<String>()
        out.addAll(hostAndParents(host))
        out.addAll(entities(host))
        return out
    }

    fun hostOf(url: String?): String? {
        if (url == null) return null
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return null
        var start = schemeEnd + 3
        var end = url.length
        for (i in start until url.length) {
            val c = url[i]
            if (c == '/' || c == '?' || c == '#') { end = i; break }
        }
        val at = url.lastIndexOf('@', end - 1)
        if (at >= start) start = at + 1
        var host = url.substring(start, end)
        if (host.startsWith("[")) {
            val close = host.indexOf(']')
            if (close > 0) return host.substring(1, close).lowercase()
        }
        val colon = host.lastIndexOf(':')
        if (colon >= 0) host = host.substring(0, colon)
        return host.lowercase().trimEnd('.')
    }
}

/** The domains of a filter: "a.com|~b.a.com|google.*" (network) or "a.com,~b.a.com" (cosmetic) */
class DomainList(val includes: Array<String>, val excludes: Array<String>) {
    fun matches(host: String?): Boolean {
        if (host == null) return includes.isEmpty()
        if (excludes.isNotEmpty() && excludes.any { matchesOne(it, host) }) return false
        if (includes.isEmpty()) return true
        return includes.any { matchesOne(it, host) }
    }

    /** keys: Domains.keysOf(host) */
    fun matchesKeys(keys: Set<String>): Boolean {
        if (keys.isEmpty()) return includes.isEmpty()
        for (e in excludes) if (e in keys) return false
        if (includes.isEmpty()) return true
        for (i in includes) if (i in keys) return true
        return false
    }

    companion object {
        fun parse(text: String, separator: Char): DomainList? {
            val inc = ArrayList<String>()
            val exc = ArrayList<String>()
            for (raw in text.split(separator)) {
                var d = raw.trim().lowercase()
                if (d.isEmpty()) continue
                val negated = d.startsWith("~")
                if (negated) d = d.substring(1)
                //regex domains are not supported: the filter is dropped
                if (d.startsWith("/")) return null
                if (negated) exc.add(d) else inc.add(d)
            }
            return DomainList(inc.toTypedArray(), exc.toTypedArray())
        }

        fun matchesOne(domain: String, host: String): Boolean {
            if (domain.endsWith(".*")) {
                return Domains.entities(host).contains(domain)
            }
            return host == domain || (host.length > domain.length && host.endsWith(domain) &&
                    host[host.length - domain.length - 1] == '.')
        }
    }
}
