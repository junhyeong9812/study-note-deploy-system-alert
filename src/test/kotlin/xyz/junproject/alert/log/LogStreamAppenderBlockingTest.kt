package xyz.junproject.alert.log

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * 감시를 도는 스레드가 로그 때문에 붙잡히지 않는다(명세 watch-gaps 4절 "시간 제한 없는 소켓을 만들지 않는다" · "Redis 없이도 감시한다").
 * 읽지 않는 상대에게 큰 줄(수 MB 의 스택)을 쓸 때 — 쓰는 스레드도, 그동안 로그를 남기는 다른 스레드도
 * 시간 제한의 몇 배 안에 돌아와야 한다.
 */
class LogStreamAppenderBlockingTest {
    private val timeoutMillis = LogStreamAppenderTest.TIMEOUT_MILLIS
    private val callLimitMillis = LogStreamAppenderTest.CALL_LIMIT_MILLIS

    /** 스택 프레임 20만 개 — 줄이 십수 MB 가 되어 루프백의 소켓 버퍼를 넘는다 */
    private fun hugeStackFailure() = IllegalStateException("큰 스택").apply {
        stackTrace = Array(200_000) { StackTraceElement("xyz.junproject.alert.monitor.MonitorRound", "probe$it", "MonitorRound.kt", it) }
    }

    @Test
    fun `읽지 않는 Redis 에 큰 줄을 써도 로그 호출이 시간 제한의 몇 배 안에 돌아온다`() {
        FakeRedisServer(FakeRedisReply.NOT_READING, receiveBufferBytes = 4096).use { redis ->
            StreamLogging(redis.url, timeoutMillis = timeoutMillis).use { logging ->
                val failure = hugeStackFailure()
                val call = callWithin(callLimitMillis) { logging.logger("alert").error("alert:alert:큰 줄", failure) }
                // 연결은 appender 의 일꾼 스레드가 한다 — 로그 호출이 돌아온 뒤에 생길 수 있어 기다려 본다
                assertTrue(redis.waitUntil { redis.connectionCount == 1 }, "연결부터 되지 않았다 — 쓰기를 시험하지 못했다")
                assertTrue(call.finished, "읽지 않는 상대에게 쓰는 로그 호출이 ${callLimitMillis}ms 안에 돌아오지 않았다(쓰기에 시간 제한이 없다)")
                assertNull(call.escaped)
            }
        }
    }

    @Test
    fun `큰 줄의 쓰기가 막힌 동안 다른 스레드의 로그 호출이 시간 제한의 몇 배 안에 돌아온다`() {
        FakeRedisServer(FakeRedisReply.NOT_READING, receiveBufferBytes = 4096).use { redis ->
            StreamLogging(redis.url, timeoutMillis = timeoutMillis).use { logging ->
                val failure = hugeStackFailure()
                Thread { logging.logger("alert").error("alert:alert:큰 줄", failure) }.apply { isDaemon = true; start() }
                assertTrue(redis.waitUntil { redis.connectionCount == 1 }, "큰 줄을 쓰는 연결이 생기지 않았다")
                val other = callWithin(callLimitMillis) { logging.logger("alert").info("alert:alert:감시 바퀴의 줄") }
                assertTrue(other.finished, "다른 스레드의 로그 호출이 ${callLimitMillis}ms 안에 돌아오지 않았다(잠금을 기다린다)")
            }
        }
    }

