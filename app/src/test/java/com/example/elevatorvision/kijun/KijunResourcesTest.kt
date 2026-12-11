package com.example.elevatorvision.kijun

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class KijunResourcesTest {
    private val base = URI("https://qwertyyo.github.io/kijun/")
    private val resources = KijunResources(base)

    @Test
    fun extractsAllFigureFoldersIncludingAlternativeCriteriaAndDoubleEncodedTables() {
        val html = """
            <!doctype html>
            <html>
            <head>
              <link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=IBM+Plex+Sans+KR&display=swap">
              <link rel="stylesheet" href="katex/katex.min.css">
              <link rel="canonical" href="ignored_canonical.html">
              <link rel="preconnect" href="https://qwertyyo.github.io/kijun/ignored_preconnect.html">
              <!-- <img src="fig/commented_out.webp"> -->
              <script src="katex/katex.min.js"></script>
            </head>
            <body>
              <img data-src="fig/ignored_data_src.webp" src="fig/real_img.webp">
              <img srcset="fig/set_a.webp${'\t'}1x, fig/set_b.webp
2x">
              <script id="data" type="application/json">
              {
                "b22": [{"text": "본문 \u0010hel_p19_0.webp|600|400\u000e 및 \u0010stb_p48_0.webp|500|300\u000e"}],
                "es_figures": {"1": {"file": "es_figure_Ⅰ_2.webp"}, "bad": {"file": ".hidden.webp"}, "dots": {"file": "..webp"}},
                "std": [{"img": [["std-9_abc.webp", 10, 600, 400]]}],
                "ref_assets": {
                  "a": {"pages": [{"file": "ref_default.webp"}, {"file": "ref_blank.webp", "folder": ""}, {"file": "ref_null.webp", "folder": null}]},
                  "b": {"pages": [{"file": "stb_p415_0.webp", "folder": "stdimg"}]}
                },
                "alternative_criteria": {
                  "media": {
                    "m1": {"file": "object-08c8cf38dd78a4d2.webp", "width": 161, "height": 226},
                    "m2": {"file": "object-0e80b651a6d5de0f.webp", "width": 8880, "height": 3720}
                  },
                  "topics": [
                    {
                      "id": "alt-cargo",
                      "versions": [
                        {
                          "pages": [
                            ["cargo-01.webp", 1323, 1872],
                            ["mobile-01.webp", 1323, 1872]
                          ]
                        }
                      ]
                    }
                  ]
                },
                "law": [
                  {"title": "보기\" src=\"/LSW/images/button/btn_more_bu.gif\" /><img src=\"fig/should_not_match.webp\">"},
                  {"text": "도안\n\u2063TBL{\"rows\":[[{\"t\":\"\\u0010law-rule-byl5-kc1.webp|300|452\\u000eKC\\u0011\"}]]}"},
                  {"text": "도안2\n\u2063TBL{\"rows\":[[{\"t\":\"\\u0010es_\\u2160_\\uAC00.webp|300|452\\u000E\"}]]}"}
                ]
              }
              </script>
              <script>const s = `<img src="fig/inline_script_should_ignore.webp">`;</script>
            </body>
            </html>
        """.trimIndent()

        val found = resources.fromIndex(html).map { it.path }.toSet()

        assertEquals(
            setOf(
                "katex/katex.min.css",
                "katex/katex.min.js",
                "fig/real_img.webp",
                "fig/set_a.webp",
                "fig/set_b.webp",
                "fig/hel_p19_0.webp",
                "stdimg/stb_p48_0.webp",
                "fig/es_figure_Ⅰ_2.webp",
                "stdimg/std-9_abc.webp",
                "fig/ref_default.webp",
                "fig/ref_blank.webp",
                "fig/ref_null.webp",
                "stdimg/stb_p415_0.webp",
                "alt-pages/object-08c8cf38dd78a4d2.webp",
                "alt-pages/object-0e80b651a6d5de0f.webp",
                "alt-pages/cargo-01.webp",
                "alt-pages/mobile-01.webp",
                "fig/law-rule-byl5-kc1.webp",
                "fig/es_Ⅰ_가.webp"
            ),
            found
        )
        assertFalse(found.contains("fig/object-08c8cf38dd78a4d2.webp"))
        assertFalse(found.contains("fig/should_not_match.webp"))
        assertFalse(found.contains("fig/commented_out.webp"))
        assertFalse(found.contains("fig/ignored_data_src.webp"))
        assertFalse(found.contains("fig/inline_script_should_ignore.webp"))
        assertFalse(found.contains("ignored_canonical.html"))
        assertFalse(found.contains("ignored_preconnect.html"))
        assertFalse(found.contains("fig/.hidden.webp"))
        assertFalse(found.contains("fig/..webp"))
    }

    @Test
    fun classifiesExternalGoogleFontsCaseInsensitivelyAndAllowsSiteResources() {
        assertEquals(
            ExternalFontKind.STYLESHEET,
            resources.externalFontKind("https://fonts.googleapis.com/css2?family=IBM+Plex+Sans+KR")
        )
        assertEquals(
            ExternalFontKind.STYLESHEET,
            resources.externalFontKind("HTTPS://FONTS.GOOGLEAPIS.COM/css2?family=Noto+Sans+KR")
        )
        assertEquals(
            ExternalFontKind.BINARY,
            resources.externalFontKind("https://fonts.gstatic.com/s/ibmplexsanskr/v11/sample.ttf")
        )
        assertEquals(
            ExternalFontKind.BINARY,
            resources.externalFontKind("HTTPS://FONTS.GSTATIC.COM/s/sample.woff2")
        )
        assertNull(resources.externalFontKind("http://fonts.googleapis.com/css2?family=IBM"))
        assertNull(resources.externalFontKind("https://qwertyyo.github.io/kijun/katex/fonts/KaTeX_Main-Regular.woff2"))
        assertTrue(resources.isBlockedExternalFont("HTTPS://FONTS.GSTATIC.COM/s/sample.ttf"))
        assertFalse(resources.isBlockedExternalFont("https://qwertyyo.github.io/kijun/katex/fonts/KaTeX_Main-Regular.woff2"))
        assertNull(resources.request("https://fonts.googleapis.com/css2?family=IBM+Plex+Sans+KR"))
    }

    @Test
    fun normalizesBaseUriAndValidatesUrlEdgeCases() {
        val noSlashResources = KijunResources(URI("https://qwertyyo.github.io/kijun"))
        assertEquals("fig/a.webp", noSlashResources.siteFile("fig/a.webp").path)

        assertEquals(
            "fig/a.webp",
            resources.request("HTTPS://QWERTYYO.GITHUB.IO:443/kijun/fig/a.webp")?.path
        )
        assertNull(resources.request("https://qwertyyo.github.io:8443/kijun/fig/a.webp"))
        assertNull(resources.request(" #section"))
        assertNull(resources.request("#top"))
        assertNull(resources.request("https://qwertyyo.github.io/kijun/.meta/index.html.etag"))
        assertNull(resources.request("https://qwertyyo.github.io/kijun/../other/file.html"))
        assertNull(resources.request("https://qwertyyo.github.io/kijun/fig/.dotfile.webp"))
    }

    @Test
    fun roundTripsPercentEncodedRomanNumeralFigureRequests() {
        val fromSite = resources.siteFile("fig/es_figure_Ⅰ_2.webp")
        assertEquals(
            "https://qwertyyo.github.io/kijun/fig/es_figure_%E2%85%A0_2.webp",
            fromSite.url.toASCIIString()
        )
        val fromWebView = resources.request("https://qwertyyo.github.io/kijun/fig/es_figure_%E2%85%A0_2.webp")
        assertNotNull(fromWebView)
        assertEquals(fromSite.path, fromWebView!!.path)
        assertEquals(fromSite.url, fromWebView.url)
    }

    @Test
    fun stylesheetPrefersWoff2IgnoresCommentsAndHandlesExtensionlessPaths() {
        val katexSheet = resources.siteFile("katex/katex.min.css")
        val katexCss = """
            /* @font-face { src: url(fonts/CommentedOut.woff2); } */
            @font-face {
              src: url(fonts/KaTeX_Main-Regular.woff2) format("woff2"),
                   url(fonts/KaTeX_Main-Regular.woff) format("woff"),
                   url(fonts/KaTeX_Main-Regular.ttf) format("truetype");
            }
            .x { background: url(fonts/noext); }
        """.trimIndent()
        val katexAssets = resources.fromStylesheet(katexSheet, katexCss)
        assertEquals(
            setOf("katex/fonts/KaTeX_Main-Regular.woff2", "katex/fonts/noext"),
            katexAssets.map { it.path }.toSet()
        )
    }
}
