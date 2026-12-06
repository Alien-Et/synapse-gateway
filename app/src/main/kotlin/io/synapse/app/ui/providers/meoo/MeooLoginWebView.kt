package io.synapse.app.ui.providers.meoo

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import io.synapse.core.provider.meoo.MeooSmsClient
import kotlinx.coroutines.delay
import java.net.HttpURLConnection
import java.net.URL

/**
 * 秒悟登录（阿里云 oneday SSO）—— **沉浸式全屏**。
 *
 * ## 界面约定（方案 A）
 *
 * 整屏就是网页，原生只保留三样东西，且都刻意做小：
 * 1. 顶部 2.5dp 进度条（渐变，只在加载时出现）；
 * 2. 右上角半透明圆形关闭按钮；
 * 3. 底部一句「登录后自动返回智能中枢」，出现 4 秒后淡出。
 *
 * 之前那版把「标题 / 当前 URL / 我已完成登录 / 关闭」四行原生控件压在白底网页上方，
 * 深色外壳把网页框成「卡中卡」，所以显得丑。这里全部去掉：网页自己就是界面。
 *
 * 排障入口保留但不占界面：**长按关闭按钮 1.2 秒** 弹出诊断信息
 * （正文长度 / iframe 数 / 页面脚本错误），同时写入 `files/meoo_login_diag.txt`。
 *
 * ## 为什么直接开 `login_redirect`
 *
 * Scrapling（2026-12-06）实测：`login_redirect` 302 到
 * `account.aliyun.com/sso/login.htm` 后，该页能正常渲染「手机号登录 / 账密登录」。
 * 旧实现为了绕开移动端模板缺陷，拿 state 自拼 passport 登录页，反而跳过了
 * account 域的前置跳转与 meoo 访客 Cookie，登录/换票链因此容易断。
 * 现在直接交给 WebView 走完整官方链路。
 *
 * ## Cookie
 *
 * `account` / `passport` / `meoo` 三个域，必须允许第三方 Cookie。登录成功后
 * passport 会跳 `https://meoo.com/aliyunLogin?code=...`，由 meoo 服务端换会话并
 * Set-Cookie，客户端只要在 `onPageFinished` 看到「meoo.com + oneday_sid +
 * login_oneday_ticket」就收工，不需要拦截 code。
 */
