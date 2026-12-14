package com.lemigeo.iam.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.UUID

/** 조직 초대. 원문 토큰은 메일 링크로만 전달하고 해시만 저장한다. 수락 전까지 계정이 없어도 된다. */
@Entity
@Table(name = "organization_invitations")
class OrganizationInvitation(
    @JdbcTypeCode(SqlTypes.CHAR) @Column(nullable = false, length = 36) val orgId: UUID,
    @Column(nullable = false, length = 254) val email: String,
    /** 수락 시 부여할 조직 역할 OWNER | ADMIN | MEMBER */
    @Column(nullable = false, length = 20) val role: String,
    @Column(nullable = false, unique = true, length = 64) val tokenHash: String,
    @JdbcTypeCode(SqlTypes.CHAR) @Column(nullable = false, length = 36) val invitedBy: UUID,
    @Column(nullable = false) val expiresAt: Instant,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
    var acceptedAt: Instant? = null,
    var revokedAt: Instant? = null,
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long = 0,
)
