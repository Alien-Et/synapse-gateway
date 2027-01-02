package io.synapse.core.provider.codebuddy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 裸 401 判定回归：上游边缘层（openresty）对凭证有效的请求也会回 HTML 401 页。
 * 判错的代价是被误判账号去花一次性 refresh_token，被拒后 12153 永久登出。
 */
class CodeBuddyBareUnauthorizedTest {

    @Test
    fun `html 401 page is bare`() {
        val html = "<html><head><title>401 Authorization Required</title></head>" +
            "<body><center><h1>401 Authorization Required</h1></center><hr><center>openresty</center>"
        assertTrue(isBareUnauthorized(401, html))
        assertTrue(isBareUnauthorized(401, html, "Bearer realm=\"copilot\""), "没有 invalid_token 的 WWW-Authenticate 仍是裸 401")
        assertTrue(isBareUnauthorized(401, ""))
    }

    @Test
    fun `invalid_token in www-authenticate is a real refusal`() {
        assertFalse(
            isBareUnauthorized(401, "", "Bearer realm=\"copilot\", error=\"invalid_token\", error_description=\"token expired\""),
        )
    }

    @Test
    fun `json body with workbuddy code is a real refusal`() {
        assertFalse(isBareUnauthorized(401, """{"code":12153,"msg":"refresh token failed"}"""))
        assertFalse(isBareUnauthorized(401, """{"code":10001,"msg":"请先登录"}"""))
    }

    @Test
    fun `other statuses never count`() {
        assertFalse(isBareUnauthorized(403, "<html>403</html>"))
        assertFalse(isBareUnauthorized(500, ""))
        assertFalse(isBareUnauthorized(200, ""))
    }

    @Test
    fun `bare 401 message is user friendly`() {
        assertTrue(CodeBuddyProvider.BARE_401_MESSAGE.contains("无需重新登录"))
    }
}
