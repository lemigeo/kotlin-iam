package com.lemigeo.iam

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lemigeo.iam.service.BootstrapService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestMailConfig::class)
class ServiceUsageTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val mail: RecordingMailService,
    @Autowired val bootstrap: BootstrapService,
    @Autowired val jdbc: JdbcTemplate,
) {
    private val adminEmail = "admin@iam.local"
    private val adminPassword = "admin-password-1234"
    private val pw = "password-1234"

    private fun json(builder: MockHttpServletRequestBuilder, token: String?, body: Any? = null): ResultActions {
        var b = builder.contentType(MediaType.APPLICATION_JSON)
        if (token != null) b = b.header("Authorization", "Bearer $token")
        if (body != null) b = b.content(mapper.writeValueAsString(body))
        return mvc.perform(b)
    }

    private fun body(r: ResultActions): JsonNode = mapper.readTree(r.andReturn().response.contentAsString)

    private fun login(email: String, password: String): String =
        body(json(post("/api/auth/login"), null, mapOf("email" to email, "password" to password)).andExpect(status().isOk))["accessToken"].asText()

    private fun registerVerified(email: String) {
        json(post("/api/auth/register"), null, mapOf("email" to email, "password" to pw)).andExpect(status().isCreated)
        json(post("/api/auth/verify-email"), null, mapOf("token" to mail.lastToken(email, RecordingMailService.Kind.VERIFY)))
            .andExpect(status().isNoContent)
    }

    /** 조직, 서비스, 플랜 쿼터, 계약, 역할을 만든다. 구성원은 addMember 로 추가한다. */
    private inner class Fixture(prefix: String, hourly: Long?, daily: Long?) {
        val admin: String
        val orgId: String
        val service = "${prefix}_SVC"
        val roleId: Long
        val contractPlanId: Long

        init {
            bootstrap.execute(adminEmail, adminPassword)
            admin = login(adminEmail, adminPassword)
            orgId = body(json(post("/api/admin/organizations"), admin, mapOf("name" to prefix)).andExpect(status().isCreated))["id"].asText()
            json(post("/api/admin/services"), admin, mapOf("code" to service, "name" to service)).andExpect(status().isCreated)

            val now = Timestamp.from(Instant.now().minus(Duration.ofDays(1)))
            val planCode = "${prefix}_PLAN"
            jdbc.update("INSERT INTO plans (code, name, status, created_at) VALUES (?, ?, 'ACTIVE', ?)", planCode, planCode, now)
            val planId = jdbc.queryForObject("SELECT id FROM plans WHERE code = ?", Long::class.javaObjectType, planCode)!!
            val contractId = UUID.randomUUID().toString()
            jdbc.update(
                "INSERT INTO contracts (id, org_id, contract_no, status, starts_at, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?)",
                contractId, orgId, "C-$contractId", now, now, now,
            )
            jdbc.update(
                "INSERT INTO contract_plans (contract_id, plan_id, seat_count, starts_at, status, created_at) VALUES (?, ?, 10, ?, 'ACTIVE', ?)",
                contractId, planId, now, now,
            )
            contractPlanId = jdbc.queryForObject("SELECT id FROM contract_plans WHERE contract_id = ?", Long::class.javaObjectType, contractId)!!

            json(put("/api/admin/plans/$planCode/services/$service"), admin, mapOf("hourlySeconds" to hourly, "dailySeconds" to daily))
                .andExpect(status().isOk)
            roleId = body(
                json(post("/api/admin/organizations/$orgId/roles"), admin, mapOf("code" to "USER", "name" to "user", "services" to listOf(service)))
                    .andExpect(status().isCreated),
            )["id"].asLong()
        }

        /** 구성원을 추가하고 토큰을 돌려준다. withRole/withSeat 로 역할·좌석 할당 여부를 정한다. */
        fun addMember(email: String, withRole: Boolean = true, withSeat: Boolean = true): String {
            registerVerified(email)
            val memberId = body(
                json(post("/api/admin/organizations/$orgId/members"), admin, mapOf("email" to email)).andExpect(status().isCreated),
            )["id"].asText()
            if (withRole) json(put("/api/admin/members/$memberId/roles/$roleId"), admin).andExpect(status().isOk)
            if (withSeat) {
                jdbc.update(
                    "INSERT INTO seat_assignments (contract_plan_id, member_id, assigned_at, active) VALUES (?, ?, ?, 1)",
                    contractPlanId, memberId, Timestamp.from(Instant.now()),
                )
            }
            return login(email, pw)
        }

        fun consume(token: String, seconds: Long, startedAt: Instant = Instant.now(), requestKey: String? = null, svc: String = service) =
            json(
                post("/api/usage/services/$svc"), token,
                mapOf("startedAt" to startedAt.toString(), "seconds" to seconds, "requestKey" to requestKey),
            )
    }

    @Test
    fun `1시간 쿼터는 최근 1시간 기준이고 재시도는 한 번만 차감한다`() {
        val f = Fixture("HOURLY", hourly = 100, daily = 1000)
        val token = f.addMember("u.hourly@example.com")
        val t1 = Instant.now().minusSeconds(10)

        f.consume(token, 60, t1, "k1").andExpect(status().isOk)
            .andExpect(jsonPath("$.duplicate").value(false))
            .andExpect(jsonPath("$.hourlyRemainingSeconds").value(40))
            .andExpect(jsonPath("$.dailyRemainingSeconds").value(940))
        // 같은 키 재시도는 차감하지 않는다
        f.consume(token, 60, t1, "k1").andExpect(status().isOk)
            .andExpect(jsonPath("$.duplicate").value(true))
            .andExpect(jsonPath("$.hourlyRemainingSeconds").value(40))

        // 60 + 50 > 100: 첫 사용(t1)이 1시간 창에서 빠질 때까지 기다려야 한다 (약 3590초)
        val res = f.consume(token, 50).andExpect(status().isTooManyRequests)
            .andExpect(jsonPath("$.error").value("quota_exceeded"))
            .andExpect(jsonPath("$.window").value("HOURLY"))
            .andExpect(header().exists("Retry-After"))
        val retry = body(res)["retryAfterSeconds"].asLong()
        assertTrue(retry in 3580..3600, "retryAfterSeconds=$retry")

        // 요청 하나가 쿼터보다 크면 기다려도 안 된다
        f.consume(token, 101).andExpect(status().isUnprocessableEntity)
            .andExpect(jsonPath("$.error").value("request_exceeds_quota"))
            .andExpect(jsonPath("$.window").value("HOURLY"))

        // 남은 40초는 쓸 수 있다
        f.consume(token, 40).andExpect(status().isOk).andExpect(jsonPath("$.hourlyRemainingSeconds").value(0))
        assertEquals(
            100L,
            jdbc.queryForObject("SELECT SUM(seconds) FROM service_usage_events WHERE contract_plan_id = ?", Long::class.javaObjectType, f.contractPlanId),
        )
    }

    @Test
    fun `1일 쿼터는 계약 플랜 단위로 구성원이 함께 쓴다`() {
        val f = Fixture("DAILY", hourly = null, daily = 100)
        val a = f.addMember("u.daily.a@example.com")
        val b = f.addMember("u.daily.b@example.com")

        f.consume(a, 80).andExpect(status().isOk)
            .andExpect(jsonPath("$.hourlyRemainingSeconds").doesNotExist())
            .andExpect(jsonPath("$.dailyRemainingSeconds").value(20))
        // B 는 A 가 쓴 양까지 합쳐서 판단된다
        f.consume(b, 30).andExpect(status().isTooManyRequests)
            .andExpect(jsonPath("$.window").value("DAILY"))
        f.consume(b, 20).andExpect(status().isOk).andExpect(jsonPath("$.dailyRemainingSeconds").value(0))
    }

    @Test
    fun `권한, 좌석, 시작 시각, 서비스 검사`() {
        val f = Fixture("CHECK", hourly = 100, daily = 1000)
        val noRole = f.addMember("u.norole@example.com", withRole = false)
        val noSeat = f.addMember("u.noseat@example.com", withSeat = false)
        val ok = f.addMember("u.ok@example.com")

        f.consume(noRole, 10).andExpect(status().isForbidden).andExpect(jsonPath("$.error").value("service_not_granted"))
        f.consume(noSeat, 10).andExpect(status().isForbidden).andExpect(jsonPath("$.error").value("no_seat"))
        f.consume(ok, 10, Instant.now().minus(Duration.ofHours(2)))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("invalid_started_at"))
        f.consume(ok, 10, Instant.now().plus(Duration.ofMinutes(10)))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("invalid_started_at"))
        f.consume(ok, 0).andExpect(status().isBadRequest)
        f.consume(ok, 10, svc = "IAM").andExpect(status().isBadRequest).andExpect(jsonPath("$.error").value("internal_service"))
        f.consume(ok, 10, svc = "NO_SUCH").andExpect(status().isNotFound)
        json(post("/api/usage/services/${f.service}"), null, mapOf("startedAt" to Instant.now().toString(), "seconds" to 10))
            .andExpect(status().isUnauthorized)
        f.consume(ok, 10).andExpect(status().isOk)
    }

    @Test
    fun `사용에 실패하면 사용량을 환급하고 한 기록은 한 번만 환급한다`() {
        val f = Fixture("REFUND", hourly = 100, daily = 1000)
        val a = f.addMember("u.refund.a@example.com")
        val b = f.addMember("u.refund.b@example.com")
        fun refund(token: String, usageId: Long, body: Map<String, Any?>? = null) =
            json(post("/api/usage/$usageId/refund"), token, body)
        // 같은 키의 재시도는 시작 시각과 시간이 같아야 한다
        val t1 = Instant.now().minusSeconds(10)
        val t2 = Instant.now().minusSeconds(5)

        val first = body(f.consume(a, 60, t1, "job-1").andExpect(status().isOk))["usageId"].asLong()
        // 같은 키 재시도는 같은 usageId 를 돌려준다
        f.consume(a, 60, t1, "job-1").andExpect(status().isOk).andExpect(jsonPath("$.usageId").value(first))
        f.consume(a, 50).andExpect(status().isTooManyRequests)

        // 전부 환급 (본문 생략 = usedSeconds 0)
        refund(a, first).andExpect(status().isOk)
            .andExpect(jsonPath("$.refundedSeconds").value(60))
            .andExpect(jsonPath("$.chargedSeconds").value(0))
            .andExpect(jsonPath("$.alreadyRefunded").value(false))
            .andExpect(jsonPath("$.hourlyRemainingSeconds").value(100))
        // 다시 요청해도 바뀌지 않는다
        refund(a, first, mapOf("usedSeconds" to 10)).andExpect(status().isOk)
            .andExpect(jsonPath("$.refundedSeconds").value(60))
            .andExpect(jsonPath("$.alreadyRefunded").value(true))
        // 환급된 키로 다시 시도하면 두 번째 시도로 새로 차감하고, 그 재시도는 다시 차감하지 않는다
        val retry = body(f.consume(a, 30, t2, "job-1").andExpect(status().isOk)
            .andExpect(jsonPath("$.duplicate").value(false))
            .andExpect(jsonPath("$.hourlyRemainingSeconds").value(70)))["usageId"].asLong()
        f.consume(a, 30, t2, "job-1").andExpect(status().isOk)
            .andExpect(jsonPath("$.duplicate").value(true)).andExpect(jsonPath("$.usageId").value(retry))
        // 같은 키의 실패 환급은 1회만: 두 번째 시도는 본인이 환급할 수 없다
        refund(a, retry).andExpect(status().isConflict).andExpect(jsonPath("$.error").value("refund_limit_exceeded"))
        // 관리자는 환급할 수 있다
        json(post("/api/admin/usage/$retry/refund"), f.admin, mapOf("reason" to "outage")).andExpect(status().isOk)
            .andExpect(jsonPath("$.attempt").value(2))
            .andExpect(jsonPath("$.refundedSeconds").value(30))
            .andExpect(jsonPath("$.hourlyRemainingSeconds").value(100))

        // 환급된 만큼 다시 쓸 수 있다
        val second = body(f.consume(a, 50).andExpect(status().isOk).andExpect(jsonPath("$.hourlyRemainingSeconds").value(50)))["usageId"].asLong()

        // 일부만 쓰고 실패: 실제 사용 20초만 남기고 30초 환급
        refund(a, second, mapOf("usedSeconds" to 20, "reason" to "transcode_failed")).andExpect(status().isOk)
            .andExpect(jsonPath("$.refundedSeconds").value(30))
            .andExpect(jsonPath("$.chargedSeconds").value(20))
            .andExpect(jsonPath("$.hourlyRemainingSeconds").value(80))
            .andExpect(jsonPath("$.dailyRemainingSeconds").value(980))

        // 같은 플랜의 다른 구성원도 환급된 쿼터를 쓴다
        val third = body(f.consume(b, 80).andExpect(status().isOk).andExpect(jsonPath("$.hourlyRemainingSeconds").value(0)))["usageId"].asLong()

        // 차감한 시간보다 많이 썼다고 할 수 없다
        refund(b, third, mapOf("usedSeconds" to 81)).andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error").value("invalid_used_seconds"))
        // 다른 사용자의 기록, 없는 기록은 404
        refund(a, third).andExpect(status().isNotFound).andExpect(jsonPath("$.error").value("usage_not_found"))
        refund(a, 999_999_999).andExpect(status().isNotFound)

        assertEquals(
            "transcode_failed",
            jdbc.queryForObject("SELECT refund_reason FROM service_usage_events WHERE id = ?", String::class.java, second),
        )
    }

    @Test
    fun `관리자는 어느 구성원의 기록이든 환급하고 조회할 수 있다`() {
        val f = Fixture("ADMINREFUND", hourly = 100, daily = 1000)
        val a = f.addMember("u.adminrefund.a@example.com")
        val usageId = body(f.consume(a, 90, requestKey = "k").andExpect(status().isOk))["usageId"].asLong()

        // 일반 구성원은 관리자 API 를 쓸 수 없다
        json(post("/api/admin/usage/$usageId/refund"), a).andExpect(status().isForbidden)
        json(get("/api/admin/usage/$usageId"), a).andExpect(status().isForbidden)

        json(post("/api/admin/usage/$usageId/refund"), f.admin, mapOf("usedSeconds" to 40, "reason" to "manual"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.refundedSeconds").value(50))
            .andExpect(jsonPath("$.chargedSeconds").value(40))
            .andExpect(jsonPath("$.alreadyRefunded").value(false))
        // 한 기록은 두 번 환급되지 않는다 (관리자도 같음)
        json(post("/api/admin/usage/$usageId/refund"), f.admin).andExpect(status().isOk)
            .andExpect(jsonPath("$.refundedSeconds").value(50))
            .andExpect(jsonPath("$.alreadyRefunded").value(true))
        // 본인 환급도 이미 환급된 기록이므로 이전 결과를 돌려준다
        json(post("/api/usage/$usageId/refund"), a).andExpect(status().isOk).andExpect(jsonPath("$.alreadyRefunded").value(true))

        val adminId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", String::class.java, adminEmail)
        json(get("/api/admin/usage/$usageId"), f.admin).andExpect(status().isOk)
            .andExpect(jsonPath("$.serviceCode").value(f.service))
            .andExpect(jsonPath("$.requestKey").value("k"))
            .andExpect(jsonPath("$.attempt").value(1))
            .andExpect(jsonPath("$.refundReason").value("manual"))
            .andExpect(jsonPath("$.refundedBy").value(adminId))
        json(get("/api/admin/usage/999999999"), f.admin).andExpect(status().isNotFound)
    }

    @Test
    fun `requestKey 는 구성원 단위이고 같은 키로 내용이 다르면 409`() {
        val f = Fixture("REQKEY", hourly = 100, daily = 1000)
        val a = f.addMember("u.reqkey.a@example.com")
        val b = f.addMember("u.reqkey.b@example.com")
        val t1 = Instant.now().minusSeconds(10)

        val first = body(f.consume(a, 30, t1, "session-0001").andExpect(status().isOk))["usageId"].asLong()
        // 다른 구성원의 같은 키는 별개 요청이라 따로 차감한다
        val other = body(
            f.consume(b, 30, t1, "session-0001").andExpect(status().isOk)
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(jsonPath("$.hourlyRemainingSeconds").value(40)),
        )["usageId"].asLong()
        assertTrue(first != other)
        // b 는 자기 기록을 환급할 수 있다 (같은 키라도 a 의 환급 여부와 무관)
        json(post("/api/usage/$other/refund"), b).andExpect(status().isOk).andExpect(jsonPath("$.refundedSeconds").value(30))

        // 같은 구성원이 같은 키로 시간이나 시작 시각을 바꿔 보내면 거부하고 차감하지 않는다
        f.consume(a, 31, t1, "session-0001").andExpect(status().isConflict).andExpect(jsonPath("$.error").value("request_key_conflict"))
        f.consume(a, 30, t1.plusSeconds(1), "session-0001").andExpect(status().isConflict)
        f.consume(a, 30, t1, "session-0001").andExpect(status().isOk)
            .andExpect(jsonPath("$.duplicate").value(true)).andExpect(jsonPath("$.usageId").value(first))
            .andExpect(jsonPath("$.hourlyRemainingSeconds").value(70))
    }

    @Test
    fun `사용 가능 여부 확인은 차감하지 않고 사유를 알려준다`() {
        val f = Fixture("ACCESS", hourly = 100, daily = 1000)
        val noRole = f.addMember("u.access.norole@example.com", withRole = false)
        val noSeat = f.addMember("u.access.noseat@example.com", withSeat = false)
        val ok = f.addMember("u.access.ok@example.com")
        fun access(token: String?, svc: String = f.service) =
            json(get("/api/usage/services/$svc/access"), token)

        access(ok).andExpect(status().isOk)
            .andExpect(jsonPath("$.allowed").value(true))
            .andExpect(jsonPath("$.reason").doesNotExist())
            .andExpect(jsonPath("$.hourlyRemainingSeconds").value(100))
            .andExpect(jsonPath("$.dailyRemainingSeconds").value(1000))
        // 조회는 차감하지 않는다
        assertEquals(
            0L,
            jdbc.queryForObject("SELECT COUNT(*) FROM service_usage_events WHERE contract_plan_id = ?", Long::class.javaObjectType, f.contractPlanId),
        )

        access(noRole).andExpect(jsonPath("$.allowed").value(false)).andExpect(jsonPath("$.reason").value("service_not_granted"))
        access(noSeat).andExpect(jsonPath("$.allowed").value(false)).andExpect(jsonPath("$.reason").value("no_seat"))
        access(ok, "NO_SUCH").andExpect(jsonPath("$.allowed").value(false)).andExpect(jsonPath("$.reason").value("service_not_found"))
        access(ok, "IAM").andExpect(jsonPath("$.allowed").value(false)).andExpect(jsonPath("$.reason").value("internal_service"))
        access(null).andExpect(status().isUnauthorized)

        // 쿼터를 다 쓰면 거절 사유가 quota_exhausted
        f.consume(ok, 100).andExpect(status().isOk)
        access(ok).andExpect(status().isOk)
            .andExpect(jsonPath("$.allowed").value(false))
            .andExpect(jsonPath("$.reason").value("quota_exhausted"))
            .andExpect(jsonPath("$.hourlyRemainingSeconds").value(0))
            .andExpect(jsonPath("$.dailyRemainingSeconds").value(900))
    }

    @Test
    fun `사용 가능 여부 확인은 seconds 를 주면 그만큼 쓸 수 있는지와 기다릴 시간을 알려준다`() {
        val f = Fixture("ACCESSSEC", hourly = 100, daily = 1000)
        val token = f.addMember("u.accesssec@example.com")
        f.consume(token, 60, Instant.now().minusSeconds(10)).andExpect(status().isOk)
        fun access(seconds: Long) = json(get("/api/usage/services/${f.service}/access?seconds=$seconds"), token)

        access(40).andExpect(status().isOk).andExpect(jsonPath("$.allowed").value(true))
        val res = access(50).andExpect(status().isOk)
            .andExpect(jsonPath("$.allowed").value(false))
            .andExpect(jsonPath("$.reason").value("quota_exceeded"))
        val retry = body(res)["retryAfterSeconds"].asLong()
        assertTrue(retry in 3580..3600, "retryAfterSeconds=$retry")
        access(101).andExpect(jsonPath("$.allowed").value(false)).andExpect(jsonPath("$.reason").value("request_exceeds_quota"))
        // 조회는 차감하지 않는다
        assertEquals(
            60L,
            jdbc.queryForObject("SELECT SUM(seconds) FROM service_usage_events WHERE contract_plan_id = ?", Long::class.javaObjectType, f.contractPlanId),
        )
    }
}
