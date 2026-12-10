package xyz.junproject.alert.notify

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * 슬랙 — 블록(머리 · 본문 칸)과 대체 text 를 함께 보낸다(알림 미리보기 · 화면 낭독기는 text 만 읽는다).
 * 한도(공식 문서)를 넘는 글은 자르고 잘렸음을 드러낸다 · mrkdwn 의 제어 문자(& < >)를 무력화한다.
 */
class SlackBlocksTest {
    private val mapper = ObjectMapper()
    private val receiver = ScriptedWebhook(PrettyMarkers.SLACK_PATH, 200)
    private val channel = SlackChannel(receiver.url, mapper)

    @AfterEach
    fun close() = receiver.close()

    private fun sendAndRead(notification: Notification): JsonNode {
        receiver.bodies.clear()
        channel.send(notification)
        assertEquals(1, receiver.bodies.size, "한 알림은 한 요청이어야 한다(거절이 없을 때)")
        return mapper.readTree(receiver.bodies.single())
    }

    @Test
    fun `알림은 blocks 와 대체 text 를 함께 싣고 대체 text 는 지금의 글 전체다`() {
        val payload = sendAndRead(Notification("응답 없음: llm", "status 503", Notification.Severity.CRITICAL))
        SlackLook.assertWithinLimits(payload, "slack")
        val blocksText = SlackLook.visibleBlockText(payload)
        assertTrue(blocksText.contains("응답 없음: llm") && blocksText.contains("status 503"), "블록에 제목 · 본문이 없다: $payload")
        assertEquals("[장애] 응답 없음: llm\nstatus 503", payload.path("text").asString(), "대체 text 가 지금의 글 전체가 아니다")
    }

    @Test
    fun `블록에 심각도가 드러난다 - 지금의 표시 글`() {
        for ((severity, marker) in listOf(Notification.Severity.CRITICAL to "[장애]", Notification.Severity.WARNING to "[경고]", Notification.Severity.INFO to "[알림]")) {
            val payload = sendAndRead(Notification("응답 없음: llm", "status 503", severity))
            assertTrue(SlackLook.visibleBlockText(payload).contains(marker), "$severity 블록에 $marker 가 없다: ${SlackLook.visibleBlockText(payload)}")
            assertTrue(payload.path("text").asString().contains(marker), "$severity 대체 text 에 $marker 가 없다")
        }
    }

    @Test
    fun `이름 콜론 값 줄의 이름과 값이 블록에 남는다`() {
        val payload = sendAndRead(Notification("시험 알림", "알림 설정 화면에서 보낸 시험입니다 — 장애가 아닙니다.\n보낸 사람: jun\n시각: 2026-11-25 10:15:30 (KST)\nurl: http://x:8080/a", Notification.Severity.INFO))
        SlackLook.assertWithinLimits(payload, "slack")
        val visible = SlackLook.visibleBlockText(payload)
        for (piece in listOf("알림 설정 화면에서 보낸 시험입니다 — 장애가 아닙니다.", "보낸 사람", "jun", "시각", "2026-11-25 10:15:30 (KST)", "url", "http://x:8080/a")) {
            assertTrue(visible.contains(piece), "'$piece' 가 없다: $visible")
        }
    }

    @Test
    fun `channel 류 멘션과 링크 꼴은 mrkdwn 과 대체 text 에서 무력화된다`() {
        val payload = sendAndRead(Notification("[ci] <!channel> 배포", "실패 <!here> <@U024BE7LH> <!subteam^S1|ops>\n<https://evil.example/a|여기> & 기타\n원인: <b>x</b> > y", Notification.Severity.CRITICAL))
        SlackLook.assertWithinLimits(payload, "slack")
        assertFalse(payload.has("link_names"), "link_names 가 멘션을 켠다")
        for (text in SlackLook.mrkdwnTexts(payload) + payload.path("text").asString()) {
            assertEquals(emptyList<String>(), SlackLook.controlLeftovers(text), "제어 문자가 남았다: $text")
        }
        assertEquals("[장애] [ci] <!channel> 배포\n실패 <!here> <@U024BE7LH> <!subteam^S1|ops>\n<https://evil.example/a|여기> & 기타\n원인: <b>x</b> > y",
            SlackLook.unescape(payload.path("text").asString()), "대체 text 가 (무력화를 풀면) 지금의 글 전체가 아니다")
        val visible = SlackLook.visibleBlockText(payload)
        for (piece in listOf("<!channel>", "<!here>", "<@U024BE7LH>", "<https://evil.example/a|여기> & 기타", "<b>x</b> > y")) {
            assertTrue(visible.contains(piece), "무력화된 글자로 남지 않았다(지웠다): '$piece' — $visible")
        }
    }

