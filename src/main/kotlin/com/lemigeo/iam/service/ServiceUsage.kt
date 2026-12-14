package com.lemigeo.iam.service

import com.lemigeo.iam.domain.AppService
import com.lemigeo.iam.domain.PlanService
import com.lemigeo.iam.repo.AppServiceRepository
import com.lemigeo.iam.repo.PlanServiceRepository
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.sql.Statement
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

enum class QuotaWindow { HOURLY, DAILY }

/** 쿼터 초과. 기다리면 다시 쓸 수 있으므로 retryAfterSeconds 를 함께 알린다 (429). */
class QuotaExceededException(val window: QuotaWindow, val retryAfterSeconds: Long) : RuntimeException("quota_exceeded")

/** 요청 하나가 쿼터 자체보다 커서 기다려도 허용될 수 없다 (422). */
class RequestExceedsQuotaException(val window: QuotaWindow, val quotaSeconds: Long) : RuntimeException("request_exceeds_quota")

data class UsageResult(
    /** 사용 기록 id. 사용에 실패하면 이 id 로 환급을 요청한다 */
    val usageId: Long,
    val serviceCode: String,
    val contractPlanId: Long,
    val startedAt: Instant,
    val seconds: Long,
    /** 같은 requestKey 로 이미 차감된 요청이면 true (다시 차감하지 않음) */
    val duplicate: Boolean,
    /** 이번 차감 후 남은 1시간/1일 쿼터(초). 쿼터가 없으면(제한 없음) null */
    val hourlyRemainingSeconds: Long?,
    val dailyRemainingSeconds: Long?,
)

/**
 * 서비스 사용 시간 선차감.
 * 서비스가 사용 시작 시각과 사용할 시간(초)을 미리 계산해 보내면 쿼터를 검사하고, 허용되면 기록한다.
 * - 쿼터는 계약 플랜 + 서비스 단위로 구성원이 공유한다.
 * - 1시간 쿼터: 시작 시각 기준 최근 1시간(슬라이딩). 1일 쿼터: 시작 시각의 UTC 날짜.
 */