@SuppressLint("SetJavaScriptEnabled")
@Suppress("DEPRECATION")
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MeooLoginDialog(
    onCookie: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var progress by remember { mutableStateOf(0) }
    var loginUrl by remember { mutableStateOf<String?>(null) }
    var hintVisible by remember { mutableStateOf(true) }
    // 诊断文本与「是否显示」分开：页面加载完只把结果存起来，绝不自动弹层
    // （早先直接往 diag 赋值、用 isNotEmpty() 当显示条件，结果一进登录页就被
    //  一大块黑色浮层盖住，看起来就是「界面还是丑」）。长按关闭键才显示。
    // 登录状态提示：用户点「登录/注册」后至少要看到点什么，不能像点了个假按钮
    var statusText by remember { mutableStateOf("请在上方完成阿里云登录，成功后会自动返回") }
    // 打开弹窗时的 Cookie 快照：只有和它不一样，才算这次真的登录成功
    var initialCookie by remember { mutableStateOf<String?>(null) }
    var diagText by remember { mutableStateOf("") }
    var diagVisible by remember { mutableStateOf(false) }
    val holder = remember { arrayOfNulls<WebView>(1) }

    // 打开时记下当前 Cookie 快照，用它判断「这次是不是真的重新登录」。
    //
    // 注意：**不要动 CookieManager**。实测只要删过 Cookie（无论 removeAllCookies
    // 还是逐条 Max-Age=0），App 内的 WebView 再开 passport 页就会直接
    // `net::ERR_FAILED`，连表单都不渲染；同一个 URL 在别的 WebView 里却正常。
    // 所以改成只读快照比对：旧会话还在也不会被误认为「刚登录成功」，
    // 用户仍必须重新走验证码，第二个手机号自然能登进来。
    LaunchedEffect(Unit) {
        // ⚠️ 这里**不能**读 CookieManager：WebView 还没创建时访问它会强制初始化
        // cookie store，之后主文档请求会直接 net::ERR_FAILED（已实测）。
        // 快照改成 WebView 创建后再取（见 factory 里的 post）。
        loginUrl = resolveLoginUrl()
    }
    // 底部提示 4 秒后自动淡出，不长期占屏
    LaunchedEffect(Unit) {
        delay(4_000)
        hintVisible = false
    }
    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                holder[0]?.apply {
                    stopLoading()
                    loadUrl("about:blank")
                    destroy()
                }
            }
            holder[0] = null
        }
    }

    fun harvest(): Boolean {
        val cookie = CookieManager.getInstance().getCookie(MEOO_ORIGIN).orEmpty()
        if (!isLoggedIn(cookie)) return false
        // 和打开时一模一样 → 还是上次遗留的会话，不算这次登录
        if (cookie == initialCookie) return false
        onCookie(stripExpiredPlaceholders(cookie))
        return true
    }

    val animatedProgress by animateFloatAsState(
        targetValue = (progress / 100f).coerceIn(0f, 1f),
        label = "meooLoginProgress",
    )

    // 登录页是白底，所以要让 Dialog 自己铺到状态栏底下、把底色染白，再把状态栏图标切成深色。
    // 只加 statusBarsPadding 是不够的：Dialog 默认不覆盖状态栏，那条区域会露出底下 Activity
    // 的深色窗口背景，看起来就是「顶部一条黑条把页面框住」。
    val localView = LocalView.current
    val activity = context.findActivity()
    DisposableEffect(Unit) {
        val window = (localView.parent as? DialogWindowProvider)?.window
        val decor = activity?.window?.decorView
        val previousBackground = decor?.background
        val activityController = activity?.let {
            WindowCompat.getInsetsController(it.window, it.window.decorView)
        }
        val previousStatus = activityController?.isAppearanceLightStatusBars
        val previousNav = activityController?.isAppearanceLightNavigationBars

        if (window != null) {
            // 关掉 Dialog 默认的灰色遮罩（dim），否则状态栏区域会被染灰
            window.setDimAmount(0f)
            // 白底要铺到状态栏底下：Dialog 默认窗口只在状态栏下方，露出的是 Activity
            // 的深色窗口背景 —— 看起来就是「白页面顶上压了一条黑条」。
            window.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.WHITE),
            )
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
            window.attributes = window.attributes.apply {
                flags = flags or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            }
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            WindowCompat.getInsetsController(window, localView).apply {
                isAppearanceLightStatusBars = true
                isAppearanceLightNavigationBars = true
            }
        }
        // 双保险：Dialog 窗口在某些 ROM 上盖不住状态栏，这时状态栏透出的是宿主 Activity
        // 的窗口背景。顺手把它刷白、图标切深色，关闭时原样恢复。
        decor?.setBackgroundColor(android.graphics.Color.WHITE)
        activityController?.isAppearanceLightStatusBars = true
        activityController?.isAppearanceLightNavigationBars = true

        onDispose {
            decor?.background = previousBackground
            previousStatus?.let { activityController.isAppearanceLightStatusBars = it }
            previousNav?.let { activityController.isAppearanceLightNavigationBars = it }
        }
    }

    // 状态栏图标颜色在 Dialog 刚显示的那几帧会被系统/主题重置回浅色（白底白字几乎看不见），
    // 所以前 1 秒里反复补几次；InsetsController 之外再用一次旧版 systemUiVisibility，
    // 两套 API 一起上——部分 ROM（这台是 ColorOS/Android 16）只认旧的 flag。
    LaunchedEffect(Unit) {
        fun markLight() {
            val dialogWindow = (localView.parent as? DialogWindowProvider)?.window
            val targets = listOfNotNull(dialogWindow, activity?.window)
            for (w in targets) {
                WindowCompat.getInsetsController(w, w.decorView).apply {
                    isAppearanceLightStatusBars = true
                    isAppearanceLightNavigationBars = true
                }
                w.decorView.systemUiVisibility = w.decorView.systemUiVisibility or
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                    android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }
        repeat(5) {
            markLight()
            delay(200)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xFFF7F5FF), Color(0xFFFFFFFF), Color(0xFFF1ECFF)),
                    ),
                ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.92f)
                        .clip(RoundedCornerShape(28.dp))
                        .background(Color.White),
                ) {
                    MeooBrandHeader()
                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            val url = loginUrl
            if (url == null) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = Color(0xFFA78BFA),
                )
            } else {
                AndroidView(
                    // 外层卡片已经避开了状态栏/导航条，这里直接铺满卡片内部
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            holder[0] = this
                            // WebView 已创建 → CookieManager 可以安全访问。
                            // **必须同步、且在 loadUrl 之前**完成设备身份重置与快照：
                            // 服务端按 device_id 认会话，晚一步就会带着旧身份发请求。
                            resetDeviceIdentity()
                            initialCookie = CookieManager.getInstance()
                                .getCookie(MEOO_ORIGIN).orEmpty()
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                cacheMode = WebSettings.LOAD_DEFAULT
                                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                                userAgentString = MOBILE_UA
                            }
                            val debuggable =
                                (ctx.applicationInfo.flags and
                                    android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                            if (debuggable) WebView.setWebContentsDebuggingEnabled(true)

                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                                    view?.evaluateJavascript(INJECT_JS, null)
                                    // 阿里云登录成功后会跳到 meoo.com/aliyunLogin?code=...
                                    // 那一步是 SPA，偶发白屏/卡住，用户就「点了没反应」。
                                    // 这里自己再用同一个 Cookie 请求一次回调地址，把服务端
                                    // Set-Cookie 收下来，就不依赖网页渲染是否成功了。
                                    if (pageUrl != null &&
                                        pageUrl.contains("/aliyunLogin") &&
                                        pageUrl.contains("code=")
                                    ) {
                                        statusText = "正在换取登录会话…"
                                        captureSessionFromCallback(pageUrl) { cookie ->
                                            if (cookie != null) {
                                                statusText = "登录成功，正在返回智能中枢…"
                                                onCookie(cookie)
                                            } else {
                                                statusText = "已登录，但没拿到会话 Cookie，请重试"
                                            }
                                        }
                                    }
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: android.webkit.WebResourceError?,
                                ) {
                                    if (request?.isForMainFrame != true) return
                                    val code = error?.errorCode ?: -999
                                    val desc = error?.description?.toString().orEmpty()
                                    statusText = "网页加载失败（$code $desc）"
                                    runCatching {
                                        java.io.File(ctx.filesDir, "meoo_login_diag.txt")
                                            .writeText("ERR_CODE=$code\nDESC=$desc\nURL=${request.url}")
                                    }
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): Boolean = false

                                override fun onPageFinished(view: WebView?, pageUrl: String?) {
                                    // 阿里云这页是裸的框架样式，注入一层品牌化的皮肤（只改外观，不动结构）
                                    view?.evaluateJavascript(MEOO_STYLE_JS, null)
                                    val host = runCatching { URL(pageUrl.orEmpty()).host }
                                        .getOrNull().orEmpty()
                                    if (host.endsWith("meoo.com") && harvest()) return
                                    view?.evaluateJavascript(DIAGNOSE_JS) { result ->
                                        val text = result.orEmpty().trim('"').replace("\\\"", "\"")
                                        diagText = text
                                        pageErrorHint(text)?.let { statusText = it }
                                        runCatching {
                                            java.io.File(ctx.filesDir, "meoo_login_diag.txt")
                                                .writeText(text + "\n" + pageUrl.orEmpty())
                                        }
                                    }
                                }
                            }
                            webChromeClient = object : android.webkit.WebChromeClient() {
                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            loadUrl(url)
                        }
                    },
                )
            }

            // 顶部细进度条：只在加载中显示，加载完自动消失
            if (progress in 1..99) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .height(2.5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(animatedProgress)
                            .height(2.5.dp)
                            .background(
                                Brush.horizontalGradient(
                                    listOf(Color(0xFF7C5CFF), Color(0xFFA78BFA)),
                                ),
                            ),
                    )
                }
            }

            // 悬浮关闭：长按 1.2 秒看诊断
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 8.dp, end = 14.dp)
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Color(0x99000000))
                    .combinedClickable(
                        onClick = onDismiss,
                        onLongClick = {
                            diagVisible = true
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text("✕", color = Color.White, fontSize = 15.sp)
            }

            // 登录状态（正在等待 / 成功），常驻到关闭为止
            if (statusText.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 18.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xFFEDE8FF))
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Text(statusText, color = Color(0xFF5B3FD1), fontSize = 11.5.sp)
                }
            }

            // 底部提示：4 秒后淡出
            if (hintVisible && statusText.isEmpty()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 26.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0x9E000000))
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = "登录后自动返回智能中枢",
                        color = Color.White,
                        fontSize = 11.5.sp,
                    )
                }
            }

                    }
                }
            }

            // 诊断浮层（长按关闭按钮触发），默认完全不可见
            if (diagVisible) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xD9000000))
                        .combinedClickable(onClick = { diagVisible = false }),
                ) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth()
                            .padding(20.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFF141418))
                            .padding(16.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("登录页诊断", color = Color(0xFFA78BFA), fontWeight = FontWeight.SemiBold)
                        Text(
                            diagText.ifEmpty { "暂无诊断信息（页面还没加载完）" },
                            color = Color(0xFFD8D8E0),
                            fontSize = 11.sp,
                        )
                        Text("点任意处关闭", color = Color(0xFF8B8B96), fontSize = 10.sp)
                    }
                }
            }
        }
    }
}

