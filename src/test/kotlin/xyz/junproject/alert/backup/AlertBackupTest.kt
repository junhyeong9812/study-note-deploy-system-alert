package xyz.junproject.alert.backup

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import xyz.junproject.alert.settings.AlertInstance
import xyz.junproject.alert.settings.AlertSetup
import xyz.junproject.alert.settings.FakeSlotProxy
import xyz.junproject.alert.settings.FakeTargets
import xyz.junproject.alert.settings.RevisionLab
import xyz.junproject.alert.settings.RevisionMarkers
import xyz.junproject.alert.settings.SettingsMarkers
import xyz.junproject.alert.settings.monitor
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A4 「`alert.db` 의 하루 백업」 — 명세의 「A4 의 계약」에서 쓴다(구현을 보지 않는다).
 * 진짜 앱을 진짜 SQLite 파일로 띄우고, 백업은 예약 작업의 메서드를 직접 부른다([BackupContract]).
 * 데이터 폴더 = `<임시>/data`(`alert.db` 가 있는 곳) · 사본을 열어 보는 곳 = `<임시>/inspect`(데이터 폴더 밖).
 */
@ExtendWith(OutputCaptureExtension::class)
class AlertBackupTest {
    @TempDir lateinit var directory: Path
    private lateinit var dataDirectory: Path
    private lateinit var inspectRoot: Path
    private lateinit var lab: RevisionLab
    private lateinit var folder: BackupFolder
    private val extraInstances = CopyOnWriteArrayList<AlertInstance>()

    /** 하루 요약의 시간대(KST)로 2026-12-10 12:00 — 자정에서 먼 때 */
    private val noon = Instant.parse("2026-12-10T03:00:00Z")

    @BeforeEach fun open() {
        dataDirectory = Files.createDirectories(directory.resolve("data"))
        inspectRoot = Files.createDirectories(directory.resolve("inspect"))
        lab = RevisionLab(dataDirectory)
        folder = BackupFolder(dataDirectory)
    }

    @AfterEach fun close() {
        extraInstances.forEach { runCatching { it.close() } }
        lab.close()
    }

    /** 설정 하나를 더 얹어 띄운다(예약 설정을 볼 때) */
    private fun startWith(extra: Map<String, String>): AlertInstance =
        AlertInstance.start(AlertSetup(lab.dataPath, RevisionLab.SEED_YAML, lab.variables, lab.receiver, extra = extra)).also { extraInstances += it }

    /** 판 둘 · 사건 · DOWN 상태 · 상태 변화가 있는 저장소를 만든다 */
    private fun fillRecords(alert: AlertInstance): String {
        assertEquals(201, alert.postRevision(1, listOf(monitor("alpha"), monitor("gamma", "MONITOR_GAMMA_URL"))).status, "준비: 새 판")
        lab.set("alpha", "/health", FakeTargets.Behavior.DOWN)
        alert.runRounds(3)                                                         // 적용(설정 변경 사건) + alpha DOWN
        val key = "backup-test:${System.nanoTime()}"
        assertEquals(202, alert.post("/events", """{"source":"ci-cd","kind":"deploy_failed","key":"$key","title":"x"}""",
            RevisionMarkers.ALERT_SECRET, "X-Alert-Secret").status, "준비: 사건")
        return key
    }

    private fun newOutput(output: CapturedOutput, from: Int) = output.toString().substring(from)

    // ---------------------------------------------------------------- 백업 한 번

    @Test
    fun `백업 한 번이면 데이터 폴더의 backup 에 그날의 alert-YYYYMMDD db 가 생기고 따로 열면 판 · 사건 · 상태의 줄이 원본과 같다`() {
        val alert = lab.start()
        fillRecords(alert)
        val original = lab.db()
        val before = recordsOf(original)
        assertTrue(before.getValue("settings_revision").size >= 2, "준비: 판이 없다 $before")
        assertTrue(before.getValue("incident").size >= 2, "준비: 사건이 없다")
        assertEquals("DOWN", before.getValue("monitor_state").single { it["name"] == "alpha" }["status"], "준비: DOWN 상태가 없다")
        assertTrue(before.getValue("monitor_change").isNotEmpty(), "준비: 상태 변화가 없다")
        // 앱이 연결을 쥐고 있어 커밋이 아직 -wal 에 있다 — 도는 중의 alert.db 를 그냥 복사하면 이 줄들을 잃는다
        val wal = dataDirectory.resolve("alert.db-wal")
        assertTrue(Files.exists(wal) && Files.size(wal) > 0, "준비: -wal 이 비어 있다(이 테스트가 그냥 복사를 가려내지 못한다)")

        BackupContract.backup(alert, noon)

        assertEquals(setOf("alert-20261210.db"), folder.backups(), "백업 폴더: ${folder.entries()}")
        folder.openCopy("alert-20261210.db", inspectRoot).use { copy ->
            assertEquals("ok", integrityOf(copy))
            val copied = recordsOf(copy)
            assertEquals(before.getValue("settings_revision"), copied.getValue("settings_revision"), "판")
            assertEquals(before.getValue("monitor_state"), copied.getValue("monitor_state"), "상태")
            assertEquals(before.getValue("monitor_change"), copied.getValue("monitor_change"), "상태 변화")
            // 백업 뒤에 사건이 더 붙을 수는 있다(계약이 막지 않는다) — 백업 앞의 사건은 그대로 다 있다
            assertEquals(before.getValue("incident"), copied.getValue("incident").take(before.getValue("incident").size), "사건")
        }
    }

