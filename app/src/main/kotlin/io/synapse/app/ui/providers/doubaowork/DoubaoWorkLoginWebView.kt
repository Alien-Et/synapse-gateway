package io.synapse.app.ui.providers.doubaowork

import android.annotation.SuppressLint
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

/**
 * 豆包工作的登录 WebView（全屏）。
 *
 * ## 只做一件事：把 Cookie 攒下来
 *
 * 豆包是纯 Cookie 会话，没有回调地址、没有 code 交换。所以这里不拦截任何请求，
 * 只在页面加载完成时读一次 `CookieManager`，攒到会话 Cookie（`sessionid` /
 * `sessionid_ss`）就交回上层。
 *
 * ## 为什么用户登录完还要等一会儿
 *
 * 登录成功后上游会连着跳几次（passport → chat），会话 Cookie 在**最后一次**
 * 跳转的响应里才种全。读早了只会拿到半截 Cookie，保存下来是「看起来登录了、
 * 一发消息就 401」。所以攒到之后再多等两轮，让后续跳转的 Cookie 也进来。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DoubaoWorkLoginDialog(
    onCookie: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var progress by remember { mutableStateOf(0f) }
    var statusText by remember { mutableStateOf("正在打开豆包…") }
    var webView by remember { mutableStateOf<WebView?>(null) }

    /** 读当前全部 Cookie（合并多个 doubao 域，对齐上游 All-in）；已经有会话 Cookie 时返回非空串。 */
    fun readCookie(): String {
        val manager = CookieManager.getInstance()
        val merged = LinkedHashMap<String, String>()
        for (url in listOf("https://doubao.com", "https://www.doubao.com", "https://www.doubao.com/chat/")) {
            val raw = runCatching { manager.getCookie(url) }.getOrNull().orEmpty()
            for (part in raw.split(';')) {
                val name = part.substringBefore('=', "").trim()
                val value = part.substringAfter('=', "").trim()
                if (name.isNotEmpty() && value.isNotEmpty()) merged[name] = value
            }
        }
        if (merged.isEmpty()) return ""
        val hasSession = merged["sessionid"]?.isNotEmpty() == true || merged["sessionid_ss"]?.isNotEmpty() == true
        if (!hasSession) return ""
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    LaunchedEffect(webView) {
        val view = webView ?: return@LaunchedEffect
        while (true) {
            delay(1000)
            val cookie = readCookie()
            if (cookie.isNotEmpty()) {
                // 会话 Cookie 到了，但后续跳转还会补种别的 Cookie，再等两轮
                statusText = "已登录，正在收集完整会话…"
                delay(2000)
                val finalCookie = readCookie().ifEmpty { cookie }
                onCookie(finalCookie)
                return@LaunchedEffect
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
            // 顶部栏独立占位：悬浮在右上角的关闭按钮会挡住豆包网页自己的「登录」按钮
            // （桌面布局的登录入口就在视口右上角），所以把关闭按钮收进顶部栏，不盖在 WebView 上。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "豆包工作登录",
                    color = Color(0xFF222222),
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color(0x11000000))
                        .clickable { onDismiss() }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(text = "✕", color = Color(0xFF333333))
                }
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.cacheMode = WebSettings.LOAD_DEFAULT
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        // 与上游 All-in 的豆包工作登录页对齐：桌面 UA 下页面按桌面视口布局，
                        // 不开 useWideViewPort / loadWithOverviewMode 会按 980px 默认宽度排版，
                        // 页面只渲染出骨架（白屏 + logo）。
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.javaScriptCanOpenWindowsAutomatically = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        @Suppress("DEPRECATION")
                        settings.allowFileAccessFromFileURLs = false
                        @Suppress("DEPRECATION")
                        settings.allowUniversalAccessFromFileURLs = false
                        // 桌面 UA：豆包的移动端页面会引导去下载 App，网页登录入口被藏起来
                        settings.userAgentString = DESKTOP_UA
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                Log.i(TAG, "豆包工作 WebView 开始加载：${url.orEmpty().take(200)}")
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                progress = 1f
                                if (statusText == "正在打开豆包…") statusText = "请在网页里完成登录"
                                Log.i(TAG, "豆包工作 WebView 加载完成：${url.orEmpty().take(200)}")
                                // 豆包页在 WebView 里 html/body 的 100% 与 100vh 都算成 0，页面塌成白屏，
                                // 加载完按 window.innerHeight 写死像素高度（见 FIX_PAGE_HEIGHT_JS）。
                                view?.evaluateJavascript(FIX_PAGE_HEIGHT_JS) { value ->
                                    Log.i(TAG, "豆包工作 WebView 高度修正：${value.orEmpty().take(160)}")
                                }
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: android.webkit.WebResourceError?,
                            ) {
                                if (request?.isForMainFrame != true) return
                                statusText = "网页加载失败（${error?.errorCode ?: -1}）"
                                Log.i(TAG, "豆包工作 WebView 加载错误：${request?.url} code=${error?.errorCode ?: -1} ${error?.description?.toString().orEmpty()}")
                            }

                            override fun onReceivedHttpError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                errorResponse: android.webkit.WebResourceResponse?,
                            ) {
                                Log.i(TAG, "豆包工作 WebView HTTP 错误：${request?.url} status=${errorResponse?.statusCode ?: -1}")
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val scheme = request?.url?.scheme?.lowercase().orEmpty()
                                // http(s) 全部放行：登录会经过 passport / sso 等多个跳转，
                                // 按域名白名单拦截会把登录跳转拦下来变成白屏。
                                // 只拦唤起外部 App 的非 http(s) scheme（intent:// / market:// 等）。
                                return scheme != "http" && scheme != "https"
                            }
                        }
                        webChromeClient = object : android.webkit.WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                progress = newProgress / 100f
                            }

                            override fun onConsoleMessage(message: android.webkit.ConsoleMessage?): Boolean {
                                if (message?.messageLevel() != android.webkit.ConsoleMessage.MessageLevel.ERROR) return true
                                Log.i(
                                    TAG,
                                    "豆包工作 WebView 控制台错误：${message.message().orEmpty().take(300)} " +
                                        "(${message.sourceId().orEmpty().take(160)}:${message.lineNumber()})",
                                )
                                return true
                            }
                        }
                        // 每次打开先清掉豆包域的 Cookie：内嵌 WebView 的 Cookie 全局共享，
                        // 不清的话第二次打开会直接以上一个账号的登录态进入，加不了第二个账号。
                        clearDoubaoCookies()
                        loadUrl("https://www.doubao.com/chat/")
                        webView = this
                    }
                },
                )

                if (progress < 1f) {
                    CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center),
                        color = Color(0xFF4E6EF2),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = statusText,
                    color = Color(0xFF666666),
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "在网页里完成登录；登录成功后会自动返回智能中枢。",
                    color = Color(0xFF999999),
                )
            }

        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webView?.apply {
                    stopLoading()
                    destroy()
                }
            }
        }
    }
}

