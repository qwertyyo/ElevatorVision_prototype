package com.example.elevatorvision.kijun

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class KijunResourcesTest {
    private val base = URI("https://qwertyyo.github.io/kijun/")
    private val resources = KijunResources(base)

    @Test
    fun extractsAllFigureFoldersIncludingAlternativeCriteriaAndInlineMarkers() {
        val html = """
            <!doctype html>
            <html>
            <head>
              <link rel="stylesheet" href="https://fonts.googleapis.com/css2?family=IBM+Plex+Sans+KR&display=swap">
              <link rel="stylesheet" href="katex/katex.min.css">
              <script src="katex/katex.min.js"></script>
            </head>
            <body>
              <script id="data" type="application/json">
              {
                "b22": [{"text": "본문 \u0010hel_p19_0.webp|600|400\u000e 및 \u0010stb_p48_0.webp|500|300\u000e"}],
                "es_figures": {"1": {"file": "es_figure_Ⅰ_2.webp"}},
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
                "law": [{"title": "보기\" src=\"/LSW/images/button/btn_more_bu.gif\" /><img src=\"fig/should_not_match.webp\">"}]
              }
              </script>
              <script>const s = `<img src="fig/${'$'}{f.file}">`;</script>
            </body>
            </html>
        """.trimIndent()

        val found = resources.fromIndex(html)
        val requiredPaths = found.filterNot { it.optional }.map { it.path }.toSet()
        val optionalPaths = found.filter { it.optional }.map { it.path }.toSet()

        assertEquals(
            setOf(
                "katex/katex.min.css",
                "katex/katex.min.js",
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
                "alt-pages/mobile-01.webp"
            ),
            requiredPaths
        )
        assertFalse(requiredPaths.contains("fig/object-08c8cf38dd78a4d2.webp"))
        assertFalse(requiredPaths.contains("fig/should_not_match.webp"))
        assertEquals(1, optionalPaths.size)
        assertTrue(optionalPaths.single().startsWith(".external/"))
        assertTrue(optionalPaths.single().endsWith(".css"))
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
        assertFalse(fromWebView.optional)
    }

    @Test
    fun stylesheetPrefersWoff2OverLegacyFontsAndMarksExternalFontsOptional() {
        val katexSheet = resources.siteFile("katex/katex.min.css")
        val katexCss = """
            @font-face {
              src: url(fonts/KaTeX_Main-Regular.woff2) format("woff2"),
                   url(fonts/KaTeX_Main-Regular.woff) format("woff"),
                   url(fonts/KaTeX_Main-Regular.ttf) format("truetype");
            }
        """.trimIndent()
        val katexAssets = resources.fromStylesheet(katexSheet, katexCss)
        assertEquals(setOf("katex/fonts/KaTeX_Main-Regular.woff2"), katexAssets.map { it.path }.toSet())
        assertTrue(katexAssets.none { it.optional })

        val googleSheet = resources.request("https://fonts.googleapis.com/css2?family=IBM+Plex+Sans+KR")!!
        val googleCss = "@font-face { src: url(https://fonts.gstatic.com/s/ibmplexsanskr/v10/sample.ttf) format('truetype'); }"
        val googleFonts = resources.fromStylesheet(googleSheet, googleCss)
        assertEquals(1, googleFonts.size)
        assertTrue(googleFonts.single().optional)
        assertTrue(googleFonts.single().path.endsWith(".ttf"))
    }
}