@Service
class ServiceUsageService(
    private val services: AppServiceRepository,
    private val planServices: PlanServiceRepository,
    private val usage: ServiceUsageRepository,
) {
    private val log = LoggerFactory.getLogger(ServiceUsageService::class.java)

    companion object {
        val HOUR: Duration = Duration.ofHours(1)
        /** 시작 시각은 현재 기준 최대 1분 뒤(시계 오차), 최대 1시간 전까지 받는다 */
        val MAX_FUTURE_SKEW: Duration = Duration.ofMinutes(1)
        val MAX_PAST: Duration = Duration.ofHours(1)
    }

    /**
     * 사용 시간을 선차감한다.
     * READ COMMITTED: 계약 플랜 잠금을 기다린 뒤의 조회가 먼저 커밋된 차감을 보도록 한다.
     * (REPEATABLE READ 에서는 잠금 전 첫 조회 시점의 스냅샷을 계속 읽어 동시 요청이 함께 쿼터를 통과할 수 있다)
     */
    @Transactional(
        isolation = Isolation.READ_COMMITTED,
        noRollbackFor = [QuotaExceededException::class, RequestExceedsQuotaException::class],
    )
    fun consume(
        userId: UUID,
        orgId: UUID?,
        serviceCode: String,
        startedAtRaw: Instant,
        seconds: Long,
        requestKey: String?,
    ): UsageResult {
        val now = Instant.now()
        val startedAt = startedAtRaw.truncatedTo(ChronoUnit.MICROS) // DATETIME(6) 정밀도에 맞춘다
        if (seconds <= 0) throw ApiException(HttpStatus.BAD_REQUEST, "invalid_request")
        if (startedAt.isAfter(now.plus(MAX_FUTURE_SKEW)) || startedAt.isBefore(now.minus(MAX_PAST))) {
            throw ApiException(HttpStatus.BAD_REQUEST, "invalid_started_at")
        }

        val (service, memberId, seat, quota) = resolveAccess(userId, orgId, serviceCode, now)

        // 5. 같은 계약 플랜의 동시 차감을 직렬화
        usage.lockContractPlan(seat.contractPlanId)

        val hourlyFrom = startedAt.minus(HOUR)
        val dayStart = startedAt.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC)
        val dayEnd = dayStart.plus(Duration.ofDays(1))

        // 6. 같은 키의 재시도: requestKey 는 구성원 단위다 (다른 구성원의 같은 키는 별개 요청).
        //    환급되지 않은 기록이 있으면 차감하지 않고 현재 상태를 돌려준다. 단 시작 시각이나 시간이 다르면
        //    재시도가 아니라 키를 잘못 재사용한 것이므로 409 request_key_conflict.
        //    같은 키의 기록이 모두 환급되었으면(사용 실패 후 다시 시도) 다음 시도(attempt)로 새로 차감한다 (내용이 달라도 된다).
        val sameKey = requestKey?.let { usage.findByRequestKey(seat.contractPlanId, service.id, memberId, it) }.orEmpty()
        val existing = sameKey.firstOrNull { it.refundedAt == null }
        val attempt = (sameKey.maxOfOrNull { it.attempt } ?: 0) + 1
        if (existing != null) {
            if (existing.seconds != seconds || existing.startedAt != startedAt) {
                throw ApiException(HttpStatus.CONFLICT, "request_key_conflict")
            }
            val existingId = existing.id
            val hourlyUsed = usage.sumSince(seat.contractPlanId, service.id, hourlyFrom)
            val dailyUsed = usage.sumBetween(seat.contractPlanId, service.id, dayStart, dayEnd)
            return UsageResult(
                existingId, service.code, seat.contractPlanId, startedAt, seconds, duplicate = true,
                hourlyRemainingSeconds = quota.hourlySeconds?.let { maxOf(0L, it - hourlyUsed) },
                dailyRemainingSeconds = quota.dailySeconds?.let { maxOf(0L, it - dailyUsed) },
            )
        }

        // 7. 쿼터 검사
        val used = checkQuota(seat, service, quota, startedAt, seconds, now)
        val hourlyUsed = used.hourly
        val dailyUsed = used.daily

        // 8. 기록 (선차감)
        val usageId = usage.insert(seat.contractPlanId, service.id, memberId, startedAt, seconds, requestKey, attempt, now)
        log.debug(
            "service usage recorded: usageId={} contractPlanId={} service={} memberId={} seconds={} attempt={}",
            usageId, seat.contractPlanId, service.code, memberId, seconds, attempt,
        )
        return UsageResult(
            usageId, service.code, seat.contractPlanId, startedAt, seconds, duplicate = false,
            hourlyRemainingSeconds = quota.hourlySeconds?.let { it - hourlyUsed - seconds },
            dailyRemainingSeconds = quota.dailySeconds?.let { it - dailyUsed - seconds },
        )
    }

    /**
     * 서비스를 지금 쓸 수 있는지 확인한다. 차감하지 않는다 (잠금도 걸지 않는 조회이므로 직후 차감이 거절될 수 있다).
     * 자격이 없으면 예외 대신 allowed=false 와 사유(reason)를 돌려준다. 사유는 차감 API 의 오류 코드와 같다.
     * 쿼터가 소진되었으면 reason = quota_exhausted. 쿼터 제한이 없으면 남은 시간은 null.
     * seconds 를 주면 그만큼을 지금 쓸 수 있는지 본다: 안 되면 reason = quota_exceeded 와 retryAfterSeconds,
     * 요청 하나가 쿼터보다 크면 reason = request_exceeds_quota.
     */
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    fun checkAccess(userId: UUID, orgId: UUID?, serviceCode: String, seconds: Long? = null): AccessCheck {
        val now = Instant.now()
        val r = try {
            resolveAccess(userId, orgId, serviceCode, now)
        } catch (e: ApiException) {
            return AccessCheck(allowed = false, reason = e.code, serviceCode = serviceCode)
        }
        val dayStart = now.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC)
        val hourlyRemaining = r.quota.hourlySeconds?.let {
            maxOf(0L, it - usage.sumSince(r.seat.contractPlanId, r.service.id, now.minus(HOUR)))
        }
        val dailyRemaining = r.quota.dailySeconds?.let {
            maxOf(0L, it - usage.sumBetween(r.seat.contractPlanId, r.service.id, dayStart, dayStart.plus(Duration.ofDays(1))))
        }
        // seconds 를 주면 그만큼을 지금 쓸 수 있는지 차감과 같은 규칙으로 본다 (기록은 하지 않는다)
        if (seconds != null && seconds > 0) {
            try {
                checkQuota(r.seat, r.service, r.quota, now, seconds, now)
            } catch (e: QuotaExceededException) {
                return AccessCheck(
                    allowed = false, reason = "quota_exceeded", serviceCode = r.service.code,
                    memberId = r.memberId, contractPlanId = r.seat.contractPlanId,
                    hourlyRemainingSeconds = hourlyRemaining, dailyRemainingSeconds = dailyRemaining,
                    retryAfterSeconds = e.retryAfterSeconds,
                )
            } catch (e: RequestExceedsQuotaException) {
                return AccessCheck(
                    allowed = false, reason = "request_exceeds_quota", serviceCode = r.service.code,
                    memberId = r.memberId, contractPlanId = r.seat.contractPlanId,
                    hourlyRemainingSeconds = hourlyRemaining, dailyRemainingSeconds = dailyRemaining,
                )
            }
            return AccessCheck(
                allowed = true, reason = null, serviceCode = r.service.code,
                memberId = r.memberId, contractPlanId = r.seat.contractPlanId,
                hourlyRemainingSeconds = hourlyRemaining, dailyRemainingSeconds = dailyRemaining,
            )
        }
        val exhausted = hourlyRemaining == 0L || dailyRemaining == 0L
        return AccessCheck(
            allowed = !exhausted,
            reason = if (exhausted) "quota_exhausted" else null,
            serviceCode = r.service.code,
            memberId = r.memberId,
            contractPlanId = r.seat.contractPlanId,
            hourlyRemainingSeconds = hourlyRemaining,
            dailyRemainingSeconds = dailyRemaining,
        )
    }

    /**
     * 사용에 실패한 기록의 사용량을 돌려준다 (서비스가 사용자 본인의 토큰으로 호출).
     * - 본인(같은 사용자)의 기록만 환급할 수 있다. 다른 사용자의 기록이면 존재 여부를 숨기고 404 usage_not_found.
     * - 실패 환급은 같은 requestKey 에 대해 1회만 가능하다. 같은 키의 다른 시도가 이미 환급되었으면 409 refund_limit_exceeded.
     *   (requestKey 가 없는 기록은 기록 단위로 1회)
     * - 환급 기한은 없다 (쿼터는 시간이 지나면 다시 생기므로 지난 기록 환급은 그 구간에만 반영된다).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun refundByMember(userId: UUID, usageId: Long, usedSeconds: Long?, reason: String?): RefundResult =
        refund(usageId, usedSeconds, reason, refundedBy = userId, ownerUserId = userId, enforceKeyLimit = true)

    /**
     * 관리자 환급 (IAM 권한). 어느 구성원의 기록이든 환급할 수 있고, 같은 키 1회 제한을 적용하지 않는다
     * (서비스 장애 등으로 다시 시도한 것도 실패한 경우의 정정용). 한 기록이 두 번 환급되지는 않는다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun refundByAdmin(adminUserId: UUID, usageId: Long, usedSeconds: Long?, reason: String?): RefundResult =
        refund(usageId, usedSeconds, reason, refundedBy = adminUserId, ownerUserId = null, enforceKeyLimit = false)

    @Transactional(readOnly = true)
    fun getRecord(usageId: Long): UsageRecord {
        val e = usage.findEvent(usageId) ?: throw ApiException(HttpStatus.NOT_FOUND, "usage_not_found")
        val serviceCode = services.findById(e.serviceId).map { it.code }.orElse(null)
        return UsageRecord(
            e.id, e.contractPlanId, serviceCode, e.memberId, e.startedAt, e.seconds, e.requestKey, e.attempt,
            e.refundedSeconds, e.refundedAt, e.refundReason, e.refundedBy, e.createdAt,
        )
    }

    /**
     * 행은 지우지 않고 refunded_seconds 를 기록해 쿼터에서 뺀다.
     * - usedSeconds: 실패 전까지 실제로 쓴 시간(초). 생략하면 0 (전부 환급). 기록된 seconds 를 넘을 수 없다.
     * - 한 기록은 한 번만 환급한다. 이미 환급된 기록이면 바꾸지 않고 이전 결과를 돌려준다 (alreadyRefunded = true).
     */
    private fun refund(
        usageId: Long,
        usedSeconds: Long?,
        reason: String?,
        refundedBy: UUID,
        ownerUserId: UUID?,
        enforceKeyLimit: Boolean,
    ): RefundResult {
        val notFound = ApiException(HttpStatus.NOT_FOUND, "usage_not_found")
        val first = usage.findEvent(usageId) ?: throw notFound
        if (ownerUserId != null && usage.findMemberUserId(first.memberId) != ownerUserId) throw notFound
        val used = usedSeconds ?: 0L
        if (used < 0 || used > first.seconds) throw ApiException(HttpStatus.BAD_REQUEST, "invalid_used_seconds")

        // 차감과 같은 잠금으로 직렬화한 뒤 다시 읽는다 (동시 환급 방지. READ COMMITTED 라서 먼저 커밋된 환급이 보인다)
        usage.lockContractPlan(first.contractPlanId)
        val event = usage.findEvent(usageId) ?: throw notFound
        val now = Instant.now()
        val alreadyRefunded = event.refundedAt != null
        val refunded = if (alreadyRefunded) {
            event.refundedSeconds
        } else {
            if (enforceKeyLimit && event.requestKey != null) {
                val keyRefunded = usage.findByRequestKey(event.contractPlanId, event.serviceId, event.memberId, event.requestKey)
                    .any { it.id != event.id && it.refundedAt != null }
                if (keyRefunded) throw ApiException(HttpStatus.CONFLICT, "refund_limit_exceeded")
            }
            val amount = event.seconds - used
            usage.markRefunded(event.id, amount, now, reason, refundedBy)
            log.info(
                "service usage refunded: usageId={} contractPlanId={} refundedSeconds={} by={} admin={} reason={}",
                event.id, event.contractPlanId, amount, refundedBy, !enforceKeyLimit, reason,
            )
            amount
        }

        // 환급 후 남은 쿼터 (현재 시각 기준)
        val quota = usage.findPlanId(event.contractPlanId)?.let { planServices.findByPlanIdAndServiceId(it, event.serviceId) }
        val dayStart = now.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC)
        val hourlyUsed = usage.sumSince(event.contractPlanId, event.serviceId, now.minus(HOUR))
        val dailyUsed = usage.sumBetween(event.contractPlanId, event.serviceId, dayStart, dayStart.plus(Duration.ofDays(1)))
        return RefundResult(
            usageId = event.id,
            requestKey = event.requestKey,
            attempt = event.attempt,
            seconds = event.seconds,
            refundedSeconds = refunded,
            chargedSeconds = event.seconds - refunded,
            alreadyRefunded = alreadyRefunded,
            hourlyRemainingSeconds = quota?.hourlySeconds?.let { maxOf(0L, it - hourlyUsed) },
            dailyRemainingSeconds = quota?.dailySeconds?.let { maxOf(0L, it - dailyUsed) },
        )
    }

    private data class QuotaUsed(val hourly: Long, val daily: Long)

    /**
     * 이 사용(startedAt 부터 seconds 초)이 플랜의 쿼터 안에 드는지 검사한다. 안 되면 QuotaExceededException,
     * 요청 하나가 쿼터보다 크면 RequestExceedsQuotaException. 되면 지금까지 쓴 1시간/1일 사용량(이 사용 제외)을 돌려준다.
     * 기록은 하지 않는다. 차감과 사용 가능 여부 조회가 같은 규칙을 쓴다.
     */
    private fun checkQuota(seat: Seat, service: AppService, quota: PlanService, startedAt: Instant, seconds: Long, now: Instant): QuotaUsed {
        val hourlyFrom = startedAt.minus(HOUR)
        val dayStart = startedAt.atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC)
        val dayEnd = dayStart.plus(Duration.ofDays(1))
        // 1시간 창은 시작 시각 - 1시간 이후에 시작된 모든 사용을 센다 (시작 시각이 더 늦은 사용도 포함해 과소 집계를 막는다)
        quota.hourlySeconds?.let { if (seconds > it) throw RequestExceedsQuotaException(QuotaWindow.HOURLY, it) }
        quota.dailySeconds?.let { if (seconds > it) throw RequestExceedsQuotaException(QuotaWindow.DAILY, it) }

        var hourlyRetry: Long? = null
        var hourlyUsed = 0L
        if (quota.hourlySeconds != null) {
            val events = usage.eventsSince(seat.contractPlanId, service.id, hourlyFrom)
            hourlyUsed = events.sumOf { it.seconds }
            val excess = hourlyUsed + seconds - quota.hourlySeconds!!
            if (excess > 0) hourlyRetry = hourlyRetryAfter(events, excess, startedAt)
        }

        var dailyRetry: Long? = null
        var dailyUsed = 0L
        if (quota.dailySeconds != null) {
            dailyUsed = usage.sumBetween(seat.contractPlanId, service.id, dayStart, dayEnd)
            if (dailyUsed + seconds > quota.dailySeconds!!) {
                dailyRetry = maxOf(1L, Duration.between(now, dayEnd).seconds)
            }
        }

        if (hourlyRetry != null || dailyRetry != null) {
            // 둘 다 초과면 더 오래 기다려야 하는 쪽을 알린다
            val (window, retry) = if ((dailyRetry ?: 0L) >= (hourlyRetry ?: 0L)) {
                QuotaWindow.DAILY to dailyRetry!!
            } else {
                QuotaWindow.HOURLY to hourlyRetry!!
            }
            log.debug(
                "service usage rejected: contractPlanId={} service={} window={} retryAfter={}",
                seat.contractPlanId, service.code, window, retry,
            )
            throw QuotaExceededException(window, retry)
        }
        return QuotaUsed(hourlyUsed, dailyUsed)
    }

    private data class Resolved(val service: AppService, val memberId: UUID, val seat: Seat, val quota: PlanService)

    /**
     * 사용자가 서비스를 쓸 수 있는 자격(서비스, 조직 구성원, 역할의 서비스 권한, 좌석, 플랜의 서비스 쿼터)을 확인한다.
     * 자격이 없으면 ApiException. 차감과 사용 가능 여부 조회가 같은 규칙을 쓰도록 한 곳에 둔다.
     */
    private fun resolveAccess(userId: UUID, orgId: UUID?, serviceCode: String, now: Instant): Resolved {
        // 1. 서비스
        val service = services.findByCode(serviceCode)
        if (service == null || service.status != "ACTIVE") throw ApiException(HttpStatus.NOT_FOUND, "service_not_found")
        if (service.internalOnly) throw ApiException(HttpStatus.BAD_REQUEST, "internal_service")

        // 2. 구성원 (여러 조직에 속하면 orgId 필요)
        val memberships = usage.findActiveMemberships(userId, orgId)
        val memberId = when {
            memberships.isEmpty() -> throw ApiException(HttpStatus.FORBIDDEN, "not_a_member")
            memberships.size > 1 -> throw ApiException(HttpStatus.BAD_REQUEST, "organization_required")
            else -> memberships.single()
        }

        // 3. 역할로 받은 서비스 권한
        if (!usage.memberHasService(memberId, service.id)) throw ApiException(HttpStatus.FORBIDDEN, "service_not_granted")

        // 4. 좌석(계약 플랜)과 플랜의 서비스 쿼터
        val seat = usage.findActiveSeat(memberId, now) ?: throw ApiException(HttpStatus.FORBIDDEN, "no_seat")
        val quota = planServices.findByPlanIdAndServiceId(seat.planId, service.id)
            ?: throw ApiException(HttpStatus.FORBIDDEN, "service_not_in_plan")
        return Resolved(service, memberId, seat, quota)
    }

    /**
     * 오래된 사용부터 1시간 창에서 빠지는 순서로 누적해, 누적이 초과분 이상이 되는 사용이 빠지는 시각까지 남은 초.
     * events 는 started_at 오름차순.
     */
    private fun hourlyRetryAfter(events: List<UsageEvent>, excess: Long, startedAt: Instant): Long {
        var freed = 0L
        for (e in events) {
            freed += e.seconds
            if (freed >= excess) return maxOf(1L, Duration.between(startedAt, e.startedAt.plus(HOUR)).seconds)
        }
        return HOUR.seconds // 도달하지 않음 (요청 하나가 쿼터보다 큰 경우는 앞에서 걸러짐)
    }
}

