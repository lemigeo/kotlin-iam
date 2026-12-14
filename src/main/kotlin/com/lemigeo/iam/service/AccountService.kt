package com.lemigeo.iam.service

import com.lemigeo.iam.config.IamProperties
import com.lemigeo.iam.domain.EmailToken
import com.lemigeo.iam.domain.EmailTokenPurpose
import com.lemigeo.iam.domain.User
import com.lemigeo.iam.mail.MailDispatcher
import com.lemigeo.iam.mail.MailService
import com.lemigeo.iam.repo.EmailTokenRepository
import com.lemigeo.iam.repo.RefreshTokenRepository
import com.lemigeo.iam.repo.UserRepository
import org.slf4j.LoggerFactory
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

/** 이메일 인증과 비밀번호 재설정 */
@Service
class AccountService(
    private val users: UserRepository,
    private val emailTokens: EmailTokenRepository,
    private val refreshTokens: RefreshTokenRepository,
    private val encoder: PasswordEncoder,
    private val props: IamProperties,
    private val mail: MailService,
    private val dispatcher: MailDispatcher,
) {
    private val log = LoggerFactory.getLogger(AccountService::class.java)
    private val random = SecureRandom()

    private companion object {
        const val BCRYPT_MAX_BYTES = 72
    }

    // ---------- 이메일 인증 ----------

    /** 인증 메일을 발송한다. 가입 트랜잭션에 참여하며, 메일은 커밋 이후에 발송된다. */
    @Transactional
    fun issueVerification(user: User) {
        val raw = issueToken(user.id, EmailTokenPurpose.VERIFY_EMAIL, Duration.ofHours(props.token.verifyEmailTtlHours))
        val link = link(props.mail.verifyUrlTemplate, raw)
        sendAfterCommit { mail.sendVerificationEmail(user.email, link) }
    }

    /** 존재하지 않는 계정, 이미 인증된 계정, 대기 시간 중인 경우에도 같은 응답을 위해 조용히 반환한다. */
    @Transactional
    fun resendVerification(email: String) {
        val user = users.findByEmail(normalize(email)) ?: return
        if (user.emailVerified || !user.enabled) return
        if (inCooldown(user.id, EmailTokenPurpose.VERIFY_EMAIL)) return
        issueVerification(user)
    }

    @Transactional
    fun verifyEmail(rawToken: String) {
        val token = consume(rawToken, EmailTokenPurpose.VERIFY_EMAIL)
        val user = users.findById(token.userId).orElseThrow { invalidToken() }
        user.emailVerified = true
        log.info("email verified: userId={}", user.id)
    }

    // ---------- 비밀번호 재설정 ----------

    /** 계정 존재 여부와 관계없이 같은 응답을 위해 조용히 반환한다. */
    @Transactional
    fun forgotPassword(email: String) {
        val user = users.findByEmail(normalize(email)) ?: return
        if (!user.enabled) return
        if (inCooldown(user.id, EmailTokenPurpose.RESET_PASSWORD)) return
        val raw = issueToken(user.id, EmailTokenPurpose.RESET_PASSWORD, Duration.ofMinutes(props.token.resetPasswordTtlMinutes))
        val link = link(props.mail.resetUrlTemplate, raw)
        log.info("password reset requested: userId={}", user.id)
        sendAfterCommit { mail.sendPasswordResetEmail(user.email, link) }
    }

    /**
     * 재설정 링크로 비밀번호를 바꾼다. 성공하면 모든 기기의 refresh token 을 폐기하고 잠금을 해제한다.
     * 메일 링크 소유가 확인되었으므로 이메일도 인증된 것으로 처리한다.
     */
    @Transactional
    fun resetPassword(rawToken: String, newPassword: String) {
        if (newPassword.toByteArray().size > BCRYPT_MAX_BYTES) throw ApiException(HttpStatus.BAD_REQUEST, "invalid_request")
        val token = consume(rawToken, EmailTokenPurpose.RESET_PASSWORD)
        val user = users.findById(token.userId).orElseThrow { invalidToken() }
        user.passwordHash = encoder.encode(newPassword)!!
        user.failedAttempts = 0
        user.lockedUntil = null
        user.emailVerified = true
        refreshTokens.revokeAllForUser(user.id)
        user.tokensValidAfter = Instant.now() // 이전 비밀번호로 발급된 access token 도 거부
        emailTokens.invalidateAll(user.id, EmailTokenPurpose.RESET_PASSWORD.name, Instant.now())
        log.info("password reset completed: userId={}", user.id)
    }

    // ---------- 내부 ----------

    private fun issueToken(userId: UUID, purpose: EmailTokenPurpose, ttl: Duration): String {
        val now = Instant.now()
        emailTokens.invalidateAll(userId, purpose.name, now) // 이전 링크는 새 링크가 발급되면 무효
        val raw = randomToken(random)
        emailTokens.save(EmailToken(userId = userId, purpose = purpose.name, tokenHash = sha256Hex(raw), expiresAt = now.plus(ttl)))
        return raw
    }

    /** 토큰을 검증하고 1회용으로 소비한다. 실패 사유는 구분하지 않고 같은 오류를 던진다. */
    private fun consume(rawToken: String, purpose: EmailTokenPurpose): EmailToken {
        val now = Instant.now()
        val token = emailTokens.findByTokenHash(sha256Hex(rawToken)) ?: throw invalidToken()
        if (token.purpose != purpose.name || token.usedAt != null || token.expiresAt.isBefore(now)) throw invalidToken()
        // 같은 토큰으로 동시에 요청해도 한 번만 성공한다
        if (emailTokens.markUsed(token.id, now) == 0) throw invalidToken()
        return token
    }

    private fun inCooldown(userId: UUID, purpose: EmailTokenPurpose): Boolean {
        val last = emailTokens.lastCreatedAt(userId, purpose.name) ?: return false
        return last.plusSeconds(props.token.resendCooldownSeconds).isAfter(Instant.now())
    }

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

    private fun link(template: String, token: String) = template.replace("{token}", token)

    private fun normalize(email: String) = email.trim().lowercase()

    private fun invalidToken() = ApiException(HttpStatus.BAD_REQUEST, "invalid_token")
}
