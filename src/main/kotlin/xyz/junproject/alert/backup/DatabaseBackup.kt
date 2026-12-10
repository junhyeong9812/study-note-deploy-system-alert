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
 * 차례: 임시 이름에 일관된 사본을 쓴다(`VACUUM INTO`) → 사본을 따로 열어 판의 표가 읽히는지 본다 → 그날의 이름으로 바꾼다(같은 날이면 갈아 쓴다)
 * → 이름 꼴이 맞는 평범한 파일만 골라 오래된 것을 지운다. 반쯤 쓴 파일은 그날의 이름을 얻지 못하고, 임시 파일은 실패해도 치운다.
 *
 * 실패는 예외로 밖에 던지지 않는다 — error 한 줄과(실패마다) 알림 한 건(날짜마다 한 번 — [zone] 의 날짜)으로 드러내고 감시 · 기록은 그대로 둔다.
 * 로그 · 알림에는 갈래 낱말과 데이터 폴더 안의 이름만 싣는다(예외의 문구에는 폴더 밖의 경로가 들 수 있다).
 */
class DatabaseBackup(
    private val store: IncidentStore?,
    private val folder: Path,
    private val zone: ZoneId,
    private val notifier: FallbackNotifier,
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
            temporary = folder.resolve(".$name.${UUID.randomUUID()}.tmp")   // 이름 꼴(FILE_NAME)에 들지 않는다 — 지우기의 대상이 아니다
            store.copyInto(temporary)
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }   // 이름을 바꾸기 전에 디스크까지
            stage = "copy_unreadable"
            checkReadable(temporary)
            stage = "rename_failed"
            Files.move(temporary, folder.resolve(name), StandardCopyOption.ATOMIC_MOVE)   // 같은 날의 파일은 갈아 쓴다
            temporary = null
            stage = "cleanup_failed"
            val removed = removeOld()
            log.info("alert:alert:backup written: {}/{} (kept {} · removed {})", FOLDER, name, KEEP, removed)
        } catch (error: Exception) {
            fail(store, stage, error, day, now)
        } finally {
            temporary?.let(::removeTemporary)
        }
    }

    /** 사본을 읽기 전용으로 열어 판의 표를 읽는다. 사본은 되돌림 일지 꼴이라 읽기만으로는 옆에 파일이 생기지 않는다. */
    private fun checkReadable(copy: Path) {
        SQLiteConfig().apply { setReadOnly(true) }.createConnection("jdbc:sqlite:$copy").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM settings_revision").use { rows -> check(rows.next()) { "no row" } }
            }
        }
    }

    /** 백업 폴더 바로 안의 `alert-YYYYMMDD.db` 꼴 평범한 파일(링크 · 폴더 제외) 가운데 이름의 날짜로 가장 새 [KEEP] 개 말고 지운다 */
    private fun removeOld(): Int {
        val realFolder = folder.toRealPath()
        val backups = Files.list(realFolder).use { entries ->
            entries.filter { FILE_NAME.matches(it.name) && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.toList()
        }.sortedByDescending { it.name }
        val old = backups.drop(KEEP)
        for (path in old) {
            check(path.toRealPath(LinkOption.NOFOLLOW_LINKS).parent == realFolder) { "outside backup folder" }
            Files.deleteIfExists(path)
        }
        return old.size
    }

    /** 이번에 만든 임시 파일과 SQLite 가 그 이름 옆에 둘 수 있는 것만 치운다 */
    private fun removeTemporary(temporary: Path) {
        for (suffix in listOf("", "-journal", "-wal", "-shm")) {
            val path = temporary.resolveSibling(temporary.name + suffix)
            runCatching { Files.deleteIfExists(path) }.onFailure { log.warn("alert:alert:backup temporary file not removed: {}", it.javaClass.simpleName) }
        }
    }

    private fun fail(store: IncidentStore, stage: String, error: Exception, day: LocalDate, now: Instant) {
        log.error("alert:alert:backup failed ({}): {}", stage, error.javaClass.simpleName)
        if (alertedDay.getAndSet(day) == day) return   // 그날은 이미 알렸다
        val title = "alert.db 백업 실패"
        val detail = "$day 의 백업을 만들지 못했다($stage). 감시와 기록은 계속된다 — 데이터 폴더의 $FOLDER 폴더와 디스크를 확인한다."
        val id = runCatching { store.record(Incident(now, KIND, day.toString(), title, detail, null)) }
            .onFailure { log.warn("alert:alert:backup failure not recorded: {}", it.javaClass.simpleName) }.getOrNull()
        notifier.submit(Notification(title, detail, Notification.Severity.WARNING)) { channel ->
            if (id != null) runCatching { store.markDelivered(id, channel) }
        }
    }

    companion object {
        const val FOLDER = "backup"
        const val KEEP = 7
        const val KIND = "backup_failed"
        val FILE_NAME = Regex("^alert-\\d{8}\\.db$")
        fun fileName(day: LocalDate): String = "alert-" + day.format(DateTimeFormatter.BASIC_ISO_DATE) + ".db"
    }
}
