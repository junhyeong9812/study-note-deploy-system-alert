package xyz.junproject.alert.settings

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * A1 「감시 바퀴」의 가장자리 — 넘겨받는 자리가 최신 판을 풀 수 없을 때 · 바퀴마다의 지우기는 적용된 최신 판으로 돌 때만 ·
 * 적용 트랜잭션이 통째로 되돌려짐 · 적용의 줄 지우기 · 깨진 판. (리뷰 loop 1 이 짚은 빈틈 — 재현 테스트를 재료로 계약의 문장에서 다시 쓴다)
 */
class RevisionApplyEdgeTest {
    @TempDir lateinit var directory: Path
    private lateinit var lab: RevisionLab

    @BeforeEach fun open() { lab = RevisionLab(directory) }
    @AfterEach fun close() = lab.close()

    private fun created(reply: Reply) = assertEquals(201, reply.status, reply.text)
    private fun keysOf(incidents: List<tools.jackson.databind.JsonNode>) = incidents.map { it.path("key").asString() }
    private val betaLine = monitor("beta", "MONITOR_BETA_URL", "/health", "components")

    // ---------------------------------------------------------------- 넘겨받는 바퀴

    @Test
    fun `넘겨받는 자리가 최신 판을 풀 수 없으면 적용된 판 가운데 풀리는 가장 큰 것으로 돌고 그 대상들의 DOWN 줄을 지우지 않는다`() {
        FakeSlotProxy().use { proxy ->
            proxy.serving = "blue"
            val blue = lab.start(slot = "blue", slotProbeUrl = proxy.url)
            val green = lab.start(slot = "green", slotProbeUrl = proxy.url, without = setOf("MONITOR_DELTA_URL"))   // 1번 판으로 떴다
            created(blue.postRevision(1, listOf(monitor("alpha"), betaLine, monitor("gamma", "MONITOR_GAMMA_URL"))))   // 2 — green 도 풀 수 있다
            lab.set("gamma", "/health", FakeTargets.Behavior.DOWN)
            repeat(3) { blue.runRound(); green.runRound() }
            assertEquals(listOf("gamma"), keysOf(blue.incidentsOf("monitor_down")), "준비")
            created(blue.postRevision(2, listOf(monitor("alpha"), betaLine, monitor("gamma", "MONITOR_GAMMA_URL"),
                monitor("delta", "MONITOR_DELTA_URL"))))                                                              // 3 — green 은 풀 수 없다

            proxy.serving = "green"
            green.runRound()
            val settings = green.settings()
            assertEquals(2, settings.path("revision").asInt(), "뜰 때 읽은 낡은 판(1)으로 돈다: $settings")
            assertEquals("revision_unresolvable", settings.path("emergency_reason").asString(), "$settings")
            assertEquals(listOf("alpha", "beta", "gamma"), green.monitorNames())
            assertEquals("DOWN", lab.db().stateRows()["gamma"]?.get("status"), "넘겨받은 바퀴가 gamma 의 DOWN 줄을 지웠다")

            green.runRounds(3)
            assertEquals(listOf("gamma"), keysOf(green.incidentsOf("monitor_down")), "넘겨받은 자리가 같은 장애를 또 알렸다")
            assertEquals(0, green.incidentsOf("monitor_up").size, "가짜 복구 알림")
            assertEquals("DOWN", green.monitorStates().getValue("gamma").path("status").asString())
        }
    }

    // ---------------------------------------------------------------- 바퀴마다의 지우기는 적용된 최신 판으로 돌 때만

    @Test
    fun `앞 판으로 도는 동안에는 도는 목록에 없는 이름의 monitor_state 줄을 지우지 않는다`() {
        val blue = lab.start()
        val green = lab.start(without = setOf("MONITOR_DELTA_URL"))
        created(blue.postRevision(1, listOf(monitor("alpha"), monitor("delta", "MONITOR_DELTA_URL"))))                // 2 — green 은 풀 수 없다
        lab.set("delta", "/health", FakeTargets.Behavior.DOWN)
        blue.runRounds(3)                                                                                           // 2 적용 · delta DOWN
        assertEquals("DOWN", lab.db().stateRows()["delta"]?.get("status"), "준비")

        green.runRounds(2)                                                                                          // green 은 1번 판으로 돈다
        // 이 자리에서 풀리는 적용된 판 가운데 가장 큰 것(1) = 지금 도는 판 — 갈아 끼울 것이 없고, 지우기만이 줄을 건드릴 수 있다
        val settings = green.settings()
        assertEquals(1, settings.path("revision").asInt(), "준비: 앞 판으로 돌지 않는다 $settings")
        assertEquals(2, settings.path("latest_revision").asInt(), "$settings")
        assertEquals("revision_unresolvable", settings.path("emergency_reason").asString(), "$settings")
        assertEquals("DOWN", lab.db().stateRows()["delta"]?.get("status"), "앞 판으로 도는 자리가 다른 자리의 DOWN 줄을 지웠다")
    }

