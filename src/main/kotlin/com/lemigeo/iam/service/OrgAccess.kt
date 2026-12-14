package com.lemigeo.iam.service

import com.lemigeo.iam.domain.AccessCodes
import com.lemigeo.iam.domain.Organization
import com.lemigeo.iam.domain.OrganizationKind
import com.lemigeo.iam.repo.OrganizationMemberRepository
import com.lemigeo.iam.repo.OrganizationRepository
import com.lemigeo.iam.security.AuthPrincipal
import org.springframework.http.HttpStatus
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** 호출자가 조직 안에서 가진 권한 */
data class OrgContext(
    val org: Organization,
    val userId: UUID,
    /** IAM 서비스 권한(운영자)이 있는지 */
    val iam: Boolean,
    /** 호출자의 조직 역할(OWNER | ADMIN | MEMBER). 구성원이 아니면 null */
    val orgRole: String?,
) {
    /** OWNER 는 OWNER 이거나 운영자만 지정할 수 있다 */
    val canGrantOwner: Boolean get() = iam || orgRole == "OWNER"
}

data class MyOrganizationView(
    val id: UUID,
    val name: String,
    val kind: String,
    val status: String,
    /** 호출자의 조직 역할 */
    val role: String,
    val joinedAt: Instant,
)

/**
 * 조직 단위 API(/api/orgs/{orgId}/...)의 권한 검사.
 * - 조직의 활성 구성원 중 OWNER, ADMIN 이거나 IAM 서비스 권한이 있는 운영자만 통과한다.
 * - 운영 조직(SYSTEM)은 IAM 서비스 권한자만 다룬다. 운영 조직의 ADMIN 이 내부 서비스 권한을 가진 역할을 만들어
 *   스스로 권한을 키우는 일을 막기 위해서다.
 * - 조직이 없거나 구성원이 아니면 존재 여부를 알 수 없도록 같은 403 을 돌려준다 (운영자에게만 404).
 */
@Component
class OrgAccess(
    private val orgs: OrganizationRepository,
    private val members: OrganizationMemberRepository,
) {
    fun requireAdmin(orgId: UUID): OrgContext {
        val auth = SecurityContextHolder.getContext().authentication ?: throw ApiException(HttpStatus.UNAUTHORIZED, "unauthorized")
        val principal = auth.principal as? AuthPrincipal ?: throw ApiException(HttpStatus.UNAUTHORIZED, "unauthorized")
        val iam = auth.authorities.any { it.authority == AccessCodes.authority(AccessCodes.IAM_SERVICE) }
        val org = orgs.findById(orgId).orElse(null)
            ?: throw if (iam) ApiException(HttpStatus.NOT_FOUND, "organization_not_found") else forbidden()
        val member = members.findByOrgIdAndUserId(orgId, principal.id)?.takeIf { it.status == "ACTIVE" }
        val admin = member != null && member.role in ADMIN_ROLES
        if (!iam && !admin) throw forbidden()
        if (org.kind == OrganizationKind.SYSTEM && !iam) throw forbidden()
        return OrgContext(org, principal.id, iam, member?.role)
    }

    /** 호출자가 속한 활성 조직 목록 */
    @Transactional(readOnly = true)
    fun myOrganizations(userId: UUID): List<MyOrganizationView> {
        val mine = members.findByUserIdAndStatus(userId, "ACTIVE")
        val byId = orgs.findAllById(mine.map { it.orgId }).associateBy { it.id }
        return mine.mapNotNull { m ->
            byId[m.orgId]?.let { MyOrganizationView(it.id, it.name, it.kind, it.status, m.role, m.joinedAt) }
        }.sortedBy { it.name }
    }

    private fun forbidden() = ApiException(HttpStatus.FORBIDDEN, "forbidden")

    private companion object {
        val ADMIN_ROLES = setOf("OWNER", "ADMIN")
    }
}
