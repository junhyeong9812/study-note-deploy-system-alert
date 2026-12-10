package xyz.junproject.alert.settings

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path

/**
 * A1 「IP · 비밀값이 새지 않는다」 — 주소는 설정 이름 + 경로로만 오간다. 주소 설정의 값(표식 · 가짜 대상의 포트 · 127.0.0.1 · 표식 대역)이
 * 어떤 응답 본문 · 실패 사유 · 알림 본문 · 기록(DB) · 로그에도 없다. 실패 사유는 지금의 꼴(상태 코드와 대상이 답한 상태 글 · 구성 요소 이름 ·
 * 시간 제한 문구) 아니면 예외로 끝난 경우의 고정 낱말(`unreachable` · `failed`)이다 — 예외의 문구를 싣지 않는다.
 * (7-1 의 `SettingsControllerTest` 와 같은 방식 — 값에 표식을 넣고 전수로 찾는다)
 */
@ExtendWith(OutputCaptureExtension::class)
class RevisionLeakTest {
    @TempDir lateinit var directory: Path
    private lateinit var lab: RevisionLab
    private val mapper = ObjectMapper()

    @BeforeEach fun open() { lab = RevisionLab(directory) }
    @AfterEach fun close() = lab.close()

    private fun probe(alert: AlertInstance, variable: String, path: String, expect: String = "status"): Reply {
        val body = mapper.writeValueAsString(mapOf("address_variable" to variable, "path" to path, "expect" to expect))
        repeat(3) {
            val reply = alert.post("/settings/monitors/probe", body)
            if (reply.status != 429) return reply
            Thread.sleep(reply.json().path("error").path("retry_after_seconds").asLong(5) * 1000 + 300)
        }
        error("probe 가 계속 429 다")
    }

    @Test
    fun `감시의 실패 사유는 지금의 꼴 그대로이고 연결 실패는 고정 낱말 unreachable 이다`() {
        val alert = lab.start()
        assertEquals(201, alert.postRevision(1, listOf(
            monitor("alpha"),
            monitor("beta", "MONITOR_BETA_URL", "/health", "components"),
            monitor("refused", "MONITOR_REFUSED_URL"),
            monitor("gamma", "MONITOR_GAMMA_URL", "/stall"),
        )).status)
        lab.set("alpha", "/health", FakeTargets.Behavior.DOWN)                  // 본문의 status 에 표식
        lab.set("beta", "/health", FakeTargets.Behavior.COMPONENTS_DOWN)
        lab.set("gamma", "/stall", FakeTargets.Behavior.STALL)
        alert.runRound()                                                          // 적용 + 첫 확인(gamma 는 시간 제한 5초)
        lab.targets.releaseStalled()
        lab.set("gamma", "/stall", FakeTargets.Behavior.DOWN)
        alert.runRounds(2)

        val expected = mapOf("alpha" to RevisionMarkers.STATUS_503, "beta" to RevisionMarkers.COMPONENTS_REDIS, "refused" to "unreachable",
            "gamma" to RevisionMarkers.STATUS_503)
        val states = alert.monitorStates()
        for ((name, reason) in expected) assertEquals(reason, states.getValue(name).path("reason").asString(), "$name 의 /monitors 사유")
        val rows = lab.db().stateRows()
        for ((name, reason) in expected) assertEquals(reason, rows.getValue(name)["last_reason"], "$name 의 monitor_state.last_reason")
        val down = alert.incidentsOf("monitor_down")
        assertEquals(1, down.size, "같은 바퀴의 DOWN 은 한 알림: $down")
        for ((name, reason) in expected) assertTrue(down.single().path("detail").asString().contains("$name: $reason"), "알림 본문의 $name 사유: ${down.single()}")
        for (reason in states.values.map { it.path("reason").asString() }) {
            assertTrue(RevisionMarkers.reasonCategory.matches(reason), "갈래가 아닌 사유: '$reason'")
        }
    }