    @Test
    fun `블록의 모든 mrkdwn 글 객체는 verbatim true 다 - 맨 글자 here channel everyone 이 멘션으로 풀리지 않게`() {
        val payload = sendAndRead(Notification("[ci] @channel 배포 실패", "문단 @here @channel @everyone #general\n대상: llm @here\n원인: @channel 점검 @everyone", Notification.Severity.CRITICAL))
        SlackLook.assertWithinLimits(payload, "slack")
        val mrkdwn = SlackLook.textObjects(payload).filter { it.path("type").asString() == "mrkdwn" }
        val holding = mrkdwn.filter { node -> listOf("@here", "@channel", "@everyone").any { node.path("text").asString().contains(it) } }
        assertTrue(holding.isNotEmpty(), "준비: 맨 글자 멘션이 든 mrkdwn 객체가 없다 — 이 검사가 아무것도 보지 않는다: $payload")
        SlackLook.assertMrkdwnVerbatim(payload, "slack 맨 글자 멘션")
        assertFalse(payload.has("link_names"), "link_names 가 멘션을 켠다")
        val visible = SlackLook.visibleBlockText(payload)
        for (piece in listOf("@here", "@channel", "@everyone", "#general")) assertTrue(visible.contains(piece), "'$piece' 가 글자로 남지 않았다: $visible")
    }

    // ---- 한도: 넘치면 자르고 잘렸음을 드러낸다 ----

    private fun assertTruncationShown(payload: JsonNode, what: String) {
        val all = SlackLook.visibleBlockText(payload)
        assertTrue(PrettyMarkers.TRUNCATION_SIGNS.any { all.contains(it) }, "$what 이 잘렸다는 표시(${PrettyMarkers.TRUNCATION_SIGNS})가 블록에 없다")
    }

    @Test
    fun `제목 300자는 header 한도 150자 안으로 잘리고 잘렸다는 표시가 있다`() {
        val title = "제" + "목".repeat(298) + "끝"
        val payload = sendAndRead(Notification(title, "status 503", Notification.Severity.CRITICAL))
        SlackLook.assertWithinLimits(payload, "slack 긴 제목")
        assertFalse(SlackLook.textObjects(payload).any { it.path("text").asString().contains(title) }, "300자 제목이 그대로 블록에 있다")
        assertTruncationShown(payload, "제목")
    }

    @Test
    fun `본문 10000자는 한도 안으로 잘리고 잘렸다는 표시가 있다`() {
        val body = "시작 " + "가나다라마바사아자차".repeat(999) + " 끝표식"
        val payload = sendAndRead(Notification("하루 요약 — 장애 1개", body, Notification.Severity.WARNING))
        SlackLook.assertWithinLimits(payload, "slack 긴 본문")
        assertTrue(SlackLook.visibleBlockText(payload).contains("시작"))
        // section 하나는 3000자 — 블록 여럿으로 나눠 다 담았으면 자르지 않아도 된다. 덜 담았으면 잘렸다는 표시가 있어야 한다
        if (!SlackLook.visibleBlockText(payload).contains("끝표식")) assertTruncationShown(payload, "본문")
    }

    @Test
    fun `이름 콜론 값 줄 100개는 한도 안으로 담기고 넘치면 잘렸다는 표시가 있다`() {
        val body = (1..100).joinToString("\n") { "대상$it: 장애 ${it}분째 — status 503 connection refused by upstream gateway at edge proxy" }
        val payload = sendAndRead(Notification("응답 없음: 대상 100개", body, Notification.Severity.CRITICAL))
        SlackLook.assertWithinLimits(payload, "slack 줄 100개")
        val visible = SlackLook.visibleBlockText(payload)
        assertTrue(visible.contains("대상1"), "첫 줄이 남지 않았다")
        if (!visible.contains("대상100")) assertTruncationShown(payload, "줄")      // 다 담았으면(블록 50개 · 칸 한도 안) 표시가 없어도 된다
    }

    @Test
    fun `빈 본문 한 줄 빈 줄 이모지 오른쪽에서 왼쪽 글자 아주 긴 낱말도 한도 안의 블록으로 나간다`() {
        val cases = listOf(
            Notification("제목만", ""),
            Notification("한 줄", "status 503"),
            Notification("빈 줄", "첫 문단\n\n둘째 문단\n\n\n셋째"),
            Notification("콜론 여럿", "url: http://x:8080/a"),
            Notification("이모지 🚨🔥", "서버 🔥 불남 👩‍💻", Notification.Severity.CRITICAL),
            Notification("שלום עולם", "مرحبا بالعالم\nא‮ב: ج"),
            Notification("긴 낱말", "a".repeat(5000)),
        )
        for (notification in cases) {
            val payload = sendAndRead(notification)
            SlackLook.assertWithinLimits(payload, "slack '${notification.title}'")
            assertTrue(SlackLook.visibleBlockText(payload).contains(notification.title), "제목이 없다: ${notification.title}")
            assertTrue(payload.path("text").asString().contains(notification.title), "대체 text 에 제목이 없다: ${notification.title}")
        }
    }
}