/**
 * 直接返回真实登录入口。
 *
 * Scrapling 实测（2026-12-06）：`/api/auth/login_redirect` 302 到
 * `account.aliyun.com/sso/login.htm` 后，SSO 页能正常渲染手机号登录表单。
 * 以前拿 state 自拼 passport URL，反而绕过 account 域前置跳转与 meoo 访客 Cookie，
 * 这是登录链不稳定的根源之一。
 */
private fun resolveLoginUrl(): String = LOGIN_REDIRECT_URL

/** 注入：错误捕获 + Client Hints 伪装（`Android WebView` 品牌会触发部分页面降级）。 */
private const val INJECT_JS = """
(function () {
  try {
    if (!window.__synapseErrs) {
      window.__synapseErrs = [];
      window.addEventListener('error', function (e) {
        try {
          window.__synapseErrs.push(String((e && e.message) || e) + ' @' +
            String((e && e.filename) || '') + ':' + String((e && e.lineno) || 0));
        } catch (_) {}
      }, true);
    }
    if (!window.__synapseUaPatched && window.navigator) {
      window.__synapseUaPatched = true;
      var fake = {
        brands: [
          { brand: 'Google Chrome', version: '159' },
          { brand: 'Chromium', version: '159' },
          { brand: 'Not=A?Brand', version: '24' }
        ],
        mobile: true,
        platform: 'Android',
        getHighEntropyValues: function () { return Promise.resolve({ platform: 'Android', mobile: true }); },
        toJSON: function () { return { brands: this.brands, mobile: true, platform: 'Android' }; }
      };
      try {
        Object.defineProperty(navigator, 'userAgentData', { get: function () { return fake; }, configurable: true });
      } catch (_) {}
    }
  } catch (e) {}
})();
"""

