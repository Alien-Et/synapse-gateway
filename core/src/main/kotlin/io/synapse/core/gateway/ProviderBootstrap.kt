package io.synapse.core.gateway

import io.synapse.core.provider.ProviderRegistry
import io.synapse.core.provider.antigravity.AntigravityProvider
import io.synapse.core.provider.chatgpt.ChatGPTProvider
import io.synapse.core.provider.cline.ClineProvider
import io.synapse.core.provider.codebuddy.CodeBuddyProvider
import io.synapse.core.provider.copilot.CopilotProvider
import io.synapse.core.provider.doubao.DoubaoProvider
import io.synapse.core.provider.doubaowork.DoubaoWorkProvider
import io.synapse.core.provider.huawei.CodeArtsProvider
import io.synapse.core.provider.huawei.OfficeAceProvider
import io.synapse.core.provider.loomy.LoomyProvider
import io.synapse.core.provider.mcloud.MCloudProvider
import io.synapse.core.provider.meoo.MeooProvider
import io.synapse.core.provider.minimax.MiniMaxProvider
import io.synapse.core.provider.qoder.QoderProvider
import io.synapse.core.provider.raccoon.RaccoonProvider
import io.synapse.core.provider.trae.TraeConstants
import io.synapse.core.provider.trae.TraeProvider
import io.synapse.core.provider.trae.TraeVersion
import io.synapse.core.provider.zcode.ZCodeProvider

/**
 * 内置供应商的登记处。
 *
 * 新增一个内置供应商时，只在这里加一行 `register(...)`，网关与其它 provider 都不需要改。
 */
internal fun registerBuiltinProviders(engine: GatewayEngine) {
    val registry: ProviderRegistry = engine.registry

    registry.register(
        TraeProvider(
            store = engine.store(),
            version = {
                val settings = engine.providerSettings(TraeProvider.ID)
                TraeVersion(
                    ideVersion = settings.option("ideVersion", "0.1.52"),
                    ideVersionCode = settings.option("ideVersionCode", "20260811"),
                )
            },
            defaultModel = {
                engine.providerSettings(TraeProvider.ID).defaultModel
                    .ifEmpty { TraeConstants.DEFAULT_CONFIG_NAME }
            },
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        LoomyProvider(
            defaultModel = { engine.providerSettings(LoomyProvider.ID).defaultModel },
            nowMillis = { engine.now() },
            hooks = engine.hooks,
        ),
    )

    registry.register(
        AntigravityProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        ChatGPTProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        CodeBuddyProvider(
            region = { engine.providerSettings(CodeBuddyProvider.ID).option("region", CodeBuddyProvider.REGION_CN) },
            nowMillis = { engine.now() },
            hooks = engine.hooks,
        ),
    )

    registry.register(
        RaccoonProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        MCloudProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        ClineProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        DoubaoProvider(
            // 线路（专家 / 极速）与固定窗口都是**用户偏好**，存 provider options，
            // 不进凭证 —— 换线路不该触发重新登录（与 customName 同一条纪律）。
            line = {
                engine.providerSettings(DoubaoProvider.ID)
                    .option("line", DoubaoProvider.LINE_FAST)
            },
            fixedWindow = {
                engine.providerSettings(DoubaoProvider.ID).option("fixedWindow", "true") != "false"
            },
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        DoubaoWorkProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        CopilotProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        MiniMaxProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        ZCodeProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        QoderProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        CodeArtsProvider(
            // 站点（国内 cn / 国外 global）是用户偏好，存 provider options，不进凭证——
            // 换站点只影响下一次登录落哪个授权页，不动已登录的账号。
            region = { engine.providerSettings(CodeArtsProvider.ID).option("region", CodeArtsProvider.REGION_CN) },
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        OfficeAceProvider(
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )

    registry.register(
        MeooProvider(
            // 线路（侧问 / 完整 Agent）是用户偏好，存 provider options，不进凭证 ——
            // 换线路不该触发重新登录。
            line = {
                engine.providerSettings(MeooProvider.ID)
                    .option("line", MeooProvider.LINE_BTW)
            },
            hooks = engine.hooks,
            nowMillis = { engine.now() },
        ),
    )
}