    @Test
    fun `첫 바퀴에 시간 제한을 넘긴 대상의 사유는 시간 제한의 고정 문구다`() {
        val alert = lab.start()
        assertEquals(201, alert.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL", "/stall"))).status)
        lab.set("gamma", "/stall", FakeTargets.Behavior.STALL)
        alert.runRound()
        lab.targets.releaseStalled()
        assertEquals("5초 안에 응답이 끝나지 않았다", alert.monitorStates().getValue("gamma").path("reason").asString())
    }

    @Test
    fun `감시 파일로 도는 자리에서 주소를 읽지 못한 대상의 사유는 고정 낱말이고 풀어 쓴 주소가 어디에도 없다`(output: CapturedOutput) {
        // `|` 가 든 경로는 판의 검사에서 떨어지므로 씨앗으로 옮길 수 없다 → 파일로 돈다. 풀어 쓴 주소는 URI 로 읽히지 않아
        // 확인이 예외로 끝난다(JDK 의 그 예외 문구에는 풀어 쓴 주소 전체가 든다).
        val alert = lab.start(RevisionLab.yaml(
            "{ name: alpha, url: \"\${MONITOR_ALPHA_URL}/health\" }",
            "{ name: pipe, url: \"\${MONITOR_GAMMA_URL}/a|b\" }",
        ))
        assertEquals("seed_unconvertible", alert.settings().path("emergency_reason").asString(), "준비: 파일로 돌지 않는다")
        alert.runRounds(3)

        val reason = alert.monitorStates().getValue("pipe").path("reason").asString()
        assertTrue(reason in RevisionMarkers.exceptionWords, "예외로 끝난 확인의 사유가 고정 낱말이 아니다: '$reason'")
        assertEquals(reason, lab.db().stateRows().getValue("pipe")["last_reason"], "monitor_state.last_reason")
        val down = alert.incidentsOf("monitor_down")
        assertEquals(listOf("pipe"), down.map { it.path("key").asString() }, "준비: 장애 알림이 없다")
        assertTrue(down.single().path("detail").asString().contains(reason), "${down.single()}")

        val forbidden = lab.forbidden() + listOf("Illegal character")   // 가린 주소의 경로(`/a|b`)는 내도 된다 — 값 · 포트 · 예외 문구만 찾는다
        for (text in alert.responses + lab.discordTexts()) assertEquals(emptyList<String>(), SettingsMarkers.leaks(text, forbidden), "새었다: $text")
        val records = lab.db().jdbc.queryForList("SELECT * FROM incident").map { it.toString() } +
            lab.db().jdbc.queryForList("SELECT * FROM monitor_state").map { it.toString() }
        for (text in records) assertEquals(emptyList<String>(), SettingsMarkers.leaks(text, forbidden), "기록에 새었다: $text")
        assertEquals(emptyList<String>(), SettingsMarkers.leaks(output.toString(), forbidden), "로그에 새었다")
    }

    @Test
    fun `풀어 쓴 주소와 주소 설정의 값이 어떤 응답 · 기록 · 알림 · 로그에도 없다`(output: CapturedOutput) {
        val alert = lab.start()
        lab.set("alpha", "/health", FakeTargets.Behavior.DOWN)
        lab.set("beta", "/health", FakeTargets.Behavior.COMPONENTS_DOWN)

        // 읽기 경로 전부
        alert.get("/settings"); alert.get("/settings/revisions"); alert.get("/settings/revisions/1"); alert.get("/settings/revisions/999")
        // 쓰기 · 거절 · 되돌리기
        assertEquals(201, alert.postRevision(1, listOf(monitor("alpha"), monitor("beta", "MONITOR_BETA_URL", "/health", "components"),
            monitor("refused", "MONITOR_REFUSED_URL"), monitor("gamma", "MONITOR_GAMMA_URL"))).status)
        assertEquals(422, alert.postRevision(2, listOf(monitor("x", "DISCORD_WEBHOOK_URL"), monitor("y", "MONITOR_ALPHA_URL", "/a@b"))).status)
        assertEquals(409, alert.postRevision(1, listOf(monitor("alpha"))).status)
        // probe — 정상 · 503(본문에 표식) · 구성 요소 · 연결 거절
        probe(alert, "MONITOR_GAMMA_URL", "/health")
        probe(alert, "MONITOR_ALPHA_URL", "/health")
        probe(alert, "MONITOR_BETA_URL", "/health", "components")
        probe(alert, "MONITOR_REFUSED_URL", "/health")
        // 바퀴 — 적용(설정 변경 알림) · DOWN 알림
        alert.runRounds(3)
        // 빼서 닫기 · 되돌리기
        assertEquals(201, alert.postRevision(2, listOf(monitor("gamma", "MONITOR_GAMMA_URL"))).status)
        alert.runRound()
        assertEquals(201, alert.post("/settings/revisions/2/restore", """{"requested_by":"jun","base_revision":3}""").status)
        alert.runRound()
        alert.get("/settings"); alert.get("/settings/revisions"); alert.get("/settings/revisions/2"); alert.get("/settings/revisions/4")
        alert.get("/monitors", RevisionMarkers.ALERT_SECRET, "X-Alert-Secret")
        alert.get("/incidents?limit=200", RevisionMarkers.ALERT_SECRET, "X-Alert-Secret")
        assertTrue(alert.incidentsOf("settings_change").size >= 2, "준비: 설정 변경 알림이 없다")
        assertTrue(alert.incidentsOf("monitor_down").isNotEmpty(), "준비: 장애 알림이 없다")

        val forbidden = lab.forbidden()
        for (text in alert.responses) assertEquals(emptyList<String>(), SettingsMarkers.leaks(text, forbidden), "응답에 새었다: $text")
        for (text in lab.discordTexts()) assertEquals(emptyList<String>(), SettingsMarkers.leaks(text, forbidden), "알림에 새었다: $text")
        val db = lab.db()
        val records = db.revisions().map { it.toString() } +
            db.jdbc.queryForList("SELECT * FROM incident").map { it.toString() } +
            db.jdbc.queryForList("SELECT * FROM monitor_state").map { it.toString() } +
            db.jdbc.queryForList("SELECT * FROM monitor_change").map { it.toString() }
        for (text in records) assertEquals(emptyList<String>(), SettingsMarkers.leaks(text, forbidden), "기록에 새었다: $text")
        assertEquals(emptyList<String>(), SettingsMarkers.leaks(output.toString(), forbidden), "로그에 새었다")
    }
}
