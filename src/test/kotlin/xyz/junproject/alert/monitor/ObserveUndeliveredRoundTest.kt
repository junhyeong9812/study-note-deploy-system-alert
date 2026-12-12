package xyz.junproject.alert.monitor

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import tools.jackson.databind.ObjectMapper
import xyz.junproject.alert.incident.IncidentStore
import xyz.junproject.alert.notify.FallbackNotifier
import xyz.junproject.alert.notify.Notification
import xyz.junproject.alert.notify.NotificationChannel
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 명세 alert-path-watch 2절 [alert] — 감시 바퀴의 흐름(가짜 시계 · 진짜 HTTP 확인 · 가짜 관측 서버 · 가짜 알림 받는 쪽).
 * 기존 `observe` 감시(관측 서버의 /health 가 200 인가)와 새 미발송 감시가 같은 관측 서버를 함께 본다.
 */
@ExtendWith(OutputCaptureExtension::class)
class ObserveUndeliveredRoundTest {
    private class Inbox : NotificationChannel {
        override val name = "discord"
        val received = CopyOnWriteArrayList<Notification>()
        override fun send(notification: Notification) { received += notification }
    }

    private val inbox = Inbox()
    private val notifier = FallbackNotifier(listOf(inbox), pause = {}, worker = { it.run() })
    private var now: Instant = Instant.parse("2026-12-11T00:00:00Z")
    private val observe = FakeObserveHealth()

    @AfterEach
    fun stop() = observe.close()

    private val watchTitle = "관측 서버의 알림이 나가지 못하고 있다"
    private val recoveredTitle = "복구: 관측 서버의 알림 발송"

    private fun round(base: String = observe.base, store: IncidentStore? = null, probe: MonitorProbe = HttpMonitorProbe(ObjectMapper(), Duration.ofMillis(500)),
                      budget: Duration = Duration.ofSeconds(3)) =
        MonitorRound(listOf(MonitorDefinition("observe", "$base/health")), probe, MonitorTracker(), notifier, store, budget,
            ActiveSlot.always(), builtInWatches = listOf(ObserveUndeliveredWatch.definitionFor(base)!!), clock = { now })

    private fun store(directory: Path) =
        IncidentStore(JdbcTemplate(SingleConnectionDataSource("jdbc:sqlite:${directory.resolve("alert.db")}", true)))

    private fun MonitorRound.runTimes(times: Int) = repeat(times) { run(); now = now.plusSeconds(30) }
    private fun titles() = inbox.received.map { it.title }
    private fun MonitorRound.watchState() = snapshot().getValue(ObserveUndeliveredWatch.NAME)

    @Test
    fun `미발송이 십 분을 넘은 채 세 바퀴 이어지면 알림이 한 건 나간다`() {
        val round = round()
        observe.answer(600)
        round.runTimes(2)
        assertEquals(emptyList<String>(), titles(), "세 번 전에 알렸다")
        assertEquals(2, round.watchState().consecutiveFailures)
        round.runTimes(1)
        assertEquals(listOf(watchTitle), titles())
        assertEquals(MonitorStatus.DOWN, round.watchState().status)
        round.runTimes(5)
        assertEquals(listOf(watchTitle), titles(), "이어지는 문제를 또 알렸다")
        assertEquals(MonitorStatus.UP, round.snapshot().getValue("observe").status, "기존 observe 감시는 정상이어야 한다")
    }

    @Test
    fun `십 분 미만이 이어지면 알리지 않는다`() {
        val round = round()
        observe.answer(599)
        round.runTimes(6)
        assertEquals(emptyList<String>(), titles())
        assertEquals(MonitorStatus.UP, round.watchState().status)
        assertEquals(0, round.watchState().consecutiveFailures)
    }

