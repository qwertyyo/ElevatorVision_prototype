package com.example.elevatorvision.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.elevatorvision.kijun.KijunClassMap
import com.example.elevatorvision.kijun.KijunSiteCache
import com.example.elevatorvision.ui.theme.DetectionAccent
import com.example.elevatorvision.ui.theme.ElevatorColors
import com.example.elevatorvision.ui.theme.LocalElevatorColors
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
    var refreshTick by remember { mutableIntStateOf(0) }
    val online = remember(refreshTick) { cache.isOnline() }
    val hasIndex = remember(refreshTick) { cache.hasIndex() }
    val hasComplete = remember(refreshTick) { cache.hasCompleteOfflineCopy() }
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
                val offlineLabel = when {
                    hasComplete -> "오프라인 저장본"
                    hasIndex -> "오프라인 저장본(그림 미포함)"
                    else -> "오프라인"
                }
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

        if (!online && !hasIndex) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        "인터넷에 연결된 상태에서 한 번 열어야\n오프라인에서도 볼 수 있습니다.",
                        color = colors.textSecondary,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center
                    )
                    TextButton(onClick = { refreshTick++ }) {
                        Text("다시 시도", color = colors.blueText, fontWeight = FontWeight.SemiBold)
                    }
                }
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
 * Activity 범위에서 검사기준 WebView 1개를 미리 띄우고 재사용한다.
 * 10 MB짜리 index.html과 5 MB 검색 JSON을 화면 진입마다 다시 파싱하지 않기 위함이다.
 */