/** 서비스 사용 가능 여부 조회 결과. 자격이 없거나 쿼터가 소진되었으면 allowed=false 이고 reason 에 사유가 있다. */
data class AccessCheck(
    val allowed: Boolean,
    val reason: String?,
    val serviceCode: String,
    val memberId: UUID? = null,
    val contractPlanId: Long? = null,
    /** 지금 기준 남은 1시간/1일 쿼터(초). 제한이 없으면 null */
    val hourlyRemainingSeconds: Long? = null,
    val dailyRemainingSeconds: Long? = null,
    /** seconds 를 주고 쿼터 때문에 안 될 때: 쓸 수 있게 될 때까지 남은 초 */
    val retryAfterSeconds: Long? = null,
)

data class RefundResult(
    val usageId: Long,
    val requestKey: String?,
    /** 같은 requestKey 의 몇 번째 시도인지 (1부터) */
    val attempt: Int,
    /** 처음 차감한 시간(초) */
    val seconds: Long,
    /** 돌려준 시간(초) */
    val refundedSeconds: Long,
    /** 최종적으로 쿼터에 남는 시간(초) = seconds - refundedSeconds */
    val chargedSeconds: Long,
    /** 이미 환급된 기록이라 이번 요청에서는 바꾸지 않았으면 true */
    val alreadyRefunded: Boolean,
    /** 환급 후 현재 시각 기준 남은 1시간/1일 쿼터(초). 쿼터가 없으면 null */
    val hourlyRemainingSeconds: Long?,
    val dailyRemainingSeconds: Long?,
)

