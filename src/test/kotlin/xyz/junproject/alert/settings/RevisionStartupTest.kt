package xyz.junproject.alert.settings

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * A1 「뜰 때」 — 적용된 최신 판 → 풀리지 않으면 그 앞의 적용된 판 → 판이 없으면 씨앗 → 저장소를 못 쓰거나 풀리는 판이 없으면 파일 + emergency →
 * 파일도 못 풀면 기동 실패. 판으로 떴으면 파일은 읽지 않는다. 뜨는 것은 적용이 아니다(표식 · 알림 · 닫기 없음).
 * 재시작 = 앱을 닫고 같은 DB 파일로 다시 띄운다.
 */
class RevisionStartupTest {
    @TempDir lateinit var directory: Path
    private lateinit var lab: RevisionLab

    @BeforeEach fun open() { lab = RevisionLab(directory) }
    @AfterEach fun close() = lab.close()

    private fun created(reply: Reply) = assertEquals(201, reply.status, reply.text)
    private fun names(settings: tools.jackson.databind.JsonNode) = nodes(settings.path("monitors")).map { it.path("name").asString() }

    @Test
    fun `적용된 판 가운데 가장 큰 것으로 뜨고 아직 적용 전인 판은 뜨는 것만으로 적용하지 않는다`() {
        val first = lab.start()
        created(first.postRevision(1, listOf(monitor("alpha"))))                                           // 2
        first.runRound()                                                                                   // 2 적용
        created(first.postRevision(2, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL"))))    // 3 — 적용 전
        first.close()

        val restarted = lab.start()
        val settings = restarted.settings()
        assertEquals(2, settings.path("revision").asInt(), "적용된 판 가운데 가장 큰 것이 아니다: $settings")
        assertEquals(3, settings.path("latest_revision").asInt(), "$settings")
        assertEquals(listOf("alpha"), names(settings))
        assertNull(lab.db().appliedAt(3), "뜨는 것이 표식을 채웠다")
        assertEquals(1, restarted.incidentsOf("settings_change").size, "뜨는 것이 알렸다")

        restarted.runRound()
        assertEquals(3, restarted.settings().path("revision").asInt())
        assertNotNull(lab.db().appliedAt(3))
        assertEquals(2, restarted.incidentsOf("settings_change").size, "다음 바퀴가 적용하며 한 번 알려야 한다")
    }

    @Test
    fun `판을 만든 뒤 적용 전에 다시 떠도 다음 바퀴가 적용하고 뺀 대상을 닫고 알림이 한 번 나간다`() {
        val first = lab.start()
        lab.set("beta", "/health", FakeTargets.Behavior.DOWN)
        first.runRounds(3)
        assertEquals("DOWN", lab.db().stateRows()["beta"]?.get("status"), "준비: beta 가 DOWN 이 아니다")
        created(first.postRevision(1, listOf(monitor("alpha"))))                                           // beta 를 뺀 2 — 적용 전에 내려간다
        first.close()

        val restarted = lab.start()
        assertEquals(1, restarted.settings().path("revision").asInt())
        assertEquals("DOWN", lab.db().stateRows()["beta"]?.get("status"), "뜨는 것이 뺀 대상을 닫았다")
        assertNull(lab.db().appliedAt(2), "뜨는 것이 표식을 채웠다")
        assertEquals(0, restarted.incidentsOf("settings_change").size, "뜨는 것이 알렸다")
        val sentBefore = lab.receiver.bodies.size

        restarted.runRound()
        assertEquals(2, restarted.settings().path("revision").asInt())
        assertFalse(lab.db().stateRows().containsKey("beta"), "뺀 대상의 줄이 남았다")
        val changes = restarted.incidentsOf("settings_change")
        assertEquals(1, changes.size, "$changes")
        assertTrue(changes.single().path("detail").asString().contains("beta"), "닫힌 DOWN 이 알림에 없다: ${changes.single()}")
        assertEquals(1, lab.receiver.bodies.size - sentBefore, "설정 변경 알림이 한 번이 아니다: ${lab.discordTexts()}")
        restarted.runRounds(2)
        assertEquals(1, restarted.incidentsOf("settings_change").size, "같은 판을 또 알렸다")
    }

    @Test
    fun `적용된 최신 판을 풀 수 없으면 그 앞의 적용된 판으로 뜨고 바퀴는 revision_unresolvable 을 밝힌다`() {
        val first = lab.start()
        created(first.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL"))))
        first.runRound()
        first.close()

        val restarted = lab.start(without = setOf("MONITOR_GAMMA_URL"))                                    // 그 판의 주소 설정이 서버에서 사라졌다
        assertEquals(1, restarted.settings().path("revision").asInt(), "앞의 적용된 판으로 뜨지 않았다")
        assertEquals(listOf("alpha", "beta"), names(restarted.settings()))
        restarted.runRound()
        val settings = restarted.settings()
        assertEquals(1, settings.path("revision").asInt(), "$settings")
        assertEquals(2, settings.path("latest_revision").asInt(), "$settings")
        assertTrue(settings.path("emergency").asBoolean(false), "$settings")
        assertEquals("revision_unresolvable", settings.path("emergency_reason").asString(), "$settings")
        assertEquals(1, restarted.incidentsOf("settings_change").size, "풀 수 없는 판으로 알렸다")
    }

    @Test
    fun `판으로 떴으면 감시 파일이 깨져 있거나 가리킨 설정이 없어도 뜬다`() {
        lab.start().close()                                                                                 // 씨앗
        for (broken in listOf("monitors: [ { name: x, url: \"\${MONITOR_NOWHERE_URL}/health\" } ]", "not: [valid", "monitors: []")) {
            val restarted = lab.start(broken)
            val settings = restarted.settings()
            assertEquals(1, settings.path("revision").asInt(), "$broken: $settings")
            assertFalse(settings.path("emergency").asBoolean(true), "$broken: $settings")
            assertEquals(listOf("alpha", "beta"), names(settings), broken)
            restarted.close()
        }
    }

    @Test
    fun `저장소를 열 수 없으면 감시 파일로 뜨고 emergency 를 밝히며 health 의 상태 코드는 그대로다`() {
        val notADirectory = Files.createFile(directory.resolve("not-a-directory"))
        val alert = lab.start(RevisionLab.yaml("{ name: front, url: \"\${MONITOR_ALPHA_URL}/health\" }"), dataPath = notADirectory.resolve("alert.db"))
        val settings = alert.settings()
        assertTrue(settings.path("emergency").asBoolean(false), "$settings")
        assertEquals("store_unavailable", settings.path("emergency_reason").asString(), "$settings")
        assertTrue(settings.path("revision").isNull, "$settings")
        assertEquals(listOf("front"), names(settings))
        assertEquals(200, alert.get("/health", secret = null).status, "뜬 직후 /health")
        alert.runRound()
        val health = alert.get("/health", secret = null)
        assertEquals(200, health.status, health.text)
        assertEquals("ok", health.json().path("status").asString(), "비상 설정으로도 감시는 돈다")
    }

    @Test
    fun `저장소도 감시 파일도 쓸 수 없으면 뜨지 않는다`() {
        val notADirectory = Files.createFile(directory.resolve("not-a-directory"))
        assertThrows(Exception::class.java) {
            lab.start(RevisionLab.yaml("{ name: x, url: \"\${MONITOR_NOWHERE_URL}/health\" }"), dataPath = notADirectory.resolve("alert.db"))
        }
    }

    @Test
    fun `판이 없고 감시 파일도 풀 수 없으면 뜨지 않는다`() {
        assertThrows(Exception::class.java) {
            lab.start(RevisionLab.yaml("{ name: x, url: \"\${MONITOR_NOWHERE_URL}/health\" }"))
        }
    }

    @Test
    fun `풀리는 판이 하나도 없으면 감시 파일로 뜨고 emergency 를 밝힌다`() {
        lab.start(RevisionLab.yaml("{ name: beta, url: \"\${MONITOR_BETA_URL}/health\" }")).close()        // 1번 판은 BETA 만 쓴다
        val restarted = lab.start(RevisionLab.yaml("{ name: alpha, url: \"\${MONITOR_ALPHA_URL}/health\" }"), without = setOf("MONITOR_BETA_URL"))
        val settings = restarted.settings()
        assertTrue(settings.path("emergency").asBoolean(false), "$settings")
        assertEquals("revision_unresolvable", settings.path("emergency_reason").asString(), "$settings")
        assertTrue(settings.path("revision").isNull, "파일로 도는데 판 번호가 있다: $settings")
        assertEquals(1, settings.path("latest_revision").asInt(), "$settings")
        assertEquals(listOf("alpha"), names(settings))
    }

    @Test
    fun `뜰 때 씨앗을 넣지 못했으면 바퀴가 다시 넣고 그 판으로 돈다 - 알리지 않는다`() {
        // 표를 만들어 둔다(씨앗으로 옮길 수 없는 파일로 한 번 띄운다 — 판은 넣지 않는다)
        lab.start(RevisionLab.yaml("{ name: odd, url: \"http://${RevisionMarkers.UNUSED_HOST}/health\" }")).close()
        val db = lab.db()
        assertEquals(0, db.revisionCount(), "준비")
        val lock = db.holdWriteLock()                                                                       // 뜨는 동안 쓰기를 막는다
        val alert = try { lab.start() } finally { lock.createStatement().use { it.execute("ROLLBACK") } }
        assertEquals(0, db.revisionCount(), "준비: 잠금 중에 씨앗이 들어갔다")
        val before = alert.settings()
        assertTrue(before.path("emergency").asBoolean(false), "$before")
        assertTrue(before.path("revision").isNull, "$before")

        alert.runRound()
        val rows = db.revisions()
        assertEquals(1, rows.size, "바퀴가 씨앗을 다시 넣지 않았다")
        assertEquals("seed", rows.single()["created_by"])
        val after = alert.settings()
        assertEquals(1, after.path("revision").asInt(), "$after")
        assertFalse(after.path("emergency").asBoolean(true), "$after")
        assertEquals(0, alert.incidentsOf("settings_change").size, "씨앗을 알렸다")
    }
}
