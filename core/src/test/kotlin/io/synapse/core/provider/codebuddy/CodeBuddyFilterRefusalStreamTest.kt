package io.synapse.core.provider.codebuddy

import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodeBuddyFilterRefusalStreamTest {

    private fun sse(vararg events: String): InputStream =
        events.joinToString("") { "data: $it\n\n" }.toByteArray(Charsets.UTF_8).inputStream()

    private fun readAll(stream: InputStream): String =
        CodeBuddyFilterRefusalStream(stream).bufferedReader(Charsets.UTF_8).readText()

    private fun chunk(delta: String, finish: String = "null", extra: String = ""): String =
        """{"choices":[{"index":0,"delta":$delta,"finish_reason":$finish}]$extra}"""

    @Test
    fun `正常回复原样通过`() {
        val out = readAll(
            sse(
                chunk("""{"role":"assistant"}"""),
                chunk("""{"content":"你好"}"""),
                chunk("""{}""", "\"stop\""),
                "[DONE]",
            ),
        )
        assertTrue(out.contains("\"content\":\"你好\""), "正常正文不应被改写: $out")
        assertTrue(out.contains("\"finish_reason\":\"stop\""), "finish 应保留: $out")
        assertTrue(out.contains("[DONE]"))
    }

    @Test
    fun `过滤拒绝文案在 content_filter 时被摘掉，finish 与 usage 保留`() {
        val out = readAll(
            sse(
                chunk("""{"role":"assistant","content":""}"""),
                chunk("""{"content":"\nSorry, I can't "}"""),
                chunk("""{"content":"respond to this question.\n"}"""),
                chunk("""{}""", "\"content_filter\"", ""","usage":{"total_tokens":1}"""),
                "[DONE]",
            ),
        )
        assertFalse(out.contains("Sorry"), "拒绝文案不应出现在输出里: $out")
        assertTrue(out.contains("\"finish_reason\":\"content_filter\""), "finish 必须保留: $out")
        assertTrue(out.contains("\"usage\":{\"total_tokens\":1}"), "usage 必须保留: $out")
        assertTrue(out.contains("[DONE]"))
    }

    @Test
    fun `拒绝文案配普通 finish 时原样放行`() {
        val out = readAll(
            sse(
                chunk("""{"content":"Sorry, I can't "}"""),
                chunk("""{"content":"respond to this question."}""", "\"stop\""),
            ),
        )
        assertTrue(out.contains("Sorry, I can't"), "普通 finish 时那句话就是回答，应原样放行: $out")
        assertTrue(out.contains("respond to this question."), "应完整放行: $out")
    }

    @Test
    fun `正文偏离前缀时把压住的按原序放出`() {
        val out = readAll(
            sse(
                chunk("""{"content":"Sorry, I can't "}"""),
                chunk("""{"content":"actually here is the answer"}"""),
            ),
        )
        val first = out.indexOf("Sorry, I can't")
        val second = out.indexOf("actually here is the answer")
        assertTrue(first >= 0 && second > first, "压住的事件应先于偏离事件输出: $out")
    }

    @Test
    fun `出现工具调用时放开压住的事件`() {
        val out = readAll(
            sse(
                chunk("""{"content":"Sorry, I can't "}"""),
                chunk("""{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"f","arguments":"{}"}}]}"""),
            ),
        )
        assertTrue(out.contains("Sorry, I can't"), "出现工具调用时应放出压住的正文: $out")
        assertTrue(out.contains("\"tool_calls\":[{\"index\":0"), "工具调用应保留: $out")
    }

    @Test
    fun `空 tool_calls 数组被移除，真实工具调用保留`() {
        val out = readAll(
            sse(
                chunk("""{"role":"assistant","tool_calls":[]}"""),
                chunk("""{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"f","arguments":"{}"}}]}"""),
            ),
        )
        assertFalse(out.contains("\"tool_calls\":[]"), "空数组应被移除: $out")
        assertTrue(out.contains("\"tool_calls\":[{\"index\":0"), "真实工具调用应保留: $out")
    }

    @Test
    fun `流没有 finish 结束时压住的原样吐出`() {
        val out = readAll(sse(chunk("""{"content":"Sorry, I can't "}""")))
        assertTrue(out.contains("Sorry, I can't"), "没有 finish 的截断不应被当成拒绝: $out")
    }

    @Test
    fun `空正文事件立即放行不拖慢首字`() {
        val source = BlockingInputStream()
        val stream = CodeBuddyFilterRefusalStream(source)
        val executor = Executors.newSingleThreadExecutor()
        try {
            source.feed("data: ${chunk("""{"role":"assistant"}""")}\n\n")
            val future = executor.submit<Int> {
                val buf = ByteArray(256)
                stream.read(buf)
            }
            val n = future.get(2, TimeUnit.SECONDS)
            assertTrue(n > 0, "首个空正文事件应立即输出")
            source.feed("data: ${chunk("""{"content":"hi"}""")}\n\n")
            source.end()
            val rest = executor.submit<String> { stream.bufferedReader(Charsets.UTF_8).readText() }
            assertTrue(rest.get(2, TimeUnit.SECONDS).contains("hi"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `filterSaid 忽略两侧空白与弯引号`() {
        assertTrue(CodeBuddyFilterRefusalStream.filterSaid("  Sorry, I can\u2019t respond to this question.  "))
        assertTrue(CodeBuddyFilterRefusalStream.filterSaid("Sorry, I can't"))
        assertFalse(CodeBuddyFilterRefusalStream.filterSaid("Hello"))
        assertFalse(CodeBuddyFilterRefusalStream.filterSaid("Sorry, I can't respond to this question. Extra"))
    }

    @Test
    fun `压住缓冲超过上限时放开并停止抑制`() {
        val events = ArrayList<String>()
        events += chunk("""{"content":"Sorry, I can't "}""")
        repeat(CodeBuddyFilterRefusalStream.MAX_HELD_EVENTS + 2) {
            events += chunk("""{"content":""}""")
        }
        val out = readAll(sse(*events.toTypedArray()))
        assertTrue(out.contains("Sorry, I can't"), "超限应放开压住的正文: $out")
    }

    /** 队列式输入流：feed 一段字节，end 表示 EOF；空队列时 read 阻塞（用于验证事件不被延迟）。 */
    private class BlockingInputStream : InputStream() {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private var current: ByteArray = ByteArray(0)
        private var offset = 0

        fun feed(text: String) {
            queue.put(text.toByteArray(Charsets.UTF_8))
        }

        fun end() {
            queue.put(ByteArray(0))
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (offset >= current.size) {
                val next = queue.take()
                if (next.isEmpty()) return -1
                current = next
                offset = 0
            }
            val n = minOf(len, current.size - offset)
            System.arraycopy(current, offset, b, off, n)
            offset += n
            return n
        }
    }
}