data class Seat(val contractPlanId: Long, val planId: Long)
data class StoredUsage(
    val id: Long,
    val contractPlanId: Long,
    val serviceId: Long,
    val memberId: UUID,
    val startedAt: Instant,
    val seconds: Long,
    val requestKey: String?,
    val attempt: Int,
    val refundedSeconds: Long,
    val refundedAt: Instant?,
    val refundReason: String?,
    val refundedBy: UUID?,
    val createdAt: Instant,
)

/** 관리자 조회용 사용 기록 */
data class UsageRecord(
    val usageId: Long,
    val contractPlanId: Long,
    val serviceCode: String?,
    val memberId: UUID,
    val startedAt: Instant,
    val seconds: Long,
    val requestKey: String?,
    val attempt: Int,
    val refundedSeconds: Long,
    val refundedAt: Instant?,
    val refundReason: String?,
    val refundedBy: UUID?,
    val createdAt: Instant,
)
data class UsageEvent(val startedAt: Instant, val seconds: Long)

/** 사용 시간 차감용 쿼리. 시각은 다른 테이블과 같이 UTC 의 LocalDateTime 으로 읽고 쓴다.
 *  쿼터 계산에는 환급분을 뺀 seconds - refunded_seconds 를 쓴다. */
@Repository
class ServiceUsageRepository(private val jdbc: JdbcTemplate) {

