package com.lemigeo.iam.security

import com.lemigeo.iam.domain.AccessCodes
import com.lemigeo.iam.repo.AppServiceRepository
import com.lemigeo.iam.repo.UserRepository
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter
import java.util.UUID

data class AuthPrincipal(val id: UUID, val email: String)

/**
 * Bearer access token 을 검증하고 인증 정보를 설정한다.
 * 사용자 상태는 요청마다 DB 에서 확인하므로 비활성화가 이미 발급된 access token 에도 즉시 반영된다.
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
            val userId = jwt.parseUserId(header.substring(7).trim())
            val user = userId?.let { users.findById(it).orElse(null) }
            if (user != null && user.enabled) {
                val authorities = services.findGrantedServiceCodes(user.id.toString())
                    .map { SimpleGrantedAuthority(AccessCodes.authority(it)) }
                SecurityContextHolder.getContext().authentication =
                    UsernamePasswordAuthenticationToken(AuthPrincipal(user.id, user.email), null, authorities)
            }
        }
        chain.doFilter(req, res)
    }
}
