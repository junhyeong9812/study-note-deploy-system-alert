package xyz.junproject.alert.notify

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.Duration

/**
 * 불변식 "꾸밈 때문에 알림이 안 나가는 일이 없다" · "비밀값 · 웹훅 주소가 본문 · 로그에 실리지 않는다".
 * 채널이 꾸민 본문을 400 으로 거절하면(본문의 꼴이 틀렸다는 답) 같은 채널에 글자 본문(지금의 content / text 꼴)으로 바로 한 번 다시 보낸다.
 * 401 · 403 · 404 · 429 · 5xx · 시간 제한 · 끊김에는 다시 보내지 않는다(주소 · 권한 · 속도 제한은 글자로 바꿔도 같고, 같은 알림이 두 번 나갈 수 있다).
 */
@ExtendWith(OutputCaptureExtension::class)
class PrettyFallbackTest {
    private val mapper = ObjectMapper()
    private val opened = mutableListOf<AutoCloseable>()
    private val alarm = Notification("응답 없음: llm", "status 503", Notification.Severity.CRITICAL)
    private val plainText = "[장애] 응답 없음: llm\nstatus 503"

    @AfterEach
    fun close() { opened.forEach { runCatching { it.close() } } }

    private fun discordReceiver(vararg statuses: Int) = ScriptedWebhook(PrettyMarkers.DISCORD_PATH, *statuses).also { opened += it }
    private fun slackReceiver(vararg statuses: Int) = ScriptedWebhook(PrettyMarkers.SLACK_PATH, *statuses).also { opened += it }

    private fun isPlainDiscord(payload: JsonNode) = DiscordLook.embeds(payload).isEmpty()
    private fun isPlainSlack(payload: JsonNode) = SlackLook.blocks(payload).isEmpty()

    // ---- 400 으로 거절 → 글자 본문으로 한 번 다시 → 성공이면 그 채널로 나간 것 ----

    @Test
    fun `디스코드가 꾸민 본문을 400 으로 거절하면 글자 본문으로 한 번 다시 보내고 그것이 되면 성공이다`() {
        val discord = discordReceiver(400, 204)
        DiscordChannel(discord.url, mapper).send(alarm)                 // 예외 없이 끝나야 한다
        val (pretty, plain) = discord.payloads(mapper).also { assertEquals(2, it.size, "요청 수: ${discord.bodies}") }
        assertFalse(isPlainDiscord(pretty), "첫 요청이 꾸민 본문(embeds)이 아니다: $pretty")
        assertTrue(isPlainDiscord(plain), "다시 보낸 것에 embeds 가 남았다: $plain")
        assertEquals(plainText, plain.path("content").asString(), "다시 보낸 것이 지금의 글자 본문이 아니다")
        DiscordLook.assertMentionsOff(plain, "글자 본문으로 다시 보낸 디스코드")
    }

    @Test
    fun `슬랙이 꾸민 본문을 400 으로 거절하면 글자 본문으로 한 번 다시 보내고 그것이 되면 성공이다`() {
        val slack = slackReceiver(400, 200)
        SlackChannel(slack.url, mapper).send(alarm)
        val (pretty, plain) = slack.payloads(mapper).also { assertEquals(2, it.size, "요청 수: ${slack.bodies}") }
        assertFalse(isPlainSlack(pretty), "첫 요청이 꾸민 본문(blocks)이 아니다: $pretty")
        assertTrue(isPlainSlack(plain), "다시 보낸 것에 blocks 가 남았다: $plain")
        assertEquals(plainText, plain.path("text").asString(), "다시 보낸 것이 지금의 글자 본문이 아니다")
    }

    @Test
    fun `글자 본문으로 다시 보내 성공하면 그 채널로 나간 것이고 다음 채널로 넘어가지 않는다`() {
        val discord = discordReceiver(400, 204)
        val slack = slackReceiver(200)
        // 발송기의 채널당 재시도를 1회로 — 발송기의 재시도가 아니라 채널 안의 '글자로 한 번 다시'로 나갔는지를 본다
        val result = FallbackNotifier(listOf(DiscordChannel(discord.url, mapper), SlackChannel(slack.url, mapper)),
            attemptsPerChannel = 1, pause = {}).notify(alarm)
        assertEquals("discord", result.deliveredBy)
        assertEquals(2, discord.bodies.size, "꾸민 것 1 + 글자 1")
        assertEquals(0, slack.bodies.size, "다음 채널로 넘어갔다")
    }

    @Test
    fun `400 거절 뒤 글자 본문도 거절되면 실패로 치고 다음 채널로 넘어간다`() {
        val discord = discordReceiver(400)                               // 계속 400
        val slack = slackReceiver(200)
        val failure = assertThrows(WebhookFailure::class.java) { DiscordChannel(discord.url, mapper).send(alarm) }
        assertEquals(2, discord.bodies.size, "꾸민 것 1 + 글자 1 — 그 이상 다시 보내지 않는다")
        assertEquals("status 400", failure.reason)
        assertEquals("discord webhook status 400", failure.message)

        discord.bodies.clear()
        val result = FallbackNotifier(listOf(DiscordChannel(discord.url, mapper), SlackChannel(slack.url, mapper)),
            attemptsPerChannel = 1, pause = {}).notify(alarm)
        assertEquals("slack", result.deliveredBy)
        assertEquals(2, discord.bodies.size)
        assertEquals(1, slack.bodies.size)
        assertFalse(isPlainSlack(slack.payloads(mapper).single()), "다음 채널은 꾸민 본문으로 시작한다")
    }