private const val TAG = "SynapseGateway"

/**
 * 清掉豆包域的 Cookie（只清豆包，不动别的域）。
 *
 * 内嵌 WebView 的 CookieManager 是 App 全局共享的：第一个账号登录完，`.doubao.com` 的
 * `sessionid` / `sessionid_ss` 还留着，再点「打开豆包登录页」会直接以上一个账号的登录态
 * 打开（网页里没有登录入口），而且每秒一次的 `readCookie` 轮询会立刻把旧 sessionid 当成
 * 本次登录结果收掉 —— 结果永远只能加第一个账号。
 * 每次打开登录页之前把 doubao 域的 Cookie 过期掉，页面就回到未登录状态。
 *
 * 不能直接 removeAllCookies：秒悟（阿里云 passport）实测删过 Cookie 后 WebView 会
 * `net::ERR_FAILED`（见 MeooLoginWebView 的注释），所以只动 doubao 域。
 */
private fun clearDoubaoCookies() {
    val manager = CookieManager.getInstance()
    val names = LinkedHashSet<String>()
    for (url in listOf("https://www.doubao.com/", "https://doubao.com/")) {
        val raw = runCatching { manager.getCookie(url) }.getOrNull().orEmpty()
        for (part in raw.split(';')) {
            val name = part.substringBefore('=', "").trim()
            if (name.isNotEmpty()) names.add(name)
        }
    }
    if (names.isEmpty()) return
    for (name in names) {
        // 同名 Cookie 在库里可能同时有 host-only（www.doubao.com）、域 Cookie（.doubao.com /
        // .www.doubao.com）和 /chat 路径几种，逐个过期掉。
        manager.setCookie("https://www.doubao.com/", "$name=; Max-Age=0; Path=/")
        manager.setCookie("https://www.doubao.com/", "$name=; Max-Age=0; Path=/; Domain=.doubao.com")
        manager.setCookie("https://www.doubao.com/", "$name=; Max-Age=0; Path=/; Domain=.www.doubao.com")
        manager.setCookie("https://www.doubao.com/chat/", "$name=; Max-Age=0; Path=/chat")
    }
    manager.flush()
}

/**
 * 修页面高度（白屏的根因）。
 *
 * 豆包网页在 Android WebView 里，`html` / `body` 的 `height: 100%` 与 `100vh` 都会被算成 0
 * （实测 `window.innerHeight` 是 626，但 `getComputedStyle(html).height` 是 0px），
 * `#root{height:100%}` 跟着塌成 0 高 → 整页白屏（只剩视口定位的 logo）。
 * 所以页面高度塌了的时候，按 `window.innerHeight` 给 html / body 写上明确的像素高度
 * （带 `!important`），并监听 resize 重新写入；高度正常（> 2px）的页面不动。
 */
private const val FIX_PAGE_HEIGHT_JS =
    "(function(){" +
        "function apply(){try{var h=document.documentElement,b=document.body;" +
        "if(!h||!b)return;var ih=window.innerHeight||0;if(ih<=0)return;var px=ih+'px';" +
        "h.style.setProperty('height',px,'important');" +
        "b.style.setProperty('height',px,'important');}catch(e){}}" +
        "function fix(){try{var h=document.documentElement;" +
        "if(h&&h.getBoundingClientRect().height<2){apply();" +
        "if(!window.__synapseHeightFix){window.__synapseHeightFix=1;" +
        "window.addEventListener('resize',apply);}}}catch(e){}}" +
        "fix();setTimeout(fix,600);" +
        "var r=document.getElementById('root');" +
        "return 'innerHeight='+window.innerHeight+" +
        "' html='+Math.round(document.documentElement.getBoundingClientRect().height)+" +
        "' root='+(r?Math.round(r.getBoundingClientRect().height):-1);" +
        "})()"

private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36"
