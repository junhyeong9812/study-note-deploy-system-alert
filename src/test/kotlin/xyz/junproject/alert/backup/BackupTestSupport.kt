package xyz.junproject.alert.backup

import org.springframework.scheduling.config.CronTask
import org.springframework.scheduling.config.ScheduledTaskHolder
import xyz.junproject.alert.AlertSchedule
import xyz.junproject.alert.settings.AlertInstance
import xyz.junproject.alert.settings.RawDatabase
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/*
 * A4(`alert.db` 의 하루 백업) 테스트의 받침 — 구현을 보지 않고 명세의 「A4 의 계약」에서 쓴다.
 * A1 의 받침(진짜 앱 · 진짜 SQLite 파일 · 가짜 디스코드 · 가짜 자리 확인)을 그대로 쓰고, 구현이 새로 만들 이름은 [BackupContract] 한 곳에 모은다.
 */

/** 구현이 맞춰야 할 새 이름 — 여기에만 있다 */
object BackupContract {
    /**
     * `AlertSchedule` 의 공개 메서드 이름. 둘이다:
     *  - `backupDatabase()` — 인자 없음 · `@Scheduled` 입구(예약은 이것을 부른다).
     *  - `backupDatabase(now: Instant)` — 그 시각을 "지금"으로 보고 한 번 백업한다(파일 이름의 날짜 · 실패 알림의 하루 한 번을 이 시각으로 센다).
     * 아직 없으므로 리플렉션으로 부른다 — 지금 컴파일되고, 구현이 없으면 "구현 없음"으로 실패한다.
     */
    const val METHOD = "backupDatabase"
    /** 예약을 정하는 설정(환경 변수 이름 그대로) — 빈 값이면 끔 */
    const val CRON_VARIABLE = "ALERT_BACKUP_CRON"
    /** 기본 예약 — 04:10 */
    const val DEFAULT_CRON = "0 10 4 * * *"
    /** 데이터 폴더 안의 백업 폴더 이름 */
    const val FOLDER = "backup"
    /** 날짜를 세는 시간대 — 하루 요약과 같은 것 */
    val ZONE: ZoneId = ZoneId.of(AlertSchedule.SUMMARY_ZONE)
    /** 지우는 대상의 꼴 */
    val FILE_NAME = Regex("^alert-[0-9]{8}\\.db$")

    fun fileName(date: LocalDate): String = "alert-" + date.format(DateTimeFormatter.BASIC_ISO_DATE) + ".db"
    fun fileNameAt(instant: Instant): String = fileName(LocalDate.ofInstant(instant, ZONE))

    /** 그 시각으로 한 번 백업한다 — 구현의 예외는 그대로 던진다 */
    fun backup(instance: AlertInstance, now: Instant) = invoke(instance, arrayOf(Instant::class.java), arrayOf(now))

    /** 예약 입구(인자 없음)를 부른다 */
    fun backupScheduled(instance: AlertInstance) = invoke(instance, emptyArray(), emptyArray())

    private fun invoke(instance: AlertInstance, types: Array<Class<*>>, arguments: Array<Any?>) {
        val schedule = instance.context.getBean(AlertSchedule::class.java)
        val method = try {
            schedule.javaClass.getMethod(METHOD, *types)
        } catch (_: NoSuchMethodException) {
            throw AssertionError("구현 없음: AlertSchedule.$METHOD(${types.joinToString { it.simpleName }})")
        }
        try {
            method.invoke(schedule, *arguments)
        } catch (error: InvocationTargetException) {
            throw error.cause ?: error
        }
    }

    /** 앱에 등록된 cron 예약의 식들(@Scheduled · SchedulingConfigurer 모두 — 스프링의 ScheduledTaskHolder 로 본다) */
    fun cronExpressions(instance: AlertInstance): List<String> =
        instance.context.getBeansOfType(ScheduledTaskHolder::class.java).values
            .flatMap { it.scheduledTasks }.mapNotNull { (it.task as? CronTask)?.expression }
}

