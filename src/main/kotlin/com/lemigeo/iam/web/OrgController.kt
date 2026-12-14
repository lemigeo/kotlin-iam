package com.lemigeo.iam.web

import com.lemigeo.iam.security.AuthPrincipal
import com.lemigeo.iam.service.AccessAdminService
import com.lemigeo.iam.service.ContractPlanView
import com.lemigeo.iam.service.InvitationAccepted
import com.lemigeo.iam.service.InvitationPreview
import com.lemigeo.iam.service.InvitationService
import com.lemigeo.iam.service.InvitationView
import com.lemigeo.iam.service.MemberView
import com.lemigeo.iam.service.MyOrganizationView
import com.lemigeo.iam.service.OrgAccess
import com.lemigeo.iam.service.OrgManagementService
import com.lemigeo.iam.service.OrganizationAdminService
import com.lemigeo.iam.service.PlanView
import com.lemigeo.iam.service.RoleView
import com.lemigeo.iam.service.SeatView
import com.lemigeo.iam.service.ServiceOption
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import java.util.UUID

data class InviteRequest(
    @field:Schema(example = "member@example.com") @field:NotBlank @field:Email @field:Size(max = 254) val email: String,
    @field:Schema(example = "MEMBER", description = "OWNER | ADMIN | MEMBER (조직 관리 권한). OWNER 는 조직 OWNER 나 운영자만 지정할 수 있다") @field:NotBlank val role: String = "MEMBER",
)

data class AcceptInvitationRequest(
    @field:NotBlank val token: String,
    @field:Schema(description = "계정이 없을 때만 지정한다(10~72자). 계정이 이미 있으면 생략해야 한다") @field:Size(min = 10, max = 72) val password: String? = null,
)

data class PurchasePlanRequest(
    @field:Schema(example = "PRO") @field:NotBlank val planCode: String,
    @field:Schema(example = "10", description = "구매할 좌석 수") @field:Positive val seatCount: Int,
)

data class ChangeSeatCountRequest(@field:Positive val seatCount: Int)

/**
 * 조직 관리자(조직의 OWNER, ADMIN)와 운영자(IAM 서비스 권한)가 쓰는 조직 단위 API.
 * 운영 조직(SYSTEM)은 운영자만 다룬다. 자세한 규칙은 OrgAccess 를 참고한다.
 */
