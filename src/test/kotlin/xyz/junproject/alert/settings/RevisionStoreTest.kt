package xyz.junproject.alert.settings

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A1 「저장」 — 표 `settings_revision` 의 씨앗 · 번호(`id = base + 1` 한 문장) · 고쳐지지 않음 · 새 표의 실패가 기존 기록을 끄지 않음 · 잠금 기한.
 * 진짜 앱 · 진짜 SQLite 파일 · 같은 파일을 여는 두 자리로 본다.
 */
class RevisionStoreTest {
    @TempDir lateinit var directory: Path
    private lateinit var lab: RevisionLab

    @BeforeEach fun open() { lab = RevisionLab(directory) }
    @AfterEach fun close() = lab.close()

    private fun ids(rows: List<Map<String, Any?>>) = rows.map { (it["id"] as Number).toInt() }
    private fun revisionOf(reply: Reply): Int {
        assertEquals(201, reply.status, reply.text)
        return reply.json().path("data").path("revision").asInt()
    }

    // ---------------------------------------------------------------- 씨앗

    @Test
    fun `판이 없으면 monitors yml 의 목록이 1번 판으로 적용된 채 seed 로 들어가고 알리지 않는다`() {
        val alert = lab.start()
        val rows = lab.db().revisions()
        assertEquals(listOf(1), ids(rows), "씨앗이 1번 판 하나가 아니다: $rows")
        assertEquals("seed", rows.single()["created_by"])
        assertNotNull(rows.single()["applied_at"], "씨앗은 적용된 채로 넣어야 한다")
        assertNotNull(rows.single()["created_at"])

        val settings = alert.settings()
        assertEquals(1, settings.path("revision").asInt(), "$settings")
        assertEquals(1, settings.path("latest_revision").asInt(), "$settings")
        assertFalse(settings.path("emergency").asBoolean(true), "$settings")
        assertTrue(settings.path("emergency_reason").isNull, "$settings")

        val detail = alert.get("/settings/revisions/1")
        assertEquals(200, detail.status, detail.text)
        val monitors = nodes(detail.json().path("data").path("monitors"))
        assertEquals(listOf("alpha", "beta"), monitors.map { it.path("name").asString() })
        assertEquals(listOf("MONITOR_ALPHA_URL", "MONITOR_BETA_URL"), monitors.map { it.path("address_variable").asString() })
        assertEquals(listOf("/health", "/health"), monitors.map { it.path("path").asString() })
        assertEquals(listOf("status", "components"), monitors.map { it.path("expect").asString() })

        alert.runRounds(2)
        assertEquals(emptyList<Any>(), alert.incidentsOf("settings_change"), "씨앗을 알렸다")
        assertEquals(emptyList<String>(), lab.discordTexts(), "씨앗을 알렸다(모두 정상인데 무언가 나갔다)")
        assertEquals(listOf(1), ids(lab.db().revisions()), "바퀴가 판을 더 만들었다")
    }

