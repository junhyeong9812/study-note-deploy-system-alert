package xyz.junproject.alert.notify

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import xyz.junproject.alert.monitor.MonitorState
import xyz.junproject.alert.monitor.MonitorStatus
import xyz.junproject.alert.monitor.readable
import xyz.junproject.alert.settings.TestSend
import xyz.junproject.alert.summary.DailySummary
import java.time.Duration
import java.time.Instant

/**
 * 알림을 만드는 실제 일곱 가지(감시 넷 · 사건 접수 · 시험 발송 · 하루 요약)의 제목 · 본문 꼴에 바깥에서 온 글(표식)을 넣어
 * 세 채널 모두에서 무력화 · 한도 · 글자 본문을 본다. 감시 넷과 사건은 main 의 문자열 틀 그대로 만들고,
 * 하루 요약과 시험 발송은 실제 함수(DailySummary.compose · TestSend)로 만든다.
 */
class NotificationKindsNeutralizedTest {
    private val mapper = ObjectMapper()
    private val discord = ScriptedWebhook(PrettyMarkers.DISCORD_PATH, 204)
    private val slack = ScriptedWebhook(PrettyMarkers.SLACK_PATH, 200)
    private val mail = MimeRecordingMailSender()
    private val now = Instant.parse("2026-12-10T03:00:00Z")
    private val hostileName = "llm<script>alert(1)</script>"
    private val hostile = NotificationKinds.HOSTILE

    @AfterEach
    fun close() { discord.close(); slack.close() }

    private fun channels(): List<NotificationChannel> = listOf(
        DiscordChannel(discord.url, mapper), SlackChannel(slack.url, mapper), MailChannel(mail, PrettyMarkers.MAIL_FROM, PrettyMarkers.MAIL_TO),
    )

    /** MonitorRound.announce · EventIntake.accept · DailySummary.compose 의 꼴 (시험 발송은 아래에서 실제로 보낸다) */
    private fun kinds(): Map<String, Notification> = linkedMapOf(
        "monitor_down" to Notification("응답 없음: $hostileName", hostile, Notification.Severity.CRITICAL),
        "monitor_down 묶음" to Notification("응답 없음: 대상 2개", "- $hostileName: $hostile\n- backend: timeout", Notification.Severity.CRITICAL),
        "monitor_up" to Notification("복구: $hostileName", "끊긴 시간 ${readable(Duration.ofSeconds(180))}", Notification.Severity.INFO),
        "monitor_still_down" to Notification("아직 응답 없음: $hostileName (${readable(Duration.ofMinutes(30))}째)", hostile, Notification.Severity.CRITICAL),
        "event" to Notification("[ci-cd<!channel>] 배포 실패 @everyone <img src=x onerror=alert(1)>", hostile, Notification.Severity.WARNING),
        "daily_summary" to DailySummary.compose(
            linkedMapOf(
                hostileName to MonitorState(MonitorStatus.DOWN, 3, now.minusSeconds(600), now.minusSeconds(600), hostile),
                "front" to MonitorState(MonitorStatus.UP),
            ),
            emptyList(), emptyList(), 0, now,
        ),
    )

    private fun markerOf(notification: Notification) = when (notification.severity) {
        Notification.Severity.CRITICAL -> "[장애]"
        Notification.Severity.WARNING -> "[경고]"
        Notification.Severity.INFO -> "[알림]"
    }

    private fun sendAll(notification: Notification) {
        discord.bodies.clear(); slack.bodies.clear(); mail.mimeMessages.clear(); mail.simpleMessages.clear()
        channels().forEach { it.send(notification) }
    }

