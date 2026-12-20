package io.synapse.core.provider.zcode

import com.google.gson.JsonObject
import io.synapse.core.provider.DeviceAuthPoll
import io.synapse.core.provider.DeviceAuthTicket
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderHooks
import io.synapse.core.util.NetworkErrorText
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.firstString
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.randomHex
import io.synapse.core.util.stringOrNull
import java.net.URI
import java.util.UUID

/**
 * ZCode 的 CLI OAuth 登录（`/api/v1/oauth/cli/…`）。
 *
 * ## 链路
 *
 * ```text
 * 1. POST {zcode}/api/v1/oauth/cli/init
 *    Authorization: Bearer <32 字节随机 hex>   X-Device-Mid: <UUID>
 *    {"provider":"zai"|"zai_cn"|"bigmodel"}
 *    → { flow_id, authorize_url, poll_interval_sec, expires_at }
 * 2. 浏览器打开 authorize_url，用户登录并授权
 * 3. GET  {zcode}/api/v1/oauth/cli/poll/{flow_id}
 *    同一个 Bearer + 同一个 X-Device-Mid
 *    → { status: pending|ready|failed, user:{...}, zai:{access_token}, bigmodel:{access_token}, token:<JWT> }
 * 4. 用站点 token 换业务令牌 → 建/读 API Key → 探测可达基址
 * ```
 *
 * ## 为什么 Bearer 是随机的、还必须原样复用
 *
 * `init` 和 `poll` 用**同一把一次性随机令牌**做配对：上游靠它把「谁发起的流程」
 * 和「谁来取结果」绑在一起。所以 [state] 里必须存它 —— 网关重启后拿着 state
 * 仍能继续轮询，不需要任何服务端状态。
 *
 * ## 为什么不改写 `authorize_url` 的 redirect
 *
 * 上游把 `authorize_url` 指向**它自己的服务端回调页**
 * （`/api/v1/oauth/cli/callback/{zai|zai_cn|bigmodel}`）。登录完成后浏览器 GET 那一页，
 * 服务端自己完成换码，`poll` 立刻返回 `ready`。
 *
 * 曾经的做法是把它改写成桌面端的 `/app/oauth/login?redirect=zcode://...` 中转页，
 * 结果 Android WebView 在该页同步执行 `fetch(callback)` + `location.assign(zcode://)`
 * 时，自定义协议的顶层导航会**中断未完成的异步 fetch**，页面报「授权失败」。
 * 所以这里只校验 https，一个字符都不改。
 *
 * ## `zai_cn` 与 `bigmodel` 都取 `bigmodel` 那份 token
 *
 * 国内站（zchat.z.ai）的账号如果没在 bigmodel.cn 开通过 Coding Plan，
 * `ready` 里就没有 `bigmodel.access_token`。这不是网络问题，是**账号问题**，
 * 必须给一句能照做的提示，而不是笼统的「没有返回令牌」。
 */
