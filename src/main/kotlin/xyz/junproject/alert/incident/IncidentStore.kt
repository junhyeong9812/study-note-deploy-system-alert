package xyz.junproject.alert.incident

import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.alert.monitor.MonitorState
import xyz.junproject.alert.monitor.MonitorStatus
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** 알린 일(또는 알리려던 일) 한 건 */
data class Incident(
    val at: Instant,
    val kind: String,          // monitor_down · monitor_up · monitor_still_down · event · summary · settings_change · backup_failed
    val key: String,           // 대상 이름 또는 이벤트 key
    val title: String,
    val detail: String,
    val deliveredBy: String?,  // 나간 채널, 못 나갔으면 null
    val suppressed: Boolean = false,
    val severity: String = "WARNING",   // INFO · WARNING · CRITICAL — 못 보낸 알림을 되살릴 때 원래대로 보낸다
)

/** 대상 하나의 상태 변화 — 알림을 묶어 보냈더라도 대상마다 한 줄씩 남긴다(하루 요약의 대상별 횟수·시간에 쓴다). */
data class MonitorChange(
    val at: Instant,
    val monitor: String,
    val status: MonitorStatus,   // DOWN 이 됐다 / UP 으로 돌아왔다
    val downSeconds: Long?,      // UP 일 때: 끊겨 있던 시간
)

/** 감시 대상의 판 한 줄(`monitors` 는 목록 전체의 JSON 글) */
data class RevisionRow(val id: Int, val createdAt: String, val createdBy: String, val monitors: String, val appliedAt: String?)

/** 적용으로 닫힌 장애 — 판에서 빠질 때 DOWN 이던 대상 */
data class ClosedDown(val name: String, val downSince: Instant?)

/** 판을 적용한 트랜잭션이 본 것: 앞서 적용된 판 · 이번에 표식을 채운 판들(번호 오름차순 — 마지막이 적용한 판) · 닫힌 장애 */
data class AppliedRevision(val previous: RevisionRow?, val newlyApplied: List<RevisionRow>, val closed: List<ClosedDown>)

/**
 * 기록 — 파일 DB(SQLite). 감시와 발송은 이 기록이 실패해도 계속돼야 하므로 호출하는 쪽이 예외를 삼킨다.
 * 연결 하나를 여러 스레드(감시 바퀴·발송·HTTP 요청)가 함께 쓰므로 모든 접근을 한 번에 하나씩으로 묶는다 —
 * 한 스레드가 읽는 도중에 다른 스레드가 같은 연결로 쓰면 SQLite 가 쓰기를 거절한다(실측: SQLITE_BUSY_SNAPSHOT).
 * 배포 중에는 두 자리(두 프로세스)가 같은 파일을 연다 — 잠긴 동안은 [BUSY_TIMEOUT_MS] 까지 기다린다.
 */
class IncidentStore(private val jdbc: JdbcTemplate) {
    init {
        jdbc.execute("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS")
        // WAL: 쓰는 쪽이 읽는 쪽을 막지 않고 커밋이 짧다 — 두 자리가 겹치는 동안의 잠금 실패를 줄인다
        switchToWal()
        jdbc.execute("PRAGMA synchronous = NORMAL")
        jdbc.execute(
            """CREATE TABLE IF NOT EXISTS incident (
                 id INTEGER PRIMARY KEY AUTOINCREMENT, at TEXT NOT NULL, kind TEXT NOT NULL, key TEXT NOT NULL,
                 title TEXT NOT NULL, detail TEXT NOT NULL, delivered_by TEXT, suppressed INTEGER NOT NULL DEFAULT 0,
                 severity TEXT NOT NULL DEFAULT 'WARNING')"""
        )
        jdbc.execute("CREATE INDEX IF NOT EXISTS incident_at ON incident(at)")
        jdbc.execute(
            """CREATE TABLE IF NOT EXISTS monitor_state (
                 name TEXT PRIMARY KEY, status TEXT NOT NULL, consecutive_failures INTEGER NOT NULL,
                 down_since TEXT, last_alert_at TEXT, last_reason TEXT NOT NULL, updated_at TEXT NOT NULL)"""
        )
        jdbc.execute(
            """CREATE TABLE IF NOT EXISTS monitor_change (
                 id INTEGER PRIMARY KEY AUTOINCREMENT, at TEXT NOT NULL, monitor TEXT NOT NULL, status TEXT NOT NULL,
                 down_seconds INTEGER)"""
        )
        jdbc.execute("CREATE INDEX IF NOT EXISTS monitor_change_at ON monitor_change(at)")
        // 시험 발송의 마지막 시각 한 줄 — 두 자리가 함께 보고 간격을 센다(사건 기록과 섞지 않는다)
        jdbc.execute("CREATE TABLE IF NOT EXISTS test_send (id INTEGER PRIMARY KEY CHECK (id = 1), last_sent_at TEXT NOT NULL)")
    }

