package com.lemigeo.iam.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.UUID

enum class EmailTokenPurpose { VERIFY_EMAIL, RESET_PASSWORD }

/** 이메일 인증, 비밀번호 재설정용 1회용 토큰. 원문은 저장하지 않고 해시만 저장한다. */
@Entity
@Table(name = "email_tokens")
class EmailToken(
    @JdbcTypeCode(SqlTypes.CHAR) @Column(nullable = false, length = 36) val userId: UUID,
    /** EmailTokenPurpose 의 name. enum 매핑 대신 문자열로 저장한다. */
    @Column(nullable = false, length = 20) val purpose: String,
    @Column(nullable = false, unique = true, length = 64) val tokenHash: String,
    @Column(nullable = false) val expiresAt: Instant,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
    var usedAt: Instant? = null,
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long = 0,
)
