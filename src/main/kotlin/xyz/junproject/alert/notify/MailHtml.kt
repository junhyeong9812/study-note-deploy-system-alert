package xyz.junproject.alert.notify

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/*
 * 메일의 HTML 그리기 — 시안 A(대시보드형): 흰 카드 · 맨 위 심각도 색 선 · 심각도 배지(기호 + 낱말) · 큰 제목 ·
 * 하루 요약의 숫자 카드 · 대상의 줄(상태 점 · 이름 · 상태 칩 · 굵은 지속 시간) · 이름-값 상자 · 꼬리.
 *
 * 가장 무거운 규칙: 읽어 내지 못한 줄은 원래 글 그대로 그린다 — 본문의 어떤 줄도 사라지지 않는다.
 * 줄마다 따로, 줄 전체에 맞는 좁은 식으로만 읽는다(반쯤 맞은 줄은 꾸미지 않는다).
 * 숫자 카드 · 상태 칩 · 지속 시간은 본문(과 제목)의 그 글에서 읽은 것만 그린다 — 본문에 없는 수 · 낱말을 지어내지 않는다.
 * 바깥에서 온 글(이름 · 상태 뒤의 설명 · 사유 · 제목 · [출처])은 조각마다 무력화한다. 인라인 스타일만 · 이미지 없음.
 */

private val sentAtFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"))

private const val FONT = "font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','Apple SD Gothic Neo','Malgun Gothic','Noto Sans KR',sans-serif;"
private const val MONO = "font-family:'SFMono-Regular',Menlo,Consolas,'D2Coding','Noto Sans Mono CJK KR',monospace;"
/** 한글은 낱말 단위로 접고, 그래도 넘치는 긴 글(주소 · 긴 이름)은 아무 데서나 접는다 — 좁은 화면에서 카드 밖으로 넘치지 않게 */
private const val WRAP = "word-break:keep-all;overflow-wrap:anywhere;"
private const val TABLE = "role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\""

private const val TEXT = "#101828"
private const val MUTED = "#475467"
private const val LINE = "#eaecf0"
private const val SOFT_BG = "#f9fafb"

/** HTML 에 글자로만 들어가게 — 태그 · 속성 · 엔티티로 풀리지 않는다 */
private fun html(text: String): String = escapedPieces(text, Int.MAX_VALUE) { codePoint ->
    when (codePoint) {
        '&'.code -> "&amp;"
        '<'.code -> "&lt;"
        '>'.code -> "&gt;"
        '"'.code -> "&quot;"
        '\''.code -> "&#39;"
        else -> asIs(codePoint)
    }
}.firstOrNull().orEmpty()

/** 바깥에서 온 글 — 무력화하고 방향을 가둔다(오른쪽에서 왼쪽 글자 · 방향 제어 글자가 둘레의 배치를 뒤집지 않게) */
private fun outside(text: String) = "<bdi>${html(text)}</bdi>"

private fun hex(color: Int) = "#%06x".format(color)

/** 심각도의 배지 — 색만으로 말하지 않게 기호와 낱말을 함께. 옅은 바탕(강조 상자)도 여기서 */
private data class Look(val symbol: String, val word: String, val tint: String)

private fun lookOf(severity: Notification.Severity) = when (severity) {
    Notification.Severity.CRITICAL -> Look("✕", "장애", "#fef3f2")
    Notification.Severity.WARNING -> Look("▲", "경고", "#fffaeb")
    Notification.Severity.INFO -> Look("●", "알림", "#ecfdf3")
}

/** 대상의 상태 — 본문의 낱말(정상 · 장애 · 확인 전) 그대로 칩에 쓴다 */
private enum class TargetState(val word: String, val dot: String, val color: String, val tint: String) {
    UP("정상", "●", "#067647", "#ecfdf3"),
    DOWN("장애", "●", "#b42318", "#fef3f2"),
    UNKNOWN("확인 전", "○", "#475467", "#f2f4f7"),
}