/**
 * 登录页皮肤：阿里云 oneday 的 passport 页只带框架样式，在手机上看很「裸」。
 *
 * 只做外观层覆盖（字体、输入框、按钮圆角与主色），**不隐藏、不移除任何元素**——
 * 页面的 DOM 是 JS 动态生成的，class 名不稳定，一旦按 class 删元素就可能把
 * 「获取验证码」这类关键控件一起干掉，登录直接瘸掉。宁可少改，也不能改坏。
 */
private const val MEOO_STYLE_JS = """
(function () {
  try {
    if (document.getElementById('synapse-login-skin')) return;
    var style = document.createElement('style');
    style.id = 'synapse-login-skin';
    style.textContent = [
      'html,body{background:#fff !important;}',
      'body{font-family:-apple-system,BlinkMacSystemFont,"PingFang SC","HarmonyOS Sans SC","Noto Sans SC",sans-serif !important;color:#16161a !important;}',
      'input{background:#f6f6fa !important;border:1px solid #e8e8f0 !important;border-radius:14px !important;',
      '  height:48px !important;padding:0 14px !important;font-size:15px !important;box-shadow:none !important;',
      '  transition:border-color .18s ease,background .18s ease !important;}',
      'input:focus{background:#fff !important;border-color:#7c5cff !important;outline:none !important;}',
      'button{border-radius:14px !important;font-size:16px !important;font-weight:600 !important;}',
      'button[type=submit],[class*=submit],[class*=primary]{background:linear-gradient(135deg,#7c5cff,#a78bfa) !important;',
      '  border:none !important;color:#fff !important;box-shadow:0 10px 24px -14px rgba(124,92,255,.95) !important;}',
      'a{color:#6f4bff !important;}'
    ].join('\n');
    document.head.appendChild(style);
  } catch (e) {}
})();
"""

