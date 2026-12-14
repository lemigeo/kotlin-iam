package com.lemigeo.iam.service

import com.lemigeo.iam.config.IamProperties
import com.lemigeo.iam.domain.OrganizationInvitation
import com.lemigeo.iam.domain.OrganizationMember
import com.lemigeo.iam.domain.User
import com.lemigeo.iam.mail.MailDispatcher
import com.lemigeo.iam.mail.MailService
import com.lemigeo.iam.repo.OrganizationInvitationRepository
import com.lemigeo.iam.repo.OrganizationMemberRepository
import com.lemigeo.iam.repo.OrganizationRepository
import com.lemigeo.iam.repo.UserRepository
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class InvitationView(
    val id: Long,
    val orgId: UUID,
    val email: String,
    val role: String,
    /** PENDING | ACCEPTED | REVOKED | EXPIRED */
    val status: String,
    val invitedBy: UUID,
    val createdAt: Instant,
    val expiresAt: Instant,
)

/** 초대 링크를 열었을 때 화면에 보여줄 정보. 계정이 없으면 수락할 때 비밀번호를 정해야 한다. */
data class InvitationPreview(val organization: String, val email: String, val role: String, val accountExists: Boolean)

data class InvitationAccepted(val orgId: UUID, val organization: String, val userCreated: Boolean)

/**
 * 조직 초대. 초대받은 사람이 메일 링크로 수락하면 구성원이 된다.
 * - 링크 토큰은 256비트 랜덤 값이고 DB 에는 해시만 저장한다. 1회용이며 유효 기간이 있다.
 * - 같은 조직·이메일로 다시 초대하면 이전 링크는 무효가 된다.
 * - 계정이 없으면 수락할 때 비밀번호로 만든다. 링크가 메일함 소유를 증명하므로 이메일 인증은 완료로 처리한다.
 * - 계정이 이미 있으면 비밀번호를 받지 않는다 (링크만으로 남의 비밀번호를 바꿀 수 없게). 이미 있는 계정의
 *   이메일 인증 상태도 바꾸지 않는다 (남이 미리 만들어 둔 미인증 계정을 인증된 것으로 만들지 않기 위해).
 */