@Tag(name = "Organization", description = "조직 관리자용: 구성원, 초대, 역할, 플랜 구매, 좌석")
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/api")
class OrgController(
    private val access: OrgAccess,
    private val orgAdmin: OrganizationAdminService,
    private val invitations: InvitationService,
    private val mgmt: OrgManagementService,
    private val admin: AccessAdminService,
) {

    @Operation(summary = "내가 속한 조직", description = "활성 구성원으로 속한 조직과 내 조직 역할. OWNER/ADMIN 인 조직만 아래 API 를 쓸 수 있다.")
    @GetMapping("/orgs")
    fun myOrganizations(@Parameter(hidden = true) @AuthenticationPrincipal principal: AuthPrincipal): List<MyOrganizationView> =
        access.myOrganizations(principal.id)

    // ---------- 구성원 ----------

    @Operation(summary = "조직 구성원 목록")
    @GetMapping("/orgs/{orgId}/members")
    fun listMembers(@PathVariable orgId: UUID): List<MemberView> {
        access.requireAdmin(orgId)
        return orgAdmin.listMembers(orgId)
    }

    // ---------- 초대 ----------

    @Operation(
        summary = "구성원 초대",
        description = "초대 메일의 링크로 수락하면 구성원이 된다(계정이 없으면 수락할 때 비밀번호로 가입). " +
            "같은 이메일을 다시 초대하면 이전 링크는 무효가 된다. 이미 활성 구성원이면 409 member_already_exists.",
    )
    @PostMapping("/orgs/{orgId}/invitations")
    @ResponseStatus(HttpStatus.CREATED)
    fun invite(@PathVariable orgId: UUID, @Valid @RequestBody req: InviteRequest): InvitationView =
        invitations.invite(access.requireAdmin(orgId), req.email, req.role.trim().uppercase())

    @Operation(summary = "초대 목록", description = "상태: PENDING | ACCEPTED | REVOKED | EXPIRED")
    @GetMapping("/orgs/{orgId}/invitations")
    fun listInvitations(@PathVariable orgId: UUID): List<InvitationView> {
        access.requireAdmin(orgId)
        return invitations.list(orgId)
    }

    @Operation(summary = "초대 취소")
    @DeleteMapping("/orgs/{orgId}/invitations/{invitationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun revokeInvitation(@PathVariable orgId: UUID, @PathVariable invitationId: Long) {
        access.requireAdmin(orgId)
        invitations.revoke(orgId, invitationId)
    }

    // ---------- 역할 ----------

    @Operation(summary = "역할에 넣을 수 있는 서비스", description = "고객 조직은 활성 계약 플랜에 포함된 서비스만 역할에 넣을 수 있다.")
    @GetMapping("/orgs/{orgId}/services")
    fun availableServices(@PathVariable orgId: UUID): List<ServiceOption> =
        mgmt.availableServices(access.requireAdmin(orgId).org)

    @Operation(summary = "역할 목록")
    @GetMapping("/orgs/{orgId}/roles")
    fun listRoles(@PathVariable orgId: UUID): List<RoleView> {
        access.requireAdmin(orgId)
        return admin.listRoles(orgId)
    }

    @Operation(summary = "역할 생성", description = "조직의 계약 플랜에 포함된 서비스만 넣을 수 있다 (400 service_not_contracted).")
    @PostMapping("/orgs/{orgId}/roles")
    @ResponseStatus(HttpStatus.CREATED)
    fun createRole(@PathVariable orgId: UUID, @Valid @RequestBody req: CreateRoleRequest): RoleView {
        access.requireAdmin(orgId)
        return admin.createRole(orgId, req.code, req.name.trim(), req.services)
    }

    @Operation(summary = "역할 수정", description = "services 를 주면 서비스 목록 전체를 바꾼다.")
    @PatchMapping("/orgs/{orgId}/roles/{roleId}")
    fun updateRole(@PathVariable orgId: UUID, @PathVariable roleId: Long, @Valid @RequestBody req: UpdateRoleRequest): RoleView {
        access.requireAdmin(orgId)
        mgmt.requireRole(orgId, roleId)
        return admin.updateRole(roleId, req.name?.trim(), req.services)
    }

    @Operation(summary = "역할 삭제", description = "구성원에게 할당된 것도 함께 해제된다.")
    @DeleteMapping("/orgs/{orgId}/roles/{roleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteRole(@PathVariable orgId: UUID, @PathVariable roleId: Long) {
        access.requireAdmin(orgId)
        mgmt.requireRole(orgId, roleId)
        admin.deleteRole(roleId)
    }

    @Operation(summary = "구성원의 역할 목록")
    @GetMapping("/orgs/{orgId}/members/{memberId}/roles")
    fun memberRoles(@PathVariable orgId: UUID, @PathVariable memberId: UUID): List<RoleView> {
        access.requireAdmin(orgId)
        mgmt.requireMember(orgId, memberId)
        return admin.listMemberRoles(memberId)
    }

    @Operation(summary = "구성원에게 역할 부여", description = "이미 부여된 역할이면 그대로 성공한다.")
    @PutMapping("/orgs/{orgId}/members/{memberId}/roles/{roleId}")
    fun assignRole(@PathVariable orgId: UUID, @PathVariable memberId: UUID, @PathVariable roleId: Long): RoleView {
        val ctx = access.requireAdmin(orgId)
        mgmt.requireMember(orgId, memberId)
        mgmt.requireRole(orgId, roleId)
        return admin.assignRole(memberId, roleId, ctx.userId)
    }

    @Operation(summary = "구성원의 역할 해제")
    @DeleteMapping("/orgs/{orgId}/members/{memberId}/roles/{roleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun revokeRole(@PathVariable orgId: UUID, @PathVariable memberId: UUID, @PathVariable roleId: Long) {
        access.requireAdmin(orgId)
        mgmt.requireMember(orgId, memberId)
        mgmt.requireRole(orgId, roleId)
        admin.revokeRole(memberId, roleId)
    }

    // ---------- 플랜 ----------

    @Operation(summary = "구매할 수 있는 플랜", description = "ACTIVE 플랜과 포함된 서비스, 서비스별 사용 시간 쿼터")
    @GetMapping("/plans")
    fun catalog(): List<PlanView> = admin.listPlans().filter { it.status == "ACTIVE" }

    @Operation(summary = "조직이 구매한 플랜", description = "좌석 수와 사용 중인 좌석 수 포함")
    @GetMapping("/orgs/{orgId}/contract-plans")
    fun contractPlans(@PathVariable orgId: UUID): List<ContractPlanView> {
        access.requireAdmin(orgId)
        return mgmt.listContractPlans(orgId)
    }

    @Operation(
        summary = "플랜 구매",
        description = "계약과 계약 플랜을 만든다 (결제는 다루지 않는다). 같은 플랜은 한 번만 구매할 수 있다(409 plan_already_contracted). " +
            "좌석 수가 플랜의 MAX_USERS 를 넘으면 400 seat_count_exceeds_plan_limit.",
    )
    @PostMapping("/orgs/{orgId}/contract-plans")
    @ResponseStatus(HttpStatus.CREATED)
    fun purchase(@PathVariable orgId: UUID, @Valid @RequestBody req: PurchasePlanRequest): ContractPlanView =
        mgmt.purchase(access.requireAdmin(orgId), req.planCode.trim(), req.seatCount)

    @Operation(summary = "좌석 수 변경", description = "사용 중인 좌석 수보다 작게 줄이면 409 seats_in_use.")
    @PatchMapping("/orgs/{orgId}/contract-plans/{contractPlanId}")
    fun changeSeatCount(@PathVariable orgId: UUID, @PathVariable contractPlanId: Long, @Valid @RequestBody req: ChangeSeatCountRequest): ContractPlanView =
        mgmt.changeSeatCount(access.requireAdmin(orgId), contractPlanId, req.seatCount)

    @Operation(summary = "좌석 사용 현황")
    @GetMapping("/orgs/{orgId}/contract-plans/{contractPlanId}/seats")
    fun seats(@PathVariable orgId: UUID, @PathVariable contractPlanId: Long): List<SeatView> {
        access.requireAdmin(orgId)
        return mgmt.listSeats(orgId, contractPlanId)
    }

    @Operation(
        summary = "구성원에게 좌석 할당",
        description = "서비스 사용 시간을 쓰려면 좌석이 있어야 한다. 구성원은 좌석을 하나만 가진다(409 member_already_has_seat). 남은 좌석이 없으면 409 no_seats_available.",
    )
    @PutMapping("/orgs/{orgId}/contract-plans/{contractPlanId}/seats/{memberId}")
    fun assignSeat(@PathVariable orgId: UUID, @PathVariable contractPlanId: Long, @PathVariable memberId: UUID): SeatView =
        mgmt.assignSeat(access.requireAdmin(orgId), contractPlanId, memberId)

    @Operation(summary = "좌석 회수")
    @DeleteMapping("/orgs/{orgId}/contract-plans/{contractPlanId}/seats/{memberId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun releaseSeat(@PathVariable orgId: UUID, @PathVariable contractPlanId: Long, @PathVariable memberId: UUID) =
        mgmt.releaseSeat(access.requireAdmin(orgId), contractPlanId, memberId)
}

/** 초대 링크를 여는 사람이 쓰는 API. 계정이 없을 수 있으므로 로그인 없이 호출한다. */
@Tag(name = "Invitation", description = "초대 링크 확인과 수락 (로그인 불필요)")
@RestController
@RequestMapping("/api/invitations")
class InvitationController(private val invitations: InvitationService) {

    @Operation(summary = "초대 확인", description = "링크의 token 으로 조직 이름과 이메일, 계정 존재 여부를 알려준다. 토큰이 틀렸거나 만료·사용된 경우는 구분하지 않고 400 invalid_token.")
    @GetMapping("/preview")
    fun preview(@RequestParam token: String): InvitationPreview = invitations.preview(token)

    @Operation(
        summary = "초대 수락",
        description = "계정이 없으면 password 로 만들고 이메일 인증을 완료로 처리한다(없으면 400 password_required). " +
            "계정이 있으면 password 를 생략해야 한다(400 password_not_allowed). 토큰은 1회용이다.",
    )
    @PostMapping("/accept")
    fun accept(@Valid @RequestBody req: AcceptInvitationRequest): InvitationAccepted = invitations.accept(req.token, req.password)
}
