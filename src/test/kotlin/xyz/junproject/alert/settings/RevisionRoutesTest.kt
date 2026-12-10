package xyz.junproject.alert.settings

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * A1 「경로」 — 여섯 경로의 답과 답의 차례(401 → 깨진 본문 422 → 404 → 409 → 검사 422 → 503),
 * `GET /settings` 의 새 칸과 기존 칸, 판의 목록 · 한 판 · 되돌리기 · probe.
 */
class RevisionRoutesTest {
    @TempDir lateinit var directory: Path
    private lateinit var lab: RevisionLab
    private val mapper = ObjectMapper()

    @BeforeEach fun open() { lab = RevisionLab(directory) }
    @AfterEach fun close() = lab.close()

    private fun revisionOf(reply: Reply): Int {
        assertEquals(201, reply.status, reply.text)
        return reply.json().path("data").path("revision").asInt()
    }

    private fun restoreBody(base: Any?, requestedBy: String = "jun") =
        mapper.writeValueAsString(mapOf("requested_by" to requestedBy, "base_revision" to base))

    private fun probeBody(variable: String, path: String, expect: String = "status") =
        mapper.writeValueAsString(mapOf("address_variable" to variable, "path" to path, "expect" to expect))

    /** probe 한 번 — 이 자리의 5초 간격에 걸리면 알려 준 만큼 기다렸다 다시 부른다 */
    private fun probe(alert: AlertInstance, variable: String, path: String, expect: String = "status"): Reply {
        repeat(3) {
            val reply = alert.post("/settings/monitors/probe", probeBody(variable, path, expect))
            if (reply.status != 429) return reply
            Thread.sleep(reply.json().path("error").path("retry_after_seconds").asLong(5) * 1000 + 300)
        }
        fail<Unit>("probe 가 계속 429 다")
        error("unreachable")
    }

    private fun revisionList(alert: AlertInstance): List<tools.jackson.databind.JsonNode> {
        val reply = alert.get("/settings/revisions")
        assertEquals(200, reply.status, reply.text)
        return nodes(reply.json().path("data").path("revisions"))
    }

    private fun namesOf(node: tools.jackson.databind.JsonNode) = nodes(node).map { it.asString() }.toSet()

    // ---------------------------------------------------------------- 인증과 답의 차례