    @Test
    fun `감시 파일로 도는 동안에는 도는 목록에 없는 이름의 monitor_state 줄을 지우지 않는다`() {
        val blue = lab.start()                                                                                      // 1번 판: alpha · beta
        lab.set("beta", "/health", FakeTargets.Behavior.COMPONENTS_DOWN)
        blue.runRounds(3)
        assertEquals("DOWN", lab.db().stateRows()["beta"]?.get("status"), "준비")

        val green = lab.start(RevisionLab.yaml("{ name: alpha, url: \"\${MONITOR_ALPHA_URL}/health\" }"), without = setOf("MONITOR_BETA_URL"))
        assertTrue(green.settings().path("revision").isNull, "준비: 파일로 돌지 않는다")
        green.runRounds(2)
        assertEquals("DOWN", lab.db().stateRows()["beta"]?.get("status"), "파일로 도는 자리가 판의 대상의 DOWN 줄을 지웠다")
    }

    // ---------------------------------------------------------------- 적용 트랜잭션

    @Test
    fun `적용 중 사건 넣기가 실패하면 표식과 줄 지우기가 통째로 되돌려지고 연결은 트랜잭션에 갇히지 않는다`() {
        val alert = lab.start()
        lab.set("beta", "/health", FakeTargets.Behavior.COMPONENTS_DOWN)
        alert.runRounds(3)
        created(alert.postRevision(1, listOf(monitor("alpha"))))                                                    // beta 를 뺀다
        val raw = lab.db()
        raw.jdbc.execute("CREATE TRIGGER block_settings BEFORE INSERT ON incident WHEN NEW.kind = 'settings_change' " +
            "BEGIN SELECT RAISE(ABORT, 'blocked'); END")
        raw.jdbc.update(
            "INSERT INTO monitor_state (name, status, consecutive_failures, down_since, last_alert_at, last_reason, updated_at) VALUES (?,?,?,?,?,?,?)",
            "ghost", "DOWN", 5, "2026-12-10T00:00:00Z", "2026-12-10T00:00:00Z", "status 503", "2026-12-10T00:00:00.000Z",
        )                                                                                                           // 도는 판(1)에 없는 이름

        alert.runRound()
        assertNull(raw.appliedAt(2), "실패한 적용의 표식이 남았다")
        assertEquals("DOWN", raw.stateRows()["beta"]?.get("status"), "실패한 적용의 줄 지우기가 남았다")
        assertTrue(raw.stateRows().containsKey("ghost"), "적용이 실패한 바퀴가 바퀴마다의 지우기를 했다")
        assertEquals(0, alert.incidentsOf("settings_change").size)

        // 그 뒤 이 자리의 다른 기록이 다른 연결에서 보인다
        val sent = alert.post("/settings/test-send", """{"requested_by":"jun"}""")
        assertEquals(200, sent.status, sent.text)
        assertEquals(1, raw.jdbc.queryForObject("SELECT COUNT(*) FROM test_send", Int::class.java), "시험 발송 간격이 다른 연결에 보이지 않는다")
        val key = "apply-rollback:${System.nanoTime()}"
        assertEquals(202, alert.post("/events", """{"source":"ci-cd","kind":"x","key":"$key","title":"x"}""",
            RevisionMarkers.ALERT_SECRET, "X-Alert-Secret").status)
        assertEquals(1, raw.jdbc.queryForObject("SELECT COUNT(*) FROM incident WHERE key = ?", Int::class.java, key), "사건이 다른 연결에 보이지 않는다")

        raw.jdbc.execute("DROP TRIGGER block_settings")
        val sentBefore = lab.discordTexts().count { it.contains("beta") }
        alert.runRound()
        assertNotNull(raw.appliedAt(2), "원인을 걷은 뒤에도 적용하지 않았다")
        assertFalse(raw.stateRows().containsKey("beta"))
        assertEquals(listOf("2"), keysOf(alert.incidentsOf("settings_change")))
        assertEquals(1, lab.discordTexts().count { it.contains("beta") } - sentBefore, "설정 변경 알림이 한 번이 아니다")
        alert.runRound()
        assertEquals(1, alert.incidentsOf("settings_change").size)
    }

    @Test
    fun `바퀴마다의 지우기가 실패해도 적용이 뺀 이름의 줄을 지워 다시 더한 이름은 옛 DOWN 을 이어받지 않는다`() {
        val alert = lab.start()
        lab.set("beta", "/health", FakeTargets.Behavior.COMPONENTS_DOWN)
        alert.runRounds(3)
        assertEquals("DOWN", lab.db().stateRows()["beta"]?.get("status"), "준비")
        created(alert.postRevision(1, listOf(monitor("alpha"))))
        val raw = lab.db()
        // 판 2 의 설정 변경 사건이 들어간 뒤의 지우기만 막는다 — 적용 트랜잭션 안의 지우기는 사건 넣기 앞이라 지나간다
        raw.jdbc.execute("CREATE TRIGGER block_round_delete BEFORE DELETE ON monitor_state WHEN EXISTS " +
            "(SELECT 1 FROM incident WHERE kind = 'settings_change' AND key = '2') BEGIN SELECT RAISE(ABORT, 'blocked'); END")
        alert.runRound()
        assertNotNull(raw.appliedAt(2), "준비: 판 2 가 적용되지 않았다")
        raw.jdbc.execute("DROP TRIGGER block_round_delete")

        created(alert.postRevision(2, listOf(monitor("alpha"), betaLine)))                                          // 여전히 죽어 있다
        alert.runRound()
        val beta = raw.stateRows()["beta"]
        assertNotNull(beta, "다시 더한 beta 의 줄이 없다")
        assertNotEquals("DOWN", beta!!["status"], "다시 더한 beta 가 옛 DOWN 을 이어받았다: $beta")
        assertEquals(1, (beta["consecutive_failures"] as Number).toInt(), "처음부터 세지 않았다: $beta")
        assertEquals("UNKNOWN", alert.monitorStates().getValue("beta").path("status").asString())
    }

