package com.lemigeo.iam

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lemigeo.iam.service.BootstrapService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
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
import java.util.UUID

/** 조직 관리자 API: 초대, 역할 부여, 플랜 구매, 좌석. 운영자 API: 플랜 관리 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestMailConfig::class)
class OrgAdminTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val mail: RecordingMailService,
    @Autowired val bootstrap: BootstrapService,
) {
    private val adminEmail = "admin@iam.local"
    private val adminPassword = "admin-password-1234"
    private val pw = "password-1234"
    private lateinit var admin: String

    @BeforeEach
    fun setUp() {
        bootstrap.execute(adminEmail, adminPassword)
        admin = login(adminEmail, adminPassword)
    }

    private fun json(builder: MockHttpServletRequestBuilder, token: String?, body: Any? = null): ResultActions {
        var b = builder.contentType(MediaType.APPLICATION_JSON)
        if (token != null) b = b.header("Authorization", "Bearer $token")
        if (body != null) b = b.content(mapper.writeValueAsString(body))
        return mvc.perform(b)
    }

    private fun body(r: ResultActions): JsonNode = mapper.readTree(r.andReturn().response.contentAsString)

    private fun login(email: String, password: String): String =
        body(json(post("/api/auth/login"), null, mapOf("email" to email, "password" to password)).andExpect(status().isOk))["accessToken"].asText()

    private fun unique(prefix: String) = prefix + UUID.randomUUID().toString().replace("-", "").take(10).uppercase()

    private fun email(name: String) = "$name-${UUID.randomUUID().toString().take(8)}@example.com"

    private fun createOrg(name: String): String =
        body(json(post("/api/admin/organizations"), admin, mapOf("name" to name)).andExpect(status().isCreated))["id"].asText()

    /** 운영자가 OWNER 를 초대하고, 초대받은 사람이 링크로 가입해 로그인한 토큰을 돌려준다 */
    private fun ownerOf(orgId: String, ownerEmail: String): String {
        json(post("/api/admin/organizations/$orgId/members"), admin, mapOf("email" to ownerEmail, "role" to "OWNER", "password" to pw))
            .andExpect(status().isCreated)
        json(post("/api/auth/verify-email"), null, mapOf("token" to mail.lastToken(ownerEmail, RecordingMailService.Kind.VERIFY)))
            .andExpect(status().isNoContent)
        return login(ownerEmail, pw)
    }

    private fun addMember(orgId: String, memberEmail: String): String =
        body(
            json(post("/api/admin/organizations/$orgId/members"), admin, mapOf("email" to memberEmail, "role" to "MEMBER", "password" to pw))
                .andExpect(status().isCreated),
        )["id"].asText()

    /** 서비스와 플랜(그 서비스 포함)을 만든다 */
    private fun serviceAndPlan(): Pair<String, String> {
        val service = unique("S")
        val plan = unique("P")
        json(post("/api/admin/services"), admin, mapOf("code" to service, "name" to "서비스")).andExpect(status().isCreated)
        json(post("/api/admin/plans"), admin, mapOf("code" to plan, "name" to "플랜")).andExpect(status().isCreated)
        json(put("/api/admin/plans/$plan/services/$service"), admin, mapOf("hourlySeconds" to 1800, "dailySeconds" to 14400))
            .andExpect(status().isOk)
        return service to plan
    }

    @Test
    fun `운영자가 초대한 OWNER 가 링크로 가입하고 구성원을 초대한다`() {
        val orgId = createOrg("Acme")
        val ownerEmail = email("owner")

        val invitation = body(
            json(post("/api/orgs/$orgId/invitations"), admin, mapOf("email" to ownerEmail, "role" to "owner"))
                .andExpect(status().isCreated).andExpect(jsonPath("$.status").value("PENDING")).andExpect(jsonPath("$.role").value("OWNER")),
        )
        val token = mail.lastToken(ownerEmail, RecordingMailService.Kind.INVITE)

        // 링크를 열면 조직과 계정 존재 여부를 알려준다
        json(get("/api/invitations/preview?token=$token"), null)
            .andExpect(status().isOk).andExpect(jsonPath("$.organization").value("Acme")).andExpect(jsonPath("$.accountExists").value(false))
        // 계정이 없으면 비밀번호가 필요하다
        json(post("/api/invitations/accept"), null, mapOf("token" to token))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("password_required"))
        json(post("/api/invitations/accept"), null, mapOf("token" to token, "password" to pw))
            .andExpect(status().isOk).andExpect(jsonPath("$.userCreated").value(true))
        // 1회용이다
        json(post("/api/invitations/accept"), null, mapOf("token" to token, "password" to pw))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("invalid_token"))
        json(get("/api/orgs/$orgId/invitations"), admin).andExpect(status().isOk)
            .andExpect(jsonPath("$[?(@.id == ${invitation["id"].asLong()})].status").value("ACCEPTED"))

        // 메일 인증 없이 바로 로그인할 수 있다 (링크가 메일함 소유를 증명)
        val owner = login(ownerEmail, pw)
        json(get("/api/orgs"), owner).andExpect(status().isOk)
            .andExpect(jsonPath("$[0].name").value("Acme")).andExpect(jsonPath("$[0].role").value("OWNER"))

        // OWNER 가 구성원을 초대한다. 이미 구성원이면 거부한다
        val memberEmail = email("member")
        json(post("/api/orgs/$orgId/invitations"), owner, mapOf("email" to memberEmail)).andExpect(status().isCreated)
            .andExpect(jsonPath("$.role").value("MEMBER"))
        json(post("/api/orgs/$orgId/invitations"), owner, mapOf("email" to ownerEmail)).andExpect(status().isConflict)
            .andExpect(jsonPath("$.error").value("member_already_exists"))

        // 같은 이메일을 다시 초대하면 이전 링크는 무효가 된다
        val first = mail.lastToken(memberEmail, RecordingMailService.Kind.INVITE)
        json(post("/api/orgs/$orgId/invitations"), owner, mapOf("email" to memberEmail)).andExpect(status().isCreated)
        val second = mail.lastToken(memberEmail, RecordingMailService.Kind.INVITE)
        json(get("/api/invitations/preview?token=$first"), null).andExpect(status().isBadRequest)
        json(post("/api/invitations/accept"), null, mapOf("token" to second, "password" to pw)).andExpect(status().isOk)
        json(get("/api/orgs/$orgId/members"), owner).andExpect(status().isOk).andExpect(jsonPath("$.length()").value(2))
    }

    @Test
    fun `이미 있는 계정은 비밀번호 없이만 수락할 수 있고 취소된 초대는 수락할 수 없다`() {
        val orgId = createOrg("Beta")
        val existing = email("existing")
        json(post("/api/auth/register"), null, mapOf("email" to existing, "password" to pw)).andExpect(status().isCreated)

        json(post("/api/orgs/$orgId/invitations"), admin, mapOf("email" to existing)).andExpect(status().isCreated)
        val token = mail.lastToken(existing, RecordingMailService.Kind.INVITE)
        json(get("/api/invitations/preview?token=$token"), null).andExpect(jsonPath("$.accountExists").value(true))
        // 링크만으로 남의 비밀번호를 정할 수 없다. 실패하면 링크는 그대로 남는다
        json(post("/api/invitations/accept"), null, mapOf("token" to token, "password" to "another-password-1"))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("password_not_allowed"))
        json(post("/api/invitations/accept"), null, mapOf("token" to token)).andExpect(status().isOk)
            .andExpect(jsonPath("$.userCreated").value(false))

        val other = email("other")
        val id = body(json(post("/api/orgs/$orgId/invitations"), admin, mapOf("email" to other)).andExpect(status().isCreated))["id"].asLong()
        json(delete("/api/orgs/$orgId/invitations/$id"), admin).andExpect(status().isNoContent)
        json(post("/api/invitations/accept"), null, mapOf("token" to mail.lastToken(other, RecordingMailService.Kind.INVITE), "password" to pw))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("invalid_token"))
    }

    @Test
    fun `조직 관리자는 자기 조직만 다룰 수 있고 일반 구성원과 운영 조직은 막힌다`() {
        val orgA = createOrg("A")
        val orgB = createOrg("B")
        val ownerA = ownerOf(orgA, email("ownera"))
        val memberEmail = email("plain")
        addMember(orgA, memberEmail)
        json(post("/api/auth/verify-email"), null, mapOf("token" to mail.lastToken(memberEmail, RecordingMailService.Kind.VERIFY)))
            .andExpect(status().isNoContent)
        val plain = login(memberEmail, pw)

        json(get("/api/orgs/$orgA/members"), ownerA).andExpect(status().isOk)
        json(get("/api/orgs/$orgB/members"), ownerA).andExpect(status().isForbidden)
        json(get("/api/orgs/${UUID.randomUUID()}/members"), ownerA).andExpect(status().isForbidden)
        json(get("/api/orgs/$orgA/members"), plain).andExpect(status().isForbidden)
        json(get("/api/orgs/$orgA/members"), null).andExpect(status().isUnauthorized)
        // 운영 조직은 운영자만 다룬다
        val systemOrg = bootstrap.execute(adminEmail, null).orgId
        json(get("/api/orgs/$systemOrg/roles"), ownerA).andExpect(status().isForbidden)
        json(get("/api/orgs/$systemOrg/roles"), admin).andExpect(status().isOk)
        // 조직 관리자가 운영자 API 를 쓸 수는 없다
        json(get("/api/admin/organizations"), ownerA).andExpect(status().isForbidden)
        // 운영자는 조직이 없으면 404 로 알 수 있다
        json(get("/api/orgs/${UUID.randomUUID()}/members"), admin).andExpect(status().isNotFound)
    }

    @Test
    fun `플랜을 구매하고 역할을 만들어 부여하고 좌석을 할당한다`() {
        val (service, plan) = serviceAndPlan()
        val orgId = createOrg("Gamma")
        val other = createOrg("Delta")
        val owner = ownerOf(orgId, email("owner"))
        val memberEmail = email("m1")
        val member1 = addMember(orgId, memberEmail)
        val member2 = addMember(orgId, email("m2"))
        val outsider = addMember(other, email("outsider"))
        json(post("/api/auth/verify-email"), null, mapOf("token" to mail.lastToken(memberEmail, RecordingMailService.Kind.VERIFY)))
            .andExpect(status().isNoContent)

        // 구매 전에는 계약한 서비스가 없어 역할에 넣을 수 없다
        json(get("/api/orgs/$orgId/services"), owner).andExpect(status().isOk).andExpect(jsonPath("$.length()").value(0))
        json(post("/api/orgs/$orgId/roles"), owner, mapOf("code" to "ROLE_X", "name" to "x", "services" to listOf(service)))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("service_not_contracted"))

        // 카탈로그에서 보이고 구매할 수 있다
        json(get("/api/plans"), owner).andExpect(status().isOk)
            .andExpect(jsonPath("$[?(@.code == '$plan')].services[0].serviceCode").value(service))
        json(post("/api/orgs/$orgId/contract-plans"), owner, mapOf("planCode" to "NOPE", "seatCount" to 2)).andExpect(status().isNotFound)
        json(post("/api/orgs/$orgId/contract-plans"), owner, mapOf("planCode" to plan, "seatCount" to 0)).andExpect(status().isBadRequest)
        val purchased = body(
            json(post("/api/orgs/$orgId/contract-plans"), owner, mapOf("planCode" to plan, "seatCount" to 2))
                .andExpect(status().isCreated).andExpect(jsonPath("$.seatCount").value(2)).andExpect(jsonPath("$.usedSeats").value(0))
                .andExpect(jsonPath("$.services[0].serviceCode").value(service)),
        )
        val contractPlanId = purchased["id"].asLong()
        json(post("/api/orgs/$orgId/contract-plans"), owner, mapOf("planCode" to plan, "seatCount" to 2))
            .andExpect(status().isConflict).andExpect(jsonPath("$.error").value("plan_already_contracted"))
        json(get("/api/orgs/$orgId/contract-plans"), owner).andExpect(status().isOk).andExpect(jsonPath("$.length()").value(1))
        json(get("/api/orgs/$other/contract-plans"), owner).andExpect(status().isForbidden)

        // 역할: 계약한 서비스만 넣을 수 있다
        json(get("/api/orgs/$orgId/services"), owner).andExpect(status().isOk).andExpect(jsonPath("$[0].code").value(service))
        val roleId = body(
            json(post("/api/orgs/$orgId/roles"), owner, mapOf("code" to "ROLE_USER", "name" to "사용자", "services" to listOf(service)))
                .andExpect(status().isCreated),
        )["id"].asLong()
        // 다른 조직의 구성원에게는 줄 수 없고, 다른 조직 관리자는 이 역할을 만질 수 없다
        json(put("/api/orgs/$orgId/members/$outsider/roles/$roleId"), owner).andExpect(status().isNotFound)
        json(patch("/api/orgs/$other/roles/$roleId"), admin, mapOf("name" to "x")).andExpect(status().isNotFound)

        val memberToken = login(memberEmail, pw)
        assertEquals(0, body(json(get("/api/me/services"), memberToken)).size())
        json(put("/api/orgs/$orgId/members/$member1/roles/$roleId"), owner).andExpect(status().isOk)
        assertEquals(service, body(json(get("/api/me/services"), memberToken))[0].asText())
        json(get("/api/orgs/$orgId/members/$member1/roles"), owner).andExpect(jsonPath("$[0].code").value("ROLE_USER"))
        json(patch("/api/orgs/$orgId/roles/$roleId"), owner, mapOf("name" to "문서 사용자")).andExpect(jsonPath("$.name").value("문서 사용자"))
        json(delete("/api/orgs/$orgId/members/$member1/roles/$roleId"), owner).andExpect(status().isNoContent)
        assertEquals(0, body(json(get("/api/me/services"), memberToken)).size())

        // 좌석: 구성원당 하나, 계약한 수까지
        json(put("/api/orgs/$orgId/contract-plans/$contractPlanId/seats/$outsider"), owner).andExpect(status().isNotFound)
        json(put("/api/orgs/$orgId/contract-plans/$contractPlanId/seats/$member1"), owner).andExpect(status().isOk)
        json(put("/api/orgs/$orgId/contract-plans/$contractPlanId/seats/$member1"), owner).andExpect(status().isOk) // 다시 줘도 성공
        json(put("/api/orgs/$orgId/contract-plans/$contractPlanId/seats/$member2"), owner).andExpect(status().isOk)
        json(get("/api/orgs/$orgId/contract-plans/$contractPlanId/seats"), owner).andExpect(jsonPath("$.length()").value(2))
        json(get("/api/orgs/$orgId/contract-plans"), owner).andExpect(jsonPath("$[0].usedSeats").value(2))
        val ownerMember = body(json(get("/api/orgs/$orgId/members"), owner)).first { it["role"].asText() == "OWNER" }["id"].asText()
        json(put("/api/orgs/$orgId/contract-plans/$contractPlanId/seats/$ownerMember"), owner)
            .andExpect(status().isConflict).andExpect(jsonPath("$.error").value("no_seats_available"))
        json(patch("/api/orgs/$orgId/contract-plans/$contractPlanId"), owner, mapOf("seatCount" to 1))
            .andExpect(status().isConflict).andExpect(jsonPath("$.error").value("seats_in_use"))
        json(patch("/api/orgs/$orgId/contract-plans/$contractPlanId"), owner, mapOf("seatCount" to 3))
            .andExpect(status().isOk).andExpect(jsonPath("$.seatCount").value(3))
        json(put("/api/orgs/$orgId/contract-plans/$contractPlanId/seats/$ownerMember"), owner).andExpect(status().isOk)
        json(delete("/api/orgs/$orgId/contract-plans/$contractPlanId/seats/$ownerMember"), owner).andExpect(status().isNoContent)
        json(delete("/api/orgs/$orgId/contract-plans/$contractPlanId/seats/$ownerMember"), owner).andExpect(status().isNotFound)
    }

    @Test
    fun `운영자는 플랜을 만들고 퇴역시키며 퇴역한 플랜은 구매할 수 없다`() {
        val plan = unique("P")
        json(post("/api/admin/plans"), admin, mapOf("code" to plan, "name" to "임시")).andExpect(status().isCreated)
        json(post("/api/admin/plans"), admin, mapOf("code" to plan, "name" to "중복")).andExpect(status().isConflict)
            .andExpect(jsonPath("$.error").value("plan_already_exists"))
        json(patch("/api/admin/plans/$plan"), admin, mapOf("status" to "BROKEN")).andExpect(status().isBadRequest)
        json(patch("/api/admin/plans/NOPE_PLAN"), admin, mapOf("name" to "x")).andExpect(status().isNotFound)

        val orgId = createOrg("Epsilon")
        val owner = ownerOf(orgId, email("owner"))
        json(patch("/api/admin/plans/$plan"), admin, mapOf("name" to "새 이름", "status" to "RETIRED"))
            .andExpect(status().isOk).andExpect(jsonPath("$.name").value("새 이름")).andExpect(jsonPath("$.status").value("RETIRED"))
        json(get("/api/plans"), owner).andExpect(status().isOk).andExpect(jsonPath("$[?(@.code == '$plan')]").isEmpty())
        json(post("/api/orgs/$orgId/contract-plans"), owner, mapOf("planCode" to plan, "seatCount" to 1))
            .andExpect(status().isConflict).andExpect(jsonPath("$.error").value("plan_retired"))
        // 조직 관리자는 플랜을 만들 수 없다
        json(post("/api/admin/plans"), owner, mapOf("code" to unique("P"), "name" to "x")).andExpect(status().isForbidden)
    }
}