internal class KijunWebViewPool(private val activityContext: Context) {
    private var webView: WebView? = null
    @Volatile
    private var activeCache: KijunSiteCache? = null
    private var loadedSnapshotId: String? = null
    private var loadingUrl: Boolean = false
    private var pageLoaded: Boolean = false
    private var mainFrameError: Boolean = false
    private var acquired: Boolean = false
    private var wasEmbedded: Boolean = false
    private var currentQuery: String? = null
    private var currentColors: ElevatorColors? = null
    private var onReady: (() -> Unit)? = null
    private var onLoadError: (() -> Unit)? = null
    private var loadGeneration: Int = 0

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(cache: KijunSiteCache, colors: ElevatorColors): WebView {
        activeCache = cache
        currentColors = colors
        webView?.let { return it }
        return WebView(activityContext).apply {
            setBackgroundColor(colors.background.toArgb())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true   // 사이트가 검색어·기준일·현장용어를 localStorage에 둔다
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? = activeCache?.intercept(request)

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    mainFrameError = false
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (request.isForMainFrame) {
                        mainFrameError = true
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse
                ) {
                    if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                        mainFrameError = true
                    }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (view !== webView) return
                    val base = activeCache?.baseUrl
                    if (mainFrameError || !isSitePage(url, base)) {
                        loadingUrl = false
                        pageLoaded = false
                        onLoadError?.invoke()
                        return
                    }
                    val gen = loadGeneration
                    val ranQuery = currentQuery
                    val ranLight = currentColors?.light
                    val resetFromEmbedded = ranQuery == null && wasEmbedded
                    val setupColors = currentColors ?: colors
                    view.evaluateJavascript(setupScript(ranQuery, setupColors, resetFromEmbedded)) { result ->
                        if (gen != loadGeneration || view !== webView) return@evaluateJavascript
                        loadingUrl = false
                        if (result == "true") {
                            pageLoaded = true
                            view.clearHistory()
                            if (ranQuery != null) wasEmbedded = true else if (resetFromEmbedded) wasEmbedded = false
                            if (acquired) {
                                // Acquire may have arrived while setupScript was running with warm-up args.
                                if (currentQuery != ranQuery || currentColors?.light != ranLight) {
                                    applyCurrentSetup(view)
                                } else {
                                    onReady?.invoke()
                                }
                            } else {
                                view.onPause()
                            }
                        } else {
                            pageLoaded = false
                            onLoadError?.invoke()
                        }
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    val errorCallback = onLoadError
                    resetAfterRendererCrash(view)
                    errorCallback?.invoke()
                    return true
                }

                // 사이트 밖 링크는 외부 브라우저로
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val base = activeCache?.baseUrl ?: return false
                    if (request.url.toString().startsWith(base)) return false
                    runCatching { activityContext.startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                    return true
                }
            }
            webView = this
        }
    }

    /** 첫 화면이 여유 있을 때 로컬 저장본을 미리 파싱해 두어 진입 지연을 없앤다. */
    fun warmUp(cache: KijunSiteCache, colors: ElevatorColors) {
        if (acquired) return
        val snapshotId = cache.currentSnapshotId()
        val prevLight = currentColors?.light
        val wv = ensureWebView(cache, colors)
        if (pageLoaded && !mainFrameError && loadedSnapshotId == snapshotId && isSitePage(wv.url, cache.baseUrl)) {
            if (prevLight != colors.light) {
                wv.setBackgroundColor(colors.background.toArgb())
                wv.evaluateJavascript(themeOnlyScript(colors), null)
            }
            return
        }
        if (loadingUrl && loadedSnapshotId == snapshotId) return
        startFreshLoad(wv, cache, snapshotId)
    }

    fun acquire(
        cache: KijunSiteCache,
        query: String?,
        colors: ElevatorColors,
        forceReload: Boolean = false,
        onReadyCallback: () -> Unit,
        onErrorCallback: () -> Unit
    ): WebView {
        val snapshotId = cache.currentSnapshotId()
        val wv = ensureWebView(cache, colors)
        (wv.parent as? ViewGroup)?.removeView(wv)
        acquired = true
        wv.onResume()
        wv.setBackgroundColor(colors.background.toArgb())
        val switchingMode = (query != null) != wasEmbedded
        currentQuery = query
        currentColors = colors
        onReady = onReadyCallback
        onLoadError = onErrorCallback

        val snapshotChanged = loadedSnapshotId != snapshotId
        val validUrl = isSitePage(wv.url, cache.baseUrl)
        if (!forceReload && pageLoaded && !mainFrameError && !snapshotChanged && validUrl) {
            if (switchingMode) {
                wv.clearHistory()
            }
            applyCurrentSetup(wv)
        } else if (forceReload || !loadingUrl || snapshotChanged || mainFrameError || !validUrl) {
            startFreshLoad(wv, cache, snapshotId)
        }
        return wv
    }

    fun update(query: String?, colors: ElevatorColors) {
        val wv = webView ?: return
        if (!acquired) return
        wv.setBackgroundColor(colors.background.toArgb())
        val queryChanged = currentQuery != query
        val themeChanged = currentColors?.light != colors.light
        currentQuery = query
        currentColors = colors
        if (!pageLoaded) return
        if (themeChanged) {
            applyCurrentSetup(wv)
        } else if (queryChanged && query != null) {
            wv.evaluateJavascript(searchScript(query), null)
        }
    }

    fun release(wv: WebView, wasQueryEmbedded: Boolean) {
        (wv.parent as? ViewGroup)?.removeView(wv)
        if (wv !== webView) return
        acquired = false
        wasEmbedded = wasQueryEmbedded
        currentQuery = null
        onReady = null
        onLoadError = null
        if (pageLoaded) {
            wv.onPause()
        }
    }

    fun onHostPause() {
        webView?.onPause()
    }

    fun onHostResume() {
        if (acquired || loadingUrl) {
            webView?.onResume()
        }
    }

    fun destroy() {
        loadGeneration++
        onReady = null
        onLoadError = null
        webView?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.destroy()
        }
        webView = null
        activeCache = null
        loadedSnapshotId = null
        loadingUrl = false
        pageLoaded = false
        mainFrameError = false
        acquired = false
        wasEmbedded = false
        currentQuery = null
    }

    private fun startFreshLoad(wv: WebView, cache: KijunSiteCache, snapshotId: String?) {
        loadGeneration++
        pageLoaded = false
        loadingUrl = true
        mainFrameError = false
        loadedSnapshotId = snapshotId
        wv.onResume()
        wv.loadUrl(cache.baseUrl)
    }

    private fun resetAfterRendererCrash(deadView: WebView) {
        loadGeneration++
        (deadView.parent as? ViewGroup)?.removeView(deadView)
        runCatching { deadView.destroy() }
        if (deadView === webView) {
            webView = null
            loadedSnapshotId = null
            loadingUrl = false
            pageLoaded = false
            mainFrameError = true
            acquired = false
            wasEmbedded = false
            currentQuery = null
            onReady = null
            onLoadError = null
        }
    }

    private fun applyCurrentSetup(view: WebView) {
        val colors = currentColors ?: return
        val query = currentQuery
        val resetFromEmbedded = query == null && wasEmbedded
        val gen = loadGeneration
        view.evaluateJavascript(setupScript(query, colors, resetFromEmbedded)) { result ->
            if (gen != loadGeneration || view !== webView) return@evaluateJavascript
            if (result == "true") {
                if (query != null) wasEmbedded = true else if (resetFromEmbedded) wasEmbedded = false
                onReady?.invoke()
            } else {
                pageLoaded = false
                onLoadError?.invoke()
            }
        }
    }
}

