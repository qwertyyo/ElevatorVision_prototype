package com.example.elevatorvision.kijun

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

internal data class KijunResource(val url: URI, val path: String)

internal enum class ExternalFontKind {
    STYLESHEET,
    BINARY
}

/** Resolves the resources used by KIJUN's HTML, search data and stylesheets. */
internal class KijunResources(rawBase: URI) {
    private val base: URI = normalizeBase(rawBase)

    fun siteFile(path: String): KijunResource =
        checkNotNull(resolve(base, path)) { "Invalid site path: $path" }

    fun request(url: String): KijunResource? = resolve(base, url)

    fun externalFontKind(url: String): ExternalFontKind? {
        val parsed = try {
            URI(url.trim())
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: java.net.URISyntaxException) {
            return null
        }
        if (!parsed.scheme.equals("https", ignoreCase = true)) return null
        return when (parsed.host?.lowercase()) {
            "fonts.googleapis.com" -> ExternalFontKind.STYLESHEET
            "fonts.gstatic.com" -> ExternalFontKind.BINARY
            else -> null
        }
    }

    fun isBlockedExternalFont(url: String): Boolean = externalFontKind(url) != null

    fun fromIndex(html: String): Set<KijunResource> = buildSet {
        val tag = DATA_TAG.find(html) ?: error("Missing KIJUN search data")
        val start = tag.range.last + 1
        val end = html.indexOf("</script", start, ignoreCase = true)
        check(end > start) { "Incomplete KIJUN search data" }

        // Scan only HTML tags outside the embedded JSON payload, stripping HTML comments and
        // inline script bodies so stray snippets or commented tags never trigger 404s.
        collectTagResources(html.substring(0, tag.range.first), this)
        collectTagResources(html.substring(end), this)

        findFigures(JSONObject(html.substring(start, end)), this)
    }

    private fun collectTagResources(markup: String, into: MutableSet<KijunResource>) {
        val stripped = HTML_COMMENT.replace(markup, " ")
            .let { SCRIPT_BODY.replace(it) { m -> "${m.groupValues[1]}</script>" } }
        for (tag in RESOURCE_TAG.findAll(stripped)) {
            val tagText = tag.value
            val tagName = tag.groupValues[1].lowercase()
            if (tagName == "link") {
                val rel = REL_ATTRIBUTE.find(tagText)?.groupValues?.get(2)
                    ?.trim()?.lowercase()?.split(WHITESPACE).orEmpty()
                if (rel.none { it in ASSET_LINK_RELS }) continue
            }
            for (attribute in ASSET_ATTRIBUTE.findAll(tagText)) {
                val name = attribute.groupValues[1]
                val value = attribute.groupValues[3]
                val urls = if (name.equals("srcset", ignoreCase = true)) {
                    value.split(',').map { it.trim().takeWhile { ch -> !ch.isWhitespace() } }
                } else {
                    listOf(value)
                }
                urls.mapNotNullTo(into) { resolve(base, it) }
            }
        }
    }