@Service
class InvitationService(
    private val invitations: OrganizationInvitationRepository,
    private val orgs: OrganizationRepository,
    private val members: OrganizationMemberRepository,
    private val users: UserRepository,
    private val encoder: PasswordEncoder,
    private val props: IamProperties,
    private val mail: MailService,
    private val dispatcher: MailDispatcher,
) {
    private val log = LoggerFactory.getLogger(InvitationService::class.java)
    private val random = SecureRandom()

    private companion object {
        val MEMBER_ROLES = setOf("OWNER", "ADMIN", "MEMBER")
        const val BCRYPT_MAX_BYTES = 72
        const val PASSWORD_MIN_LENGTH = 10
    }

    @Transactional
    fun invite(ctx: OrgContext, email: String, role: String): InvitationView {
        if (role !in MEMBER_ROLES) throw badRequest("invalid_request")
        if (role == "OWNER" && !ctx.canGrantOwner) throw ApiException(HttpStatus.FORBIDDEN, "forbidden")
        if (ctx.org.status != "ACTIVE") throw conflict("organization_not_active")

        val normalized = email.trim().lowercase()
        val existing = users.findByEmail(normalized)?.let { members.findByOrgIdAndUserId(ctx.org.id, it.id) }
        if (existing != null && existing.status == "ACTIVE") throw conflict("member_already_exists")

        val now = Instant.now()
        invitations.revokePending(ctx.org.id, normalized, now)
        val raw = randomToken(random)
        val invitation = invitations.save(
            OrganizationInvitation(
                orgId = ctx.org.id,
                email = normalized,
                role = role,
                tokenHash = sha256Hex(raw),
                invitedBy = ctx.userId,
                expiresAt = now.plus(Duration.ofDays(props.token.invitationTtlDays)),
            ),
        )
        val link = props.mail.inviteUrlTemplate.replace("{token}", raw)
        val orgName = ctx.org.name
        sendAfterCommit { mail.sendInvitationEmail(normalized, orgName, link) }
        log.info("invitation created: orgId={} invitationId={} by={}", ctx.org.id, invitation.id, ctx.userId)
        return view(invitation, now)
    }

    @Transactional(readOnly = true)
    fun list(orgId: UUID): List<InvitationView> {
        val now = Instant.now()
        return invitations.findByOrgIdOrderByCreatedAtDesc(orgId).map { view(it, now) }
    }

    @Transactional
    fun revoke(orgId: UUID, invitationId: Long) {
        val invitation = invitations.findById(invitationId).orElse(null)?.takeIf { it.orgId == orgId }
            ?: throw ApiException(HttpStatus.NOT_FOUND, "invitation_not_found")
        if (invitation.acceptedAt != null) throw conflict("invitation_already_accepted")
        if (invitation.revokedAt == null) invitation.revokedAt = Instant.now()
        log.info("invitation revoked: orgId={} invitationId={}", orgId, invitationId)
    }

    /** 토큰이 틀렸는지, 만료인지, 이미 썼는지는 구분하지 않고 같은 오류를 던진다. */
    @Transactional(readOnly = true)
    fun preview(rawToken: String): InvitationPreview {
        val invitation = usable(rawToken)
        val org = orgs.findById(invitation.orgId).orElseThrow { invalidToken() }
        return InvitationPreview(org.name, invitation.email, invitation.role, users.existsByEmail(invitation.email))
    }

    @Transactional
    fun accept(rawToken: String, password: String?): InvitationAccepted {
        val invitation = usable(rawToken)
        // 같은 링크를 동시에 열어도 한 번만 성공한다. 아래에서 실패하면 트랜잭션이 롤백되어 링크는 그대로 남는다.
        if (invitations.markAccepted(invitation.id, Instant.now()) == 0) throw invalidToken()

        val org = orgs.findById(invitation.orgId).orElseThrow { invalidToken() }
        if (org.status != "ACTIVE") throw conflict("organization_not_active")

        var userCreated = false
        val user = users.findByEmail(invitation.email)?.also {
            if (password != null) throw badRequest("password_not_allowed")
        } ?: createUser(invitation.email, password).also { userCreated = true }

        val existing = members.findByOrgIdAndUserId(org.id, user.id)
        when {
            existing == null -> try {
                members.saveAndFlush(OrganizationMember(orgId = org.id, userId = user.id, role = invitation.role))
            } catch (e: DataIntegrityViolationException) {
                throw conflict("member_already_exists")
            }
            existing.status == "ACTIVE" -> throw conflict("member_already_exists")
            else -> existing.apply {
                role = invitation.role
                status = "ACTIVE"
                removedAt = null
            }
        }
        log.info("invitation accepted: orgId={} invitationId={} userId={} userCreated={}", org.id, invitation.id, user.id, userCreated)
        return InvitationAccepted(org.id, org.name, userCreated)
    }

    private fun createUser(email: String, password: String?): User {
        if (password == null) throw badRequest("password_required")
        if (password.length < PASSWORD_MIN_LENGTH || password.toByteArray().size > BCRYPT_MAX_BYTES) throw badRequest("invalid_request")
        return try {
            users.saveAndFlush(User(email = email, passwordHash = encoder.encode(password)!!, emailVerified = true))
        } catch (e: DataIntegrityViolationException) {
            throw conflict("email_already_registered") // 동시 가입
        }
    }

    private fun usable(rawToken: String): OrganizationInvitation {
        val invitation = invitations.findByTokenHash(sha256Hex(rawToken)) ?: throw invalidToken()
        if (invitation.acceptedAt != null || invitation.revokedAt != null || invitation.expiresAt.isBefore(Instant.now())) {
            throw invalidToken()
        }
        return invitation
    }

    private fun view(i: OrganizationInvitation, now: Instant) = InvitationView(
        id = i.id,
        orgId = i.orgId,
        email = i.email,
        role = i.role,
        status = when {
            i.acceptedAt != null -> "ACCEPTED"
            i.revokedAt != null -> "REVOKED"
            i.expiresAt.isBefore(now) -> "EXPIRED"
            else -> "PENDING"
        },
        invitedBy = i.invitedBy,
        createdAt = i.createdAt,
        expiresAt = i.expiresAt,
    )

    /** 트랜잭션이 커밋된 뒤에 메일을 보낸다. 롤백되면 보내지 않는다. */
    private fun sendAfterCommit(task: () -> Unit) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() {
                    dispatcher.dispatch(task)
                }
            })
        } else {
            dispatcher.dispatch(task)
        }
    }

    private fun invalidToken() = badRequest("invalid_token")
    private fun badRequest(code: String) = ApiException(HttpStatus.BAD_REQUEST, code)
    private fun conflict(code: String) = ApiException(HttpStatus.CONFLICT, code)
}