    @Test
    fun `두 자리가 함께 떠도 씨앗은 하나다`() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            val ready = CountDownLatch(1)
            val starts = (1..2).map { executor.submit(Callable { ready.await(); lab.start() }) }
            ready.countDown()
            val instances = starts.map { it.get(120, TimeUnit.SECONDS) }
            for (instance in instances) {                                   // 진 자리도 비상(store_unavailable)으로 뜨지 않고 1번 판으로 돈다
                val settings = instance.settings()
                assertEquals(1, settings.path("revision").asInt(), "$settings")
                assertFalse(settings.path("emergency").asBoolean(true), "$settings")
            }
        } finally { executor.shutdownNow() }
        lab.start()                                                   // 셋째 자리(재시작)도 더하지 않는다
        val rows = lab.db().revisions()
        assertEquals(listOf(1), ids(rows), "씨앗이 둘 이상 들어갔다: $rows")
        assertEquals("seed", rows.single()["created_by"])
    }

    @Test
    fun `씨앗으로 옮길 수 없는 줄이 하나라도 있으면 판을 넣지 않고 파일로 돌며 seed_unconvertible 을 밝힌다`() {
        val oddLines = listOf(
            "{ name: odd, url: \"http://${RevisionMarkers.UNUSED_HOST}:47700/health\" }",          // 주소를 직접 적은 줄
            "{ name: odd, url: \"\${MONITOR_ALPHA_URL}/health?x=1\" }",                              // 질의
            "{ name: odd, url: \"\${MONITOR_ALPHA_URL}/a/../b\" }",                                   // ..
            "{ name: odd, url: \"\${MONITOR_ALPHA_URL}/x\${MONITOR_BETA_URL}\" }",                    // 경로 안의 ${…} 는 글자일 뿐 — 치환해 옮기지 않는다
        )
        for ((index, odd) in oddLines.withIndex()) {
            val dataPath = directory.resolve("unconvertible-$index.db")
            val alert = lab.start(RevisionLab.yaml("{ name: alpha, url: \"\${MONITOR_ALPHA_URL}/health\" }", odd), dataPath = dataPath)
            assertEquals(0, lab.db(dataPath).revisionCount(), "$odd 를 씨앗으로 옮겼다")
            val reply = alert.get("/settings")
            assertEquals(200, reply.status, reply.text)
            val settings = reply.json().path("data")
            assertTrue(settings.path("emergency").asBoolean(false), "$odd: $settings")
            assertEquals("seed_unconvertible", settings.path("emergency_reason").asString(), "$odd: $settings")
            assertTrue(settings.path("revision").isNull, "$odd: 파일로 도는데 판 번호가 있다 $settings")
            assertTrue(settings.path("latest_revision").isNull, "$odd: $settings")
            assertEquals(listOf("alpha", "odd"), nodes(settings.path("monitors")).map { it.path("name").asString() }, "$odd: 파일의 목록으로 돌지 않는다")
            assertEquals(emptyList<String>(), SettingsMarkers.leaks(reply.text, lab.forbidden()), reply.text)
            alert.close()
        }
    }

    // ---------------------------------------------------------------- 번호

    @Test
    fun `새 판은 base 더하기 1 번이고 이미 있는 번호면 409 stale_revision 과 latest_revision 을 답한다`() {
        val alert = lab.start()
        assertEquals(2, revisionOf(alert.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL")))))
        val stale = alert.postRevision(1, listOf(monitor("alpha"), monitor("delta", "MONITOR_DELTA_URL")))
        assertEquals(409, stale.status, stale.text)
        assertEquals("stale_revision", stale.json().path("error").path("code").asString(), stale.text)
        assertEquals(2, stale.json().path("error").path("latest_revision").asInt(), stale.text)
        assertEquals(3, revisionOf(alert.postRevision(2, listOf(monitor("alpha"), monitor("delta", "MONITOR_DELTA_URL")))))
        assertEquals(listOf(1, 2, 3), ids(lab.db().revisions()))
    }

    @Test
    fun `base 가 저장된 최신 판보다 크거나 음수면 번호를 건너뛰지 않고 거절한다`() {
        val alert = lab.start()
        val ahead = alert.postRevision(5, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL")))
        assertEquals(409, ahead.status, "번호는 1 부터 하나씩이다 — 6번을 만들면 안 된다: ${ahead.text}")
        assertEquals(1, ahead.json().path("error").path("latest_revision").asInt(), ahead.text)
        val negative = alert.postRevision(-1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL")))
        assertTrue(negative.status == 409 || negative.status == 422, "음수 base 를 받았다: ${negative.status} ${negative.text}")
        assertEquals(listOf(1), ids(lab.db().revisions()), "거절한 요청이 판을 남겼다")
    }

    @Test
    fun `두 자리가 같은 base 로 동시에 쓰면 하나만 201 이고 진 쪽은 409 와 latest_revision 을 받는다`() {
        val blue = lab.start()
        val green = lab.start()
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(5) { turn ->
                val base = blue.latest()
                val ready = CountDownLatch(1)
                val replies = listOf(blue to "race-blue-$turn", green to "race-green-$turn").map { (instance, name) ->
                    executor.submit(Callable { ready.await(); instance.postRevision(base, listOf(monitor("alpha"), monitor(name, "MONITOR_GAMMA_URL"))) })
                }
                ready.countDown()
                val results = replies.map { it.get(60, TimeUnit.SECONDS) }
                assertEquals(listOf(201, 409), results.map { it.status }.sorted(), "turn $turn: ${results.map { "${it.status} ${it.text}" }}")
                val winner = results.single { it.status == 201 }
                val loser = results.single { it.status == 409 }
                assertEquals(base + 1, winner.json().path("data").path("revision").asInt(), winner.text)
                assertEquals("stale_revision", loser.json().path("error").path("code").asString(), loser.text)
                assertEquals(base + 1, loser.json().path("error").path("latest_revision").asInt(), loser.text)
            }
        } finally { executor.shutdownNow() }
        assertEquals((1..6).toList(), ids(lab.db().revisions()), "번호가 1 부터 하나씩이 아니다")
    }

    // ---------------------------------------------------------------- 고쳐지지 않는다

    @Test
    fun `판은 고쳐지거나 지워지지 않고 적용 표식만 한 번 채워진다`() {
        val alert = lab.start()
        val db = lab.db()
        revisionOf(alert.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL")), "kim"))
        revisionOf(alert.postRevision(2, listOf(monitor("alpha"), monitor("delta", "MONITOR_DELTA_URL")), "lee"))
        fun content(rows: List<Map<String, Any?>>) = rows.map { listOf(it["id"], it["created_at"], it["created_by"], it["monitors"]) }
        val before = db.revisions()
        assertNull(db.appliedAt(2)); assertNull(db.appliedAt(3))

        alert.runRound()
        val applied = db.revisions()
        assertEquals(content(before), content(applied), "적용이 판의 내용을 고쳤다")
        assertNotNull(db.appliedAt(2), "건너뛴 판의 표식을 채우지 않았다")
        assertNotNull(db.appliedAt(3))
        assertEquals(before[0]["applied_at"], applied[0]["applied_at"], "씨앗의 표식을 다시 썼다")

        val restore = alert.post("/settings/revisions/1/restore", """{"requested_by":"park","base_revision":3}""")
        assertEquals(4, revisionOf(restore))
        alert.runRounds(2)
        val after = db.revisions()
        assertEquals(applied, after.take(3), "되돌리기 · 바퀴가 앞 판을 고쳤다(표식 포함)")
        assertEquals(listOf(1, 2, 3, 4), ids(after))
    }

    @Test
    fun `30일 지난 기록을 지울 때 판은 지우지 않는다`() {
        val alert = lab.start()
        revisionOf(alert.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL"))))
        lab.db().jdbc.update("UPDATE settings_revision SET created_at = '2000-01-01T00:00:00.000Z'")   // 준비: 아주 오래된 판처럼
        alert.context.getBean(xyz.junproject.alert.AlertSchedule::class.java).deleteOldIncidents()
        assertEquals(listOf(1, 2), ids(lab.db().revisions()), "보존 기한 삭제가 판을 지웠다")
    }

    @Test
    fun `판 표는 기존 저장소와 같은 연결을 함께 써도 바퀴 · 사건 접수 · 판 쓰기가 서로 깨뜨리지 않는다`() {
        val alert = lab.start()
        val failures = java.util.concurrent.CopyOnWriteArrayList<String>()
        val executor = Executors.newFixedThreadPool(4)
        try {
            val ready = CountDownLatch(1)
            val jobs = listOf(
                Callable {
                    ready.await()
                    repeat(15) { turn ->
                        val reply = alert.postRevision(alert.latest(), listOf(monitor("alpha"), monitor("same-line-$turn", "MONITOR_GAMMA_URL")))
                        if (reply.status != 201 && reply.status != 409) failures += "revision ${reply.status} ${reply.text}"
                    }
                },
                Callable {
                    ready.await()
                    repeat(30) { turn ->
                        val reply = alert.post("/events", """{"source":"ci-cd","kind":"load","key":"load-$turn-${System.nanoTime()}","title":"x"}""",
                            RevisionMarkers.ALERT_SECRET, "X-Alert-Secret")
                        if (reply.status != 202) failures += "event ${reply.status} ${reply.text}"
                    }
                },
                Callable { ready.await(); repeat(10) { alert.runRound() } },
                Callable {
                    ready.await()
                    repeat(30) {
                        val reply = alert.get("/settings/revisions")
                        if (reply.status != 200) failures += "list ${reply.status} ${reply.text}"
                    }
                },
            ).map { executor.submit(it) }
            ready.countDown()
            jobs.forEach { it.get(120, TimeUnit.SECONDS) }
        } finally { executor.shutdownNow() }
        assertEquals(emptyList<String>(), failures, "같은 파일을 함께 쓰는 동안 실패가 났다")
        assertEquals(30, alert.incidentsOf("event").size, "사건 기록을 잃었다")
        val revisionIds = ids(lab.db().revisions())
        assertEquals((1..revisionIds.size).toList(), revisionIds, "판 번호가 1 부터 하나씩이 아니다")
    }

    // ---------------------------------------------------------------- 새 표의 실패 · 잠금

    @Test
    fun `판 표를 만들지 못해도 판 기능만 꺼지고 사건 · 상태 · 시험 발송 간격 기록은 산다`() {
        RawDatabase(lab.dataPath).use { raw ->
            raw.jdbc.execute("CREATE TABLE blocker (x TEXT)")
            raw.jdbc.execute("CREATE INDEX settings_revision ON blocker(x)")   // 같은 이름의 색인 — CREATE TABLE IF NOT EXISTS 가 실패한다
        }
        val alert = lab.start()
        val settings = alert.settings()
        assertTrue(settings.path("emergency").asBoolean(false), "$settings")
        assertEquals("store_unavailable", settings.path("emergency_reason").asString(), "$settings")
        assertEquals(listOf("alpha", "beta"), nodes(settings.path("monitors")).map { it.path("name").asString() }, "파일의 목록으로 돌지 않는다")

        val write = alert.postRevision(0, listOf(monitor("alpha")))
        assertEquals(503, write.status, write.text)
        assertEquals("store_unavailable", write.json().path("error").path("code").asString(), write.text)
        assertEquals(503, alert.get("/settings/revisions").status)

        // 사건 기록
        val key = "revision-store-test:${System.nanoTime()}"
        val event = alert.post("/events", """{"source":"ci-cd","kind":"deploy_failed","key":"$key","title":"x"}""", RevisionMarkers.ALERT_SECRET, "X-Alert-Secret")
        assertEquals(202, event.status, event.text)
        assertTrue(alert.incidents().any { it.path("key").asString() == key }, "사건 기록이 꺼졌다")
        // 시험 발송의 간격(두 자리가 DB 로 함께 센다)
        val sent = alert.post("/settings/test-send", """{"requested_by":"jun"}""")
        assertEquals(200, sent.status, sent.text)
        assertEquals("all_slots", sent.json().path("data").path("rate_limit").path("scope").asString(), "간격 기록이 꺼졌다: ${sent.text}")
        // 감시 상태
        lab.set("alpha", "/health", FakeTargets.Behavior.DOWN)
        alert.runRounds(3)
        assertEquals("DOWN", lab.db().stateRows()["alpha"]?.get("status"), "감시 상태 기록이 꺼졌다")
        assertEquals(1, alert.incidentsOf("monitor_down").size)
    }

    @Test
    fun `쓰기 잠금을 기한 안에 얻지 못하면 503 store_unavailable 이고 아무것도 남기지 않는다`() {
        val alert = lab.start()
        val db = lab.db()
        val lock = db.holdWriteLock()
        val reply = try {
            alert.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL")))
        } finally {
            lock.createStatement().use { it.execute("ROLLBACK") }
        }
        assertEquals(503, reply.status, reply.text)
        assertEquals("store_unavailable", reply.json().path("error").path("code").asString(), reply.text)
        assertEquals(listOf(1), ids(db.revisions()))
        assertEquals(2, revisionOf(alert.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL")))), "잠금이 풀린 뒤에도 쓰지 못한다")
    }

    @Test
    fun `저장소를 열 수 없으면 판 경로는 503 이고 파일로 돈다`() {
        val notADirectory = Files.createFile(directory.resolve("not-a-directory"))
        val alert = lab.start(dataPath = notADirectory.resolve("alert.db"))
        for (reply in listOf(
            alert.get("/settings/revisions"),
            alert.get("/settings/revisions/1"),
            alert.postRevision(0, listOf(monitor("alpha"))),
            alert.post("/settings/revisions/1/restore", """{"requested_by":"jun","base_revision":0}"""),
        )) {
            assertEquals(503, reply.status, reply.text)
            assertEquals("store_unavailable", reply.json().path("error").path("code").asString(), reply.text)
        }
        val settings = alert.settings()
        assertTrue(settings.path("emergency").asBoolean(false), "$settings")
        assertEquals("store_unavailable", settings.path("emergency_reason").asString(), "$settings")
        assertTrue(settings.path("revision").isNull && settings.path("latest_revision").isNull, "$settings")
    }
}
