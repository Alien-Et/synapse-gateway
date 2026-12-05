@file:SuppressLint("SetJavaScriptEnabled")

package io.synapse.app.ui.providers.meoo

import android.annotation.SuppressLint
import android.os.Build
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.coroutines.resume
import org.json.JSONObject

/**
 * 隐藏 WebView：只用来执行阿里云 passport 页上的 baxia / fireyejs，
 * 取出原生 HTTP 需要的风控票据；不填表、不点按钮、不发码、不提交登录。
 */
data class MeooRiskTokens(
    val bxUa: String,
    val bxUmidToken: String,
    val fyToken: String,
    val cookieHeader: String,
    /** WebView 页面里的 `_csrf`，用来和原生会话比对是否分裂。 */
    val csrf: String = "",
    /** WebView 实际暴露的 platform / screen / userAgent —— 真机真值，用来拼设备画像。 */
    val platform: String = "",
    val screen: String = "",
    val userAgent: String = "",
    /**
     * AWSC `um` 模块的风控 token（havana 表单里的 `umidToken`）。
     * 真实抓包长度约 1991 字符 —— 这是服务端判定「风控数据完整」的关键字段。
     */
    val umidToken: String = "",
)

@Composable
internal fun MeooRiskTokenBridge(
    url: String,
    cookieHeader: String,
    referer: String = "",
    modifier: Modifier = Modifier,
    onReady: (MeooRiskTokens) -> Unit,
    onError: (String) -> Unit,
    onWebViewReady: (WebView) -> Unit = {},
    /** 换票链跳向秒悟回调（`meoo.com/aliyunLogin`）时把 URL 交出来，交给原生 HTTP 去发。 */
    onMeooCallback: (String) -> Unit = {},
    /**
     * 页面驱动通道（WEB 通道）：passport 登录页 onPageFinished 且驱动脚本已装好时回调一次，
     * 由调用方用 [webDriveSendSms] 驱动页面自己填号发码。
     */
    onPageReady: (WebView) -> Unit = {},
) {
    val fired = remember { mutableStateOf(false) }
    val pageReadyFired = remember { mutableStateOf(false) }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(1, 1)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                // 用**真实 Chrome Android UA**：把 WebView 默认 UA 里的 "; wv" 与 "Version/4.0 " 标记去掉，
                // 其余保持不变（引擎版本、机型、Android 版本都是真的），
                // 这样和请求头里的 `sec-ch-ua-platform: "Android"`、`sec-ch-ua` 里的 Chromium 版本完全自洽。
                settings.userAgentString = realChromeUserAgent(settings.userAgentString)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                }
                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    // 不写 Domain：阿里下发的 JSESSIONID / XSRF-TOKEN 是 host-only，
                    // 写成 .aliyun.com 反而与真实形态不一致。
                    cookieHeader.split(";")
                        .map { it.trim() }
                        .filter { it.contains("=") && it.isNotBlank() }
                        .forEach { setCookie("https://passport.aliyun.com", it) }
                    flush()
                }

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        val target = request?.url?.toString().orEmpty()
                        // 换票链的最后一跳是 meoo.com/aliyunLogin。
                        // 这一跳必须由原生 HTTP 发（oneday_sid 是 HttpOnly，浏览器内核读不出来），
                        // 所以在这里拦下来，把 URL 交出去，不让浏览器内核消耗掉一次性 code。
                        if (target.contains("meoo.com/aliyunLogin")) {
                            onMeooCallback(target)
                            return true
                        }
                        return false
                    }

                    override fun onPageFinished(view: WebView?, pageUrl: String?) {
                        if (view == null || pageUrl.isNullOrBlank()) return
                        diagLog(view.context, "nav $pageUrl")
                        // 记录这一页的「跳转目标」片段，换票链卡住时能直接看出服务端给了什么。
                        webPageJumpSnippet(view) { snippet ->
                            diagLog(view.context, "page $pageUrl :: ${snippet.take(300)}")
                        }
                        view.evaluateJavascript(REQUEST_JS, null)
                        // 页面驱动脚本：填手机号 / 点「获取验证码」/ 填验证码 / 点「登录」。
                        // 请求全部由页面自己发出，umidToken / baxia / EagleEye 全是真实采集值 ——
                        // 这是绕开 havana 风控的唯一正路（umidToken 只存在页面闭包里，外部读不到）。
                        view.evaluateJavascript(PAGE_DRIVE_JS, null)
                        if (!pageReadyFired.value && pageUrl.contains("havanaone/login/login.htm")) {
                            pageReadyFired.value = true
                            // 等 React 把表单挂载完再驱动。
                            view.postDelayed({ onPageReady(view) }, 600)
                        }
                        view.postDelayed({ collect(view, url, fired, onReady, onError, 0) }, 900)
                    }
                }
                onWebViewReady(this)
                // 真实链路里 passport 登录页是 `account.aliyun.com/sso/login.htm` 里的 iframe 加载的，
                // 因此它收到的 Referer 是那个 SSO 页；缺了它，服务端就不会把「oneday 客户端 + 回调目标」
                // 绑进 passport 会话，后面的 st 便带不回跳地址。
                val headers = if (referer.isNotBlank()) mapOf("Referer" to referer) else emptyMap()
                loadUrl(url, headers)
            }
        },
        update = { view ->
            // 再次点「获取验证码」时换了会话，需要重新注入 Cookie 并重新加载。
            if (view.url != url) {
                CookieManager.getInstance().apply {
                    cookieHeader.split(";")
                        .map { it.trim() }
                        .filter { it.contains("=") && it.isNotBlank() }
                        .forEach { setCookie("https://passport.aliyun.com", it) }
                    flush()
                }
                view.loadUrl(url, if (referer.isNotBlank()) mapOf("Referer" to referer) else emptyMap())
            }
        },
    )
}

