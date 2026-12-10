package xyz.junproject.alert.notify

import jakarta.mail.internet.InternetAddress
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * 메일 — 글자 본문과 HTML 본문을 함께(multipart/alternative) 싣는다 · 제목 줄은 지금과 글자까지 같다 ·
 * HTML 은 바깥 것을 부르지 않는다 · 알림의 글은 무력화된 글자로만 HTML 에 들어간다.
 */
class MailHtmlLayoutTest {
    private val sender = MimeRecordingMailSender()
    private val channel = MailChannel(sender, PrettyMarkers.MAIL_FROM, PrettyMarkers.MAIL_TO)

    private val testSendLike = Notification(
        "시험 알림",
        "알림 설정 화면에서 보낸 시험입니다 — 장애가 아닙니다.\n보낸 사람: jun\n시각: 2026-11-25 10:15:30 (KST)",
        Notification.Severity.INFO,
    )

    private fun sendAndRead(notification: Notification): ReadMail {
        channel.send(notification)
        assertEquals(0, sender.simpleMessages.size, "글자만의 메일(SimpleMailMessage)로 보냈다 — HTML 이 없다")
        return ReadMail(sender.mimeMessages.last())
    }

    @Test
    fun `메일은 multipart alternative 로 글자 본문과 HTML 본문을 함께 싣고 글자가 앞이다`() {
        val mail = sendAndRead(testSendLike)
        val plain = mail.textParts.single()
        val html = mail.htmlParts.single()
        assertTrue(plain.parentType?.match("multipart/alternative") == true, "글자 본문이 multipart/alternative 안에 없다: ${plain.parentType}")
        assertTrue(html.parentType?.match("multipart/alternative") == true, "HTML 본문이 multipart/alternative 안에 없다: ${html.parentType}")
        assertTrue(mail.leaves.indexOf(plain) < mail.leaves.indexOf(html), "alternative 에서 글자가 HTML 보다 앞이어야 한다(뒤가 더 선호된다)")
    }

    @Test
    fun `글자 본문은 지금의 asText 와 같다`() {
        for (notification in listOf(testSendLike, Notification("응답 없음: llm", "status 503", Notification.Severity.CRITICAL), Notification("제목만", ""))) {
            assertEquals(notification.asText(), sendAndRead(notification).text)
        }
    }

    @Test
    fun `제목 줄은 지금과 글자까지 같다 - 심각도 표시를 포함해`() {
        val cases = mapOf(
            Notification("응답 없음: llm", "status 503", Notification.Severity.CRITICAL) to "[장애] 응답 없음: llm",
            Notification("[ci-cd] 배포 실패", "", Notification.Severity.WARNING) to "[경고] [ci-cd] 배포 실패",
            Notification("복구: llm", "끊긴 시간 3분 0초", Notification.Severity.INFO) to "[알림] 복구: llm",
        )
        for ((notification, subject) in cases) assertEquals(subject, sendAndRead(notification).message.subject)
        val longTitle = "가".repeat(300)
        assertEquals("[경고] $longTitle".take(200), sendAndRead(Notification(longTitle, "x")).message.subject, "제목의 길이 한도가 지금과 다르다")
    }

    @Test
    fun `보내는 사람과 받는 사람은 지금과 같다`() {
        val message = sendAndRead(testSendLike).message
        assertEquals(listOf(PrettyMarkers.MAIL_FROM), message.from.map { (it as InternetAddress).address })
        assertEquals(listOf(PrettyMarkers.MAIL_TO), message.allRecipients.map { (it as InternetAddress).address })
    }

    @Test
    fun `글과 HTML 은 UTF-8 이고 한글이 깨지지 않는다`() {
        val mail = sendAndRead(Notification("하루 요약 — 모두 정상", "대상 3개: 정상 3, 장애 0, 확인 전 0\n끝내 못 보낸 알림 0건", Notification.Severity.INFO))
        for (part in mail.textParts + mail.htmlParts) {
            assertEquals("utf-8", part.contentType.getParameter("charset")?.lowercase(), "글자 집합이 UTF-8 이 아니다: ${part.contentType}")
        }
        assertTrue(mail.text.contains("끝내 못 보낸 알림 0건"))
        val visible = HtmlLook.visibleText(mail.html)
        assertTrue(visible.contains("하루 요약 — 모두 정상"), visible)
        assertTrue(visible.contains("끝내 못 보낸 알림 0건"), visible)
    }

    @Test
    fun `제목과 본문의 글이 HTML 의 보이는 글에 있다`() {
        val html = sendAndRead(Notification("응답 없음: llm", "status 503", Notification.Severity.CRITICAL)).html
        val visible = HtmlLook.visibleText(html)
        assertTrue(visible.contains("응답 없음: llm"), "제목이 HTML 본문(head 밖)에 없다: $visible")
        assertTrue(visible.contains("status 503"), "본문이 HTML 에 없다: $visible")
    }

