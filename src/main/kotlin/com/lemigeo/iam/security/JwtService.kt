package com.lemigeo.iam.security

import com.lemigeo.iam.config.IamProperties
import io.jsonwebtoken.JwtException
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID

/** issuedAt 은 JWT 의 iat 라서 초 단위다. */
data class AccessClaims(val userId: UUID, val issuedAt: Instant)

@Component
class JwtService(private val props: IamProperties) {
    // 32바이트 미만이면 기동 시점에 예외가 발생한다 (약한 키로 운영되는 것을 막는다)
    private val key = Keys.hmacShaKeyFor(props.jwt.secret.toByteArray())

    fun accessTtl(): Duration = Duration.ofMinutes(props.jwt.accessTtlMinutes)

    fun issueAccessToken(userId: UUID, email: String): String {
        val now = Instant.now()
        return Jwts.builder()
            .issuer(props.jwt.issuer)
            .subject(userId.toString())
            .claim("email", email)
            .claim("typ", "access")
            .issuedAt(Date.from(now))
            .expiration(Date.from(now.plus(accessTtl())))
            .signWith(key)
            .compact()
    }

    /** 유효한 access token 이면 userId, 아니면 null. */
    fun parseUserId(token: String): UUID? = parse(token)?.userId

    /** 유효한 access token 이면 사용자와 발급 시각, 아니면 null. */
    fun parse(token: String): AccessClaims? = try {
        val claims = Jwts.parser()
            .verifyWith(key)
            .requireIssuer(props.jwt.issuer)
            .build()
            .parseSignedClaims(token)
            .payload
        if (claims["typ"] == "access") AccessClaims(UUID.fromString(claims.subject), claims.issuedAt.toInstant()) else null
    } catch (e: JwtException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }
}