internal class ZCodeLogin(
    private val hooks: ProviderHooks,
    private val nowMillis: () -> Long,
) {

    /** 一次进行中的流程；[toState] 后可跨进程重建。 */
    private data class Flow(
        val flowId: String,
        val device: String,
        val pollAuth: String,
        val login: String,
        val deadline: Long,
    ) {
        fun toState(): String = listOf(
            flowId,
            device,
            pollAuth,
            login,
            deadline.toString(),
        ).joinToString("|")

        companion object {
            fun parse(raw: String): Flow? {
                val parts = raw.split('|')
                if (parts.size != 5) return null
                val deadline = parts[4].toLongOrNull() ?: return null
                if (parts[0].isEmpty() || parts[2].isEmpty()) return null
                return Flow(
                    flowId = parts[0],
                    device = parts[1],
                    pollAuth = parts[2],
                    login = ZCodeApi.normalizeLogin(parts[3]),
                    deadline = deadline,
                )
            }
        }
    }

    fun start(site: String): DeviceAuthTicket {
        val login = ZCodeApi.normalizeLogin(site)
        val device = UUID.randomUUID().toString()
        val pollAuth = "Bearer " + randomHex(32)
        val body = JsonObject().apply { addProperty("provider", login) }
        val data = try {
            ZCodeApi.call(
                method = "POST",
                url = ZCodeApi.ZCODE + "/api/v1/oauth/cli/init",
                auth = pollAuth,
                body = body,
                device = device,
            )
        } catch (e: Exception) {
            throw IllegalStateException("ZCode 登录初始化失败：${describe(e)}")
        }
        val flowId = data.firstString("flow_id")
        val authorizeUrl = resolveAuthorizeUrl(data.firstString("authorize_url"))
        if (flowId.isEmpty()) throw IllegalStateException("ZCode 没有返回登录流程标识，请稍后重试")
        val intervalSec = data.longOrNull("poll_interval_sec") ?: 0L
        // expires_at 是**秒级** epoch；有的版本给毫秒，按量级区分
        val rawExpires = data.longOrNull("expires_at") ?: 0L
        val deadline = when {
            rawExpires > 1_000_000_000_000L -> rawExpires
            rawExpires > 0L -> rawExpires * 1000L
            else -> nowMillis() + DEFAULT_DEADLINE_MS
        }
        val flow = Flow(flowId, device, pollAuth, login, deadline)
        hooks.onLog(
            "ZCode 登录已发起（${ZCodeApi.siteName(ZCodeApi.siteForLogin(login))}，" +
                "轮询间隔 ${maxOf(intervalSec, 1)} 秒）：请在浏览器完成授权",
        )
        return DeviceAuthTicket(loginUrl = authorizeUrl, state = flow.toState())
    }

    fun poll(state: String): DeviceAuthPoll {
        val flow = Flow.parse(state)
            ?: return DeviceAuthPoll.Failed("ZCode 登录流程已失效，请重新发起登录")
        if (nowMillis() > flow.deadline) {
            return DeviceAuthPoll.Failed("ZCode 登录已超时，请重新发起")
        }
        val data = try {
            ZCodeApi.call(
                method = "GET",
                url = ZCodeApi.ZCODE + "/api/v1/oauth/cli/poll/" + flow.flowId,
                auth = flow.pollAuth,
                device = flow.device,
            )
        } catch (e: ZCodeApi.ZCodeServiceException) {
            // 终态错误立刻终止：否则用户会对着「正在登录…」等满五分钟
            if (e.isFatal) {
                hooks.onLog("ZCode 轮询终止：${e.message}")
                return DeviceAuthPoll.Failed(fatalMessage(e))
            }
            return DeviceAuthPoll.Pending
        } catch (e: Exception) {
            // 单次网络抖动不算失败
            hooks.onLog("ZCode 轮询异常：${NetworkErrorText.logText(e, "zcode.z.ai")}")
            return DeviceAuthPoll.Pending
        }

        val status = data.stringOrNull("status").orEmpty()
        val user = data.objOrNull("user")
        when (status) {
            "", "pending" -> return DeviceAuthPoll.Pending
            "failed" -> return DeviceAuthPoll.Failed("ZCode 授权被拒绝（在授权页取消了）")
            "ready" -> Unit
            else -> return DeviceAuthPoll.Failed("ZCode 返回了未知状态：$status")
        }

        val site = ZCodeApi.siteForLogin(flow.login)
        val token = siteToken(data, flow.login)
        if (token.isEmpty()) {
            return DeviceAuthPoll.Failed(missingTokenHint(flow.login))
        }
        val jwt = data.firstString("token")
        return try {
            DeviceAuthPoll.Success(signedIn(site, token, jwt, flow.device, user))
        } catch (e: Exception) {
            hooks.onLog("ZCode 换 Key 失败：${NetworkErrorText.logText(e, "zcode.z.ai")}")
            DeviceAuthPoll.Failed(e.message ?: "ZCode 换取 API Key 失败")
        }
    }

    // ------------------------------------------------------------------ 换 Key

    /**
     * 用站点 token 换出一份可长期使用的凭证。
     *
     * 步骤与官方 CLI 一致：业务登录 → 读客户信息 → 挑默认机构/项目 → 找到或建
     * `zcode-api-key` → 读 secret。读不到 secret（BigModel 已关闭 `/copy`）时
     * 改走短期 PAT，并把续换所需的定位信息全部写进凭证。
     */
    private fun signedIn(
        site: String,
        token: String,
        jwt: String,
        device: String,
        user: JsonObject?,
    ): ProviderAccount {
        val apiRoot = ZCodeApi.apiRootOf(site)
        val name = ZCodeApi.siteName(site)
        val auth = try {
            ZCodeApi.bizAuth(site, token)
        } catch (e: Exception) {
            throw IllegalStateException("$name 登录：${e.message ?: "换取业务令牌失败"}")
        }
        val info = try {
            ZCodeApi.call("GET", "$apiRoot/api/biz/customer/getCustomerInfo", auth, device = device)
        } catch (e: Exception) {
            throw IllegalStateException("$name 账号：${e.message ?: "读取账号信息失败"}")
        }
        val project = ZCodeApi.personalProject(info)
            ?: throw IllegalStateException("这个 $name 账号还没有可用于创建 API Key 的项目")
        val keysUrl = ZCodeApi.keysUrl(apiRoot, project.first, project.second)

        var key = ""
        var patApiKeyId = ""
        var bizToken = ""
        var patExpiresAt = 0L
        try {
            key = ZCodeApi.projectKey(site, keysUrl, auth, KEY_NAME)
        } catch (e: ZCodeApi.CopyRefusedException) {
            // 上游不再提供 /copy：切短期 PAT，把定位信息一并落盘
            bizToken = ZCodeApi.bareToken(auth)
            val token2 = try {
                ZCodeApi.fetchProjectToken(apiRoot, project.first, project.second, e.apiKeyId, bizToken, nowMillis())
            } catch (patError: Exception) {
                throw IllegalStateException("$name 项目访问令牌：${patError.message ?: "获取失败"}")
            }
            patApiKeyId = e.apiKeyId
            patExpiresAt = token2.expiresAt
            key = token2.key
            hooks.onLog("$name 已关闭 secret 读取，改用短期项目访问令牌（到期自动续换）")
        }

        val plan = ZCodeApi.planOf(site, key)
        // 探测可达基址：国内网络打 api.z.ai 常常 TLS 握手就断，登录时就把能用的那条记下来
        val base = ZCodeApi.pickReachableBase(site, key) ?: ZCodeApi.baseOf(site)
        val accountName = formatAccountName(user)
        val uid = extractUserId(user).ifEmpty { accountName }.ifEmpty { "zcode-" + key.takeLast(12) }
        val credential = ZCodeCredential(
            key = key,
            base = base,
            site = site,
            jwt = jwt,
            device = device,
            uid = uid,
            account = accountName,
            plan = plan,
            patOrigin = if (patApiKeyId.isNotEmpty()) apiRoot else "",
            patOrg = if (patApiKeyId.isNotEmpty()) project.first else "",
            patProject = if (patApiKeyId.isNotEmpty()) project.second else "",
            patApiKeyId = patApiKeyId,
            bizToken = bizToken,
            patExpiresAt = patExpiresAt,
        )
        return ProviderAccount(
            providerId = ZCodeProvider.ID,
            uid = uid,
            nickname = accountName.ifEmpty { name },
            secret = credential.toSecret(),
        )
    }

    // ------------------------------------------------------------------ 工具

    /** 只接受 https 的授权页地址（防上游返回 `javascript:` 之类）。 */
    private fun resolveAuthorizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) throw IllegalStateException("ZCode 没有返回登录页")
        if (!trimmed.startsWith("https://")) throw IllegalStateException("ZCode 返回的登录页地址不合法")
        val parsed = runCatching { URI(trimmed) }.getOrNull()
            ?: throw IllegalStateException("ZCode 返回的登录页地址不合法")
        if (!parsed.scheme.equals("https", ignoreCase = true) || parsed.host.isNullOrBlank()) {
            throw IllegalStateException("ZCode 返回的登录页地址不合法")
        }
        return trimmed
    }

    /** 按登录入口取站点 token：`zai` 取 `zai`，其余取 `bigmodel`。 */
    private fun siteToken(data: JsonObject, login: String): String {
        val bucket = if (ZCodeApi.normalizeLogin(login) == ZCodeApi.SITE_ZAI) {
            data.objOrNull("zai")
        } else {
            data.objOrNull("bigmodel")
        } ?: return ""
        return bucket.firstString("access_token", "accessToken")
    }

    private fun missingTokenHint(login: String): String = when (ZCodeApi.normalizeLogin(login)) {
        ZCodeApi.SITE_ZAI_CN ->
            "该 Z.ai 国内站账号未关联 BigModel 账号，无法获取 GLM Coding Plan 凭证；" +
                "请用同一手机号在 bigmodel.cn 开通后再试，或直接点「登录 BigModel」"
        else -> "ZCode 没有返回访问令牌，请重新发起登录"
    }

    private fun fatalMessage(e: ZCodeApi.ZCodeServiceException): String = when (e.businessCode) {
        3004 -> "登录流程已失效或授权回调未通过，请重新发起登录"
        3012 -> "ZCode 风控拦截了这次请求：请关闭代理或切换网络后重新登录"
        else -> "ZCode 登录失败：${e.message}"
    }

    private fun describe(e: Exception): String {
        val raw = e.message.orEmpty()
        if (raw.isNotEmpty() && raw.any { it.code in 0x4E00..0x9FFF }) return raw
        return NetworkErrorText.describe(e, "zcode.z.ai")
    }

    /** 显示名：剥掉 `@phone.local` 后缀（上游用手机号注册时会给这种假邮箱）。 */
    private fun formatAccountName(user: JsonObject?): String {
        if (user == null) return ""
        var email = user.stringOrNull("email").orEmpty().trim()
        if (email.endsWith("@phone.local", ignoreCase = true)) {
            email = email.dropLast("@phone.local".length).trim()
        }
        return listOf(
            email,
            user.stringOrNull("name").orEmpty(),
            user.stringOrNull("user_id").orEmpty(),
            user.stringOrNull("displayName").orEmpty(),
            user.stringOrNull("username").orEmpty(),
            user.stringOrNull("id").orEmpty(),
        ).firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }

    /** 稳定 uid：优先 `user_id` / `id`（多号去重必须靠它，邮箱改名不影响）。 */
    private fun extractUserId(user: JsonObject?): String {
        if (user == null) return ""
        return user.firstString("user_id", "id")
    }

    private companion object {
        /** 项目里 Key 的固定名字（与官方 CLI 一致，便于用户在同一账号下复用）。 */
        const val KEY_NAME = "zcode-api-key"
        const val DEFAULT_DEADLINE_MS = 5L * 60 * 1000
    }
}
