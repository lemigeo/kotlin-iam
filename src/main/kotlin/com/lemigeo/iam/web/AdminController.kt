package com.lemigeo.iam.web

import com.lemigeo.iam.domain.AppService
import com.lemigeo.iam.security.AuthPrincipal
import com.lemigeo.iam.service.AccessAdminService
import com.lemigeo.iam.service.PlanServiceView
import com.lemigeo.iam.service.PlanView
import com.lemigeo.iam.service.RoleView
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import java.time.Instant
import java.util.UUID

private const val CODE_PATTERN = "^[A-Z][A-Z0-9_]{1,49}$"

data class CreateServiceRequest(
    @field:Schema(example = "DOCS", description = "대문자, 숫자, _ (2~50자)") @field:Pattern(regexp = CODE_PATTERN) val code: String,
    @field:Schema(example = "문서 서비스") @field:NotBlank @field:Size(max = 200) val name: String,
    @field:Schema(description = "true 면 운영 조직 전용 (고객 역할과 플랜에 넣을 수 없음)") val internalOnly: Boolean = false,
)

data class UpdateServiceRequest(
    @field:Size(min = 1, max = 200) val name: String? = null,
    @field:Schema(description = "ACTIVE | DISABLED") val status: String? = null,
)

data class ServiceResponse(val code: String, val name: String, val internalOnly: Boolean, val status: String, val createdAt: Instant) {
    companion object {
        fun of(s: AppService) = ServiceResponse(s.code, s.name, s.internalOnly, s.status, s.createdAt)
    }
}

data class PlanServiceRequest(
    @field:Schema(example = "1800", description = "1시간 사용 시간 쿼터(초). null 이면 제한 없음")
    @field:PositiveOrZero val hourlySeconds: Long? = null,
    @field:Schema(example = "14400", description = "1일 사용 시간 쿼터(초). null 이면 제한 없음. 1시간 쿼터 이상이어야 한다")
    @field:PositiveOrZero val dailySeconds: Long? = null,
)

data class CreatePlanRequest(
    @field:Schema(example = "TEAM", description = "대문자, 숫자, _ (2~50자)") @field:Pattern(regexp = CODE_PATTERN) val code: String,
    @field:Schema(example = "팀") @field:NotBlank @field:Size(max = 200) val name: String,
)

data class UpdatePlanRequest(
    @field:Size(min = 1, max = 200) val name: String? = null,
    @field:Schema(description = "ACTIVE | RETIRED") val status: String? = null,
)

data class CreateRoleRequest(
    @field:Schema(example = "DOCS_USER") @field:Pattern(regexp = CODE_PATTERN) val code: String,
    @field:Schema(example = "문서 사용자") @field:NotBlank @field:Size(max = 200) val name: String,
    @field:Schema(example = "[\"DOCS\"]") val services: Set<String> = emptySet(),
)

data class UpdateRoleRequest(
    @field:Size(min = 1, max = 200) val name: String? = null,
    @field:Schema(description = "주면 서비스 목록 전체를 이 값으로 바꾼다. 생략하면 그대로 둔다") val services: Set<String>? = null,
)

@Tag(name = "Admin", description = "서비스, 플랜 사용 시간, 역할 관리. IAM 서비스 권한(SERVICE_IAM) 필요")
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/api/admin")
class AdminController(private val admin: AccessAdminService) {

    // ---------- 서비스 ----------

    @Operation(summary = "서비스 목록")
    @GetMapping("/services")
    fun listServices(): List<ServiceResponse> = admin.listServices().map(ServiceResponse::of)

    @Operation(summary = "서비스 등록")
    @PostMapping("/services")
    @ResponseStatus(HttpStatus.CREATED)
    fun createService(@Valid @RequestBody req: CreateServiceRequest): ServiceResponse =
        ServiceResponse.of(admin.createService(req.code, req.name.trim(), req.internalOnly))

    @Operation(summary = "서비스 수정", description = "이름과 상태(ACTIVE | DISABLED)를 바꾼다. IAM 서비스는 비활성화할 수 없다.")
    @PatchMapping("/services/{code}")
    fun updateService(@PathVariable code: String, @Valid @RequestBody req: UpdateServiceRequest): ServiceResponse =
        ServiceResponse.of(admin.updateService(code, req.name?.trim(), req.status))

    // ---------- 플랜의 서비스 사용 시간 ----------

    @Operation(summary = "플랜 목록 (포함된 서비스와 사용 시간)")
    @GetMapping("/plans")
    fun listPlans(): List<PlanView> = admin.listPlans()

