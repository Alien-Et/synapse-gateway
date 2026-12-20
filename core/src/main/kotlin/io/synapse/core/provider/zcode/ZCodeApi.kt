package io.synapse.core.provider.zcode

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.synapse.core.util.HttpSupport
import io.synapse.core.util.arrayOrNull
import io.synapse.core.util.firstString
import io.synapse.core.util.longOrNull
import io.synapse.core.util.objOrNull
import io.synapse.core.util.stringOrNull
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.util.UUID

/**
 * ZCode（GLM Coding Plan）的上游协议层。
 *
 * 这一层只做「怎么打上游」：拼 URL、带哪几个头、把 `{code,msg,data}` 信封拆开。
 * 登录流程、凭证形态、对话转换分别在同包的 [ZCodeLogin] / [ZCodeCredential] /
 * [ZCodeProvider] 里，互不越界。
 *
 * ## 三个站点，别搞混
 *
 * | 站点 | 基址 | 干什么 |
 * |---|---|---|
 * | ZCode 自己 | `https://zcode.z.ai` | 登录流程（`/api/v1/oauth/cli/…`）、客户端配置、gift 额度 |
 * | Z.ai 国际 | `https://api.z.ai` | 业务 API（换 Key、套餐）、Coding Plan 对话 |
 * | BigModel 国内 | `https://bigmodel.cn` | 同上，国内账号 |
 *
 * **只有打 `zcode.z.ai` 才带 `X-Device-Mid`**。上游的网关按 host 分流，
 * 给 `api.z.ai` 多塞一个设备头不会更安全，反而和官方客户端的请求形状不一致。
 *
 * ## 响应信封
 *
 * 所有 `/api/…` 都包一层 `{"code":0,"msg":"","data":{...}}`。
 * 成功判据是 **`code` 缺失、或等于 `"0"`、或等于 `"200"`** ——
 * 上游不同版本有的不写 `code`、有的写数字 0、有的写字符串 "200"，
 * 只认其中一种会把成功当失败。业务错误码（如 `3004` 流程失效、`3012` 风控拦截）
 * 装在 `code` 里，必须原样带到 [ZCodeServiceException.businessCode]，
 * 否则「流程失效」会被当成「网络抖动」无限重试。
 */
internal object ZCodeApi {

    /** ZCode 自己的站点（登录流程 / 客户端配置 / gift）。 */
    const val ZCODE = "https://zcode.z.ai"

    /** Z.ai 国际站业务 API 根。 */
    const val ZAI_API = "https://api.z.ai"

    /** BigModel 国内站业务 API 根。 */
    const val BIGMODEL_API = "https://bigmodel.cn"

    /** Z.ai 国际站 Coding Plan 的 Anthropic/OpenAI 基址。 */
    const val ZAI_BASE = "$ZAI_API/api/coding/paas/v4"

    /** BigModel 国内站 Coding Plan 的 Anthropic/OpenAI 基址。 */
    const val BIGMODEL_BASE = "$BIGMODEL_API/api/coding/paas/v4"

    /** Z.ai 国际站的 Anthropic Messages 基址（拼 `/v1/messages`）。 */
    const val ZAI_ANTHROPIC_BASE = "$ZAI_API/api/anthropic"

    /** BigModel 国内站的 Anthropic Messages 基址（拼 `/v1/messages`）。 */
    const val BIGMODEL_ANTHROPIC_BASE = "https://open.bigmodel.cn/api/anthropic"

    /** 伪装成官方客户端用的版本号；UA 与 `clientVersion` 都取它，两处必须一致。 */
    const val APP_VERSION = "4.0.0"

    const val UA = "ZCode/$APP_VERSION"

    /** 建 Key 时的用途场景：`1` = Coding Plan。 */
    const val CODING_PLAN_SCENE = 1

    const val SITE_ZAI = "zai"
    const val SITE_ZAI_CN = "zai_cn"
    const val SITE_BIGMODEL = "bigmodel"

    /** PAT 提前续换的余量：到期前 2 分钟就换新的，避免请求正好撞在过期瞬间。 */
    const val PAT_RENEW_LEAD_MS = 120_000L

    const val CONNECT_TIMEOUT_MS = 15_000
    const val READ_TIMEOUT_MS = 20_000