/** 본문의 한 줄을 메일에서 그릴 꼴로 읽은 것 */
private sealed interface MailLine {
    /** 대상의 줄 — `- 이름: 정상|장애|확인 전 [지속 시간째] [— 설명 · 설명]` (또는 장애 묶음 제목 아래의 `- 이름: 사유`) */
    data class Target(val name: String, val state: TargetState, val duration: String?, val details: List<String>) : MailLine
    /** 하루 요약의 대상 수 줄을 읽었다 — 수는 카드로, 줄 머리(`대상 N개`)는 대상 목록의 이름표로 */
    data class TargetCount(val label: String) : MailLine
    /** 그 밖의 `이름: 값` 줄 */
    data class Pair(val name: String, val value: String) : MailLine
    /** 읽지 못한 줄 · 문장 — 원래 글 그대로 */
    data class Sentence(val text: String) : MailLine
}

private val COUNT_LINE = Regex("^대상 (\\d+)개: 정상 (\\d+), 장애 (\\d+), 확인 전 (\\d+)$")
private val DOWN_LINE = Regex("^지난 24시간: DOWN (\\d+)회(?:, .*)?$")
private val STATE_VALUE = Regex("^(정상|장애|확인 전)(?: ((?:\\d+시간 \\d+분|\\d+분 \\d+초|\\d+초|\\?)째))?(?: [—·] (.+))?$")
private val DOWN_GROUP_TITLE = Regex("^응답 없음: 대상 (\\d+)개$")
private val RECOVERED_TITLE = Regex("^복구: (.+)$")
private val RECOVERED_BODY = Regex("^끊긴 시간 (.+)$")
/** 출처 칩으로 읽는 제목의 꼴 `[출처] 나머지` — 제목 안의 줄바꿈(LF · CR · U+2028 · U+2029 · U+0085)까지 나머지로 읽는다 */
private val SOURCE_TITLE = Regex("(?s)^\\[([^\\]]+)\\] (.+)$")

/**
 * 다른 서버가 보낸 사건인가 — 제목이 `[` 로 시작한다(EventIntake 가 `[출처] ` 를 붙인다). 출처 꼴로 읽히지 않는 `[broken …` · `[]` 도,
 * 제목 가운데 줄바꿈이 있어도 사건이다. 감시의 꾸밈(숫자 카드 · 대상 줄의 점과 칩 · 굵은 지속 시간 · 복구 카드)은
 * 알림 서버가 스스로 만든 알림에만 그린다 — 바깥 서버가 감시 요약처럼 보이는 메일을 만들지 못하게.
 * 판정은 이 한 곳에서 한다(Notification 에 알림의 종류를 담는 칸이 없어 제목의 꼴로 가른다).
 */
// 알림 서버가 스스로 만드는 제목(응답 없음: · 복구: · 아직 응답 없음: · 하루 요약 — · 시험 알림 · 설정 변경: · alert.db 백업 …)은 `[` 로 시작하지 않는다
private fun fromAnotherServer(notification: Notification) = notification.title.startsWith("[")

/** 하루 요약인가 — DailySummary.compose 가 만드는 제목 `하루 요약 — …` 의 꼴(숫자 카드 · 대상 줄을 읽는 알림) */
private fun isDailySummary(notification: Notification) = notification.title.startsWith("하루 요약 — ")

/** "이름: 값" 의 이름으로 보는 길이의 상한 — 이보다 긴 앞부분은 문장 속의 콜론으로 보고 문장으로 둔다 */
private const val PAIR_NAME_LIMIT = 40

/**
 * 줄 하나를 읽는다. [monitored] = 대상 줄을 읽는 알림(하루 요약 · 장애 묶음) · [countLabel] = 카드로 쓴 대상 수 줄(이름표로 줄인다) ·
 * [downGroup] = 줄 수가 제목의 수와 맞는 장애 묶음(사유 줄도 장애 대상으로).
 */
