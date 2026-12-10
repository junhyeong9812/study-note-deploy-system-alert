package xyz.junproject.alert.backup

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import xyz.junproject.alert.StoreHolder
import xyz.junproject.alert.incident.IncidentStore
import xyz.junproject.alert.notify.FallbackNotifier
import xyz.junproject.alert.settings.AlertInstance
import xyz.junproject.alert.settings.RevisionLab
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/*
 * A4 「리뷰 뒤에 더한 계약」 가운데 공개 표면으로는 일으킬 수 없는 실패 — `DatabaseBackup` 의 이음매(기본값이 있는 함수 인자)로 넣는다.
 * 지금은 이음매가 없어 컴파일되지 않는다 — 구현 워커가 이음매를 만든 뒤 이 파일의 이름에서 `.pending` 을 뗀다.
 *
 * 이음매의 꼴(구현이 그대로 만든다):
 *   class DatabaseBackup(
 *       store: IncidentStore?, folder: Path, zone: ZoneId, notifier: FallbackNotifier,
 *       writeCopy: (store: IncidentStore, target: Path) -> Unit = { 지금의 사본 쓰기(VACUUM INTO) — target 은 구현이 고른 임시 이름 },
 *       deleteOld: (old: Path) -> Unit = { 지금의 옛 사본 지우기 },
 *   )
 *   - writeCopy 가 던지면 갈래 copy_failed · 임시 이름의 파일은 구현이 치운다.
 *   - writeCopy 가 끝난 뒤의 확인(적용된 판 한 줄 이상)은 구현 안에 있다 — 떨어지면 copy_unreadable.
 *   - deleteOld 가 NoSuchFileException 을 던지면(이미 없다 — 다른 자리가 먼저 지움) 성공 · 그 밖의 예외는 갈래 cleanup_failed.
 */
@ExtendWith(OutputCaptureExtension::class)
class DatabaseBackupSeamTest {
    @TempDir lateinit var directory: Path
    private lateinit var dataDirectory: Path
    private lateinit var inspectRoot: Path
    private lateinit var lab: RevisionLab
    private lateinit var folder: BackupFolder
    private val noon = Instant.parse("2026-12-10T03:00:00Z")   // KST 12-10 12:00

    @BeforeEach fun open() {
        dataDirectory = Files.createDirectories(directory.resolve("data"))
        inspectRoot = Files.createDirectories(directory.resolve("inspect"))
        lab = RevisionLab(dataDirectory)
        folder = BackupFolder(dataDirectory)
    }

    @AfterEach fun close() = lab.close()

    /** 떠 있는 앱의 저장소와 발송기로, 이음매를 바꾼 백업 하나를 만든다 */
    private fun backupWith(
        alert: AlertInstance,
        writeCopy: ((IncidentStore, Path) -> Unit)? = null,
        deleteOld: ((Path) -> Unit)? = null,
    ): DatabaseBackup {
        val store = alert.context.getBean(StoreHolder::class.java).store
        val notifier = alert.context.getBean(FallbackNotifier::class.java)
        return when {
            writeCopy != null && deleteOld != null -> DatabaseBackup(store, folder.folder, BackupContract.ZONE, notifier, writeCopy = writeCopy, deleteOld = deleteOld)
            writeCopy != null -> DatabaseBackup(store, folder.folder, BackupContract.ZONE, notifier, writeCopy = writeCopy)
            deleteOld != null -> DatabaseBackup(store, folder.folder, BackupContract.ZONE, notifier, deleteOld = deleteOld)
            else -> DatabaseBackup(store, folder.folder, BackupContract.ZONE, notifier)
        }
    }

    private fun newOutput(output: CapturedOutput, from: Int) = output.toString().substring(from)

    @Test
    fun `옛 사본을 지우지 못하면 그날의 사본은 남아 열리고 알림은 만들지 못했다가 아니라 cleanup_failed 이며 하루 한 번이다`(output: CapturedOutput) {
        val alert = lab.start()
        (1..7).forEach { BackupContract.backup(alert, Instant.parse("2026-12-0${it}T03:00:00Z")) }
        val stuck = backupWith(alert, deleteOld = { throw AccessDeniedException(it.fileName.toString()) })
        val mark = output.toString().length
        val day8 = Instant.parse("2026-12-08T03:00:00Z")

        stuck.run(day8)

        assertEquals((1..8).map { "alert-2026120$it.db" }.toSet(), folder.entries(), "사본이 없거나 임시 파일이 남았다")
        folder.openCopy("alert-20261208.db", inspectRoot).use { copy -> assertTrue(appliedRevisionsOf(copy) >= 1, "그날의 사본이 열리지 않는다") }
        val errors = backupLogLines(newOutput(output, mark), "ERROR")
        assertEquals(1, errors.size, "error 로그 줄: $errors")
        assertTrue(errors.single().contains("cleanup_failed"), "갈래: ${errors.single()}")
        val failures = backupFailures(alert)
        assertEquals(1, failures.size, "실패 사건: $failures")
        val text = textOf(failures.single())
        assertTrue(text.contains("cleanup_failed"), "갈래: $text")
        for (wrong in listOf("copy_failed", "copy_unreadable", "만들지 못")) assertFalse(text.contains(wrong), "만들지 못했다고 말한다('$wrong'): $text")
        assertTrue(lab.discordTexts().last().contains("cleanup_failed"), "알림의 갈래: ${lab.discordTexts().last()}")

        stuck.run(day8.plus(Duration.ofHours(3)))                                   // 같은 날 다시
        assertEquals(1, backupFailures(alert).size, "같은 날 두 번 알렸다")
    }

