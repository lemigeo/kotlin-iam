package com.lemigeo.iam.security

import com.lemigeo.iam.domain.AccessCodes
import com.lemigeo.iam.domain.User
import com.lemigeo.iam.repo.AppServiceRepository
import com.lemigeo.iam.repo.UserRepository
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import java.time.temporal.ChronoUnit
import java.util.UUID

data class AuthPrincipal(val id: UUID, val email: String)

/**
 * Bearer access token 을 검증하고 인증 정보를 설정한다.
 * 사용자 상태는 요청마다 DB 에서 확인하므로 비활성화가 이미 발급된 access token 에도 즉시 반영된다.
 * 검증 항목: 서명·만료·발급자·토큰 종류, 사용자 존재, 활성화, 이메일 인증, 토큰 발급 시각(전체 로그아웃·비밀번호 재설정 이후 발급분만 허용).
 * 계정 잠금(lockedUntil)은 로그인만 막는다. 다른 사람이 틀린 비밀번호를 반복해 정상 세션을 끊을 수 없게 하기 위해서다.
 * 역할로 받은 서비스 권한(SERVICE_<code>)도 요청마다 조회하므로 역할 변경이 토큰 만료를 기다리지 않고 반영된다.
 */
class JwtAuthFilter(
    private val jwt: JwtService,
    private val users: UserRepository,
    private val services: AppServiceRepository,
) : OncePerRequestFilter() {

    override fun doFilterInternal(req: HttpServletRequest, res: HttpServletResponse, chain: FilterChain) {
        val header = req.getHeader("Authorization")
        if (header != null && header.startsWith("Bearer ")) {
            val claims = jwt.parse(header.substring(7).trim())
            val user = claims?.let { users.findById(it.userId).orElse(null) }
            if (claims != null && user != null && isValid(user, claims)) {
                val authorities = services.findGrantedServiceCodes(user.id.toString())
                    .map { SimpleGrantedAuthority(AccessCodes.authority(it)) }
                SecurityContextHolder.getContext().authentication =
                    UsernamePasswordAuthenticationToken(AuthPrincipal(user.id, user.email), null, authorities)
            }
        }
        chain.doFilter(req, res)
    }

    private fun isValid(user: User, claims: AccessClaims): Boolean {
        if (!user.enabled || !user.emailVerified) return false
        // iat 가 초 단위라서 폐기 시각도 초 단위로 맞춘다. 같은 초에 발급된 토큰은 허용한다 (폐기 직후 새로 로그인한 경우)
        val cutoff = user.tokensValidAfter?.truncatedTo(ChronoUnit.SECONDS)
        return cutoff == null || !claims.issuedAt.isBefore(cutoff)
    }
}