private fun collect(
    view: WebView,
    pageUrl: String,
    fired: androidx.compose.runtime.MutableState<Boolean>,
    onReady: (MeooRiskTokens) -> Unit,
    onError: (String) -> Unit,
    attempt: Int,
) {
    if (fired.value) return
    view.evaluateJavascript(DIAG_JS) { raw ->
        diagLog(view.context, "try=$attempt url=$pageUrl diag=${parseJsJson(raw)}")
    }
    view.evaluateJavascript(TOKEN_JS) { raw ->
        val result = parseJsJson(raw)
        val ready = result?.optBoolean("ready") == true
        val ua = result?.optString("ua").orEmpty()
        val uid = result?.optString("uid").orEmpty()
        val fy = result?.optString("fy").orEmpty()
        val csrf = result?.optString("csrf").orEmpty()
        val platform = result?.optString("platform").orEmpty()
        val screen = result?.optString("screen").orEmpty()
        val userAgent = result?.optString("userAgent").orEmpty()
        val umidToken = result?.optString("umid").orEmpty()
        if (ready && umidToken.isNotBlank()) {
            fired.value = true
            diagLog(
                view.context,
                "READY uaLen=${ua.length} uidLen=${uid.length} fyLen=${fy.length} " +
                    "umidLen=${umidToken.length} platform=$platform screen=$screen csrf=${csrf.take(8)}",
            )
            val cookie = runCatching {
                CookieManager.getInstance().getCookie("https://passport.aliyun.com").orEmpty()
            }.getOrDefault("")
            onReady(
                MeooRiskTokens(ua, uid, fy, cookie, csrf, platform, screen, userAgent, umidToken),
            )
        } else if (attempt < 36) {
            view.postDelayed({ collect(view, pageUrl, fired, onReady, onError, attempt + 1) }, 500)
        } else {
            fired.value = true
            val detail = result?.optString("error").orEmpty().ifBlank { "登录页没有产出 umidToken（风控模块未加载）" }
            diagLog(view.context, "FAIL $detail")
            onError("获取阿里云风控票据失败：$detail")
        }
    }
}

/**
 * evaluateJavascript 返回的是「JS 返回值的 JSON 序列化」：
 * JS 里 return JSON.stringify(obj) 时，这里拿到的是带外层引号的 JSON 字符串，
 * 必须先 unwrap 成内部文本才能按 JSONObject 解析。
 */
private fun parseJsJson(raw: String?): JSONObject? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isBlank()) return null
    val text = if (trimmed.startsWith("\"")) {
        runCatching { JSONObject("{\"v\":$trimmed}").getString("v") }.getOrNull() ?: return null
    } else trimmed
    return runCatching { JSONObject(text) }.getOrNull()
}

internal fun diagLog(context: android.content.Context, line: String) {
    runCatching {
        java.io.File(context.filesDir, "meoo_token_diag.txt").appendText(line + "\n")
    }
}

/** evaluateJavascript 返回字符串字面量时要解外层引号并反转义。 */
internal fun unwrapJsString(raw: String?): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.length < 2 || !trimmed.startsWith("\"") || !trimmed.endsWith("\"")) return trimmed
    return runCatching { JSONObject("{\"v\":$trimmed}").getString("v") }.getOrDefault(trimmed)
}