    @Test
    fun `이름 콜론 값 꼴의 줄은 이름과 값이 같은 행에 있고 문장은 보이는 글에 있다`() {
        // 시안 A(대시보드형)로 바뀌며 '가장 안쪽 두 칸 · 문장은 <p>' 고정을 '같은 행 · 보이는 글'로 풀었다(계약의 변경)
        val html = sendAndRead(testSendLike).html
        assertTrue(HtmlLook.sameRow(html, "보낸 사람", "jun"), "'보낸 사람: jun' 의 이름과 값이 같은 행에 없다: ${HtmlLook.innermostRows(html)}")
        assertTrue(HtmlLook.sameRow(html, "시각", "2026-11-25 10:15:30 (KST)"), "'시각: …' 의 이름과 값이 같은 행에 없다: ${HtmlLook.innermostRows(html)}")
        val sentence = "알림 설정 화면에서 보낸 시험입니다 — 장애가 아닙니다."
        assertTrue(HtmlLook.visibleText(html).contains(sentence), "문장 줄이 보이는 글에 없다")
    }

    @Test
    fun `콜론이 여럿인 줄은 첫 콜론 빈칸에서만 나뉘고 값의 주소는 링크가 아니라 글자다`() {
        val html = sendAndRead(Notification("응답 없음: llm", "url: http://x:8080/a\n원인: 연결 거부: 포트 닫힘", Notification.Severity.CRITICAL)).html
        assertTrue(HtmlLook.sameRow(html, "url", "http://x:8080/a"), "${HtmlLook.innermostRows(html)}")
        assertTrue(HtmlLook.sameRow(html, "원인", "연결 거부: 포트 닫힘"), "${HtmlLook.innermostRows(html)}")
        assertEquals(emptyList<String>(), HtmlLook.tags(html).filter { it.contains("x:8080") }, "본문의 주소가 태그(링크)가 됐다")
    }

    @Test
    fun `HTML 은 바깥 것을 부르지 않는다 - 본문에 주소가 있어도 글자로만`() {
        val body = "참고: https://evil.example/pixel.png\n<img src=\"https://evil.example/track.gif\">\n" +
            "<link rel=\"stylesheet\" href=\"//evil.example/x.css\">\n<style>@import url(https://evil.example/y.css);</style>\n<script src=\"https://evil.example/z.js\"></script>"
        for (severity in Notification.Severity.entries) {
            val html = sendAndRead(Notification("응답 없음: llm", body, severity)).html
            assertEquals(emptyList<String>(), HtmlLook.externalReferences(html), "바깥 것을 부르는 자리가 있다($severity)")
            assertEquals(emptyList<String>(), HtmlLook.tags(html).filter { it.contains("evil.example") }, "본문의 주소가 태그에 들어갔다")
            assertTrue(HtmlLook.visibleText(html).contains("https://evil.example/pixel.png"), "본문의 주소가 글자로 남지 않았다")
        }
    }

    @Test
    fun `심각도에 따라 선 · 배지의 색이 다르다 - 세 심각도가 서로 다른 색 값`() {
        val colors = Notification.Severity.entries.associateWith { severity ->
            HtmlLook.colors(sendAndRead(Notification("응답 없음: llm", "status 503", severity)).html)
        }
        for (severity in Notification.Severity.entries) {
            val others = colors.filterKeys { it != severity }.values.flatten().toSet()
            assertTrue((colors.getValue(severity) - others).isNotEmpty(), "$severity 에만 있는 색이 없다: $colors")
        }
    }

    @Test
    fun `제목 본문의 태그 속성 따옴표 앰퍼샌드는 HTML 에서 풀리지 않고 글자로만 있다`() {
        val title = "<script>alert(1)</script> \"제목\" & <b>굵게</b>"
        val body = "<img src=x onerror=alert(1)>\n\"q\" & </td></tr></table>\n<a href=\"javascript:alert(1)\">y</a>\n[x](javascript:alert(1))\n이름: <i onmouseover=alert(1)>값</i>"
        val html = sendAndRead(Notification(title, body, Notification.Severity.CRITICAL)).html
        val tags = HtmlLook.tags(html)
        for (forbidden in listOf("alert(1)", "onerror", "onmouseover", "javascript:")) {
            assertEquals(emptyList<String>(), tags.filter { it.contains(forbidden, ignoreCase = true) }, "'$forbidden' 가 태그로 풀렸다")
        }
        assertEquals(emptyList<String>(), tags.filter { Regex("(?i)^</?script\\b").containsMatchIn(it) }, "알림의 글이 script 태그가 됐다")
        // 틀이 쓰는 <b> · <i> 는 있어도 된다 — 알림의 글이 태그로 풀렸는지는 아래 '보이는 글에 글자 그대로 남는가'로 본다
        assertEquals(emptyList<String>(), HtmlLook.bareAmpersands(html), "날 & 가 있다(엔티티로 바꾸지 않았다)")
        assertEquals(Regex("(?i)<td\\b").findAll(html).count(), Regex("(?i)</td\\s*>").findAll(html).count(), "본문의 </td> 가 표를 닫았다")
        val visible = HtmlLook.visibleText(html)
        for (piece in listOf("<script>alert(1)</script>", "\"제목\" & <b>굵게</b>", "<img src=x onerror=alert(1)>", "\"q\" & </td></tr></table>",
                "<a href=\"javascript:alert(1)\">y</a>", "[x](javascript:alert(1))", "<i onmouseover=alert(1)>값</i>")) {
            assertTrue(visible.contains(piece), "무력화된 글자로 남지 않았다(지웠거나 바꿨다): '$piece' — $visible")
        }
    }