internal val LocalKijunWebViewPool = staticCompositionLocalOf<KijunWebViewPool?> { null }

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
    val latestQuery by rememberUpdatedState(query)
    val pool = LocalKijunWebViewPool.current
    var retryNonce by remember { mutableIntStateOf(0) }
    var ready by remember(retryNonce) { mutableStateOf(false) }
    var loadError by remember(retryNonce) { mutableStateOf(false) }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        key(retryNonce) {
            if (pool != null) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = {
                        val wv = pool.acquire(
                            cache = cache,
                            query = query,
                            colors = colors,
                            forceReload = retryNonce > 0,
                            onReadyCallback = {
                                loadError = false
                                ready = true
                            },
                            onErrorCallback = {
                                ready = false
                                loadError = true
                            }
                        )
                        wv.visibility = if (ready && !loadError) View.VISIBLE else View.INVISIBLE
                        onWebView(wv)
                        wv
                    },
                    update = { wv ->
                        wv.visibility = if (ready && !loadError) View.VISIBLE else View.INVISIBLE
                        pool.update(query, colors)
                    },
                    onRelease = { wv ->
                        onWebView(null)
                        pool.release(wv, wasQueryEmbedded = latestQuery != null)
                    }
                )
            } else {
                val bg = colors.background.toArgb()
                var fallbackMainFrameError by remember { mutableStateOf(false) }
                var fallbackLastLight by remember { mutableStateOf(colors.light) }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            tag = query
                            setBackgroundColor(bg)
                            visibility = View.INVISIBLE
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView,
                                    request: WebResourceRequest
                                ): WebResourceResponse? = cache.intercept(request)

                                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                                    fallbackMainFrameError = false
                                }

                                override fun onReceivedError(
                                    view: WebView,
                                    request: WebResourceRequest,
                                    error: WebResourceError
                                ) {
                                    if (request.isForMainFrame) fallbackMainFrameError = true
                                }

                                override fun onReceivedHttpError(
                                    view: WebView,
                                    request: WebResourceRequest,
                                    errorResponse: WebResourceResponse
                                ) {
                                    if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                                        fallbackMainFrameError = true
                                    }
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    if (fallbackMainFrameError || !isSitePage(url, cache.baseUrl)) {
                                        ready = false
                                        loadError = true
                                        return
                                    }
                                    view.evaluateJavascript(
                                        setupScript(view.tag as String?, colors, resetFromEmbedded = false)
                                    ) { result ->
                                        if (result == "true") {
                                            loadError = false
                                            ready = true
                                            view.visibility = View.VISIBLE
                                        } else {
                                            ready = false
                                            loadError = true
                                        }
                                    }
                                }

                                override fun onRenderProcessGone(
                                    view: WebView,
                                    detail: RenderProcessGoneDetail
                                ): Boolean {
                                    onWebView(null)
                                    (view.parent as? ViewGroup)?.removeView(view)
                                    runCatching { view.destroy() }
                                    ready = false
                                    loadError = true
                                    return true
                                }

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
                        val themeChanged = fallbackLastLight != colors.light
                        val queryChanged = query != null && webView.tag != query
                        if (queryChanged) {
                            webView.tag = query
                        }
                        if (ready && !loadError) {
                            if (themeChanged) {
                                fallbackLastLight = colors.light
                                webView.evaluateJavascript(
                                    setupScript(query, colors, resetFromEmbedded = false),
                                    null
                                )
                            } else if (queryChanged) {
                                query?.let { webView.evaluateJavascript(searchScript(it), null) }
                            }
                        } else if (themeChanged) {
                            fallbackLastLight = colors.light
                        }
                    },
                    onRelease = { webView ->
                        onWebView(null)
                        webView.stopLoading()
                        webView.destroy()
                    }
                )
            }
        }

        if (loadError) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(horizontal = 24.dp)
            ) {
                Text(
                    "검사기준 페이지를 불러오지 못했습니다.",
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center
                )
                TextButton(onClick = { retryNonce++ }) {
                    Text("다시 시도", color = colors.blueText, fontWeight = FontWeight.SemiBold)
                }
            }
        } else if (!ready) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(26.dp),
                    color = colors.blue,
                    strokeWidth = 2.5.dp
                )
                Text("검사기준 불러오는 중...", color = colors.textSecondary, fontSize = 13.sp)
            }
        }
    }
}