    /**
     * 归一化登录入口。
     *
     * 三个入口对应两套账号体系：`zai` 是国际站，`zai_cn`（zchat.z.ai）与 `bigmodel`
     * 都落 BigModel 的账本。**但 `zai_cn` 与 `bigmodel` 的登录页不同**，
     * 所以归一化只用于「登录时往 init 里传哪个 provider」，不能合并成一个值。
     */
    fun normalizeLogin(site: String): String = when (site) {
        SITE_BIGMODEL -> SITE_BIGMODEL
        SITE_ZAI_CN -> SITE_ZAI_CN
        else -> SITE_ZAI
    }

    /** 该登录入口最终落到哪个**业务站点**（决定换 Key / 对话打哪个域）。 */
    fun siteForLogin(login: String): String = when (normalizeLogin(login)) {
        SITE_BIGMODEL, SITE_ZAI_CN -> SITE_BIGMODEL
        else -> SITE_ZAI
    }

    /** 业务站点对应的 API 根。 */
    fun apiRootOf(site: String): String = if (site == SITE_BIGMODEL) BIGMODEL_API else ZAI_API

    /** 业务站点对应的 Coding Plan 基址。 */
    fun baseOf(site: String): String = if (site == SITE_BIGMODEL) BIGMODEL_BASE else ZAI_BASE

    /** 站点展示名（错误提示里用）。 */
    fun siteName(site: String): String = if (site == SITE_BIGMODEL) "BigModel" else "Z.ai"

    /**
     * 凭证里存的是 OpenAI 兼容 base（`/api/coding/paas/v4`，`/models` 走它），
     * 而 Anthropic Messages 走另一条路径 `/api/anthropic/v1/messages`。
     *
     * 实测 `bigmodel.cn/api/coding/paas/v4/messages` 在带有效凭证时会 404
     * （Spring 报 `path: /v4/messages`），所以对话必须换成 Anthropic 专属基址。
     */
    fun anthropicBaseOf(base: String): String {
        val normalized = base.trim().trimEnd('/')
        return if (normalized.contains("bigmodel.cn")) BIGMODEL_ANTHROPIC_BASE else ZAI_ANTHROPIC_BASE
    }

    /** 上游业务错误（带 HTTP 状态与业务码，供登录流程判断是不是终态）。 */
    class ZCodeServiceException(
        val status: Int,
        val businessCode: Int,
        message: String,
    ) : Exception(message) {

        /** 限流：还能继续轮询。 */
        val isRateLimited: Boolean get() = status == 429 || businessCode == 3002

        /**
         * 是否**不可恢复**（继续轮询没意义）。
         *
         * `3004` 是流程失效、`3012` 是风控拦截 —— 这两个必须立刻终止，
         * 否则用户会对着「正在登录…」等满五分钟。4xx 里 408/429 属于「再等等」，
         * 其余 4xx 都是确定性拒绝。
         */
        val isFatal: Boolean
            get() {
                if (isRateLimited) return false
                if (status in 400..499 && status != 408) return true
                return businessCode in FATAL_CODES
            }
    }

    /** 读 `data` 时发现「不是列表」——不能当成「列表为空」，否则会把失败当成功。 */
    class ZCodeDataException(message: String) : Exception(message)

    /** `/copy/{id}` 被上游拒绝（BigModel 已关闭该接口）：调用方据此切 PAT 路线。 */
    class CopyRefusedException(val apiKeyId: String, message: String) : Exception(message)

    private val FATAL_CODES = setOf(400, 401, 403, 404, 3001, 3003, 3004)

    // ------------------------------------------------------------------ HTTP

