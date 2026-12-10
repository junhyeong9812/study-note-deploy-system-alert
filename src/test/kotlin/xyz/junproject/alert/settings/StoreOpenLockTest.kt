package xyz.junproject.alert.settings

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * 저장소를 여는 동안 다른 연결이 쓰기 잠금을 잠깐 쥐고 있어도(두 자리가 같은 파일을 함께 여는 배포의 겹침) 여는 자리는
 * 잠금 기한 안에서 기다려 정상으로 뜬다 — 기록 · 판이 꺼진 비상(`store_unavailable`)으로 뜨지 않는다.
 */
class StoreOpenLockTest {
    @TempDir lateinit var directory: Path
    private lateinit var lab: RevisionLab

    @BeforeEach fun open() { lab = RevisionLab(directory) }
    @AfterEach fun close() = lab.close()

    @Test
    fun `새 파일을 여는 동안 다른 연결이 쓰기 잠금을 1초 쥐고 있어도 저장소를 열고 씨앗으로 뜬다`() {
        val held = CountDownLatch(1)
        val holder = thread {
            lab.db().holdWriteLock().let { lock ->   // 아직 WAL 로 바뀌기 전의 새 파일 — 쓰기 잠금을 쥔다
                held.countDown()
                Thread.sleep(1000)
                lock.createStatement().use { it.execute("ROLLBACK") }
            }
        }
        held.await()
        val alert = lab.start()
        holder.join()
        val settings = alert.settings()
        assertFalse(settings.path("emergency").asBoolean(true), "잠금이 잠깐 잡혀 있었다고 비상으로 떴다: $settings")
        assertEquals(1, settings.path("revision").asInt(), "$settings")
        assertEquals(1, settings.path("latest_revision").asInt(), "$settings")
        val event = alert.post("/events", """{"source":"ci-cd","kind":"deploy_failed","key":"open-lock","title":"x"}""",
            RevisionMarkers.ALERT_SECRET, "X-Alert-Secret")
        assertEquals(202, event.status, event.text)
        assertTrue(alert.incidents().any { it.path("key").asString() == "open-lock" }, "사건 기록이 꺼졌다")
    }
}