    @Test
    fun `백업이 끝나면 임시 이름의 파일이 데이터 폴더와 백업 폴더에 남지 않는다`() {
        val alert = lab.start()
        fillRecords(alert)
        Files.writeString(dataDirectory.resolve("neighbor.txt"), "이웃")
        val dataBefore = folder.dataEntries()

        BackupContract.backup(alert, noon)

        assertEquals(setOf("alert-20261210.db"), folder.entries(), "백업 폴더에 사본 말고 다른 것이 있다")
        assertEquals(dataBefore + BackupContract.FOLDER, folder.dataEntries(), "데이터 폴더에 무엇이 남았다")
    }

    @Test
    fun `파일 이름의 날짜는 하루 요약의 시간대로 센다`() {
        val alert = lab.start()
        BackupContract.backup(alert, Instant.parse("2026-12-09T16:30:00Z"))   // KST 12-10 01:30 (UTC 로는 12-09)
        assertEquals(setOf("alert-20261210.db"), folder.backups(), "UTC 의 날짜로 셌다")
        BackupContract.backup(alert, Instant.parse("2026-12-10T14:59:59Z"))   // KST 12-10 23:59:59 — 같은 날
        assertEquals(setOf("alert-20261210.db"), folder.backups(), "같은 날인데 새 파일이 생겼다")
        BackupContract.backup(alert, Instant.parse("2026-12-10T15:00:00Z"))   // KST 12-11 00:00 — 다음 날
        assertEquals(setOf("alert-20261210.db", "alert-20261211.db"), folder.backups())
    }

    @Test
    fun `예약 입구로 불러도 오늘의 사본이 생긴다`() {
        val alert = lab.start()
        val today = BackupContract.fileName(LocalDate.now(BackupContract.ZONE))
        BackupContract.backupScheduled(alert)
        val after = BackupContract.fileName(LocalDate.now(BackupContract.ZONE))
        val made = folder.backups()
        assertEquals(1, made.size, "${folder.entries()}")
        assertTrue(made.single() in setOf(today, after), "오늘(${BackupContract.ZONE})의 이름이 아니다: $made")
        folder.openCopy(made.single(), inspectRoot).use { copy -> assertEquals(recordsOf(lab.db()).getValue("settings_revision"), recordsOf(copy).getValue("settings_revision")) }
    }

