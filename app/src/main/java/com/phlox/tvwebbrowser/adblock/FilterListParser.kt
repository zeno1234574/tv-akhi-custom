package com.phlox.tvwebbrowser.adblock

import java.io.BufferedReader

/** Reads filter lists (Adblock Plus / uBO syntax, or hosts files) into the network and cosmetic engines */
object FilterListParser {
    class ListSource(val name: String, val hosts: Boolean)

    class Engine(val network: NetworkEngine, val cosmetic: CosmeticEngine)

    private val WHITESPACE = Regex("\\s+")

    fun build(lists: List<ListSource>, open: (String) -> BufferedReader?): Engine {
        val network = NetworkEngine()
        val cosmetic = CosmeticEngine()
        //first pass: $badfilter
        for (list in lists) {
            if (list.hosts) continue
            open(list.name)?.use { r ->
                r.lineSequence().forEach { if (it.contains("badfilter")) network.collectBadFilter(it.trim()) }
            }
        }
        for (list in lists) {
            open(list.name)?.use { r ->
                if (list.hosts) parseHosts(r, network) else parseList(r, network, cosmetic)
            }
        }
        return Engine(network, cosmetic)
    }

    private fun parseHosts(reader: BufferedReader, network: NetworkEngine) {
        reader.lineSequence().forEach { line ->
            val l = line.substringBefore('#').trim()
            if (l.isEmpty()) return@forEach
            val parts = l.split(WHITESPACE)
            if (parts.size >= 2) for (h in parts.drop(1)) network.addHost(h)
            else if (parts.size == 1 && parts[0].contains('.')) network.addHost(parts[0])
        }
    }

    fun parseList(reader: BufferedReader, network: NetworkEngine, cosmetic: CosmeticEngine) {
        //!#if ... !#else ... !#endif: the conditions of uBO lists
        val stack = ArrayList<Boolean>()
        var active = true
        reader.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEach
            if (line.startsWith("!#if ")) {
                stack.add(active)
                active = active && Preprocessor.eval(line.substring(5))
                return@forEach
            }
            if (line.startsWith("!#else")) {
                if (stack.isNotEmpty()) active = stack.last() && !active
                return@forEach
            }
            if (line.startsWith("!#endif")) {
                if (stack.isNotEmpty()) active = stack.removeAt(stack.size - 1)
                return@forEach
            }
            if (!active || line.startsWith("!") || line.startsWith("[")) return@forEach
            try {
                val sep = CosmeticEngine.separatorIndex(line)
                if (sep >= 0) cosmetic.addFilter(line, sep) else network.addFilter(line)
            } catch (e: Exception) {
                //a filter this engine can't read: skipped
            }
        }
    }
}

/** the conditions of !#if in uBO lists, for a Chromium WebView on Android */
object Preprocessor {
    private val TRUE_TOKENS = setOf("env_chromium", "env_mobile", "cap_user_stylesheet")
    private val TOKEN = Regex("\\|\\||&&|!|\\(|\\)|[A-Za-z0-9_]+")

    fun eval(expr: String): Boolean {
        val tokens = TOKEN.findAll(expr).map { it.value }.toList()
        var pos = 0
        fun or(): Boolean {
            fun and(): Boolean {
                fun unary(): Boolean {
                    if (pos >= tokens.size) return false
                    return when (val t = tokens[pos++]) {
                        "!" -> !unary()
                        "(" -> { val v = or(); if (pos < tokens.size && tokens[pos] == ")") pos++; v }
                        else -> t in TRUE_TOKENS
                    }
                }
                var v = unary()
                while (pos < tokens.size && tokens[pos] == "&&") { pos++; val r = unary(); v = v && r }
                return v
            }
            var v = and()
            while (pos < tokens.size && tokens[pos] == "||") { pos++; val r = and(); v = v || r }
            return v
        }
        return try { or() } catch (e: Exception) { false }
    }
}