/** 浏览器内核通道的请求错误标记。 */
internal const val MEOO_WEB_ERROR = "__MEOO_ERROR__"

/** 触发页面内同源 XHR；响应体落在 `window.__meooResult`。 */
internal fun webViewPost(web: WebView, path: String, body: String) {
    val js = "window.__meooReq(" + JSONObject.quote(path) + "," + JSONObject.quote(body) + ");"
    web.evaluateJavascript(js, null)
}

/** 读取页面内 XHR 的响应体（空串表示还没回来）。 */
internal fun webViewResult(web: WebView, onValue: (String) -> Unit) {
    web.evaluateJavascript("(function(){return window.__meooResult || '';})()") { raw ->
        onValue(unwrapJsString(raw))
    }
}

/** 读取浏览器内核里指定域的 Cookie（非 HttpOnly 部分）。 */
internal fun webCookieHeader(url: String): String =
    CookieManager.getInstance().getCookie(url).orEmpty()

/**
 * 读取当前页面里「跳转中」脚本的片段，用于诊断换票链拿到的是哪条跳转。
 * 真实页面形如：let escapeTargetUrl = 'https://account.aliyun.com/pass/add?...';
 */
internal fun webPageJumpSnippet(web: WebView, onValue: (String) -> Unit) {
    val js = "(function(){try{var h=document.documentElement.innerHTML;" +
        "var i=h.indexOf('escapeTargetUrl');" +
        "if(i>=0)return h.substr(i,420);" +
        "var j=h.indexOf('targetUrl');" +
        "if(j>=0)return h.substr(j,220);" +
        "return h.substr(0,220);" +
        "}catch(e){return 'ERR '+String(e);}})()"
    web.evaluateJavascript(js) { raw -> onValue(unwrapJsString(raw)) }
}

/** 往浏览器内核注入指定域的 Cookie（原生会话拿到的 account 域登录态）。 */
internal fun injectWebCookies(web: WebView, url: String, cookieHeader: String) {
    CookieManager.getInstance().apply {
        cookieHeader.split(";")
            .map { it.trim() }
            .filter { it.contains("=") && it.isNotBlank() }
            .forEach { setCookie(url, it) }
        flush()
    }
}

/** 等待浏览器内核拿到秒悟会话 Cookie（换票最终会落到 meoo.com/aliyunLogin）。 */
internal suspend fun awaitMeooCookie(web: WebView, timeoutMs: Long = 30_000): String {
    val deadline = System.currentTimeMillis() + timeoutMs
    var lastUrl = ""
    var lastNames = ""
    while (System.currentTimeMillis() < deadline) {
        val (cookie, url) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            CookieManager.getInstance().getCookie("https://meoo.com").orEmpty() to web.url.orEmpty()
        }
        if (cookie.contains("${io.synapse.core.provider.meoo.MeooCredential.SESSION_COOKIE}=")) {
            return cookie
        }
        lastUrl = url
        lastNames = cookie.split(";")
            .map { it.trim().substringBefore("=") }
            .filter { it.isNotBlank() }
            .joinToString(",")
        kotlinx.coroutines.delay(400)
    }
    throw IllegalStateException(
        "浏览器内核换票超时（${timeoutMs}ms）：停在 $lastUrl，meoo 域 Cookie：$lastNames",
    )
}

/** 轮询等待页面内 XHR 的响应体。WebView 方法必须在主线程调用。 */
internal suspend fun awaitWebBody(web: WebView, timeoutMs: Long = 30_000): String {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        val value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                webViewResult(web) { cont.resume(it) }
            }
        }
        if (value.isNotBlank()) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                web.evaluateJavascript("window.__meooResult = '';", null)
            }
            if (value == MEOO_WEB_ERROR) throw IllegalStateException("浏览器内核通道请求失败")
            return value
        }
        kotlinx.coroutines.delay(250)
    }
    throw IllegalStateException("浏览器内核通道超时（${timeoutMs}ms）")
}

