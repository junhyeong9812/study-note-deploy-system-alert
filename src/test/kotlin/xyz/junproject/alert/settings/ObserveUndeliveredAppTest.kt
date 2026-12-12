package xyz.junproject.alert.settings

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import xyz.junproject.alert.monitor.FakeObserveHealth
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 명세 alert-path-watch 2절 [alert] — 알림 서버를 진짜로 띄워(스프링 앱 · 진짜 포트 · SQLite 파일) 설정 · `/monitors` · 판과의 관계를 본다.
 * 관측 서버는 가짜([FakeObserveHealth] — 127.0.0.1). 바퀴 = `AlertSchedule.runRound()`. 알림은 가짜 디스코드와 `GET /incidents` 로 센다.
 */
class ObserveUndeliveredAppTest {
    @TempDir lateinit var directory: Path
    private lateinit var lab: RevisionLab
    private val observe = FakeObserveHealth()
    private val instances = CopyOnWriteArrayList<AlertInstance>()
    private var databaseCount = 0

    @BeforeEach fun open() { lab = RevisionLab(directory) }
    @AfterEach fun close() { instances.forEach { runCatching { it.close() } }; lab.close(); observe.close() }

    private val watch = "observe-undelivered"

    /** 관측 서버의 주소 설정([observeUrl] — null 이면 넣지 않는다)과 그 밖의 설정([extra])으로 띄운다 */
    private fun start(observeUrl: String? = observe.base, extra: Map<String, String> = emptyMap(), dataPath: Path? = null): AlertInstance {
        val variables = if (observeUrl == null) lab.variables else lab.variables + ("MONITOR_OBSERVE_URL" to observeUrl)
        val path = dataPath ?: directory.resolve("alert-${databaseCount++}.db")
        return AlertInstance.start(AlertSetup(path, RevisionLab.SEED_YAML, variables, lab.receiver, extra = extra)).also { instances += it }
    }

    private fun AlertInstance.watchRow(): JsonNode = monitorStates().getValue(watch)
    private fun keysOf(row: JsonNode) = row.properties().map { it.key }.toSet()

    @Test
    fun `새 감시가 감시 목록 응답에 나온다`() {
        val alert = start()
        val before = alert.monitorStates()
        assertEquals(setOf("alpha", "beta", watch), before.keys)
        assertEquals("UNKNOWN", before.getValue(watch).path("status").asString())

        observe.answer(0, count = 0)
        alert.runRound()
        val states = alert.monitorStates()
        val fields = setOf("name", "status", "down_since", "reason")
        for (name in listOf("alpha", "beta", watch)) {
            assertEquals(fields, keysOf(states.getValue(name)), "$name 의 칸")
            assertEquals("UP", states.getValue(name).path("status").asString(), "$name")
            assertEquals("", states.getValue(name).path("down_since").asString(), "$name")
        }
        assertEquals(watch, states.getValue(watch).path("name").asString())

        observe.answer(900, count = 4)
        alert.runRounds(3)
        val down = alert.watchRow()
        assertEquals("DOWN", down.path("status").asString())
        assertTrue(down.path("down_since").asString().isNotEmpty(), "$down")
        assertTrue(down.path("reason").asString().contains("4건"), "reason 에 건수가 없다: $down")
        assertEquals("UP", alert.monitorStates().getValue("alpha").path("status").asString(), "기존 대상의 줄이 바뀌었다")
    }

    @Test
    fun `판정하지 못하는 동안 감시 목록 응답에 알 수 없음으로 나온다`() {
        val dataPath = directory.resolve("unjudged.db")
        val alert = start(dataPath = dataPath)
        observe.answer(0, count = 0)
        alert.runRound()
        assertEquals("UP", alert.watchRow().path("status").asString(), "준비")

        observe.body = FakeObserveHealth.healthBody()          // 옛 관측 서버 — 칸이 없다
        alert.runRounds(3)
        val row = alert.watchRow()
        assertEquals("UNKNOWN", row.path("status").asString(), "판정하지 못하는 동안 정상으로 보였다: $row")
        assertEquals("oldest_undelivered_alert_age_seconds 칸이 없다", row.path("reason").asString())
        assertEquals("", row.path("down_since").asString())
        assertEquals("UP", alert.monitorStates().getValue("alpha").path("status").asString(), "기존 대상의 줄이 바뀌었다")
        assertEquals("UP", lab.db(dataPath).stateRows()[watch]?.get("status"), "저장된 상태가 바뀌었다")
        assertEquals(0, alert.incidentsOf("monitor_down").size + alert.incidentsOf("monitor_up").size)

        observe.answer(0, count = 0)
        alert.runRound()
        assertEquals("UP", alert.watchRow().path("status").asString())
        assertEquals("", alert.watchRow().path("reason").asString())
    }

    @Test
    fun `설정 화면의 감시 대상에는 새 감시가 나오지 않는다`() {
        val alert = start()
        alert.runRound()
        assertEquals(listOf("alpha", "beta"), alert.monitorNames())
        val settings = alert.get("/settings")
        assertEquals(200, settings.status)
        assertFalse(settings.text.contains(watch), "GET /settings 에 새 감시가 나왔다: ${settings.text}")
    }