    private fun utc(i: Instant): LocalDateTime = LocalDateTime.ofInstant(i, ZoneOffset.UTC)

    /** 사용자의 활성 구성원 id (활성 조직만). orgId 를 주면 그 조직만 본다. */
    fun findActiveMemberships(userId: UUID, orgId: UUID?): List<UUID> {
        val sql = """
            SELECT m.id FROM organization_members m JOIN organizations o ON o.id = m.org_id
            WHERE m.user_id = ? AND m.status = 'ACTIVE' AND o.status = 'ACTIVE'
        """
        return if (orgId == null) {
            jdbc.queryForList(sql, String::class.java, userId.toString())
        } else {
            jdbc.queryForList("$sql AND m.org_id = ?", String::class.java, userId.toString(), orgId.toString())
        }.map(UUID::fromString)
    }

    /** 구성원이 같은 조직의 역할로 서비스 권한을 받았는지 */
    fun memberHasService(memberId: UUID, serviceId: Long): Boolean = jdbc.queryForObject(
        """
        SELECT COUNT(*) FROM member_roles mr
        JOIN organization_members m ON m.id = mr.member_id
        JOIN roles r ON r.id = mr.role_id AND r.org_id = m.org_id
        JOIN role_services rs ON rs.role_id = r.id
        WHERE mr.member_id = ? AND rs.service_id = ?
        """,
        Long::class.javaObjectType, memberId.toString(), serviceId,
    )!! > 0

