package com.lemigeo.iam

import com.fasterxml.jackson.databind.ObjectMapper
import com.lemigeo.iam.service.BootstrapService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestMailConfig::class)
class ServiceRoleTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val mail: RecordingMailService,
    @Autowired val bootstrap: BootstrapService,
    @Autowired val jdbc: JdbcTemplate,
) {
    private val adminEmail = "admin@iam.local"
    private val adminPassword = "admin-password-1234"
    private val pw = "password-1234"

    @BeforeEach
    fun setUp() {
        bootstrap.execute(adminEmail, adminPassword)
    }

    private fun json(builder: MockHttpServletRequestBuilder, token: String?, body: Any? = null): ResultActions {
        var b = builder.contentType(MediaType.APPLICATION_JSON)
        if (token != null) b = b.header("Authorization", "Bearer $token")
        if (body != null) b = b.content(mapper.writeValueAsString(body))
        return mvc.perform(b)
    }

    private fun login(email: String, password: String): String {
        val res = json(post("/api/auth/login"), null, mapOf("email" to email, "password" to password))
            .andExpect(status().isOk).andReturn()
        return mapper.readTree(res.response.contentAsString)["accessToken"].asText()
    }

    private fun registerVerified(email: String) {
        json(post("/api/auth/register"), null, mapOf("email" to email, "password" to pw)).andExpect(status().isCreated)
        json(post("/api/auth/verify-email"), null, mapOf("token" to mail.lastToken(email, RecordingMailService.Kind.VERIFY)))
            .andExpect(status().isNoContent)
    }

    private fun myServices(token: String): List<String> {
        val res = json(get("/api/me/services"), token).andExpect(status().isOk).andReturn()
        return mapper.readTree(res.response.contentAsString).map { it.asText() }
    }

    private fun adminMemberAndRole(): Pair<String, Long> {
        val r = bootstrap.execute(adminEmail, null)
        return r.memberId.toString() to r.roleId
    }

    private fun createOrg(admin: String, name: String): String {
        val res = json(post("/api/admin/organizations"), admin, mapOf("name" to name))
            .andExpect(status().isCreated).andExpect(jsonPath("$.kind").value("CUSTOMER")).andReturn()
        return mapper.readTree(res.response.contentAsString)["id"].asText()
    }

    private fun createMember(admin: String, orgId: String, body: Map<String, Any?>): ResultActions =
        json(post("/api/admin/organizations/$orgId/members"), admin, body)

    /** 고객 조직과 구성원은 API 로, 플랜과 활성 계약은 SQL 로 만든다 (계약 API 는 아직 없음) */
    private fun customerOrgWithContract(admin: String, memberEmail: String, planCode: String): Pair<String, String> {
        val orgId = createOrg(admin, "Acme")
        val res = createMember(admin, orgId, mapOf("email" to memberEmail, "role" to "MEMBER"))
            .andExpect(status().isCreated).andExpect(jsonPath("$.userCreated").value(false)).andReturn()
        val memberId = mapper.readTree(res.response.contentAsString)["id"].asText()
        val now = Timestamp.from(Instant.now())
        val contractId = UUID.randomUUID().toString()
        jdbc.update("INSERT INTO plans (code, name, status, created_at) VALUES (?, ?, 'ACTIVE', ?)", planCode, planCode, now)
        val planId = jdbc.queryForObject("SELECT id FROM plans WHERE code = ?", Long::class.javaObjectType, planCode)!!
        jdbc.update("INSERT INTO contracts (id, org_id, contract_no, status, starts_at, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?)", contractId, orgId, "C-$contractId", now, now, now)
        jdbc.update("INSERT INTO contract_plans (contract_id, plan_id, seat_count, starts_at, status, created_at) VALUES (?, ?, 5, ?, 'ACTIVE', ?)", contractId, planId, now, now)
        return orgId to memberId
    }

    @Test
    fun `초기 설정은 여러 번 실행해도 같고 관리자는 IAM 권한으로 관리 API를 쓸 수 있다`() {
        val again = bootstrap.execute(adminEmail, "other-password-9999")
        assertFalse(again.userCreated)
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM services WHERE code = 'IAM'", Int::class.javaObjectType))
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM member_roles WHERE member_id = ?", Int::class.javaObjectType, again.memberId.toString()))

        // 기존 계정 비밀번호는 바뀌지 않는다
        val token = login(adminEmail, adminPassword)
        assertTrue("IAM" in myServices(token))
        json(get("/api/admin/services"), token).andExpect(status().isOk).andExpect(jsonPath("$[?(@.code == 'IAM')].internalOnly").value(true))
    }

    @Test
    fun `새 관리자 계정은 비밀번호 없이 만들 수 없다`() {
        assertThrows(IllegalArgumentException::class.java) { bootstrap.execute("nopass@iam.local", null) }
    }

    @Test
    fun `IAM 권한이 없으면 관리 API는 403`() {
        registerVerified("plain@example.com")
        val token = login("plain@example.com", pw)
        assertEquals(emptyList<String>(), myServices(token))
        json(get("/api/admin/services"), token).andExpect(status().isForbidden).andExpect(jsonPath("$.error").value("forbidden"))
        json(get("/api/admin/services"), null).andExpect(status().isUnauthorized)
    }

    @Test
    fun `고객 조직 역할은 계약 플랜의 서비스만 위임할 수 있고 할당하면 권한이 생긴다`() {
        val admin = login(adminEmail, adminPassword)
        registerVerified("member@example.com")
        val (orgId, memberId) = customerOrgWithContract(admin, "member@example.com", "TEST_PLAN")

        json(post("/api/admin/services"), admin, mapOf("code" to "DOCS", "name" to "문서")).andExpect(status().isCreated)
        json(post("/api/admin/services"), admin, mapOf("code" to "MAIL", "name" to "메일")).andExpect(status().isCreated)
        json(post("/api/admin/services"), admin, mapOf("code" to "DOCS", "name" to "중복")).andExpect(status().isConflict)

        // 플랜에 DOCS 사용 시간 쿼터: 1시간 1800초, 1일 14400초. IAM 은 플랜에 넣을 수 없다
        json(put("/api/admin/plans/TEST_PLAN/services/DOCS"), admin, mapOf("hourlySeconds" to 1800, "dailySeconds" to 14400))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.hourlySeconds").value(1800))
            .andExpect(jsonPath("$.dailySeconds").value(14400))
        // 1시간 쿼터가 1일 쿼터보다 크면 거부, 음수도 거부
        json(put("/api/admin/plans/TEST_PLAN/services/DOCS"), admin, mapOf("hourlySeconds" to 7200, "dailySeconds" to 3600))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("invalid_quota"))
        json(put("/api/admin/plans/TEST_PLAN/services/DOCS"), admin, mapOf("hourlySeconds" to -1))
            .andExpect(status().isBadRequest)
        json(put("/api/admin/plans/TEST_PLAN/services/IAM"), admin, mapOf("hourlySeconds" to null))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("internal_service"))
        json(get("/api/admin/plans"), admin).andExpect(status().isOk)
            .andExpect(jsonPath("$[?(@.code == 'TEST_PLAN')].services[0].serviceCode").value("DOCS"))
            .andExpect(jsonPath("$[?(@.code == 'TEST_PLAN')].services[0].hourlySeconds").value(1800))
            .andExpect(jsonPath("$[?(@.code == 'TEST_PLAN')].services[0].dailySeconds").value(14400))
        // 1일만 제한하고 1시간은 제한 없음으로 바꿀 수 있다
        json(put("/api/admin/plans/TEST_PLAN/services/DOCS"), admin, mapOf("hourlySeconds" to null, "dailySeconds" to 14400))
            .andExpect(status().isOk).andExpect(jsonPath("$.hourlySeconds").doesNotExist())

        // 계약하지 않은 서비스, 내부 서비스는 고객 조직 역할에 넣을 수 없다
        json(post("/api/admin/organizations/$orgId/roles"), admin, mapOf("code" to "R_MAIL", "name" to "메일", "services" to listOf("MAIL")))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("service_not_contracted"))
        json(post("/api/admin/organizations/$orgId/roles"), admin, mapOf("code" to "R_IAM", "name" to "IAM", "services" to listOf("IAM")))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("internal_service"))

        val res = json(post("/api/admin/organizations/$orgId/roles"), admin, mapOf("code" to "DOCS_USER", "name" to "문서 사용자", "services" to listOf("DOCS")))
            .andExpect(status().isCreated).andReturn()
        val roleId = mapper.readTree(res.response.contentAsString)["id"].asLong()

        // 다른 조직(운영 조직)의 구성원에게는 할당할 수 없다
        val (adminMemberId, _) = adminMemberAndRole()
        json(put("/api/admin/members/$adminMemberId/roles/$roleId"), admin)
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("role_not_in_member_org"))

        val memberToken = login("member@example.com", pw)
        assertEquals(emptyList<String>(), myServices(memberToken))
        json(put("/api/admin/members/$memberId/roles/$roleId"), admin).andExpect(status().isOk)
        assertEquals(listOf("DOCS"), myServices(memberToken))
        // DOCS 권한만으로는 관리 API 를 쓸 수 없다
        json(get("/api/admin/services"), memberToken).andExpect(status().isForbidden)

        // 서비스를 끄면 권한도 사라진다
        json(patch("/api/admin/services/DOCS"), admin, mapOf("status" to "DISABLED")).andExpect(status().isOk)
        assertEquals(emptyList<String>(), myServices(memberToken))
        json(patch("/api/admin/services/DOCS"), admin, mapOf("status" to "ACTIVE")).andExpect(status().isOk)

        json(delete("/api/admin/members/$memberId/roles/$roleId"), admin).andExpect(status().isNoContent)
        assertEquals(emptyList<String>(), myServices(memberToken))
        json(delete("/api/admin/roles/$roleId"), admin).andExpect(status().isNoContent)
    }

    @Test
    fun `마지막 IAM 관리자의 권한은 없앨 수 없고 IAM 서비스는 끌 수 없다`() {
        val admin = login(adminEmail, adminPassword)
        val (memberId, roleId) = adminMemberAndRole()

        json(delete("/api/admin/members/$memberId/roles/$roleId"), admin)
            .andExpect(status().isConflict).andExpect(jsonPath("$.error").value("last_iam_admin"))
        json(delete("/api/admin/roles/$roleId"), admin)
            .andExpect(status().isConflict).andExpect(jsonPath("$.error").value("last_iam_admin"))
        json(patch("/api/admin/roles/$roleId"), admin, mapOf("services" to emptyList<String>()))
            .andExpect(status().isConflict).andExpect(jsonPath("$.error").value("last_iam_admin"))
        json(patch("/api/admin/services/IAM"), admin, mapOf("status" to "DISABLED"))
            .andExpect(status().isConflict).andExpect(jsonPath("$.error").value("protected_service"))

        // 거부된 변경은 롤백되어 권한이 그대로 남는다
        assertTrue("IAM" in myServices(admin))
    }

    @Test
    fun `조직 구성원 생성 - 새 계정은 인증 메일, 기존 계정은 연결, 중복은 409`() {
        val admin = login(adminEmail, adminPassword)
        val orgId = createOrg(admin, "Beta")

        // 계정이 없으면 password 로 새로 만들고 인증 메일을 보낸다
        createMember(admin, orgId, mapOf("email" to "new.member@example.com"))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("password_required"))
        createMember(admin, orgId, mapOf("email" to "New.Member@example.com", "role" to "admin", "password" to pw))
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.email").value("new.member@example.com"))
            .andExpect(jsonPath("$.role").value("ADMIN"))
            .andExpect(jsonPath("$.userCreated").value(true))
        assertEquals(1, mail.count("new.member@example.com", RecordingMailService.Kind.VERIFY))
        // 인증 전에는 로그인할 수 없다
        json(post("/api/auth/login"), null, mapOf("email" to "new.member@example.com", "password" to pw))
            .andExpect(status().isForbidden)

        // 이미 활성 구성원이면 409
        createMember(admin, orgId, mapOf("email" to "new.member@example.com"))
            .andExpect(status().isConflict).andExpect(jsonPath("$.error").value("member_already_exists"))

        // 기존 계정은 password 없이 연결한다
        registerVerified("existing@example.com")
        createMember(admin, orgId, mapOf("email" to "existing@example.com", "password" to pw))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("password_not_allowed"))
        createMember(admin, orgId, mapOf("email" to "existing@example.com", "role" to "OWNER"))
            .andExpect(status().isCreated).andExpect(jsonPath("$.userCreated").value(false))

        // 잘못된 역할, 없는 조직
        createMember(admin, orgId, mapOf("email" to "x@example.com", "role" to "BOSS", "password" to pw))
            .andExpect(status().isBadRequest)
        createMember(admin, UUID.randomUUID().toString(), mapOf("email" to "x@example.com", "password" to pw))
            .andExpect(status().isNotFound).andExpect(jsonPath("$.error").value("organization_not_found"))

        json(get("/api/admin/organizations/$orgId/members"), admin).andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(2))

        // IAM 권한이 없으면 구성원을 만들 수 없다
        val plain = login("existing@example.com", pw)
        createMember(plain, orgId, mapOf("email" to "y@example.com", "password" to pw)).andExpect(status().isForbidden)
    }
}