    /**
     * 打一次上游，返回整包 `{code,msg,data}`。
     *
     * [device] 非空且目标是 `zcode.z.ai` 时带 `X-Device-Mid`。
     * [auth] 是**已带 `Bearer ` 前缀**的完整头值；空串表示不带鉴权。
     */
    fun callEnvelope(
        method: String,
        url: String,
        auth: String = "",
        body: JsonObject? = null,
        device: String = "",
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        extraHeaders: Map<String, String> = emptyMap(),
    ): JsonObject {
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json"
        headers["User-Agent"] = UA
        if (auth.isNotEmpty()) headers["Authorization"] = auth
        if (url.startsWith("$ZCODE/")) {
            headers["X-Device-Mid"] = device.ifEmpty { UUID.randomUUID().toString() }
        }
        headers.putAll(extraHeaders)

        val conn = HttpSupport.open(
            url = url,
            method = method,
            headers = headers,
            body = if (method == "GET") null else body?.toString(),
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = readTimeoutMs,
        )
        val status: Int
        val text: String
        try {
            status = conn.responseCode
            text = HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }

        val envelope = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
        val rawCode = envelope?.get("code")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asString }.getOrNull()
        }.orEmpty()
        val businessCode = rawCode.toIntOrNull() ?: 0
        val ok = rawCode.isEmpty() || rawCode == "0" || rawCode == "200"
        if (status !in 200..299 || !ok) {
            throw ZCodeServiceException(
                status = status,
                businessCode = businessCode,
                message = messageOf(envelope, text, status, rawCode),
            )
        }
        return envelope ?: throw ZCodeDataException("上游返回的不是 JSON：${text.take(160)}")
    }

    /** 打一次上游，只取 `data` 对象（缺失按空对象）。 */
    fun call(
        method: String,
        url: String,
        auth: String = "",
        body: JsonObject? = null,
        device: String = "",
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        extraHeaders: Map<String, String> = emptyMap(),
    ): JsonObject = callEnvelope(method, url, auth, body, device, readTimeoutMs, extraHeaders)
        .objOrNull("data") ?: JsonObject()

    /**
     * 打一次上游，取 `data` **数组**。
     *
     * 上游的列表接口（API Key 列表、订阅列表）把数组放在 `data` 里；
     * 但错误响应可能 `data` 是 `null` 或对象。**必须区分「空列表」与「读不懂」**：
     * 把后者当空列表会让「没权限读列表」变成「这个号一把 Key 都没有」，
     * 于是每次登录都去建一把新 Key，把用户的 Key 列表刷满。
     */
    fun fetchArray(url: String, auth: String = "", device: String = ""): JsonArray {
        val envelope = callEnvelope("GET", url, auth, null, device)
        val raw = envelope.get("data")
        if (raw != null && raw.isJsonArray) return raw.asJsonArray
        if (raw == null || raw.isJsonNull) return JsonArray()
        throw ZCodeDataException("ZCode 没有返回列表：${envelope.toString().take(160)}")
    }

    private fun messageOf(
        envelope: JsonObject?,
        text: String,
        status: Int,
        rawCode: String,
    ): String {
        val msg = envelope?.firstString("msg", "message").orEmpty()
        if (msg.isNotEmpty()) {
            return if (rawCode.isEmpty()) msg else "$msg（$rawCode）"
        }
        if (text.isNotBlank()) return "HTTP $status：${text.take(160)}"
        return "HTTP $status"
    }

    // ------------------------------------------------------------------ 登录后换 Key

    /**
     * 把登录拿到的站点 token 换成**业务登录令牌**（已带 `Bearer `）。
     *
     * Z.ai 国际站要再走一次 `/api/auth/z/login`（它的 OAuth token 不能直接当业务令牌用）；
     * BigModel 的 token 本身就是业务令牌，原样加前缀即可。
     */
    fun bizAuth(site: String, token: String): String {
        if (site == SITE_BIGMODEL) return "Bearer $token"
        val body = JsonObject().apply { addProperty("token", token) }
        val data = call("POST", "$ZAI_API/api/auth/z/login", body = body)
        val access = data.firstString("access_token", "accessToken")
        if (access.isEmpty()) throw IllegalStateException("Z.ai 登录：没有返回业务令牌")
        return "Bearer $access"
    }

    /** 剥掉 `Bearer ` 前缀（PAT 接口要裸值）。 */
    fun bareToken(token: String): String {
        val trimmed = token.trim()
        return if (trimmed.startsWith("Bearer ", ignoreCase = true)) trimmed.substring(7).trim() else trimmed
    }

    /**
     * 从 `getCustomerInfo` 里挑一个能建 Key 的「默认机构 / 默认项目」。
     *
     * 优先 `organizationName` 含「默认机构」且 `projectName` 含「默认项目」的组合；
     * 都没有就取第一个可用的（跳过 `projectType == "2"`，那是个人共享项目，不能建 Key）。
     * 返回 `[orgId, projectId]`；一个可用项目都没有时返回 null。
     */
    fun personalProject(info: JsonObject?): Pair<String, String>? {
        val organizations = info?.arrayOrNull("organizations") ?: return null
        var fallback: Pair<String, String>? = null
        for (element in organizations) {
            val organization = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val orgId = organization.stringOrNull("organizationId").orEmpty()
            if (orgId.isEmpty()) continue
            val projects = organization.arrayOrNull("projects") ?: continue
            var selected = ""
            for (projectElement in projects) {
                val project = projectElement.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val projectId = project.stringOrNull("projectId").orEmpty()
                if (projectId.isEmpty()) continue
                if (project.stringOrNull("projectType").orEmpty() == "2") continue
                if (project.stringOrNull("projectName").orEmpty().contains("默认项目")) {
                    selected = projectId
                    break
                }
                if (selected.isEmpty()) selected = projectId
            }
            if (selected.isEmpty()) continue
            val candidate = orgId to selected
            if (organization.stringOrNull("organizationName").orEmpty().contains("默认机构")) return candidate
            if (fallback == null) fallback = candidate
        }
        return fallback
    }

    /** 项目下 API Key 列表的地址。 */
    fun keysUrl(apiRoot: String, org: String, project: String): String =
        "$apiRoot/api/biz/v1/organization/" + URLEncoder.encode(org, "UTF-8") +
            "/projects/" + URLEncoder.encode(project, "UTF-8") + "/api_keys"

    /**
     * 在项目里找到（没有就建一把）名为 [wantName] 的 Key，读出 `<id>.<secret>`。
     *
     * 读 secret 走 `/copy/{id}`；BigModel 已把该接口关掉（一律 403），
     * 这时抛 [CopyRefusedException] 带上 Key 的 id，由调用方切 PAT 路线 ——
     * 不能在这里静默回退，因为 PAT 路线需要调用方把定位信息写进凭证。
     */
    fun projectKey(site: String, keysUrl: String, auth: String, wantName: String): String {
        val name = siteName(site)
        val list = try {
            fetchArray(keysUrl, auth)
        } catch (e: Exception) {
            throw IllegalStateException("$name API keys：${e.message ?: "读取失败"}")
        }
        var id = ""
        for (element in list) {
            val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (item.stringOrNull("name").orEmpty() != wantName) continue
            val apiKey = item.firstString("apiKey")
            if (apiKey.isNotEmpty()) id = apiKey
        }
        if (id.isEmpty()) {
            val body = JsonObject().apply {
                addProperty("name", wantName)
                addProperty("usageScene", CODING_PLAN_SCENE)
            }
            val created = try {
                call("POST", keysUrl, auth, body)
            } catch (e: Exception) {
                throw IllegalStateException("$name API key：${e.message ?: "创建失败"}")
            }
            id = created.firstString("apiKey")
        }
        if (id.isEmpty()) throw IllegalStateException("$name 没有给出可用的 API Key")
        val secret = try {
            call("GET", "$keysUrl/copy/" + URLEncoder.encode(id, "UTF-8"), auth).firstString("secretKey")
        } catch (e: ZCodeServiceException) {
            if (isCopyUnavailable(e)) throw CopyRefusedException(id, "$name API key：${e.message}")
            throw IllegalStateException("$name API key：${e.message ?: "读取 secret 失败"}")
        } catch (e: Exception) {
            throw IllegalStateException("$name API key：${e.message ?: "读取 secret 失败"}")
        }
        if (secret.isEmpty()) throw IllegalStateException("$name 没有给出可用的 API Key")
        return "$id.$secret"
    }

    /** `/copy/{id}` 是否属于「上游不再提供该接口」（403/404，或 2xx 里塞了 403/404 业务码）。 */
    fun isCopyUnavailable(failure: ZCodeServiceException): Boolean =
        failure.status == 403 || failure.status == 404 ||
            (failure.status in 200..299 && failure.businessCode in setOf(403, 404))

    /** 一张短期 PAT 与它的到期时刻。 */
    data class ProjectToken(val key: String, val expiresAt: Long)

    /**
     * 换一张短期 PAT：`POST {root}/api/biz/v1/organization/{org}/projects/{project}/api_keys/{id}/access_tokens`。
     *
     * 请求体带 `clientType=zcode` 与 `clientVersion`，上游按它判断这是官方 CLI 而不是网页。
     * 有效期取 `expiresAt` 与 `expiresIn` 里**更早**的那个：两个字段同时给时上游自己也可能不一致，
     * 取最小值永远不会让我们拿着已过期的令牌去打上游。
     */
    fun fetchProjectToken(
        origin: String,
        org: String,
        project: String,
        apiKeyId: String,
        bizToken: String,
        nowMillis: Long,
    ): ProjectToken {
        val bare = bareToken(bizToken)
        if (bare.isEmpty() || origin.isEmpty() || org.isEmpty() || project.isEmpty() || apiKeyId.isEmpty()) {
            throw IllegalArgumentException("ZCode 项目访问令牌定位信息不完整")
        }
        val url = keysUrl(origin, org, project) + "/" + URLEncoder.encode(apiKeyId, "UTF-8") + "/access_tokens"
        val body = JsonObject().apply {
            addProperty("clientType", "zcode")
            addProperty("clientVersion", APP_VERSION)
        }
        val data = call("POST", url, "Bearer $bare", body)
        if (data.get("enable")?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asBoolean }.getOrNull() } == false) {
            throw IllegalStateException("ZCode 项目访问令牌已停用")
        }
        val access = data.firstString("accessToken")
        if (access.isEmpty()) throw IllegalStateException("ZCode 没有返回有效的项目访问令牌")
        val expiresAt = data.longOrNull("expiresAt")?.let { raw ->
            if (raw < 1_000_000_000_000L) raw * 1000L else raw
        } ?: 0L
        val expiresIn = data.longOrNull("expiresIn")?.let { seconds ->
            if (seconds > 0L) nowMillis + seconds * 1000L else 0L
        } ?: 0L
        val deadline = when {
            expiresAt > 0L && expiresIn > 0L -> minOf(expiresAt, expiresIn)
            expiresAt > 0L -> expiresAt
            expiresIn > 0L -> expiresIn
            else -> 0L
        }
        if (deadline <= nowMillis) throw IllegalStateException("ZCode 项目访问令牌已过期")
        return ProjectToken(access, deadline)
    }

    /**
     * 读当前有效套餐名。
     *
     * 只看 `status == "VALID"` 的那条 —— 已退订/已过期的订阅也在这个列表里，
     * 拿第一条的名字会显示成用户以为还在的套餐。
     */
    fun planOf(site: String, key: String): String {
        val apiRoot = apiRootOf(site)
        val list = runCatching { fetchArray("$apiRoot/api/biz/subscription/list", "Bearer ${bareToken(key)}") }
            .getOrNull() ?: return ""
        for (element in list) {
            val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (!item.stringOrNull("status").orEmpty().equals("VALID", ignoreCase = true)) continue
            return item.stringOrNull("productName").orEmpty().trim()
        }
        return ""
    }

    /**
     * 用 Key 打一次 `/models`，判断这条网络链路上该端点是否真的可达。
     *
     * 背景：`api.z.ai` 在国内部分网络会被直接切断（TLS 握手阶段 EOF）——
     * 端口能连但拿不到响应，表现为「配好了却一直调不通」。所以登录时就探一次，
     * 把**真正可达**的基址记进凭证，而不是等到用户发起对话才失败。
     */
    fun probeBase(base: String, key: String): Boolean {
        val url = base.trimEnd('/') + "/models"
        val conn: HttpURLConnection = try {
            HttpSupport.open(
                url = url,
                method = "GET",
                headers = mapOf(
                    "Authorization" to "Bearer ${bareToken(key)}",
                    "Accept" to "application/json",
                    "User-Agent" to UA,
                ),
                connectTimeoutMs = 4_000,
                readTimeoutMs = 6_000,
            )
        } catch (_: Exception) {
            return false
        }
        return try {
            conn.responseCode == 200
        } catch (_: Exception) {
            false
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 选一个真正可达的基址：优先登录站点，不通就换另一个。
     *
     * 两个都不通返回 null，调用方回退到 [baseOf]（让对话路径自己去撞，
     * 至少错误信息里能带上真实的失败原因）。
     */
    fun pickReachableBase(site: String, key: String): String? {
        val primary = baseOf(site)
        val alternate = if (primary == ZAI_BASE) BIGMODEL_BASE else ZAI_BASE
        if (probeBase(primary, key)) return primary
        if (probeBase(alternate, key)) return alternate
        return null
    }

    /** 模型目录：`GET {base}/models` 的 `data[].id`。 */
    fun models(base: String, key: String): List<String> {
        val url = base.trimEnd('/') + "/models"
        val conn = HttpSupport.open(
            url = url,
            method = "GET",
            headers = mapOf(
                "Authorization" to "Bearer ${bareToken(key)}",
                "Accept" to "application/json",
                "User-Agent" to UA,
            ),
            connectTimeoutMs = 12_000,
            readTimeoutMs = 15_000,
        )
        val status: Int
        val text: String
        try {
            status = conn.responseCode
            text = HttpSupport.readBody(conn)
        } finally {
            conn.disconnect()
        }
        if (status !in 200..299) throw ZCodeServiceException(status, 0, "HTTP $status：${text.take(160)}")
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: throw ZCodeDataException("模型目录不是 JSON：${text.take(160)}")
        val data = root.arrayOrNull("data") ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (element in data) {
            val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val id = item.firstString("id")
            if (id.isNotEmpty()) out.add(id)
        }
        return out.toList()
    }
}