    @Test
    fun `느리게 답하는 Redis 에 대기열보다 많은 경고를 남겨도 로그 호출은 기다리지 않고 돌아온다`() {
        // 줄마다 150ms 걸려 성공한다(시간 제한 안 — 실패도 쉼도 없다). 경고는 대기열이 80% 차도 버려지지 않으므로 대기열을 끝까지 채운다.
        // 막혔다면: 대기열을 넘친 200줄 × 150ms = 30초. 한도(callLimitMillis)는 그보다 충분히 작고, 대기열에 넣는 1200여 번(수십 ms)보다는 크다.
        val replyDelayMillis = 150L
        val lines = LogStreamAppender.QUEUE_SIZE + 200
        FakeRedisServer(FakeRedisReply.OK, replyDelayMillis = replyDelayMillis).use { redis ->
            StreamLogging(redis.url, timeoutMillis = timeoutMillis).use { logging ->
                val logger = logging.logger("alert")
                val call = callWithin(callLimitMillis) { repeat(lines) { logger.warn("alert:alert:경고 $it") } }
                assertTrue(call.finished, "대기열보다 많은 줄(${lines})을 남기는 호출이 ${callLimitMillis}ms 안에 돌아오지 않았다(대기열이 차면 기다린다)")
                assertNull(call.escaped)
                assertTrue(redis.waitUntil { redis.commands.isNotEmpty() }, "느린 Redis 에 한 줄도 가지 않았다 — 느린 보내기를 시험하지 못했다")
            }
        }
    }

    @Test
    fun `느리게 답하는 Redis 여도 대기열 크기 안의 info 줄은 버리지 않고 모두 보낸다`() {
        // 줄마다 2ms 늦게 답한다 — 남기는 쪽이 훨씬 빨라 줄이 대기열에 쌓인다. 800줄은 info 를 버리기 시작하는 80%(820줄 넘게) 아래다.
        val lines = 800
        FakeRedisServer(FakeRedisReply.OK, replyDelayMillis = 2).use { redis ->
            StreamLogging(redis.url, timeoutMillis = timeoutMillis).use { logging ->
                val logger = logging.logger("alert")
                repeat(lines) { logger.info("alert:alert:정보 $it") }
                assertTrue(logging.awaitHandled(60_000), "일꾼이 ${lines}줄을 다 다루지 않았다 — 대기열에서 버려졌다")
                assertEquals(lines, redis.commands.size)
            }
        }
    }

    @Test
    fun `답하지 않는 Redis 여도 로그 호출은 보내기를 기다리지 않고 시간 제한보다 빨리 돌아온다`() {
        FakeRedisServer(FakeRedisReply.SILENT).use { redis ->
            StreamLogging(redis.url, timeoutMillis = timeoutMillis).use { logging ->
                val call = callWithin(callLimitMillis) { logging.logger("alert").info("alert:alert:답 없음") }
                assertTrue(call.finished && call.elapsedMillis < timeoutMillis,
                    "로그 호출이 ${call.elapsedMillis}ms 걸렸다 — 보내기(답을 ${timeoutMillis}ms 기다림)를 부르는 스레드에서 했다")
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")
                assertEquals(1, redis.commands.size, "명령을 보내지 않았다 — 기다릴 보내기가 없었으면 시험이 되지 않는다")
            }
        }
    }

    @Test
    fun `큰 줄의 쓰기가 막혀도 일꾼이 기한 뒤 풀려 쉼이 끝나면 다음 줄을 보낸다`() {
        val pauseMillis = 300L
        FakeRedisServer(FakeRedisReply.NOT_READING, receiveBufferBytes = 4096).use { redis ->
            StreamLogging(redis.url, timeoutMillis = timeoutMillis, pauseMillis = pauseMillis).use { logging ->
                val logger = logging.logger("alert")
                logger.error("alert:alert:큰 줄", hugeStackFailure())
                assertTrue(redis.waitUntil { redis.connectionCount == 1 }, "큰 줄을 쓰는 연결이 생기지 않았다")
                redis.reply = FakeRedisReply.OK   // 다음 연결부터 읽고 답한다 — 큰 줄의 연결은 끝까지 읽지 않는다
                var attempt = 0
                val sent = redis.waitUntil(timeoutMillis * 2L + pauseMillis + callLimitMillis) {
                    logger.info("alert:alert:다음 줄 ${attempt++}")
                    redis.commands.isNotEmpty()
                }
                assertTrue(sent, "큰 줄의 쓰기가 막힌 뒤 일꾼이 다음 줄을 보내지 않았다(쓰기에 기한이 없다)")
                assertTrue(redis.commands.first().arguments[9].startsWith("alert:alert:다음 줄 "))
            }
        }
    }
}