    // ---------------------------------------------------------------- 깨진 판

    @Test
    fun `글이 깨진 판은 읽을 수 없음으로 드러나고 되돌릴 수 없으며 같은 목록으로 새 판을 써 벗어나 다음 바퀴에 적용된다`() {
        val alert = lab.start()
        val gammaList = listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL"))
        created(alert.postRevision(1, gammaList))
        lab.set("gamma", "/health", FakeTargets.Behavior.DOWN)
        alert.runRounds(3)                                                                                          // 2 적용 · gamma DOWN
        assertEquals("DOWN", lab.db().stateRows()["gamma"]?.get("status"), "준비")
        lab.db().jdbc.update("UPDATE settings_revision SET monitors = 'not json' WHERE id = 2")                     // DB 를 손으로 고쳤다

        val list = alert.get("/settings/revisions")
        assertEquals(200, list.status, list.text)
        val entries = nodes(list.json().path("data").path("revisions"))
        val one = entries.single { it.path("id").asInt() == 1 }
        val two = entries.single { it.path("id").asInt() == 2 }
        assertTrue(one.path("readable").isBoolean && one.path("readable").asBoolean(), "읽히는 판: $one")
        assertEquals("seed", one.path("created_by").asString(), list.text)
        assertEquals(2, one.path("monitor_count").asInt(), list.text)
        assertTrue(two.path("readable").isBoolean && !two.path("readable").asBoolean(), "깨진 판: $two")
        assertTrue(two.path("monitor_count").isNull, "깨진 판의 monitor_count: $two")
        assertTrue(two.path("summary").isNull, "깨진 판의 summary: $two")

        val broken = alert.get("/settings/revisions/2")
        assertEquals(200, broken.status, broken.text)
        assertFalse(broken.json().path("data").path("readable").asBoolean(true), broken.text)
        assertTrue(broken.json().path("data").path("monitors").isNull, broken.text)
        val first = alert.get("/settings/revisions/1")
        assertEquals(200, first.status, first.text)
        assertTrue(first.json().path("data").path("readable").asBoolean(false), first.text)
        assertEquals(listOf("alpha", "beta"), nodes(first.json().path("data").path("monitors")).map { it.path("name").asString() })

        val restoreBroken = alert.post("/settings/revisions/2/restore", """{"requested_by":"jun","base_revision":2}""")
        assertEquals(422, restoreBroken.status, restoreBroken.text)
        // 검사 422 의 꼴(`errors[]` 의 code)이든 error.code 든 — 계약은 낱말만 정한다
        val error = restoreBroken.json().path("error")
        val codes = listOf(error.path("code").asString()) + nodes(error.path("errors")).map { it.path("code").asString() }
        assertTrue("unreadable_revision" in codes, "깨진 판으로 되돌리기의 사유가 unreadable_revision 이 아니다: ${restoreBroken.text}")
        assertEquals(409, alert.post("/settings/revisions/2/restore", """{"requested_by":"jun","base_revision":1}""").status, "낡은 base 의 409 가 먼저")

        val fixed = alert.postRevision(2, gammaList)                                                                // 깨지기 전과 같은 목록
        assertEquals(201, fixed.status, "같은 목록 견주기에서 넘어졌다: ${fixed.text}")
        assertEquals(3, fixed.json().path("data").path("revision").asInt())
        alert.runRound()
        assertEquals(3, alert.settings().path("revision").asInt(), "고친 판이 적용되지 않았다")
        assertNotNull(lab.db().appliedAt(3))

        // 깨진 판 다음의 판이 gamma 를 빼면 — 앞 판과의 차이를 알 수 없어도 닫힌 DOWN 은 사건에 실린다
        lab.db().jdbc.update("UPDATE settings_revision SET monitors = 'not json' WHERE id = 3")
        created(alert.postRevision(3, listOf(monitor("alpha"))))
        alert.runRound()
        assertEquals(4, alert.settings().path("revision").asInt())
        val change = alert.incidentsOf("settings_change").first()
        assertEquals("4", change.path("key").asString(), "$change")
        assertTrue(change.path("detail").asString().contains("gamma"), "닫힌 DOWN 의 이름이 없다: $change")
        assertFalse(lab.db().stateRows().containsKey("gamma"))
    }
}
