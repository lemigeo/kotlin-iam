package com.lemigeo.iam.repo

import com.lemigeo.iam.domain.*
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.UUID

/** 사용자에게 실제로 부여된 서비스를 찾는 공통 조건 (활성 구성원, 활성 조직, 활성 서비스, 같은 조직의 역할).
 *  internal_only 서비스는 운영 조직(SYSTEM)의 역할로 받은 경우에만 인정한다. */
private const val GRANT_JOINS = """
    FROM member_roles mr
    JOIN organization_members m ON m.id = mr.member_id
    JOIN organizations o ON o.id = m.org_id
    JOIN roles r ON r.id = mr.role_id AND r.org_id = m.org_id
    JOIN role_services rs ON rs.role_id = r.id
    JOIN services s ON s.id = rs.service_id
    JOIN users u ON u.id = m.user_id
    WHERE m.status = 'ACTIVE' AND o.status = 'ACTIVE' AND s.status = 'ACTIVE' AND u.enabled = TRUE
      AND (s.internal_only = FALSE OR o.kind = 'SYSTEM')
"""

interface AppServiceRepository : JpaRepository<AppService, Long> {
    fun findByCode(code: String): AppService?

    /** 서비스 행을 SELECT ... FOR UPDATE 로 잠근다. IAM 관리자 권한 변경을 직렬화하는 데 쓴다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from AppService s where s.code = :code")
    fun lockByCode(@Param("code") code: String): AppService?

    fun findByCodeIn(codes: Collection<String>): List<AppService>
    fun findAllByOrderByCodeAsc(): List<AppService>

    /** 사용자가 역할로 받은 서비스 코드 목록 */
    @Query(nativeQuery = true, value = "SELECT DISTINCT s.code $GRANT_JOINS AND m.user_id = :userId")
    fun findGrantedServiceCodes(@Param("userId") userId: String): List<String>

    /** 해당 서비스 권한을 가진 사용자 수 (마지막 IAM 관리자 보호에 사용) */
    @Query(nativeQuery = true, value = "SELECT COUNT(DISTINCT m.user_id) $GRANT_JOINS AND s.code = :code")
    fun countUsersGranted(@Param("code") code: String): Long

    /** 조직의 활성 계약 플랜에 포함된 서비스 id */
    @Query(
        nativeQuery = true,
        value = """
            SELECT DISTINCT ps.service_id
            FROM contracts c
            JOIN contract_plans cp ON cp.contract_id = c.id
            JOIN plan_services ps ON ps.plan_id = cp.plan_id
            WHERE c.org_id = :orgId AND c.status = 'ACTIVE' AND cp.status = 'ACTIVE'
        """,
    )
    fun findContractedServiceIds(@Param("orgId") orgId: String): List<Number>
}

interface PlanRepository : JpaRepository<Plan, Long> {
    fun findByCode(code: String): Plan?
    fun findAllByOrderByCodeAsc(): List<Plan>
}

interface PlanServiceRepository : JpaRepository<PlanService, Long> {
    fun findByPlanIdAndServiceId(planId: Long, serviceId: Long): PlanService?
}

interface OrganizationRepository : JpaRepository<Organization, UUID> {
    fun findFirstByKindOrderByCreatedAtAsc(kind: String): Organization?
    fun findAllByOrderByCreatedAtAsc(): List<Organization>
}

interface OrganizationMemberRepository : JpaRepository<OrganizationMember, UUID> {
    fun findByOrgIdAndUserId(orgId: UUID, userId: UUID): OrganizationMember?
    fun findByOrgIdOrderByJoinedAtAsc(orgId: UUID): List<OrganizationMember>
    fun findByUserIdAndStatus(userId: UUID, status: String): List<OrganizationMember>
}

interface RoleRepository : JpaRepository<Role, Long> {
    fun findByOrgIdAndCode(orgId: UUID, code: String): Role?
    fun findByOrgIdOrderByCodeAsc(orgId: UUID): List<Role>
}

interface RoleServiceRepository : JpaRepository<RoleService, Long> {
    fun findByRoleId(roleId: Long): List<RoleService>
    fun findByRoleIdIn(roleIds: Collection<Long>): List<RoleService>
    fun existsByRoleIdAndServiceId(roleId: Long, serviceId: Long): Boolean

    @Modifying
    @Query("delete from RoleService rs where rs.roleId = :roleId")
    fun deleteAllByRole(@Param("roleId") roleId: Long): Int
}

interface MemberRoleRepository : JpaRepository<MemberRole, Long> {
    fun findByMemberId(memberId: UUID): List<MemberRole>
    fun findByMemberIdAndRoleId(memberId: UUID, roleId: Long): MemberRole?

    @Modifying
    @Query("delete from MemberRole mr where mr.roleId = :roleId")
    fun deleteAllByRole(@Param("roleId") roleId: Long): Int
}