/** 데이터 폴더 하나의 백업 모습 */
class BackupFolder(val dataDirectory: Path) {
    val folder: Path = dataDirectory.resolve(BackupContract.FOLDER)

    /** `backup/` 안의 모든 이름(파일 · 폴더) — 없으면 빈 집합 */
    fun entries(): Set<String> = if (Files.isDirectory(folder)) folder.listDirectoryEntries().map { it.name }.toSet() else emptySet()

    /** `backup/` 안의 `alert-YYYYMMDD.db` 꼴 파일 이름 */
    fun backups(): Set<String> =
        if (Files.isDirectory(folder)) folder.listDirectoryEntries().filter { it.isRegularFile() && BackupContract.FILE_NAME.matches(it.name) }.map { it.name }.toSet()
        else emptySet()

    /** 데이터 폴더 바로 아래의 이름 */
    fun dataEntries(): Set<String> = dataDirectory.listDirectoryEntries().map { it.name }.toSet()

    /**
     * 사본 [name] 을 **다른 폴더로 복사해** 연다 — 여는 것이 `backup/` 에 `-wal` · `-shm` 을 남겨 폴더의 모습을 바꾸지 않게.
     */
    fun openCopy(name: String, inspectRoot: Path): RawDatabase {
        val target = Files.createTempDirectory(inspectRoot, "inspect").resolve(name)
        Files.copy(folder.resolve(name), target)
        return RawDatabase(target)
    }
}

/** 판 · 사건 · 상태 · 상태 변화의 줄(견주기 좋게 평범한 Map 으로) */
fun recordsOf(database: RawDatabase): Map<String, List<Map<String, Any?>>> = mapOf(
    "settings_revision" to database.jdbc.queryForList("SELECT * FROM settings_revision ORDER BY id"),
    "incident" to database.jdbc.queryForList("SELECT * FROM incident ORDER BY id"),
    "monitor_state" to database.jdbc.queryForList("SELECT * FROM monitor_state ORDER BY name"),
    "monitor_change" to database.jdbc.queryForList("SELECT * FROM monitor_change ORDER BY id"),
).mapValues { (_, rows) -> rows.map { LinkedHashMap(it) } }

fun integrityOf(database: RawDatabase): String = database.jdbc.queryForObject("PRAGMA integrity_check", String::class.java)!!

/** 백업을 말하는 낱말 */
val backupWord = Regex("(?i)backup|백업")

/** 로그 글에서 [level] 수준이고 백업을 말하는 줄들(스프링 부트의 콘솔 꼴: `… ERROR 123 --- [alert] …`) */
fun backupLogLines(text: String, level: String): List<String> =
    text.lines().filter { it.contains(" $level ") && backupWord.containsMatchIn(it) }

/** 글 안의 절대 경로처럼 보이는 것들(`backup/alert-….db` 같은 상대 이름은 앞 글자가 붙어 있어 걸리지 않는다) */
private val absolutePath = Regex("(?<![A-Za-z0-9._\\-])/[A-Za-z0-9._\\-/]+")

fun absolutePathsIn(text: String): List<String> = absolutePath.findAll(text).map { it.value }.toList()

/** 백업 실패의 사건 종류 */
const val BACKUP_FAILED = "backup_failed"

/** 앱 안의 백업 실패 사건(최근 것부터) */
fun backupFailures(instance: AlertInstance) = instance.incidentsOf(BACKUP_FAILED)

/** 사건 하나의 제목 + 본문 */
fun textOf(incident: tools.jackson.databind.JsonNode): String = incident.path("title").asString() + "\n" + incident.path("detail").asString()

/** 사본에서 적용된 판의 수 */
fun appliedRevisionsOf(database: RawDatabase): Int =
    database.jdbc.queryForObject("SELECT COUNT(*) FROM settings_revision WHERE applied_at IS NOT NULL", Int::class.java)!!
