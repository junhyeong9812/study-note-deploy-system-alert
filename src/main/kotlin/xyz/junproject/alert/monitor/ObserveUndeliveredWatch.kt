package xyz.junproject.alert.monitor

import tools.jackson.databind.JsonNode
import java.time.Duration

/**
 * 관측 서버의 미발송 감시 — 관측 서버가 알림 서버로 보내지 못한 알림이 쌓여 있는지를 관측 서버의 `/health` 본문에서 읽는다
 * (관측 서버는 보내지 못하는 처지라 스스로 알릴 수 없다).
 *
 * 감시 파일 · 판에 들지 않고 알림 서버가 스스로 더한다 — 주소는 기존 `observe` 감시가 쓰는 `MONITOR_OBSERVE_URL` 을 함께 쓰고,
 * 그 설정이 없으면 이 감시도 없다(새 필수 설정이 아니다). 바퀴 · 연속 실패 · 복구의 흐름은 다른 감시와 같다.
 *
 * 판정(`metrics.oldest_undelivered_alert_age_seconds` — 관측 서버가 센 초):
 * - 기준 이상이면 실패 · 기준 미만이거나 0 이면 정상 · `metrics.undelivered_alerts`(미발송 건수)가 0 이면 나이와 상관없이 정상
 *   (건수를 읽지 못하면 나이로 판정한다)
 * - 판정하지 않음: 닿지 못함 · 200 이 아님 · 본문이 JSON 이 아님 · 칸이 없음(옛 관측 서버) · 수가 아님 · 음수(관측 서버가 읽지 못함) —
 *   관측 서버가 죽은 것은 `observe` 감시가 알리고, 배포 순서의 사이(알림 서버만 새 판)에 거짓 알림을 내지 않는다
 */
object ObserveUndeliveredWatch {
    const val NAME = "observe-undelivered"
    /** 주소 설정의 이름 — 기존 `observe` 감시와 같은 것 */
    const val ADDRESS_VARIABLE = "MONITOR_OBSERVE_URL"
    val DEFAULT_THRESHOLD: Duration = Duration.ofSeconds(600)

    private const val FAILURE_LIMIT = 200
    /** 이유의 칸 사이 — 하루 요약의 대상 줄 · 메일이 이 기호에서 줄을 나눈다 */
    private const val SEPARATOR = " · "

    /** 주소 설정의 값이 http(s) 주소면 이 감시, 아니면 null(감시하지 않는다) */
    fun definitionFor(observeUrl: String?): MonitorDefinition? {
        val base = observeUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        return MonitorDefinition(NAME, base.trimEnd('/') + "/health", MonitorDefinition.Expectation.UNDELIVERED_ALERTS)
    }

    /** 200 으로 받은 본문의 판정 */
    fun judge(body: JsonNode, threshold: Duration): ProbeResult {
        val metrics = body.path("metrics")
        val ageNode = metrics.path("oldest_undelivered_alert_age_seconds")
        if (ageNode.isMissingNode || ageNode.isNull) return ProbeResult.notJudged("oldest_undelivered_alert_age_seconds 칸이 없다")
        if (!ageNode.isNumber) return ProbeResult.notJudged("oldest_undelivered_alert_age_seconds 가 수가 아니다")
        val age = ageNode.asLong()
        if (age < 0) return ProbeResult.notJudged("관측 서버가 미발송의 나이를 읽지 못했다")
        val countNode = metrics.path("undelivered_alerts")
        // 건수가 0 이면 나이와 상관없이 정상 — 건수를 읽지 못하면 나이로 판정한다
        if (age < threshold.seconds || (countNode.isIntegralNumber && countNode.asLong() == 0L)) return ProbeResult.HEALTHY
        val count = countNode.takeIf { it.isNumber && it.asLong() >= 0 }?.let { "${it.asLong()}건" } ?: "알 수 없음"
        val parts = mutableListOf("미발송: $count", "가장 오래된 것: ${readable(Duration.ofSeconds(age))} 전")
        // 마지막 실패: 가장 오래된 미발송 줄의 실패 까닭을 먼저, 비었거나 없으면(옛 관측 서버) 보내기 바퀴의 실패 — 판정에는 쓰지 않는다
        val failure = sequenceOf("oldest_undelivered_alert_last_failure", "last_dispatch_failure")
            .mapNotNull { field -> metrics.path(field).takeIf { it.isString }?.asString()?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() } }
            .firstOrNull()
        if (failure != null) parts += "마지막 실패: ${if (failure.length > FAILURE_LIMIT) failure.take(FAILURE_LIMIT) + "…" else failure}"
        return ProbeResult.failed(parts.joinToString(SEPARATOR))
    }

    fun downTitle() = "관측 서버의 알림이 나가지 못하고 있다"
    fun stillDownTitle(downFor: Duration) = "아직 관측 서버의 알림이 나가지 못하고 있다 (${readable(downFor)}째)"
    fun recoveredTitle() = "복구: 관측 서버의 알림 발송"

    /** 알림 본문 — 이유의 칸을 한 줄씩("이름: 값" — 채널이 표의 줄로 그린다). 마지막 실패의 글 안의 기호는 나누지 않는다 */
    fun body(reason: String) = reason.split(SEPARATOR, limit = 3).joinToString("\n")
}
