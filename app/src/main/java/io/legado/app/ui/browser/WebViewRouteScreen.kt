package io.legado.app.ui.browser

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.http.CookieManager
import io.legado.app.help.http.CookieStore
import io.legado.app.help.http.handleRenderProcessGone
import io.legado.app.help.source.SourceVerificationHelp
import io.legado.app.model.Download
import io.legado.app.ui.association.OnLineImportActivity
import io.legado.app.ui.book.readaloud.ReadAloudVoiceSheet
import io.legado.app.ui.book.readaloud.player.ReadAloudVoiceItemUi
import io.legado.app.ui.rss.read.VisibleWebViewCompose
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.modalBottomSheet.OptionCard
import io.legado.app.ui.widget.components.modalBottomSheet.OptionSheet
import io.legado.app.ui.widget.components.progressIndicator.AppLinearProgressIndicator
import io.legado.app.ui.widget.components.topbar.GlassSmallTopAppBar
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.openUrl
import io.legado.app.utils.sendToClip
import io.legado.app.utils.toastOnUi
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch
import org.apache.commons.text.StringEscapeUtils
import org.jsoup.Jsoup
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import android.webkit.CookieManager as AndroidCookieManager

// MissingOnRenderProcessGone：该规则按 Java PSI 查构造调用，看不到 Kotlin 匿名对象里的 override。
@SuppressLint("SetJavaScriptEnabled", "WebViewClientOnReceivedSslError", "MissingOnRenderProcessGone")
@Composable
fun WebViewRouteScreen(
    intent: Intent,
    viewModel: WebViewModel,
    onFinish: () -> Unit,
    onImportBookSource: (String) -> Unit,
) {
    val context = LocalContext.current
    var ready by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var cloudflareChallenge by remember { mutableStateOf(false) }
    var pageTitle by remember { mutableStateOf<String?>(null) }
    var imageUrlToSave by remember { mutableStateOf<String?>(null) }
    var pendingDownload by remember { mutableStateOf<Pair<String, String>?>(null) }
    // 朗读本页：云音色选择面板
    var showReadAloudVoiceSheet by remember { mutableStateOf(false) }
    val cloudVoiceItems = remember { mutableStateListOf<ReadAloudVoiceItemUi>() }
    var cloudVoices by remember { mutableStateOf<List<ReadAloudVoice>>(emptyList()) }
    var selectedCloudVoice by remember { mutableStateOf<ReadAloudVoice?>(null) }
    // 广告屏蔽开关（持久化到 LocalConfig）
    var adBlockEnabled by remember { mutableStateOf(LocalConfig.browserAdBlock) }
    val snackbarHostState = remember { SnackbarHostState() }
    val readAloudScope = rememberCoroutineScope()
    val loadingText = stringResource(R.string.loading)
    val refreshDescription = stringResource(R.string.refresh)
    val openInBrowserDescription = stringResource(R.string.open_in_browser)
    val copyUrlDescription = stringResource(R.string.copy_url)
    val readAloudDescription = stringResource(R.string.read_aloud_this_page)
    val adBlockOnText = stringResource(R.string.ad_block_on)
    val adBlockOffText = stringResource(R.string.ad_block_off)
    val adBlockDescription = if (adBlockEnabled) adBlockOnText else adBlockOffText
    val confirmDescription = stringResource(R.string.ok)
    val selectOperationTitle = stringResource(R.string.select_operation)
    val saveActionText = stringResource(R.string.action_save)
    val downloadActionText = stringResource(R.string.action_download)

    LaunchedEffect(intent) {
        viewModel.initData(intent) { ready = true }
    }

    fun finishScreen() {
        if (viewModel.sourceVerificationEnable) {
            SourceVerificationHelp.checkResult(viewModel.sourceOrigin)
        }
        onFinish()
    }

    fun finishWithVerification() {
        val currentWebView = webView ?: return finishScreen()
        viewModel.saveVerificationResult(currentWebView, ::finishScreen)
    }

    fun handleBack() {
        if (viewModel.sourceVerificationEnable) {
            finishWithVerification()
        } else {
            finishScreen()
        }
    }

    BackHandler {
        when {
            webView?.canGoBack() == true && (webView?.copyBackForwardList()?.size
                ?: 0) > 1 -> webView?.goBack()

            else -> handleBack()
        }
    }

    AppScaffold(
        // WebView 是 interop view：内容不能作为 haze / 液态玻璃的采样源，否则网页会被反复录进
        // 离屏 GraphicsLayer 而闪烁（与 RSS 阅读页一致）
        disableContentSampling = true,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            GlassSmallTopAppBar(
                title = pageTitle ?: viewModel.sourceName.ifBlank {
                    intent.getStringExtra("title") ?: loadingText
                },
                navigationIcon = { TopBarNavigationButton(onClick = ::handleBack) },
                actions = {
                    TopBarActionButton(
                        onClick = {
                            adBlockEnabled = !adBlockEnabled
                            LocalConfig.browserAdBlock = adBlockEnabled
                            context.toastOnUi(
                                if (adBlockEnabled) adBlockOnText else adBlockOffText
                            )
                            webView?.reload()
                        },
                        imageVector = Icons.Default.Block,
                        contentDescription = adBlockDescription,
                        modifier = Modifier.alpha(if (adBlockEnabled) 1f else 0.4f),
                    )
                    TopBarActionButton(
                        onClick = {
                            viewModel.loadCloudVoices { voices ->
                                cloudVoices = voices
                                cloudVoiceItems.clear()
                                cloudVoiceItems.addAll(voices.map { voice ->
                                    ReadAloudVoiceItemUi(
                                        id = voice.id,
                                        name = voice.displayName.ifBlank { voice.speakerId },
                                        engineType = voice.engineType,
                                        engineId = voice.engineId,
                                        engineName = "云端 TTS",
                                        isSelected = selectedCloudVoice?.id == voice.id,
                                    )
                                })
                                showReadAloudVoiceSheet = cloudVoiceItems.isNotEmpty()
                                if (cloudVoiceItems.isEmpty()) {
                                    readAloudScope.launch {
                                        snackbarHostState.showSnackbar("还没有可用的云 TTS 音色，请先在朗读设置里添加")
                                    }
                                }
                            }
                        },
                        imageVector = Icons.Default.RecordVoiceOver,
                        contentDescription = readAloudDescription,
                    )
                    TopBarActionButton(
                        onClick = { webView?.reload() },
                        imageVector = Icons.Default.Refresh,
                        contentDescription = refreshDescription,
                    )
                    TopBarActionButton(
                        onClick = {
                            val currentUrl = webView?.url
                            val externalUrl = currentUrl
                                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                                ?: viewModel.baseUrl
                            context.openUrl(externalUrl)
                        },
                        imageVector = Icons.Default.OpenInBrowser,
                        contentDescription = openInBrowserDescription,
                    )
                    TopBarActionButton(
                        onClick = {
                            val currentUrl = webView?.url.orEmpty()
                                .takeIf { it.isNotBlank() }
                                ?: viewModel.baseUrl
                            context.sendToClip(currentUrl)
                        },
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = copyUrlDescription,
                    )
                    TopBarActionButton(
                        onClick = ::finishWithVerification,
                        imageVector = Icons.Default.Check,
                        contentDescription = confirmDescription,
                    )
                },
            )
        },
    ) { paddingValues ->
        Box(Modifier
            .fillMaxSize()
            .padding(paddingValues)) {
            if (ready) {
                VisibleWebViewCompose(
                    modifier = Modifier.fillMaxSize(),
                    onCreated = { createdWebView ->
                        createdWebView.apply {
                            settings.apply {
                                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                                domStorageEnabled = true
                                allowContentAccess = true
                                useWideViewPort = true
                                loadWithOverviewMode = true
                                builtInZoomControls = true
                                displayZoomControls = false
                                javaScriptEnabled = true
                                viewModel.headerMap[AppConst.UA_NAME]?.let {
                                    userAgentString = it
                                }
                            }
                            isClickable = true
                            isFocusable = true
                            isFocusableInTouchMode = true
                            val currentWebView = this
                            AndroidCookieManager.getInstance().apply {
                                setAcceptCookie(true)
                                setAcceptThirdPartyCookies(currentWebView, true)
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ): WebResourceResponse? {
                                    if (!LocalConfig.browserAdBlock || request.isForMainFrame) return null
                                    return if (isAdResource(request.url)) {
                                        WebResourceResponse(
                                            "text/plain", "UTF-8",
                                            ByteArrayInputStream(byteArrayOf()),
                                        )
                                    } else null
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView,
                                    request: WebResourceRequest
                                ): Boolean = handleUrl(request.url)

                                @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                                override fun shouldOverrideUrlLoading(
                                    view: WebView,
                                    url: String,
                                ): Boolean = handleUrl(Uri.parse(url))

                                // 渲染进程被系统回收时默认会连带杀掉宿主进程
                                override fun onRenderProcessGone(
                                    view: WebView,
                                    detail: RenderProcessGoneDetail,
                                ): Boolean = view.handleRenderProcessGone()

                                private fun handleUrl(uri: Uri): Boolean {
                                    return when (uri.scheme) {
                                        "http", "https" -> false
                                        "legado", "yuedu" -> {
                                            val importUrl = uri.getQueryParameter("src")
                                            val isBookSourceImport = uri.path == "/bookSource" ||
                                                    (uri.path == "/importonline" &&
                                                            uri.host.equals("booksource", true))
                                            if (isBookSourceImport && !importUrl.isNullOrBlank()) {
                                                onImportBookSource(importUrl)
                                            } else {
                                                context.startActivity(
                                                    Intent(
                                                        context,
                                                        OnLineImportActivity::class.java
                                                    )
                                                        .setData(uri)
                                                )
                                            }
                                            true
                                        }

                                        else -> {
                                            context.openUrl(uri)
                                            true
                                        }
                                    }
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    viewModel.webCurrentUrl = url
                                    pageTitle = view.title
                                        ?.takeIf { it.isNotBlank() && it != url && it != view.url }
                                    AndroidCookieManager.getInstance().getCookie(url)
                                        ?.let { CookieStore.setCookie(url, it) }
                                    if (viewModel.sourceVerificationEnable) view.evaluateJavascript(
                                        "!!window._cf_chl_opt"
                                    ) {
                                        if (it == "true") {
                                            cloudflareChallenge = true
                                        } else if (cloudflareChallenge) {
                                            finishWithVerification()
                                        }
                                    }
                                }

                                override fun onReceivedSslError(
                                    view: WebView?,
                                    handler: SslErrorHandler?,
                                    error: android.net.http.SslError?
                                ) {
                                    handler?.proceed()
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            setOnLongClickListener {
                                val result = hitTestResult
                                if (result.type == WebView.HitTestResult.IMAGE_TYPE ||
                                    result.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
                                ) {
                                    imageUrlToSave = result.extra
                                    imageUrlToSave != null
                                } else false
                            }
                            setDownloadListener { url, _, contentDisposition, mimeType, _ ->
                                val encodedName = URLUtil.guessFileName(
                                    url,
                                    contentDisposition,
                                    mimeType,
                                )
                                val fileName = runCatching {
                                    URLDecoder.decode(encodedName, "UTF-8")
                                }.getOrDefault(encodedName)
                                pendingDownload = url to fileName
                            }
                            CookieManager.applyToWebView(viewModel.baseUrl)
                            val html = viewModel.html
                            if (html.isNullOrEmpty()) loadUrl(
                                viewModel.baseUrl,
                                viewModel.headerMap
                            )
                            else loadDataWithBaseURL(
                                viewModel.baseUrl,
                                html,
                                "text/html",
                                "utf-8",
                                viewModel.baseUrl
                            )
                            webView = this
                        }
                    },
                )
            }
            if (progress in 0..99) AppLinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
    OptionSheet(
        show = imageUrlToSave != null,
        onDismissRequest = { imageUrlToSave = null },
        title = selectOperationTitle,
    ) {
        OptionCard(
            icon = Icons.Default.Save,
            text = saveActionText,
            onClick = {
                val imageUrl = imageUrlToSave
                imageUrlToSave = null
                viewModel.saveImage(imageUrl)
            },
        )
    }
    ReadAloudVoiceSheet(
        show = showReadAloudVoiceSheet,
        voices = cloudVoiceItems.toImmutableList(),
        onDismissRequest = { showReadAloudVoiceSheet = false },
        onSelectVoice = { voiceId ->
            selectedCloudVoice = cloudVoices.firstOrNull { it.id == voiceId }
            val voice = selectedCloudVoice
            val currentWebView = webView
            if (voice == null || currentWebView == null) {
                readAloudScope.launch { snackbarHostState.showSnackbar("朗读未启动，请重试") }
            } else {
                // 优先取渲染后的 innerText：自带段落换行、已排除 script/style/隐藏元素。
                // 只有 innerText 为空（少数纯 canvas / 特殊结构页）才回退 outerHTML + Jsoup。
                val extractJs = "(function(){var e=document.body||document.documentElement;" +
                    "var t=e?(e.innerText||''):'';return t&&t.trim()?t:" +
                    "((document.documentElement&&document.documentElement.outerHTML)||'');})()"
                currentWebView.evaluateJavascript(extractJs) { raw ->
                    val decoded = runCatching {
                        StringEscapeUtils.unescapeJson(raw).replace("^\"|\"$".toRegex(), "")
                    }.getOrDefault("")
                    val text = if (decoded.trimStart().startsWith("<")) {
                        runCatching {
                            Jsoup.parse(decoded).apply {
                                select("script,style,nav,header,footer,aside,noscript").remove()
                            }.body().text()
                        }.getOrDefault("")
                    } else decoded
                    val pageName = pageTitle ?: currentWebView.title ?: "网页"
                    if (text.isBlank()) {
                        readAloudScope.launch { snackbarHostState.showSnackbar("没有可朗读的正文") }
                    } else {
                        viewModel.readPageAloud(text, pageName, voice)
                        readAloudScope.launch {
                            snackbarHostState.showSnackbar("开始朗读本页：${voice.displayName}")
                        }
                    }
                }
            }
        },
    )
    val download = pendingDownload
    LaunchedEffect(download) {
        download ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = download.second,
            actionLabel = downloadActionText,
            withDismissAction = true,
        )
        if (result == SnackbarResult.ActionPerformed) {
            Download.start(context, download.first, download.second)
        }
        if (pendingDownload == download) pendingDownload = null
    }
}

/**
 * 内置浏览器广告资源拦截：命中即用空响应，仅作用于子资源（主文档在调用方跳过）。
 * 采用域名精确 / 后缀匹配 + 少量高置信路径规则，宁可少拦也不误伤正文。
 */
private val adBlockHosts = listOf(
    "googleadservices.com", "googlesyndication.com", "google-analytics.com",
    "doubleclick.net", "adservice.google.com", "admob.com",
    "scorecardresearch.com", "quantserve.com", "amazon-adsystem.com",
    "taboola.com", "outbrain.com", "criteo.com", "pubmatic.com",
    "hm.baidu.com", "cpro.baidu.com", "cnzz.com", "umeng.com",
)
// 广告域名常见前缀（以点结尾），如 ads.example.com / ad.track.net
private val adHostPrefixes = listOf("ads.", "ad.", "advert.", "adtrack.", "adserver.", "adnetwork.", "stat.")
// 高置信路径片段（避免 /ad 误伤 address/adapter 等）
private val adPathMarkers = listOf(
    "/ads/", "/advert", "/banner", "/popunder", "/popup.js", "/show_ads",
    "/google_ad", "/doubleclick", "/track.aspx", "/analytics.js",
)

private fun isAdResource(url: Uri): Boolean {
    val host = url.host?.lowercase() ?: return false
    if (adBlockHosts.any { host == it || host.endsWith(".$it") }) return true
    if (adHostPrefixes.any { host.startsWith(it) }) return true
    val path = url.path?.lowercase().orEmpty()
    if (adPathMarkers.any { path.contains(it) }) return true
    val last = url.lastPathSegment?.lowercase().orEmpty()
    return last in setOf("ad.js", "ads.js", "show_ads.js", "analytics.js", "hm.gif")
}
