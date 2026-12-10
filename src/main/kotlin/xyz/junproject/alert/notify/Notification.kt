package xyz.junproject.alert.notify

/** 사람에게 보낼 알림 한 건 */
data class Notification(
    val title: String,
    val body: String,
    val severity: Severity = Severity.WARNING,
) {
    enum class Severity { INFO, WARNING, CRITICAL }

    /** 채널이 글자만 받을 때 쓰는 한 덩어리 */
    fun asText(): String = if (body.isBlank()) title else "$title\n$body"
}

/** 심각도의 색(0xRRGGBB) — 메일의 맨 위 선 · 배지와 디스코드 임베드의 띠가 같이 쓴다(슬랙 블록에는 색 칸이 없다) */
internal fun severityColor(severity: Notification.Severity): Int = when (severity) {
    Notification.Severity.CRITICAL -> 0xB42318   // 빨강
    Notification.Severity.WARNING -> 0xB54708    // 주황
    Notification.Severity.INFO -> 0x067647       // 초록
}

/** 웹훅 채널(디스코드 · 슬랙)의 꾸민 본문에서 본 본문의 한 줄 — "이름: 값" 꼴은 [Row](표의 두 칸), 그 밖은 [Text](문단) */
internal sealed interface BodyLine {
    data class Row(val name: String, val value: String) : BodyLine
    data class Text(val text: String) : BodyLine
}

/** "이름: 값" 의 이름으로 보는 길이의 상한 — 이보다 긴 앞부분은 문장 속의 콜론으로 보고 문단에 둔다 */
private const val ROW_NAME_LIMIT = 40

/**
 * 본문을 줄로 나눠 두 웹훅 채널이 같은 꼴로 그리게 한다(메일은 MailHtml.kt 가 따로 읽는다). 빈 줄은 뺀다. 첫 `": "` 에서 나누고(값의 `http://x:8080` 은 그대로),
 * 줄 앞의 목록 표시 `- `(여러 대상의 묶음 · 하루 요약의 대상 줄)는 이름에서 뗀다.
 */
internal fun bodyLines(body: String): List<BodyLine> = body.lines().filter { it.isNotBlank() }.map { line ->
    val trimmed = line.trim()
    val item = trimmed.removePrefix("- ")
    val split = item.indexOf(": ")
    val name = if (split > 0) item.substring(0, split).trim() else ""
    val value = if (split > 0) item.substring(split + 2).trim() else ""
    if (name.isNotEmpty() && name.length <= ROW_NAME_LIMIT && value.isNotEmpty()) BodyLine.Row(name, value) else BodyLine.Text(trimmed)
}

/** 잘렸다는 표시 — 한도를 넘어 자른 글의 끝에 단다 */
internal const val TRUNCATED = "…"

/** 글자 하나(코드 포인트)를 그대로 */
internal fun asIs(codePoint: Int): String = String(Character.toChars(codePoint))

/**
 * [raw] 를 글자마다 [escape] 로 바꿔 [limit] 글자(String.length) 안의 조각들로 나눈다 —
 * 무력화한 글자(`&amp;` · `\[`)나 서로게이트 짝을 가운데서 가르지 않는다.
 */
internal fun escapedPieces(raw: String, limit: Int, escape: (Int) -> String = ::asIs): List<String> {
    val pieces = mutableListOf<String>()
    val current = StringBuilder()
    raw.codePoints().forEach { codePoint ->
        val piece = escape(codePoint)
        if (current.isNotEmpty() && current.length + piece.length > limit) { pieces += current.toString(); current.clear() }
        current.append(piece)
    }
    if (current.isNotEmpty()) pieces += current.toString()
    return pieces
}

/** [raw] 를 무력화해 [limit] 글자 안으로 — 넘치면 앞을 남기고 끝에 [TRUNCATED] 를 단다 */
internal fun fit(raw: String, limit: Int, escape: (Int) -> String = ::asIs): String {
    val whole = escapedPieces(raw, Int.MAX_VALUE, escape).firstOrNull() ?: return ""
    if (whole.length <= limit) return whole
    return escapedPieces(raw, limit - TRUNCATED.length, escape).first() + TRUNCATED
}

/** 줄바꿈을 빈칸으로 — 한 줄이어야 하는 자리(디스코드 content · 슬랙 header) */
internal fun oneLine(text: String): String = text.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')

/** 발송 채널 하나(디스코드·슬랙·메일). 실패는 예외로 알린다. */
interface NotificationChannel {
    val name: String
    fun send(notification: Notification)
}

/** 어느 채널로 나갔는지, 또는 왜 못 나갔는지 */
data class DeliveryResult(val deliveredBy: String?, val failures: List<String>) {
    val delivered: Boolean get() = deliveredBy != null
}