    @Test
    fun `새 감시는 관측 서버의 주소 설정으로 그 서버의 health 를 부른다`() {
        val alert = start()
        observe.answer(0, count = 0)
        alert.runRound()
        assertEquals(listOf("/health"), observe.paths.toList(), "관측 서버의 /health 를 한 번 불러야 한다")
    }

    @Test
    fun `관측 서버의 주소 설정이 없으면 이 감시 없이 뜬다`() {
        val alert = start(observeUrl = null)
        assertEquals(setOf("alpha", "beta"), alert.monitorStates().keys)
        alert.runRound()
        assertEquals(setOf("alpha", "beta"), alert.monitorStates().keys)
        assertTrue(observe.paths.isEmpty())
        alert.close()

        val notHttp = start(observeUrl = "observe-host:17000")
        assertEquals(setOf("alpha", "beta"), notHttp.monitorStates().keys, "http 주소가 아닌 값으로 감시를 만들었다")
    }

    @Test
    fun `기준 초의 설정이 없으면 600 초로 판정한다`() {
        val alert = start()
        assertThreshold(alert, 600)
    }

    @Test
    fun `기준 초의 설정이 양의 정수가 아니면 600 초로 뜬다`() {
        for (value in listOf("abc", "0", "-5", "", "12.5")) {
            val alert = start(extra = mapOf("ALERT_OBSERVE_UNDELIVERED_SECONDS" to value))
            assertThreshold(alert, 600, "설정값 '$value'")
            alert.close()
        }
    }

    @Test
    fun `기준 초의 설정값이 있으면 그 값으로 판정한다`() {
        val alert = start(extra = mapOf("ALERT_OBSERVE_UNDELIVERED_SECONDS" to "120"))
        assertThreshold(alert, 120)
    }

    /** 기준 - 1 초는 정상(UP · 이유 없음) · 기준 초는 실패 한 번으로 센다(이유에 미발송) */
    private fun assertThreshold(alert: AlertInstance, seconds: Int, label: String = "") {
        observe.answer(seconds - 1)
        alert.runRound()
        assertEquals("UP", alert.watchRow().path("status").asString(), "$label ${seconds - 1}초: ${alert.watchRow()}")
        assertEquals("", alert.watchRow().path("reason").asString(), "$label ${seconds - 1}초를 실패로 셌다")
        observe.answer(seconds)
        alert.runRound()
        assertTrue(alert.watchRow().path("reason").asString().contains("3건"), "$label ${seconds}초를 실패로 세지 않았다: ${alert.watchRow()}")
    }

    @Test
    fun `판을 적용해도 새 감시의 진행 중인 문제가 이어지고 설정 변경 알림에 뺌으로 실리지 않는다`() {
        val dataPath = directory.resolve("revision.db")
        val alert = start(dataPath = dataPath)
        observe.answer(900, count = 5, failure = "alert secret rejected")
        alert.runRounds(3)
        val downs = alert.incidentsOf("monitor_down")
        assertEquals(listOf(watch), downs.map { it.path("key").asString() }, "준비")
        val downSince = alert.watchRow().path("down_since").asString()
        assertTrue(lab.discordTexts().any { it.contains("관측 서버의 알림이 나가지 못하고 있다") && it.contains("5건") && it.contains("alert secret rejected") },
            "디스코드에 나간 알림의 글: ${lab.discordTexts()}")

        assertEquals(201, alert.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL"))).status)
        alert.runRound()
        val change = alert.incidentsOf("settings_change").single()
        val detail = change.path("detail").asString()
        assertFalse(detail.contains(watch), "설정 변경 알림에 새 감시가 실렸다: $detail")
        assertTrue(detail.contains("beta"), "준비 — 뺀 대상이 실리지 않았다: $detail")
        assertTrue(lab.discordTexts().none { it.contains("설정 변경") && it.contains(watch) }, "${lab.discordTexts()}")
        assertEquals("DOWN", alert.watchRow().path("status").asString(), "판을 적용하자 진행 중인 문제가 지워졌다")
        assertEquals(downSince, alert.watchRow().path("down_since").asString())
        assertEquals("DOWN", lab.db(dataPath).stateRows()[watch]?.get("status"), "monitor_state 줄이 사라졌다")
        assertEquals(setOf("alpha", "gamma", watch), alert.monitorStates().keys)
        assertEquals(listOf("alpha", "gamma"), alert.monitorNames())

        alert.runRounds(2)
        assertEquals(1, alert.incidentsOf("monitor_down").size, "판을 적용한 뒤 같은 문제를 또 알렸다")
        assertEquals(0, alert.incidentsOf("monitor_up").size, "가짜 해소")

        alert.close()
        val restarted = start(dataPath = dataPath)
        restarted.runRounds(3)
        assertEquals(1, restarted.incidentsOf("monitor_down").size, "재시작 뒤 같은 문제를 또 알렸다")
        observe.answer(0, count = 0)
        restarted.runRound()
        assertEquals(listOf(watch), restarted.incidentsOf("monitor_up").map { it.path("key").asString() })
    }
}