/** 自检：正文长度、iframe 数、页面错误（长按关闭按钮可见，同时落盘）。 */
private const val DIAGNOSE_JS = """
(function(){
  try {
    return JSON.stringify({
      textLen: document.body ? document.body.innerText.length : 0,
      htmlLen: document.body ? document.body.innerHTML.length : 0,
      iframes: document.querySelectorAll('iframe').length,
      w: window.innerWidth,
      h: window.innerHeight,
      brands: (navigator.userAgentData && navigator.userAgentData.brands || [])
        .map(function (b) { return b.brand + ':' + b.version; }).join(','),
      head: (document.body ? document.body.innerText : '').replace(/\s+/g, ' ').slice(0, 300),
      errs: (window.__synapseErrs || []).slice(0, 3)
    });
  } catch (e) { return '{"diagError":"' + e + '"}'; }
})();
"""

private const val MEOO_ORIGIN = "https://meoo.com"

/** 登录入口：只用来取 `state`，移动端直接落地会白屏（见文件头注释）。 */
private const val LOGIN_REDIRECT_URL =
    "https://meoo.com/api/auth/login_redirect?redirect=https%3A%2F%2Fmeoo.com%2F"

private const val MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 16; PJE110) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/159.0.0.0 Mobile Safari/537.36"

/**
 * 卡片顶部的品牌头：图标 + 名字 + 一句用途说明。
 *
 * 「居中、华丽」这件事交给原生做比调阿里云的页面稳：那页的 DOM 是 JS 生成的，
 * class 名不稳定，按 class 改样式很容易把「获取验证码」这类控件一起改坏。
 */
@Composable
private fun MeooBrandHeader() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(listOf(Color(0xFF7C5CFF), Color(0xFFA78BFA))),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text("秒", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold)
        }
        Box(modifier = Modifier.height(10.dp))
        Text("秒悟", color = Color(0xFF17171C), fontSize = 19.sp, fontWeight = FontWeight.Bold)
        Box(modifier = Modifier.height(4.dp))
        Text(
            "使用阿里云账号登录 · 完成后自动返回智能中枢",
            color = Color(0xFF8A8A96),
            fontSize = 11.5.sp,
        )
    }
}