    @Test
    fun `정리가 지우려던 파일이 이미 없으면 성공이다`(output: CapturedOutput) {
        val alert = lab.start()
        (1..7).forEach { BackupContract.backup(alert, Instant.parse("2026-12-0${it}T03:00:00Z")) }
        // 다른 자리가 먼저 지운 것과 같다 — 지운 뒤 다시 지우려 해 NoSuchFileException
        val raced = backupWith(alert, deleteOld = { Files.delete(it); Files.delete(it) })
        val mark = output.toString().length

        raced.run(Instant.parse("2026-12-08T03:00:00Z"))

        assertEquals((2..8).map { "alert-2026120$it.db" }.toSet(), folder.entries())
        assertEquals(emptyList<String>(), backupLogLines(newOutput(output, mark), "ERROR"), "error 로 적었다")
        assertEquals(emptyList<Any>(), backupFailures(alert), "실패로 알렸다")
    }

    @Test
    fun `사본을 쓰다가 실패하면 그날의 이름에 반쯤 쓴 파일이 생기지 않고 앞 사본은 그대로이며 copy_failed 다`(output: CapturedOutput) {
        val alert = lab.start()
        BackupContract.backup(alert, noon)                                          // 같은 날의 좋은 사본
        val earlier = Files.readAllBytes(folder.folder.resolve("alert-20261210.db"))
        val secretish = "/marker-disk-${System.nanoTime()}/full"
        val broken = backupWith(alert, writeCopy = { _, target ->
            Files.writeString(target, "반쯤 쓴 사본")
            throw IOException("디스크가 찼다 $secretish")
        })
        val mark = output.toString().length

        broken.run(noon.plus(Duration.ofHours(2)))

        assertArrayEquals(earlier, Files.readAllBytes(folder.folder.resolve("alert-20261210.db")), "앞 사본이 바뀌었다")
        assertEquals(setOf("alert-20261210.db"), folder.entries(), "임시 파일이 남았다")
        val logged = newOutput(output, mark)
        val errors = backupLogLines(logged, "ERROR")
        assertEquals(1, errors.size, "error 로그 줄: $errors")
        assertTrue(errors.single().contains("copy_failed"), "갈래: ${errors.single()}")
        assertTrue(textOf(backupFailures(alert).single()).contains("copy_failed"), "사건의 갈래")
        assertFalse(logged.contains(secretish), "예외의 문구가 로그에 실렸다")
        assertFalse(textOf(backupFailures(alert).single()).contains(secretish), "예외의 문구가 사건에 실렸다")
        assertFalse(lab.discordTexts().any { it.contains(secretish) }, "예외의 문구가 알림에 실렸다")
    }

    @Test
    fun `사본을 쓰다가 실패하면 앞 사본이 없을 때도 그날의 이름이 생기지 않는다`() {
        val alert = lab.start()
        backupWith(alert, writeCopy = { _, target -> Files.writeString(target, "반쯤"); throw IOException("x") }).run(noon)
        assertEquals(emptySet<String>(), folder.entries(), "반쯤 쓴 파일이 남았다")
        assertTrue(textOf(backupFailures(alert).single()).contains("copy_failed"))
    }

    @Test
    fun `깨진 파일을 사본으로 쓰면 copy_unreadable 이고 그날의 이름이 생기지 않는다`(output: CapturedOutput) {
        val alert = lab.start()
        val mark = output.toString().length
        backupWith(alert, writeCopy = { _, target -> Files.write(target, ByteArray(8192) { 7 }) }).run(noon)
        assertEquals(emptySet<String>(), folder.entries(), "깨진 사본이나 임시 파일이 남았다")
        val errors = backupLogLines(newOutput(output, mark), "ERROR")
        assertEquals(1, errors.size, "error 로그 줄: $errors")
        assertTrue(errors.single().contains("copy_unreadable"), "갈래: ${errors.single()}")
        assertTrue(textOf(backupFailures(alert).single()).contains("copy_unreadable"))
    }
}
