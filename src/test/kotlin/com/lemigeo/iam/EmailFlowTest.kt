package com.lemigeo.iam

import com.lemigeo.iam.RecordingMailService.Kind
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestMailConfig::class)
class EmailFlowTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val mail: RecordingMailService,
) {

    private val pw = "password-1234"

    private fun postJson(path: String, body: Map<String, Any>): ResultActions =
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)))

    private fun register(email: String) =
        postJson("/api/auth/register", mapOf("email" to email, "password" to pw)).andExpect(status().isCreated)

    private fun login(email: String, password: String = pw) =
        postJson("/api/auth/login", mapOf("email" to email, "password" to password))

    private fun verify(token: String) = postJson("/api/auth/verify-email", mapOf("token" to token))

    private fun forgot(email: String) = postJson("/api/auth/forgot-password", mapOf("email" to email))

    private fun reset(token: String, newPassword: String) =
        postJson("/api/auth/reset-password", mapOf("token" to token, "newPassword" to newPassword))

    private fun registerVerified(email: String) {
        register(email)
        verify(mail.lastToken(email, Kind.VERIFY)).andExpect(status().isNoContent)
    }

    // ---------- 이메일 인증 ----------

    @Test
    fun `가입하면 인증 메일이 발송되고 인증 전에는 로그인할 수 없다`() {
        register("v1@example.com")
        assertEquals(1, mail.count("v1@example.com", Kind.VERIFY))

        login("v1@example.com").andExpect(status().isForbidden).andExpect(jsonPath("$.error").value("email_not_verified"))

        verify(mail.lastToken("v1@example.com", Kind.VERIFY)).andExpect(status().isNoContent)
        login("v1@example.com").andExpect(status().isOk)
    }

    @Test
    fun `인증 전에도 비밀번호가 틀리면 미인증 여부를 알려주지 않고 401`() {
        register("v2@example.com")
        login("v2@example.com", "wrong-password-1").andExpect(status().isUnauthorized)
    }

    @Test
    fun `잘못된 토큰과 이미 사용한 토큰은 400`() {
        verify("not-a-real-token").andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("invalid_token"))

        register("v3@example.com")
        val token = mail.lastToken("v3@example.com", Kind.VERIFY)
        verify(token).andExpect(status().isNoContent)
        verify(token).andExpect(status().isBadRequest)
    }

    @Test
    fun `비밀번호 재설정 토큰으로는 이메일 인증을 할 수 없다`() {
        registerVerified("v4@example.com")
        forgot("v4@example.com").andExpect(status().isNoContent)
        verify(mail.lastToken("v4@example.com", Kind.RESET)).andExpect(status().isBadRequest)
    }

    @Test
    fun `인증 메일을 재발송하면 이전 링크는 무효가 된다`() {
        register("v5@example.com")
        val old = mail.lastToken("v5@example.com", Kind.VERIFY)

        postJson("/api/auth/resend-verification", mapOf("email" to "v5@example.com")).andExpect(status().isNoContent)
        assertEquals(2, mail.count("v5@example.com", Kind.VERIFY))
        val new = mail.lastToken("v5@example.com", Kind.VERIFY)
        assertNotEquals(old, new)

        verify(old).andExpect(status().isBadRequest)
        verify(new).andExpect(status().isNoContent)
    }

    @Test
    fun `재발송은 없는 계정과 이미 인증된 계정에도 204이고 메일은 보내지 않는다`() {
        postJson("/api/auth/resend-verification", mapOf("email" to "ghost1@example.com")).andExpect(status().isNoContent)
        assertEquals(0, mail.count("ghost1@example.com", Kind.VERIFY))

        registerVerified("v6@example.com")
        postJson("/api/auth/resend-verification", mapOf("email" to "v6@example.com")).andExpect(status().isNoContent)
        assertEquals(1, mail.count("v6@example.com", Kind.VERIFY))
    }

    // ---------- 비밀번호 재설정 ----------

    @Test
    fun `없는 계정에 재설정을 요청해도 204이고 메일은 보내지 않는다`() {
        forgot("ghost2@example.com").andExpect(status().isNoContent)
        assertEquals(0, mail.count("ghost2@example.com", Kind.RESET))
    }

    @Test
    fun `재설정 후 새 비밀번호로만 로그인되고 토큰은 1회용이다`() {
        registerVerified("r1@example.com")
        forgot("r1@example.com").andExpect(status().isNoContent)
        val token = mail.lastToken("r1@example.com", Kind.RESET)

        reset(token, "new-password-5678").andExpect(status().isNoContent)
        login("r1@example.com", pw).andExpect(status().isUnauthorized)
        login("r1@example.com", "new-password-5678").andExpect(status().isOk)

        reset(token, "another-password-9").andExpect(status().isBadRequest)
    }

    @Test
    fun `새 비밀번호가 규칙에 맞지 않으면 400이고 토큰은 계속 사용할 수 있다`() {
        registerVerified("r2@example.com")
        forgot("r2@example.com").andExpect(status().isNoContent)
        val token = mail.lastToken("r2@example.com", Kind.RESET)

        reset(token, "short").andExpect(status().isBadRequest)
        reset(token, "valid-password-1").andExpect(status().isNoContent)
    }

    @Test
    fun `재설정하면 기존 refresh token이 모두 폐기된다`() {
        registerVerified("r3@example.com")
        val res = login("r3@example.com").andExpect(status().isOk).andReturn()
        val refreshToken = mapper.readTree(res.response.contentAsString)["refreshToken"].asText()

        forgot("r3@example.com").andExpect(status().isNoContent)
        reset(mail.lastToken("r3@example.com", Kind.RESET), "new-password-5678").andExpect(status().isNoContent)

        postJson("/api/auth/refresh", mapOf("refreshToken" to refreshToken)).andExpect(status().isUnauthorized)
    }

    @Test
    fun `재설정하면 잠긴 계정이 풀린다`() {
        registerVerified("r4@example.com")
        repeat(5) { login("r4@example.com", "wrong-password-1").andExpect(status().isUnauthorized) }
        login("r4@example.com").andExpect(status().isLocked)

        forgot("r4@example.com").andExpect(status().isNoContent)
        reset(mail.lastToken("r4@example.com", Kind.RESET), "new-password-5678").andExpect(status().isNoContent)
        login("r4@example.com", "new-password-5678").andExpect(status().isOk)
    }

    @Test
    fun `인증 메일을 못 받은 사용자도 재설정 링크로 인증이 완료된다`() {
        register("r5@example.com")
        forgot("r5@example.com").andExpect(status().isNoContent)
        reset(mail.lastToken("r5@example.com", Kind.RESET), "new-password-5678").andExpect(status().isNoContent)
        login("r5@example.com", "new-password-5678").andExpect(status().isOk)
    }

    @Test
    fun `인증 토큰으로는 비밀번호를 재설정할 수 없다`() {
        register("r6@example.com")
        reset(mail.lastToken("r6@example.com", Kind.VERIFY), "new-password-5678").andExpect(status().isBadRequest)
    }
}
