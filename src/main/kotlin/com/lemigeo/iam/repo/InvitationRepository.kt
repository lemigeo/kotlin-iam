package com.lemigeo.iam.repo

import com.lemigeo.iam.domain.OrganizationInvitation
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant
import java.util.UUID

interface OrganizationInvitationRepository : JpaRepository<OrganizationInvitation, Long> {
    fun findByTokenHash(tokenHash: String): OrganizationInvitation?
    fun findByOrgIdOrderByCreatedAtDesc(orgId: UUID): List<OrganizationInvitation>

    /** 같은 조직·이메일의 대기 중인 초대를 모두 취소한다 (새 초대를 보내면 이전 링크는 무효). */
    @Modifying
    @Query("update OrganizationInvitation i set i.revokedAt = :now where i.orgId = :orgId and i.email = :email and i.acceptedAt is null and i.revokedAt is null")
    fun revokePending(@Param("orgId") orgId: UUID, @Param("email") email: String, @Param("now") now: Instant): Int

    /** 아직 수락·취소되지 않은 초대만 원자적으로 수락 처리한다. 반환값 0 이면 이미 쓰였거나 취소된 초대다. */
    @Modifying
    @Query("update OrganizationInvitation i set i.acceptedAt = :now where i.id = :id and i.acceptedAt is null and i.revokedAt is null")
    fun markAccepted(@Param("id") id: Long, @Param("now") now: Instant): Int
}