    /** 구성원의 활성 좌석. 계약과 계약 플랜이 모두 활성이고 기간 안이어야 한다. */
    fun findActiveSeat(memberId: UUID, now: Instant): Seat? {
        val t = utc(now)
        return jdbc.query(
            """
            SELECT cp.id, cp.plan_id FROM seat_assignments sa
            JOIN contract_plans cp ON cp.id = sa.contract_plan_id
            JOIN contracts c ON c.id = cp.contract_id
            WHERE sa.member_id = ? AND sa.active = 1
              AND cp.status = 'ACTIVE' AND c.status = 'ACTIVE'
              AND cp.starts_at <= ? AND (cp.ends_at IS NULL OR cp.ends_at > ?)
              AND c.starts_at <= ? AND (c.ends_at IS NULL OR c.ends_at > ?)
            """,
            { rs, _ -> Seat(rs.getLong(1), rs.getLong(2)) },
            memberId.toString(), t, t, t, t,
        ).firstOrNull()
    }

    fun lockContractPlan(contractPlanId: Long) {
        jdbc.queryForList("SELECT id FROM contract_plans WHERE id = ? FOR UPDATE", Long::class.javaObjectType, contractPlanId)
    }

    private val eventColumns =
        "id, contract_plan_id, service_id, member_id, started_at, seconds, request_key, attempt, " +
            "refunded_seconds, refunded_at, refund_reason, refunded_by, created_at"