    @Test
    fun `슬랙도 400 거절 뒤 글자 본문까지 거절되면 실패다`() {
        val slack = slackReceiver(400)
        val failure = assertThrows(WebhookFailure::class.java) { SlackChannel(slack.url, mapper).send(alarm) }
        assertEquals(2, slack.bodies.size)
        assertEquals("status 400", failure.reason)
    }

    // ---- 400 밖의 4xx 에는 다시 보내지 않는다(주소 · 권한 · 속도 제한은 글자로 바꿔도 같다) ----

    private fun assertNoResend(status: Int) {
        val discord = discordReceiver(status, 204)                       // 다시 보내면 성공하게 둔다 — 다시 보냈는지가 드러나게
        val discordFailure = assertThrows(WebhookFailure::class.java) { DiscordChannel(discord.url, mapper).send(alarm) }
        assertEquals(1, discord.bodies.size, "discord: $status 에 다시 보냈다")
        assertEquals("status $status", discordFailure.reason)
        val slack = slackReceiver(status, 200)
        val slackFailure = assertThrows(WebhookFailure::class.java) { SlackChannel(slack.url, mapper).send(alarm) }
        assertEquals(1, slack.bodies.size, "slack: $status 에 다시 보냈다")
        assertEquals("status $status", slackFailure.reason)
    }

    @Test
    fun `401 에는 다시 보내지 않는다 - 요청은 한 번`() = assertNoResend(401)

    @Test
    fun `403 에는 다시 보내지 않는다 - 요청은 한 번`() = assertNoResend(403)

    @Test
    fun `404 에는 다시 보내지 않는다 - 요청은 한 번`() = assertNoResend(404)

    @Test
    fun `429 에는 다시 보내지 않는다 - 속도 제한을 더 건드리지 않게 요청은 한 번`() = assertNoResend(429)

    // ---- 5xx · 시간 제한 · 연결 실패에는 다시 보내지 않는다 ----

    @Test
    fun `5xx 에는 글자 본문으로 다시 보내지 않는다 - 요청은 한 번`() {
        val discord = discordReceiver(500, 204)
        val failure = assertThrows(WebhookFailure::class.java) { DiscordChannel(discord.url, mapper).send(alarm) }
        assertEquals(1, discord.bodies.size, "5xx 에 다시 보냈다")
        assertEquals("status 500", failure.reason)

        val slack = slackReceiver(503, 200)
        assertThrows(WebhookFailure::class.java) { SlackChannel(slack.url, mapper).send(alarm) }
        assertEquals(1, slack.bodies.size, "5xx 에 다시 보냈다")
    }

    @Test
    fun `시간 제한에는 글자 본문으로 다시 보내지 않는다 - 요청은 한 번`() {
        val slack = slackReceiver(ScriptedWebhook.STALL)
        val failure = assertThrows(WebhookFailure::class.java) { SlackChannel(slack.url, mapper, Duration.ofMillis(300)).send(alarm) }
        assertEquals("timeout", failure.reason)
        Thread.sleep(300)                                                // 늦게 도착한 둘째 요청이 있으면 잡히게
        assertEquals(1, slack.bodies.size, "시간 제한 뒤에 다시 보냈다")

        val discord = discordReceiver(ScriptedWebhook.STALL)
        assertThrows(WebhookFailure::class.java) { DiscordChannel(discord.url, mapper, Duration.ofMillis(300)).send(alarm) }
        Thread.sleep(300)
        assertEquals(1, discord.bodies.size, "시간 제한 뒤에 다시 보냈다")
    }

    @Test
    fun `연결이 답 없이 끊기면 글자 본문으로 다시 보내지 않는다 - 연결은 한 번`() {
        val hangUp = HangUpReceiver(PrettyMarkers.DISCORD_PATH).also { opened += it }
        val failure = assertThrows(WebhookFailure::class.java) { DiscordChannel(hangUp.url, mapper, Duration.ofSeconds(2)).send(alarm) }
        Thread.sleep(200)
        assertEquals(1, hangUp.connections.get(), "응답 없는 실패에 다시 보냈다")
        assertFalse(failure.reason.startsWith("status"), failure.reason)

        val slackHangUp = HangUpReceiver(PrettyMarkers.SLACK_PATH).also { opened += it }
        assertThrows(WebhookFailure::class.java) { SlackChannel(slackHangUp.url, mapper, Duration.ofSeconds(2)).send(alarm) }
        Thread.sleep(200)
        assertEquals(1, slackHangUp.connections.get(), "응답 없는 실패에 다시 보냈다")
    }

    // ---- 비밀값 · 주소 ----

    @Test
    fun `거절과 다시 보내기를 거쳐도 웹훅 주소와 받는 쪽의 응답 본문이 본문 · 오류 문구 · 로그에 없다`(output: CapturedOutput) {
        val discord = discordReceiver(400)
        val slack = slackReceiver(400)
        val notifier = FallbackNotifier(listOf(DiscordChannel(discord.url, mapper), SlackChannel(slack.url, mapper)), attemptsPerChannel = 1, pause = {})
        val result = notifier.notify(alarm)
        assertFalse(result.delivered)
        val everything = discord.bodies + slack.bodies + result.failures + output.toString()
        for (text in everything) {
            assertFalse(text.contains(PrettyMarkers.LEAK_FRAGMENT), "비밀 조각이 새었다: $text")
            assertFalse(text.contains("127.0.0.1"), "주소가 새었다: $text")
        }
        assertEquals(4, discord.bodies.size + slack.bodies.size)
    }
}
