package com.lemigeo.iam.service

import com.lemigeo.iam.domain.*
import com.lemigeo.iam.repo.*
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.ExitCodeGenerator
import org.springframework.boot.SpringApplication
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Profile
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import kotlin.system.exitProcess

data class BootstrapResult(
    val userId: UUID,
    val memberId: UUID,
    val orgId: UUID,
    val roleId: Long,
    val userCreated: Boolean,
)

/**
 * 초기 설정: IAM 서비스 생성, 운영 조직 생성, 기본 관리자 계정 생성, 관리자에게 IAM 서비스 권한 부여.
 * 여러 번 실행해도 같은 결과가 된다. 이미 있는 계정의 비밀번호는 바꾸지 않는다.
 */
@Service
class BootstrapService(
    private val users: UserRepository,
    private val services: AppServiceRepository,
    private val orgs: OrganizationRepository,
    private val members: OrganizationMemberRepository,
    private val roles: RoleRepository,
    private val roleServices: RoleServiceRepository,
    private val memberRoles: MemberRoleRepository,
    private val encoder: PasswordEncoder,
) {
    private val log = LoggerFactory.getLogger(BootstrapService::class.java)

    companion object {
        const val SYSTEM_ORG_NAME = "IAM 운영"
        private const val BCRYPT_MAX_BYTES = 72
        private const val PASSWORD_MIN_LENGTH = 10
    }

    @Transactional
    fun execute(adminEmail: String, adminPassword: String?): BootstrapResult {
        val email = adminEmail.trim().lowercase()
        require(Regex("^[^@\\s]+@[^@\\s]+$").matches(email)) { "관리자 이메일 형식이 올바르지 않습니다: $email" }

        // 1. IAM 서비스
        val service = services.findByCode(AccessCodes.IAM_SERVICE)
            ?: services.saveAndFlush(AppService(code = AccessCodes.IAM_SERVICE, name = "IAM", internalOnly = true))
                .also { log.info("bootstrap: IAM service created: serviceId={}", it.id) }
        check(service.internalOnly) { "IAM 서비스가 internal_only 가 아닙니다. services 테이블을 확인하세요." }
        if (service.status != "ACTIVE") service.status = "ACTIVE"

        // 2. 운영 조직
        val org = orgs.findFirstByKindOrderByCreatedAtAsc(OrganizationKind.SYSTEM)
            ?: orgs.saveAndFlush(Organization(name = SYSTEM_ORG_NAME, kind = OrganizationKind.SYSTEM))
                .also { log.info("bootstrap: system organization created: orgId={}", it.id) }

        // 3. 관리자 계정
        var userCreated = false
        val user = users.findByEmail(email) ?: createAdmin(email, adminPassword).also { userCreated = true }
        if (!userCreated && adminPassword != null) {
            log.warn("bootstrap: account already exists, password was NOT changed: userId={}", user.id)
        }
        check(user.enabled) { "관리자 계정이 비활성화되어 있습니다: userId=${user.id}" }

        // 4. 운영 조직 구성원
        val member = members.findByOrgIdAndUserId(org.id, user.id)
            ?: members.saveAndFlush(OrganizationMember(orgId = org.id, userId = user.id, role = "OWNER"))
        if (member.status != "ACTIVE") {
            member.status = "ACTIVE"
            member.removedAt = null
        }

        // 5. IAM 관리자 역할과 할당
        val role = roles.findByOrgIdAndCode(org.id, AccessCodes.IAM_ADMIN_ROLE)
            ?: roles.saveAndFlush(Role(orgId = org.id, code = AccessCodes.IAM_ADMIN_ROLE, name = "IAM 관리자"))
        if (!roleServices.existsByRoleIdAndServiceId(role.id, service.id)) {
            roleServices.save(RoleService(roleId = role.id, serviceId = service.id))
        }
        if (memberRoles.findByMemberIdAndRoleId(member.id, role.id) == null) {
            memberRoles.save(MemberRole(memberId = member.id, roleId = role.id, assignedBy = null))
        }

        log.info(
            "bootstrap completed: userId={} userCreated={} orgId={} memberId={} roleId={}",
            user.id, userCreated, org.id, member.id, role.id,
        )
        return BootstrapResult(user.id, member.id, org.id, role.id, userCreated)
    }

    private fun createAdmin(email: String, password: String?): User {
        requireNotNull(password) { "새 관리자 계정을 만들려면 IAM_ADMIN_PASSWORD 를 지정해야 합니다." }
        require(password.length >= PASSWORD_MIN_LENGTH && password.toByteArray().size <= BCRYPT_MAX_BYTES) {
            "IAM_ADMIN_PASSWORD 는 10자 이상, 72바이트 이하여야 합니다."
        }
        // 초기화 스크립트로 만드는 계정은 메일 인증 없이 바로 로그인할 수 있게 한다
        return users.saveAndFlush(User(email = email, passwordHash = encoder.encode(password)!!, emailVerified = true))
            .also { log.info("bootstrap: admin account created: userId={}", it.id) }
    }
}

/**
 * bootstrap 프로필로 실행하면 초기 설정을 하고 종료한다. (scripts/bootstrap.sh)
 * 웹 서버는 띄우지 않는다 (application-bootstrap.yml).
 */
@Component
@Profile("bootstrap")
class BootstrapRunner(
    private val bootstrap: BootstrapService,
    private val ctx: ApplicationContext,
    @Value("\${IAM_ADMIN_EMAIL:admin@iam.local}") private val adminEmail: String,
    @Value("\${IAM_ADMIN_PASSWORD:}") private val adminPassword: String,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(BootstrapRunner::class.java)

    override fun run(args: ApplicationArguments) {
        val code = try {
            val r = bootstrap.execute(adminEmail, adminPassword.ifEmpty { null })
            log.info(
                "IAM 초기 설정 완료: admin={} ({}), 운영 조직={}",
                adminEmail.trim().lowercase(), if (r.userCreated) "새로 생성" else "기존 계정", r.orgId,
            )
            0
        } catch (e: Exception) {
            log.error("IAM 초기 설정 실패: {}", e.message)
            1
        }
        exitProcess(SpringApplication.exit(ctx, ExitCodeGenerator { code }))
    }
}
