package io.synapse.core.provider.raccoon

import com.google.gson.JsonParser
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 从上游参考驱动对齐时带进来的纯函数回归：会话身份（200109 风控）、思考档位、
 * 工具循环引用裁剪、模型写法解析、目录解析、密码登录加密。
 */
class RaccoonPortTest {

    // ------------------------------------------------------------ 会话身份

    @Test
    fun `uuidish has v4 shape`() {
        val id = raccoonUuidish("seed")
        val regex = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        assertTrue(regex.matches(id), "不是 v4 形状：$id")
        assertEquals(id, raccoonUuidish("seed"), "同一种子必须得到同一个 id")
        assertTrue(id != raccoonUuidish("seed2"))
    }

    @Test
    fun `session id is stable across turns of one conversation`() {
        fun body(text: String, extraUser: String? = null): String {
            val users = buildList {
                add("""{"role":"user","content":"第一段对话"}""")
                if (extraUser != null) add("""{"role":"user","content":"$extraUser"}""")
            }.joinToString(",")
            return """{"messages":[$users,{"role":"assistant","content":"回答"}]}"""
        }
        val first = raccoonSessionFor("uid-1", JsonParser.parseString(body("x")).asJsonObject)
        val second = raccoonSessionFor("uid-1", JsonParser.parseString(body("x", "第二条提问")).asJsonObject)
        assertEquals(first, second, "同一段对话的每一轮必须是同一个会话 id")
        assertTrue(raccoonSessionFor("uid-2", JsonParser.parseString(body("x")).asJsonObject) != first)
        assertEquals("", raccoonSessionFor("", null))
        assertEquals("", raccoonSessionFor("uid", JsonParser.parseString("""{"messages":[]}""").asJsonObject))
    }

    @Test
    fun `turn id counts user messages`() {
        val session = "s"
        val body = JsonParser.parseString(
            """{"messages":[{"role":"user","content":"a"},{"role":"assistant","content":"b"},
                {"role":"user","content":"c"}]}""",
        ).asJsonObject
        assertEquals("s-turn-2", raccoonTurnOf(session, body))
        assertEquals("", raccoonTurnOf(session, JsonParser.parseString("""{"messages":[]}""").asJsonObject))
    }

    // ------------------------------------------------------------ 思考档位

    private fun thinking(vararg levels: String, canDisable: Boolean = false) = RaccoonThinking(
        supported = true,
        canDisable = canDisable,
        defaultLevel = "",
        levels = levels.map { RaccoonThinkingLevel(it, "") },
    )

    @Test
    fun `normalize thinking reads display levels`() {
        val raw = JsonParser.parseString(
            """{"supported":true,"can_disable":true,"default_level":"level_3",
                "display_levels":[{"value":"level_1","label":"Minimal"},{"value":"level_5","label":"Max"}]}""",
        )
        val t = raccoonNormalizeThinking(raw)!!
        assertEquals(2, t.levels.size)
        assertTrue(t.canDisable)
        assertEquals("level_3", t.defaultLevel)
        assertNull(raccoonNormalizeThinking(null))
        assertNull(raccoonNormalizeThinking(JsonParser.parseString("""{"supported":false}""")))
    }

    @Test
    fun `effort maps onto published levels, next level up when missing`() {
        // 全五档：一一对应
        val five = thinking("level_1", "level_2", "level_3", "level_4", "level_5")
        assertEquals("level_1", raccoonLevelForEffort("minimal", five))
        assertEquals("level_3", raccoonLevelForEffort("medium", five))
        assertEquals("level_5", raccoonLevelForEffort("max", five))
        // qwen 形状：只发布 1/3/5 —— low(2) 升到 3，high(4) 升到 5
        val sparse = thinking("level_1", "level_3", "level_5")
        assertEquals("level_3", raccoonLevelForEffort("low", sparse))
        assertEquals("level_5", raccoonLevelForEffort("high", sparse))
        // effort 名可以是档位本身、档位号或文案
        assertEquals("level_3", raccoonLevelForEffort("level_3", sparse))
        assertEquals("level_3", raccoonLevelForEffort("3", sparse))
        // off 只在模型声明可关时有效
        assertEquals("off", raccoonLevelForEffort("off", thinking("level_1", canDisable = true)))
        assertNull(raccoonLevelForEffort("off", thinking("level_1")))
        assertNull(raccoonLevelForEffort("medium", null))
    }

