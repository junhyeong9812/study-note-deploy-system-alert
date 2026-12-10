package xyz.junproject.alert.settings

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import xyz.junproject.alert.AlertSchedule
import xyz.junproject.alert.event.EventIntake
import xyz.junproject.alert.monitor.HttpMonitorProbe
import xyz.junproject.alert.monitor.MonitorRound
import xyz.junproject.alert.notify.NotificationChannel
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

/**
 * 지금 설정 보기 · 시험 발송 · 감시 대상의 판(목록 · 한 판 · 새 판 · 되돌리기) · 한 번 불러 보기 — 어드민의 "알림 설정" 화면이 부른다.
 * 여럿이 쓰는 `ALERT_SECRET` 이 아니라 이 경로들만의 비밀값(`alert.settings-secret`)으로 연다. 비어 있거나 `alert.secret` 과 같은 값이면 늘 거절한다.
 * 인증이 무엇보다 먼저다 — 경로의 번호와 본문은 글로 받아 인증 뒤에 읽는다.
 * 어떤 비밀값(웹훅 주소 · 메일 계정 · 비밀값)도, 감시 대상의 호스트 · IP · 포트도 내지 않는다(주소는 설정 이름 + 경로로만).
 */
@RestController
class SettingsController(
    private val round: MonitorRound,
    private val intake: EventIntake,
    private val channels: List<NotificationChannel>,
    private val testSend: TestSend,
    private val objectMapper: ObjectMapper,
    private val revisions: MonitorRevisions,
    @Value("\${alert.settings-secret:}") private val settingsSecret: String,
    @Value("\${alert.secret:}") alertSecret: String,
    // 글로 받는다 — @Scheduled 는 `PT30S` 같은 기간 글도 받는데, 숫자로 바인딩하면 그 값에서 앱 전체가 뜨지 않는다
    @Value("\${alert.round-interval-ms:30000}") private val roundInterval: String,
    @Value("\${alert.summary-cron:0 0 9 * * *}") private val summaryCron: String,
) {
    /** 한 번 불러 보기 — 기한 3초(어드민의 호출 기한보다 짧게) */
    private val probe = HttpMonitorProbe(objectMapper, PROBE_TIMEOUT)
    private var lastProbeAt: Instant? = null   // 이 자리가 마지막으로 불러 본 시각([claimProbe] 안에서만)

    /**
     * 두 경로를 열 수 있는가 — 뜰 때 한 번 정한다. 비었으면 닫는다(빈 값끼리 맞지 않는다).
     * 여럿이 쓰는 `alert.secret` 과 같은 값이면 따로 둔 뜻이 없으므로 닫고 error 로그를 한 줄 남긴다(값은 싣지 않는다).
     */
    private val settingsOpen: Boolean = when {
        settingsSecret.isBlank() -> false
        settingsSecret == alertSecret -> {
            LoggerFactory.getLogger("alert").error(
                "alert:alert:ALERT_SETTINGS_SECRET is the same as ALERT_SECRET — /settings routes stay closed until it is set to a different value")
            false
        }
        else -> true
    }

    private fun authorized(request: HttpServletRequest): Boolean {
        val provided = request.getHeader(SETTINGS_HEADER) ?: return false
        // 닫혀 있으면 항상 거절, 비교는 상수 시간
        return settingsOpen && MessageDigest.isEqual(provided.toByteArray(), settingsSecret.toByteArray())
    }

    /** 틀린 값 · 없는 값 · 설정 안 됨 모두 같은 응답 — 어느 쪽인지 드러내지 않는다 */
    private fun unauthorized() = ResponseEntity.status(401).body(mapOf("success" to false, "error" to mapOf("code" to "unauthorized")))
    private fun invalid(detail: String) =
        ResponseEntity.status(422).body(mapOf("success" to false, "error" to mapOf("code" to "invalid_request", "detail" to detail)))

    @GetMapping("/settings")
    fun view(request: HttpServletRequest): ResponseEntity<out Any> {
        if (!authorized(request)) return unauthorized()
        val monitorSet = round.monitorSet   // 도는 판 — 한 번 읽어 칸이 서로 다른 판에서 오지 않게
        val monitors = monitorSet.definitions.map {
            mapOf("name" to it.name, "expect" to it.expect.name.lowercase(), "address" to (monitorSet.maskedAddresses[it.name] ?: ""))
        }
        val configured = channels.map { it.name }
        val channelViews = CHANNEL_KINDS.map { kind ->
            val order = configured.indexOf(kind).takeIf { it >= 0 }?.plus(1)
            mapOf("kind" to kind, "configured" to (order != null), "order" to order)
        }
        val rules = mapOf(
            "failure_threshold" to round.tracker.failureThreshold,
            "remind_every_seconds" to round.tracker.remindEvery.seconds,
            "event_suppress_seconds" to intake.suppressFor.seconds,
            "round_interval_seconds" to roundInterval.trim().toLongOrNull()?.div(1000),   // 숫자(ms)로 읽히지 않으면 이 칸만 null
            "summary_cron" to summaryCron,
            "summary_zone" to AlertSchedule.SUMMARY_ZONE,
        )
        return ResponseEntity.ok(mapOf("success" to true, "data" to mapOf(
            "monitors" to monitors, "channels" to channelViews, "rules" to rules, "active" to round.active,
            "revision" to monitorSet.revision, "latest_revision" to revisions.latestRevision(),
            "emergency" to (monitorSet.emergencyReason != null), "emergency_reason" to monitorSet.emergencyReason,
            "address_variables" to revisions.addressVariableNames)))
    }

    /** 본문을 읽는 것은 스프링이 먼저 한다(글 그대로) — JSON 해석과 입력 검사는 인증 뒤에 한다 */
    @PostMapping("/settings/test-send")
    fun testSend(request: HttpServletRequest, @RequestBody(required = false) body: String?): ResponseEntity<out Any> {
        if (!authorized(request)) return unauthorized()
        val requestedBy = requestedByIn(body) ?: return invalid("requested_by")
        return when (val result = testSend.send(requestedBy)) {
            is TestSendResult.Sent -> ResponseEntity.ok(mapOf("success" to true, "data" to mapOf(
                "results" to result.outcomes.map { mapOf("channel" to it.channel, "delivered" to it.delivered, "reason" to it.reason) },
                "rate_limit" to rateLimit(result.limitScope))))
            is TestSendResult.TooSoon -> {
                val seconds = ((result.retryAfter.toMillis() + 999) / 1000).coerceAtLeast(1)
                ResponseEntity.status(429).header("Retry-After", seconds.toString()).body(mapOf("success" to false,
                    "error" to mapOf("code" to "too_soon", "retry_after_seconds" to seconds),
                    "data" to mapOf("rate_limit" to rateLimit(result.limitScope))))
            }
        }
    }

    /** 판의 목록 — 최근 50(번호 내림차순) · 앞 번호 판과의 차이 · 적용 여부 */
    @GetMapping("/settings/revisions")
    fun revisionList(request: HttpServletRequest): ResponseEntity<out Any> {
        if (!authorized(request)) return unauthorized()
        val recent = revisions.recent(REVISION_LIST_LIMIT) ?: return storeUnavailable()
        return ResponseEntity.ok(mapOf("success" to true, "data" to mapOf("revisions" to recent.map { entry ->
            mapOf("id" to entry.row.id, "created_at" to entry.row.createdAt, "created_by" to entry.row.createdBy,
                "monitor_count" to entry.monitorCount, "applied" to (entry.row.appliedAt != null),
                "readable" to (entry.monitorCount != null),   // 판의 글이 깨져 있으면 대상 수 · 차이가 null(알 수 없음)
                "summary" to entry.difference?.let { mapOf("added" to it.added, "removed" to it.removed, "changed" to it.changed) })
        })))
    }

    /** 한 판 — 칸 넷과 가린 주소 */
    @GetMapping("/settings/revisions/{id}")
    fun revision(request: HttpServletRequest, @PathVariable id: String): ResponseEntity<out Any> {
        if (!authorized(request)) return unauthorized()
        val number = revisionNumber(id) ?: return notFound()
        return when (val found = revisions.find(number)) {
            is RevisionOutcome.Found -> ResponseEntity.ok(mapOf("success" to true, "data" to mapOf(
                "id" to found.row.id, "created_at" to found.row.createdAt, "created_by" to found.row.createdBy,
                "applied" to (found.row.appliedAt != null), "readable" to (found.lines != null), "monitors" to found.lines?.map { line ->
                    mapOf("name" to line.name, "address_variable" to line.addressVariable, "path" to line.path, "expect" to line.expect,
                        "address" to line.maskedAddress)
                })))
            else -> reply(found)
        }
    }

    /** 새 판 — `{requested_by, base_revision, monitors[]}`. 켜지는 것은 다음 감시 바퀴(30초 안)다. */
    @PostMapping("/settings/revisions")
    fun createRevision(request: HttpServletRequest, @RequestBody(required = false) body: String?): ResponseEntity<out Any> {
        if (!authorized(request)) return unauthorized()
        val node = objectIn(body) ?: return invalid("body")
        val requestedBy = node.path("requested_by").takeIf { it.isString }?.asString() ?: return invalid("requested_by")
        val base = baseRevisionIn(node) ?: return invalid("base_revision")
        val monitors = node.path("monitors").takeIf { it.isArray } ?: return invalid("monitors")
        return reply(revisions.create(requestedBy, base, MonitorRevisions.nodesOf(monitors).map(MonitorRevisions::lineOf)))
    }

    /** 되돌리기 — 그 판의 목록으로 새 판을 만든다 `{requested_by, base_revision}` */
    @PostMapping("/settings/revisions/{id}/restore")
    fun restoreRevision(request: HttpServletRequest, @PathVariable id: String, @RequestBody(required = false) body: String?): ResponseEntity<out Any> {
        if (!authorized(request)) return unauthorized()
        val node = objectIn(body) ?: return invalid("body")
        val requestedBy = node.path("requested_by").takeIf { it.isString }?.asString() ?: return invalid("requested_by")
        val base = baseRevisionIn(node) ?: return invalid("base_revision")
        val number = revisionNumber(id) ?: return notFound()
        return reply(revisions.restore(number, requestedBy, base))
    }

    /** 한 번 불러 보기 `{address_variable, path, expect}` — 저장 · 알림 없음 · 저장소가 없어도 된다. 이 자리에서 [PROBE_INTERVAL] 에 한 번. */
    @PostMapping("/settings/monitors/probe")
    fun probeMonitor(request: HttpServletRequest, @RequestBody(required = false) body: String?): ResponseEntity<out Any> {
        if (!authorized(request)) return unauthorized()
        val node = objectIn(body) ?: return invalid("body")
        val fields = listOf("address_variable", "path", "expect").map { field ->
            node.path(field).takeIf { it.isString }?.asString() ?: return invalid(field)
        }
        val (addressVariable, path, expect) = fields
        val errors = revisions.addressErrors(addressVariable, path, expect)
        if (errors.isNotEmpty()) return rejected(errors)
        claimProbe()?.let { retryAfter ->
            val seconds = ((retryAfter.toMillis() + 999) / 1000).coerceAtLeast(1)
            return ResponseEntity.status(429).header("Retry-After", seconds.toString()).body(mapOf("success" to false,
                "error" to mapOf("code" to "too_soon", "retry_after_seconds" to seconds),
                "data" to mapOf("rate_limit" to mapOf("interval_seconds" to PROBE_INTERVAL.seconds, "scope" to RateLimitScope.THIS_SLOT.name.lowercase()))))
        }
        val result = probe.check(revisions.definitionOf(addressVariable, path, expect, PROBE_NAME))
        return ResponseEntity.ok(mapOf("success" to true, "data" to mapOf("healthy" to result.healthy, "reason" to result.reason.ifEmpty { null })))
    }

    /** 간격 자리를 차지한다 — 차지했으면 null, 아니면 남은 시간 */
    @Synchronized
    private fun claimProbe(): Duration? {
        val now = Instant.now()
        val last = lastProbeAt
        if (last != null && now.isBefore(last.plus(PROBE_INTERVAL)) && !last.isAfter(now)) return Duration.between(now, last.plus(PROBE_INTERVAL))
        lastProbeAt = now
        return null
    }

    private fun reply(outcome: RevisionOutcome): ResponseEntity<out Any> = when (outcome) {
        is RevisionOutcome.Created -> ResponseEntity.status(201).body(mapOf("success" to true, "data" to mapOf("revision" to outcome.revision)))
        is RevisionOutcome.Stale -> ResponseEntity.status(409).body(mapOf("success" to false,
            "error" to mapOf("code" to "stale_revision", "latest_revision" to outcome.latest)))
        is RevisionOutcome.Rejected -> rejected(outcome.errors)
        RevisionOutcome.NoChange -> ResponseEntity.status(422).body(mapOf("success" to false, "error" to mapOf("code" to "no_change")))
        RevisionOutcome.NotFound -> notFound()
        RevisionOutcome.Unavailable -> storeUnavailable()
        is RevisionOutcome.Found -> error("한 판 읽기는 그 경로가 답한다")
    }

    private fun rejected(errors: List<FieldError>) = ResponseEntity.status(422).body(mapOf("success" to false, "error" to mapOf(
        "code" to "validation_failed", "errors" to errors.map { mapOf("index" to it.index, "field" to it.field, "code" to it.code) })))

    private fun notFound() = ResponseEntity.status(404).body(mapOf("success" to false, "error" to mapOf("code" to "not_found")))
    private fun storeUnavailable() = ResponseEntity.status(503).body(mapOf("success" to false, "error" to mapOf("code" to "store_unavailable")))

    /** 경로의 판 번호 — 1 이상의 정수 글만(아니면 null → 404) */
    private fun revisionNumber(id: String): Int? = id.takeIf { REVISION_NUMBER.matches(it) }?.toIntOrNull()

    private fun objectIn(body: String?): JsonNode? {
        if (body.isNullOrBlank()) return null
        return runCatching { objectMapper.readTree(body) }.getOrNull()?.takeIf { it.isObject }
    }

    /** 정수로 읽히는 base_revision 만(글 · 소수 · 너무 큰 수는 null) */
    private fun baseRevisionIn(node: JsonNode): Long? =
        node.path("base_revision").takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()

    /** `{"requested_by": "…"}` — 앞뒤 빈칸을 뗀 뒤 비었거나 [REQUESTED_BY_LIMIT] 자를 넘으면 null(조용히 자르지 않는다) */
    private fun requestedByIn(body: String?): String? {
        if (body.isNullOrBlank()) return null
        val node = runCatching { objectMapper.readTree(body) }.getOrNull() ?: return null
        val value = node.path("requested_by").takeIf { it.isString }?.asString()?.trim() ?: return null
        return value.takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= REQUESTED_BY_LIMIT }
    }

    private fun rateLimit(scope: RateLimitScope) =
        mapOf("interval_seconds" to testSend.interval.seconds, "scope" to scope.name.lowercase())

    companion object {
        const val SETTINGS_HEADER = "X-Alert-Settings-Secret"
        const val REQUESTED_BY_LIMIT = 200
        const val REVISION_LIST_LIMIT = 50
        private const val PROBE_NAME = "probe"
        private val PROBE_TIMEOUT: Duration = Duration.ofSeconds(3)
        private val PROBE_INTERVAL: Duration = Duration.ofSeconds(5)
        private val REVISION_NUMBER = Regex("^[1-9][0-9]{0,9}$")
        /** 채널의 종류 — 설정되지 않은 것도 늘 이 순서로 낸다(발송 순서와 같다) */
        val CHANNEL_KINDS = listOf("discord", "slack", "mail")
    }
}
