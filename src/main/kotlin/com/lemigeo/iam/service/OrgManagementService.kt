package com.lemigeo.iam.service

import com.lemigeo.iam.domain.Organization
import com.lemigeo.iam.domain.OrganizationKind
import com.lemigeo.iam.domain.Role
import com.lemigeo.iam.domain.OrganizationMember
import com.lemigeo.iam.repo.AppServiceRepository
import com.lemigeo.iam.repo.OrganizationMemberRepository
import com.lemigeo.iam.repo.PlanRepository
import com.lemigeo.iam.repo.RoleRepository
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.sql.Statement
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID

data class ServiceOption(val code: String, val name: String)

/** 조직이 구매한 플랜. usedSeats 는 사용 중인 좌석 수 */
data class ContractPlanView(
    val id: Long,
    val contractNo: String,
    val planCode: String,
    val planName: String,
    val seatCount: Int,
    val usedSeats: Int,
    val status: String,
    val startsAt: Instant,
    val endsAt: Instant?,
    val services: List<PlanServiceView>,
)

data class SeatView(val memberId: UUID, val assignedAt: Instant)

/**
 * 조직 관리자가 쓰는 계약(플랜 구매)과 좌석 할당, 그리고 조직 범위 확인 도우미.
 * 호출 권한은 OrgAccess 에서 검사한다. 결제는 이 서비스의 범위가 아니며, 구매는 계약과 계약 플랜을 만드는 것이다.
 *
 * - 조직마다 활성 계약 하나에 계약 플랜(플랜 + 좌석 수)을 담는다. 첫 구매 때 계약이 자동으로 만들어진다.
 * - 같은 플랜은 조직이 한 번만 활성으로 가질 수 있고, 좌석 수는 바꿀 수 있다.
 * - 한 구성원은 좌석(플랜)을 하나만 쓴다. 좌석이 있어야 서비스 사용 시간을 차감할 수 있다.
 * - 좌석 수 검사는 계약 플랜 행을 FOR UPDATE 로 잠근 READ COMMITTED 트랜잭션에서 한다.
 */
