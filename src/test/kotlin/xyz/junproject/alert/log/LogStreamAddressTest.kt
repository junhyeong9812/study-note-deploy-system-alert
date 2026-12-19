package xyz.junproject.alert.log

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `LOG_REDIS_URL` 의 꼴 — 이 구현이 쓸 수 있는 꼴(`redis://host` · `redis://host:port`)만 보내기를 켠다.
 * 비어 있지 않은데 쓸 수 없는 꼴이면 보내지 않고 뜰 때 표준 오류에 경고 한 줄(주소의 글자 없이), 비어 있으면 아무 줄도 없다.
 */
@ExtendWith(OutputCaptureExtension::class)
class LogStreamAddressTest {
    private val warningMark = "log stream disabled"
    private val secretMark = "pw-secret-mark"

    private fun warnings(output: CapturedOutput, from: Int) = output.err.substring(from).lines().filter { it.contains(warningMark) }

    @Test
    fun `쓸 수 없는 꼴이면 보내지 않고 주소의 글자 없이 경고를 한 번 남긴다`(output: CapturedOutput) {
        FakeRedisServer().use { redis ->
            val unsupported = mapOf(
                "스킴 없음" to "127.0.0.1:${redis.port}",
                "인증" to "redis://:$secretMark@127.0.0.1:${redis.port}",
                "사용자와 인증" to "redis://user:$secretMark@127.0.0.1:${redis.port}",
                "rediss" to "rediss://127.0.0.1:${redis.port}",
                "DB 번호" to "redis://127.0.0.1:${redis.port}/2",
                "선택 사항" to "redis://127.0.0.1:${redis.port}?password=$secretMark",
                "포트 0" to "redis://127.0.0.1:0",
                "포트 범위 밖" to "redis://127.0.0.1:65536",
                "빈 포트" to "redis://127.0.0.1:",
            )
            // 연결 시도는 어디로 가든 센다(포트 0 · 범위 밖은 가짜 서버를 가리키지 않는다)
            withConnectionObserver(onSelect = {}) { connectionAttempts ->
                for ((kind, address) in unsupported) {
                    val errBefore = output.err.length
                    StreamLogging(address).use { logging ->
                        logging.logger("alert").info("alert:alert:$kind")
                        logging.logger("alert").error("alert:alert:$kind")
                    }
                    val lines = warnings(output, errBefore)
                    assertEquals(1, lines.size, "$kind: 경고 줄이 한 번이 아니다: $lines")
                    assertFalse(lines.single().contains(secretMark), "$kind: 경고 줄에 비밀번호가 실렸다")
                    assertFalse(lines.single().contains("127.0.0.1"), "$kind: 경고 줄에 주소가 실렸다")
                    assertEquals(0, connectionAttempts.get(), "$kind: 쓸 수 없는 꼴인데 연결을 시도했다")
                }
            }
            assertEquals(0, redis.connectionCount, "쓸 수 없는 꼴인데 보냈다")
        }
    }

    @Test
    fun `쓸 수 있는 꼴이면 보내고 경고가 없다 — 포트가 없으면 6379`(output: CapturedOutput) {
        val errBefore = output.err.length
        FakeRedisServer().use { redis ->
            for (address in listOf(redis.url, "${redis.url}/")) {
                StreamLogging(address).use { logging ->
                    logging.logger("alert").info("alert:alert:보낸다")
                    assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")
                }
            }
            assertEquals(2, redis.commands.size, "쓸 수 있는 꼴인데 보내지 않았다")
        }
        // 포트가 없는 꼴 — 연결 직전에 가로채 포트만 보고 끊는다(이 기계의 6379 에 실제로 쓰지 않는다)
        val attempted = CopyOnWriteArrayList<URI>()
        withConnectionObserver(onSelect = { attempted.add(it); throw IllegalStateException("연결하지 않는다") }) {
            StreamLogging("redis://127.0.0.1").use { logging ->
                logging.logger("alert").info("alert:alert:포트 없음")
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")
            }
        }
        assertEquals(listOf(6379), attempted.map { it.port }, "포트가 없을 때 6379 로 가지 않았다")
        assertEquals(emptyList<String>(), warnings(output, errBefore))
    }

    @Test
    fun `주소가 비었으면 경고도 연결도 없다`(output: CapturedOutput) {
        val errBefore = output.err.length
        withConnectionObserver(onSelect = {}) { connectionAttempts ->
            for (blank in listOf("", "   ")) {
                StreamLogging(blank).use { it.logger("alert").error("alert:alert:주소 없음") }
            }
            assertEquals(0, connectionAttempts.get())
        }
        assertEquals(emptyList<String>(), warnings(output, errBefore))
    }
}
