package com.example.elevatorvision.kijun

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest

internal data class KijunResource(
    val url: URI,
    val path: String,
    val optional: Boolean = false
)

/** Resolves the resources used by KIJUN's HTML, search data and stylesheets. */
internal class KijunResources(private val base: URI) {
    fun siteFile(path: String): KijunResource =
        checkNotNull(resolve(base, path)) { "Invalid site path: $path" }

    fun request(url: String): KijunResource? = resolve(base, url)

    fun fromIndex(html: String): Set<KijunResource> = buildSet {
        val tag = DATA_TAG.find(html) ?: error("Missing KIJUN search data")
        val start = tag.range.last + 1
        val end = html.indexOf("</script", start, ignoreCase = true)
        check(end > start) { "Incomplete KIJUN search data" }

        // Scan only HTML/script tags outside the embedded JSON payload so stray snippets inside
        // scraped legal text are never misread as resource tags.
        collectTagResources(html.substring(0, tag.range.first), this)
        collectTagResources(html.substring(end), this)

        findFigures(JSONObject(html.substring(start, end)), this)
    }

    private fun collectTagResources(markup: String, into: MutableSet<KijunResource>) {
        for (tag in RESOURCE_TAG.findAll(markup)) {
            for (attribute in ASSET_ATTRIBUTE.findAll(tag.value)) {
                val name = attribute.groupValues[1]
                val value = attribute.groupValues[3]
                val urls = if (name.equals("srcset", ignoreCase = true)) {
                    value.split(',').map { it.trim().substringBefore(' ') }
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
                addFigure(value.folderOr("fig"), value.optString("file"), into)
                value.optJSONArray("img")?.let { images ->
                    for (i in 0 until images.length()) {
                        images.optJSONArray(i)?.let { addFigure("stdimg", it.optString(0), into) }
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
                addFigure(asset.folderOr("alt-pages"), asset.optString("file"), into)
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
                            is JSONArray -> addFigure("alt-pages", page.optString(0), into)
                            is JSONObject -> addFigure(page.folderOr("alt-pages"), page.optString("file"), into)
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
        if ('\u0010' !in text) return
        // KIJUN renders packed historical figures in fig/ and stb_ table images in stdimg/.
        for (match in INLINE_FIGURE.findAll(text)) {
            val file = match.groupValues[1]
            addFigure(if (file.startsWith("stb_")) "stdimg" else "fig", file, into)
        }
    }

    private fun JSONObject.folderOr(default: String): String {
        if (isNull("folder")) return default
        return optString("folder").ifBlank { default }
    }

    private fun addFigure(folder: String, file: String, into: MutableSet<KijunResource>) {
        if (folder in FIGURE_FOLDERS && IMAGE_FILE.matches(file)) {
            into += siteFile("$folder/$file")
        }
    }

    fun fromStylesheet(sheet: KijunResource, css: String): Set<KijunResource> {
        val references = (CSS_URL.findAll(css) + CSS_IMPORT.findAll(css))
            .mapNotNull { resolve(sheet.url, it.groupValues[1]) }
            .toSet()
        val woff2Stems = references.filter { it.path.endsWith(".woff2", ignoreCase = true) }
            .mapTo(mutableSetOf()) { it.path.substringBeforeLast('.') }
        // The site publishes WOFF2. Older font formats in KaTeX are fallback alternatives.
        return references.filterTo(mutableSetOf()) {
            it.path.substringAfterLast('.').lowercase() !in LEGACY_FONT_TYPES ||
                it.path.substringBeforeLast('.') !in woff2Stems
        }
    }

    private fun resolve(document: URI, value: String): KijunResource? {
        if (value.isBlank() || value.startsWith('#')) return null
        val url = try {
            document.resolve(URI(value.trim().replace("&amp;", "&", ignoreCase = true))).normalize()
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: java.net.URISyntaxException) {
            return null
        }
        if (url.scheme != "https" || url.userInfo != null || url.port != -1) return null
        val path = url.path ?: return null
        if (url.host == base.host && path.startsWith(base.path)) {
            val relative = path.removePrefix(base.path).ifEmpty { "index.html" }
            if (!SAFE_PATH.matches(relative) ||
                relative.split('/').any { it.isEmpty() || it.startsWith('.') }
            ) return null
            val requestUrl = URI.create(base.resolve(relative).toASCIIString())
            return KijunResource(requestUrl, relative)
        }

        val extension = when {
            url.host == "fonts.googleapis.com" && path in FONT_STYLESHEETS -> "css"
            url.host == "fonts.gstatic.com" && path.startsWith("/s/") &&
                path.substringAfterLast('.').lowercase() in FONT_TYPES -> path.substringAfterLast('.').lowercase()
            else -> return null
        }
        val requestUrl = URI(url.toASCIIString().substringBefore('#'))
        val key = MessageDigest.getInstance("SHA-256").digest(requestUrl.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        return KijunResource(requestUrl, ".external/$key.$extension", optional = true)
    }

    companion object {
        private val RESOURCE_TAG = Regex("""<(?:img|source|script|link)\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val ASSET_ATTRIBUTE = Regex("""\b(srcset|src|href)\s*=\s*(["'])(.*?)\2""", RegexOption.IGNORE_CASE)
        private val DATA_TAG = Regex("""<script\b[^>]*\bid\s*=\s*["']data["'][^>]*>""", RegexOption.IGNORE_CASE)
        private val INLINE_FIGURE = Regex("""\x10([^|\r\n]+)\|\d+\|\d+\x0e""")
        private val IMAGE_FILE = Regex("""[\p{L}\p{M}\p{N}_.-]+\.(?:webp|png|jpe?g|gif|svg|avif)""", RegexOption.IGNORE_CASE)
        private val SAFE_PATH = Regex("""[\p{L}\p{M}\p{N}_./-]+""")
        private val CSS_URL = Regex("""url\(\s*["']?([^\s"')]+)["']?\s*\)""", RegexOption.IGNORE_CASE)
        private val CSS_IMPORT = Regex("""@import\s+["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val FIGURE_FOLDERS = setOf("fig", "stdimg", "alt-pages")
        private val FONT_STYLESHEETS = setOf("/css", "/css2")
        private val LEGACY_FONT_TYPES = setOf("woff", "ttf", "otf")
        private val FONT_TYPES = LEGACY_FONT_TYPES + "woff2"
    }
}