    /**
     * 감시 대상의 판 — 번호는 1 부터 하나씩, 판은 고치거나 지우지 않는다(적용 표식 `applied_at` 을 한 번 채우는 것만).
     * 이 표를 만들지 못해도 위의 기록은 그대로 산다 — 판 기능만 꺼진다([revisionsReady]).
     */
    val revisionsReady: Boolean = runCatching {
        jdbc.execute(
            """CREATE TABLE IF NOT EXISTS settings_revision (
                 id INTEGER PRIMARY KEY, created_at TEXT NOT NULL, created_by TEXT NOT NULL, monitors TEXT NOT NULL, applied_at TEXT)"""
        )
    }.onFailure { LoggerFactory.getLogger("alert").error("alert:alert:revision table unavailable — monitors run from the file: {}", it.message) }
        .isSuccess

    /**
     * WAL 로 바꾼다. 아직 WAL 이 아닌 파일에서 다른 연결(배포로 함께 뜬 다른 자리)이 잠금을 쥐고 있으면 이 문장은
     * 잠금 기한(`busy_timeout`)을 기다리지 않고 곧바로 SQLITE_BUSY 로 끝난다 — 그대로 두면 저장소 전체가 꺼진 채 뜬다.
     * 같은 기한([BUSY_TIMEOUT_MS]) 안에서 다시 시도하고, 기한을 넘기거나 다른 오류면 그대로 던진다.
     * 이미 WAL 인 파일(운영에서 한 번이라도 뜬 뒤)에서는 바꿀 것이 없어 잠금을 잡지 않는다.
     */
    private fun switchToWal() {
        val deadline = System.nanoTime() + BUSY_TIMEOUT_MS * 1_000_000L
        while (true) {
            try {
                jdbc.execute("PRAGMA journal_mode = WAL")
                return
            } catch (error: DataAccessException) {
                val busy = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<SQLException>().any { it.errorCode == SQLITE_BUSY }
                if (!busy || System.nanoTime() >= deadline) throw error
                Thread.sleep(WAL_RETRY_PAUSE_MS)
            }
        }
    }

    /** 기록하고 그 행의 id 를 돌려준다(발송이 끝난 뒤 [markDelivered]로 채널을 적는다). */
    @Synchronized
    fun record(incident: Incident): Long {
        jdbc.update(
            "INSERT INTO incident (at, kind, key, title, detail, delivered_by, suppressed, severity) VALUES (?,?,?,?,?,?,?,?)",
            stamp(incident.at), incident.kind, incident.key, incident.title, incident.detail.take(4000),
            incident.deliveredBy, if (incident.suppressed) 1 else 0, incident.severity,
        )
        return jdbc.queryForObject("SELECT last_insert_rowid()", Long::class.java)!!
    }

    @Synchronized
    fun markDelivered(id: Long, channel: String) {
        jdbc.update("UPDATE incident SET delivered_by = ? WHERE id = ?", channel, id)
    }

    private fun incidentOf(row: java.sql.ResultSet) = Incident(
        Instant.parse(row.getString("at")), row.getString("kind"), row.getString("key"), row.getString("title"),
        row.getString("detail"), row.getString("delivered_by"), row.getInt("suppressed") == 1, row.getString("severity"),
    )

    @Synchronized
    fun recent(limit: Int): List<Incident> = jdbc.query(
        "SELECT at, kind, key, title, detail, delivered_by, suppressed, severity FROM incident ORDER BY id DESC LIMIT ?",
        { row, _ -> incidentOf(row) }, limit,
    )

    @Synchronized
    fun since(from: Instant): List<Incident> = jdbc.query(
        "SELECT at, kind, key, title, detail, delivered_by, suppressed, severity FROM incident WHERE at >= ? ORDER BY id",
        { row, _ -> incidentOf(row) }, stamp(from),
    )

