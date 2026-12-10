package xyz.junproject.alert.notify

import org.slf4j.LoggerFactory
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * 웹훅으로 JSON 한 덩어리를 보내는 채널의 공통 부분 — 시간 제한 5초, 2xx가 아니면 실패.
 * 주소는 비밀값이다: 형식 오류든 연결 오류든 예외 문구에 주소가 들어가지 않게 고정 문구만 쓴다.
 */
abstract class WebhookChannel(
    final override val name: String,
    webhookUrl: String,
    private val objectMapper: ObjectMapper,
    private val timeout: Duration = Duration.ofSeconds(5),
) : NotificationChannel {
    private val uri: URI = runCatching { URI.create(webhookUrl.trim()) }.getOrNull()
        ?.takeIf { (it.scheme == "http" || it.scheme == "https") && !it.host.isNullOrBlank() }
        ?: throw IllegalArgumentException("$name webhook 주소의 형식이 틀렸다(http(s) 주소여야 한다)")
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val log = LoggerFactory.getLogger("alert")

    /** 꾸민 본문(디스코드 임베드 · 슬랙 블록) */
    protected abstract fun payload(notification: Notification): Map<String, Any>

    /** 글자 본문 — 꾸민 본문을 만들지 못했거나 받는 쪽이 400 으로 거절했을 때 보낸다 */
    protected abstract fun plainPayload(notification: Notification): Map<String, Any>

    /**
     * 꾸민 본문을 보낸다. 받는 쪽이 400(본문의 꼴이 틀렸다)으로 거절하면 글자 본문으로 바로 한 번 다시 보낸다 —
     * 그 밖의 4xx(주소 · 권한 · 속도 제한) · 5xx · 시간 제한 · 끊김에는 다시 보내지 않는다(글자로 바꿔도 같고, 같은 알림이 두 번 나갈 수 있다).
     */
    override fun send(notification: Notification) {
        val pretty = try {
            objectMapper.writeValueAsString(payload(notification))
        } catch (error: Exception) {
            log.warn("alert:alert:{} formatted body failed ({}) — sending plain text", name, error.javaClass.simpleName)
            null
        }
        var status = pretty?.let { post(it) }
        if (status == null || status == 400) {
            if (status == 400) log.warn("alert:alert:{} rejected formatted body (status 400) — resending as plain text", name)
            status = post(objectMapper.writeValueAsString(plainPayload(notification)))
        }
        if (status !in 200..299) throw WebhookFailure("$name webhook status $status", "status $status")
    }

    private fun post(body: String): Int {
        val request = HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return try {
            // 본문까지 포함해 시간 제한 안에 끝나야 한다
            client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).get(timeout.toMillis(), TimeUnit.MILLISECONDS).statusCode()
        } catch (error: InterruptedException) {
            throw error
        } catch (error: Exception) {
            val cause = error.cause ?: error
            throw WebhookFailure("$name webhook 에 닿지 못했다(${cause.javaClass.simpleName})", reasonOf(cause))
        }
    }

    private fun reasonOf(cause: Throwable): String = when (cause) {
        is java.util.concurrent.TimeoutException, is java.net.http.HttpTimeoutException -> "timeout"
        is java.net.ConnectException -> "unreachable"
        else -> "failed"
    }
}

/**
 * 웹훅 발송 실패. 문구는 지금까지와 같고, [reason] 은 밖(시험 발송의 응답)에 내도 되는 가린 사유다 —
 * `status <숫자>` 또는 갈래 낱말 하나(`timeout` · `unreachable` · `failed`). 주소 · 응답 본문은 어디에도 싣지 않는다.
 */
class WebhookFailure(message: String, val reason: String) : IllegalStateException(message)

/** 디스코드 마크다운에서 글자로만 — 역슬래시 · 대괄호를 막아 `[글](주소)` 링크로 풀리지 않게 */
private fun discordEscape(codePoint: Int): String = when (codePoint) {
    '\\'.code -> "\\\\"
    '['.code -> "\\["
    ']'.code -> "\\]"
    else -> asIs(codePoint)
}

