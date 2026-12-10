package xyz.junproject.alert.notify

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * 불변식 "꾸밈 때문에 알림이 안 나가는 일이 없다"의 메일 갈래 — HTML 을 만드는 부품(생성자의 마지막 인자 renderHtml)이
 * 예외를 던지면 글자 메일이 나간다(text/plain 만인 MIME 이든 SimpleMailMessage 든 — 받는 쪽의 글자 본문 = asText(), 제목 줄 그대로).
 *
 * 구현이 MailChannel(sender, from, to, renderHtml) 을 더하기 전에는 컴파일되지 않는다 —
 * 그래서 `.pending` 으로 두었다. 구현 워커가 인자를 더한 뒤 확장자를 `.kt` 로 되돌린다.
 */
class MailHtmlRenderFailureTest {
    private val sender = MimeRecordingMailSender()
    private val alarm = Notification("응답 없음: llm", "status 503\n대상: llm", Notification.Severity.CRITICAL)

    private fun sentText(): String =
        sender.mimeMessages.singleOrNull()?.let { ReadMail(it).text } ?: sender.simpleMessages.single().text!!

    private fun sentSubject(): String =
        sender.mimeMessages.singleOrNull()?.subject ?: sender.simpleMessages.single().subject!!

    @Test
    fun `HTML 을 만드는 부품이 예외를 던지면 글자 메일이 나간다 - 글자 본문과 제목 줄은 지금과 같다`() {
        var called = 0
        val channel = MailChannel(sender, PrettyMarkers.MAIL_FROM, PrettyMarkers.MAIL_TO, renderHtml = { called++; throw IllegalStateException("render broke") })
        channel.send(alarm)                                              // 예외 없이 끝나야 한다
        assertEquals(1, called, "HTML 부품을 부르지 않았다(생성자의 인자를 쓰지 않는다)")
        assertEquals(1, sender.sentCount, "메일이 한 통 나가야 한다: mime=${sender.mimeMessages.size} simple=${sender.simpleMessages.size}")
        assertEquals(alarm.asText(), sentText())
        assertEquals("[장애] 응답 없음: llm", sentSubject())
        sender.mimeMessages.singleOrNull()?.let { assertTrue(ReadMail(it).htmlParts.isEmpty(), "부품이 실패했는데 HTML 부분이 있다") }
    }

    @Test
    fun `HTML 부품이 돌려준 글이 HTML 본문이 된다 - 글자 본문은 그대로 함께`() {
        val channel = MailChannel(sender, PrettyMarkers.MAIL_FROM, PrettyMarkers.MAIL_TO, renderHtml = { "<p>바꿔 낀 틀: ${it.severity}</p>" })
        channel.send(alarm)
        val read = ReadMail(sender.mimeMessages.single())
        assertEquals("<p>바꿔 낀 틀: CRITICAL</p>", read.html.trim())
        assertEquals(alarm.asText(), read.text)
    }

    @Test
    fun `기존 세 인자 생성자는 기본 레이아웃으로 HTML 을 싣는다`() {
        MailChannel(sender, PrettyMarkers.MAIL_FROM, PrettyMarkers.MAIL_TO).send(alarm)
        val read = ReadMail(sender.mimeMessages.single())
        assertTrue(HtmlLook.visibleText(read.html).contains("status 503"), "기본 레이아웃이 아니다")
    }
}