    @Operation(summary = "플랜 생성")
    @PostMapping("/plans")
    @ResponseStatus(HttpStatus.CREATED)
    fun createPlan(@Valid @RequestBody req: CreatePlanRequest): PlanView = admin.createPlan(req.code, req.name.trim())

    @Operation(summary = "플랜 수정", description = "이름과 상태(ACTIVE | RETIRED)를 바꾼다. RETIRED 는 신규 구매만 막는다.")
    @PatchMapping("/plans/{planCode}")
    fun updatePlan(@PathVariable planCode: String, @Valid @RequestBody req: UpdatePlanRequest): PlanView =
        admin.updatePlan(planCode, req.name?.trim(), req.status)

    @Operation(
        summary = "플랜에 서비스 추가 또는 사용 시간 쿼터 변경",
        description = "hourlySeconds(1시간), dailySeconds(1일) 쿼터를 초 단위로 지정한다. null 이면 제한 없음. " +
            "1시간 쿼터가 1일 쿼터보다 크면 400 invalid_quota. internal_only 서비스는 넣을 수 없다.",
    )
    @PutMapping("/plans/{planCode}/services/{serviceCode}")
    fun setPlanService(
        @PathVariable planCode: String,
        @PathVariable serviceCode: String,
        @Valid @RequestBody req: PlanServiceRequest,
    ): PlanServiceView = admin.setPlanService(planCode, serviceCode, req.hourlySeconds, req.dailySeconds)

    @Operation(summary = "플랜에서 서비스 제외")
    @DeleteMapping("/plans/{planCode}/services/{serviceCode}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun removePlanService(@PathVariable planCode: String, @PathVariable serviceCode: String) =
        admin.removePlanService(planCode, serviceCode)

    // ---------- 역할 ----------

    @Operation(summary = "조직의 역할 목록")
    @GetMapping("/organizations/{orgId}/roles")
    fun listRoles(@PathVariable orgId: UUID): List<RoleView> = admin.listRoles(orgId)

    @Operation(
        summary = "역할 생성",
        description = "고객 조직의 역할에는 조직의 활성 계약 플랜에 포함된 서비스만 넣을 수 있다(400 service_not_contracted). " +
            "internal_only 서비스는 운영 조직의 역할에만 넣을 수 있다(400 internal_service).",
    )
    @PostMapping("/organizations/{orgId}/roles")
    @ResponseStatus(HttpStatus.CREATED)
    fun createRole(@PathVariable orgId: UUID, @Valid @RequestBody req: CreateRoleRequest): RoleView =
        admin.createRole(orgId, req.code, req.name.trim(), req.services)

    @Operation(summary = "역할 수정", description = "마지막 IAM 관리자의 권한이 없어지는 변경은 409 last_iam_admin")
    @PatchMapping("/roles/{roleId}")
    fun updateRole(@PathVariable roleId: Long, @Valid @RequestBody req: UpdateRoleRequest): RoleView =
        admin.updateRole(roleId, req.name?.trim(), req.services)

    @Operation(summary = "역할 삭제", description = "구성원 할당도 함께 해제된다. 마지막 IAM 관리자의 권한이 없어지면 409 last_iam_admin")
    @DeleteMapping("/roles/{roleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteRole(@PathVariable roleId: Long) = admin.deleteRole(roleId)

    // ---------- 구성원 역할 할당 ----------

    @Operation(summary = "구성원의 역할 목록")
    @GetMapping("/members/{memberId}/roles")
    fun listMemberRoles(@PathVariable memberId: UUID): List<RoleView> = admin.listMemberRoles(memberId)

    @Operation(summary = "구성원에게 역할 할당", description = "같은 조직의 역할만 할당할 수 있다. 이미 할당되어 있으면 그대로 성공")
    @PutMapping("/members/{memberId}/roles/{roleId}")
    fun assignRole(
        @PathVariable memberId: UUID,
        @PathVariable roleId: Long,
        @Parameter(hidden = true) @AuthenticationPrincipal principal: AuthPrincipal,
    ): RoleView = admin.assignRole(memberId, roleId, principal.id)

    @Operation(summary = "구성원의 역할 해제", description = "마지막 IAM 관리자의 권한이 없어지면 409 last_iam_admin")
    @DeleteMapping("/members/{memberId}/roles/{roleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun revokeRole(@PathVariable memberId: UUID, @PathVariable roleId: Long) = admin.revokeRole(memberId, roleId)
}