    /** 아직 어느 채널로도 나가지 못한 알림(요약 제외) — 오래된 것부터, 최근 [limit]건까지. */
    @Synchronized
    fun undeliveredSince(from: Instant, limit: Int): List<Pair<Long, Incident>> = jdbc.query(
        """SELECT id, at, kind, key, title, detail, delivered_by, suppressed, severity FROM incident
           WHERE at >= ? AND delivered_by IS NULL AND suppressed = 0 AND kind <> 'summary' ORDER BY id DESC LIMIT ?""",
        { row, _ -> row.getLong("id") to incidentOf(row) }, stamp(from), limit,
    ).reversed()

    /** 같은 key 의 사건을 [from] 뒤에 발송한 적이 있는가 — 자리가 바뀌어도 반복 억제가 이어지게 기록에서 본다. */
    @Synchronized
    fun eventSentSince(key: String, from: Instant): Boolean = jdbc.queryForObject(
        "SELECT COUNT(*) FROM incident WHERE kind = 'event' AND key = ? AND suppressed = 0 AND at >= ?",
        Int::class.java, key, stamp(from),
    )!! > 0

    @Synchronized
    fun recordChange(change: MonitorChange) {
        jdbc.update(
            "INSERT INTO monitor_change (at, monitor, status, down_seconds) VALUES (?,?,?,?)",
            stamp(change.at), change.monitor, change.status.name, change.downSeconds,
        )
    }

    @Synchronized
    fun changesSince(from: Instant): List<MonitorChange> = jdbc.query(
        "SELECT at, monitor, status, down_seconds FROM monitor_change WHERE at >= ? ORDER BY id",
        { row, _ ->
            MonitorChange(Instant.parse(row.getString("at")), row.getString("monitor"), MonitorStatus.valueOf(row.getString("status")),
                row.getLong("down_seconds").takeUnless { row.wasNull() })
        }, stamp(from),
    )

    @Synchronized
    fun saveState(name: String, state: MonitorState, now: Instant) {
        jdbc.update(
            """INSERT INTO monitor_state (name, status, consecutive_failures, down_since, last_alert_at, last_reason, updated_at)
               VALUES (?,?,?,?,?,?,?)
               ON CONFLICT(name) DO UPDATE SET status=excluded.status, consecutive_failures=excluded.consecutive_failures,
                 down_since=excluded.down_since, last_alert_at=excluded.last_alert_at, last_reason=excluded.last_reason,
                 updated_at=excluded.updated_at""",
            name, state.status.name, state.consecutiveFailures, state.downSince?.toString(), state.lastAlertAt?.toString(),
            state.lastReason, stamp(now),
        )
    }

    /** 재시작·자리 교대 때 이어 받을 상태 — DOWN 이던 대상만 의미가 있다(나머지는 모름에서 다시 시작) */
    @Synchronized
    fun loadDownStates(): Map<String, MonitorState> = jdbc.query(
        "SELECT name, consecutive_failures, down_since, last_alert_at, last_reason FROM monitor_state WHERE status = 'DOWN'",
    ) { row, _ ->
        row.getString("name") to MonitorState(
            MonitorStatus.DOWN, row.getInt("consecutive_failures"),
            row.getString("down_since")?.let(Instant::parse), row.getString("last_alert_at")?.let(Instant::parse),
            row.getString("last_reason"),
        )
    }.toMap()

    /**
     * 시험 발송의 간격 자리를 차지한다 — 마지막 시험 발송이 [interval] 이상 지났거나 [now] + [interval] 보다 더 미래면
     * (시계가 크게 뒤로 감 — 낡은 값. 같으면 아직 간격 안) [now] 로 적고 null, 아니면 적지 않고 마지막 시각을 돌려준다. 판정과 기록을 한 문장으로 해 두 자리(두 프로세스)가 동시에 와도 하나만 차지한다.
     */
    @Synchronized
    fun claimTestSend(now: Instant, interval: Duration): Instant? {
        val claimed = jdbc.update(
            """INSERT INTO test_send (id, last_sent_at) VALUES (1, ?)
               ON CONFLICT(id) DO UPDATE SET last_sent_at = excluded.last_sent_at WHERE test_send.last_sent_at <= ? OR test_send.last_sent_at > ?""",
            stamp(now), stamp(now.minus(interval)), stamp(now.plus(interval)),   // TestSend.withinInterval 과 같은 판정
        )
        if (claimed > 0) return null
        return Instant.parse(jdbc.queryForObject("SELECT last_sent_at FROM test_send WHERE id = 1", String::class.java)!!)
    }

