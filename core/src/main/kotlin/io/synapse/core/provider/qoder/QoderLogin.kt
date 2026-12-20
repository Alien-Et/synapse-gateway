package io.synapse.core.provider.qoder

import io.synapse.core.provider.DeviceAuthPoll
import io.synapse.core.provider.DeviceAuthTicket
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderHooks
import io.synapse.core.util.NetworkErrorText

/**
 * Qoder 的设备流登录。
 *
 * ## 链路
 *
 * ```text
 * 1. 本地生成 PKCE verifier / challenge、nonce、machineId
 * 2. WebView 打开 https://qoder.cn/device/selectAccounts?... 让用户登录授权
 * 3. 每 2 秒 GET openapi…/api/v1/deviceToken/poll → 拿 deviceToken
 * 4. POST openapi…/api/v1/me/jobToken → 换 jobToken（换不到就用 deviceToken 聊天）
 * 5. GET openapi…/api/v1/userinfo → 补 uid / 邮箱 / 昵称
 * ```
 *
 * ## state 里存什么
 *
 * `nonce|verifier|machineId|deadline` 四段，用 `|` 分隔。这些是**续轮询所需的全部信息**，
 * 存在 state 里就不需要服务端会话：网关重启后拿着 state 仍能继续轮询。
 *
 * verifier 不能丢也不能改 —— challenge 是它的 SHA-256，改一个字符上游就判 PKCE 校验失败。
 *
 * ## 为什么不用 WebView 拦截回调
 *
 * Qoder 的授权页是**服务端回调**：用户点完授权，浏览器落到上游自己的回调页，上游在服务端
 * 完成 code 交换，轮询接口随即返回 token。所以本地不需要监听端口，也不该改写任何 URL ——
 * 改写会让 WebView 的自定义协议导航打断页面里未完成的请求。
 */
internal class QoderLogin(
    private val hooks: ProviderHooks,
    private val nowMillis: () -> Long,
) {

    /** 一次进行中的流程。 */
    private data class Flow(
        val nonce: String,
        val verifier: String,
        val machineId: String,
        val deadline: Long,
    ) {
        fun toState(): String = listOf(nonce, verifier, machineId, deadline.toString()).joinToString("|")

        fun toApi(): QoderApi.DeviceFlow = QoderApi.DeviceFlow(
            verifier = verifier,
            nonce = nonce,
            machineId = machineId,
            authorizeUrl = "",
            deadline = deadline,
        )

        companion object {
            fun parse(raw: String): Flow? {
                val parts = raw.split('|')
                if (parts.size != 4) return null
                val deadline = parts[3].toLongOrNull() ?: return null
                if (parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) return null
                return Flow(
                    nonce = parts[0],
                    verifier = parts[1],
                    machineId = parts[2],
                    deadline = deadline,
                )
            }
        }
    }

    /** 发起登录：返回要展示给用户的授权页地址。 */
    fun start(): DeviceAuthTicket {
        val flow = try {
            QoderApi.startDeviceFlow()
        } catch (e: Exception) {
            throw IllegalStateException("Qoder 登录初始化失败：${NetworkErrorText.describe(e, HOST)}")
        }
        val authorizeUrl = flow.authorizeUrl.trim()
        if (authorizeUrl.isEmpty() || !authorizeUrl.startsWith("https://")) {
            throw IllegalStateException("Qoder 没有返回可用的登录页地址")
        }
        val local = Flow(
            nonce = flow.nonce,
            verifier = flow.verifier,
            machineId = flow.machineId,
            deadline = flow.deadline,
        )
        hooks.onLog("Qoder 登录已发起：请在浏览器完成授权（每 2 秒检查一次）")
        return DeviceAuthTicket(loginUrl = authorizeUrl, state = local.toState())
    }

    /** 轮询一次。 */
    fun poll(state: String): DeviceAuthPoll {
        val flow = Flow.parse(state)
            ?: return DeviceAuthPoll.Failed("Qoder 登录流程已失效，请重新发起登录")
        if (nowMillis() > flow.deadline) {
            return DeviceAuthPoll.Failed("Qoder 登录已超时，请重新发起")
        }
        val result = try {
            QoderApi.pollDevice(flow.toApi())
        } catch (e: Exception) {
            // 单次网络抖动不算失败：轮询每 2 秒一次，等下一轮就好
            hooks.onLog("Qoder 轮询异常：${NetworkErrorText.logText(e, HOST)}")
            return DeviceAuthPoll.Pending
        }
        return when (result) {
            is QoderApi.PollResult.Pending -> DeviceAuthPoll.Pending
            is QoderApi.PollResult.Failed -> DeviceAuthPoll.Failed(result.message)
            is QoderApi.PollResult.Ready -> {
                val credential = result.credential
                DeviceAuthPoll.Success(
                    ProviderAccount(
                        providerId = QoderProvider.ID,
                        uid = credential.uid,
                        nickname = credential.name.ifEmpty {
                            credential.email.ifEmpty { "Qoder" }
                        },
                        secret = credential.toSecret(),
                    ),
                )
            }
        }
    }

    /**
     * 同步一次模型目录，把结果写进凭证（不发网络以外的任何东西）。
     *
     * 目录同步失败不该影响额度刷新，所以调用方会包一层 `runCatching`。
     */
    fun syncCatalog(credential: QoderCredential): QoderCredential {
        val catalog = QoderApi.catalog(credential)
        return credential.copy(
            models = catalog.toModelsJson(),
            modelNames = catalog.toNamesJson(),
            disabledModels = catalog.disabled,
        )
    }

    private companion object {
        const val HOST = "qoder.cn"
    }
}