/**
 * 给本次登录分配一个**全新的设备身份**，并让上一个账号的会话失效。
 *
 * ## 为什么要换 device_id（多账号顶号的根因）
 *
 * 秒悟把会话与 `__meeo_device_id__` 强绑定，对照实测：
 * - 核心 4 个 Cookie + **正确** device_id → 200，`data.user_id` 有值；
 * - 核心 4 个 + **错误** device_id → 200 但 `data:null`，会话失效；
 * - 失效后再换回正确 device_id → **仍然失效，不可恢复**。
 *
 * 也就是说「device 不匹配」会被服务端判定成会话盗用并**永久吊销**。
 * 而 `CookieManager` 是全局共享的：登录第一个账号时 meoo 给设备定了 D1，
 * 登录第二个账号时服务端**不会**重新下发 device_id，WebView 仍带着 D1。
 * 服务端看到「同一设备 D1 又登了一次」，就把 D1 上的旧会话注销 —— 这就是
 * 「第二个账号登进来，第一个账号凭证失效」。
 *
 * 解法：**每次打开登录页前换一个新的 device_id**，让每个账号拿到独立设备身份。
 *
 * ## 为什么先“覆盖”旧会话而不是删掉
 *
 * 实测删 Cookie（`removeAllCookies` 或逐条 `Max-Age=0`）之后，App 内 WebView
 * 再开 passport 页会直接 `net::ERR_FAILED`，连表单都不渲染；同一个 URL 在
 * 别的 WebView 里却正常。所以这里只做**覆盖设值**：把旧的 `oneday_sid` 等
 * 写成一个明显无效的占位值，服务端自然不认，等价于「已登出」，
 * 又避开了删除触发的内核 bug。
 *
 * 新的 device_id 与旧会话一起被覆盖后，本次登录是干干净净的一台“新设备”。
 */
private fun resetDeviceIdentity() {
    val manager = CookieManager.getInstance()
    // 旧会话的 4 个核心 Cookie 覆盖成占位值（不删除，见上面注释）。
    // ⚠️ 必须显式写 `Domain=.meoo.com`：这 4 个 cookie 属于 `.meoo.com`，
    // 只按 `https://meoo.com` 写会变成一个 host-only 的同名 cookie，
    // 旧的那份依然在，请求时两个都会带出去，服务端会按旧值处理 —— 等于没覆盖。
    SESSION_COOKIE_NAMES.forEach { name ->
        runCatching {
            manager.setCookie(MEOO_ORIGIN, "$name=$EXPIRED_PLACEHOLDER; Domain=.meoo.com; Path=/")
        }
    }
    // 全新的设备指纹：每个账号一个，服务端据此认为是不同设备，不会互相顶号
    val freshDevice = java.util.UUID.randomUUID().toString()
    runCatching {
        manager.setCookie(MEOO_ORIGIN, "$DEVICE_ID_COOKIE=$freshDevice; Path=/")
    }
    runCatching { manager.flush() }
}

/**
 * 去掉占位会话 Cookie，得到一份可以直接存进账号池的干净 Cookie 串。
 *
 * 占位值是 [resetDeviceIdentity] 写的「上一个账号已登出」标记：留着它入池，
 * 下次请求就会带着 `oneday_sid=expired-by-new-login` 去打上游，必被判失效。
 */
private fun stripExpiredPlaceholders(cookie: String): String =
    cookie.split(";")
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.endsWith("=" + EXPIRED_PLACEHOLDER) }
        .joinToString("; ")

/** 秒悟会话的 4 个核心 Cookie（其余如 lang / cna 与会话无关）。 */
private val SESSION_COOKIE_NAMES = listOf(
    "oneday_sid",
    "oneday_sid.sig",
    "login_oneday_ticket",
    "login_oneday_ticket.sig",
)

/** 设备指纹 Cookie 名（秒悟按它认定“同一台设备”）。 */
private const val DEVICE_ID_COOKIE = "__meeo_device_id__"

/**
 * 旧会话覆盖用的占位值。
 *
 * 刻意用一个**结构上明显不是有效会话**的串：服务端会当成无效/已登出，
 * 而不会像「有效 sid + 错误 device_id」那样触发吊销逻辑。
 */
private const val EXPIRED_PLACEHOLDER = "expired-by-new-login"

