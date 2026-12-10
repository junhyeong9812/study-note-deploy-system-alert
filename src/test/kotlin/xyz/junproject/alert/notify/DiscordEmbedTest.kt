package xyz.junproject.alert.notify

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * 디스코드 — 임베드(색 띠 · 제목 · 본문 칸)로 보낸다. 한도(공식 문서)를 넘는 글은 잘라 잘렸음을 드러낸다 ·
 * 멘션은 allowed_mentions 로 모두 끈다 · 마크다운 링크로 풀리지 않는다.
 */
class DiscordEmbedTest {
    private val mapper = ObjectMapper()
    private val receiver = ScriptedWebhook(PrettyMarkers.DISCORD_PATH, 204)
    private val channel = DiscordChannel(receiver.url, mapper)

    @AfterEach
    fun close() = receiver.close()

    private fun sendAndRead(notification: Notification): JsonNode {
        receiver.bodies.clear()
        channel.send(notification)
        assertEquals(1, receiver.bodies.size, "한 알림은 한 요청이어야 한다(거절이 없을 때)")
        return mapper.readTree(receiver.bodies.single())
    }

    @Test
    fun `알림은 embeds 한 개 이상에 제목과 본문을 싣는다`() {
        val payload = sendAndRead(Notification("응답 없음: llm", "status 503", Notification.Severity.CRITICAL))
        DiscordLook.assertWithinLimits(payload, "discord")
        val embed = DiscordLook.embeds(payload).first()
        assertTrue(embed.path("title").asString().contains("응답 없음: llm"), "임베드 제목에 알림 제목이 없다: $embed")
        val bodyText = DiscordLook.embeds(payload).flatMap { DiscordLook.countedStrings(it) }.joinToString("\n")
        assertTrue(bodyText.contains("status 503"), "임베드(설명 또는 칸)에 본문이 없다: $payload")
    }

    @Test
    fun `이름 콜론 값 줄의 이름과 값이 임베드에 남는다`() {
        val payload = sendAndRead(Notification("시험 알림", "알림 설정 화면에서 보낸 시험입니다 — 장애가 아닙니다.\n보낸 사람: jun\n시각: 2026-11-25 10:15:30 (KST)\nurl: http://x:8080/a", Notification.Severity.INFO))
        DiscordLook.assertWithinLimits(payload, "discord")
        val visible = DiscordLook.visibleText(payload)
        for (piece in listOf("알림 설정 화면에서 보낸 시험입니다 — 장애가 아닙니다.", "보낸 사람", "jun", "시각", "2026-11-25 10:15:30 (KST)", "url", "http://x:8080/a")) {
            assertTrue(visible.contains(piece), "'$piece' 가 없다: $visible")
        }
    }

    @Test
    fun `심각도마다 임베드 색이 다르다`() {
        val colors = Notification.Severity.entries.associateWith { DiscordLook.colorOf(sendAndRead(Notification("응답 없음: llm", "status 503", it))) }
        assertTrue(colors.values.all { it != null }, "색이 없는 임베드가 있다: $colors")
        assertEquals(3, colors.values.toSet().size, "세 심각도의 색이 서로 다르지 않다: $colors")
    }

    @Test
    fun `대체 글 content 가 있다면 지금의 심각도 표시를 담는다`() {
        for ((severity, marker) in listOf(Notification.Severity.CRITICAL to "[장애]", Notification.Severity.WARNING to "[경고]", Notification.Severity.INFO to "[알림]")) {
            val content = sendAndRead(Notification("응답 없음: llm", "status 503", severity)).path("content")
            if (!content.isMissingNode && !content.isNull && content.asString().isNotEmpty()) {
                assertTrue(content.asString().contains(marker), "content 에 $marker 가 없다: $content")
            }
        }
    }