    @Test
    fun `다른 연결이 쓰는 중에 백업해도 사본이 열리고 반쯤 쓴 묶음이 없다`() {
        val alert = lab.start()
        fillRecords(alert)
        val writer = lab.db()
        val stop = AtomicBoolean(false)
        val committed = AtomicInteger(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            // 한 트랜잭션에 두 줄씩(같은 key) — 사본에 한 줄만 있으면 반쯤 쓴 상태를 옮긴 것이다
            val writing = executor.submit(Callable {
                var batch = 0
                while (!stop.get()) {
                    writer.jdbc.execute("BEGIN IMMEDIATE")
                    for (half in 1..2) writer.jdbc.update("INSERT INTO incident (at, kind, key, title, detail) VALUES (?,?,?,?,?)",
                        "2026-12-10T03:00:00.000Z", "event", "batch-$batch", "half-$half", "x".repeat(2000))
                    writer.jdbc.execute("COMMIT")
                    committed.incrementAndGet()
                    batch++
                }
            })
            val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            while (committed.get() < 20 && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(committed.get() >= 20, "준비: 쓰는 쪽이 돌지 않는다")

            BackupContract.backup(alert, noon)

            stop.set(true)
            writing.get(30, TimeUnit.SECONDS)
        } finally {
            stop.set(true)
            executor.shutdownNow()
        }
        assertEquals(setOf("alert-20261210.db"), folder.backups())
        folder.openCopy("alert-20261210.db", inspectRoot).use { copy ->
            assertEquals("ok", integrityOf(copy))
            val counts = copy.jdbc.queryForList("SELECT key, COUNT(*) AS n FROM incident WHERE key LIKE 'batch-%' GROUP BY key")
            assertTrue(counts.size >= 20, "준비 전에 커밋된 묶음이 사본에 없다: ${counts.size}")
            assertEquals(emptyList<Any>(), counts.filter { (it["n"] as Number).toInt() != 2 }, "반쯤 쓴 묶음이 사본에 있다")
            assertEquals(2, recordsOf(copy).getValue("settings_revision").size, "판이 읽히지 않는다")
        }
        assertEquals(setOf("alert-20261210.db"), folder.entries(), "임시 파일이 남았다")
    }

    @Test
    fun `다른 연결이 쓰기 트랜잭션을 쥐고 있어도 백업은 끝나고 커밋되지 않은 줄은 사본에 없다`() {
        val alert = lab.start()
        val committedKey = fillRecords(alert)
        val holder = lab.db()
        val lock = holder.holdWriteLock()
        val executor = Executors.newSingleThreadExecutor()
        try {
            lock.createStatement().use {
                it.execute("INSERT INTO incident (at, kind, key, title, detail) VALUES ('2026-12-10T03:00:00.000Z', 'event', 'uncommitted-row', 'x', 'x')")
            }
            executor.submit(Callable { BackupContract.backup(alert, noon) }).get(60, TimeUnit.SECONDS)
        } finally {
            runCatching { lock.createStatement().use { it.execute("ROLLBACK") } }
            executor.shutdownNow()
        }
        assertEquals(setOf("alert-20261210.db"), folder.backups(), "쓰기 잠금이 있는 동안 백업이 되지 않았다: ${folder.entries()}")
        folder.openCopy("alert-20261210.db", inspectRoot).use { copy ->
            val keys = copy.jdbc.queryForList("SELECT key FROM incident", String::class.java)
            assertTrue(committedKey in keys, "커밋된 사건이 사본에 없다")
            assertFalse("uncommitted-row" in keys, "커밋되지 않은 줄이 사본에 있다")
        }
    }

    // ---------------------------------------------------------------- 일곱 개 유지

    @Test
    fun `일곱 개까지는 지우지 않고 여덟 번째 날의 백업 뒤 가장 오래된 하나만 지워 일곱이 남는다`() {
        val alert = lab.start()
        val days = (1..8).map { Instant.parse("2026-12-0${it}T03:00:00Z") }
        days.take(7).forEach { BackupContract.backup(alert, it) }
        assertEquals((1..7).map { "alert-2026120$it.db" }.toSet(), folder.backups(), "일곱 개일 때 지웠다")
        BackupContract.backup(alert, days[7])
        assertEquals((2..8).map { "alert-2026120$it.db" }.toSet(), folder.backups(), "여덟 번째 날 뒤")
    }

    @Test
    fun `지우는 것은 backup 안의 alert-YYYYMMDD db 꼴 파일뿐이다 - 다른 파일 · 하위 폴더 · 폴더 밖은 그대로`() {
        val backupFolder = Files.createDirectories(folder.folder)
        val keep = linkedMapOf(
            backupFolder.resolve("notes.txt") to "메모",
            backupFolder.resolve("alert-20261201.db.bak") to "bak",
            backupFolder.resolve("alert-abc.db") to "abc",
            Files.createDirectories(backupFolder.resolve("old")).resolve("alert-20200101.db") to "하위 폴더의 옛 사본",
            dataDirectory.resolve("neighbor.txt") to "이웃",
            dataDirectory.resolve("alert-20200101.db") to "폴더 밖의 같은 꼴",
        )
        keep.forEach { (path, text) -> Files.writeString(path, text) }
        val alert = lab.start()
        fillRecords(alert)
        val revisionsBefore = recordsOf(lab.db()).getValue("settings_revision")

        (1..8).forEach { BackupContract.backup(alert, Instant.parse("2026-12-0${it}T03:00:00Z")) }

        assertEquals((2..8).map { "alert-2026120$it.db" }.toSet(), folder.backups())
        keep.forEach { (path, text) -> assertEquals(text, Files.readString(path), "지워지거나 바뀌었다: $path") }
        assertEquals((2..8).map { "alert-2026120$it.db" }.toSet() + setOf("notes.txt", "alert-20261201.db.bak", "alert-abc.db", "old"),
            folder.entries(), "백업 폴더의 모습(임시 파일 포함)")
        assertEquals(revisionsBefore, recordsOf(lab.db()).getValue("settings_revision"), "원본 alert.db 가 그대로가 아니다")
    }

    @Test
    fun `같은 날 다시 돌면 그날의 파일을 갈아 쓰고 수는 그대로다`() {
        val alert = lab.start()
        (4..9).forEach { BackupContract.backup(alert, Instant.parse("2026-12-0${it}T03:00:00Z")) }
        BackupContract.backup(alert, noon)
        val week = (4..9).map { "alert-2026120$it.db" }.toSet() + "alert-20261210.db"
        assertEquals(week, folder.backups(), "준비")
        val laterKey = "after-first-backup:${System.nanoTime()}"
        assertEquals(202, alert.post("/events", """{"source":"ci-cd","kind":"deploy_failed","key":"$laterKey","title":"x"}""",
            RevisionMarkers.ALERT_SECRET, "X-Alert-Secret").status)
        folder.openCopy("alert-20261210.db", inspectRoot).use { copy ->
            assertFalse(laterKey in copy.jdbc.queryForList("SELECT key FROM incident", String::class.java), "준비: 첫 사본에 이미 있다")
        }

        BackupContract.backup(alert, noon.plus(Duration.ofHours(2)))

        assertEquals(week, folder.backups(), "같은 날 다시 돌았는데 수 · 이름이 바뀌었다")
        assertEquals(week, folder.entries(), "임시 파일이 남았다")
        folder.openCopy("alert-20261210.db", inspectRoot).use { copy ->
            assertTrue(laterKey in copy.jdbc.queryForList("SELECT key FROM incident", String::class.java), "그날의 파일을 갈아 쓰지 않았다")
            assertEquals("ok", integrityOf(copy))
        }
    }

    // ---------------------------------------------------------------- 감시를 맡은 자리만

    @Test
    fun `대기 자리에서 부르면 파일이 생기지 않고 맡은 뒤에는 생긴다`() {
        FakeSlotProxy().use { proxy ->
            proxy.serving = "green"
            val blue = lab.start(slot = "blue", slotProbeUrl = proxy.url)
            blue.runRound()                                                         // 자리 확인 — 대기
            assertFalse(blue.get("/health", secret = null).json().path("active").asBoolean(true), "준비: 대기 자리가 아니다")
            val incidentsBefore = lab.db().jdbc.queryForObject("SELECT COUNT(*) FROM incident", Int::class.java)

            BackupContract.backup(blue, noon)

            assertEquals(emptySet<String>(), folder.entries(), "대기 자리가 백업했다")
            assertEquals(incidentsBefore, lab.db().jdbc.queryForObject("SELECT COUNT(*) FROM incident", Int::class.java), "대기 자리가 무엇을 기록했다")

            proxy.serving = "blue"
            blue.runRound()                                                         // 맡는다
            BackupContract.backup(blue, noon)
            assertEquals(setOf("alert-20261210.db"), folder.backups(), "맡은 자리가 백업하지 않았다(대조)")
        }
    }

    @Test
    fun `두 자리가 함께 맡았다고 보고 동시에 돌아도 사본이 열리고 임시 파일이 남지 않는다`() {
        val blue = lab.start()
        val green = lab.start()                                                     // 자리 이름 없음 — 둘 다 늘 맡는다
        fillRecords(blue)
        val before = recordsOf(lab.db())
        repeat(3) { turn ->
            val ready = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val runs = listOf(blue, green).map { instance -> executor.submit(Callable { ready.await(); BackupContract.backup(instance, noon) }) }
                ready.countDown()
                runs.forEach { it.get(60, TimeUnit.SECONDS) }                       // 어느 쪽도 예외를 던지지 않는다
            } finally {
                executor.shutdownNow()
            }
            assertEquals(setOf("alert-20261210.db"), folder.entries(), "${turn + 1}번째: 임시 파일이 남았거나 사본이 없다")
            folder.openCopy("alert-20261210.db", inspectRoot).use { copy ->
                assertEquals("ok", integrityOf(copy), "${turn + 1}번째")
                assertEquals(before.getValue("settings_revision"), recordsOf(copy).getValue("settings_revision"), "${turn + 1}번째: 판")
                assertEquals(before.getValue("monitor_state"), recordsOf(copy).getValue("monitor_state"), "${turn + 1}번째: 상태")
            }
        }
    }

