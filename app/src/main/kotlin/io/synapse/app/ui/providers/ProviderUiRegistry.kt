package io.synapse.app.ui.providers

import java.util.concurrent.ConcurrentHashMap
import io.synapse.app.ui.providers.antigravity.AntigravityUi
import io.synapse.app.ui.providers.chatgpt.ChatGPTUi
import io.synapse.app.ui.providers.cline.ClineUi
import io.synapse.app.ui.providers.codebuddy.CodeBuddyUi
import io.synapse.app.ui.providers.copilot.CopilotUi
import io.synapse.app.ui.providers.custom.CustomUi
import io.synapse.app.ui.providers.doubao.DoubaoUi
import io.synapse.app.ui.providers.doubaowork.DoubaoWorkUi
import io.synapse.app.ui.providers.huawei.CodeArtsUi
import io.synapse.app.ui.providers.huawei.OfficeAceUi
import io.synapse.app.ui.providers.loomy.LoomyUi
import io.synapse.app.ui.providers.mcloud.MCloudUi
import io.synapse.app.ui.providers.meoo.MeooUi
import io.synapse.app.ui.providers.minimax.MiniMaxUi
import io.synapse.app.ui.providers.qoder.QoderUi
import io.synapse.app.ui.providers.raccoon.RaccoonUi
import io.synapse.app.ui.providers.trae.TraeUi
import io.synapse.app.ui.providers.zcode.ZCodeUi

/**
 * 供应商 UI 组件的登记处。
 *
 * 新增一个供应商 = 新增一个 `ProviderUi` 实现 + 在这里加一行。
 * 页面只按 `providerId` 取组件，不认识任何具体供应商。
 */
object ProviderUiRegistry {

    private val builtin: Map<String, ProviderUi> = listOf(
        TraeUi,
        LoomyUi,
        CodeBuddyUi,
        AntigravityUi,
        RaccoonUi,
        MCloudUi,
        ChatGPTUi,
        ClineUi,
        DoubaoUi,
        DoubaoWorkUi,
        MeooUi,
        CopilotUi,
        MiniMaxUi,
        ZCodeUi,
        QoderUi,
        CodeArtsUi,
        OfficeAceUi,
    ).associateBy { it.id }

    private val customCache = ConcurrentHashMap<String, ProviderUi>()

    fun of(providerId: String): ProviderUi? = when {
        builtin.containsKey(providerId) -> builtin[providerId]
        // 每个自定义供应商一个实例：组件需要知道自己绑定的 providerId，缓存实例避免重复创建导致 Compose 无法跳过重组
        providerId.startsWith(CUSTOM_PREFIX) -> customCache.computeIfAbsent(providerId) { CustomUi(it) }
        else -> null
    }

    fun require(providerId: String): ProviderUi =
        of(providerId) ?: error("没有为供应商 $providerId 注册 UI 组件")

    const val CUSTOM_PREFIX = "custom:"
}
