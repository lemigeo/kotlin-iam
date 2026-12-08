package com.lemigeo.iam

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestMailConfig::class)
class AuthFlowTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val mail: RecordingMailService,
) {

    private val pw = "password-1234"

    private fun postJson(path: String, body: Map<String, Any>): ResultActions =
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)))

    private fun register(email: String, password: String = pw) =
        postJson("/api/auth/register", mapOf("email" to email, "password" to password))

    /** 가입하고 발송된 인증 메일의 토큰으로 이메일 인증까지 마친다. */
    private fun registerVerified(email: String, password: String = pw) {
        register(email, password).andExpect(status().isCreated)
        postJson("/api/auth/verify-email", mapOf("token" to mail.lastToken(email, RecordingMailService.Kind.VERIFY)))
            .andExpect(status().isNoContent)
    }

    private fun loginBody(email: String, password: String = pw): JsonNode {
        val res = postJson("/api/auth/login", mapOf("email" to email, "password" to password))
            .andExpect(status().isOk).andReturn()
        return mapper.readTree(res.response.contentAsString)
    }

    private fun refresh(token: String) = postJson("/api/auth/refresh", mapOf("refreshToken" to token))

    @Test
    fun `토큰 없이 보호된 API에 접근하면 401`() {
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized)
        mvc.perform(get("/api/me").header("Authorization", "Bearer garbage")).andExpect(status().isUnauthorized)
    }

    @Test
    fun `가입 후 로그인하면 me 조회 가능, 이메일은 대소문자 구분 없이 중복 판정`() {
        registerVerified("a@example.com")
        register("A@example.com").andExpect(status().isConflict)

        val t = loginBody("a@example.com")
        mvc.perform(get("/api/me").header("Authorization", "Bearer ${t["accessToken"].asText()}"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.email").value("a@example.com"))
            .andExpect(jsonPath("$.emailVerified").value(true))
    }

    @Test
    fun `짧은 비밀번호와 잘못된 이메일은 400`() {
        register("weak@example.com", "short").andExpect(status().isBadRequest)
        register("not-an-email").andExpect(status().isBadRequest)
    }

    @Test
    fun `잘못된 비밀번호와 없는 계정은 같은 401 응답`() {
        registerVerified("wrong@example.com")
        postJson("/api/auth/login", mapOf("email" to "wrong@example.com", "password" to "bad-password-1"))
            .andExpect(status().isUnauthorized).andExpect(jsonPath("$.error").value("invalid_credentials"))
        postJson("/api/auth/login", mapOf("email" to "nobody@example.com", "password" to "bad-password-1"))
            .andExpect(status().isUnauthorized).andExpect(jsonPath("$.error").value("invalid_credentials"))
    }

    @Test
    fun `refresh는 회전되고 이전 토큰을 재사용하면 계열 전체가 폐기된다`() {
        registerVerified("rot@example.com")
        val first = loginBody("rot@example.com")["refreshToken"].asText()

        val res = refresh(first).andExpect(status().isOk).andReturn()
        val second = mapper.readTree(res.response.contentAsString)["refreshToken"].asText()
        assertNotEquals(first, second)

        // 이미 사용한 토큰을 다시 쓰면 거부되고, 새로 발급된 토큰도 무효가 된다
        refresh(first).andExpect(status().isUnauthorized)
        refresh(second).andExpect(status().isUnauthorized)
    }

    @Test
    fun `로그아웃하면 refresh token이 무효화된다`() {
        registerVerified("out@example.com")
        val rt = loginBody("out@example.com")["refreshToken"].asText()
        postJson("/api/auth/logout", mapOf("refreshToken" to rt)).andExpect(status().isNoContent)
        refresh(rt).andExpect(status().isUnauthorized)
    }

    @Test
    fun `logout-all은 모든 기기의 refresh token을 무효화한다`() {
        registerVerified("all@example.com")
        val device1 = loginBody("all@example.com")
        val device2 = loginBody("all@example.com")

        mvc.perform(post("/api/auth/logout-all").header("Authorization", "Bearer ${device1["accessToken"].asText()}"))
            .andExpect(status().isNoContent)
        refresh(device1["refreshToken"].asText()).andExpect(status().isUnauthorized)
        refresh(device2["refreshToken"].asText()).andExpect(status().isUnauthorized)
    }

    @Test
    fun `비밀번호 5회 실패 시 계정이 잠기고 올바른 비밀번호도 거부된다`() {
        registerVerified("lock@example.com")
        repeat(5) {
            postJson("/api/auth/login", mapOf("email" to "lock@example.com", "password" to "wrong-password"))
                .andExpect(status().isUnauthorized)
        }
        postJson("/api/auth/login", mapOf("email" to "lock@example.com", "password" to pw))
            .andExpect(status().isLocked)
    }
}