/**
 * 디스코드 웹훅 — content 는 표시와 제목 한 줄(알림 미리보기에 보인다), 본문은 임베드에만:
 * "이름: 값" 줄은 칸(fields)으로, 그 밖의 줄은 설명(description)으로, 띠의 색은 심각도.
 * 한도(공식 문서 — 제목 256 · 설명 4096 · 칸 25개(이름 256 · 값 1024) · 임베드 글의 합 6000 · content 2000)를 넘으면 자르고 꼬리에 잘렸다고 적는다.
 * 멘션은 allowed_mentions 로 모두 끈다(글은 그대로 보인다).
 */
class DiscordChannel(webhookUrl: String, objectMapper: ObjectMapper, timeout: Duration = Duration.ofSeconds(5)) :
    WebhookChannel("discord", webhookUrl, objectMapper, timeout) {
    override fun payload(notification: Notification): Map<String, Any> {
        val prefix = "${marker(notification)} "                        // 표시의 대괄호는 링크가 되지 않는다(뒤에 빈칸) — 무력화하지 않는다
        val title = fit(oneLine(notification.title), 256, ::discordEscape)
        val lines = bodyLines(notification.body)
        var room = EMBED_TOTAL - title.length - TRUNCATION_NOTE.length   // 잘렸다는 꼬리의 자리는 늘 남겨 둔다
        var truncated = false                                            // 칸을 다 담지 못했다(제목 · 설명 · 값을 자른 것은 그 끝의 … 가 드러낸다)
        val embed = linkedMapOf<String, Any>("title" to title, "color" to severityColor(notification.severity))
        // 단순화: 문단은 모두 설명에, "이름: 값" 칸은 그 아래에 모은다 — 문단과 칸이 섞인 본문(하루 요약의 끝 두 줄 등)은 차례가 바뀐다, 차례가 뜻을 갖는 알림이 생기면 그 본문은 칸 없이 설명에 차례대로 둔다
        val paragraphs = lines.filterIsInstance<BodyLine.Text>().joinToString("\n") { it.text }
        if (paragraphs.isNotEmpty()) {
            val description = fit(paragraphs, minOf(4096, room), ::discordEscape)
            embed["description"] = description
            room -= description.length
        }
        val fields = mutableListOf<Map<String, Any>>()
        for (row in lines.filterIsInstance<BodyLine.Row>()) {
            val name = fit(row.name, 256, ::discordEscape)
            val value = fit(row.value, 1024, ::discordEscape)
            if (fields.size == 25 || name.length + value.length > room) { truncated = true; break }
            fields += mapOf("name" to name, "value" to value, "inline" to (value.length <= 40))
            room -= name.length + value.length
        }
        if (fields.isNotEmpty()) embed["fields"] = fields
        if (truncated) embed["footer"] = mapOf("text" to TRUNCATION_NOTE)
        return mapOf(
            "content" to prefix + title,                                 // 임베드 제목과 같은 한 줄(256자 안) — 2000자 안
            "embeds" to listOf(embed),
            "allowed_mentions" to NO_MENTIONS,
        )
    }

    override fun plainPayload(notification: Notification): Map<String, Any> = mapOf(
        "content" to "${marker(notification)} " + fit(notification.asText(), CONTENT_LIMIT - marker(notification).length - 1, ::discordEscape),
        "allowed_mentions" to NO_MENTIONS,
    )

    private companion object {
        const val CONTENT_LIMIT = 2000
        const val EMBED_TOTAL = 6000
        const val TRUNCATION_NOTE = "$TRUNCATED 잘림 — 디스코드 한도를 넘어 뒤를 줄였다"
        val NO_MENTIONS = mapOf("parse" to emptyList<String>())
    }
}

/** 슬랙 mrkdwn 에서 글자로만 — 공식 문서가 정한 세 글자(`&` `<` `>`)를 엔티티로 바꾸면 멘션 · 링크 문법(`<!channel>` · `<주소|글>`)으로 풀리지 않는다 */
private fun slackEscape(codePoint: Int): String = when (codePoint) {
    '&'.code -> "&amp;"
    '<'.code -> "&lt;"
    '>'.code -> "&gt;"
    else -> asIs(codePoint)
}