    @Test
    fun `알림에 건수와 나이와 마지막 실패의 까닭을 싣는다`(@TempDir directory: Path) {
        val store = store(directory)
        val round = round(store = store)
        observe.answer(725, count = 32, failure = "alert server answered 401 unauthorized")
        round.runTimes(3)
        val alert = inbox.received.single()
        assertEquals(watchTitle, alert.title)
        val lines = alert.body.lines()
        assertTrue(lines.any { it.contains("32건") }, "건수: ${alert.body}")
        assertTrue(lines.any { it.contains("12분 5초") }, "나이: ${alert.body}")
        assertTrue(lines.any { it.contains("alert server answered 401 unauthorized") }, "마지막 실패의 까닭: ${alert.body}")
        assertNotEquals(Notification.Severity.INFO, alert.severity, "문제를 정보로 알렸다")
        // 억제 key 는 이 감시의 고유한 값 하나
        val recorded = store.recent(10).single()
        assertEquals(ObserveUndeliveredWatch.NAME, recorded.key)
        assertEquals(watchTitle, recorded.title)
    }

    @Test
    fun `알림에 건수를 못 읽으면 알 수 없음을 싣고 까닭이 없으면 그 줄이 없다`() {
        val round = round()
        observe.answer(900, count = null, failure = null)
        round.runTimes(3)
        val alert = inbox.received.single()
        assertTrue(alert.body.contains("알 수 없음"), alert.body)
        assertFalse(alert.body.contains("마지막 실패"), alert.body)
        assertTrue(alert.body.contains("15분 0초"), alert.body)
    }

    @Test
    fun `알림 본문의 마지막 실패에 가장 오래된 미발송의 까닭이 실린다`() {
        val round = round()
        observe.answer(900, count = 4, failure = "ConnectException", oldestFailure = "not_configured")
        round.runTimes(3)
        val alert = inbox.received.single()
        assertEquals(watchTitle, alert.title)
        assertEquals(listOf("미발송: 4건", "가장 오래된 것: 15분 0초 전", "마지막 실패: not_configured"), alert.body.lines())
        assertFalse(alert.body.contains("ConnectException"), "보내기 실패의 까닭까지 실었다: ${alert.body}")
    }

    @Test
    fun `공백이 든 까닭도 알림 본문의 마지막 실패에 그대로 실린다`() {
        val round = round()
        observe.answer(900, count = 4, oldestFailure = "http 503")
        round.runTimes(3)
        assertEquals(listOf("미발송: 4건", "가장 오래된 것: 15분 0초 전", "마지막 실패: http 503"), inbox.received.single().body.lines())
    }

    @Test
    fun `옛 관측 서버면 알림 본문의 마지막 실패에 보내기 실패의 까닭이 실린다`() {
        val round = round()
        observe.answer(900, count = 4, failure = "ConnectException")
        round.runTimes(3)
        assertEquals(listOf("미발송: 4건", "가장 오래된 것: 15분 0초 전", "마지막 실패: ConnectException"), inbox.received.single().body.lines())
    }

    @Test
    fun `미발송이 풀리면 해소로 판정한다`() {
        val round = round()
        observe.answer(900)
        round.runTimes(3)                       // 60초 시점에 문제(DOWN)
        observe.answer(0, count = 0)
        round.runTimes(1)                       // 90초에 해소
        assertEquals(listOf(watchTitle, recoveredTitle), titles())
        assertTrue(inbox.received.last().body.contains("30초"), inbox.received.last().body)
        assertEquals(MonitorStatus.UP, round.watchState().status)
        round.runTimes(3)
        assertEquals(2, inbox.received.size, "해소를 또 알렸다: ${titles()}")
    }

    @Test
    fun `십 분 미만으로 내려와도 해소로 판정한다`() {
        val round = round()
        observe.answer(600)
        round.runTimes(3)
        observe.answer(599)
        round.runTimes(1)
        assertEquals(listOf(watchTitle, recoveredTitle), titles())
    }

