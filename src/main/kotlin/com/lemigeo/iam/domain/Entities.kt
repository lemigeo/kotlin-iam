package com.lemigeo.iam.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.UUID

/** 스키마는 sql/schema.sql 로 수동 관리한다. UUID 는 CHAR(36) 문자열로 저장한다.
 *  id 는 토큰의 sub 로 쓰이는 불변 식별자다. 이메일은 바뀔 수 있으므로 식별자로 쓰지 않는다. */
@Entity
@Table(name = "users")
class User(
    @Column(nullable = false, unique = true) val email: String,
    @Column(nullable = false) var passwordHash: String,
    var enabled: Boolean = true,
    var emailVerified: Boolean = false,
    var failedAttempts: Int = 0,
    var lockedUntil: Instant? = null,
    var tokensValidAfter: Instant? = null,
    val createdAt: Instant = Instant.now(),
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(length = 36) val id: UUID = UUID.randomUUID(),
)

/** refresh token 원문은 저장하지 않고 해시만 저장한다. family 단위로 폐기해 재사용(탈취)을 감지한다. */
@Entity
@Table(name = "refresh_tokens")
class RefreshToken(
    @JdbcTypeCode(SqlTypes.CHAR) @Column(nullable = false, length = 36) val userId: UUID,
    @Column(nullable = false, unique = true, length = 64) val tokenHash: String,
    @Column(nullable = false, length = 36) val family: String,
    @Column(nullable = false) val expiresAt: Instant,
    var revoked: Boolean = false,
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long = 0,
)
