package com.lemigeo.iam.web

import com.lemigeo.iam.domain.Organization
import com.lemigeo.iam.service.MemberView
import com.lemigeo.iam.service.OrganizationAdminService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import java.time.Instant
import java.util.UUID

data class CreateOrganizationRequest(
    @field:Schema(example = "Acme") @field:NotBlank @field:Size(max = 200) val name: String,
)

data class OrganizationResponse(val id: UUID, val name: String, val kind: String, val status: String, val createdAt: Instant) {
    companion object {
        fun of(o: Organization) = OrganizationResponse(o.id, o.name, o.kind, o.status, o.createdAt)
    }
}

data class CreateMemberRequest(
    @field:Schema(example = "member@example.com") @field:NotBlank @field:Email @field:Size(max = 254) val email: String,
    @field:Schema(example = "MEMBER", description = "OWNER | ADMIN | MEMBER (조직 관리 권한)") @field:NotBlank val role: String = "MEMBER",
    @field:Schema(
        example = "password-1234",
        description = "계정이 없을 때만 지정한다(10~72자). 새 계정에는 인증 메일이 발송된다. 계정이 이미 있으면 생략해야 한다",
    )
    @field:Size(min = 10, max = 72) val password: String? = null,
)

@Tag(name = "Admin - Organization", description = "조직과 구성원 관리. IAM 서비스 권한(SERVICE_IAM) 필요")
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/api/admin/organizations")
class OrganizationAdminController(private val admin: OrganizationAdminService) {

    @Operation(summary = "조직 목록")
    @GetMapping
    fun list(): List<OrganizationResponse> = admin.listOrganizations().map(OrganizationResponse::of)

    @Operation(summary = "고객 조직 생성", description = "운영 조직(SYSTEM)은 초기 설정 스크립트로만 만든다.")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@Valid @RequestBody req: CreateOrganizationRequest): OrganizationResponse =
        OrganizationResponse.of(admin.createOrganization(req.name.trim()))

    @Operation(summary = "조직 조회")
    @GetMapping("/{orgId}")
    fun get(@PathVariable orgId: UUID): OrganizationResponse = OrganizationResponse.of(admin.getOrganization(orgId))

    @Operation(summary = "조직 구성원 목록")
    @GetMapping("/{orgId}/members")
    fun listMembers(@PathVariable orgId: UUID): List<MemberView> = admin.listMembers(orgId)

    @Operation(
        summary = "조직 구성원 생성",
        description = "이메일로 계정을 찾아 구성원으로 추가한다. 계정이 없으면 password 로 새로 만들고 인증 메일을 보낸다" +
            "(없으면 400 password_required). 계정이 있으면 password 를 생략해야 한다(400 password_not_allowed). " +
            "이미 활성 구성원이면 409 member_already_exists, 제거된 구성원이면 다시 활성화한다.",
    )
    @PostMapping("/{orgId}/members")
    @ResponseStatus(HttpStatus.CREATED)
    fun createMember(@PathVariable orgId: UUID, @Valid @RequestBody req: CreateMemberRequest): MemberView =
        admin.createMember(orgId, req.email, req.role.trim().uppercase(), req.password)
}
