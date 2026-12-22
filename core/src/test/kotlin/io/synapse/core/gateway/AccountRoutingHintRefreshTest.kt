package io.synapse.core.gateway

import io.synapse.core.InMemoryKeyValueStore
import io.synapse.core.provider.AuthKind
import io.synapse.core.provider.ChatCall
import io.synapse.core.provider.ErrorKind
import io.synapse.core.provider.Provider
import io.synapse.core.provider.ProviderAccount
import io.synapse.core.provider.ProviderModelCatalogView
import io.synapse.core.provider.QuotaPack
import io.synapse.core.provider.UpstreamError
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 账号路由快照刷新（scheduleRoutingHints）的线程池边界。
 *
 * 队列满时被拒绝的账号必须把 `inFlight` 回滚掉；否则这个号以后永远不能再刷新快照
 * （beginAttempt 恒为 false），usage / pace 会整体退回按余额选号，直到进程重启。
 */
class AccountRoutingHintRefreshTest {

    private class BlockingPacksProvider(
        override val id: String,
    ) : Provider {
        override val displayName = id
        override val authKind = AuthKind.NONE
        override fun listModels(account: ProviderAccount?) = ProviderModelCatalogView(emptyList(), true, "")
        override fun resolveModel(requested: String) = requested
        override fun classify(status: Int, body: String) = UpstreamError(ErrorKind.CLIENT, body)
        override fun openChat(account: ProviderAccount, openAiBody: String): ChatCall =
            throw UnsupportedOperationException()

        val calls = ConcurrentHashMap<String, Int>()
        val firstStarted = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun creditPacks(account: ProviderAccount): List<QuotaPack> {
            val n = calls.merge(account.uid, 1, Int::plus) ?: 1
            if (n == 1) {
                firstStarted.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            return listOf(QuotaPack(name = "w", limit = 100, remain = 50))
        }
    }

    @Test
    fun `队列满被拒绝的账号不会永久卡在 inFlight`() {
        var now = 1_000_000L
        val engine = GatewayEngine(InMemoryKeyValueStore(), nowMillis = { now })
        val provider = BlockingPacksProvider("p")
        engine.registry.register(provider)
        for (i in 0 until 20) engine.pool.upsert(ProviderAccount("p", "a%02d".format(i), "号$i", "{}"))
        engine.updateProviderSettings(
            "p",
            ProviderSettings(options = mapOf(AccountRoutingPolicy.OPTION_KEY to AccountRoutingPolicy.USAGE)),
        )

        // 选号触发 scheduleRoutingHints：20 个账号排进容量 16 的队列，其余会被拒绝
        engine.pickAccount("p")
        assertTrue(provider.firstStarted.await(5, TimeUnit.SECONDS), "第一个刷新任务应该开始执行")
        provider.release.countDown()

        // 等队列清空、worker 空闲
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline &&
            (engine.routingHintExecutor.queue.isNotEmpty() || engine.routingHintExecutor.activeCount > 0)
        ) {
            Thread.sleep(20)
        }

        // 过掉 120 秒快照新鲜期 + 60 秒重试窗口
        now += 121_000L
        assertTrue(
            engine.accountRouting.beginAttempt("p", "a19", now),
            "被队列拒绝的账号 inFlight 没有回滚，之后永远不能刷新快照",
        )
        engine.accountRouting.finishAttempt("p", "a19")
    }
}