    // ---------------------------------------------------------------- 실패

    @Test
    fun `백업 폴더를 쓸 수 없으면 error 로그 한 줄과 알림 한 건이고 감시 · 기록 · health 는 그대로다`(output: CapturedOutput) {
        Files.writeString(dataDirectory.resolve(BackupContract.FOLDER), "폴더가 아니라 파일")   // backup/ 을 만들 수 없다
        val alert = lab.start()
        val dataBefore = folder.dataEntries()
        val incidentsBefore = alert.incidents().size
        val sentBefore = lab.receiver.bodies.size
        val mark = output.toString().length

        BackupContract.backup(alert, noon)                                          // 예외 없이 끝난다

        val logged = newOutput(output, mark)
        assertEquals(1, backupLogLines(logged, "ERROR").size, "error 로그 줄:\n$logged")
        val incidents = alert.incidents()
        assertEquals(incidentsBefore + 1, incidents.size, "사건 표에 한 건이 아니다: $incidents")
        val failure = incidents.first()
        assertTrue(backupWord.containsMatchIn(failure.path("title").asString() + failure.path("detail").asString()), "백업 실패의 사건이 아니다: $failure")
        assertEquals("discord", failure.path("delivered_by").asString(), "발송 길로 나가지 않았다: $failure")
        assertEquals(sentBefore + 1, lab.receiver.bodies.size, "알림이 한 건이 아니다")
        assertTrue(backupWord.containsMatchIn(lab.discordTexts().last()), "나간 알림이 백업 실패가 아니다: ${lab.discordTexts().last()}")
        assertEquals("폴더가 아니라 파일", Files.readString(dataDirectory.resolve(BackupContract.FOLDER)), "막아 둔 파일을 건드렸다")
        assertEquals(dataBefore, folder.dataEntries(), "임시 파일이 남았다")

        // 감시 바퀴는 그대로 돈다
        lab.set("alpha", "/health", FakeTargets.Behavior.DOWN)
        alert.runRounds(3)
        assertEquals("DOWN", lab.db().stateRows()["alpha"]?.get("status"), "감시 상태가 갱신되지 않는다")
        assertEquals(listOf("alpha"), alert.incidentsOf("monitor_down").map { it.path("key").asString() }, "장애 알림이 나가지 않는다")
        // 사건 넣기
        val key = "after-backup-failure:${System.nanoTime()}"
        assertEquals(202, alert.post("/events", """{"source":"ci-cd","kind":"deploy_failed","key":"$key","title":"x"}""",
            RevisionMarkers.ALERT_SECRET, "X-Alert-Secret").status)
        assertTrue(alert.incidents().any { it.path("key").asString() == key }, "사건 기록이 꺼졌다")
        // 시험 발송의 간격(DB 로 센다)
        val sent = alert.post("/settings/test-send", """{"requested_by":"jun"}""")
        assertEquals(200, sent.status, sent.text)
        assertEquals("all_slots", sent.json().path("data").path("rate_limit").path("scope").asString(), "간격 기록이 꺼졌다: ${sent.text}")
        // /health
        val health = alert.get("/health", secret = null)
        assertEquals(200, health.status, health.text)
        assertEquals("ok", health.json().path("status").asString(), health.text)
    }

    @Test
    fun `같은 날 다시 실패해도 알림은 한 번이고 다음 날의 실패는 다시 알린다`(output: CapturedOutput) {
        Files.writeString(dataDirectory.resolve(BackupContract.FOLDER), "폴더가 아니라 파일")
        val alert = lab.start()
        val incidentsBefore = alert.incidents().size
        val sentBefore = lab.receiver.bodies.size
        val mark = output.toString().length

        BackupContract.backup(alert, noon)
        BackupContract.backup(alert, noon.plus(Duration.ofHours(3)))                 // 같은 날(KST 15:00)
        assertEquals(incidentsBefore + 1, alert.incidents().size, "같은 날의 두 번째 실패가 또 기록됐다")
        assertEquals(sentBefore + 1, lab.receiver.bodies.size, "같은 날의 두 번째 실패가 또 알렸다")
        assertEquals(2, backupLogLines(newOutput(output, mark), "ERROR").size, "실패마다 error 로그 한 줄이 아니다")

        BackupContract.backup(alert, noon.plus(Duration.ofDays(1)))                  // 다음 날
        assertEquals(incidentsBefore + 2, alert.incidents().size, "다음 날의 실패를 알리지 않았다")
        assertEquals(sentBefore + 2, lab.receiver.bodies.size)
    }

    @Test
    fun `사본의 이름 자리가 막혀 실패하면 error 와 알림이 있고 임시 파일이 남지 않으며 막은 것은 그대로다`(output: CapturedOutput) {
        // 오늘의 이름이 비어 있지 않은 폴더 — 다 쓴 임시 파일을 그 이름으로 바꿀 수 없다
        val blocker = Files.createDirectories(folder.folder.resolve("alert-20261210.db"))
        Files.writeString(blocker.resolve("inside.txt"), "안")
        val alert = lab.start()
        val incidentsBefore = alert.incidents().size
        val mark = output.toString().length

        BackupContract.backup(alert, noon)

        assertEquals(1, backupLogLines(newOutput(output, mark), "ERROR").size, "error 로그 줄")
        assertEquals(incidentsBefore + 1, alert.incidents().size, "알림 한 건이 아니다")
        assertEquals(setOf("alert-20261210.db"), folder.entries(), "임시 파일이 남았다")
        assertEquals("안", Files.readString(blocker.resolve("inside.txt")), "막아 둔 폴더를 건드렸다")
    }

