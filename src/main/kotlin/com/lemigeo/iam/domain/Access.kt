package com.lemigeo.iam.domain

import jakarta.persistence.*
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.UUID

/** 미리 정해 둔 서비스·역할 코드 */
object AccessCodes {
    /** IAM 자신을 나타내는 서비스. 이 서비스 권한이 있으면 /api/admin 의 모든 기능을 쓸 수 있다. */
    const val IAM_SERVICE = "IAM"

    /** 초기화 스크립트가 운영 조직에 만드는 IAM 관리자 역할 */
    const val IAM_ADMIN_ROLE = "IAM_ADMIN"

    /** 서비스 권한 이름. Spring Security authority 로 쓴다. */
    fun authority(serviceCode: String) = "SERVICE_$serviceCode"
}

object OrganizationKind {
    const val CUSTOMER = "CUSTOMER"
    /** 서비스 운영사 조직. internal_only 서비스(IAM 등)는 이 조직의 역할로만 권한을 줄 수 있다. */
    const val SYSTEM = "SYSTEM"
}

/** 서비스 카탈로그. 엔티티 이름이 Spring 의 @Service 와 겹치지 않도록 AppService 로 정했다. */
@Entity
@Table(name = "services")
class AppService(
    @Column(nullable = false, unique = true, length = 50) val code: String,
    @Column(nullable = false, length = 200) var name: String,
    @Column(nullable = false) val internalOnly: Boolean = false,
    /** ACTIVE | DISABLED */
    @Column(nullable = false, length = 20) var status: String = "ACTIVE",
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long = 0,
)

@Entity
@Table(name = "plans")
class Plan(
    @Column(nullable = false, unique = true, length = 50) val code: String,
    @Column(nullable = false, length = 200) var name: String,
    @Column(nullable = false, length = 20) var status: String = "ACTIVE",
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long = 0,
)

/** 플랜에 포함된 서비스와 사용 시간 쿼터(초). 1시간·1일 쿼터를 둘 다 적용하며 NULL 이면 해당 구간은 제한 없음. */
@Entity
@Table(name = "plan_services")
class PlanService(
    @Column(nullable = false) val planId: Long,
    @Column(nullable = false) val serviceId: Long,
    var hourlySeconds: Long?,
    var dailySeconds: Long?,
    @Column(nullable = false) var updatedAt: Instant = Instant.now(),
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long = 0,
)

@Entity
@Table(name = "organizations")
class Organization(
    @Column(nullable = false, length = 200) var name: String,
    /** CUSTOMER | SYSTEM */
    @Column(nullable = false, length = 20) val kind: String = OrganizationKind.CUSTOMER,
    /** ACTIVE | SUSPENDED | CLOSED */
    @Column(nullable = false, length = 20) var status: String = "ACTIVE",
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
    @Column(nullable = false) var updatedAt: Instant = Instant.now(),
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(length = 36) val id: UUID = UUID.randomUUID(),
)

@Entity
@Table(name = "organization_members")
class OrganizationMember(
    @JdbcTypeCode(SqlTypes.CHAR) @Column(nullable = false, length = 36) val orgId: UUID,
    @JdbcTypeCode(SqlTypes.CHAR) @Column(nullable = false, length = 36) val userId: UUID,
    /** OWNER | ADMIN | MEMBER (조직 관리 권한. 서비스 사용 권한은 Role 로 준다) */
    @Column(nullable = false, length = 20) var role: String,
    /** ACTIVE | REMOVED */
    @Column(nullable = false, length = 20) var status: String = "ACTIVE",
    @Column(nullable = false) val joinedAt: Instant = Instant.now(),
    var removedAt: Instant? = null,
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(length = 36) val id: UUID = UUID.randomUUID(),
)

/** 조직 구성원에게 특정 서비스의 사용 권한만 위임하기 위한 역할. 조직에 속한다. */
@Entity
@Table(name = "roles")
class Role(
    @JdbcTypeCode(SqlTypes.CHAR) @Column(nullable = false, length = 36) val orgId: UUID,
    @Column(nullable = false, length = 50) val code: String,
    @Column(nullable = false, length = 200) var name: String,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
    @Column(nullable = false) var updatedAt: Instant = Instant.now(),
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long = 0,
)

@Entity
@Table(name = "role_services")
class RoleService(
    @Column(nullable = false) val roleId: Long,
    @Column(nullable = false) val serviceId: Long,
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long = 0,
)

@Entity
@Table(name = "member_roles")
class MemberRole(
    @JdbcTypeCode(SqlTypes.CHAR) @Column(nullable = false, length = 36) val memberId: UUID,
    @Column(nullable = false) val roleId: Long,
    @JdbcTypeCode(SqlTypes.CHAR) @Column(length = 36) val assignedBy: UUID?,
    @Column(nullable = false) val assignedAt: Instant = Instant.now(),
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long = 0,
)
