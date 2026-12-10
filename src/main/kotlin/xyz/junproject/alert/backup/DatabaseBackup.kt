package xyz.junproject.alert.backup

import org.slf4j.LoggerFactory
import org.sqlite.SQLiteConfig
import xyz.junproject.alert.incident.Incident
import xyz.junproject.alert.incident.IncidentStore
import xyz.junproject.alert.notify.FallbackNotifier
import xyz.junproject.alert.notify.Notification
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.name

/**
 * `alert.db` 의 하루 백업 — [folder](데이터 폴더의 `backup/`)에 그날의 사본 `alert-YYYYMMDD.db` 를 만들고 가장 새 것 [KEEP] 개만 남긴다.
 *
 * 차례: 임시 이름에 일관된 사본을 쓴다([writeCopy] — `VACUUM INTO`) → 사본을 따로 열어 적용된 판이 한 줄 이상 읽히는지 본다
 * → 그날의 이름으로 바꾼다(같은 날이면 갈아 쓴다) → 옛 사본을 정리한다([deleteOld]). 반쯤 쓴 파일은 그날의 이름을 얻지 못하고, 임시 파일은 실패해도 치운다.
 *
 * 정리: 그날의 사본은 지우지 않는다. 오늘보다 앞날인 이름(날짜로 읽히지 않는 것 포함)은 세지도 지우지도 않고 warn 한 줄로 드러낸다.
 * 지우려던 파일이 이미 없으면(다른 자리가 먼저 지움) 성공이다. `backup/` 이 심볼릭 링크면 사본만 만들고 정리하지 않는다(warn).
 *
 * 실패는 예외로 밖에 던지지 않는다 — error 한 줄(실패마다)과 알림 한 건(날짜마다 한 번 — [zone] 의 날짜)으로 드러내고 감시 · 기록은 그대로 둔다.
 * 로그 · 알림 · 사건에는 갈래 낱말과 `backup/` 아래의 이름만 싣는다 — 예외의 문구와 이름에는 절대 경로가 들 수 있다.
 */