    // ---------------------------------------------------------------- 저장소가 없는 자리

    @Test
    fun `저장소가 없는 자리는 건너뛰고 warn 한 줄이며 예외가 없다`(output: CapturedOutput) {
        val notADirectory = Files.writeString(dataDirectory.resolve("not-a-directory"), "파일")
        val alert = lab.start(RevisionLab.yaml("{ name: front, url: \"\${MONITOR_ALPHA_URL}/health\" }"), dataPath = notADirectory.resolve("alert.db"))
        assertEquals("store_unavailable", alert.settings().path("emergency_reason").asString(), "준비: 저장소가 있다")
        val sentBefore = lab.receiver.bodies.size
        val dataBefore = folder.dataEntries()
        val mark = output.toString().length

        BackupContract.backup(alert, noon)                                          // 예외 없이 끝난다

        val logged = newOutput(output, mark)
        assertEquals(1, backupLogLines(logged, "WARN").size, "warn 로그 줄:\n$logged")
        assertEquals(0, backupLogLines(logged, "ERROR").size, "error 로 적었다:\n$logged")
        assertEquals(sentBefore, lab.receiver.bodies.size, "알림을 보냈다")
        assertEquals(dataBefore, folder.dataEntries(), "무엇을 만들었다")
        assertEquals("파일", Files.readString(notADirectory))
    }

    // ---------------------------------------------------------------- 예약 · 끔

    @Test
    fun `ALERT_BACKUP_CRON 이 없으면 기본 04시 10분으로 예약된다`() {
        val alert = lab.start()
        assertTrue(BackupContract.DEFAULT_CRON in BackupContract.cronExpressions(alert), "예약: ${BackupContract.cronExpressions(alert)}")
    }

    @Test
    fun `ALERT_BACKUP_CRON 이 빈 값이면 예약되지 않고 앱은 뜬다`() {
        val alert = startWith(mapOf(BackupContract.CRON_VARIABLE to ""))
        assertEquals(200, alert.get("/health", secret = null).status)
        val expressions = BackupContract.cronExpressions(alert)
        assertFalse(BackupContract.DEFAULT_CRON in expressions, "끔인데 기본으로 예약됐다: $expressions")
        assertEquals(2, expressions.size, "하루 요약 · 기록 삭제 말고 다른 cron 예약이 있다: $expressions")
        Thread.sleep(1500)
        assertEquals(emptySet<String>(), folder.entries(), "끔인데 백업 파일이 생겼다")
    }

    @Test
    fun `ALERT_BACKUP_CRON 의 값대로 예약이 돌아 사본이 생긴다`() {
        val alert = startWith(mapOf(BackupContract.CRON_VARIABLE to "* * * * * *"))   // 매초
        assertTrue("* * * * * *" in BackupContract.cronExpressions(alert), "예약: ${BackupContract.cronExpressions(alert)}")
        val names = setOf(BackupContract.fileName(LocalDate.now(BackupContract.ZONE)), BackupContract.fileName(LocalDate.now(BackupContract.ZONE).plusDays(1)))
        val deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos()
        while (folder.backups().isEmpty() && System.nanoTime() < deadline) Thread.sleep(100)
        val made = folder.backups()
        assertTrue(made.isNotEmpty() && made.all { it in names }, "예약이 돌아 오늘의 사본을 만들지 않았다: ${folder.entries()}")
    }

    // ---------------------------------------------------------------- 더한 계약: 앞날 이름 · 지우기 경합 · 사본의 확인 · 심볼릭 링크 · 틀린 cron

    @Test
    fun `앞날 이름의 사본이 일곱 있어도 오늘의 사본은 남아 열리고 앞날 것은 그대로이며 warn 한 줄이다`(output: CapturedOutput) {
        val backupFolder = Files.createDirectories(folder.folder)
        val future = (1..7).map { "alert-2099010$it.db" }
        future.forEach { Files.writeString(backupFolder.resolve(it), "앞날 $it") }
        val alert = lab.start()
        val mark = output.toString().length

        BackupContract.backup(alert, noon)

        assertEquals(future.toSet() + "alert-20261210.db", folder.backups(), "오늘의 사본이 지워졌거나 앞날 것이 지워졌다")
        future.forEach { assertEquals("앞날 $it", Files.readString(backupFolder.resolve(it)), "앞날 사본이 바뀌었다: $it") }
        folder.openCopy("alert-20261210.db", inspectRoot).use { copy ->
            assertEquals("ok", integrityOf(copy))
            assertTrue(appliedRevisionsOf(copy) >= 1, "오늘의 사본에 적용된 판이 없다")
        }
        val logged = newOutput(output, mark)
        assertEquals(1, backupLogLines(logged, "WARN").size, "앞날 이름의 warn 줄:\n$logged")
        assertEquals(0, backupLogLines(logged, "ERROR").size, "error 로 적었다:\n$logged")
        assertEquals(emptyList<Any>(), backupFailures(alert), "실패 사건이 있다")
    }

    @Test
    fun `앞날 이름 하나는 일곱에 세지 않아 여덟 날을 돌리면 진짜 사본 일곱이 남는다`() {
        Files.writeString(Files.createDirectories(folder.folder).resolve("alert-99999999.db"), "앞날")
        val alert = lab.start()
        (1..8).forEach { BackupContract.backup(alert, Instant.parse("2026-12-0${it}T03:00:00Z")) }
        assertEquals((2..8).map { "alert-2026120$it.db" }.toSet() + "alert-99999999.db", folder.backups(), "앞날 것을 셌거나 지웠다")
        assertEquals("앞날", Files.readString(folder.folder.resolve("alert-99999999.db")))
        assertEquals(emptyList<Any>(), backupFailures(alert), "실패 사건이 있다")
    }