    @Test
    fun `여섯 경로 모두 비밀값이 맞지 않으면 7-1 과 글자까지 같은 401 이고 숫자 아닌 번호 · 깨진 본문보다 먼저다`() {
        val alert = lab.start()
        val reference = alert.get("/settings", secret = null)
        assertEquals(401, reference.status)
        val valid = AlertInstance.revisionBody(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL")))
        val requests: List<Pair<String, (String?, String) -> Reply>> = listOf(
            "GET revisions" to { secret, header -> alert.get("/settings/revisions", secret, header) },
            "GET revisions/1" to { secret, header -> alert.get("/settings/revisions/1", secret, header) },
            "GET revisions/abc" to { secret, header -> alert.get("/settings/revisions/abc", secret, header) },
            "POST revisions" to { secret, header -> alert.post("/settings/revisions", valid, secret, header) },
            "POST revisions 깨진 본문" to { secret, header -> alert.post("/settings/revisions", "{broken", secret, header) },
            "POST restore" to { secret, header -> alert.post("/settings/revisions/1/restore", restoreBody(1), secret, header) },
            "POST restore abc 깨진 본문" to { secret, header -> alert.post("/settings/revisions/abc/restore", "{broken", secret, header) },
            "POST probe" to { secret, header -> alert.post("/settings/monitors/probe", probeBody("MONITOR_ALPHA_URL", "/health"), secret, header) },
            "POST probe 깨진 본문" to { secret, header -> alert.post("/settings/monitors/probe", "{broken", secret, header) },
        )
        val credentials = listOf<Pair<String?, String>>(
            null to RevisionMarkers.SETTINGS_HEADER, "wrong" to RevisionMarkers.SETTINGS_HEADER, "" to RevisionMarkers.SETTINGS_HEADER,
            RevisionMarkers.ALERT_SECRET to RevisionMarkers.SETTINGS_HEADER,          // 여럿이 쓰는 비밀값으로는 판을 만들거나 켤 수 없다
            RevisionMarkers.ALERT_SECRET to "X-Alert-Secret",
            RevisionMarkers.SETTINGS_SECRET to "X-Alert-Secret",
        )
        for ((what, request) in requests) for ((secret, header) in credentials) {
            val reply = request(secret, header)
            assertEquals(401, reply.status, "$what · $header=${secret?.take(6)}: ${reply.text}")
            assertEquals(reference.text, reply.text, "$what: 401 의 본문이 7-1 과 다르다")
        }
        assertEquals(1, lab.db().revisionCount(), "거절한 요청이 판을 남겼다")
        assertEquals(0, lab.targets.received.size, "거절한 probe 가 대상을 불렀다")
        assertEquals(200, alert.post("/settings/monitors/probe", probeBody("MONITOR_ALPHA_URL", "/health")).status, "거절한 probe 가 간격을 차지했다")
    }

    @Test
    fun `되돌리기의 차례 - 깨진 본문 422 가 404 보다 · 404 가 409 보다 · 409 가 검사 422 보다 먼저다`() {
        val blue = lab.start()
        revisionOf(blue.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL"))))   // 2

        val broken = blue.post("/settings/revisions/abc/restore", "{broken")
        assertEquals(422, broken.status, broken.text)
        assertEquals("invalid_request", broken.json().path("error").path("code").asString())
        for (id in listOf("abc", "999", "0", "-1")) {
            assertEquals(404, blue.post("/settings/revisions/$id/restore", restoreBody(1)).status, "없는 판 $id 을 낡은 base 와 함께 — 404 가 먼저")
        }
        val stale = blue.post("/settings/revisions/1/restore", restoreBody(1))
        assertEquals(409, stale.status, stale.text)
        assertEquals(2, stale.json().path("error").path("latest_revision").asInt(), stale.text)

        // 1번 판(beta 가 MONITOR_BETA_URL 을 쓴다)을 그 설정이 없는 자리에서 되돌리면 검사에 걸린다
        // 이 자리에서 적용된 판은 1번뿐이라 풀 수 없다(BETA 없음) → 감시 파일로 뜬다 — 그 파일은 BETA 없이 풀리는 것이어야 한다
        val green = lab.start(RevisionLab.yaml("{ name: alpha, url: \"\${MONITOR_ALPHA_URL}/health\" }"), without = setOf("MONITOR_BETA_URL"))
        val unresolvable = green.post("/settings/revisions/1/restore", restoreBody(2))
        assertEquals(422, unresolvable.status, unresolvable.text)
        val places = nodes(unresolvable.json().path("error").path("errors")).map { it.path("index").asInt() to it.path("field").asString() }
        assertEquals(setOf(1 to "address_variable"), places.toSet(), unresolvable.text)
        val staleAndUnresolvable = green.post("/settings/revisions/1/restore", restoreBody(1))
        assertEquals(409, staleAndUnresolvable.status, "409 가 검사보다 먼저: ${staleAndUnresolvable.text}")
        assertEquals(2, lab.db().revisionCount(), "거절한 되돌리기가 판을 남겼다")
    }

    // ---------------------------------------------------------------- GET /settings

    @Test
    fun `설정 보기에 도는 판 · 최신 판 · 비상 여부 · 고를 수 있는 주소 설정 이름이 더해지고 기존 칸은 그대로다`() {
        val alert = lab.start()
        val reply = alert.get("/settings")
        assertEquals(200, reply.status, reply.text)
        val data = reply.json().path("data")
        assertEquals(1, data.path("revision").asInt(), "$data")
        assertEquals(1, data.path("latest_revision").asInt(), "$data")
        assertTrue(data.path("emergency").isBoolean && !data.path("emergency").asBoolean(), "$data")
        assertTrue(data.path("emergency_reason").isNull, "$data")

        val names = nodes(data.path("address_variables")).map { it.asString() }
        assertTrue(names.containsAll(lab.selectable), "고를 수 있는 이름이 빠졌다: $names")
        assertEquals(emptyList<String>(), names.filter { it in lab.notSelectable }, "고를 수 없는 이름이 나왔다")
        assertTrue(names.all { Regex("^MONITOR_[A-Z0-9_]+_URL$").matches(it) }, "꼴이 다른 이름: $names")

        // 기존 칸(7-1) — 이름과 뜻 그대로, 감시 대상과 가린 주소는 도는 판에서
        val monitors = nodes(data.path("monitors"))
        assertEquals(listOf("alpha", "beta"), monitors.map { it.path("name").asString() })
        assertEquals(listOf("status", "components"), monitors.map { it.path("expect").asString() })
        assertEquals(listOf("\${MONITOR_ALPHA_URL}/health", "\${MONITOR_BETA_URL}/health"), monitors.map { it.path("address").asString() })
        assertEquals(listOf("discord", "slack", "mail"), nodes(data.path("channels")).map { it.path("kind").asString() })
        for (rule in listOf("failure_threshold", "remind_every_seconds", "event_suppress_seconds", "round_interval_seconds", "summary_cron", "summary_zone")) {
            assertFalse(data.path("rules").path(rule).isMissingNode, "규칙 칸 $rule 이 없어졌다: $data")
        }
        assertTrue(data.path("active").isBoolean, "$data")
        assertEquals(emptyList<String>(), SettingsMarkers.leaks(reply.text, lab.forbidden()), reply.text)
    }

    @Test
    fun `새 판을 쓴 뒤 다음 바퀴 전까지는 도는 판이 최신 판보다 작고 감시 대상은 앞 판의 것이다`() {
        val alert = lab.start()
        revisionOf(alert.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL"))))
        val data = alert.settings()
        assertEquals(1, data.path("revision").asInt(), "$data")
        assertEquals(2, data.path("latest_revision").asInt(), "$data")
        assertEquals(listOf("alpha", "beta"), nodes(data.path("monitors")).map { it.path("name").asString() })
    }

    // ---------------------------------------------------------------- 판의 목록 · 한 판

    @Test
    fun `판의 목록은 번호 내림차순 최근 50 이고 누가 · 대상 수 · 앞 판과의 차이 · 적용 여부를 낸다`() {
        val alert = lab.start()
        val requester = "admin:jun <@1>"
        revisionOf(alert.postRevision(1, listOf(monitor("alpha", path = "/v2"), monitor("gamma", "MONITOR_GAMMA_URL")), requester))

        val entries = revisionList(alert)
        val two = entries.single { it.path("id").asInt() == 2 }
        val one = entries.single { it.path("id").asInt() == 1 }
        assertEquals(TestSend.neutralized(requester), two.path("created_by").asString(), "판에는 무력화한 꼴로 적는다")
        assertEquals("seed", one.path("created_by").asString())
        assertEquals(2, two.path("monitor_count").asInt())
        assertTrue(two.path("created_at").asString().isNotBlank(), "$two")
        assertEquals(setOf("gamma"), namesOf(two.path("summary").path("added")), "$two")
        assertEquals(setOf("beta"), namesOf(two.path("summary").path("removed")), "$two")
        assertEquals(setOf("alpha"), namesOf(two.path("summary").path("changed")), "$two")
        assertTrue(one.path("applied").asBoolean(false), "씨앗은 적용된 판이다: $one")
        assertFalse(two.path("applied").asBoolean(true), "바퀴 전인데 적용됐다고 한다: $two")

        alert.runRound()
        assertTrue(revisionList(alert).single { it.path("id").asInt() == 2 }.path("applied").asBoolean(false), "바퀴 뒤에도 적용되지 않았다")

        for (turn in 1..54) {   // 56번까지
            val latest = alert.latest()
            revisionOf(alert.postRevision(latest, listOf(monitor("alpha"), monitor("many-$turn", "MONITOR_GAMMA_URL"))))
        }
        val recent = revisionList(alert)
        assertEquals((56 downTo 7).toList(), recent.map { it.path("id").asInt() }, "최근 50 · 내림차순이 아니다")
    }

    @Test
    fun `한 판은 칸 넷과 가린 주소를 내고 없거나 숫자 아닌 번호는 404 다`() {
        val alert = lab.start()
        revisionOf(alert.postRevision(1, listOf(monitor("alpha", path = "/v2"), monitor("gamma", "MONITOR_GAMMA_URL", "/", "components"))))
        val reply = alert.get("/settings/revisions/2")
        assertEquals(200, reply.status, reply.text)
        val monitors = nodes(reply.json().path("data").path("monitors"))
        assertEquals(listOf("alpha", "gamma"), monitors.map { it.path("name").asString() })
        assertEquals(listOf("MONITOR_ALPHA_URL", "MONITOR_GAMMA_URL"), monitors.map { it.path("address_variable").asString() })
        assertEquals(listOf("/v2", "/"), monitors.map { it.path("path").asString() })
        assertEquals(listOf("status", "components"), monitors.map { it.path("expect").asString() })
        assertEquals(listOf("\${MONITOR_ALPHA_URL}/v2", "\${MONITOR_GAMMA_URL}/"), monitors.map { it.path("address").asString() })
        for (id in listOf("999", "0", "-1", "abc", "1.5", "99999999999999999999")) {
            assertEquals(404, alert.get("/settings/revisions/$id").status, "판 $id")
        }
        assertEquals(emptyList<String>(), SettingsMarkers.leaks(reply.text, lab.forbidden()), reply.text)
    }

    // ---------------------------------------------------------------- 되돌리기

    @Test
    fun `되돌리기는 그 판의 목록으로 새 판을 만들고 지금과 같은 목록이면 no_change 다`() {
        val alert = lab.start()
        revisionOf(alert.postRevision(1, listOf(monitor("alpha", path = "/v2"), monitor("gamma", "MONITOR_GAMMA_URL"))))
        val restored = revisionOf(alert.post("/settings/revisions/1/restore", restoreBody(2, "admin:kim")))
        assertEquals(3, restored)
        fun lines(id: Int) = nodes(alert.get("/settings/revisions/$id").json().path("data").path("monitors")).map {
            listOf(it.path("name").asString(), it.path("address_variable").asString(), it.path("path").asString(), it.path("expect").asString())
        }
        assertEquals(lines(1), lines(3), "되돌린 판의 목록이 그 판과 다르다")
        assertEquals(TestSend.neutralized("admin:kim"), revisionList(alert).single { it.path("id").asInt() == 3 }.path("created_by").asString())

        val same = alert.post("/settings/revisions/3/restore", restoreBody(3))
        assertEquals(422, same.status, same.text)
        assertEquals("no_change", same.json().path("error").path("code").asString(), same.text)
        val alsoSame = alert.post("/settings/revisions/1/restore", restoreBody(3))
        assertEquals("no_change", alsoSame.json().path("error").path("code").asString(), alsoSame.text)
        assertEquals(3, lab.db().revisionCount())
    }

    // ---------------------------------------------------------------- probe

    @Test
    fun `probe 는 한 번 불러 본 결과를 지금의 사유 꼴로 답하고 아무것도 저장하거나 알리지 않는다`() {
        val alert = lab.start()
        lab.set("alpha", "/down", FakeTargets.Behavior.DOWN)
        lab.set("beta", "/parts", FakeTargets.Behavior.COMPONENTS_DOWN)
        val before = lab.db().revisions()
        val incidentsBefore = alert.incidents().size

        val healthy = probe(alert, "MONITOR_ALPHA_URL", "/health")
        assertEquals(200, healthy.status, healthy.text)
        assertTrue(healthy.json().path("data").path("healthy").asBoolean(false), healthy.text)
        assertEquals(1, lab.targets.receivedFor("alpha-Wq", "/health"), "그 주소를 한 번 부르지 않았다")

        val cases = listOf(
            Triple("MONITOR_ALPHA_URL", "/down", "status") to RevisionMarkers.STATUS_503,
            Triple("MONITOR_BETA_URL", "/parts", "components") to RevisionMarkers.COMPONENTS_REDIS,
            Triple("MONITOR_REFUSED_URL", "/health", "status") to "unreachable",
        )
        for ((request, reason) in cases) {
            val reply = probe(alert, request.first, request.second, request.third)
            assertEquals(200, reply.status, reply.text)
            assertFalse(reply.json().path("data").path("healthy").asBoolean(true), reply.text)
            assertEquals(reason, reply.json().path("data").path("reason").asString(), reply.text)
        }
        assertEquals(before, lab.db().revisions(), "probe 가 판을 남겼다")
        assertEquals(incidentsBefore, alert.incidents().size, "probe 가 사건을 남겼다")
        assertEquals(0, lab.receiver.bodies.size, "probe 가 알렸다")
    }

    @Test
    fun `probe 는 3초 안에 끝나고 넘기면 시간 제한의 고정 문구다`() {
        val alert = lab.start()
        lab.set("gamma", "/stall", FakeTargets.Behavior.STALL)
        val started = System.nanoTime()
        val reply = probe(alert, "MONITOR_GAMMA_URL", "/stall")
        val elapsed = Duration.ofNanos(System.nanoTime() - started)
        lab.targets.releaseStalled()
        assertEquals(200, reply.status, reply.text)
        assertEquals("3초 안에 응답이 끝나지 않았다", reply.json().path("data").path("reason").asString(), reply.text)
        assertTrue(elapsed < Duration.ofMillis(4500), "기한 3초를 넘겨 매달렸다: $elapsed")
    }

    @Test
    fun `probe 는 이 자리에서 5초에 한 번이고 429 의 꼴은 시험 발송과 같다`() {
        val alert = lab.start()
        assertEquals(200, alert.post("/settings/monitors/probe", probeBody("MONITOR_ALPHA_URL", "/health")).status)
        val tooSoon = alert.post("/settings/monitors/probe", probeBody("MONITOR_ALPHA_URL", "/health"))
        assertEquals(429, tooSoon.status, tooSoon.text)
        val error = tooSoon.json().path("error")
        assertEquals("too_soon", error.path("code").asString(), tooSoon.text)
        val retryAfter = error.path("retry_after_seconds").asInt()
        assertTrue(retryAfter in 1..5, tooSoon.text)
        assertEquals(retryAfter.toString(), tooSoon.header("Retry-After"), "Retry-After 머리글")
        assertEquals(1, lab.targets.receivedFor("alpha-Wq", "/health"), "간격 안의 probe 가 대상을 불렀다")
        Thread.sleep(retryAfter * 1000L + 300)
        assertEquals(200, alert.post("/settings/monitors/probe", probeBody("MONITOR_ALPHA_URL", "/health")).status, "간격이 지나도 막혔다")
    }

    @Test
    fun `probe 와 시험 발송은 서로의 간격을 막지 않는다`() {
        val alert = lab.start()
        assertEquals(200, alert.post("/settings/monitors/probe", probeBody("MONITOR_ALPHA_URL", "/health")).status)
        val sent = alert.post("/settings/test-send", """{"requested_by":"jun"}""")
        assertEquals(200, sent.status, "probe 가 시험 발송을 막았다: ${sent.text}")
        Thread.sleep(5300)
        val probed = alert.post("/settings/monitors/probe", probeBody("MONITOR_ALPHA_URL", "/health"))
        assertEquals(200, probed.status, "시험 발송(30초 간격)이 probe 를 막았다: ${probed.text}")
    }

    @Test
    fun `probe 는 검사를 통과한 주소만 부르고 경로의 달러 중괄호를 치환하지 않는다`() {
        val alert = lab.start()
        val refused = listOf(
            probeBody("DISCORD_WEBHOOK_URL", "/"), probeBody("MONITOR_EMPTY_URL", "/"), probeBody("MONITOR_MISSING_URL", "/"),
            probeBody("MONITOR_ALPHA_URL", "/\${MONITOR_BETA_URL}"), probeBody("MONITOR_ALPHA_URL", "/a@b"),
            probeBody("MONITOR_ALPHA_URL", "/health", "fast"), "{broken",
        )
        for (body in refused) {
            val reply = alert.post("/settings/monitors/probe", body)
            assertEquals(422, reply.status, "$body → ${reply.text}")
        }
        assertEquals(emptyList<String>(), lab.targets.received.toList(), "거절한 probe 가 무언가를 불렀다")
        assertEquals(0, lab.receiver.bodies.size, "probe 가 채널 주소(웹훅)를 불렀다")
    }

    @Test
    fun `저장소가 없어도 probe 는 되고 다른 판 경로는 503 이며 깨진 본문 422 는 503 보다 먼저다`() {
        val notADirectory = Files.createFile(directory.resolve("not-a-directory"))
        val alert = lab.start(dataPath = notADirectory.resolve("alert.db"))
        val probed = probe(alert, "MONITOR_ALPHA_URL", "/health")
        assertEquals(200, probed.status, probed.text)
        assertTrue(probed.json().path("data").path("healthy").asBoolean(false), probed.text)
        val broken = alert.post("/settings/revisions", "{broken")
        assertEquals(422, broken.status, broken.text)
        assertEquals("invalid_request", broken.json().path("error").path("code").asString())
        assertEquals(503, alert.postRevision(0, listOf(monitor("alpha"))).status)
        assertEquals(401, alert.post("/settings/revisions", "{broken", secret = null).status, "인증이 무엇보다 먼저")
    }
}