    /** 저장된 최신 판의 번호 — 없으면 0 */
    @Synchronized
    fun latestRevisionId(): Int = revisions { jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM settings_revision", Int::class.java)!! }

    @Synchronized
    fun revisionRow(id: Int): RevisionRow? = revisions {
        jdbc.query("$REVISION_COLUMNS WHERE id = ?", { row, _ -> revisionOf(row) }, id).firstOrNull()
    }

    /** 최근 판(번호 내림차순) [limit] 개 */
    @Synchronized
    fun recentRevisions(limit: Int): List<RevisionRow> = revisions {
        jdbc.query("$REVISION_COLUMNS ORDER BY id DESC LIMIT ?", { row, _ -> revisionOf(row) }, limit)
    }

    /** 적용 표식이 있는 판(번호 내림차순) — 뜰 때 도는 판을 고른다 */
    @Synchronized
    fun appliedRevisions(): List<RevisionRow> = revisions {
        jdbc.query("$REVISION_COLUMNS WHERE applied_at IS NOT NULL ORDER BY id DESC", { row, _ -> revisionOf(row) })
    }

    /**
     * 새 판을 `[base] + 1` 번으로 한 문장에 넣는다 — 그때 저장된 최신 판이 [base] 일 때만. 넣었으면 그 번호, 아니면(다른 쪽이 먼저 썼다) null.
     * 쓰기 잠금을 [BUSY_TIMEOUT_MS] 안에 얻지 못하면 예외.
     */
    @Synchronized
    fun insertRevision(base: Int, createdAt: Instant, createdBy: String, monitors: String): Int? = revisions {
        // 최신 번호를 보는 조건이 들어 있어 같은 번호가 이미 있으면 기본 키 충돌 대신 0행이다(쓰기 잠금 안이라 사이에 끼어들 쓰기도 없다)
        val inserted = immediate {
            jdbc.update(
                """INSERT INTO settings_revision (id, created_at, created_by, monitors)
                   SELECT ?, ?, ?, ? WHERE (SELECT COALESCE(MAX(id), 0) FROM settings_revision) = ?""",
                base + 1, stamp(createdAt), createdBy, monitors, base,
            )
        }
        if (inserted > 0) base + 1 else null
    }

    /** 판이 하나도 없을 때만 1번 판을 적용된 채로 넣는다(두 자리가 함께 떠도 하나만). 넣었으면 true. */
    @Synchronized
    fun insertSeed(createdAt: Instant, monitors: String): Boolean = revisions {
        immediate {
            jdbc.update(
                "INSERT OR IGNORE INTO settings_revision (id, created_at, created_by, monitors, applied_at) VALUES (1, ?, 'seed', ?, ?)",
                stamp(createdAt), monitors, stamp(createdAt),
            ) > 0
        }
    }

    /**
     * 판 [target] 을 적용한다 — 한 트랜잭션: ① [target] 까지의 빈 적용 표식을 채우고 ② 채운 줄이 있으면 [keep] 에 없는 이름의
     * `monitor_state` 줄을 지우고(그 가운데 DOWN 이던 것이 닫힌 장애) [compose] 가 만든 설정 변경 사건을 넣는다.
     * 사건의 id 를 돌려준다. 채운 줄이 없으면(다른 자리가 이미 적용) 아무것도 바꾸지 않고 null.
     */
    @Synchronized
    fun applyRevision(target: Int, keep: Collection<String>, now: Instant, compose: (AppliedRevision) -> Incident): Long? = revisions {
        immediate {
            val newlyApplied = jdbc.query("$REVISION_COLUMNS WHERE id <= ? AND applied_at IS NULL ORDER BY id", { row, _ -> revisionOf(row) }, target)
            if (newlyApplied.isEmpty()) return@immediate null
            val previous = jdbc.query("$REVISION_COLUMNS WHERE applied_at IS NOT NULL AND id < ? ORDER BY id DESC LIMIT 1",
                { row, _ -> revisionOf(row) }, target).firstOrNull()
            jdbc.update("UPDATE settings_revision SET applied_at = ? WHERE id <= ? AND applied_at IS NULL", stamp(now), target)
            val closed = jdbc.query(
                "SELECT name, down_since FROM monitor_state WHERE status = 'DOWN' AND name NOT IN (${keep.joinToString(",") { "?" }})",
                { row, _ -> ClosedDown(row.getString("name"), row.getString("down_since")?.let(Instant::parse)) }, *keep.toTypedArray(),
            )
            jdbc.update("DELETE FROM monitor_state WHERE name NOT IN (${keep.joinToString(",") { "?" }})", *keep.toTypedArray())
            val incident = compose(AppliedRevision(previous, newlyApplied, closed))
            jdbc.update(
                "INSERT INTO incident (at, kind, key, title, detail, delivered_by, suppressed, severity) VALUES (?,?,?,?,?,NULL,0,?)",
                stamp(incident.at), incident.kind, incident.key, incident.title, incident.detail.take(4000), incident.severity,
            )
            jdbc.queryForObject("SELECT last_insert_rowid()", Long::class.java)!!
        }
    }

    /** 도는 판에 없는 이름의 상태 줄을 한 문장으로 지운다 — 두 자리가 겹친 동안 옛 자리가 되살린 줄이 남지 않게. 지운 줄 수. */
    @Synchronized
    fun deleteStatesExcept(keep: Collection<String>): Int =
        jdbc.update("DELETE FROM monitor_state WHERE name NOT IN (${keep.joinToString(",") { "?" }})", *keep.toTypedArray())

    private fun <T> revisions(work: () -> T): T {
        check(revisionsReady) { "revision table unavailable" }
        return work()
    }

    /** 쓰기 잠금을 먼저 쥐고 시작하는 트랜잭션 — 읽은 뒤 쓰기로 올라가다 다른 연결의 커밋에 막히지 않게 */
    private fun <T> immediate(work: () -> T): T {
        jdbc.execute("BEGIN IMMEDIATE")
        try {
            val result = work()
            jdbc.execute("COMMIT")
            return result
        } catch (error: Throwable) {
            runCatching { jdbc.execute("ROLLBACK") }
            throw error
        }
    }

    private fun revisionOf(row: java.sql.ResultSet) = RevisionRow(
        row.getInt("id"), row.getString("created_at"), row.getString("created_by"), row.getString("monitors"), row.getString("applied_at"),
    )

    /**
     * 저장소 전체의 일관된 사본을 [target](아직 없는 파일)에 쓴다 — `VACUUM INTO` 는 읽기 트랜잭션 하나의 모습을 옮기므로
     * 도는 중에도 커밋된 것만 · 묶음째로 든다(파일을 그냥 복사하면 `-wal` 에 있는 커밋을 잃는다).
     * 단순화: 같은 연결을 쓰므로 사본을 쓰는 동안 이 자리의 다른 기록은 이 잠금에서 기한 없이 기다린다(다른 자리의 쓰기는 WAL 이라 막히지 않는다) —
     * 잰 값(12-10 · 개발 기기): 8MB 에 약 50ms · 80MB 에 약 0.2초 · 400MB 에 약 0.85초. 저장소가 GB 단위로 커져 기다림이 감시 바퀴(30초)에
     * 견줄 만해지면 백업을 따로 연 연결로 옮긴다.
     */
    @Synchronized
    fun copyInto(target: java.nio.file.Path) {
        jdbc.update("VACUUM INTO ?", target.toString())
    }

    /** 지운 행 수(알림 기록 + 상태 변화) */
    @Synchronized
    fun deleteOlderThan(cutoff: Instant): Int =
        jdbc.update("DELETE FROM incident WHERE at < ?", stamp(cutoff)) +
            jdbc.update("DELETE FROM monitor_change WHERE at < ?", stamp(cutoff))

    companion object {
        const val BUSY_TIMEOUT_MS = 5000
        private const val SQLITE_BUSY = 5
        private const val WAL_RETRY_PAUSE_MS = 50L
        private const val REVISION_COLUMNS = "SELECT id, created_at, created_by, monitors, applied_at FROM settings_revision"
        // 글자 순서가 시간 순서와 같도록 자릿수를 고정한다(Instant.toString 은 소수 자릿수가 달라진다)
        private val fixedWidth = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)
        fun stamp(instant: Instant): String = fixedWidth.format(instant)
    }
}