    @Test
    fun `apply thinking level writes vendor field and drops effort`() {
        val five = thinking("level_1", "level_2", "level_3", "level_4", "level_5")
        val body = """{"model":"m","messages":[],"reasoning_effort":"medium","temperature":0.7}"""
        val out = raccoonApplyThinkingLevel(body, five)!!
        val obj = JsonParser.parseString(out).asJsonObject
        assertEquals("level_3", obj.get("raccoon_thinking_level").asString)
        assertFalse(obj.has("reasoning_effort"), "effort 绝不能外发")
        assertEquals(0.7, obj.get("temperature").asDouble)
        // 无可改写返回 null
        assertNull(raccoonApplyThinkingLevel("""{"messages":[]}""", five))
        assertNull(raccoonApplyThinkingLevel(body, null))
        // off：删掉档位字段退回模型默认
        val withLevel = """{"messages":[],"raccoon_thinking_level":"level_3","reasoning_effort":"off"}"""
        val off = raccoonApplyThinkingLevel(withLevel, thinking("level_1", canDisable = true))!!
        assertFalse(JsonParser.parseString(off).asJsonObject.has("raccoon_thinking_level"))
    }

    @Test
    fun `thinking of matches catalog ids with provider prefix and -p suffix`() {
        val models = listOf(
            RaccoonCatalogModel(
                "sn-kimi-k3-1-pro-p", "Kimi", 1_000_000, 100_000, true, false, true,
                thinking("level_1", "level_5"), 1.0, null,
            ),
        )
        assertEquals("level_5", raccoonThinkingOf("raccoon/sn-kimi-k3-1-pro", models)?.levels?.last()?.value)
        assertNull(raccoonThinkingOf("sn-not-there", models))
    }

    // ------------------------------------------------------------ 工具 schema

    @Test
    fun `object params fixes argument-less tools`() {
        val body = """{"tools":[{"type":"function","function":{"name":"list","parameters":{}}}]}"""
        val out = raccoonObjectParams(body)!!
        val params = JsonParser.parseString(out).asJsonObject.get("tools").asJsonArray[0]
            .asJsonObject.get("function").asJsonObject.get("parameters").asJsonObject
        assertEquals("object", params.get("type").asString)
        assertTrue(params.has("properties"))
        // 已带 type 的不动；没有工具的返回 null
        assertNull(raccoonObjectParams("""{"tools":[{"function":{"parameters":{"type":"object"}}}]}"""))
        assertNull(raccoonObjectParams("""{"messages":[]}"""))
    }

    @Test
    fun `cyclic refs are detected and cut in tools`() {
        // 部件定义指回自身（Gmail 草稿的递归 MIME parts 那类）
        val schema = """
            {"type":"object","properties":{"parts":{"type":"array","items":{"${'$'}ref":"#/${'$'}defs/part"}}},
             "${'$'}defs":{"part":{"type":"object","properties":{"child":{"${'$'}ref":"#/${'$'}defs/part"}}}}}
        """.trimIndent()
        val body = """{"tools":[{"type":"function","function":{"name":"draft","parameters":$schema}}]}"""
        val cut = raccoonUncycledTools(body)!!
        val text = cut.replace(" ", "")
        assertFalse(text.contains("\$ref"), "展开后不应再有任何 \$ref")
        // 无循环的请求原样返回 null
        assertNull(raccoonUncycledTools("""{"tools":[{"function":{"parameters":{"type":"object"}}}]}"""))
        assertNull(raccoonUncycledTools("not-json"))
    }

    // ------------------------------------------------------------ 模型解析

    @Test
    fun `model for resolves account's own spelling`() {
        val ids = listOf("sn-kimi-k3-1-pro-p", "raccoon-chat-ml-5-5")
        assertEquals("sn-kimi-k3-1-pro-p", raccoonModelFor("sn-kimi-k3-1-pro", ids))
        // 目录里就是裸 id：带前缀的请求原样发出（只做识别，不重写）
        assertEquals("gateway/raccoon-chat-ml-5-5", raccoonModelFor("gateway/raccoon-chat-ml-5-5", ids))
        assertNull(raccoonModelFor("sn-not-there", ids))
        assertNull(raccoonModelFor("", ids))
    }

    // ------------------------------------------------------------ 目录解析