@Service
class OrgManagementService(
    private val jdbc: JdbcTemplate,
    private val plans: PlanRepository,
    private val services: AppServiceRepository,
    private val members: OrganizationMemberRepository,
    private val roles: RoleRepository,
    private val access: AccessAdminService,
) {
    private val log = LoggerFactory.getLogger(OrgManagementService::class.java)

    // ---------- 범위 확인 ----------

    fun requireRole(orgId: UUID, roleId: Long): Role =
        roles.findById(roleId).orElse(null)?.takeIf { it.orgId == orgId } ?: throw notFound("role_not_found")

    fun requireMember(orgId: UUID, memberId: UUID): OrganizationMember =
        members.findById(memberId).orElse(null)?.takeIf { it.orgId == orgId } ?: throw notFound("member_not_found")

    /** 조직이 역할에 넣을 수 있는 서비스. 고객 조직은 활성 계약 플랜에 포함된 서비스, 운영 조직은 모든 활성 서비스 */
    @Transactional(readOnly = true)
    fun availableServices(org: Organization): List<ServiceOption> {
        val found = if (org.kind == OrganizationKind.SYSTEM) {
            services.findAllByOrderByCodeAsc().filter { it.status == "ACTIVE" }
        } else {
            val ids = services.findContractedServiceIds(org.id.toString()).map { it.toLong() }
            services.findAllById(ids).filter { it.status == "ACTIVE" && !it.internalOnly }
        }
        return found.sortedBy { it.code }.map { ServiceOption(it.code, it.name) }
    }

    // ---------- 플랜 구매 ----------

    @Transactional(readOnly = true)
    fun listContractPlans(orgId: UUID): List<ContractPlanView> {
        val servicesByPlan = access.listPlans().associate { it.code to it.services }
        return jdbc.query(
            """
            SELECT cp.id, c.contract_no, p.code, p.name, cp.seat_count,
                   (SELECT COUNT(*) FROM seat_assignments sa WHERE sa.contract_plan_id = cp.id AND sa.active = 1),
                   cp.status, cp.starts_at, cp.ends_at
            FROM contract_plans cp
            JOIN contracts c ON c.id = cp.contract_id
            JOIN plans p ON p.id = cp.plan_id
            WHERE c.org_id = ?
            ORDER BY cp.id
            """,
            { rs, _ ->
                ContractPlanView(
                    id = rs.getLong(1),
                    contractNo = rs.getString(2),
                    planCode = rs.getString(3),
                    planName = rs.getString(4),
                    seatCount = rs.getInt(5),
                    usedSeats = rs.getInt(6),
                    status = rs.getString(7),
                    startsAt = rs.getObject(8, LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
                    endsAt = rs.getObject(9, LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC),
                    services = servicesByPlan[rs.getString(3)].orEmpty(),
                )
            },
            orgId.toString(),
        )
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun purchase(ctx: OrgContext, planCode: String, seatCount: Int): ContractPlanView {
        val org = ctx.org
        if (org.kind == OrganizationKind.SYSTEM) throw badRequest("system_organization")
        if (org.status != "ACTIVE") throw conflict("organization_not_active")
        if (seatCount < 1) throw badRequest("invalid_request")
        val plan = plans.findByCode(planCode) ?: throw notFound("plan_not_found")
        if (plan.status != "ACTIVE") throw conflict("plan_retired")
        checkSeatLimit(plan.id, seatCount)

        // 같은 조직의 동시 구매를 직렬화한다 (계약이 둘 생기거나 같은 플랜이 두 번 계약되는 것을 막는다)
        jdbc.queryForList("SELECT id FROM organizations WHERE id = ? FOR UPDATE", String::class.java, org.id.toString())

        val now = Instant.now()
        val duplicated = jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM contract_plans cp JOIN contracts c ON c.id = cp.contract_id
            WHERE c.org_id = ? AND cp.plan_id = ? AND cp.status = 'ACTIVE'
            """,
            Long::class.javaObjectType, org.id.toString(), plan.id,
        )!! > 0
        if (duplicated) throw conflict("plan_already_contracted")

        val contractId = jdbc.queryForList(
            "SELECT id FROM contracts WHERE org_id = ? AND status = 'ACTIVE' ORDER BY created_at LIMIT 1",
            String::class.java, org.id.toString(),
        ).firstOrNull() ?: createContract(org.id, now)

        val keys = GeneratedKeyHolder()
        jdbc.update({ con ->
            con.prepareStatement(
                "INSERT INTO contract_plans (contract_id, plan_id, seat_count, starts_at, status, created_at) " +
                    "VALUES (?, ?, ?, ?, 'ACTIVE', ?)",
                Statement.RETURN_GENERATED_KEYS,
            ).apply {
                setString(1, contractId)
                setLong(2, plan.id)
                setInt(3, seatCount)
                setObject(4, utc(now))
                setObject(5, utc(now))
            }
        }, keys)
        val id = keys.key!!.toLong()
        log.info("plan purchased: orgId={} contractPlanId={} plan={} seats={} by={}", org.id, id, planCode, seatCount, ctx.userId)
        return listContractPlans(org.id).first { it.id == id }
    }

    /** 좌석 수를 바꾼다. 사용 중인 좌석 수보다 작게는 줄일 수 없다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun changeSeatCount(ctx: OrgContext, contractPlanId: Long, seatCount: Int): ContractPlanView {
        if (seatCount < 1) throw badRequest("invalid_request")
        val planId = ownedContractPlan(ctx.org.id, contractPlanId)
        val locked = lockContractPlan(contractPlanId)
        if (locked.status != "ACTIVE") throw conflict("contract_plan_not_active")
        checkSeatLimit(planId, seatCount)
        if (seatCount < usedSeats(contractPlanId)) throw conflict("seats_in_use")
        jdbc.update("UPDATE contract_plans SET seat_count = ? WHERE id = ?", seatCount, contractPlanId)
        log.info("seat count changed: contractPlanId={} seats={} by={}", contractPlanId, seatCount, ctx.userId)
        return listContractPlans(ctx.org.id).first { it.id == contractPlanId }
    }

    // ---------- 좌석 ----------

    @Transactional(readOnly = true)
    fun listSeats(orgId: UUID, contractPlanId: Long): List<SeatView> {
        ownedContractPlan(orgId, contractPlanId)
        return jdbc.query(
            "SELECT member_id, assigned_at FROM seat_assignments WHERE contract_plan_id = ? AND active = 1 ORDER BY assigned_at",
            { rs, _ ->
                SeatView(UUID.fromString(rs.getString(1)), rs.getObject(2, LocalDateTime::class.java).toInstant(ZoneOffset.UTC))
            },
            contractPlanId,
        )
    }

    /** 구성원에게 좌석을 준다. 같은 좌석을 다시 주면 그대로 성공한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun assignSeat(ctx: OrgContext, contractPlanId: Long, memberId: UUID): SeatView {
        ownedContractPlan(ctx.org.id, contractPlanId)
        val locked = lockContractPlan(contractPlanId)
        if (locked.status != "ACTIVE") throw conflict("contract_plan_not_active")
        val member = requireMember(ctx.org.id, memberId)
        if (member.status != "ACTIVE") throw conflict("member_not_active")

        val current = jdbc.query(
            "SELECT contract_plan_id, assigned_at FROM seat_assignments WHERE member_id = ? AND active = 1",
            { rs, _ -> rs.getLong(1) to rs.getObject(2, LocalDateTime::class.java).toInstant(ZoneOffset.UTC) },
            memberId.toString(),
        ).firstOrNull()
        if (current != null) {
            if (current.first == contractPlanId) return SeatView(memberId, current.second)
            throw conflict("member_already_has_seat")
        }
        if (usedSeats(contractPlanId) >= locked.seatCount) throw conflict("no_seats_available")

        val now = Instant.now()
        try {
            jdbc.update(
                "INSERT INTO seat_assignments (contract_plan_id, member_id, assigned_by, assigned_at, active) VALUES (?, ?, ?, ?, 1)",
                contractPlanId, memberId.toString(), ctx.userId.toString(), utc(now),
            )
        } catch (e: DataIntegrityViolationException) {
            throw conflict("member_already_has_seat")
        }
        log.info("seat assigned: contractPlanId={} memberId={} by={}", contractPlanId, memberId, ctx.userId)
        return SeatView(memberId, now)
    }

    @Transactional
    fun releaseSeat(ctx: OrgContext, contractPlanId: Long, memberId: UUID) {
        ownedContractPlan(ctx.org.id, contractPlanId)
        val released = jdbc.update(
            "UPDATE seat_assignments SET released_at = ?, active = NULL WHERE contract_plan_id = ? AND member_id = ? AND active = 1",
            utc(Instant.now()), contractPlanId, memberId.toString(),
        )
        if (released == 0) throw notFound("seat_not_found")
        log.info("seat released: contractPlanId={} memberId={} by={}", contractPlanId, memberId, ctx.userId)
    }

    // ---------- 내부 ----------

    private class LockedPlan(val status: String, val seatCount: Int)

    /** 조직의 계약 플랜인지 확인하고 플랜 id 를 돌려준다. 다른 조직의 계약 플랜은 없는 것으로 본다. */
    private fun ownedContractPlan(orgId: UUID, contractPlanId: Long): Long =
        jdbc.query(
            "SELECT cp.plan_id FROM contract_plans cp JOIN contracts c ON c.id = cp.contract_id WHERE cp.id = ? AND c.org_id = ?",
            { rs, _ -> rs.getLong(1) },
            contractPlanId, orgId.toString(),
        ).firstOrNull() ?: throw notFound("contract_plan_not_found")

    private fun lockContractPlan(contractPlanId: Long): LockedPlan =
        jdbc.query(
            "SELECT status, seat_count FROM contract_plans WHERE id = ? FOR UPDATE",
            { rs, _ -> LockedPlan(rs.getString(1), rs.getInt(2)) },
            contractPlanId,
        ).firstOrNull() ?: throw notFound("contract_plan_not_found")

    private fun usedSeats(contractPlanId: Long): Int =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM seat_assignments WHERE contract_plan_id = ? AND active = 1",
            Int::class.javaObjectType, contractPlanId,
        )!!

    /** 플랜의 MAX_USERS 기능 한도(계약할 수 있는 좌석 수의 상한). 한도가 없으면 제한 없음 */
    private fun checkSeatLimit(planId: Long, seatCount: Int) {
        val limit = jdbc.query(
            "SELECT limit_value FROM plan_features WHERE plan_id = ? AND feature_code = 'MAX_USERS'",
            { rs, _ -> rs.getObject(1)?.let { (it as Number).toLong() } },
            planId,
        ).firstOrNull()
        if (limit != null && seatCount > limit) throw badRequest("seat_count_exceeds_plan_limit")
    }

    private fun createContract(orgId: UUID, now: Instant): String {
        val id = UUID.randomUUID().toString()
        val contractNo = "C-${orgId.toString().take(8).uppercase()}-${now.toEpochMilli()}"
        jdbc.update(
            "INSERT INTO contracts (id, org_id, contract_no, status, starts_at, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?)",
            id, orgId.toString(), contractNo, utc(now), utc(now), utc(now),
        )
        return id
    }

    private fun utc(i: Instant): LocalDateTime = LocalDateTime.ofInstant(i, ZoneOffset.UTC)

    private fun notFound(code: String) = ApiException(HttpStatus.NOT_FOUND, code)
    private fun conflict(code: String) = ApiException(HttpStatus.CONFLICT, code)
    private fun badRequest(code: String) = ApiException(HttpStatus.BAD_REQUEST, code)
}