private const val DIAG_JS = """
(function () {
  try {
    var ua = window.baxiaCommon && typeof window.baxiaCommon.getUA === 'function'
      ? window.baxiaCommon.getUA() : '';
    var uid = window.__fyModule && typeof window.__fyModule.getUidToken === 'function'
      ? window.__fyModule.getUidToken() : '';
    var fy = window.__fyModule && typeof window.__fyModule.getFYToken === 'function'
      ? window.__fyModule.getFYToken() : '';
    return JSON.stringify({
      readyState: document.readyState,
      baxia: typeof window.baxiaCommon,
      fyModule: typeof window.__fyModule,
      fyFn: window.__fyModule ? typeof window.__fyModule.getUidToken : 'none',
      uaLen: ua.length,
      uidLen: uid.length,
      fyLen: fy.length,
      uidHead: uid.slice(0, 12),
      umStatus: (window.um && typeof window.um.getStatus === 'function') ? window.um.getStatus(true) : -1,
      umidGlobal: window.umidToken ? window.umidToken.length : 0,
      awscfy: (window.AWSCFY && window.AWSCFY.umidToken) ? window.AWSCFY.umidToken.length : 0,
      scripts: document.scripts.length,
      url: location.href.slice(0, 120)
    });
  } catch (e) {
    return JSON.stringify({ error: String(e) });
  }
})();
"""

private const val TOKEN_JS = """
(function () {
  try {
    function longest(list) {
      var best = '';
      for (var i = 0; i < list.length; i++) {
        var v = list[i];
        if (v && v.length > best.length) best = v;
      }
      return best;
    }
    // 阿里安全 SDK 是 **AWSC**（window.AWSCFY），不是 baxia：
    //   AWSCFY.getUA()          → uab 模块的设备指纹
    //   AWSCFY.umidToken / window.umidToken → um 模块的风控 token
    // havana 页面发 sendSms.do 时表单里的 umidToken 就是它（真实抓包长度 ~1991 字符）。
    // 之前误读 baxiaCommon.getUA() / __fyModule.getUidToken()，只拿到 68 字符，
    // 服务端据此判定「风控数据缺失」→ login.do 必弹 havana 验证。
    var uaCands = [];
    try {
      if (window.AWSCFY && typeof window.AWSCFY.getUA === 'function')
        uaCands.push(String(window.AWSCFY.getUA()));
    } catch (e) {}
    try {
      if (window.baxiaCommon && typeof window.baxiaCommon.getUA === 'function')
        uaCands.push(String(window.baxiaCommon.getUA()));
    } catch (e) {}
    try {
      if (window.AWSC && typeof window.AWSC.getUA === 'function')
        uaCands.push(String(window.AWSC.getUA()));
    } catch (e) {}
    var ua = longest(uaCands);

    // umidToken 的三个来源（havana 页面 getUmidToken() 的取值顺序）：
    //   window.umidToken → window.AWSCFY.umidToken → window.viewData.umidToken
    var umidCands = [];
    try { if (window.umidToken) umidCands.push(String(window.umidToken)); } catch (e) {}
    try { if (window.AWSCFY && window.AWSCFY.umidToken) umidCands.push(String(window.AWSCFY.umidToken)); } catch (e) {}
    try { if (window.viewData && window.viewData.umidToken) umidCands.push(String(window.viewData.umidToken)); } catch (e) {}
    try { if (window.um && window.um.tn) umidCands.push(String(window.um.tn)); } catch (e) {}
    try {
      if (window.um && typeof window.um.getToken === 'function') umidCands.push(String(window.um.getToken()));
    } catch (e) {}
    var umid = longest(umidCands);

    var uid = '';
    try {
      uid = window.__fyModule && typeof window.__fyModule.getUidToken === 'function'
        ? String(window.__fyModule.getUidToken()) : '';
    } catch (e) {}
    var fy = '';
    try {
      fy = window.__fyModule && typeof window.__fyModule.getFYToken === 'function'
        ? String(window.__fyModule.getFYToken()) : '';
    } catch (e) {}

    // 只认「真值」：AWSC 没加载成功时会返回 defaultToken*/defaultUA* 之类的占位串。
    var ok = (umid && umid.indexOf('defaultToken') < 0 && umid.length > 50)
      || (ua && ua.length > 100 && uid && uid.length > 20);
    var csrf = '';
    try {
      var m = document.documentElement.innerHTML.match(/"_csrf":"([0-9a-f]+)"/);
      if (m) csrf = m[1];
    } catch (e2) {}
    var scr = (window.screen ? (window.screen.width + 'x' + window.screen.height) : '');
    return JSON.stringify({
      ready: !!ok, ua: ua, uid: uid, fy: fy, umid: umid,
      csrf: csrf,
      platform: String(navigator.platform || ''),
      screen: scr,
      userAgent: String(navigator.userAgent || '')
    });
  } catch (e) {
    return JSON.stringify({ ready: false, error: String(e) });
  }
})();
"""