/**
 * 슬랙 인커밍 웹훅 — 블록(머리 · 본문)과 최상위 text(지금의 글 전체 — 알림 미리보기 · 화면 낭독기가 읽는다)를 함께.
 * 본문은 차례대로: 이어진 "이름: 값" 줄은 칸(fields, 섹션 하나에 10개까지)으로, 이어진 그 밖의 줄은 섹션 글(3000자씩 나눠)로.
 * 한도(공식 문서 — 블록 50 · header 150 · section 글 3000 · 칸 10개 · 칸 2000 · text 4000)를 넘으면 자르고 잘렸다고 적는다.
 * 슬랙 블록에는 색 띠가 없다 — 심각도는 머리의 표시 글로 드러난다.
 */
class SlackChannel(webhookUrl: String, objectMapper: ObjectMapper, timeout: Duration = Duration.ofSeconds(5)) :
    WebhookChannel("slack", webhookUrl, objectMapper, timeout) {
    override fun payload(notification: Notification): Map<String, Any> {
        val sections = mutableListOf<Map<String, Any>>()
        val texts = mutableListOf<String>()
        val rows = mutableListOf<BodyLine.Row>()
        fun flushTexts() {
            if (texts.isEmpty()) return
            escapedPieces(texts.joinToString("\n"), SECTION_TEXT_LIMIT, ::slackEscape).forEach { sections += section(it) }
            texts.clear()
        }
        fun flushRows() {
            rows.chunked(10).forEach { chunk -> sections += mapOf("type" to "section", "fields" to chunk.map { field(it) }) }
            rows.clear()
        }
        for (line in bodyLines(notification.body)) when (line) {
            is BodyLine.Row -> { flushTexts(); rows += line }
            is BodyLine.Text -> { flushRows(); texts += line.text }
        }
        flushTexts(); flushRows()

        val header = mapOf("type" to "header",
            "text" to mapOf("type" to "plain_text", "text" to fit(oneLine("${marker(notification)} ${notification.title}"), 150), "emoji" to true))
        val room = BLOCK_LIMIT - 2                                               // 머리 하나 · 잘렸다는 꼬리 하나의 자리
        val blocks = mutableListOf<Map<String, Any>>(header)
        blocks += sections.take(room)
        if (sections.size > room) {
            blocks += mapOf("type" to "context", "elements" to listOf(mrkdwn(TRUNCATION_NOTE)))
        }
        return mapOf("text" to fallbackText(notification), "blocks" to blocks)
    }

    override fun plainPayload(notification: Notification): Map<String, Any> = mapOf("text" to fallbackText(notification))

    private fun fallbackText(notification: Notification) = fit("${marker(notification)} ${notification.asText()}", TEXT_LIMIT, ::slackEscape)

    private fun section(text: String) = mapOf("type" to "section", "text" to mrkdwn(text))

    /**
     * mrkdwn 글 객체 — `verbatim: true` 로 슬랙의 자동 풀기를 끈다. 기본(false)이면 맨 글자 `@here` · `@channel` · `#채널` 이
     * 멘션 · 채널 링크로 풀린다(공식 문서: "special mentions like @here become notifications"). 블록의 모든 mrkdwn 은 이것으로 만든다.
     */
    private fun mrkdwn(text: String) = mapOf("type" to "mrkdwn", "text" to text, "verbatim" to true)

    private fun field(row: BodyLine.Row): Map<String, Any> {
        val name = "*${fit(row.name, Int.MAX_VALUE, ::slackEscape)}*\n"      // 이름은 40자 안이다(bodyLines)
        return mrkdwn(name + fit(row.value, FIELD_LIMIT - name.length, ::slackEscape))
    }

    private companion object {
        const val BLOCK_LIMIT = 50
        const val SECTION_TEXT_LIMIT = 3000
        const val FIELD_LIMIT = 2000
        const val TEXT_LIMIT = 4000
        const val TRUNCATION_NOTE = "$TRUNCATED 잘림 — 슬랙 한도를 넘어 뒤를 줄였다"
    }
}

internal fun marker(notification: Notification): String = when (notification.severity) {
    Notification.Severity.CRITICAL -> "[장애]"
    Notification.Severity.WARNING -> "[경고]"
    Notification.Severity.INFO -> "[알림]"
}