    @Test
    fun `큰따옴표와 작은따옴표는 보이는 글 자리에서도 엔티티로만 있고 속성으로 새지 않는다`() {
        val html = sendAndRead(Notification("제목\"큰따옴표 제목'작은따옴표", "문단\"큰따옴표 문단'작은따옴표\n이름\"칸: 값'칸\"끝", Notification.Severity.WARNING)).html
        val doubleQuote = Regex("&quot;|&#34;|&#x22;", RegexOption.IGNORE_CASE)
        val singleQuote = Regex("&#39;|&#x27;|&apos;", RegexOption.IGNORE_CASE)
        for ((raw, double, single) in listOf(Triple("제목\"큰따옴표 제목'작은따옴표", "제목", "제목"), Triple("문단\"큰따옴표 문단'작은따옴표", "문단", "문단"))) {
            assertFalse(html.contains(raw), "따옴표가 날 글자로 들어갔다: $raw")
            assertTrue(Regex("${double}(${doubleQuote.pattern})큰따옴표").containsMatchIn(html), "'$double' 뒤의 큰따옴표가 &quot; 꼴이 아니다")
            assertTrue(Regex("${single}(${singleQuote.pattern})작은따옴표").containsMatchIn(html), "'$single' 뒤의 작은따옴표가 &#39; 꼴이 아니다")
        }
        assertFalse(html.contains("이름\"칸") || html.contains("값'칸\"끝"), "표 칸의 따옴표가 날 글자로 들어갔다")
        assertEquals(emptyList<String>(), HtmlLook.tags(html).filter { it.contains("따옴표") || it.contains("칸") && it.contains("값") }, "알림의 글이 태그(속성)에 들어갔다")
        val visible = HtmlLook.visibleText(html)
        for (piece in listOf("제목\"큰따옴표 제목'작은따옴표", "문단\"큰따옴표 문단'작은따옴표", "이름\"칸", "값'칸\"끝")) assertTrue(visible.contains(piece), "'$piece' 가 글자로 남지 않았다")
    }

    // ---- 깨지지 않고 나간다 ----

    @Test
    fun `빈 본문 한 줄 빈 줄 이모지 오른쪽에서 왼쪽 글자 아주 긴 낱말도 깨지지 않고 나간다`() {
        val cases = listOf(
            Notification("제목만", ""),
            Notification("한 줄", "status 503"),
            Notification("빈 줄", "첫 문단\n\n둘째 문단\n\n\n셋째"),
            Notification("이모지 🚨🔥", "서버 🔥 불남 👩‍💻", Notification.Severity.CRITICAL),
            Notification("שלום עולם", "مرحبا بالعالم\nא‮ב: ج"),
            Notification("긴 낱말", "a".repeat(5000)),
        )
        for (notification in cases) {
            val mail = sendAndRead(notification)
            assertEquals(notification.asText(), mail.text, "글자 본문이 다르다: ${notification.title}")
            val visible = HtmlLook.visibleText(mail.html)
            assertTrue(visible.contains(HtmlLook.collapse(notification.title)), "HTML 에 제목이 없다: ${notification.title}")
            for (line in notification.body.lines().filter { it.isNotBlank() && !it.contains(": ") }) {
                assertTrue(visible.contains(HtmlLook.collapse(line)), "HTML 에 '$line' 이 없다")
            }
        }
    }

    @Test
    fun `짝 없는 서로게이트 NUL 제어 글자 큰 본문이어도 글자 메일은 나간다`() {
        val odd = Notification("이상한 글 \uD800", "앞\u0000뒤\n\u0007종\n\uDC00\n" + "줄\n".repeat(20_000), Notification.Severity.WARNING)
        channel.send(odd)
        assertEquals(1, sender.sentCount, "메일이 나가지 않았다")
        val text = sender.mimeMessages.firstOrNull()?.let { ReadMail(it).text } ?: sender.simpleMessages.single().text!!
        assertTrue(text.contains("종"), "글자 본문이 비었다")
    }
}
