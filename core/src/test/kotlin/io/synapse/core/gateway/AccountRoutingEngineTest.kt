package io.synapse.core.gateway

import io.synapse.core.InMemoryKeyValueStore
import io.synapse.core.provider.AuthKind
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.Provider
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderModelCatalogView
import io.synapse.core.provider.QuotaPack
import io.synapse.core.provider.RegionAwareSupport
import io.synapse.core.provider.UpstreamError
import kotlin.test.Test
import kotlin.test.assertEquals

class AccountRoutingEngineTest {

    private inner class PacksProvider(
        override val id: String,
        private val packsByUid: Map<String, List<QuotaPack>>,
        private val regions: List<String> = emptyList(),
    ) : Provider, RegionAwareSupport {
        override val displayName = id
        override val authKind = AuthKind.NONE
        override fun listModels(account: ProviderAccount?) = ProviderModelCatalogView(emptyList(), true, "")
        override fun resolveModel(requested: String) = requested
        override fun classify(status: Int, body: String) = UpstreamError(ErrorKind.CLIENT, body)
        override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall =
            throw UnsupportedOperationException()
        override fun creditPacks(account: ProviderAccount): List<QuotaPack> =
            packsByUid[account.uid].orEmpty()
        override fun regionOf(account: ProviderAccount): String? = regions.firstOrNull()
        override fun regions(): List<String> = regions
    }

    private fun engineWith(provider: PacksProvider): GatewayEngine {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        engine.registry.register(provider)
        engine.pool.upsert(ProviderAccount(provider.id, "a", "号A", "{}"))
        engine.pool.upsert(ProviderAccount(provider.id, "b", "号B", "{}"))
        engine.pool.updateCredits(provider.id, "a", 1000)
        engine.pool.updateCredits(provider.id, "b", 10)
        return engine
    }

    private fun setting(engine: GatewayEngine, providerId: String, mode: String) {
        engine.updateProviderSettings(
            providerId,
            ProviderSettings(options = mapOf(AccountRoutingPolicy.OPTION_KEY to mode)),
        )
    }

    @Test
    fun `用量均衡按剩余百分比选号，切回轮流恢复优先级与余额`() {
        val provider = PacksProvider(
            "p",
            mapOf(
                "a" to listOf(QuotaPack(name = "w", limit = 100, remain = 30)),
                "b" to listOf(QuotaPack(name = "w", limit = 100, remain = 90)),
            ),
        )
        val engine = engineWith(provider)
        engine.accountRouting.observe("p", "a", provider.creditPacks(engine.pool.account("p", "a")!!))
        engine.accountRouting.observe("p", "b", provider.creditPacks(engine.pool.account("p", "b")!!))

        setting(engine, "p", AccountRoutingPolicy.USAGE)
        assertEquals("b", engine.pickAccount("p")?.uid)

        setting(engine, "p", AccountRoutingPolicy.ROTATE)
        assertEquals("a", engine.pickAccount("p")?.uid)

        setting(engine, "p", "bogus")
        assertEquals("a", engine.pickAccount("p")?.uid)
    }

    @Test
    fun `到期优先按到期压力选号`() {
        val nowSec = System.currentTimeMillis() / 1000
        val provider = PacksProvider(
            "p",
            mapOf(
                "a" to listOf(QuotaPack(name = "w", limit = 100, remain = 80, expireAt = nowSec + 3 * 3600)),
                "b" to listOf(QuotaPack(name = "w", limit = 100, remain = 50, expireAt = nowSec + 20 * 60)),
            ),
        )
        val engine = engineWith(provider)
        engine.accountRouting.observe("p", "a", provider.creditPacks(engine.pool.account("p", "a")!!))
        engine.accountRouting.observe("p", "b", provider.creditPacks(engine.pool.account("p", "b")!!))

        setting(engine, "p", AccountRoutingPolicy.PACE)
        assertEquals("b", engine.pickAccount("p")?.uid)
    }

    private class RegionPacksProvider : Provider, RegionAwareSupport {
        override val id = "rp"
        override val displayName = "rp"
        override val authKind = AuthKind.NONE
        override fun listModels(account: ProviderAccount?) = ProviderModelCatalogView(emptyList(), true, "")
        override fun resolveModel(requested: String) = requested
        override fun classify(status: Int, body: String) = UpstreamError(ErrorKind.CLIENT, body)
        override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall =
            throw UnsupportedOperationException()
        override fun regionOf(account: ProviderAccount): String? =
            if (account.uid == "cn") "cn" else "global"
        override fun regions(): List<String> = listOf("cn", "global")
    }

    @Test
    fun `cachedCreditsOf 按区域分别合计缓存余额`() {
        val engine = GatewayEngine(InMemoryKeyValueStore())
        engine.registry.register(RegionPacksProvider())
        engine.pool.upsert(ProviderAccount("rp", "cn", "国内号", "{}"))
        engine.pool.upsert(ProviderAccount("rp", "gl", "国外号", "{}"))
        engine.pool.updateCredits("rp", "cn", 100)
        engine.pool.updateCredits("rp", "gl", 900)
        assertEquals(100L, engine.cachedCreditsOf("rp", "cn"))
        assertEquals(900L, engine.cachedCreditsOf("rp", "global"))
        assertEquals(1000L, engine.cachedCreditsOf("rp"))
    }

    @Test
    fun `区域型供应商的选号同样应用路由策略`() {
        val provider = PacksProvider(
            "p",
            mapOf(
                "a" to listOf(QuotaPack(name = "w", limit = 100, remain = 30)),
                "b" to listOf(QuotaPack(name = "w", limit = 100, remain = 90)),
            ),
            regions = listOf("cn"),
        )
        val engine = engineWith(provider)
        engine.accountRouting.observe("p", "a", provider.creditPacks(engine.pool.account("p", "a")!!))
        engine.accountRouting.observe("p", "b", provider.creditPacks(engine.pool.account("p", "b")!!))

        setting(engine, "p", AccountRoutingPolicy.USAGE)
        assertEquals("b", engine.pickAccount("p", region = "cn")?.uid)

        setting(engine, "p", AccountRoutingPolicy.ROTATE)
        assertEquals("a", engine.pickAccount("p", region = "cn")?.uid)
    }
}
