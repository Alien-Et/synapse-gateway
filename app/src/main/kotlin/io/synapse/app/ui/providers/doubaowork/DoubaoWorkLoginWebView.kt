package io.synapse.app.ui.providers.doubaowork

import android.annotation.SuppressLint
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

    /** 读当前全部 Cookie；已经有会话 Cookie 时返回非空串。 */
    fun readCookie(): String {
        val manager = CookieManager.getInstance()
        val raw = runCatching { manager.getCookie("https://www.doubao.com") }.getOrNull().orEmpty()
        if (raw.isBlank()) return ""
        val hasSession = raw.split(';').any { part ->
            val name = part.substringBefore('=', "").trim()
            val value = part.substringAfter('=', "").trim()
            (name == "sessionid" || name == "sessionid_ss") && value.isNotEmpty()
        }
        return if (hasSession) raw else ""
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
        Box(modifier = Modifier.fillMaxSize().background(Color.White)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.databaseEnabled = true
                        settings.cacheMode = WebSettings.LOAD_DEFAULT
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        // 桌面 UA：豆包的移动端页面会引导去下载 App，网页登录入口被藏起来
                        settings.userAgentString = DESKTOP_UA
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                progress = 1f
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: android.webkit.WebResourceError?,
                            ) {
                                if (request?.isForMainFrame != true) return
                                statusText = "网页加载失败（${error?.errorCode ?: -1}）"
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
                        }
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

            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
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

            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(12.dp)
                    .clip(CircleShape)
                    .background(Color(0x66000000))
                    .clickable { onDismiss() }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(text = "✕", color = Color.White)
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

private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36"
