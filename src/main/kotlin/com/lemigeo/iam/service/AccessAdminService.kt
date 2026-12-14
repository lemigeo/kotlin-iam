package com.lemigeo.iam.service

import com.lemigeo.iam.domain.*
import com.lemigeo.iam.repo.*
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** hourlySeconds / dailySeconds: 1시간·1일 사용 시간 쿼터(초). null 이면 제한 없음 */
data class PlanServiceView(val serviceCode: String, val hourlySeconds: Long?, val dailySeconds: Long?)
data class PlanView(val code: String, val name: String, val status: String, val services: List<PlanServiceView>)
data class RoleView(val id: Long, val orgId: UUID, val code: String, val name: String, val services: List<String>)

/**
 * 서비스 카탈로그, 플랜의 서비스 사용 시간, 역할과 역할 할당을 관리한다.
 * 호출 권한(SERVICE_IAM)은 SecurityConfig 에서 검사한다.
 */
@Service
class AccessAdminService(
    private val services: AppServiceRepository,
    private val plans: PlanRepository,
    private val planServices: PlanServiceRepository,
    private val orgs: OrganizationRepository,
    private val members: OrganizationMemberRepository,
    private val roles: RoleRepository,
    private val roleServices: RoleServiceRepository,
    private val memberRoles: MemberRoleRepository,
) {
    private val log = LoggerFactory.getLogger(AccessAdminService::class.java)

    private companion object {
        val SERVICE_STATUSES = setOf("ACTIVE", "DISABLED")
        val PLAN_STATUSES = setOf("ACTIVE", "RETIRED")
    }

    // ---------- 서비스 ----------

    @Transactional(readOnly = true)
    fun listServices(): List<AppService> = services.findAllByOrderByCodeAsc()

    @Transactional
    fun createService(code: String, name: String, internalOnly: Boolean): AppService {
        if (services.findByCode(code) != null) throw conflict("service_already_exists")
        return try {
            services.saveAndFlush(AppService(code = code, name = name, internalOnly = internalOnly))
        } catch (e: DataIntegrityViolationException) {
            throw conflict("service_already_exists")
        }
    }

    @Transactional
    fun updateService(code: String, name: String?, status: String?): AppService {
        val service = findService(code)
        if (status != null) {
            if (status !in SERVICE_STATUSES) throw badRequest("invalid_request")
            // IAM 서비스를 끄면 관리 API 에 아무도 접근할 수 없게 된다
            if (service.code == AccessCodes.IAM_SERVICE && status != "ACTIVE") throw conflict("protected_service")
            service.status = status
        }
        if (name != null) service.name = name
        return service
    }

    // ---------- 플랜의 서비스 사용 시간 ----------

    @Transactional(readOnly = true)
    fun listPlans(): List<PlanView> {
        val codeById = services.findAll().associate { it.id to it.code }
        val byPlan = planServices.findAll().groupBy { it.planId }
        return plans.findAllByOrderByCodeAsc().map { p ->
            PlanView(
                code = p.code,
                name = p.name,
                status = p.status,
                services = byPlan[p.id].orEmpty()
                    .map { PlanServiceView(codeById.getValue(it.serviceId), it.hourlySeconds, it.dailySeconds) }
                    .sortedBy { it.serviceCode },
            )
        }
    }

    /** 플랜을 만든다. 서비스와 쿼터는 setPlanService 로 넣는다. */
    @Transactional
    fun createPlan(code: String, name: String): PlanView {
        if (plans.findByCode(code) != null) throw conflict("plan_already_exists")
        val plan = try {
            plans.saveAndFlush(Plan(code = code, name = name))
        } catch (e: DataIntegrityViolationException) {
            throw conflict("plan_already_exists")
        }
        return PlanView(plan.code, plan.name, plan.status, emptyList())
    }

    /** 플랜 이름과 상태(ACTIVE | RETIRED)를 바꾼다. RETIRED 는 신규 구매만 막고 기존 계약은 유지한다. */
    @Transactional
    fun updatePlan(code: String, name: String?, status: String?): PlanView {
        val plan = plans.findByCode(code) ?: throw notFound("plan_not_found")
        if (status != null) {
            if (status !in PLAN_STATUSES) throw badRequest("invalid_request")
            plan.status = status
        }
        if (name != null) plan.name = name
        return listPlans().first { it.code == code }
    }

    /**
     * 플랜에 서비스를 넣거나 사용 시간 쿼터를 바꾼다. 값은 초 단위이고 null 이면 해당 구간은 제한 없음.
     * 1시간 쿼터가 1일 쿼터보다 크면 400 invalid_quota.
     */
    @Transactional
    fun setPlanService(planCode: String, serviceCode: String, hourlySeconds: Long?, dailySeconds: Long?): PlanServiceView {
        if ((hourlySeconds != null && hourlySeconds < 0) || (dailySeconds != null && dailySeconds < 0)) {
            throw badRequest("invalid_request")
        }
        if (hourlySeconds != null && dailySeconds != null && hourlySeconds > dailySeconds) throw badRequest("invalid_quota")
        val plan = plans.findByCode(planCode) ?: throw notFound("plan_not_found")
        val service = findService(serviceCode)
        if (service.internalOnly) throw badRequest("internal_service")
        val existing = planServices.findByPlanIdAndServiceId(plan.id, service.id)
        if (existing == null) {
            planServices.save(
                PlanService(planId = plan.id, serviceId = service.id, hourlySeconds = hourlySeconds, dailySeconds = dailySeconds),
            )
        } else {
            existing.hourlySeconds = hourlySeconds
            existing.dailySeconds = dailySeconds
            existing.updatedAt = Instant.now()
        }
        return PlanServiceView(service.code, hourlySeconds, dailySeconds)
    }

    @Transactional
    fun removePlanService(planCode: String, serviceCode: String) {
        val plan = plans.findByCode(planCode) ?: throw notFound("plan_not_found")
        val service = findService(serviceCode)
        val existing = planServices.findByPlanIdAndServiceId(plan.id, service.id) ?: throw notFound("plan_service_not_found")
        planServices.delete(existing)
    }

    // ---------- 역할 ----------

    @Transactional(readOnly = true)
    fun listRoles(orgId: UUID): List<RoleView> {
        findOrg(orgId)
        return toViews(roles.findByOrgIdOrderByCodeAsc(orgId))
    }

    @Transactional
    fun createRole(orgId: UUID, code: String, name: String, serviceCodes: Set<String>): RoleView {
        val org = findOrg(orgId)
        val granted = resolveServices(org, serviceCodes)
        if (roles.findByOrgIdAndCode(orgId, code) != null) throw conflict("role_already_exists")
        val role = try {
            roles.saveAndFlush(Role(orgId = orgId, code = code, name = name))
        } catch (e: DataIntegrityViolationException) {
            throw conflict("role_already_exists")
        }
        granted.forEach { roleServices.save(RoleService(roleId = role.id, serviceId = it.id)) }
        log.info("role created: roleId={} orgId={} services={}", role.id, orgId, granted.map { it.code })
        return toViews(listOf(role)).single()
    }

    /** 역할의 이름과 서비스 목록을 바꾼다. serviceCodes 가 null 이면 서비스는 그대로 둔다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun updateRole(roleId: Long, name: String?, serviceCodes: Set<String>?): RoleView {
        lockIamAdmins()
        val role = findRole(roleId)
        if (name != null) role.name = name
        if (serviceCodes != null) {
            val granted = resolveServices(findOrg(role.orgId), serviceCodes)
            roleServices.deleteAllByRole(role.id)
            granted.forEach { roleServices.save(RoleService(roleId = role.id, serviceId = it.id)) }
            roleServices.flush()
            ensureIamAdminRemains()
            log.info("role services changed: roleId={} services={}", role.id, granted.map { it.code })
        }
        role.updatedAt = Instant.now()
        return toViews(listOf(role)).single()
    }

    /** 역할을 삭제한다. 구성원 할당도 함께 해제된다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun deleteRole(roleId: Long) {
        lockIamAdmins()
        val role = findRole(roleId)
        memberRoles.deleteAllByRole(role.id)
        roleServices.deleteAllByRole(role.id)
        roles.delete(role)
        roles.flush()
        ensureIamAdminRemains()
        log.info("role deleted: roleId={} orgId={}", role.id, role.orgId)
    }

    // ---------- 구성원 역할 할당 ----------

    @Transactional(readOnly = true)
    fun listMemberRoles(memberId: UUID): List<RoleView> {
        findMember(memberId)
        return toViews(roles.findAllById(memberRoles.findByMemberId(memberId).map { it.roleId }).sortedBy { it.code })
    }

    @Transactional
    fun assignRole(memberId: UUID, roleId: Long, assignedBy: UUID): RoleView {
        val member = findMember(memberId)
        val role = findRole(roleId)
        if (member.status != "ACTIVE") throw conflict("member_not_active")
        if (member.orgId != role.orgId) throw badRequest("role_not_in_member_org")
        if (memberRoles.findByMemberIdAndRoleId(memberId, roleId) == null) {
            try {
                memberRoles.saveAndFlush(MemberRole(memberId = memberId, roleId = roleId, assignedBy = assignedBy))
            } catch (e: DataIntegrityViolationException) {
                // 동시에 같은 할당 요청이 들어온 경우. 결과는 같으므로 성공으로 본다.
            }
            log.info("role assigned: memberId={} roleId={} by={}", memberId, roleId, assignedBy)
        }
        return toViews(listOf(role)).single()
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun revokeRole(memberId: UUID, roleId: Long) {
        lockIamAdmins()
        val assignment = memberRoles.findByMemberIdAndRoleId(memberId, roleId) ?: throw notFound("member_role_not_found")
        memberRoles.delete(assignment)
        memberRoles.flush()
        ensureIamAdminRemains()
        log.info("role revoked: memberId={} roleId={}", memberId, roleId)
    }

    // ---------- 내부 ----------

    /**
     * 역할에 넣을 서비스를 확인한다.
     * - 존재하고 활성인 서비스만 넣을 수 있다.
     * - internal_only 서비스(IAM 등)는 운영 조직(SYSTEM)의 역할에만 넣을 수 있다.
     * - 고객 조직의 역할에는 조직의 활성 계약 플랜에 포함된 서비스만 넣을 수 있다 (계약한 범위 안에서 위임).
     */
    private fun resolveServices(org: Organization, codes: Set<String>): List<AppService> {
        if (codes.isEmpty()) return emptyList()
        val found = services.findByCodeIn(codes)
        if (found.size != codes.size || found.any { it.status != "ACTIVE" }) throw badRequest("unknown_service")
        if (org.kind == OrganizationKind.SYSTEM) return found
        if (found.any { it.internalOnly }) throw badRequest("internal_service")
        val contracted = services.findContractedServiceIds(org.id.toString()).map { it.toLong() }.toSet()
        if (found.any { it.id !in contracted }) throw badRequest("service_not_contracted")
        return found
    }

    /**
     * IAM 권한을 줄일 수 있는 변경(역할 수정·삭제, 할당 해제)을 직렬화한다.
     * IAM 서비스 행을 FOR UPDATE 로 잠가, 동시에 두 관리자의 권한을 해제해도 마지막 관리자 검사가 서로의 변경을 보게 한다.
     * 호출하는 트랜잭션은 READ COMMITTED 여야 한다. REPEATABLE READ 에서는 잠금을 기다린 뒤에도
     * 트랜잭션 시작 시점의 스냅샷으로 COUNT 해서 상대가 커밋한 해제를 보지 못한다.
     */
    private fun lockIamAdmins() {
        services.lockByCode(AccessCodes.IAM_SERVICE)
    }

    /** IAM 권한을 가진 사용자가 한 명도 남지 않게 되는 변경은 거부한다 (트랜잭션 롤백). 먼저 lockIamAdmins() 로 잠가야 한다. */
    private fun ensureIamAdminRemains() {
        if (services.countUsersGranted(AccessCodes.IAM_SERVICE) == 0L) throw conflict("last_iam_admin")
    }

    private fun toViews(list: List<Role>): List<RoleView> {
        if (list.isEmpty()) return emptyList()
        val codeById = services.findAll().associate { it.id to it.code }
        val byRole = roleServices.findByRoleIdIn(list.map { it.id }).groupBy { it.roleId }
        return list.map { r ->
            RoleView(r.id, r.orgId, r.code, r.name, byRole[r.id].orEmpty().map { codeById.getValue(it.serviceId) }.sorted())
        }
    }

    private fun findService(code: String) = services.findByCode(code) ?: throw notFound("service_not_found")
    private fun findOrg(id: UUID) = orgs.findById(id).orElseThrow { notFound("organization_not_found") }
    private fun findRole(id: Long) = roles.findById(id).orElseThrow { notFound("role_not_found") }
    private fun findMember(id: UUID) = members.findById(id).orElseThrow { notFound("member_not_found") }

    private fun notFound(code: String) = ApiException(HttpStatus.NOT_FOUND, code)
    private fun conflict(code: String) = ApiException(HttpStatus.CONFLICT, code)
    private fun badRequest(code: String) = ApiException(HttpStatus.BAD_REQUEST, code)
}