/**
 * 浏览器内核通道：用页面内的同源 XHR 发请求。
 * 这样 TLS 指纹、HTTP/2、Cookie、baxia 自动注入的字段全部与网页端一致。
 */
private const val REQUEST_JS = """
(function () {
  if (window.__meooReq) return;
  window.__meooReq = function (url, body) {
    window.__meooResult = '';
    try {
      var xhr = new XMLHttpRequest();
      xhr.open('POST', url, true);
      xhr.setRequestHeader('Content-Type', 'application/x-www-form-urlencoded');
      xhr.withCredentials = true;
      xhr.onload = function () {
        window.__meooResult = xhr.responseText || '';
      };
      xhr.onerror = function () {
        window.__meooResult = '__MEOO_ERROR__';
      };
      xhr.send(body);
    } catch (e) {
      window.__meooResult = '__MEOO_ERROR__';
    }
  };
})();
"""

/**
 * 页面驱动脚本：所有交互都走页面自身（React 受控组件 + 原生事件），
 * 请求由页面自己的 XHR/fetch 发出 —— umidToken、baxia、EagleEye 全部是真实采集值。
 *
 * 为什么必须这样：`umidToken`（havana 表单里那个约 1991 字符的风控 token）**只存在于页面闭包**，
 * `window.umidToken` / `window.AWSCFY` / `window.um` 在页面加载完成后依然是空的，
 * 它是在用户点「获取验证码」那一刻由 `AWSC.configFY()` 动态加载 um 模块才产生的。
 * 所以从外部读不到，只能让页面自己发请求。
 *
 * 真实 DOM（2026-11-26 从 passport 登录页实测 dump）：
 * ```
 *   手机号       #fm-sms-login-id        type=tel   placeholder=请输入手机号
 *   验证码       #fm-smscode             type=tel   maxlength=6
 *   图片验证码   #fm-login-checkcode     type=text  默认隐藏，仅风控时出现
 *   协议勾选     #fm-agreement-checkbox  checkbox   ← 不勾，发码和登录都点不动
 *   获取验证码   a.send-btn-link
 *   登录/注册    button.fm-button.fm-submit.sms-login
 * ```
 */
private const val PAGE_DRIVE_JS = """
(function () {
  if (window.__meooDrive) return;
  var D = {};
  D.state = { phase: 'idle', msg: '' };

  function setVal(el, v) {
    var d = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), 'value');
    if (d && d.set) { d.set.call(el, v); } else { el.value = v; }
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
  }

  function errors() {
    var out = [];
    document.querySelectorAll('[class*=error],[class*=err-msg],[class*=fm-error],[role=alert]').forEach(function (el) {
      var t = (el.innerText || '').trim();
      if (t && (el.offsetWidth || el.offsetHeight)) out.push(t);
    });
    return out.join(' | ').slice(0, 200);
  }

  D.sendSms = function (phone) {
    D.state.phase = 'sending'; D.state.msg = '';
    try {
      var idEl = document.querySelector('#fm-sms-login-id');
      if (!idEl) { D.state.phase = 'error'; D.state.msg = 'no-phone-input'; return; }
      setVal(idEl, phone);
      var cb = document.querySelector('#fm-agreement-checkbox');
      if (cb && !cb.checked) { cb.click(); }
      var btn = document.querySelector('a.send-btn-link') || document.querySelector('.send-btn-link');
      if (!btn) { D.state.phase = 'error'; D.state.msg = 'no-send-button'; return; }
      btn.click();
      var n = 0;
      var timer = setInterval(function () {
        n++;
        var b = document.querySelector('a.send-btn-link') || document.querySelector('.send-btn-link');
        var cls = b ? String(b.className) : '';
        var t = b ? (b.innerText || '').trim() : '';
        if (cls.indexOf('disabled') >= 0 || /秒后重发|重新获取|重新发送/.test(t)) {
          clearInterval(timer);
          D.state.phase = 'sent'; D.state.msg = t;
          return;
        }
        var err = errors();
        if (err) { clearInterval(timer); D.state.phase = 'error'; D.state.msg = err; return; }
        if (n > 48) { clearInterval(timer); D.state.phase = 'error'; D.state.msg = 'no-response|' + cls + '|' + t; }
      }, 250);
    } catch (e) { D.state.phase = 'error'; D.state.msg = String(e); }
  };

  D.login = function (code) {
    D.state.phase = 'logging'; D.state.msg = '';
    try {
      var cEl = document.querySelector('#fm-smscode');
      if (!cEl) { D.state.phase = 'error'; D.state.msg = 'no-code-input'; return; }
      setVal(cEl, code);
      var cb = document.querySelector('#fm-agreement-checkbox');
      if (cb && !cb.checked) { cb.click(); }
      var btn = document.querySelector('button.fm-submit') || document.querySelector('.fm-button');
      if (!btn) { D.state.phase = 'error'; D.state.msg = 'no-login-button'; return; }
      btn.click();
      var n = 0;
      var timer = setInterval(function () {
        n++;
        var err = errors();
        if (err) { clearInterval(timer); D.state.phase = 'error'; D.state.msg = err; return; }
        if (n > 70) { clearInterval(timer); D.state.phase = 'timeout'; D.state.msg = location.href.slice(0, 90); }
      }, 300);
    } catch (e) { D.state.phase = 'error'; D.state.msg = String(e); }
  };

  D.dump = function () { return JSON.stringify(D.state); };
  window.__meooDrive = D;
})();
"""

