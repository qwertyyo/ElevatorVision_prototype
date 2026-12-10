package com.example.elevatorvision.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.elevatorvision.ui.theme.LocalElevatorColors
import com.example.elevatorvision.kijun.KijunClassMap
import com.example.elevatorvision.kijun.KijunSiteCache
import com.example.elevatorvision.ui.theme.DetectionAccent
import com.example.elevatorvision.ui.theme.ElevatorColors
import org.json.JSONObject

/**
 * 부품의 검사기준을 통합검색 사이트(WebView)로 보여주는 바텀시트.
 * 클래스 → 검색어·근거 조항은 KijunClassMap, 사이트 주소·오프라인 저장본은 KijunSiteCache.
 * 기준/표준화/불합격 고르기는 사이트 자체의 출처 칩을 그대로 쓴다.
 *
 * className 이 클래스 키가 아니면(검색 화면에서 직접 친 말) 그 말 그대로 검색한다.
 * siblings 가 2개 이상이면 "이 사진의 다른 부품" 칩 줄을 보여 주고, 고르면 onSelectSibling 으로 알려 준다
 * (페이지를 새로 열지 않고 검색어만 바꾼다).
 */
@Composable
fun KijunSheet(
    className: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    eyebrow: String? = null,
    siblings: List<String> = emptyList(),
    selectedSibling: Int = -1,
    onSelectSibling: (Int) -> Unit = {}
) {
    val colors = LocalElevatorColors.current
    val context = LocalContext.current
    val entry = remember(className) {
        KijunClassMap.load(context)
        KijunClassMap.find(className)
    }
    val cache = remember { KijunSiteCache(context) }
    val online = remember { cache.isOnline() }
    val query = entry?.query ?: className

    BottomSheetScaffold(
        visible = true,
        onDismiss = onDismiss,
        eyebrow = eyebrow ?: "AI 인식 부품 · ${entry?.key ?: className}",
        eyebrowColor = if (colors.light) colors.blueText else DetectionAccent,
        title = entry?.nameKo ?: className,
        startExpanded = true,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(start = 4.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            InfoChip("검색어 ‘$query’")
            if (!entry?.clauses.isNullOrEmpty()) {
                InfoChip("근거 " + entry!!.clauses.joinToString(" · ") { it.num })
            }
            if (!online) {
                val offlineLabel = if (cache.hasCompleteOfflineCopy()) "오프라인 저장본" else "오프라인 저장본(그림 미포함)"
                InfoChip(offlineLabel, background = colors.offlineBg, color = colors.offlineFg)
            }
        }

        if (siblings.size > 1) {
            Text(
                "이 사진의 다른 부품",
                color = colors.textSecondary,
                fontSize = 12.sp,
                modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                siblings.forEachIndexed { i, label ->
                    PillChip(label, selected = i == selectedSibling, onClick = { onSelectSibling(i) })
                }
            }
        }

        if (!online && !cache.hasIndex()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "인터넷에 연결된 상태에서 한 번 열어야\n오프라인에서도 볼 수 있습니다.",
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center
                )
            }
        } else {
            KijunWebView(
                cache = cache,
                query = query,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
            )
        }
    }
}

/**
 * 통합검색 사이트에 앱의 테마를 적용한다. query가 있으면 제목줄을 숨기고 해당 부품을 검색한다.
 * onWebView로 뒤로가기용 WebView를 넘겨준다.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun KijunWebView(
    cache: KijunSiteCache,
    query: String?,
    modifier: Modifier = Modifier,
    onWebView: (WebView?) -> Unit = {}
) {
    val colors by rememberUpdatedState(LocalElevatorColors.current)
    val bg = colors.background.toArgb()
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                tag = query   // 지금 보여 줄 검색어. 페이지가 다 열린 뒤에도 이 값으로 검색한다
                setBackgroundColor(bg)
                // 테마와 부품 검색이 적용되기 전 사이트의 기본 화면이 잠깐 비치지 않게 한다.
                visibility = View.INVISIBLE
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true   // 사이트가 검색어·기준일·현장용어를 localStorage에 둔다
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? = cache.intercept(request)

                    override fun onPageFinished(view: WebView, url: String) {
                        view.evaluateJavascript(setupScript(view.tag as String?, colors)) {
                            view.visibility = View.VISIBLE
                        }
                    }

                    // 사이트 밖 링크는 외부 브라우저로
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        if (request.url.toString().startsWith(cache.baseUrl)) return false
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                        return true
                    }
                }
                loadUrl(if (query == null) cache.baseUrl else cache.baseUrl + "#q=" + Uri.encode(query))
                onWebView(this)
            }
        },
        update = { webView ->
            webView.setBackgroundColor(bg)
            // 시트 안에서 다른 부품을 고르면 페이지는 그대로 두고 검색어만 바꾼다
            if (query != null && webView.tag != query) {
                webView.tag = query
                webView.evaluateJavascript(searchScript(query), null)
            }
        },
        onRelease = { webView ->
            onWebView(null)
            webView.stopLoading()
            webView.destroy()
        }
    )
}

private fun setupScript(query: String?, colors: ElevatorColors): String {
    fun Color.cssHex() = "#" + (toArgb() and 0xFFFFFF).toString(16).padStart(6, '0')

    val theme = JSONObject()
        .put("theme", if (colors.light) "light" else "dark")
        .put("bg", colors.background.cssHex())
        .put("surface", colors.surface.cssHex())
        .put("fg", colors.textPrimary.cssHex())
        .put("muted", colors.textSecondary.cssHex())
        .put("line", colors.outline.cssHex())
        .put("accent", colors.blue.cssHex())
        .put("accentSoft", colors.blueSoft.cssHex())

    val embedded = if (query == null) "" else """
        k.embed({ hideHeader: true, hideSub: true });
        if (!document.getElementById('ev-cards-only')) {
          var st = document.createElement('style');
          st.id = 'ev-cards-only';
          st.textContent = 'header.top, #status, .totop { display: none !important; } main { padding-top: 0 !important; }';
          document.head.appendChild(st);
        }
        k.search(${JSONObject.quote(query)}, 20);
    """.trimIndent()

    return """
        (function () {
          var k = window.KIJUN;
          if (!k) return;
          k.setTheme($theme);
          $embedded
        })();
    """.trimIndent()
}

private fun searchScript(query: String): String =
    "window.KIJUN && window.KIJUN.search(${JSONObject.quote(query)}, 20);"