    @Test
    fun `멘션은 모두 끄고 마크다운 링크로 풀리지 않는다`() {
        val payload = sendAndRead(Notification("[ci] @everyone 배포 <@123>", "실패 @here <@&456> <!channel>\n[x](http://evil.example/a)\n원인: [여기](https://evil.example/b) 참고", Notification.Severity.CRITICAL))
        DiscordLook.assertWithinLimits(payload, "discord")
        DiscordLook.assertMentionsOff(payload, "discord")
        assertEquals(emptyList<String>(), DiscordLook.maskedLinks(payload), "마크다운 링크가 무력화되지 않았다")
        val visible = DiscordLook.visibleText(payload)
        for (piece in listOf("@everyone", "@here", "x", "http://evil.example/a", "여기")) assertTrue(visible.contains(piece), "'$piece' 가 사라졌다: $visible")
    }

    // ---- 한도: 넘치면 자르고 잘렸음을 드러낸다 ----

    private fun assertTruncationShown(payload: JsonNode, what: String) {
        val all = DiscordLook.rawTexts(payload).joinToString("\n")
        assertTrue(PrettyMarkers.TRUNCATION_SIGNS.any { all.contains(it) }, "$what 이 잘렸다는 표시(${PrettyMarkers.TRUNCATION_SIGNS})가 없다")
    }

    @Test
    fun `제목 300자는 임베드 제목 한도 256자 안으로 잘리고 잘렸다는 표시가 있다`() {
        val title = "제" + "목".repeat(298) + "끝"
        val payload = sendAndRead(Notification(title, "status 503", Notification.Severity.CRITICAL))
        DiscordLook.assertWithinLimits(payload, "discord 긴 제목")
        assertFalse(DiscordLook.rawTexts(payload).any { it.contains(title) }, "300자 제목이 잘리지 않고 그대로 있다")
        assertTruncationShown(payload, "제목")
    }

    @Test
    fun `본문 10000자는 한도 안으로 잘리고 잘렸다는 표시가 있다`() {
        val body = "시작 " + "가나다라마바사아자차".repeat(999) + " 끝표식"
        val payload = sendAndRead(Notification("하루 요약 — 장애 1개", body, Notification.Severity.WARNING))
        DiscordLook.assertWithinLimits(payload, "discord 긴 본문")
        assertTrue(DiscordLook.visibleText(payload).contains("시작"), "본문의 앞이 남지 않았다")
        assertFalse(DiscordLook.visibleText(payload).contains("끝표식"), "10000자 본문이 잘리지 않았다")
        assertTruncationShown(payload, "본문")
    }

    @Test
    fun `이름 콜론 값 줄 100개는 한도 안으로 잘리고 잘렸다는 표시가 있다`() {
        // 한 줄 80자 남짓 × 100 = 8000자 — 어떻게 담아도(설명이든 칸이든) 합계 6000자를 넘는다
        val body = (1..100).joinToString("\n") { "대상$it: 장애 ${it}분째 — status 503 connection refused by upstream gateway at edge proxy" }
        val payload = sendAndRead(Notification("응답 없음: 대상 100개", body, Notification.Severity.CRITICAL))
        DiscordLook.assertWithinLimits(payload, "discord 줄 100개")
        assertTrue(DiscordLook.visibleText(payload).contains("대상1:") || DiscordLook.visibleText(payload).contains("대상1 "), "첫 줄이 남지 않았다")
        assertFalse(DiscordLook.visibleText(payload).contains("대상100"), "줄 100개가 그대로 다 들어갔다")
        assertTruncationShown(payload, "줄")
    }

    @Test
    fun `빈 본문 한 줄 빈 줄 이모지 오른쪽에서 왼쪽 글자 아주 긴 낱말도 한도 안의 임베드로 나간다`() {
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
            DiscordLook.assertWithinLimits(payload, "discord '${notification.title}'")
            DiscordLook.assertMentionsOff(payload, "discord '${notification.title}'")
            assertTrue(DiscordLook.visibleText(payload).contains(notification.title), "제목이 없다: ${notification.title}")
        }
    }
}