    private fun findFigures(value: Any?, into: MutableSet<KijunResource>) {
        when (value) {
            is JSONObject -> {
                addFigure(value.folderOr("fig"), value.stringOrEmpty("file"), into)
                value.optJSONArray("img")?.let { images ->
                    for (i in 0 until images.length()) {
                        images.optJSONArray(i)?.let { addFigure("stdimg", it.stringOrEmpty(0), into) }
                    }
                }
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val child = value.opt(key)
                    if (key == "alternative_criteria" && child is JSONObject) {
                        findAlternativeCriteriaFigures(child, into)
                    } else {
                        findFigures(child, into)
                    }
                }
            }
            is JSONArray -> for (i in 0 until value.length()) findFigures(value.opt(i), into)
            is String -> findInlineFigures(value, into)
        }
    }

    private fun findAlternativeCriteriaFigures(alt: JSONObject, into: MutableSet<KijunResource>) {
        // KIJUN renders alternative_criteria.media and versions[].pages from alt-pages/.
        alt.optJSONObject("media")?.let { media ->
            val keys = media.keys()
            while (keys.hasNext()) {
                val asset = media.optJSONObject(keys.next()) ?: continue
                addFigure(asset.folderOr("alt-pages"), asset.stringOrEmpty("file"), into)
            }
        }
        alt.optJSONArray("topics")?.let { topics ->
            for (i in 0 until topics.length()) {
                val topic = topics.optJSONObject(i) ?: continue
                val versions = topic.optJSONArray("versions") ?: continue
                for (j in 0 until versions.length()) {
                    val version = versions.optJSONObject(j) ?: continue
                    val pages = version.optJSONArray("pages") ?: continue
                    for (k in 0 until pages.length()) {
                        when (val page = pages.opt(k)) {
                            is JSONArray -> addFigure("alt-pages", page.stringOrEmpty(0), into)
                            is JSONObject -> addFigure(page.folderOr("alt-pages"), page.stringOrEmpty("file"), into)
                        }
                    }
                }
            }
        }
        findInlineFiguresInTree(alt, into)
    }

    private fun findInlineFiguresInTree(value: Any?, into: MutableSet<KijunResource>) {
        when (value) {
            is JSONObject -> {
                val keys = value.keys()
                while (keys.hasNext()) findInlineFiguresInTree(value.opt(keys.next()), into)
            }
            is JSONArray -> for (i in 0 until value.length()) findInlineFiguresInTree(value.opt(i), into)
            is String -> findInlineFigures(value, into)
        }
    }

    private fun findInlineFigures(text: String, into: MutableSet<KijunResource>) {
        val hasDirect = '\u0010' in text
        val hasEscaped = text.contains("\\u0010", ignoreCase = true)
        if (!hasDirect && !hasEscaped) return
        val normalized = if (hasEscaped) decodeUnicodeEscapes(text) else text
        // KIJUN renders packed figures in fig/ and stb_ table images in stdimg/.
        for (match in INLINE_FIGURE.findAll(normalized)) {
            val file = match.groupValues[1]
            addFigure(if (file.startsWith("stb_")) "stdimg" else "fig", file, into)
        }
    }

    private fun decodeUnicodeEscapes(text: String): String =
        UNICODE_ESCAPE.replace(text) { m ->
            m.groupValues[1].toInt(16).toChar().toString()
        }

    private fun JSONObject.folderOr(default: String): String {
        if (isNull("folder")) return default
        return optString("folder").ifBlank { default }
    }

    private fun JSONObject.stringOrEmpty(key: String): String =
        if (isNull(key)) "" else optString(key)

    private fun JSONArray.stringOrEmpty(index: Int): String =
        if (isNull(index)) "" else optString(index)

    private fun addFigure(folder: String, file: String, into: MutableSet<KijunResource>) {
        if (folder in FIGURE_FOLDERS && IMAGE_FILE.matches(file)) {
            resolve(base, "$folder/$file")?.let { into += it }
        }
    }

    fun fromStylesheet(sheet: KijunResource, css: String): Set<KijunResource> {
        val stripped = CSS_COMMENT.replace(css, " ")
        val references = (CSS_URL.findAll(stripped) + CSS_IMPORT.findAll(stripped))
            .mapNotNull { resolve(sheet.url, it.groupValues[1]) }
            .toSet()
        val woff2Stems = references.filter { it.path.endsWith(".woff2", ignoreCase = true) }
            .mapTo(mutableSetOf()) { it.path.substringBeforeLast('.') }
        // The site publishes WOFF2. Older font formats in KaTeX are fallback alternatives.
        return references.filterTo(mutableSetOf()) {
            it.path.substringAfterLast('.', missingDelimiterValue = "").lowercase() !in LEGACY_FONT_TYPES ||
                it.path.substringBeforeLast('.') !in woff2Stems
        }
    }

    private fun resolve(document: URI, value: String): KijunResource? {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.startsWith('#')) return null
        val url = try {
            document.resolve(URI(trimmed.replace("&amp;", "&", ignoreCase = true))).normalize()
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: java.net.URISyntaxException) {
            return null
        }
        if (!url.scheme.equals("https", ignoreCase = true) ||
            url.userInfo != null ||
            (url.port != -1 && url.port != 443)
        ) return null
        val path = url.path ?: return null
        if (url.host.equals(base.host, ignoreCase = true) && path.startsWith(base.path)) {
            val relative = path.removePrefix(base.path).ifEmpty { "index.html" }
            if (!SAFE_PATH.matches(relative) ||
                relative.split('/').any { it.isEmpty() || it.startsWith('.') }
            ) return null
            val requestUrl = URI.create(base.resolve(relative).toASCIIString())
            return KijunResource(requestUrl, relative)
        }
        return null
    }

    companion object {
        private val HTML_COMMENT = Regex("""<!--[\s\S]*?-->""")
        private val SCRIPT_BODY = Regex("""(<script\b[^>]*>)[\s\S]*?</script\s*>""", RegexOption.IGNORE_CASE)
        private val CSS_COMMENT = Regex("""/\*[\s\S]*?\*/""")
        private val RESOURCE_TAG = Regex("""<(img|source|script|link)\b(?:[^>"']|"[^"]*"|'[^']*')*>""", RegexOption.IGNORE_CASE)
        private val ASSET_ATTRIBUTE = Regex("""(?<=[\s/])(srcset|src|href)\s*=\s*(["'])([\s\S]*?)\2""", RegexOption.IGNORE_CASE)
        private val REL_ATTRIBUTE = Regex("""(?<=[\s/])rel\s*=\s*(["'])([\s\S]*?)\1""", RegexOption.IGNORE_CASE)
        private val DATA_TAG = Regex("""<script\b[^>]*\bid\s*=\s*["']data["'][^>]*>""", RegexOption.IGNORE_CASE)
        private val INLINE_FIGURE = Regex("""\x10([^|\r\n]+)\|\d+\|\d+\x0e""")
        private val UNICODE_ESCAPE = Regex("""\\u([0-9a-fA-F]{4})""")
        private val IMAGE_FILE = Regex("""[\p{L}\p{M}\p{N}_-][\p{L}\p{M}\p{N}_.-]*\.(?:webp|png|jpe?g|gif|svg|avif)""", RegexOption.IGNORE_CASE)
        private val SAFE_PATH = Regex("""[\p{L}\p{M}\p{N}_./-]+""")
        private val CSS_URL = Regex("""url\(\s*["']?([^\s"')]+)["']?\s*\)""", RegexOption.IGNORE_CASE)
        private val CSS_IMPORT = Regex("""@import\s+["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val WHITESPACE = Regex("""\s+""")
        private val FIGURE_FOLDERS = setOf("fig", "stdimg", "alt-pages")
        private val ASSET_LINK_RELS = setOf("stylesheet", "icon", "shortcut", "apple-touch-icon", "modulepreload", "preload")
        private val LEGACY_FONT_TYPES = setOf("woff", "ttf", "otf")

        private fun normalizeBase(uri: URI): URI {
            val path = uri.rawPath.orEmpty()
            if (path.endsWith('/')) return uri
            return URI(uri.scheme, uri.userInfo, uri.host, uri.port, "$path/", null, null)
        }
    }
}