    @Test
    fun `parse catalog reads categories models with thinking and rates`() {
        val payload = """
            {"data":{"categories":[{"models":[
                {"name":"sn-kimi-k3-1-pro-p","display_name":"Kimi Pro",
                 "context_window":1000000,"max_tokens":100000,
                 "billing_multiplier":1.0,"billing_effective_multiplier":0.5,
                 "tags":["vision"],
                 "params":{"raccoon_thinking":{"supported":true,"can_disable":false,
                   "display_levels":[{"value":"level_1","label":"Minimal"},{"value":"level_5","label":"Max"}]}}},
                {"name":"sn-flash","model_name":"sn-flash","description":"Flash","billing_effective_multiplier":0}
            ]}]}}
        """.trimIndent()
        val models = raccoonParseCatalog(payload)
        val kimi = models.first { it.id == "sn-kimi-k3-1-pro-p" }
        assertEquals(1_000_000L, kimi.context)
        assertEquals(100_000L, kimi.output)
        assertTrue(kimi.outputNamed)
        assertTrue(kimi.images)
        assertEquals(1.0, kimi.rateBase)
        assertEquals(0.5, kimi.rateEffective)
        assertFalse(kimi.free)
        assertNotNull(kimi.thinking)
        assertEquals(2, kimi.thinking!!.levels.size)
        val flash = models.first { it.id == "sn-flash" }
        assertTrue(flash.free)
        assertTrue(flash.outputNamed.not(), "没写 max_tokens 的输出上限是猜测值")
        // 默认模型不在目录里时补上
        assertTrue(models.any { it.id == "raccoon-chat-ml-5-5" })
    }

    @Test
    fun `cap output only lowers when above named limit`() {
        val body = """{"max_tokens":262144,"max_completion_tokens":4194304}"""
        val out = raccoonCapOutput(body, 100_000L)!!
        val obj = JsonParser.parseString(out).asJsonObject
        assertEquals(100_000L, obj.get("max_tokens").asLong)
        assertEquals(100_000L, obj.get("max_completion_tokens").asLong)
        // 低于上限不动
        assertNull(raccoonCapOutput("""{"max_tokens":1000}""", 100_000L))
    }

    // ------------------------------------------------------------ flash 别名

    @Test
    fun `flash reasoning alias only stripped for scoped ids and assistant turns`() {
        val body = """
            {"model":"sn-sensenova-6-8-flash","messages":[
                {"role":"assistant","content":"ok","reasoning":"思考","reasoning_content":"思考内容"},
                {"role":"assistant","content":"真实思考","reasoning":"单独的思考文本"}]}
        """.trimIndent()
        val out = raccoonStripFlashReasoningAlias(body)!!
        val messages = JsonParser.parseString(out).asJsonObject.get("messages").asJsonArray
        assertFalse(messages[0].asJsonObject.has("reasoning"))
        assertTrue(messages[0].asJsonObject.has("reasoning_content"))
        assertTrue(messages[1].asJsonObject.has("reasoning"), "单独的 reasoning 是真实思考文本，必须保留")
        // 其它模型的请求不动
        assertNull(raccoonStripFlashReasoningAlias(body.replace("6-8-flash", "glm-5-3")))
    }

    // ------------------------------------------------------------ 密码登录

    @Test
    fun `split phone reads nation codes as wholes`() {
        assertEquals("+86" to "13800138000", raccoonSplitPhone("13800138000"))
        assertEquals("+86" to "13800138000", raccoonSplitPhone("+86138 0013-8000"))
        assertEquals("+852" to "51234567", raccoonSplitPhone("+85251234567"))
        try {
            raccoonSplitPhone("+4412345678")
            throw AssertionError("未列出的国家码必须报错而不是截断")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("+44"))
        }
        try {
            raccoonSplitPhone("138")
            throw AssertionError("过短号码必须报错")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `password credential encryption round-trips`() {
        val value = "13800138000"
        val sealed = raccoonEncryptCredential(value)
        val raw = Base64.getDecoder().decode(sealed)
        assertEquals(16, raw.size - value.toByteArray().size, "前 16 字节是 IV")
        val cipher = Cipher.getInstance("AES/CFB/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(RACCOON_PASSWORD_KEY.toByteArray(), "AES"),
            IvParameterSpec(raw.copyOfRange(0, 16)),
        )
        assertEquals(value, String(cipher.doFinal(raw.copyOfRange(16, raw.size))))
        assertTrue(sealed != raccoonEncryptCredential(value), "随机 IV：两次加密结果必须不同")
    }
}