private fun readLine(line: String, monitored: Boolean, countLabel: Boolean, downGroup: Boolean): MailLine {
    if (countLabel) COUNT_LINE.matchEntire(line)?.let { return MailLine.TargetCount("대상 ${it.groupValues[1]}개") }
    if (monitored && line.startsWith("- ")) {
        val item = line.removePrefix("- ")
        val split = item.indexOf(": ")
        val name = if (split > 0) item.substring(0, split).trim() else ""
        val value = if (split > 0) item.substring(split + 2).trim() else ""
        if (name.isNotEmpty() && value.isNotEmpty()) {
            val state = STATE_VALUE.matchEntire(value)
            if (state != null) {
                // 단순화: 상태 뒤의 설명은 " — " · " · " 에서 나눠 한 줄씩 그린다 — 나눔 기호 자체는 보이지 않고, 사유 안의 " — " 도 나뉜다, 사유의 문장이 나뉘어 읽기 어려운 일이 보이면 첫 나눔에서만 나눈다
                val details = state.groupValues[3].split(" — ", " · ").map { it.trim() }.filter { it.isNotEmpty() }
                return MailLine.Target(name, TargetState.entries.first { it.word == state.groupValues[1] },
                    state.groupValues[2].ifEmpty { null }, details)
            }
            // 장애 묶음(제목 "응답 없음: 대상 N개")의 줄은 모두 응답이 없는 대상이다 — 값은 사유 그대로
            if (downGroup) return MailLine.Target(name, TargetState.DOWN, null, listOf(value))
        }
    }
    val split = line.indexOf(": ")
    if (split > 0) {
        val name = line.substring(0, split).trim()
        val value = line.substring(split + 2).trim()
        if (name.isNotEmpty() && name.length <= PAIR_NAME_LIMIT && value.isNotEmpty()) return MailLine.Pair(name, value)
    }
    return MailLine.Sentence(line)
}

/** 숫자 카드 하나 — 큰 글(수 · 이름)과 그 아래 이름표. 한 칸 안에 둘 다 둔다 */
private data class Card(val big: String, val label: String, val color: String)

/**
 * 숫자 카드 — 하루 요약(제목 `하루 요약 — …`)의 대상 수 줄과 `지난 24시간: DOWN n회` 를 실제로 읽었을 때만(못 읽으면 그 카드는 없고 그 줄은 원래 글로 남는다).
 * 복구 알림은 제목의 대상 이름과 본문의 끊긴 시간 — 둘 다 읽었을 때만.
 */
private fun cardsOf(notification: Notification, lines: List<String>): List<Card> {
    val cards = mutableListOf<Card>()
    if (fromAnotherServer(notification)) return cards
    if (isDailySummary(notification)) {
        lines.firstNotNullOfOrNull { COUNT_LINE.matchEntire(it) }?.let { count ->
            cards += Card(count.groupValues[2], "정상", TargetState.UP.color)
            cards += Card(count.groupValues[3], "장애", TargetState.DOWN.color)
            cards += Card(count.groupValues[4], "확인 전", "#344054")      // 0 의 흐린 색(MUTED)과 갈리게 한 단 짙게
        }
        lines.firstNotNullOfOrNull { DOWN_LINE.matchEntire(it) }?.let { cards += Card(it.groupValues[1], "DOWN (24시간)", TEXT) }
    }
    if (cards.isEmpty()) {
        val target = RECOVERED_TITLE.matchEntire(notification.title)
        val downFor = lines.singleOrNull()?.let { RECOVERED_BODY.matchEntire(it) }
        if (target != null && downFor != null) {
            cards += Card(target.groupValues[1], "복구", TargetState.UP.color)
            cards += Card(downFor.groupValues[1], "끊긴 시간", TEXT)
        }
    }
    return cards
}