private fun isSitePage(url: String?, base: String?): Boolean {
    if (url.isNullOrBlank() || base.isNullOrBlank()) return false
    val stripped = url.substringBefore('#').substringBefore('?')
    return stripped.startsWith(base)
}

private fun themeJson(colors: ElevatorColors): JSONObject {
    fun Color.cssHex() = "#" + (toArgb() and 0xFFFFFF).toString(16).padStart(6, '0')
    return JSONObject()
        .put("theme", if (colors.light) "light" else "dark")
        .put("bg", colors.background.cssHex())
        .put("surface", colors.surface.cssHex())
        .put("fg", colors.textPrimary.cssHex())
        .put("muted", colors.textSecondary.cssHex())
        .put("line", colors.outline.cssHex())
        .put("accent", colors.blue.cssHex())
        .put("accentSoft", colors.blueSoft.cssHex())
}

private fun themeOnlyScript(colors: ElevatorColors): String =
    "(function () { if (window.KIJUN) window.KIJUN.setTheme(${themeJson(colors)}); })();"

private fun setupScript(query: String?, colors: ElevatorColors, resetFromEmbedded: Boolean): String {
    val theme = themeJson(colors)

    val modeScript = if (query != null) {
        """
        k.embed({ hideHeader: true, hideSub: true });
        if (!document.getElementById('ev-cards-only')) {
          var st = document.createElement('style');
          st.id = 'ev-cards-only';
          st.textContent = 'header.top, #status, .totop { display: none !important; } main { padding-top: 0 !important; }';
          document.head.appendChild(st);
        }
        var lb = document.querySelector('[data-lbclose]');
        if (lb) lb.click();
        k.search(${JSONObject.quote(query)}, 20);
        window.scrollTo(0, 0);
        """.trimIndent()
    } else {
        val resetSearch = if (resetFromEmbedded) "k.search('', 20); window.scrollTo(0, 0);" else ""
        """
        k.embed({ hideHeader: false, hideSub: false });
        var sub = document.querySelector('.brand .sub');
        if (sub) sub.hidden = false;
        var st = document.getElementById('ev-cards-only');
        if (st) st.remove();
        var lb = document.querySelector('[data-lbclose]');
        if (lb) lb.click();
        $resetSearch
        """.trimIndent()
    }

    return """
        (function () {
          var k = window.KIJUN;
          if (!k) return false;
          k.setTheme($theme);
          $modeScript
          return true;
        })();
    """.trimIndent()
}

private fun searchScript(query: String): String = """
    (function () {
      var k = window.KIJUN;
      if (!k) return;
      var lb = document.querySelector('[data-lbclose]');
      if (lb) lb.click();
      k.search(${JSONObject.quote(query)}, 20);
      window.scrollTo(0, 0);
    })();
""".trimIndent()