    @Test
    fun `판정하지 않음이 끼어도 거짓 알림이 나가지 않는다`() {
        val round = round()
        observe.answer(600)
        round.runTimes(2)                                      // 실패 2
        observe.status = 503                                   // 관측 서버가 잠깐 200 이 아니다(observe 감시는 실패 2 까지만)
        round.runTimes(2)
        assertEquals(2, round.watchState().consecutiveFailures, "판정하지 않은 바퀴가 연속 실패 수를 바꿨다")
        assertEquals(MonitorStatus.UNKNOWN, round.watchState().status)
        observe.answer(0, count = 0)
        round.runTimes(3)
        assertEquals(emptyList<String>(), titles(), "거짓 알림")
        assertEquals(MonitorStatus.UP, round.watchState().status)
    }

    @Test
    fun `판정하지 않은 바퀴를 사이에 두고 문제가 이어지면 판정한 바퀴로 센다`() {
        val round = round()
        observe.answer(600)
        round.runTimes(1)
        observe.body = "not json"
        round.runTimes(1)
        assertEquals(emptyList<String>(), titles())
        observe.answer(630)
        round.runTimes(1)
        assertEquals(emptyList<String>(), titles(), "판정한 실패 둘로 알렸다")
        round.runTimes(1)
        assertEquals(listOf(watchTitle), titles())
    }

