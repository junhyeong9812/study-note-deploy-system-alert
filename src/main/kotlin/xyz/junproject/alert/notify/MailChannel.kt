package xyz.junproject.alert.notify

import jakarta.mail.MessagingException
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMultipart
import org.slf4j.LoggerFactory
import org.springframework.mail.MailParseException
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 메일 — 웹훅 채널이 모두 실패했을 때의 마지막 수단이자, 하루 한 번 요약의 두 번째 수신처.
 * 글자 본문(지금의 [Notification.asText])과 HTML 본문을 함께(multipart/alternative) 싣는다.
 * [renderHtml] 이 예외를 던지면 글자 메일로 보낸다 — 꾸밈 때문에 알림이 안 나가는 일이 없게.
 */
class MailChannel(
    private val sender: JavaMailSender,
    private val from: String,
    private val to: String,
    private val renderHtml: (Notification) -> String = { mailHtml(it, Instant.now()) },
) : NotificationChannel {
    override val name = "mail"
    private val log = LoggerFactory.getLogger("alert")

    override fun send(notification: Notification) {
        val subject = "${marker(notification)} ${notification.title}".take(200)
        val html = try {
            renderHtml(notification)
        } catch (error: Exception) {
            log.warn("alert:alert:mail html failed ({}) — sending plain text", error.javaClass.simpleName)
            null
        }
        if (html == null) {
            sender.send(SimpleMailMessage().apply {
                from = this@MailChannel.from
                setTo(this@MailChannel.to)
                this.subject = subject
                text = notification.asText()
            })
            return
        }
        // 조립의 실패(틀린 주소 설정 등)는 글자 메일 길(SimpleMailMessage → MimeMailMessage)과 같은 MailParseException 으로 —
        // 시험 발송의 사유(mail_failed)가 길에 따라 바뀌지 않게
        val message = try {
            sender.createMimeMessage().also { message ->
                MimeMessageHelper(message, Charsets.UTF_8.name()).apply {
                    setFrom(from)
                    setTo(to)
                    setSubject(subject)
                }
                // 글자가 앞 · HTML 이 뒤 — alternative 에서는 뒤의 것을 더 낫다고 보고 그릴 수 있는 앱은 HTML 을 그린다
                message.setContent(MimeMultipart("alternative", textPart(notification.asText(), "plain"), textPart(html, "html")))
            }
        } catch (error: MessagingException) {
            throw MailParseException(error)
        }
        sender.send(message)
    }

    private fun textPart(text: String, subtype: String) = MimeBodyPart().apply { setText(text, Charsets.UTF_8.name(), subtype) }
}

private val sentAtFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"))

private const val FONT = "font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','Apple SD Gothic Neo','Malgun Gothic',sans-serif;"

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

/**
 * 기본 메일 레이아웃 — 머리 띠(심각도 색 + 표시 + 제목) → 본문("이름: 값" 줄은 표의 두 칸, 그 밖의 줄은 문단) → 꼬리(보낸 시각 · 보낸 곳).
 * 폭 600px 의 한 단 · 인라인 스타일만 · 바깥 이미지 · 글꼴 · 스타일 파일을 부르지 않는다.
 * 바깥 바탕은 칠하지 않는다 — 메일 앱의 바탕(어두운 모드 포함) 위에 흰 카드가 놓인다.
 */
internal fun mailHtml(notification: Notification, sentAt: Instant): String = buildString {
    val color = "#%06x".format(severityColor(notification.severity))
    append("<!DOCTYPE html><html lang=\"ko\"><head><meta charset=\"utf-8\">")
    append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
    append("<meta name=\"color-scheme\" content=\"light\"><meta name=\"supported-color-schemes\" content=\"light\">")
    append("<title>study-note 알림</title></head>")
    append("<body style=\"margin:0;padding:0;\">")
    append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr><td align=\"center\" style=\"padding:16px 8px;\">")
    append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" ")
    append("style=\"max-width:600px;background-color:#ffffff;border:1px solid #d0d5dd;border-radius:8px;border-collapse:separate;\">")
    // 머리 띠
    append("<tr><td style=\"background-color:$color;color:#ffffff;padding:16px 20px;border-radius:7px 7px 0 0;$FONT\">")
    append("<div style=\"font-size:13px;font-weight:bold;letter-spacing:0.5px;\">${html(marker(notification))}</div>")
    append("<div style=\"font-size:18px;font-weight:bold;line-height:1.4;margin-top:4px;word-break:break-word;overflow-wrap:anywhere;\">")
    append(html(notification.title)).append("</div></td></tr>")
    // 본문
    val lines = bodyLines(notification.body)
    if (lines.isNotEmpty()) {
        append("<tr><td style=\"padding:16px 20px;color:#101828;font-size:15px;line-height:1.6;$FONT\">")
        val rows = mutableListOf<BodyLine.Row>()
        fun flushRows() {
            if (rows.isEmpty()) return
            append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"margin:0 0 12px;\">")
            for (row in rows) {
                append("<tr><td style=\"padding:6px 12px 6px 0;width:1%;white-space:nowrap;vertical-align:top;color:#475467;font-size:14px;border-bottom:1px solid #eaecf0;\">")
                append(html(row.name)).append("</td>")
                append("<td style=\"padding:6px 0;vertical-align:top;color:#101828;font-size:14px;border-bottom:1px solid #eaecf0;word-break:break-word;overflow-wrap:anywhere;\">")
                append(html(row.value)).append("</td></tr>")
            }
            append("</table>")
            rows.clear()
        }
        for (line in lines) when (line) {
            is BodyLine.Row -> rows += line
            is BodyLine.Text -> {
                flushRows()
                append("<p style=\"margin:0 0 12px;word-break:break-word;overflow-wrap:anywhere;\">").append(html(line.text)).append("</p>")
            }
        }
        flushRows()
        append("</td></tr>")
    }
    // 꼬리
    append("<tr><td style=\"padding:12px 20px;border-top:1px solid #eaecf0;color:#475467;font-size:12px;$FONT\">")
    append("보낸 시각 ${sentAtFormat.format(sentAt)} (KST) · study-note 알림 서버</td></tr>")
    append("</table></td></tr></table></body></html>")
}
