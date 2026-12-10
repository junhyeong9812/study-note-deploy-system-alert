package xyz.junproject.alert.settings

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A1 「감시 바퀴」 · 「알림」 — 감시를 맡은 자리의 바퀴가 저장된 최신 판을 적용(표식 · 뺀 대상 닫기 · 설정 변경 사건 한 줄)하고 목록을 갈아 끼운다.
 * 바퀴 = `AlertSchedule.runRound()`. 두 자리 = 같은 DB 파일로 띄운 앱 둘. 알림은 기존 사건 기록(`GET /incidents`)과 가짜 디스코드로 센다.
 */
class RevisionRoundTest {
    @TempDir lateinit var directory: Path
    private lateinit var lab: RevisionLab

    @BeforeEach fun open() { lab = RevisionLab(directory) }
    @AfterEach fun close() = lab.close()

    private fun created(reply: Reply) = assertEquals(201, reply.status, reply.text)
    private fun names(alert: AlertInstance) = alert.monitorNames()
    private fun keysOf(incidents: List<tools.jackson.databind.JsonNode>) = incidents.map { it.path("key").asString() }

    @Test
    fun `새 판은 다음 바퀴에 적용되어 그 바퀴부터 새 목록으로 감시한다`() {
        val alert = lab.start()
        alert.runRound()
        created(alert.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL", "/ready"))))
        assertEquals(0, lab.targets.receivedFor("gamma-Ys", "/ready"), "적용 전에 새 대상을 불렀다")
        val betaCalls = lab.targets.receivedFor("beta-Xr", "/health")

        alert.runRound()
        assertEquals(1, lab.targets.receivedFor("gamma-Ys", "/ready"), "적용한 바퀴에 새 대상을 부르지 않았다")
        assertEquals(betaCalls, lab.targets.receivedFor("beta-Xr", "/health"), "뺀 대상을 또 불렀다")
        val settings = alert.settings()
        assertEquals(2, settings.path("revision").asInt(), "$settings")
        assertEquals(listOf("alpha", "gamma"), names(alert))
        assertEquals("\${MONITOR_GAMMA_URL}/ready", nodes(settings.path("monitors")).single { it.path("name").asString() == "gamma" }.path("address").asString())
        assertEquals(setOf("alpha", "gamma"), alert.monitorStates().keys, "/monitors 가 옛 목록이다")
    }

    @Test
    fun `남는 대상의 연속 실패 수와 진행 중 DOWN 은 갈아 끼워도 이어지고 가짜 복구 · 가짜 장애 알림이 없다`() {
        val alert = lab.start()
        lab.set("alpha", "/health", FakeTargets.Behavior.DOWN)
        alert.runRounds(3)                                                                     // alpha DOWN(알림 1)
        val downSince = alert.monitorStates().getValue("alpha").path("down_since").asString()
        lab.set("beta", "/health", FakeTargets.Behavior.COMPONENTS_DOWN)
        alert.runRounds(2)                                                                     // beta 실패 2 — 아직 알리지 않는다
        assertEquals(listOf("alpha"), keysOf(alert.incidentsOf("monitor_down")), "준비")

        lab.set("alpha", "/v2", FakeTargets.Behavior.DOWN)                                     // 주소가 바뀌어도 이름이 같으면 이어진다
        created(alert.postRevision(1, listOf(monitor("alpha", path = "/v2"), monitor("beta", "MONITOR_BETA_URL", "/health", "components"),
            monitor("gamma", "MONITOR_GAMMA_URL"))))
        alert.runRound()                                                                       // 적용 + beta 의 셋째 실패

        assertEquals(listOf("beta", "alpha"), keysOf(alert.incidentsOf("monitor_down")), "beta 의 실패 수가 이어지지 않았거나 alpha 를 또 알렸다")
        assertEquals(0, alert.incidentsOf("monitor_up").size, "가짜 복구 알림")
        val states = alert.monitorStates()
        assertEquals("DOWN", states.getValue("alpha").path("status").asString())
        assertEquals(downSince, states.getValue("alpha").path("down_since").asString(), "진행 중 DOWN 의 시작 시각이 바뀌었다")
        assertEquals(1, alert.incidentsOf("settings_change").size)
    }

    @Test
    fun `뺀 대상은 메모리 상태와 monitor_state 줄이 사라지고 DOWN 이던 것은 설정 변경 사건에 한 번 실리며 가짜 복구가 없다`() {
        val alert = lab.start()
        lab.set("beta", "/health", FakeTargets.Behavior.COMPONENTS_DOWN)
        alert.runRounds(3)
        assertEquals("DOWN", lab.db().stateRows()["beta"]?.get("status"), "준비")
        created(alert.postRevision(1, listOf(monitor("alpha")), "admin:kim"))

        alert.runRound()
        assertEquals(setOf("alpha"), alert.monitorStates().keys, "뺀 대상이 /monitors 에 남았다")
        assertFalse(lab.db().stateRows().containsKey("beta"), "뺀 대상의 monitor_state 줄이 남았다")
        val changes = alert.incidentsOf("settings_change")
        assertEquals(1, changes.size, "$changes")
        assertEquals("2", changes.single().path("key").asString(), "설정 변경 사건의 열쇠는 판 번호")
        val detail = changes.single().path("detail").asString()
        assertTrue(detail.contains("beta"), "닫힌 DOWN 이 실리지 않았다: $detail")
        assertTrue(detail.contains(TestSend.neutralized("admin:kim")), "누가가 없다: $detail")
        assertEquals(0, alert.incidentsOf("monitor_up").size, "뺀 것을 복구로 알렸다")

        val statuses = lab.db().changeStatuses()
        assertTrue(statuses.all { it.second == "DOWN" || it.second == "UP" }, "monitor_change 에 새 상태 글자: $statuses")
        assertFalse(statuses.contains("beta" to "UP"), "뺀 것을 복구로 적었다(하루 요약의 가짜 복구): $statuses")

        alert.runRounds(2)
        assertEquals(1, alert.incidentsOf("settings_change").size, "같은 판을 또 알렸다")
    }

    @Test
    fun `뺐다가 같은 이름을 다시 더해도 옛 DOWN 을 이어받지 않고 처음부터 센다`() {
        val alert = lab.start()
        lab.set("beta", "/health", FakeTargets.Behavior.COMPONENTS_DOWN)
        alert.runRounds(3)
        created(alert.postRevision(1, listOf(monitor("alpha"))))
        alert.runRound()
        created(alert.postRevision(2, listOf(monitor("alpha"), monitor("beta", "MONITOR_BETA_URL", "/health", "components"))))   // 여전히 죽어 있다

        alert.runRound()
        assertEquals("UNKNOWN", alert.monitorStates().getValue("beta").path("status").asString(), "옛 DOWN 을 이어받았다")
        assertNotEquals("DOWN", lab.db().stateRows()["beta"]?.get("status"))
        alert.runRounds(2)
        assertEquals(listOf("beta", "beta"), keysOf(alert.incidentsOf("monitor_down")), "다시 더한 대상의 장애를 처음부터 세어 알려야 한다")
    }

    @Test
    fun `바퀴 사이에 두 판이 쓰이면 알림 한 건에 건너뛴 판의 누가까지 싣고 차이는 앞서 적용된 판과 계산한다`() {
        val alert = lab.start()
        alert.runRound()
        created(alert.postRevision(1, listOf(monitor("alpha"), monitor("beta", "MONITOR_BETA_URL", "/health", "components"),
            monitor("gamma", "MONITOR_GAMMA_URL")), "kim"))                                      // 2: gamma 더함
        created(alert.postRevision(2, listOf(monitor("alpha"), monitor("delta", "MONITOR_DELTA_URL")), "lee"))   // 3: gamma · beta 뺌, delta 더함

        alert.runRound()
        val changes = alert.incidentsOf("settings_change")
        assertEquals(1, changes.size, "건너뛴 판까지 판마다 알렸다: $changes")
        assertEquals("3", changes.single().path("key").asString())
        val detail = changes.single().path("detail").asString()
        for (expected in listOf("kim", "lee", "delta", "beta")) assertTrue(detail.contains(expected), "'$expected' 가 없다: $detail")
        assertFalse(detail.contains("gamma"), "앞서 적용된 판(1)에도 새 판(3)에도 없는 이름이 실렸다: $detail")
        assertNotNull(lab.db().appliedAt(2), "건너뛴 판의 표식")
        assertNotNull(lab.db().appliedAt(3))
        assertEquals(3, alert.settings().path("revision").asInt())
    }

    @Test
    fun `설정 변경 알림은 누가 · 더한 것 · 뺀 것 · 고친 것을 싣고 지금의 발송 길로 나간다`() {
        val alert = lab.start()
        alert.runRound()
        created(alert.postRevision(1, listOf(monitor("alpha", path = "/v2"), monitor("gamma", "MONITOR_GAMMA_URL")), "admin:park"))
        alert.runRound()
        val change = alert.incidentsOf("settings_change").single()
        val detail = change.path("detail").asString()
        for (expected in listOf(TestSend.neutralized("admin:park"), "alpha", "beta", "gamma")) assertTrue(detail.contains(expected), "'$expected' 가 없다: $detail")
        assertEquals("discord", change.path("delivered_by").asString(), "기록 → 발송 → 나간 채널 적기의 길을 타지 않았다: $change")
        val sent = lab.discordTexts()
        assertEquals(1, sent.size, "$sent")
        assertTrue(sent.single().contains("gamma") && sent.single().contains("beta"), sent.single())
    }

    @Test
    fun `두 자리가 같은 판을 적용해도 설정 변경 사건은 한 줄이다`() {
        val blue = lab.start()
        val green = lab.start()                                                                 // 둘 다 맡고 있다(배포의 겹침)
        blue.runRound(); green.runRound()
        created(blue.postRevision(1, listOf(monitor("alpha"))))
        blue.runRound(); green.runRound()
        assertEquals(1, blue.incidentsOf("settings_change").size, "두 자리가 각자 알렸다")
        assertEquals(2, green.settings().path("revision").asInt(), "다른 자리도 목록은 갈아 끼운다")
        assertEquals(listOf("alpha"), names(green))

        created(green.postRevision(2, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL"))))
        val executor = Executors.newFixedThreadPool(2)
        try {
            val ready = CountDownLatch(1)
            val rounds = listOf(blue, green).map { instance -> executor.submit(Callable { ready.await(); instance.runRound() }) }
            ready.countDown()
            rounds.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally { executor.shutdownNow() }
        assertEquals(listOf("3", "2"), keysOf(blue.incidentsOf("settings_change")), "동시에 적용한 두 자리가 둘 다 알렸다")
        assertEquals(2, lab.receiver.bodies.size, "설정 변경 알림이 판마다 한 번이 아니다: ${lab.discordTexts()}")
    }

    @Test
    fun `대기 자리는 판을 적용하지 않는다`() {
        FakeSlotProxy().use { proxy ->
            proxy.serving = "blue"
            val blue = lab.start(slot = "blue", slotProbeUrl = proxy.url)
            val green = lab.start(slot = "green", slotProbeUrl = proxy.url)
            created(green.postRevision(1, listOf(monitor("alpha"))))                             // 대기 자리도 HTTP 는 받는다
            green.runRounds(2)
            assertNull(lab.db().appliedAt(2), "대기 자리가 표식을 채웠다")
            assertEquals(0, green.incidentsOf("settings_change").size, "대기 자리가 알렸다")
            blue.runRound()
            assertNotNull(lab.db().appliedAt(2))
            assertEquals(1, blue.incidentsOf("settings_change").size)
        }
    }

    @Test
    fun `바퀴마다 도는 판에 없는 이름의 monitor_state 줄을 지운다`() {
        val alert = lab.start()
        alert.runRound()
        lab.db().jdbc.update(
            "INSERT INTO monitor_state (name, status, consecutive_failures, down_since, last_alert_at, last_reason, updated_at) VALUES (?,?,?,?,?,?,?)",
            "ghost", "DOWN", 5, "2026-12-10T00:00:00Z", "2026-12-10T00:00:00Z", "status 503", "2026-12-10T00:00:00.000Z",
        )                                                                                        // 겹친 동안 옛 자리가 되살린 줄
        alert.runRound()
        val rows = lab.db().stateRows()
        assertFalse(rows.containsKey("ghost"), "판에 없는 줄이 남았다")
        assertEquals(setOf("alpha", "beta"), rows.keys)
        assertEquals(0, alert.incidentsOf("settings_change").size, "줄 지우기가 알렸다")
    }

    @Test
    fun `감시를 넘겨받는 자리는 판을 먼저 읽고 화면에서 더한 대상의 DOWN 을 이어받는다`() {
        FakeSlotProxy().use { proxy ->
            proxy.serving = "blue"
            val blue = lab.start(slot = "blue", slotProbeUrl = proxy.url)
            val green = lab.start(slot = "green", slotProbeUrl = proxy.url)                     // 1번 판일 때 떴다
            created(blue.postRevision(1, listOf(monitor("alpha"), monitor("beta", "MONITOR_BETA_URL", "/health", "components"),
                monitor("gamma", "MONITOR_GAMMA_URL"))))
            lab.set("gamma", "/health", FakeTargets.Behavior.DOWN)
            repeat(3) { blue.runRound(); green.runRound() }
            assertEquals(listOf("gamma"), keysOf(blue.incidentsOf("monitor_down")), "준비")

            proxy.serving = "green"                                                              // 전환
            repeat(4) { blue.runRound(); green.runRound() }
            assertEquals(listOf("gamma"), keysOf(green.incidentsOf("monitor_down")), "넘겨받은 자리가 같은 장애를 또 알렸다")
            assertEquals("DOWN", green.monitorStates().getValue("gamma").path("status").asString())
            assertEquals(2, green.settings().path("revision").asInt())
        }
    }

    @Test
    fun `풀 수 없는 판은 갈아 끼우지 않고 revision_unresolvable 을 밝히며 풀리는 새 판이 오면 꺼진다`() {
        val blue = lab.start()
        val green = lab.start(without = setOf("MONITOR_GAMMA_URL"))                              // 이 자리에는 그 주소 설정이 없다
        created(blue.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL")), "kim"))
        val betaCalls = lab.targets.receivedFor("beta-Xr", "/health")

        green.runRound()
        assertNull(lab.db().appliedAt(2), "풀 수 없는 판에 표식을 채웠다")
        val stuck = green.settings()
        assertEquals(1, stuck.path("revision").asInt(), "$stuck")
        assertTrue(stuck.path("emergency").asBoolean(false), "$stuck")
        assertEquals("revision_unresolvable", stuck.path("emergency_reason").asString(), "$stuck")
        assertEquals(listOf("alpha", "beta"), names(green))
        assertEquals(betaCalls + 1, lab.targets.receivedFor("beta-Xr", "/health"), "도는 판으로 계속 감시하지 않았다")
        assertEquals(0, green.incidentsOf("settings_change").size)

        created(blue.postRevision(2, listOf(monitor("alpha"), monitor("delta", "MONITOR_DELTA_URL")), "lee"))
        green.runRound()
        val recovered = green.settings()
        assertEquals(3, recovered.path("revision").asInt(), "$recovered")
        assertFalse(recovered.path("emergency").asBoolean(true), "$recovered")
        assertTrue(recovered.path("emergency_reason").isNull, "$recovered")
        assertNotNull(lab.db().appliedAt(2)); assertNotNull(lab.db().appliedAt(3))
        assertEquals(listOf("3"), keysOf(green.incidentsOf("settings_change")))
    }

    @Test
    fun `판을 읽지 못해도 도는 판으로 감시는 계속되고 다시 읽히면 적용한다`() {
        val alert = lab.start()
        alert.runRound()
        val db = lab.db()
        db.jdbc.execute("ALTER TABLE settings_revision RENAME TO settings_revision_away")           // 판 읽기가 실패한다
        lab.set("alpha", "/health", FakeTargets.Behavior.DOWN)
        alert.runRounds(3)
        assertEquals(listOf("alpha"), keysOf(alert.incidentsOf("monitor_down")), "판을 못 읽자 감시가 멈췄다")
        assertEquals(listOf("alpha", "beta"), names(alert))
        val health = alert.get("/health", secret = null)
        assertEquals(200, health.status); assertEquals("ok", health.json().path("status").asString())

        db.jdbc.execute("ALTER TABLE settings_revision_away RENAME TO settings_revision")
        created(alert.postRevision(1, listOf(monitor("alpha"))))
        alert.runRound()
        assertEquals(2, alert.settings().path("revision").asInt(), "다시 읽힌 뒤 적용하지 않았다")
    }

    @Test
    fun `감시 파일로 돌다 판으로 돌아올 때 파일에만 있던 대상을 뺀 것으로 알리지 않는다`() {
        val blue = lab.start()                                                                    // 1번 판: alpha · beta
        val green = lab.start(RevisionLab.yaml("{ name: alpha, url: \"\${MONITOR_ALPHA_URL}/health\" }",
            "{ name: delta, url: \"\${MONITOR_DELTA_URL}/health\" }"), without = setOf("MONITOR_BETA_URL"))   // 풀리는 판이 없어 파일로 돈다
        assertTrue(green.settings().path("revision").isNull, "준비: 파일로 돌지 않는다")
        green.runRound()
        created(blue.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL")), "kim"))

        green.runRound()
        assertEquals(2, green.settings().path("revision").asInt())
        assertEquals(listOf("alpha", "gamma"), names(green))
        val detail = green.incidentsOf("settings_change").single().path("detail").asString()
        assertTrue(detail.contains("gamma") && detail.contains("beta"), "차이는 앞서 적용된 판(1)과 계산한다: $detail")
        assertFalse(detail.contains("delta"), "파일에만 있던 대상을 뺀 것으로 알렸다: $detail")
    }
}
