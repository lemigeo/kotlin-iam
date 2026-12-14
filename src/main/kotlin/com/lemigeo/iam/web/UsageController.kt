package com.lemigeo.iam.web

import com.lemigeo.iam.security.AuthPrincipal
import com.lemigeo.iam.service.AccessCheck
import com.lemigeo.iam.service.QuotaExceededException
import com.lemigeo.iam.service.RefundResult
import com.lemigeo.iam.service.RequestExceedsQuotaException
import com.lemigeo.iam.service.ServiceUsageService
import com.lemigeo.iam.service.UsageResult
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import java.time.Instant
import java.util.UUID

data class ServiceUsageRequest(
    @field:Schema(example = "2026-12-11T02:00:00Z", description = "사용 시작 시각(UTC, ISO-8601). 현재 기준 1시간 전 ~ 1분 뒤")
    @field:NotNull val startedAt: Instant?,
    @field:Schema(example = "600", description = "서비스가 미리 계산한 사용 시간(초)")
    @field:NotNull @field:Positive val seconds: Long?,
    @field:Schema(description = "여러 조직에 속한 사용자는 필수. 한 조직이면 생략 가능")
    val orgId: UUID? = null,
    @field:Schema(example = "session-20261211-0001", description = "재시도 중복 차감 방지 키 (구성원 단위). 같은 키는 한 번만 차감하며, 같은 키로 startedAt 이나 seconds 가 다르면 409 request_key_conflict")
    @field:Size(min = 1, max = 64) val requestKey: String? = null,
)

data class RefundUsageRequest(
    @field:Schema(example = "0", description = "실패 전까지 실제로 쓴 시간(초). 생략하면 0 이고 전부 돌려준다. 차감한 시간을 넘을 수 없다")
    @field:PositiveOrZero val usedSeconds: Long? = null,
    @field:Schema(example = "transcode_failed", description = "실패 사유 (기록용)")
    @field:Size(max = 200) val reason: String? = null,
)

@Tag(name = "Usage", description = "서비스 사용 시간 선차감과 실패 시 환급")
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/api/usage")
class UsageController(private val usage: ServiceUsageService) {

    @Operation(
        summary = "서비스 사용 시간 차감",
        description = "서비스가 사용 시작 시각과 사용할 시간(초)을 미리 계산해 보낸다. 사용자 본인의 access token 으로 호출한다. " +
            "허용되면 기록하고 남은 쿼터를 돌려준다. 쿼터는 계약 플랜 단위로 구성원이 공유하며, 1시간 쿼터는 시작 시각 기준 최근 1시간, " +
            "1일 쿼터는 시작 시각의 UTC 날짜 기준이다. 초과면 429 quota_exceeded + Retry-After, 요청 하나가 쿼터보다 크면 422 request_exceeds_quota.",
    )
    @PostMapping("/services/{serviceCode}")
    fun consume(
        @PathVariable serviceCode: String,
        @Valid @RequestBody req: ServiceUsageRequest,
        @Parameter(hidden = true) @AuthenticationPrincipal principal: AuthPrincipal,
    ): UsageResult = usage.consume(principal.id, req.orgId, serviceCode, req.startedAt!!, req.seconds!!, req.requestKey)

    @Operation(
        summary = "서비스 사용 가능 여부 확인",
        description = "인증한 사용자가 이 서비스를 지금 쓸 수 있는지 확인한다. 차감하지 않는다. 조직 구성원, 역할의 서비스 권한, 좌석, 플랜의 서비스 포함 여부, " +
            "남은 쿼터를 본다. 자격이 없거나 쿼터가 소진되었으면 200 으로 allowed=false 와 reason(service_not_found, internal_service, not_a_member, " +
            "organization_required, service_not_granted, no_seat, service_not_in_plan, quota_exhausted)을 돌려준다. " +
            "seconds 를 주면 그만큼을 지금 쓸 수 있는지까지 보고, 안 되면 quota_exceeded 와 retryAfterSeconds(쓸 수 있게 될 때까지 남은 초), 요청이 쿼터보다 크면 request_exceeds_quota 를 돌려준다. " +
            "조회 직후 차감이 거절될 수 있으므로 실제 사용 전에는 차감 API 를 호출한다. 여러 조직에 속하면 orgId 가 필요하다.",
    )
    @GetMapping("/services/{serviceCode}/access")
    fun access(
        @PathVariable serviceCode: String,
        @RequestParam(required = false) orgId: UUID?,
        @Parameter(description = "이만큼(초)을 지금 쓸 수 있는지까지 확인한다. 쿼터 때문에 안 되면 quota_exceeded 와 retryAfterSeconds") @RequestParam(required = false) seconds: Long?,
        @Parameter(hidden = true) @AuthenticationPrincipal principal: AuthPrincipal,
    ): AccessCheck = usage.checkAccess(principal.id, orgId, serviceCode, seconds)

    @Operation(
        summary = "사용 실패 시 사용량 환급",
        description = "차감 응답의 usageId 로 요청한다. usedSeconds(실제로 쓴 시간)를 뺀 나머지를 쿼터에 돌려준다. " +
            "한 기록은 한 번만 환급하며, 다시 요청하면 바꾸지 않고 이전 결과를 돌려준다(alreadyRefunded = true). " +
            "같은 requestKey 로는 1회만 환급할 수 있다(환급 후 같은 키로 다시 차감한 시도는 환급 불가, 409 refund_limit_exceeded). " +
            "환급 기한은 없다. 본인 기록만 환급할 수 있다(다른 사용자의 기록이면 404 usage_not_found).",
    )
    @PostMapping("/{usageId}/refund")
    fun refund(
        @PathVariable usageId: Long,
        @Valid @RequestBody(required = false) req: RefundUsageRequest?,
        @Parameter(hidden = true) @AuthenticationPrincipal principal: AuthPrincipal,
    ): RefundResult = usage.refundByMember(principal.id, usageId, req?.usedSeconds, req?.reason?.trim()?.ifEmpty { null })

    @ExceptionHandler(QuotaExceededException::class)
    fun quotaExceeded(e: QuotaExceededException): ResponseEntity<Map<String, Any>> =
        ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
            .header(HttpHeaders.RETRY_AFTER, e.retryAfterSeconds.toString())
            .body(mapOf("error" to "quota_exceeded", "window" to e.window.name, "retryAfterSeconds" to e.retryAfterSeconds))

    @ExceptionHandler(RequestExceedsQuotaException::class)
    fun requestExceedsQuota(e: RequestExceedsQuotaException): ResponseEntity<Map<String, Any>> =
        ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
            .body(mapOf("error" to "request_exceeds_quota", "window" to e.window.name, "quotaSeconds" to e.quotaSeconds))
}
