package io.synapse.app.ui.providers.meoo

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

/**
 * 隐藏的 WebView 登录引擎。
 *
 * 原生表单只负责收集手机号和验证码；**发码和提交都在同一个 WebView 里做**，
 * 因为：① 验证码只能用一次，原生层发完码 WebView 里再填同一个码必然失败；
 * ② 阿里的登录票是 Partitioned Cookie（CHIPS），手动注入的普通 Cookie 服务端不认。
 * WebView 自己走完整流程，Cookie 分区、会话、smsToken 才是一致的。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun MeooSsoBridge(
    phone: String,
    code: String,
    phase: String, // "send" / "login"
    modifier: Modifier = Modifier,
    onSent: () -> Unit,
    onCookie: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val webRef = remember { mutableStateOf<WebView?>(null) }
    val phaseRef = remember { mutableStateOf(phase) }
    val lastRun = remember { mutableStateOf("") }
    phaseRef.value = phase

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(1, 1)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                CookieManager.getInstance().setAcceptCookie(true)
                webRef.value = this

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean = false

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (url == null || view == null) return
                        val host = runCatching { java.net.URL(url).host }.getOrNull().orEmpty()
                        if (host == "meoo.com" && url.contains("aliyunLogin")) {
                            view.postDelayed({
                                val cookie = CookieManager.getInstance()
                                    .getCookie("https://meoo.com").orEmpty()
                                diag(ctx, "CALLBACK cookie=${cookie.length}")
                                if (cookie.contains("oneday_sid=") &&
                                    cookie.contains("login_oneday_ticket=")
                                ) onCookie(cookie)
                                else onError("已跳回秒悟，但没拿到会话 Cookie")
                            }, 2_000)
                        } else if (host == "passport.aliyun.com") {
                            // 页面刚渲染完，若此时已切到发码/登录阶段就立刻执行
                            view.postDelayed({ runPhase(view, phaseRef.value, phone, code, onSent, ctx, lastRun) }, 1_500)
                        }
                    }
                }
                loadUrl(PASSPORT_URL)
            }
        },
    )

    // 阶段变化（点发码 / 点登录）时执行对应脚本；页面可能还没好，重试几次
    LaunchedEffect(phase) {
        delay(1_800)
        webRef.value?.let { runPhase(it, phase, phone, code, onSent, null, lastRun) }
    }
}

private fun runPhase(
    view: WebView,
    phase: String,
    phone: String,
    code: String,
    onSent: () -> Unit,
    ctx: android.content.Context?,
    lastRun: androidx.compose.runtime.MutableState<String>,
): Boolean {
    if (lastRun.value == phase) return true
    lastRun.value = phase
    val js = when (phase) {
        "send" -> sendJs(phone)
        "login" -> submitJs(phone, code)
        else -> return true
    }
    var done = false
    view.evaluateJavascript(js) { result ->
        ctx?.let { diag(it, "$phase $result") }
        if (phase == "send" && result?.contains("sent") == true) onSent()
        done = true
    }
    return done
}

private fun diag(ctx: android.content.Context, line: String) {
    runCatching {
        java.io.File(ctx.filesDir, "meoo_sso_diag.txt").appendText(line + "\n")
    }
}

private fun jsString(value: String): String =
    value.replace("\\", "\\\\").replace("'", "\\'")

/** 填手机号并点「获取验证码」——验证码由 WebView 自己的会话发出。 */
private fun sendJs(phone: String): String = """
(function () {
  try {
    var p = document.querySelector('#fm-sms-login-id');
    if (!p) return 'no-phone-input';
    p.focus();
    p.value = '${jsString(phone)}';
    p.dispatchEvent(new Event('input', { bubbles: true }));
    p.dispatchEvent(new Event('change', { bubbles: true }));
    var box = document.querySelector('#fm-agreement-checkbox');
    if (box && !box.checked) box.click();
    var all = document.querySelectorAll('a,button,span');
    for (var i = 0; i < all.length; i++) {
      if ((all[i].innerText || '').trim() === '获取验证码') {
        all[i].click();
        return 'sent';
      }
    }
    return 'no-send-button';
  } catch (e) { return 'err:' + e; }
})();
"""

/** 填验证码并点「登录 / 注册」——WebView 自己完成 SSO 跳回。 */
private fun submitJs(phone: String, code: String): String = """
(function () {
  try {
    var p = document.querySelector('#fm-sms-login-id');
    var c = document.querySelector('#fm-smscode');
    if (!p || !c) return 'no-form';
    p.value = '${jsString(phone)}';
    p.dispatchEvent(new Event('input', { bubbles: true }));
    c.focus();
    c.value = '${jsString(code)}';
    c.dispatchEvent(new Event('input', { bubbles: true }));
    c.dispatchEvent(new Event('change', { bubbles: true }));
    var box = document.querySelector('#fm-agreement-checkbox');
    if (box && !box.checked) box.click();
    var all = document.querySelectorAll('a,button,div,span');
    for (var i = 0; i < all.length; i++) {
      var t = (all[i].innerText || '').trim();
      if (t.indexOf('登录 / 注册') >= 0 || t.indexOf('登录/注册') >= 0) {
        all[i].click();
        return 'submitted';
      }
    }
    return 'no-login-button';
  } catch (e) { return 'err:' + e; }
})();
"""

/** 抓包确认：sso 页 iframe 用的就是这个带完整 ssoParams 的 passport 地址。 */
private const val PASSPORT_URL =
    "https://passport.aliyun.com/havanaone/login/login.htm?lang=zh_CN&appName=oneday" +
        "&appEntrance=oneday_sms&styleType=vertical&bizParams=&notLoadSsoView=true" +
        "&notKeepLogin=true&isMobile=false&targetId=alibaba-mobile-login-iframe" +
        "&regUrl=https%3A%2F%2Faccount.aliyun.com%2Fregister%2Fqr_register.htm" +
        "&returnUrl=https%3A%2F%2Faccount.aliyun.com%2Flogin%2Flogin_aliyun.htm%3Fft%3Dpc_pwd_m" +
        "%26log_channel%3Dindep%26log_platform%3Dh5%26login_log_entrance%3Dofficial_new" +
        "%26register_method%3Dmobile_login2reg%26log_biz%3Doneday%26login_method%3Dsms_login" +
        "%26log_entrance%3Dofficial_new" +
        "&cssUrl=https%3A%2F%2Fg.alicdn.com%2Fdawn%2Faliyun-account-styles%2F0.0.1%2Flogin-embedder.css" +
        "&pageversion=v2&bizPassParams=%7B%22tenantName%22%3A%22oneday%22%7D" +
        "&ssoParams=%7B%22client_id%22%3A%22oneday%22%2C%22response_type%22%3A%22code%22" +
        "%2C%22scope%22%3A%22openid%22%2C%22state%22%3A%22aabbccddeeff00112233445566778899%22" +
        "%2C%22redirect_uri%22%3A%22https%3A%2F%2Fmeoo.com%2FaliyunLogin%22" +
        "%2C%22biz_variant%22%3A%22personal%22%7D"
