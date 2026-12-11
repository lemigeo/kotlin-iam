package com.lemigeo.iam.service

import com.lemigeo.iam.domain.Organization
import com.lemigeo.iam.domain.OrganizationKind
import com.lemigeo.iam.domain.OrganizationMember
import com.lemigeo.iam.domain.User
import com.lemigeo.iam.repo.OrganizationMemberRepository
import com.lemigeo.iam.repo.OrganizationRepository
import com.lemigeo.iam.repo.UserRepository
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

data class MemberView(
    val id: UUID,
    val orgId: UUID,
    val userId: UUID,
    val email: String,
    val role: String,
    val status: String,
    val joinedAt: Instant,
    /** 이번 요청으로 계정을 새로 만들었는지 (생성 응답에서만 의미 있음) */
    val userCreated: Boolean = false,
)

/** 조직과 조직 구성원 관리. 호출 권한(SERVICE_IAM)은 SecurityConfig 에서 검사한다. */
@Service
class OrganizationAdminService(
    private val orgs: OrganizationRepository,
    private val members: OrganizationMemberRepository,
    private val users: UserRepository,
    private val encoder: PasswordEncoder,
    private val accounts: AccountService,
) {
    private val log = LoggerFactory.getLogger(OrganizationAdminService::class.java)

    private companion object {
        val MEMBER_ROLES = setOf("OWNER", "ADMIN", "MEMBER")
        const val BCRYPT_MAX_BYTES = 72
    }

    // ---------- 조직 ----------

    @Transactional(readOnly = true)
    fun listOrganizations(): List<Organization> = orgs.findAllByOrderByCreatedAtAsc()

    @Transactional(readOnly = true)
    fun getOrganization(orgId: UUID): Organization = findOrg(orgId)

    /** 고객 조직을 만든다. 운영 조직(SYSTEM)은 초기 설정 스크립트로만 만든다. */
    @Transactional
    fun createOrganization(name: String): Organization {
        val org = orgs.save(Organization(name = name, kind = OrganizationKind.CUSTOMER))
        log.info("organization created: orgId={}", org.id)
        return org
    }

    // ---------- 구성원 ----------

    @Transactional(readOnly = true)
    fun listMembers(orgId: UUID): List<MemberView> {
        findOrg(orgId)
        val list = members.findByOrgIdOrderByJoinedAtAsc(orgId)
        val emailById = users.findAllById(list.map { it.userId }).associate { it.id to it.email }
        return list.map { view(it, emailById.getValue(it.userId)) }
    }

    /**
     * 조직에 구성원을 추가한다.
     * - 이메일로 계정을 찾는다. 계정이 없으면 password 로 새로 만들고 인증 메일을 보낸다 (인증 전에는 로그인 불가).
     * - 계정이 이미 있으면 그 계정을 구성원으로 연결하며 password 는 받지 않는다 (400 password_not_allowed).
     * - 이미 활성 구성원이면 409 member_already_exists, 제거(REMOVED)된 구성원이면 같은 행을 다시 활성화한다.
     */
    @Transactional
    fun createMember(orgId: UUID, email: String, role: String, password: String?): MemberView {
        if (role !in MEMBER_ROLES) throw badRequest("invalid_request")
        val org = findOrg(orgId)
        if (org.status != "ACTIVE") throw conflict("organization_not_active")

        val normalized = email.trim().lowercase()
        var userCreated = false
        val user = users.findByEmail(normalized)?.also {
            if (password != null) throw badRequest("password_not_allowed")
        } ?: createUser(normalized, password).also { userCreated = true }

        val existing = members.findByOrgIdAndUserId(orgId, user.id)
        val member = when {
            existing == null -> try {
                members.saveAndFlush(OrganizationMember(orgId = orgId, userId = user.id, role = role))
            } catch (e: DataIntegrityViolationException) {
                throw conflict("member_already_exists") // 같은 요청이 동시에 들어온 경우
            }
            existing.status == "ACTIVE" -> throw conflict("member_already_exists")
            else -> existing.apply {
                this.role = role
                status = "ACTIVE"
                removedAt = null
            }
        }
        log.info("member added: orgId={} memberId={} userId={} userCreated={}", orgId, member.id, user.id, userCreated)
        return view(member, user.email, userCreated)
    }

    private fun createUser(email: String, password: String?): User {
        if (password == null) throw badRequest("password_required")
        if (password.toByteArray().size > BCRYPT_MAX_BYTES) throw badRequest("invalid_request")
        val user = try {
            users.saveAndFlush(User(email = email, passwordHash = encoder.encode(password)!!))
        } catch (e: DataIntegrityViolationException) {
            throw conflict("email_already_registered") // 동시 가입
        }
        accounts.issueVerification(user) // 가입과 같이 인증 메일 발송 (커밋 후)
        return user
    }

    private fun view(m: OrganizationMember, email: String, userCreated: Boolean = false) =
        MemberView(m.id, m.orgId, m.userId, email, m.role, m.status, m.joinedAt, userCreated)

    private fun findOrg(id: UUID) = orgs.findById(id).orElseThrow { ApiException(HttpStatus.NOT_FOUND, "organization_not_found") }
    private fun conflict(code: String) = ApiException(HttpStatus.CONFLICT, code)
    private fun badRequest(code: String) = ApiException(HttpStatus.BAD_REQUEST, code)
}