private fun StringBuilder.cardRow(cards: List<Card>) {
    append("<table $TABLE style=\"border-collapse:separate;\"><tr>")
    val width = (100 - 2 * (cards.size - 1)) / cards.size
    cards.forEachIndexed { index, card ->
        if (index > 0) append("<td width=\"8\" style=\"width:8px;font-size:0;line-height:0;\">&nbsp;</td>")
        append("<td valign=\"top\" width=\"$width%\" bgcolor=\"$SOFT_BG\" style=\"background-color:$SOFT_BG;border:1px solid $LINE;border-radius:10px;padding:12px 10px 10px;\">")
        val color = if (card.big.toLongOrNull() == 0L) MUTED else card.color      // 0 은 흐린 색 — '장애 0' 이 빨갛게 보이지 않게
        append("<div style=\"${FONT}font-size:24px;line-height:30px;font-weight:800;color:$color;$WRAP\">${html(card.big)}</div>")
        append("<div style=\"${FONT}font-size:12px;line-height:17px;color:$MUTED;margin-top:4px;$WRAP\">${html(card.label)}</div></td>")
    }
    append("</tr></table>")
}

private fun StringBuilder.targets(rows: List<MailLine.Target>) {
    append("<table $TABLE style=\"border:1px solid $LINE;border-radius:10px;border-collapse:separate;\">")
    rows.forEachIndexed { index, row ->
        val top = if (index > 0) "border-top:1px solid $LINE;" else ""
        val state = row.state
        append("<tr><td width=\"28\" valign=\"top\" style=\"${top}width:28px;padding:13px 0 13px 14px;color:${state.color};${FONT}font-size:14px;line-height:22px;\">${state.dot}</td>")
        append("<td valign=\"top\" style=\"${top}padding:13px 8px 13px 6px;\">")
        append("<div style=\"${FONT}font-size:15px;line-height:22px;font-weight:700;color:$TEXT;$WRAP\">${outside(row.name)}</div>")
        row.duration?.let {
            append("<div style=\"${FONT}font-size:14px;line-height:21px;font-weight:700;color:${state.color};margin-top:2px;$WRAP\">${html(it)}</div>")
        }
        for (detail in row.details) {
            append("<div style=\"${FONT}font-size:14px;line-height:21px;color:$MUTED;margin-top:2px;$WRAP\">${outside(detail)}</div>")
        }
        append("</td><td valign=\"top\" align=\"right\" style=\"${top}padding:13px 14px 13px 0;width:1%;\">")
        append("<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" align=\"right\"><tr>")
        append("<td bgcolor=\"${state.tint}\" style=\"background-color:${state.tint};color:${state.color};border-radius:999px;padding:3px 10px;")
        append("${FONT}font-size:12px;font-weight:700;line-height:18px;white-space:nowrap;\">${state.word}</td></tr></table></td></tr>")
    }
    append("</table>")
}

/** 이름-값 줄과 읽지 못한 줄의 상자 — 이름은 좁은 칸에서 접히고(긴 이름도 넘치지 않게) 값은 그 옆에 */
private fun StringBuilder.box(rows: List<MailLine>) {
    append("<table $TABLE style=\"border:1px solid $LINE;border-radius:10px;border-collapse:separate;\">")
    rows.forEachIndexed { index, row ->
        val top = if (index > 0) "border-top:1px solid $LINE;" else ""
        when (row) {
            is MailLine.Pair -> {
                append("<tr><td valign=\"top\" width=\"88\" style=\"${top}width:88px;padding:11px 8px 11px 14px;${FONT}font-size:13px;line-height:21px;color:$MUTED;$WRAP\">${outside(row.name)}</td>")
                append("<td valign=\"top\" style=\"${top}padding:11px 14px 11px 0;${FONT}font-size:14px;line-height:21px;color:$TEXT;$WRAP\">${outside(row.value)}</td></tr>")
            }
            is MailLine.Sentence ->
                append("<tr><td colspan=\"2\" style=\"${top}padding:11px 14px;${FONT}font-size:14px;line-height:21px;color:#344054;$WRAP\">${outside(row.text)}</td></tr>")
            else -> Unit
        }
    }
    append("</table>")
}

