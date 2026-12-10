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
