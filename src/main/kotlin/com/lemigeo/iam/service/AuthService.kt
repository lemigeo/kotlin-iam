package com.lemigeo.iam.service

import com.lemigeo.iam.config.IamProperties
import com.lemigeo.iam.domain.RefreshToken
import com.lemigeo.iam.domain.User
import com.lemigeo.iam.repo.RefreshTokenRepository
import com.lemigeo.iam.repo.UserRepository
import com.lemigeo.iam.security.JwtService
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID

class ApiException(val status: HttpStatus, val code: String) : RuntimeException(code)

data class TokenPair(
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String = "Bearer",
    val expiresIn: Long,
)

@Service
class AuthService(
    private val users: UserRepository,
    private val refreshTokens: RefreshTokenRepository,
    private val encoder: PasswordEncoder,
    private val jwt: JwtService,
    private val props: IamProperties,
    private val accounts: AccountService,
) {
    private val log = LoggerFactory.getLogger(AuthService::class.java)
    private val random = SecureRandom()

    // 존재하지 않는 계정에도 같은 비용의 해시 비교를 해서 응답 시간으로 계정 존재 여부가 드러나지 않게 한다
    private val dummyHash: String by lazy { encoder.encode("dummy-password")!! }

    companion object {
        const val MAX_FAILED_ATTEMPTS = 5
        val LOCK_DURATION: Duration = Duration.ofMinutes(15)
        const val BCRYPT_MAX_BYTES = 72
    }

    @Transactional
    fun register(email: String, password: String): User {
        // BCrypt 는 72바이트를 넘는 부분을 무시하므로 입력 단계에서 거절한다
        if (password.toByteArray().size > BCRYPT_MAX_BYTES) throw ApiException(HttpStatus.BAD_REQUEST, "invalid_request")
        val normalized = normalize(email)
        if (users.existsByEmail(normalized)) throw ApiException(HttpStatus.CONFLICT, "email_already_registered")
        val user = try {
            users.saveAndFlush(User(email = normalized, passwordHash = encoder.encode(password)!!))
        } catch (e: DataIntegrityViolationException) {
            // 동시 가입으로 유니크 제약에 걸린 경우
            throw ApiException(HttpStatus.CONFLICT, "email_already_registered")
        }
        accounts.issueVerification(user)
        return user
    }

    // 실패 횟수 증가가 예외를 던져도 커밋되어야 하므로 noRollbackFor 지정
    @Transactional(noRollbackFor = [ApiException::class])
    fun login(email: String, password: String): TokenPair {
        val invalid = ApiException(HttpStatus.UNAUTHORIZED, "invalid_credentials")
        val user = users.findByEmail(normalize(email))
        if (user == null) {
            encoder.matches(password, dummyHash)
            log.debug("login failed: unknown account")
            throw invalid
        }
        val now = Instant.now()
        if (user.lockedUntil?.isAfter(now) == true) {
            log.debug("login rejected, account locked: userId={}", user.id)
            throw ApiException(HttpStatus.LOCKED, "account_locked")
        }
        if (!encoder.matches(password, user.passwordHash)) {
            user.failedAttempts += 1
            if (user.failedAttempts >= MAX_FAILED_ATTEMPTS) {
                user.lockedUntil = now.plus(LOCK_DURATION)
                user.failedAttempts = 0
                log.warn("account locked after repeated failures: userId={} until={}", user.id, user.lockedUntil)
            } else {
                log.debug("login failed: userId={} attempts={}", user.id, user.failedAttempts)
            }
            throw invalid
        }
        if (!user.enabled) throw invalid
        user.failedAttempts = 0
        user.lockedUntil = null
        // 비밀번호가 맞은 사용자에게만 인증 여부를 알려준다 (계정 존재 여부 노출 방지)
        if (!user.emailVerified) throw ApiException(HttpStatus.FORBIDDEN, "email_not_verified")
        log.info("login success: userId={}", user.id)
        return issue(user, UUID.randomUUID().toString())
    }

    // 재사용 감지 시 family 폐기가 커밋되어야 하므로 noRollbackFor 지정
    @Transactional(noRollbackFor = [ApiException::class])
    fun refresh(rawToken: String): TokenPair {
        val invalid = ApiException(HttpStatus.UNAUTHORIZED, "invalid_refresh_token")
        val stored = refreshTokens.findByTokenHash(hash(rawToken)) ?: throw invalid
        if (stored.revoked) {
            // 이미 회전된 토큰의 재사용 = 탈취 가능성 -> 같은 family 전체 폐기
            log.warn("refresh token reuse detected: userId={} family={}", stored.userId, stored.family)
            refreshTokens.revokeFamily(stored.family)
            throw invalid
        }
        if (stored.expiresAt.isBefore(Instant.now())) throw invalid
        // 동시에 같은 토큰으로 두 번 갱신해도 한 번만 성공한다. 두 번째는 재사용으로 취급한다.
        if (refreshTokens.revokeIfActive(stored.id) == 0) {
            log.warn("concurrent refresh treated as reuse: userId={} family={}", stored.userId, stored.family)
            refreshTokens.revokeFamily(stored.family)
            throw invalid
        }
        val user = users.findById(stored.userId).orElse(null)
        if (user == null || !user.enabled) {
            refreshTokens.revokeFamily(stored.family)
            throw invalid
        }
        log.debug("refresh success: userId={} family={}", user.id, stored.family)
        return issue(user, stored.family)
    }

    /** 제시한 refresh token 의 로그인 계열(family)을 폐기한다. 알 수 없는 토큰이어도 성공으로 응답한다. */
    @Transactional
    fun logout(rawToken: String) {
        refreshTokens.findByTokenHash(hash(rawToken))?.let { refreshTokens.revokeFamily(it.family) }
    }

    /** 모든 기기에서 로그아웃한다. */
    @Transactional
    fun logoutAll(userId: UUID) {
        refreshTokens.revokeAllForUser(userId)
        // refresh token 뿐 아니라 이미 발급된 access token 도 즉시 무효화한다
        users.findById(userId).ifPresent { it.tokensValidAfter = Instant.now() }
    }

    private fun issue(user: User, family: String): TokenPair {
        val raw = ByteArray(32).also { random.nextBytes(it) }
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        refreshTokens.save(
            RefreshToken(
                userId = user.id,
                tokenHash = hash(raw),
                family = family,
                expiresAt = Instant.now().plus(Duration.ofDays(props.jwt.refreshTtlDays)),
            ),
        )
        return TokenPair(
            accessToken = jwt.issueAccessToken(user.id, user.email),
            refreshToken = raw,
            expiresIn = jwt.accessTtl().seconds,
        )
    }

    private fun normalize(email: String) = email.trim().lowercase()

    private fun hash(raw: String): String =
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
}