private fun StringBuilder.callout(sentences: List<MailLine.Sentence>, severity: Notification.Severity) {
    val tint = lookOf(severity).tint
    append("<table $TABLE><tr><td bgcolor=\"$tint\" style=\"background-color:$tint;border-left:4px solid ${hex(severityColor(severity))};")
    append("border-radius:0 8px 8px 0;padding:12px 16px;${FONT}font-size:15px;line-height:23px;color:$TEXT;$WRAP\">")
    for (sentence in sentences) append("<div>${outside(sentence.text)}</div>")
    append("</td></tr></table>")
}

private fun StringBuilder.gap(height: Int) = append("<div style=\"height:${height}px;line-height:${height}px;font-size:0;\">&nbsp;</div>")

/** 본문 — 숫자 카드(읽었을 때만) 뒤에 줄의 차례 그대로: 이어진 대상 줄은 대상 목록, 이어진 그 밖의 줄은 상자, 문장뿐인 본문은 강조 상자 */
private fun StringBuilder.body(notification: Notification) {
    val lines = notification.body.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val cards = cardsOf(notification, lines)
    if (cards.isNotEmpty()) {
        cardRow(cards)
        // 복구 카드는 본문 한 줄(끊긴 시간)을 그대로 담았다 — 그 줄을 다시 그리지 않는다
        if (cards.any { it.label == "끊긴 시간" }) return
    }
    // 장애 묶음은 대상 줄 수가 제목의 N 과 같을 때만 — 사유에 줄바꿈이 들어 없는 대상이 생기지 않게
    val downGroup = !fromAnotherServer(notification) && DOWN_GROUP_TITLE.matchEntire(notification.title)?.groupValues?.get(1)?.toIntOrNull() ==
        lines.count { it.startsWith("- ") && it.contains(": ") }
    // 대상 수 줄은 카드로 쓴 첫 줄만 이름표로 — 둘째부터는 원래 글 그대로
    val countIndex = if (cards.isNotEmpty()) lines.indexOfFirst { COUNT_LINE.matches(it) } else -1
    // 대상 줄(점 · 칩 · 지속 시간)로 읽는 것은 하루 요약과 줄 수가 맞는 장애 묶음의 본문뿐 — 그 밖의 '- x: 정상' 은 이름-값 줄로
    val readsTargets = isDailySummary(notification) || downGroup
    val read = lines.mapIndexed { index, line -> readLine(line, readsTargets, index == countIndex, downGroup) }
    if (read.isNotEmpty() && read.all { it is MailLine.Sentence }) {
        if (cards.isNotEmpty()) gap(20)
        callout(read.filterIsInstance<MailLine.Sentence>(), notification.severity)
        return
    }
    var first = cards.isEmpty()
    var index = 0
    while (index < read.size) {
        if (!first) gap(if (read[index] is MailLine.TargetCount) 20 else 14)
        first = false
        when (val line = read[index]) {
            is MailLine.TargetCount -> {
                append("<div style=\"${FONT}font-size:12px;font-weight:700;color:$MUTED;letter-spacing:0.4px;margin:0 0 8px;\">${html(line.label)}</div>")
                first = true
                index++
            }
            is MailLine.Target -> {
                val run = read.drop(index).takeWhile { it is MailLine.Target }.filterIsInstance<MailLine.Target>()
                targets(run)
                index += run.size
            }
            else -> {
                val run = read.drop(index).takeWhile { it is MailLine.Pair || it is MailLine.Sentence }
                box(run)
                index += run.size
            }
        }
    }
}

