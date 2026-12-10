package xyz.junproject.alert.settings

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mail.javamail.JavaMailSenderImpl
import xyz.junproject.alert.notify.MailChannel
import java.time.Duration
import java.time.Instant

/**
 * 불변식 "시험 발송의 채널별 결과와 사유는 그대로다" — 메일 주소 설정이 틀렸을 때(From 이 깨졌거나 받는 이가 둘)의 사유는
 * 지금처럼 `mail_failed` 다(HTML 메일로 바꾼 뒤에도). 실제 JavaMailSenderImpl 을 쓰되 서버는 없다(127.0.0.1:1) —
 * 주소가 틀리면 주소 해석에서 끝나고, 주소가 맞으면 연결에서 끝난다. 실제 메일 서버로는 아무것도 나가지 않는다.
 */
class TestSendMailAddressReasonTest {
    private val now = Instant.parse("2026-12-10T03:00:00Z")

    private fun mailOutcome(from: String, to: String): ChannelOutcome {
        val sender = JavaMailSenderImpl().apply { host = "127.0.0.1"; port = 1; defaultEncoding = "UTF-8" }
        val result = TestSend(listOf(MailChannel(sender, from, to)), null, Duration.ofSeconds(30)) { now }.send("jun")
        assertInstanceOf(TestSendResult.Sent::class.java, result, "$result")
        return (result as TestSendResult.Sent).outcomes.single()
    }

    @Test
    fun `보내는 주소가 깨졌으면 시험 발송의 메일 사유는 mail_failed 다`() {
        val outcome = mailOutcome("alert <broken", "ops@example.com")
        assertFalse(outcome.delivered)
        assertEquals("mail_failed", outcome.reason)
    }

    @Test
    fun `받는 주소 칸에 둘이 쉼표로 들어 있으면 시험 발송의 메일 사유는 mail_failed 다`() {
        val outcome = mailOutcome("alert@example.com", "a@example.com, b@example.com")
        assertFalse(outcome.delivered)
        assertEquals("mail_failed", outcome.reason)
    }

    @Test
    fun `주소가 맞고 메일 서버에 닿지 못하면 사유는 mail_failed 다 - 견줄 기준`() {
        val outcome = mailOutcome("alert@example.com", "ops@example.com")
        assertFalse(outcome.delivered)
        assertEquals("mail_failed", outcome.reason)
    }
}