class DatabaseBackup(
    private val store: IncidentStore?,
    private val folder: Path,
    private val zone: ZoneId,
    private val notifier: FallbackNotifier,
    private val writeCopy: (store: IncidentStore, target: Path) -> Unit = { store, target -> store.copyInto(target) },
    private val deleteOld: (old: Path) -> Unit = { old -> Files.delete(old) },
) {
    private val log = LoggerFactory.getLogger("alert")
    // 단순화: 하루 한 번의 알림을 이 자리의 메모리로 센다 — 같은 날 다시 뜬 자리 · 겹친 두 자리는 한 번 더 알릴 수 있다. 예약이 하루 한 번이라 겹칠 일이 드물다 — 잦아지면 사건 표에서 그날의 열쇠를 본다.
    private val alertedDay = AtomicReference<LocalDate?>(null)

    /** [now] 를 "지금"으로 보고 한 번 백업한다 — 저장소가 없는 자리는 warn 한 줄로 건너뛴다 */
    fun run(now: Instant) {
        val store = store ?: return log.warn("alert:alert:backup skipped — no store on this slot (running without history)")
        val day = LocalDate.ofInstant(now, zone)
        val name = fileName(day)
        var stage = "folder_unwritable"
        var temporary: Path? = null
        try {
            Files.createDirectories(folder)
            stage = "copy_failed"
            temporary = folder.resolve(".$name.${UUID.randomUUID()}.tmp")   // 이름 꼴(FILE_NAME)에 들지 않는다 — 정리의 대상이 아니다
            writeCopy(store, temporary)
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }   // 이름을 바꾸기 전에 디스크까지
            stage = "copy_unreadable"
            checkReadable(temporary)
            stage = "rename_failed"
            Files.move(temporary, folder.resolve(name), StandardCopyOption.ATOMIC_MOVE)   // 같은 날의 파일은 갈아 쓴다
            temporary = null
            stage = CLEANUP_FAILED
            if (Files.isSymbolicLink(folder)) {
                log.warn("alert:alert:backup written: {}/{} — {} is a symbolic link, old copies not removed", FOLDER, name, FOLDER)
                return
            }
            val removed = removeOld(day)
            log.info("alert:alert:backup written: {}/{} (kept {} · removed {})", FOLDER, name, KEEP, removed)
        } catch (error: Exception) {
            fail(stage, day, now)
        } finally {
            temporary?.let(::removeTemporary)
        }
    }

    /** 백업 예약의 꼴이 틀려 예약하지 않았다 — error 한 줄(뜰 때 · 자리마다). 알림은 [notifyScheduleInvalid] 가 따로 낸다. */
    fun scheduleInvalid() = logFailure(SCHEDULE_INVALID)

    /** 틀린 예약의 알림 한 건 — 이 자리가 감시를 맡은 것으로 판정된 때 부른다 */
    fun notifyScheduleInvalid(now: Instant) = notifyFailure(SCHEDULE_INVALID, LocalDate.ofInstant(now, zone), now)

    /** 사본을 읽기 전용으로 열어 적용된 판이 한 줄 이상인지 본다. 사본은 되돌림 일지 꼴이라 읽기만으로는 옆에 파일이 생기지 않는다. */
    private fun checkReadable(copy: Path) {
        SQLiteConfig().apply { setReadOnly(true) }.createConnection("jdbc:sqlite:$copy").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM settings_revision WHERE applied_at IS NOT NULL").use { rows ->
                    check(rows.next() && rows.getInt(1) >= 1) { "no applied revision" }
                }
            }
        }
    }

    /**
     * 백업 폴더 바로 안의 `alert-YYYYMMDD.db` 꼴 평범한 파일(링크 · 폴더 제외) 가운데 [today] 보다 앞의 날짜만 세어,
     * 그날의 사본과 함께 [KEEP] 개가 되도록 오래된 것을 지운다. 앞날 이름(날짜로 읽히지 않는 것 포함)은 남기고 warn 한 줄.
     */
    private fun removeOld(today: LocalDate): Int {
        val candidates = Files.list(folder).use { entries ->
            entries.filter { FILE_NAME.matches(it.name) && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.toList()
        }
        val past = mutableListOf<Pair<LocalDate, Path>>()
        val ahead = mutableListOf<String>()
        for (path in candidates) {
            val date = runCatching { LocalDate.parse(path.name.substring(6, 14), DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull()
            when {
                date == today -> {}                                   // 방금 만든 그날의 사본 — 늘 남긴다
                date == null || date.isAfter(today) -> ahead += path.name
                else -> past += date to path
            }
        }
        if (ahead.isNotEmpty()) {
            val shown = ahead.sorted().take(AHEAD_SHOWN).joinToString(", ") { "$FOLDER/$it" } + if (ahead.size > AHEAD_SHOWN) ", …" else ""
            log.warn("alert:alert:backup kept {} copies named after today ({}) — not counted or removed: {}", ahead.size, today, shown)
        }
        val old = past.sortedByDescending { it.first }.drop(KEEP - 1).map { it.second }
        var removed = 0
        for (path in old) {
            try {
                deleteOld(path)
                removed++
            } catch (_: NoSuchFileException) {
                // 다른 자리가 먼저 지웠다 — 바라던 결과다
            }
        }
        return removed
    }

    /** 이번에 만든 임시 파일과 SQLite 가 그 이름 옆에 둘 수 있는 것만 치운다 */
    private fun removeTemporary(temporary: Path) {
        for (suffix in listOf("", "-journal", "-wal", "-shm")) {
            val path = temporary.resolveSibling(temporary.name + suffix)
            runCatching { Files.deleteIfExists(path) }.onFailure { log.warn("alert:alert:backup temporary file not removed: {}/{}", FOLDER, path.name) }
        }
    }

    private fun fail(stage: String, day: LocalDate, now: Instant) {
        logFailure(stage)
        notifyFailure(stage, day, now)
    }

    private fun logFailure(stage: String) {
        if (stage == CLEANUP_FAILED) log.error("alert:alert:backup written but old copies not removed ({})", stage)
        else log.error("alert:alert:backup failed ({})", stage)
    }

    private fun notifyFailure(stage: String, day: LocalDate, now: Instant) {
        if (alertedDay.getAndSet(day) == day) return   // 그날은 이미 알렸다
        val (title, detail) = when (stage) {
            CLEANUP_FAILED -> "alert.db 백업 — 옛 사본 정리 실패" to
                "$day 의 사본은 만들었고 옛 사본을 지우지 못했다($stage). 데이터 폴더의 $FOLDER 폴더의 권한과 디스크를 확인한다."
            SCHEDULE_INVALID -> "alert.db 백업 예약 안 됨" to
                "ALERT_BACKUP_CRON 의 꼴이 틀려 백업이 예약되지 않았다($stage). 감시는 계속된다 — 여섯 칸(초 분 시 일 월 요일)으로 고쳐 다시 띄운다."
            else -> "alert.db 백업 실패" to
                "$day 의 백업을 만들지 못했다($stage). 감시와 기록은 계속된다 — 데이터 폴더의 $FOLDER 폴더와 디스크를 확인한다."
        }
        val id = runCatching { store?.record(Incident(now, KIND, day.toString(), title, detail, null)) }
            .onFailure { log.warn("alert:alert:backup failure not recorded") }.getOrNull()
        notifier.submit(Notification(title, detail, Notification.Severity.WARNING)) { channel ->
            if (id != null) runCatching { store?.markDelivered(id, channel) }
        }
    }

    companion object {
        const val FOLDER = "backup"
        const val KEEP = 7
        const val KIND = "backup_failed"
        private const val CLEANUP_FAILED = "cleanup_failed"
        private const val SCHEDULE_INVALID = "schedule_invalid"
        /** 앞날 이름의 warn 한 줄에 싣는 이름의 수 */
        private const val AHEAD_SHOWN = 5
        val FILE_NAME = Regex("^alert-\\d{8}\\.db$")
        fun fileName(day: LocalDate): String = "alert-" + day.format(DateTimeFormatter.BASIC_ISO_DATE) + ".db"
    }
}
