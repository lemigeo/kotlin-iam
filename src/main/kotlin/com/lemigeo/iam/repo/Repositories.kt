package com.lemigeo.iam.repo

import com.lemigeo.iam.domain.EmailToken
import com.lemigeo.iam.domain.RefreshToken
import com.lemigeo.iam.domain.User
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant
import java.util.UUID

interface UserRepository : JpaRepository<User, UUID> {
    fun findByEmail(email: String): User?
    fun existsByEmail(email: String): Boolean
}

interface RefreshTokenRepository : JpaRepository<RefreshToken, Long> {
    fun findByTokenHash(tokenHash: String): RefreshToken?

    /** 아직 유효한 토큰만 원자적으로 폐기한다. 반환값 0 이면 이미 사용된(폐기된) 토큰이다. */
    @Modifying
    @Query("update RefreshToken t set t.revoked = true where t.id = :id and t.revoked = false")
    fun revokeIfActive(@Param("id") id: Long): Int

    @Modifying
    @Query("update RefreshToken t set t.revoked = true where t.family = :family")
    fun revokeFamily(@Param("family") family: String): Int

    @Modifying
    @Query("update RefreshToken t set t.revoked = true where t.userId = :userId")
    fun revokeAllForUser(@Param("userId") userId: UUID): Int
}

interface EmailTokenRepository : JpaRepository<EmailToken, Long> {
    fun findByTokenHash(tokenHash: String): EmailToken?

    /** 아직 사용되지 않은 토큰만 원자적으로 사용 처리한다. 반환값 0 이면 이미 사용된 토큰이다. */
    @Modifying
    @Query("update EmailToken t set t.usedAt = :now where t.id = :id and t.usedAt is null")
    fun markUsed(@Param("id") id: Long, @Param("now") now: Instant): Int

    /** 같은 사용자의 같은 목적의 미사용 토큰을 모두 무효화한다. */
    @Modifying
    @Query("update EmailToken t set t.usedAt = :now where t.userId = :userId and t.purpose = :purpose and t.usedAt is null")
    fun invalidateAll(@Param("userId") userId: UUID, @Param("purpose") purpose: String, @Param("now") now: Instant): Int

    @Query("select max(t.createdAt) from EmailToken t where t.userId = :userId and t.purpose = :purpose")
    fun lastCreatedAt(@Param("userId") userId: UUID, @Param("purpose") purpose: String): Instant?
}