/**
 * 기본 메일 레이아웃(시안 A). 폭 600px 의 한 단(Outlook 데스크톱은 조건부 주석의 600px 고정 표) · 표 기반 · 인라인 스타일만 ·
 * 바깥 바탕은 칠하지 않는다 — 메일 앱의 바탕(어두운 모드 포함) 위에 흰 카드가 놓인다.
 */
internal fun mailHtml(notification: Notification, sentAt: Instant): String = buildString {
    val color = hex(severityColor(notification.severity))
    val look = lookOf(notification.severity)
    val sourced = SOURCE_TITLE.matchEntire(notification.title)
    val title = sourced?.groupValues?.get(2) ?: notification.title

    append("<!DOCTYPE html><html lang=\"ko\"><head><meta charset=\"utf-8\">")
    append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
    append("<meta name=\"color-scheme\" content=\"light\"><meta name=\"supported-color-schemes\" content=\"light\">")
    append("<title>study-note 알림</title></head><body style=\"margin:0;padding:0;\">")
    append("<table $TABLE><tr><td align=\"center\" style=\"padding:16px 8px;\">")
    append("<!--[if mso]><table role=\"presentation\" width=\"600\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr><td><![endif]-->")
    append("<table $TABLE bgcolor=\"#ffffff\" style=\"max-width:600px;background-color:#ffffff;border:1px solid #d0d5dd;border-radius:12px;border-collapse:separate;\">")
    // 맨 위 심각도 색 선
    append("<tr><td bgcolor=\"$color\" height=\"6\" style=\"background-color:$color;height:6px;line-height:6px;font-size:0;border-radius:11px 11px 0 0;\">&nbsp;</td></tr>")
    // 배지 · [출처] · study-note
    append("<tr><td style=\"padding:20px 24px 0;\"><table $TABLE><tr><td><table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>")
    append("<td bgcolor=\"$color\" style=\"background-color:$color;border-radius:999px;padding:5px 12px;${FONT}font-size:13px;line-height:18px;font-weight:800;color:#ffffff;white-space:nowrap;\">")
    append("${look.symbol}&nbsp;${look.word}</td>")
    if (sourced != null) {
        append("<td width=\"6\" style=\"width:6px;font-size:0;\">&nbsp;</td>")
        // 출처는 칩 칸 하나에 홀로 — 칸 자체의 dir="auto" 로 방향을 가둔다(<bdi> 를 겹치지 않는다)
        append("<td dir=\"auto\" bgcolor=\"#f2f4f7\" style=\"background-color:#f2f4f7;border-radius:999px;padding:5px 10px;${MONO}font-size:12px;line-height:18px;color:#344054;$WRAP\">")
        append(html(sourced.groupValues[1])).append("</td>")
    }
    append("</tr></table></td>")
    append("<td align=\"right\" valign=\"middle\" style=\"${FONT}font-size:12px;color:$MUTED;white-space:nowrap;\">study-note</td></tr></table></td></tr>")
    // 제목
    append("<tr><td style=\"padding:12px 24px 0;${FONT}font-size:22px;line-height:30px;font-weight:800;color:$TEXT;$WRAP\">${outside(title)}</td></tr>")
    // 본문
    append("<tr><td style=\"padding:18px 24px 24px;\">")
    body(notification)
    append("</td></tr>")
    // 꼬리
    append("<tr><td bgcolor=\"$SOFT_BG\" style=\"background-color:$SOFT_BG;border-top:1px solid $LINE;border-radius:0 0 11px 11px;padding:13px 24px;")
    append("${FONT}font-size:12px;line-height:18px;color:$MUTED;\">보낸 시각 ${sentAtFormat.format(sentAt)} (KST) · study-note 알림 서버</td></tr>")
    append("</table>")
    append("<!--[if mso]></td></tr></table><![endif]-->")
    append("</td></tr></table></body></html>")
}