/**
 * 用同一个 Cookie 再请求一次登录回调地址，把服务端 Set-Cookie 收进 CookieManager。
 *
 * 为什么要自己做一遍：阿里云登录成功会 302 到 `meoo.com/aliyunLogin?code=...`，
 * 那页是 SPA，WebView 里偶尔白屏或一直转圈，用户看起来就是「登录没反应」。
 * 直接发一次请求，服务端的会话 Cookie 一定会回，和页面渲染成什么样无关。
 */
private fun captureSessionFromCallback(
    callbackUrl: String,
    onResult: (String?) -> Unit,
) {
    Thread {
        // 剔除占位值：这是「上一个账号已登出」的标记，不能当成真 Cookie 发给服务端，
        // 否则服务端会认为带着一个坏会话去换票（实测坏会话 + 换票容易被判异常）。
        val cookieHeader = stripExpiredPlaceholders(
            CookieManager.getInstance().getCookie(MEOO_ORIGIN).orEmpty(),
        )
        var merged: String? = null
        runCatching {
            val conn = URL(callbackUrl).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.requestMethod = "GET"
            conn.setRequestProperty("Cookie", cookieHeader)
            conn.setRequestProperty("User-Agent", MOBILE_UA)
            try {
                conn.responseCode
                val setCookies = conn.headerFields["Set-Cookie"].orEmpty().toList()
                // setCookie/flush 同样要 Looper 线程，统一回主线程写
                val writeLatch = java.util.concurrent.CountDownLatch(1)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching {
                        val manager = CookieManager.getInstance()
                        setCookies.forEach { raw ->
                            runCatching { manager.setCookie(MEOO_ORIGIN, raw) }
                        }
                        manager.flush()
                    }
                    writeLatch.countDown()
                }
                writeLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)
            } finally {
                conn.disconnect()
            }
            val after = CookieManager.getInstance().getCookie(MEOO_ORIGIN).orEmpty()
            if (isLoggedIn(after)) {
                merged = stripExpiredPlaceholders(after)
            } else {
                // CookieManager 在部分 WebView 版本里读不到 HttpOnly 会话；
                // 用回调 URL 直接走一次原生 HTTP 作为兜底，服务端 Set-Cookie 照样能拿到。
                merged = runCatching {
                    MeooSmsClient.fetchMeooSession(MeooSmsClient.Session(), callbackUrl)
                }.getOrNull()?.takeIf { isLoggedIn(it) }
            }
        }
        val result = merged
        android.os.Handler(android.os.Looper.getMainLooper()).post { onResult(result) }
    }.start()
}

/** 从诊断 JSON 的 head 字段里找阿里云页面上的报错文案，转成一句给人看的状态。 */
private fun pageErrorHint(diagJson: String): String? {
    val text = diagJson.lowercase()
    val pairs = listOf(
        "验证码错误" to "验证码不正确，请重新获取",
        "验证码已失效" to "验证码已失效，请重新获取",
        "请重新获取" to "验证码已失效，请重新获取",
        "操作过于频繁" to "操作过于频繁，请稍后再试",
        "请拖动滑块" to "需要完成滑块验证",
        "安全验证" to "需要完成安全验证",
        "账号或密码" to "账号校验未通过",
    )
    for ((needle, hint) in pairs) {
        if (text.contains(needle.lowercase())) return hint
    }
    return null
}

/** 从 Compose 的 Context 往上找到宿主 Activity（Dialog 场景需要它来兜底刷白窗口背景）。 */
private fun android.content.Context.findActivity(): android.app.Activity? {
    var ctx: android.content.Context? = this
    while (ctx is android.content.ContextWrapper) {
        if (ctx is android.app.Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

/** 判定是否已拿到秒悟会话：两个关键 Cookie 都在才算。 */
private fun isLoggedIn(cookie: String): Boolean =
    cookie.contains("oneday_sid=") &&
        cookie.contains("login_oneday_ticket=") &&
        cookie.contains(SESSION_COOKIE_NAMES[0] + "=" + EXPIRED_PLACEHOLDER).not()
