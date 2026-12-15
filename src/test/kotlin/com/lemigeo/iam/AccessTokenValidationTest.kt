package com.lemigeo.iam

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/** 이미 발급된 access token 이 사용자 상태 변화에 따라 거부되는지 확인한다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestMailConfig::class)
class AccessTokenValidationTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val mail: RecordingMailService,
    @Autowired val jdbc: JdbcTemplate,
) {
    private val pw = "password-1234"

    private fun json(builder: MockHttpServletRequestBuilder, token: String?, body: Any? = null): ResultActions {
        var b = builder.contentType(MediaType.APPLICATION_JSON)
        if (token != null) b = b.header("Authorization", "Bearer $token")
        if (body != null) b = b.content(mapper.writeValueAsString(body))
        return mvc.perform(b)
    }

    private fun body(r: ResultActions): JsonNode = mapper.readTree(r.andReturn().response.contentAsString)

    private fun registerVerified(email: String) {
        json(post("/api/auth/register"), null, mapOf("email" to email, "password" to pw)).andExpect(status().isCreated)
        json(post("/api/auth/verify-email"), null, mapOf("token" to mail.lastToken(email, RecordingMailService.Kind.VERIFY)))
            .andExpect(status().isNoContent)
    }

    private fun login(email: String, password: String = pw): String =
        body(json(post("/api/auth/login"), null, mapOf("email" to email, "password" to password)).andExpect(status().isOk))["accessToken"].asText()

    private fun me(token: String) = json(get("/api/me"), token)

    @Test
    fun `전체 로그아웃 이전에 발급된 access token 은 거부하고 이후 로그인한 토큰은 허용한다`() {
        val email = "validate.logoutall@example.com"
        registerVerified(email)
        val old = login(email)
        me(old).andExpect(status().isOk)

        json(post("/api/auth/logout-all"), old).andExpect(status().isNoContent)
        // 폐기 직후 새로 로그인한 토큰은 허용한다 (iat 가 폐기 시각과 같은 초여도 허용)
        me(login(email)).andExpect(status().isOk)
        // 폐기 시각이 지금이라 iat(초 단위)가 같은 초면 허용되므로, 확실히 이전에 발급된 것으로 만든다
        jdbc.update("UPDATE users SET tokens_valid_after = DATEADD('SECOND', 5, tokens_valid_after) WHERE email = ?", email)
        me(old).andExpect(status().isUnauthorized)
    }

    @Test
    fun `비활성화되거나 이메일 인증이 풀린 사용자의 토큰은 거부한다`() {
        val email = "validate.state@example.com"
        registerVerified(email)
        val token = login(email)
        me(token).andExpect(status().isOk)

        jdbc.update("UPDATE users SET email_verified = FALSE WHERE email = ?", email)
        me(token).andExpect(status().isUnauthorized)
        jdbc.update("UPDATE users SET email_verified = TRUE, enabled = FALSE WHERE email = ?", email)
        me(token).andExpect(status().isUnauthorized)
        jdbc.update("UPDATE users SET enabled = TRUE WHERE email = ?", email)
        me(token).andExpect(status().isOk)
    }

    @Test
    fun `계정이 잠겨도 이미 발급된 토큰은 유지된다`() {
        val email = "validate.locked@example.com"
        registerVerified(email)
        val token = login(email)
        jdbc.update("UPDATE users SET locked_until = DATEADD('HOUR', 1, CURRENT_TIMESTAMP) WHERE email = ?", email)
        me(token).andExpect(status().isOk)
    }
}