    @Test
    fun `관측 서버가 죽어 있는 동안 이 감시로는 알리지 않는다`() {
        val closed = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}"
        val round = round(base = closed)
        round.runTimes(6)
        assertEquals(listOf("응답 없음: observe"), titles(), "같은 일로 알림이 둘 나갔거나 observe 감시가 알리지 않았다")
        assertEquals(MonitorStatus.UNKNOWN, round.watchState().status)
        assertEquals(0, round.watchState().consecutiveFailures)
    }

    @Test
    fun `문제인 동안 관측 서버가 죽어도 이 감시는 해소도 다시 알림도 내지 않는다`() {
        val round = round()
        observe.answer(900)
        round.runTimes(3)
        val downSince = round.watchState().downSince
        observe.status = 503
        observe.body = """{"status":"down"}"""
        round.runTimes(4)
        assertEquals(listOf(watchTitle, "응답 없음: observe"), titles())
        assertEquals(MonitorStatus.DOWN, round.watchState().status)
        assertEquals(downSince, round.watchState().downSince)
        observe.answer(0, count = 0)
        round.runTimes(1)
        assertEquals(setOf("복구: observe", recoveredTitle), titles().drop(2).toSet())
        assertEquals(4, titles().size, "${titles()}")
    }

    @Test
    fun `관측 서버의 확인이 바퀴의 시간을 넘기면 이 감시는 판정하지 않는다`() {
        val slow = MonitorProbe { definition ->
            if (definition.expect == MonitorDefinition.Expectation.UNDELIVERED_ALERTS) { Thread.sleep(30_000); ProbeResult.HEALTHY }
            else ProbeResult.HEALTHY
        }
        val round = round(probe = slow, budget = Duration.ofMillis(300))
        round.runTimes(4)
        assertEquals(emptyList<String>(), titles())
        assertEquals(0, round.watchState().consecutiveFailures)
        assertEquals(MonitorStatus.UNKNOWN, round.watchState().status)
    }

    @Test
    fun `관측 서버의 확인 중 예외가 나도 이 감시는 판정하지 않는다`() {
        val throwing = MonitorProbe { definition ->
            if (definition.expect == MonitorDefinition.Expectation.UNDELIVERED_ALERTS) throw IllegalStateException("boom") else ProbeResult.HEALTHY
        }
        val round = round(probe = throwing)
        round.runTimes(4)
        assertEquals(emptyList<String>(), titles())
        assertEquals(0, round.watchState().consecutiveFailures)
    }

    @Test
    fun `알림 서버가 막 뜬 직후의 첫 바퀴에는 알리지 않는다`() {
        val round = round()
        assertEquals(MonitorStatus.UNKNOWN, round.watchState().status, "바퀴 전의 감시 목록에 새 감시가 없다")
        observe.answer(3_600)
        round.runTimes(1)
        assertEquals(emptyList<String>(), titles())
        assertEquals(MonitorStatus.UNKNOWN, round.watchState().status)
        assertEquals(1, round.watchState().consecutiveFailures)
    }

    @Test
    fun `재시작해도 이미 알린 문제를 다시 알리지 않고 해소는 한 번 알린다`(@TempDir directory: Path) {
        val store = store(directory)
        observe.answer(900)
        round(store = store).runTimes(3)
        assertEquals(listOf(watchTitle), titles())

        val restarted = round(store = store)
        assertEquals(MonitorStatus.DOWN, restarted.run { run(); now = now.plusSeconds(30); watchState().status }, "재시작 뒤 진행 중인 문제를 잇지 않았다")
        restarted.runTimes(3)
        assertEquals(listOf(watchTitle), titles(), "재시작했다고 같은 문제를 또 알렸다")
        observe.answer(0, count = 0)
        restarted.runTimes(1)
        assertEquals(listOf(watchTitle, recoveredTitle), titles())
        assertTrue(inbox.received.last().body.contains("2분 30초"), inbox.received.last().body)   // 60초에 문제 → 210초에 해소(재시작 전의 시각부터 센다)
    }

    @Test
    fun `문제가 한 시간 이어지면 다시 알린다`() {
        val round = round()
        observe.answer(900)
        round.runTimes(3 + 120)
        assertEquals(2, inbox.received.size, "${titles()}")
        assertTrue(inbox.received[1].title.contains("관측 서버의 알림이 나가지 못하고 있다"), inbox.received[1].title)
        assertTrue(inbox.received[1].title.contains("1시간 0분"), inbox.received[1].title)
    }

    private val missingAge = "oldest_undelivered_alert_age_seconds 칸이 없다"
    private val unreadAge = "관측 서버가 미발송의 나이를 읽지 못했다"

    @Test
    fun `판정하지 못하는 동안 감시 목록에는 알 수 없음으로 나온다`() {
        val round = round()
        observe.answer(0, count = 0)
        round.runTimes(1)
        observe.answer(600)
        round.runTimes(1)
        assertEquals(MonitorStatus.UP, round.watchState().status, "준비")
        assertEquals(1, round.watchState().consecutiveFailures, "준비")

        observe.body = FakeObserveHealth.healthBody()          // 옛 관측 서버로 되돌림 — 칸이 없다
        round.runTimes(5)
        val shown = round.watchState()
        assertEquals(MonitorStatus.UNKNOWN, shown.status, "판정하지 못하는 동안 정상으로 보였다")
        assertEquals(missingAge, shown.lastReason)
        assertEquals(1, shown.consecutiveFailures, "판정하지 않은 바퀴가 연속 실패 수를 바꿨다")
        assertNull(shown.downSince)
        assertEquals(emptyList<String>(), titles())
        assertEquals(MonitorStatus.UP, round.snapshot().getValue("observe").status, "기존 감시의 보이는 상태가 바뀌었다")

        // 저장된 상태(UP · 실패 1)는 그대로다 — 판정한 실패 둘을 더하면 세 번째로 알린다
        observe.answer(600)
        round.runTimes(2)
        assertEquals(listOf(watchTitle), titles())
    }

    @Test
    fun `판정하지 못하는 까닭이 바뀌면 감시 목록의 글도 바뀐다`() {
        val round = round()
        observe.answer(0, count = 0)
        round.runTimes(1)
        observe.body = FakeObserveHealth.healthBody()
        round.runTimes(1)
        assertEquals(MonitorStatus.UNKNOWN to missingAge, round.watchState().let { it.status to it.lastReason })
        observe.answer(-1)
        round.runTimes(1)
        assertEquals(MonitorStatus.UNKNOWN to unreadAge, round.watchState().let { it.status to it.lastReason })
        observe.body = FakeObserveHealth.healthBody()
        round.runTimes(1)
        assertEquals(MonitorStatus.UNKNOWN to missingAge, round.watchState().let { it.status to it.lastReason })
        observe.close()                                         // 관측 서버에 닿지 못한다
        round.runTimes(1)
        assertEquals(MonitorStatus.UNKNOWN to "unreachable", round.watchState().let { it.status to it.lastReason })
        assertEquals(emptyList<String>(), titles())
    }

    @Test
    fun `문제인 동안 판정하지 못해도 감시 목록에는 문제로 남는다`() {
        val round = round()
        observe.answer(900)
        round.runTimes(3)
        val down = round.watchState()
        assertEquals(MonitorStatus.DOWN, down.status, "준비")
        observe.body = FakeObserveHealth.healthBody()
        round.runTimes(2)
        observe.answer(-1)
        round.runTimes(2)
        val shown = round.watchState()
        assertEquals(MonitorStatus.DOWN, shown.status, "판정하지 못하는 동안 문제가 풀린 것처럼 보였다")
        assertEquals(down.downSince, shown.downSince)
        assertEquals(down.lastReason, shown.lastReason, "마지막으로 판정한 문제의 글이 바뀌었다")
        assertEquals(listOf(watchTitle), titles(), "해소 또는 다시 알림이 나갔다")
    }

    @Test
    fun `다시 판정하면 그 판정대로 나온다`() {
        val round = round()
        observe.answer(0, count = 0)
        round.runTimes(1)
        observe.body = FakeObserveHealth.healthBody()
        round.runTimes(2)
        assertEquals(MonitorStatus.UNKNOWN, round.watchState().status, "준비")
        observe.answer(0, count = 0)
        round.runTimes(1)
        assertEquals(MonitorStatus.UP, round.watchState().status)
        assertEquals("", round.watchState().lastReason)

        observe.body = FakeObserveHealth.healthBody()
        round.runTimes(1)
        assertEquals(MonitorStatus.UNKNOWN, round.watchState().status, "준비")
        observe.answer(900)
        round.runTimes(1)
        assertEquals(MonitorStatus.UP, round.watchState().status, "판정한 실패(기준 미달)를 알 수 없음으로 보였다")
        assertEquals(1, round.watchState().consecutiveFailures)
        round.runTimes(2)
        assertEquals(MonitorStatus.DOWN, round.watchState().status)
        assertEquals(listOf(watchTitle), titles())
    }

    @Test
    fun `기존 감시는 판의 대상 그대로 돌고 새 감시는 그 뒤에 더해진다`() {
        val round = round()
        assertEquals(listOf("observe"), round.definitions.map { it.name }, "판의 목록에 새 감시가 섞였다")
        assertEquals(setOf("observe", ObserveUndeliveredWatch.NAME), round.snapshot().keys)
    }

    // 판(설정 화면의 감시 목록)에 이 감시와 같은 이름의 대상이 있을 때 — 스스로 더하는 감시가 이기고 판의 그 대상은 확인하지 않는다

    private val overlapLog = "monitor set has targets named like built-in watches (observe-undelivered)"
    private fun closedBase() = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}"
    private fun overlappingTarget() = MonitorDefinition(ObserveUndeliveredWatch.NAME, "${closedBase()}/health")

    /** 판을 바퀴 사이에 바꿀 수 있는 바퀴 — [board] 가 다음 바퀴의 판 */
    private class Board(var set: MonitorSet) : MonitorSetSource {
        override fun next(current: MonitorSet) = set
    }

    private fun roundOn(board: Board, store: IncidentStore? = null) =
        MonitorRound(board.set.definitions, HttpMonitorProbe(ObjectMapper(), Duration.ofMillis(500)), MonitorTracker(), notifier, store,
            Duration.ofSeconds(3), ActiveSlot.always(), monitorSet = board.set, monitorSetSource = board,
            builtInWatches = listOf(ObserveUndeliveredWatch.definitionFor(observe.base)!!), clock = { now })

    private fun overlapErrors(output: CapturedOutput) = output.all.lines().filter { it.contains(overlapLog) }

    @Test
    fun `판에 같은 이름의 대상이 있어도 미발송 감시는 돈다`() {
        val round = roundOn(Board(MonitorSet(listOf(overlappingTarget()), revision = 1)))
        observe.answer(900)
        round.runTimes(3)
        assertEquals(listOf(watchTitle), titles(), "판의 같은 이름 대상(닫힌 포트)을 확인했거나 이 감시가 돌지 않았다")
        assertTrue(titles().none { it.contains("응답 없음: ${ObserveUndeliveredWatch.NAME}") }, "${titles()}")
        assertEquals(3, observe.paths.count { it == "/health" }, "가짜 관측 서버가 이 감시의 /health 요청을 받지 않았다: ${observe.paths}")
        val shown = round.watchState()
        assertEquals(MonitorStatus.DOWN, shown.status)
        assertTrue(shown.lastReason.contains("3건"), "보이는 이유가 이 감시의 것이 아니다: ${shown.lastReason}")
        assertEquals(1, round.snapshot().keys.count { it == ObserveUndeliveredWatch.NAME })
    }

    @Test
    fun `이름이 겹친 판이 빠져도 거짓 해소가 나가지 않는다`(@TempDir directory: Path) {
        val store = store(directory)
        val board = Board(MonitorSet(listOf(MonitorDefinition("observe", "${observe.base}/health"), overlappingTarget()), revision = 1))
        val round = roundOn(board, store)
        observe.answer(0, count = 0)
        round.runTimes(4)                                       // 판의 같은 이름 대상(닫힌 포트)을 확인했다면 여기서 DOWN

        board.set = MonitorSet(listOf(MonitorDefinition("observe", "${observe.base}/health")), revision = 2)
        round.runTimes(3)
        assertTrue(recoveredTitle !in titles(), "판에서 빠진 대상의 DOWN 을 이어받아 해소를 알렸다: ${titles()}")
        assertEquals(emptyList<String>(), titles(), "판의 같은 이름 대상을 확인했다")
        assertTrue(store.loadDownStates().keys.none { it == ObserveUndeliveredWatch.NAME }, "이 이름으로 DOWN 이 기록됐다")
        assertEquals(MonitorStatus.UP, round.watchState().status)

        val restarted = roundOn(board, store)                  // 다시 떠도 이어받을 DOWN 이 없다
        restarted.runTimes(2)
        assertEquals(emptyList<String>(), titles())
    }

    @Test
    fun `판의 대상과 이름이 겹치면 error 로그를 한 줄 남긴다`(output: CapturedOutput) {
        val plain = MonitorSet(listOf(MonitorDefinition("observe", "${observe.base}/health")), revision = 1)
        val board = Board(plain)
        val round = roundOn(board)
        observe.answer(0, count = 0)
        round.runTimes(2)
        assertEquals(emptyList<String>(), overlapErrors(output), "겹치지 않는데 남겼다")

        board.set = MonitorSet(plain.definitions + overlappingTarget(), revision = 2)   // 판이 바뀌어 겹침이 생긴다
        round.runTimes(3)
        val afterChange = overlapErrors(output)
        assertEquals(1, afterChange.size, "겹침이 생긴 때 한 줄이어야 한다(바퀴마다 찍지 않는다): $afterChange")
        assertTrue(afterChange.single().contains("ERROR"), "error 가 아니다: ${afterChange.single()}")

        board.set = MonitorSet(board.set.definitions + MonitorDefinition("extra", "${observe.base}/health"), revision = 3)   // 판은 바뀌어도 겹침은 그대로
        round.runTimes(2)
        assertEquals(1, overlapErrors(output).size, "겹침이 그대로인 판의 변경에 또 남겼다")

        roundOn(board)                                          // 겹친 판으로 뜬다
        assertEquals(2, overlapErrors(output).size, "뜰 때 남기지 않았다")
    }
}
