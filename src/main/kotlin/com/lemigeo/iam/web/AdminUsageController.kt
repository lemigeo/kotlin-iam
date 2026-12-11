package com.lemigeo.iam.web

import com.lemigeo.iam.security.AuthPrincipal
import com.lemigeo.iam.service.RefundResult
import com.lemigeo.iam.service.ServiceUsageService
import com.lemigeo.iam.service.UsageRecord
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*

@Tag(name = "Admin - Usage", description = "서비스 사용 기록 조회와 관리자 환급. IAM 서비스 권한(SERVICE_IAM) 필요")
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/api/admin/usage")
class AdminUsageController(private val usage: ServiceUsageService) {

    @Operation(summary = "사용 기록 조회", description = "차감 시간, requestKey 시도 번호, 환급 여부·사유·환급자를 확인한다.")
    @GetMapping("/{usageId}")
    fun get(@PathVariable usageId: Long): UsageRecord = usage.getRecord(usageId)

    @Operation(
        summary = "관리자 환급",
        description = "어느 구성원의 기록이든 환급한다. usedSeconds(실제로 쓴 시간)를 뺀 나머지를 돌려준다. " +
            "같은 requestKey 1회 제한을 적용하지 않지만, 한 기록은 한 번만 환급된다(다시 요청하면 alreadyRefunded = true). " +
            "환급자는 refunded_by 에 기록된다.",
    )
    @PostMapping("/{usageId}/refund")
    fun refund(
        @PathVariable usageId: Long,
        @Valid @RequestBody(required = false) req: RefundUsageRequest?,
        @Parameter(hidden = true) @AuthenticationPrincipal principal: AuthPrincipal,
    ): RefundResult = usage.refundByAdmin(principal.id, usageId, req?.usedSeconds, req?.reason?.trim()?.ifEmpty { null })
}