    private val eventMapper = RowMapper { rs, _ ->
        StoredUsage(
            id = rs.getLong(1),
            contractPlanId = rs.getLong(2),
            serviceId = rs.getLong(3),
            memberId = UUID.fromString(rs.getString(4)),
            startedAt = rs.getObject(5, LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
            seconds = rs.getLong(6),
            requestKey = rs.getString(7),
            attempt = rs.getInt(8),
            refundedSeconds = rs.getLong(9),
            refundedAt = rs.getObject(10, LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC),
            refundReason = rs.getString(11),
            refundedBy = rs.getString(12)?.let(UUID::fromString),
            createdAt = rs.getObject(13, LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
        )
    }

    /** 한 구성원이 보낸 같은 requestKey 의 모든 시도, attempt 오름차순 */
    fun findByRequestKey(contractPlanId: Long, serviceId: Long, memberId: UUID, requestKey: String): List<StoredUsage> = jdbc.query(
        "SELECT $eventColumns FROM service_usage_events " +
            "WHERE contract_plan_id = ? AND service_id = ? AND member_id = ? AND request_key = ? ORDER BY attempt",
        eventMapper, contractPlanId, serviceId, memberId.toString(), requestKey,
    )

    fun findEvent(id: Long): StoredUsage? =
        jdbc.query("SELECT $eventColumns FROM service_usage_events WHERE id = ?", eventMapper, id).firstOrNull()

    fun findMemberUserId(memberId: UUID): UUID? = jdbc.queryForList(
        "SELECT user_id FROM organization_members WHERE id = ?", String::class.java, memberId.toString(),
    ).firstOrNull()?.let(UUID::fromString)

    fun findPlanId(contractPlanId: Long): Long? = jdbc.queryForList(
        "SELECT plan_id FROM contract_plans WHERE id = ?", Long::class.javaObjectType, contractPlanId,
    ).firstOrNull()

    /** 아직 환급되지 않은 기록만 환급 처리한다. 반환값 0 이면 이미 환급된 기록이다. */
    fun markRefunded(id: Long, refundedSeconds: Long, now: Instant, reason: String?, refundedBy: UUID): Int = jdbc.update(
        "UPDATE service_usage_events SET refunded_seconds = ?, refunded_at = ?, refund_reason = ?, refunded_by = ? " +
            "WHERE id = ? AND refunded_at IS NULL",
        refundedSeconds, utc(now), reason, refundedBy.toString(), id,
    )

    /** from 보다 뒤에 시작된 사용, 시작 시각 오름차순 */
    fun eventsSince(contractPlanId: Long, serviceId: Long, from: Instant): List<UsageEvent> = jdbc.query(
        """
        SELECT started_at, seconds - refunded_seconds FROM service_usage_events
        WHERE contract_plan_id = ? AND service_id = ? AND started_at > ? AND seconds > refunded_seconds
        ORDER BY started_at, id
        """,
        { rs, _ -> UsageEvent(rs.getObject(1, LocalDateTime::class.java).toInstant(ZoneOffset.UTC), rs.getLong(2)) },
        contractPlanId, serviceId, utc(from),
    )

    fun sumSince(contractPlanId: Long, serviceId: Long, from: Instant): Long = jdbc.queryForObject(
        "SELECT COALESCE(SUM(seconds - refunded_seconds), 0) FROM service_usage_events WHERE contract_plan_id = ? AND service_id = ? AND started_at > ?",
        Long::class.javaObjectType, contractPlanId, serviceId, utc(from),
    )!!

    /** [from, to) 에 시작된 사용의 합계 */
    fun sumBetween(contractPlanId: Long, serviceId: Long, from: Instant, to: Instant): Long = jdbc.queryForObject(
        """
        SELECT COALESCE(SUM(seconds - refunded_seconds), 0) FROM service_usage_events
        WHERE contract_plan_id = ? AND service_id = ? AND started_at >= ? AND started_at < ?
        """,
        Long::class.javaObjectType, contractPlanId, serviceId, utc(from), utc(to),
    )!!

    fun insert(
        contractPlanId: Long,
        serviceId: Long,
        memberId: UUID,
        startedAt: Instant,
        seconds: Long,
        requestKey: String?,
        attempt: Int,
        now: Instant,
    ): Long {
        val keys = GeneratedKeyHolder()
        jdbc.update({ con ->
            con.prepareStatement(
                "INSERT INTO service_usage_events " +
                    "(contract_plan_id, service_id, member_id, started_at, seconds, request_key, attempt, created_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS,
            ).apply {
                setLong(1, contractPlanId)
                setLong(2, serviceId)
                setString(3, memberId.toString())
                setObject(4, utc(startedAt))
                setLong(5, seconds)
                setString(6, requestKey)
                setInt(7, attempt)
                setObject(8, utc(now))
            }
        }, keys)
        return keys.key!!.toLong()
    }
}