/**
 * 读一次页面驱动的当前状态（`phase|msg`）。
 * 等待页面跳转时按秒轮询它，页面报错（验证码错 / 风控）就能立刻退出，
 * 而不是让用户干等整个超时。
 */
internal suspend fun webDrivePhase(web: WebView): String {
    val raw = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            web.evaluateJavascript(
                "(function(){try{var d=window.__meooDrive;" +
                    "return d?(d.state.phase+'|'+d.state.msg):''}catch(e){return ''}})()",
            ) { cont.resume(unwrapJsString(it)) }
        }
    }
    return raw.orEmpty()
}

/** 驱动页面自己填手机号并点「获取验证码」。WebView 方法必须在主线程调用。 */internal fun webDriveSendSms(web: WebView, phone: String) {
    val js = "window.__meooDrive ? window.__meooDrive.sendSms(" + JSONObject.quote(phone) + ") : null;"
    web.evaluateJavascript(js, null)
}

/** 驱动页面自己填验证码并点「登录 / 注册」。WebView 方法必须在主线程调用。 */
internal fun webDriveLogin(web: WebView, code: String) {
    val js = "window.__meooDrive ? window.__meooDrive.login(" + JSONObject.quote(code) + ") : null;"
    web.evaluateJavascript(js, null)
}

/**
 * 轮询页面驱动的状态，等到 [want] 里的任一 phase（`sent` / `error` / `timeout` …）。
 * WebView 方法必须在主线程调用。
 */
internal suspend fun awaitWebDrive(
    web: WebView,
    want: Set<String>,
    timeoutMs: Long = 25_000,
): JSONObject {
    val deadline = System.currentTimeMillis() + timeoutMs
    var last = "idle"
    while (System.currentTimeMillis() < deadline) {
        val raw = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                web.evaluateJavascript(
                    "(function(){try{return window.__meooDrive?window.__meooDrive.dump():'{}'}catch(e){return '{}'}})()",
                ) { cont.resume(unwrapJsString(it)) }
            }
        }
        val obj = runCatching { JSONObject(raw) }.getOrNull()
        val phase = obj?.optString("phase").orEmpty()
        if (phase.isNotBlank()) last = phase
        if (phase in want) return obj ?: JSONObject()
        kotlinx.coroutines.delay(250)
    }
    throw IllegalStateException("页面驱动超时（停在 $last）")
}

/**
 * WebView 默认 UA → 真实 Chrome Android UA。
 *
 * WebView 默认形如：
 * ```
 * Mozilla/5.0 (Linux; Android 16; PJE110; wv) AppleWebKit/537.36 (KHTML, like Gecko)
 *   Version/4.0 Chrome/159.0.0.0 Mobile Safari/537.36
 * ```
 * 里的 `; wv` 与 `Version/4.0 ` 是「这是 WebView 而不是 Chrome」的标记，风控一眼认得出；
 * 去掉之后就是一台普通 Android Chrome 设备，与请求头里的 `sec-ch-ua-platform: "Android"` 自洽。
 *
 * **不再伪装 platform / screen**：真实抓包里 `navPlatform=Linux armv81`、`screenPixel=360x792`，
 * 本身就是真机真值；改成 Win32 + 980x484 只会和真实引擎对不上。
 */
private fun realChromeUserAgent(defaultUa: String): String =
    defaultUa.replace("; wv", "").replace("Version/4.0 ", "")