    private fun checkAllChannels(label: String, notification: Notification, pieces: List<String>) {
        // 디스코드
        val discordPayload = mapper.readTree(discord.bodies.single())
        DiscordLook.assertWithinLimits(discordPayload, "$label/discord")
        DiscordLook.assertMentionsOff(discordPayload, "$label/discord")
        assertEquals(emptyList<String>(), DiscordLook.maskedLinks(discordPayload), "$label/discord: 마크다운 링크가 살아 있다")
        val discordVisible = DiscordLook.visibleText(discordPayload)
        val content = discordPayload.path("content").asString()
        assertTrue(content.startsWith(markerOf(notification)), "$label/discord: content 가 표시로 시작하지 않는다: $content")
        assertFalse(content.contains('\n'), "$label/discord: content 가 한 줄이 아니다: $content")
        // 슬랙
        val slackPayload = mapper.readTree(slack.bodies.single())
        SlackLook.assertWithinLimits(slackPayload, "$label/slack")
        for (text in SlackLook.mrkdwnTexts(slackPayload) + slackPayload.path("text").asString()) {
            assertEquals(emptyList<String>(), SlackLook.controlLeftovers(text), "$label/slack: 제어 문자가 남았다: $text")
        }
        val slackVisible = SlackLook.visibleBlockText(slackPayload)
        SlackLook.assertMrkdwnVerbatim(slackPayload, "$label/slack")
        assertEquals("${markerOf(notification)} ${notification.asText()}", SlackLook.unescape(slackPayload.path("text").asString()),
            "$label/slack: 대체 text 가 (무력화를 풀면) 지금의 글 전체가 아니다")
        // 메일
        assertEquals(0, mail.simpleMessages.size, "$label/mail: HTML 없이 글자로만 보냈다")
        val read = ReadMail(mail.mimeMessages.single())
        assertEquals(notification.asText(), read.text, "$label/mail: 글자 본문이 asText 와 다르다")
        val html = read.html
        val tags = HtmlLook.tags(html)
        for (forbidden in listOf("alert(1)", "onerror", "javascript:", "evil.example")) {
            assertEquals(emptyList<String>(), tags.filter { it.contains(forbidden, ignoreCase = true) }, "$label/mail: '$forbidden' 가 태그로 풀렸다")
        }
        assertEquals(emptyList<String>(), HtmlLook.externalReferences(html), "$label/mail: 바깥 것을 부른다")
        assertEquals(emptyList<String>(), HtmlLook.bareAmpersands(html), "$label/mail: 날 & 가 있다")
        assertEquals(Regex("(?i)<td\\b").findAll(html).count(), Regex("(?i)</td\\s*>").findAll(html).count(), "$label/mail: 본문의 </td> 가 표를 닫았다")
        val mailVisible = HtmlLook.visibleText(html)

        for (piece in pieces) {
            assertTrue(mailVisible.contains(piece), "$label/mail: '$piece' 가 글자로 남지 않았다 — $mailVisible")
            assertTrue(slackVisible.contains(piece), "$label/slack: '$piece' 가 글자로 남지 않았다 — $slackVisible")
            assertTrue(discordVisible.contains(piece), "$label/discord: '$piece' 가 글자로 남지 않았다 — $discordVisible")
        }
    }

    @Test
    fun `감시 넷 · 사건 · 하루 요약의 실제 꼴에 바깥 글을 넣어도 세 채널 모두 무력화된 글자로만 나간다`() {
        for ((label, notification) in kinds()) {
            sendAll(notification)
            val pieces = if (label == "monitor_up") listOf("<script>alert(1)</script>") else NotificationKinds.HOSTILE_PIECES
            checkAllChannels(label, notification, pieces)
        }
    }

    @Test
    fun `시험 발송의 실제 알림도 세 채널 모두 꾸민 꼴로 무력화돼 나간다`() {
        val result = TestSend(channels(), null, Duration.ofSeconds(30)) { now }
            .send("jun <script>alert(1)</script> @everyone <!channel> [x](http://evil.example/a)")
        assertTrue(result is xyz.junproject.alert.settings.TestSendResult.Sent, "$result")
        val outcomes = (result as xyz.junproject.alert.settings.TestSendResult.Sent).outcomes
        assertTrue(outcomes.all { it.delivered }, "$outcomes")
        // 시험 발송은 요청의 이름을 먼저 가린다(TestSend.neutralized) — 꾸밈이 그 위에서도 깨지지 않는지와 틀의 글을 본다
        val notification = Notification("시험 알림",
            "알림 설정 화면에서 보낸 시험입니다 — 장애가 아닙니다.\n보낸 사람: ${TestSend.neutralized("jun <script>alert(1)</script> @everyone <!channel> [x](http://evil.example/a)")}\n" +
                "시각: 2026-12-10 12:00:00 (KST)", Notification.Severity.INFO)
        checkAllChannels("test_send", notification, listOf("시험 알림", "알림 설정 화면에서 보낸 시험입니다 — 장애가 아닙니다.", "2026-12-10 12:00:00 (KST)"))
    }
}
