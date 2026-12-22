package io.synapse.core.provider.qoder

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Qoder 对外模型名（展示名）与上游 key 的映射。
 *
 * 对外 id 默认用官方 `display_name`；重名或撞上别的原始 key 时加 ` (key)`；
 * 仍冲突就退回原始 key；展示名带 `/` 会拆坏「标签/模型名」路由，直接退回 key；
 * 原始 key 永远兼容。
 */
class QoderModelIdentityTest {

    private fun credential(
        models: Map<String, String>,
        names: Map<String, String> = emptyMap(),
    ) = QoderCredential(models = models, modelNames = names)

    @Test
    fun `对外 id 用展示名 同名时加 key 消歧`() {
        val identity = QoderModelIdentity.from(
            credential(
                models = mapOf(
                    "gmodel" to """{"display_name":"GLM-5.3"}""",
                    "kmodel" to """{"display_name":"GLM-5.3"}""",
                    "cmodel" to """{"display_name":"Claude 4"}""",
                ),
                names = mapOf("gmodel" to "GLM-5.3", "kmodel" to "GLM-5.3", "cmodel" to "Claude 4"),
            ),
        )
        assertEquals("GLM-5.3 (gmodel)", identity.publicId("gmodel"))
        assertEquals("GLM-5.3 (kmodel)", identity.publicId("kmodel"))
        assertEquals("Claude 4", identity.publicId("cmodel"))
        assertEquals("GLM-5.3", identity.displayName("gmodel"))

        // 原始 key 旧用法继续兼容
        assertEquals("gmodel", identity.upstreamKey("gmodel"))
        // 对外 id 精确还原
        assertEquals("gmodel", identity.upstreamKey("GLM-5.3 (gmodel)"))
        assertEquals("kmodel", identity.upstreamKey("GLM-5.3 (kmodel)"))
        assertEquals("cmodel", identity.upstreamKey("Claude 4"))
        // 大小写不敏感
        assertEquals("cmodel", identity.upstreamKey("claude 4"))
        // 同名裸展示名有歧义 → 不猜
        assertNull(identity.upstreamKey("GLM-5.3"))
        assertNull(identity.upstreamKey("nope"))
    }

    @Test
    fun `展示名撞上别的模型 key 时加 key 消歧 原始 key 优先`() {
        val identity = QoderModelIdentity.from(
            credential(
                models = mapOf(
                    "foo" to """{"display_name":"bar"}""",
                    "bar" to """{"display_name":"Bar Model"}""",
                ),
                names = mapOf("foo" to "bar", "bar" to "Bar Model"),
            ),
        )
        assertEquals("bar (foo)", identity.publicId("foo"))
        assertEquals("Bar Model", identity.publicId("bar"))
        assertEquals("bar", identity.upstreamKey("bar"))
        assertEquals("foo", identity.upstreamKey("bar (foo)"))
    }

    @Test
    fun `展示名带斜杠退回 key`() {
        val identity = QoderModelIdentity.from(
            credential(
                models = mapOf("x" to """{"display_name":"Org/Model"}"""),
                names = mapOf("x" to "Org/Model"),
            ),
        )
        assertEquals("x", identity.publicId("x"))
        assertEquals("x", identity.upstreamKey("x"))
        assertNull(identity.upstreamKey("Org/Model"))
    }

    @Test
    fun `没有展示名时公开 id 就是 key`() {
        val identity = QoderModelIdentity.from(
            credential(models = mapOf("auto-model" to "{}")),
        )
        assertEquals("auto-model", identity.publicId("auto-model"))
        assertEquals("auto-model", identity.displayName("auto-model"))
        assertEquals("auto-model", identity.upstreamKey("auto-model"))
    }

    @Test
    fun `modelNames 缺失时从目录条目取展示名`() {
        val identity = QoderModelIdentity.from(
            credential(models = mapOf("g" to """{"display_name":"GLM-5.3"}""")),
        )
        assertEquals("GLM-5.3", identity.publicId("g"))
        assertEquals("g", identity.upstreamKey("GLM-5.3"))
    }

    @Test
    fun `消歧 id 撞上别的模型展示名时退回原始 key`() {
        val identity = QoderModelIdentity.from(
            credential(
                models = mapOf(
                    "a" to """{"display_name":"x"}""",
                    "b" to """{"display_name":"x"}""",
                    "c" to """{"display_name":"x (a)"}""",
                ),
                names = mapOf("a" to "x", "b" to "x", "c" to "x (a)"),
            ),
        )
        // a 想用 `x (a)` 消歧，但 c 的展示名就是 `x (a)` → a 退回原始 key，c 保持 `x (a)`
        assertEquals("a", identity.publicId("a"))
        assertEquals("x (a)", identity.publicId("c"))
        assertEquals("x (b)", identity.publicId("b"))
        assertEquals("a", identity.upstreamKey("a"))
        assertEquals("c", identity.upstreamKey("x (a)"))
        assertEquals("b", identity.upstreamKey("x (b)"))
    }
}