    @Test
    fun `일곱이 찬 폴더에서 두 자리가 함께 정리해도 실패 알림 · error 가 없고 남은 사본이 모두 열린다`(output: CapturedOutput) {
        val blue = lab.start()
        val green = lab.start()                                                     // 자리 이름 없음 — 둘 다 늘 맡는다
        (1..7).forEach { BackupContract.backup(blue, Instant.parse("2026-12-0${it}T03:00:00Z")) }
        assertEquals(7, folder.backups().size, "준비")
        val mark = output.toString().length
        // 바퀴마다 새 날 — 두 자리가 같은 가장 오래된 사본을 함께 지우려 한다(경합은 시점에 달려 있어 바퀴를 넉넉히 돈다)
        for (day in 8..27) {
            val now = LocalDate.of(2026, 12, day).atTime(12, 0).atZone(BackupContract.ZONE).toInstant()
            val ready = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val runs = listOf(blue, green).map { instance -> executor.submit(Callable { ready.await(); BackupContract.backup(instance, now) }) }
                ready.countDown()
                runs.forEach { it.get(60, TimeUnit.SECONDS) }
            } finally {
                executor.shutdownNow()
            }
            val expected = (day - 6..day).map { BackupContract.fileName(LocalDate.of(2026, 12, it)) }.toSet()
            assertEquals(expected, folder.entries(), "12-$day: 남은 사본(임시 파일 포함)")
            assertEquals(emptyList<Any>(), backupFailures(blue), "12-$day: 지우기 경합이 실패 알림이 됐다")
        }
        assertEquals(emptyList<String>(), backupLogLines(newOutput(output, mark), "ERROR"), "error 로그가 있다")
        for (name in folder.backups()) folder.openCopy(name, inspectRoot).use { copy ->
            assertEquals("ok", integrityOf(copy), name)
            assertTrue(appliedRevisionsOf(copy) >= 1, "$name 에 적용된 판이 없다")
        }
    }

    @Test
    fun `사본에 적용된 판이 없으면 copy_unreadable 로 실패하고 같은 날의 앞 사본은 그대로 남는다`(output: CapturedOutput) {
        val alert = lab.start()
        fillRecords(alert)
        BackupContract.backup(alert, noon)                                          // 같은 날의 좋은 사본
        val earlier = Files.readAllBytes(folder.folder.resolve("alert-20261210.db"))
        lab.db().jdbc.update("UPDATE settings_revision SET applied_at = NULL")      // 원본에 적용된 판이 0줄 — 그 사본은 확인에서 떨어져야 한다
        val failuresBefore = backupFailures(alert).size
        val sentBefore = lab.receiver.bodies.size
        val mark = output.toString().length

        BackupContract.backup(alert, noon.plus(Duration.ofHours(2)))

        val errors = backupLogLines(newOutput(output, mark), "ERROR")
        assertEquals(1, errors.size, "error 로그 줄: $errors")
        assertTrue(errors.single().contains("copy_unreadable"), "갈래가 copy_unreadable 이 아니다: ${errors.single()}")
        val failures = backupFailures(alert)
        assertEquals(failuresBefore + 1, failures.size, "실패 사건 한 건이 아니다")
        assertTrue(textOf(failures.first()).contains("copy_unreadable"), "사건의 갈래: ${textOf(failures.first())}")
        assertEquals(sentBefore + 1, lab.receiver.bodies.size, "알림 한 건이 아니다")
        assertArrayEquals(earlier, Files.readAllBytes(folder.folder.resolve("alert-20261210.db")), "같은 날의 앞 사본이 바뀌었다")
        assertEquals(setOf("alert-20261210.db"), folder.entries(), "임시 파일이 남았다")
    }

    @Test
    fun `사본에 적용된 판이 없으면 그날의 이름이 생기지 않는다`() {
        val alert = lab.start()
        lab.db().jdbc.update("UPDATE settings_revision SET applied_at = NULL")
        BackupContract.backup(alert, noon)
        assertEquals(emptySet<String>(), folder.entries(), "확인에서 떨어진 사본이나 임시 파일이 남았다")
        assertTrue(textOf(backupFailures(alert).single()).contains("copy_unreadable"), "갈래: ${backupFailures(alert)}")
    }

    @Test
    fun `backup 이 심볼릭 링크면 사본은 링크 너머에 만들되 정리하지 않고 warn 한 줄이다`(output: CapturedOutput) {
        val other = Files.createDirectories(dataDirectory.resolve("other"))
        val old = (1..8).map { "alert-2020010$it.db" }
        old.forEach { Files.writeString(other.resolve(it), "옛 $it") }
        Files.createSymbolicLink(folder.folder, other)
        val alert = lab.start()
        val mark = output.toString().length

        BackupContract.backup(alert, noon)

        old.forEach { assertEquals("옛 $it", Files.readString(other.resolve(it)), "링크 너머의 파일을 지우거나 바꿨다: $it") }
        assertTrue(Files.isRegularFile(other.resolve("alert-20261210.db")), "오늘의 사본이 링크 너머에 없다: ${other.toFile().list()?.toList()}")
        assertEquals(old.toSet() + "alert-20261210.db", other.toFile().list()!!.toSet(), "링크 너머의 모습(임시 파일 포함)")
        assertTrue(Files.isSymbolicLink(folder.folder), "링크를 바꿨다")
        val logged = newOutput(output, mark)
        assertEquals(1, backupLogLines(logged, "WARN").size, "심볼릭 링크의 warn 줄:\n$logged")
        assertEquals(emptyList<Any>(), backupFailures(alert), "실패 사건이 있다")
    }

    @Test
    fun `ALERT_BACKUP_CRON 이 - 이면 빈 값처럼 예약되지 않고 앱은 뜬다`() {
        val alert = startWith(mapOf(BackupContract.CRON_VARIABLE to "-"))
        assertEquals(200, alert.get("/health", secret = null).status)
        val expressions = BackupContract.cronExpressions(alert)
        assertEquals(listOf("0 0 9 * * *", "0 30 3 * * *"), expressions.sorted(), "백업 예약이 있다: $expressions")
        assertEquals(emptyList<Any>(), backupFailures(alert), "끔을 실패로 알렸다")
    }

    @Test
    fun `ALERT_BACKUP_CRON 의 꼴이 틀리면 앱은 뜨고 백업만 예약되지 않으며 error 한 줄과 schedule_invalid 알림 한 건이다`(output: CapturedOutput) {
        val mark = output.toString().length
        val alert = startWith(mapOf(BackupContract.CRON_VARIABLE to "0 10 4 * *"))   // 다섯 칸 — 스프링의 cron 은 여섯 칸
        val expressions = BackupContract.cronExpressions(alert)
        assertEquals(listOf("0 0 9 * * *", "0 30 3 * * *"), expressions.sorted(), "하루 요약 · 기록 삭제만 예약돼야 한다: $expressions")
        val errors = backupLogLines(newOutput(output, mark), "ERROR")
        assertEquals(1, errors.size, "error 로그 줄: $errors")
        val failures = backupFailures(alert)
        assertEquals(1, failures.size, "실패 사건: $failures")
        assertTrue(textOf(failures.single()).contains("schedule_invalid"), "갈래: ${textOf(failures.single())}")
        assertEquals(1, lab.discordTexts().count { it.contains("schedule_invalid") }, "알림 한 건이 아니다: ${lab.discordTexts()}")
        // 감시는 그대로 돈다
        lab.set("alpha", "/health", FakeTargets.Behavior.DOWN)
        alert.runRounds(3)
        assertEquals(listOf("alpha"), alert.incidentsOf("monitor_down").map { it.path("key").asString() }, "감시 바퀴가 돌지 않는다")
        val health = alert.get("/health", secret = null)
        assertEquals(200, health.status, health.text)
        assertEquals("ok", health.json().path("status").asString(), health.text)
    }

    /** 자리 이름과 자리 확인 주소를 주고 설정 하나를 더 얹어 띄운다 */
    private fun startSlot(slot: String, proxy: FakeSlotProxy, extra: Map<String, String>): AlertInstance =
        AlertInstance.start(AlertSetup(lab.dataPath, RevisionLab.SEED_YAML, lab.variables, lab.receiver, slot, proxy.url, extra)).also { extraInstances += it }

    private fun scheduleInvalidAlerts(alert: AlertInstance) = backupFailures(alert).filter { textOf(it).contains("schedule_invalid") }
    private fun scheduleInvalidSent() = lab.discordTexts().count { it.contains("schedule_invalid") }

    @Test
    fun `자리 이름이 있으면 틀린 cron 의 알림은 그 자리가 처음 감시를 맡은 때 한 번이고 대기 자리는 내지 않는다`(output: CapturedOutput) {
        FakeSlotProxy().use { proxy ->
            proxy.serving = "blue"
            val bad = mapOf(BackupContract.CRON_VARIABLE to "0 10 4 * *")
            val mark = output.toString().length
            val blue = startSlot("blue", proxy, bad)
            val green = startSlot("green", proxy, bad)
            assertEquals(2, backupLogLines(newOutput(output, mark), "ERROR").size, "error 로그는 뜰 때 자리마다 한 줄")
            assertEquals(0, scheduleInvalidAlerts(blue).size, "맡았는지 모르는 때(첫 바퀴 전)에 알렸다")

            green.runRound()                                                        // 대기
            assertEquals(0, scheduleInvalidAlerts(blue).size, "대기 자리가 알렸다")
            assertEquals(0, scheduleInvalidSent())
            blue.runRound()                                                         // 처음 맡는다
            assertEquals(1, scheduleInvalidAlerts(blue).size, "맡은 자리가 알리지 않았다")
            assertEquals(1, scheduleInvalidSent(), "알림이 한 건이 아니다")
            repeat(3) { green.runRound(); blue.runRound() }
            assertEquals(1, scheduleInvalidAlerts(blue).size, "바퀴를 더 돌렸더니 늘었다")
            assertEquals(1, scheduleInvalidSent())

            proxy.serving = "green"
            blue.runRound()                                                         // 대기로 내려간다
            assertEquals(1, scheduleInvalidAlerts(blue).size, "내려가는 자리가 알렸다")
            green.runRound()                                                        // green 이 처음 맡는다
            assertEquals(2, scheduleInvalidAlerts(blue).size, "뒤에 맡은 자리가 그때 한 번 알리지 않았다")
            assertEquals(2, scheduleInvalidSent())
            repeat(3) { blue.runRound(); green.runRound() }
            proxy.serving = "blue"
            repeat(2) { green.runRound(); blue.runRound() }                         // blue 가 다시 맡아도 처음이 아니다
            assertEquals(2, scheduleInvalidAlerts(blue).size, "자리마다 처음 맡을 때 한 번이 아니다")
            assertEquals(2, scheduleInvalidSent())
            // 백업 예약은 어느 자리에도 없고 감시는 돈다
            for (instance in listOf(blue, green)) assertEquals(listOf("0 0 9 * * *", "0 30 3 * * *"), BackupContract.cronExpressions(instance).sorted())
            assertEquals("ok", blue.get("/health", secret = null).json().path("status").asString())
        }
    }

    @Test
    fun `자리 이름이 있는 한 자리만 떠도 틀린 cron 의 알림은 첫 바퀴에 한 건이다`() {
        FakeSlotProxy().use { proxy ->
            proxy.serving = "blue"
            val blue = startSlot("blue", proxy, mapOf(BackupContract.CRON_VARIABLE to "0 10 4 * *"))
            blue.runRound()
            assertEquals(1, scheduleInvalidAlerts(blue).size)
            assertEquals(1, scheduleInvalidSent())
            blue.runRounds(3)
            assertEquals(1, scheduleInvalidAlerts(blue).size, "바퀴마다 알렸다")
            assertEquals(1, scheduleInvalidSent())
        }
    }

    /** 스프링 부트 콘솔 줄의 메시지 부분(`… logger : 메시지`) */
    private fun messageOf(line: String) = line.substringAfter(" : ", line)
    private val backupName = Regex("alert-[0-9]{8}\\.db")

    @Test
    fun `앞날 이름이 서른이면 warn 한 줄에 수와 앞의 다섯까지만 싣는다`(output: CapturedOutput) {
        val backupFolder = Files.createDirectories(folder.folder)
        val future = (1..30).map { "alert-209901%02d.db".format(it) }
        future.forEach { Files.writeString(backupFolder.resolve(it), "앞날") }
        val alert = lab.start()
        val mark = output.toString().length

        BackupContract.backup(alert, noon)

        val warns = backupLogLines(newOutput(output, mark), "WARN")
        assertEquals(1, warns.size, "warn 줄: $warns")
        val message = messageOf(warns.single())
        val named = backupName.findAll(message).map { it.value }.toList()
        assertTrue(named.size in 1..5, "실린 이름이 다섯을 넘거나 없다(${named.size}): $message")
        assertTrue(named.all { it in future }, "앞날 이름이 아닌 것이 실렸다: $named")
        assertTrue(Regex("(?<![0-9])30(?![0-9])").containsMatchIn(message), "수(30)가 없다: $message")
        assertTrue(warns.single().length <= 400, "줄이 길다(${warns.single().length}자)")
        assertEquals(future.toSet() + "alert-20261210.db", folder.backups(), "앞날 것이나 오늘의 사본이 지워졌다")
    }

    @Test
    fun `앞날 이름이 둘이면 warn 한 줄에 둘 다 싣는다`(output: CapturedOutput) {
        val backupFolder = Files.createDirectories(folder.folder)
        val future = listOf("alert-20990101.db", "alert-20990102.db")
        future.forEach { Files.writeString(backupFolder.resolve(it), "앞날") }
        val alert = lab.start()
        val mark = output.toString().length

        BackupContract.backup(alert, noon)

        val warns = backupLogLines(newOutput(output, mark), "WARN")
        assertEquals(1, warns.size, "warn 줄: $warns")
        val message = messageOf(warns.single())
        for (name in future) assertTrue(message.contains(name), "$name 이 실리지 않았다: $message")
    }

    // ---------------------------------------------------------------- 새지 않음

    @Test
    fun `백업의 로그 · 알림 · 사건에 주소 · 비밀값 · 절대 경로 · 예외의 문구가 없고 backup 아래의 이름만 싣는다`(output: CapturedOutput) {
        val alert = lab.start()
        fillRecords(alert)
        val mark = output.toString().length
        BackupContract.backup(alert, noon)                                          // 성공
        Files.move(folder.folder, dataDirectory.resolve("moved-away"))
        Files.writeString(dataDirectory.resolve(BackupContract.FOLDER), "막음")       // backup 자리를 파일로 막는다 — 예외 문구에는 이 절대 경로가 든다
        BackupContract.backup(alert, noon.plus(Duration.ofDays(1)))                  // 실패 — error 로그 · 알림
        val logged = newOutput(output, mark)
        assertTrue(backupLogLines(logged, "ERROR").isNotEmpty(), "준비: 실패가 로그에 없다")
        val failureTexts = lab.discordTexts().filter { backupWord.containsMatchIn(it) }
        assertTrue(failureTexts.isNotEmpty(), "준비: 실패 알림이 없다")
        val failureIncidents = backupFailures(alert)
        assertTrue(failureIncidents.isNotEmpty(), "준비: 실패 사건이 없다")
        val incidentTexts = failureIncidents.map { textOf(it) }

        val forbidden = lab.forbidden() + SettingsMarkers.secretValues + RevisionMarkers.SETTINGS_SECRET + RevisionMarkers.ALERT_SECRET
        assertEquals(emptyList<String>(), SettingsMarkers.leaks(logged, forbidden), "로그에 새었다")
        for (text in failureTexts + incidentTexts) assertEquals(emptyList<String>(), SettingsMarkers.leaks(text, forbidden), "알림 · 사건에 새었다: $text")

        // 데이터 폴더의 절대 경로 자체가 어디에도 없다(성공 · 실패 · 스택 포함 — 그 사이의 출력 전부)
        val dataPaths = listOf(dataDirectory.toString(), dataDirectory.toRealPath().toString(), directory.toString())
        for (path in dataPaths) {
            assertFalse(logged.contains(path), "로그에 절대 경로 $path:\n$logged")
            for (text in failureTexts + incidentTexts) assertFalse(text.contains(path), "알림 · 사건에 절대 경로 $path: $text")
        }
        // 백업을 말하는 줄과 알림에는 절대 경로처럼 보이는 것이 하나도 없고 예외의 문구도 없다
        val leveled = listOf("ERROR", "WARN", "INFO", "DEBUG").flatMap { backupLogLines(logged, it) }
        for (text in leveled + failureTexts + incidentTexts) {
            assertEquals(emptyList<String>(), absolutePathsIn(text), "절대 경로: $text")
            for (phrase in listOf("Exception", "Not a directory", "File exists", "막음")) assertFalse(text.contains(phrase), "예외의 문구 '$phrase': $text")
        }
    }
}
