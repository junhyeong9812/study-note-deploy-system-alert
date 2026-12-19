package xyz.junproject.alert.log

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.ConsoleAppender
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import kotlin.test.assertNotNull
import java.net.ConnectException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 로그를 Redis Stream 에도 넣는 appender — 명세(watch-gaps) task 01 의 불변식을 가짜 Redis(테스트 안의 TCP 서버)로 본다.
 * 계약: `XADD <stream> MAXLEN ~ 10000 * level <info|warning|error> line <requestId:server-name:message>`.
 * 로그 호출이 "돌아오는 시간"의 기준은 시간 제한([TIMEOUT_MILLIS])의 [CALL_LIMIT_FACTOR] 배다.
 */
@ExtendWith(OutputCaptureExtension::class)
class LogStreamAppenderTest {
    companion object {
        const val TIMEOUT_MILLIS = 200
        const val CALL_LIMIT_FACTOR = 5
        const val CALL_LIMIT_MILLIS = TIMEOUT_MILLIS.toLong() * CALL_LIMIT_FACTOR
    }

    // ── 1. 보낸 바이트가 계약의 명령과 같다 ─────────────────────────────

    @Test
    fun `보낸 명령이 계약의 XADD 와 글자까지 같고 한국어 줄의 길이는 UTF-8 바이트 수다`() {
        FakeRedisServer().use { redis ->
            StreamLogging(redis.url).use { logging ->
                logging.logger("alert").info("alert:alert:감시 바퀴 — 12개 UP")
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 닫을 때의 비우기(최대 1초)에 기대지 않고 일꾼이 다룬 뒤 닫는다
            }
            assertEquals(1, redis.commands.size)
            val command = redis.commands.single()
            assertEquals(
                listOf("XADD", "logs", "MAXLEN", "~", "10000", "*", "level", "info", "line", "alert:alert:감시 바퀴 — 12개 UP"),
                command.arguments,
            )
            assertTrue(command.wellFormed, "길이만큼 읽은 뒤 \\r\\n 이 오지 않았다 — 적힌 길이가 실제 바이트 수와 다르다")
            assertEquals("alert:alert:감시 바퀴 — 12개 UP".toByteArray(Charsets.UTF_8).size, command.declaredLengths.last())
            assertNotEquals("alert:alert:감시 바퀴 — 12개 UP".length, command.declaredLengths.last(), "글자 수와 바이트 수가 갈리는 줄이어야 시험이 된다")
        }
    }

    @Test
    fun `스트림 이름은 설정한 값으로 간다`() {
        FakeRedisServer().use { redis ->
            StreamLogging(redis.url, stream = "logs-test").use { logging ->
                logging.logger("alert").info("alert:alert:one")
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 닫을 때의 비우기(최대 1초)에 기대지 않고 일꾼이 다룬 뒤 닫는다
            }
            assertEquals("logs-test", redis.commands.single().arguments[1])
        }
    }

    // ── 수준 · 예외가 붙은 줄 ───────────────────────────────────────────

    @Test
    fun `WARN 은 warning 으로 ERROR 는 error 로 INFO 는 info 로 간다`() {
        FakeRedisServer().use { redis ->
            StreamLogging(redis.url).use { logging ->
                val logger = logging.logger("alert")
                logger.info("alert:alert:정보")
                logger.warn("alert:alert:경고")
                logger.error("alert:alert:오류")
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 닫을 때의 비우기(최대 1초)에 기대지 않고 일꾼이 다룬 뒤 닫는다
            }
            assertEquals(
                listOf("info" to "alert:alert:정보", "warning" to "alert:alert:경고", "error" to "alert:alert:오류"),
                redis.commands.map { it.arguments[7] to it.arguments[9] },
            )
        }
    }

    @Test
    fun `예외가 붙은 줄은 스택이 줄 뒤에 이어지고 관측 서버의 정규식에 한 줄로 맞는다`() {
        FakeRedisServer().use { redis ->
            StreamLogging(redis.url).use { logging ->
                val failure = IllegalStateException("감시 실패", ConnectException("연결 거절"))
                logging.logger("xyz.junproject.alert.monitor.MonitorRound").error("한 바퀴가 멈췄다", failure)
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 닫을 때의 비우기(최대 1초)에 기대지 않고 일꾼이 다룬 뒤 닫는다
            }
            val arguments = redis.commands.single().arguments
            assertEquals("error", arguments[7])
            val line = arguments[9]
            assertTrue(line.startsWith("-:alert:[MonitorRound] 한 바퀴가 멈췄다\njava.lang.IllegalStateException: 감시 실패\n"), line.take(200))
            assertTrue(line.contains("\tat xyz.junproject.alert.log.LogStreamAppenderTest"), "스택의 프레임이 없다: ${line.take(300)}")
            assertTrue(line.contains("Caused by: java.net.ConnectException: 연결 거절"), "원인 예외가 없다")
            val match = assertNotNull(OBSERVE_LINE_SHAPE.matchEntire(line), "관측 서버의 정규식에 맞지 않는다")
            assertEquals("-", match.groupValues[1])
            assertEquals("alert", match.groupValues[2])
            assertTrue(match.groupValues[3].contains("Caused by: java.net.ConnectException"), "스택이 내용에 들지 않았다")
        }
    }

    // ── 2. 줄의 꼴 ────────────────────────────────────────────────────

    @Test
    fun `앱의 줄과 라이브러리의 줄이 규약의 꼴이고 관측 서버의 정규식에 서비스 이름으로 맞는다`() {
        FakeRedisServer().use { redis ->
            StreamLogging(redis.url, serverName = "front").use { logging ->
                logging.logger("alert").info("alert:alert:감시 시작: 12개")
                logging.logger("org.springframework.web.servlet.DispatcherServlet").info("Completed initialization in 1 ms")
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 닫을 때의 비우기(최대 1초)에 기대지 않고 일꾼이 다룬 뒤 닫는다
            }
            val lines = redis.commands.map { it.arguments[9] }
            assertEquals(listOf("alert:front:감시 시작: 12개", "-:front:[DispatcherServlet] Completed initialization in 1 ms"), lines)
            for (line in lines) {
                val match = assertNotNull(OBSERVE_LINE_SHAPE.matchEntire(line), "관측 서버의 정규식에 맞지 않는다: $line")
                assertEquals("front", match.groupValues[2])
            }
            assertEquals("alert", OBSERVE_LINE_SHAPE.matchEntire(lines[0])!!.groupValues[1])
            assertEquals("감시 시작: 12개", OBSERVE_LINE_SHAPE.matchEntire(lines[0])!!.groupValues[3])
        }
    }

    // ── 3. 실패가 앱을 막지 않는다 ───────────────────────────────────

    @Test
    fun `닫힌 포트면 로그 호출이 시간 제한의 몇 배 안에 돌아오고 예외가 밖으로 나오지 않는다`() {
        StreamLogging("redis://127.0.0.1:${closedPort()}", timeoutMillis = TIMEOUT_MILLIS).use { logging ->
            val call = callWithin(CALL_LIMIT_MILLIS) { logging.logger("alert").error("alert:alert:Redis 없음") }
            assertTrue(call.finished, "로그 호출이 ${CALL_LIMIT_MILLIS}ms 안에 돌아오지 않았다")
            assertNull(call.escaped)
        }
    }

    @Test
    fun `연결은 받고 답하지 않는 Redis 면 로그 호출이 시간 제한의 몇 배 안에 돌아오고 예외가 밖으로 나오지 않는다`() {
        FakeRedisServer(FakeRedisReply.SILENT).use { redis ->
            StreamLogging(redis.url, timeoutMillis = TIMEOUT_MILLIS).use { logging ->
                val call = callWithin(CALL_LIMIT_MILLIS) { logging.logger("alert").info("alert:alert:답 없음") }
                assertTrue(call.finished, "로그 호출이 ${CALL_LIMIT_MILLIS}ms 안에 돌아오지 않았다")
                assertNull(call.escaped)
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 보내기는 일꾼 스레드 — 다룰 때까지 기다린 뒤 본다
                assertEquals(1, redis.commands.size, "명령은 보냈어야 한다(답만 없음)")
            }
        }
    }

    @Test
    fun `오류 응답이면 로그 호출이 곧 돌아오고 예외가 나오지 않으며 실패로 세어 쉰다`() {
        FakeRedisServer(FakeRedisReply.ERROR).use { redis ->
            StreamLogging(redis.url, timeoutMillis = TIMEOUT_MILLIS).use { logging ->
                val first = callWithin(CALL_LIMIT_MILLIS) { logging.logger("alert").info("alert:alert:첫 줄") }
                assertTrue(first.finished)
                assertNull(first.escaped)
                logging.logger("alert").info("alert:alert:쉬는 중의 줄")
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 보내기는 일꾼 스레드 — 두 줄을 다룬 뒤 본다
                assertEquals(1, redis.connectionCount, "-ERR 뒤에 쉬지 않고 다시 연결했다")
            }
        }
    }

    @Test
    fun `Redis 가 아닌 서비스의 응답은 실패로 세어 쉰다`() {
        FakeRedisServer(FakeRedisReply.NOT_REDIS).use { redis ->
            StreamLogging(redis.url, timeoutMillis = TIMEOUT_MILLIS, pauseMillis = 60_000).use { logging ->
                val logger = logging.logger("alert")
                logger.info("alert:alert:첫 줄")
                repeat(3) { logger.info("alert:alert:쉬는 중의 줄 $it") }
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")
                assertEquals(1, redis.commands.size, "첫 줄의 명령은 갔어야 한다 — 응답을 받지 않았으면 시험이 아니다")
                assertEquals(1, redis.connectionCount, "HTTP 응답을 성공으로 세어 쉬지 않고 다시 연결했다")
            }
        }
    }

    @Test
    fun `실패 뒤 쉬는 동안에는 다시 연결하지 않는다`() {
        for (reply in listOf(FakeRedisReply.ERROR, FakeRedisReply.SILENT)) {
            FakeRedisServer(reply).use { redis ->
                StreamLogging(redis.url, timeoutMillis = TIMEOUT_MILLIS, pauseMillis = 60_000).use { logging ->
                    val logger = logging.logger("alert")
                    logger.info("alert:alert:실패하는 줄")
                    repeat(5) { logger.info("alert:alert:쉬는 중의 줄 $it") }
                    assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 보내기는 일꾼 스레드 — 여섯 줄을 다룬 뒤 본다
                    assertEquals(1, redis.connectionCount, "$reply 뒤 쉬는 동안 다시 연결했다")
                    assertEquals(1, redis.commands.size)
                }
            }
        }
    }

    @Test
    fun `쉼이 끝나면 다시 보낸다`() {
        val pauseMillis = 300L
        FakeRedisServer(FakeRedisReply.ERROR).use { redis ->
            StreamLogging(redis.url, timeoutMillis = TIMEOUT_MILLIS, pauseMillis = pauseMillis).use { logging ->
                val logger = logging.logger("alert")
                val failedCallStart = System.currentTimeMillis()
                logger.info("alert:alert:실패하는 줄")
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 실패하는 줄을 일꾼이 보낸 뒤에 OK 로 바꾼다(먼저 바꾸면 실패가 없다)
                redis.reply = FakeRedisReply.OK
                logger.info("alert:alert:쉬는 중의 줄")
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")
                assertEquals(1, redis.connectionCount)
                var attempt = 0
                val resent = redis.waitUntil(3_000) {
                    logger.info("alert:alert:쉼 뒤의 줄 ${attempt++}")
                    redis.connectionCount >= 2
                }
                assertTrue(resent, "쉼(${pauseMillis}ms)이 끝나도 다시 보내지 않았다")
                // 연결을 받은 것과 명령을 다 읽은 것은 다른 때다 — 둘째 명령이 도착한 뒤 읽는다
                assertTrue(redis.waitUntil { redis.commands.size >= 2 }, "둘째 연결의 명령이 도착하지 않았다")
                assertTrue(redis.connectionTimes[1] - failedCallStart >= pauseMillis,
                    "쉼이 끝나기 전에 다시 연결했다: ${redis.connectionTimes[1] - failedCallStart}ms")
                val resentLine = redis.commands[1].arguments[9]
                assertTrue(resentLine.startsWith("alert:alert:쉼 뒤의 줄 "), resentLine)
            }
        }
    }

    // ── 4. 주소가 비었을 때 ───────────────────────────────────────────

    @Test
    fun `주소가 비었으면 연결을 한 번도 시도하지 않는다`() {
        withConnectionObserver(onSelect = {}) { connectionAttempts ->
            for (blank in listOf("", "   ")) {
                StreamLogging(blank).use { logging ->
                    logging.logger("alert").info("alert:alert:주소 없음")
                    logging.logger("alert").error("alert:alert:주소 없음", RuntimeException("boom"))
                    assertTrue(logging.appender.isStarted)
                }
            }
            assertEquals(0, connectionAttempts.get(), "주소가 비었는데 연결을 시도했다")
            FakeRedisServer().use { redis ->
                StreamLogging(redis.url).use {
                    it.logger("alert").info("alert:alert:주소 있음")
                    assertTrue(it.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 닫을 때의 비우기에 기대지 않는다
                }
                assertTrue(connectionAttempts.get() >= 1, "관찰자가 연결 시도를 보지 못한다 — 위의 0 은 시험이 아니다")
            }
        }
    }

    // ── 5. 여러 스레드 ───────────────────────────────────────────────

    @Test
    fun `여러 스레드가 함께 남겨도 줄이 섞이거나 빠지지 않는다`() {
        val threads = 8
        val linesPerThread = 25
        FakeRedisServer().use { redis ->
            StreamLogging(redis.url, timeoutMillis = 2_000).use { logging ->
                val logger = logging.logger("alert")
                val start = CountDownLatch(1)
                val pool = Executors.newFixedThreadPool(threads)
                repeat(threads) { thread ->
                    pool.execute {
                        start.await()
                        repeat(linesPerThread) { index -> logger.info("alert:alert:스레드 $thread 줄 $index — 한국어") }
                    }
                }
                start.countDown()
                pool.shutdown()
                assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
                assertTrue(logging.awaitHandled(10_000), "일꾼이 200줄을 다 다루지 않았다(대기열에서 버려졌거나 늦다)")   // 닫을 때의 비우기(최대 1초)에 기대지 않는다
            }
            val expected = (0 until threads).flatMap { thread -> (0 until linesPerThread).map { "alert:alert:스레드 $thread 줄 $it — 한국어" } }
            val received = redis.commands.map { it.arguments[9] }
            assertTrue(redis.commands.all { it.wellFormed && it.arguments.size == 10 }, "섞인 명령이 있다")
            assertEquals(expected.size, received.size, "줄이 빠지거나 더해졌다")
            assertEquals(expected.toSet(), received.toSet())
        }
    }

    @Test
    fun `답하지 않는 Redis 에서 여러 스레드가 함께 남겨도 서로를 오래 줄 세우지 않는다`() {
        val threads = 8
        FakeRedisServer(FakeRedisReply.SILENT).use { redis ->
            StreamLogging(redis.url, timeoutMillis = TIMEOUT_MILLIS, pauseMillis = 60_000).use { logging ->
                val logger = logging.logger("alert")
                val start = CountDownLatch(1)
                val pool = Executors.newFixedThreadPool(threads)
                val calls = (0 until threads).map { thread ->
                    pool.submit<TimedCall> {
                        start.await()
                        callWithin(CALL_LIMIT_MILLIS * 3) { logger.info("alert:alert:스레드 $thread") }
                    }
                }
                start.countDown()
                val results = calls.map { it.get(30, TimeUnit.SECONDS) }
                pool.shutdown()
                assertTrue(logging.awaitHandled(), "일꾼이 줄을 다루지 않았다")   // 보내기는 일꾼 스레드 — 여덟 줄을 다룬 뒤 연결 수를 본다
                for ((thread, call) in results.withIndex()) {
                    assertTrue(call.finished && call.elapsedMillis <= CALL_LIMIT_MILLIS,
                        "스레드 $thread 의 로그 호출이 ${call.elapsedMillis}ms 걸렸다(한도 ${CALL_LIMIT_MILLIS}ms)")
                    assertNull(call.escaped)
                }
                assertEquals(1, redis.connectionCount, "실패 한 번 뒤 다른 스레드가 다시 연결했다")
            }
        }
    }

    // ── 되먹임 ───────────────────────────────────────────────────────

    @Test
    fun `보내는 중 같은 스레드에서 생긴 로그는 다시 보내지 않는다`() {
        FakeRedisServer().use { redis ->
            StreamLogging(redis.url).use { logging ->
                val innerLogged = AtomicInteger()   // 연결(과 그 안의 로그)은 일꾼 스레드에서 — 다른 스레드에서 읽으므로 원자 정수
                withConnectionObserver(onSelect = {
                    if (innerLogged.getAndIncrement() == 0) logging.logger("sun.net.inner").warn("보내는 중에 생긴 줄")
                }) { connectionAttempts ->
                    logging.logger("alert").info("alert:alert:바깥 줄")
                    assertTrue(redis.waitUntil { redis.commands.size >= 1 }, "바깥 줄이 오지 않았다")   // 일꾼이 바깥 줄을 보낸 뒤 본다
                    assertTrue(innerLogged.get() >= 1, "보내는 중에 로그를 남기지 못했다 — 시험이 되지 않는다")
                    assertTrue(connectionAttempts.get() >= 1)
                    logging.logger("alert").info("alert:alert:다음 줄")
                }
                // 닫을 때의 비우기에 기대지 않고 다음 줄이 도착한 뒤 닫는다(되먹임 줄은 대기열에 들지 않아 awaitHandled 로는 기다릴 수 없다)
                assertTrue(redis.waitUntil { redis.commands.any { it.arguments[9] == "alert:alert:다음 줄" } }, "다음 줄이 오지 않았다")
            }
            assertEquals(listOf("alert:alert:바깥 줄", "alert:alert:다음 줄"), redis.commands.map { it.arguments[9] })
        }
    }

    // ── 6. 출력은 그대로 ─────────────────────────────────────────────

    @Test
    fun `보내기를 켜도 콘솔에 남는 줄은 그대로이고 실패해도 표준 출력과 오류에 더해지는 것이 없다`(output: CapturedOutput) {
        val libraryFailure = IllegalStateException("stack")   // 스택의 줄 번호가 같게 한 번만 만든다
        fun consoleLines(streamUrl: String?): Pair<String, String> {
            val outBefore = output.out.length
            val errBefore = output.err.length
            val loggerContext = LoggerContext().apply { setMDCAdapter(LogbackMDCAdapter()) }
            val console = ConsoleAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply {
                context = loggerContext
                encoder = PatternLayoutEncoder().apply { context = loggerContext; pattern = "%level %logger %msg%n"; start() }
                start()
            }
            val root = loggerContext.getLogger(Logger.ROOT_LOGGER_NAME)
            root.level = Level.INFO
            root.addAppender(console)
            if (streamUrl != null) {
                root.addAppender(LogStreamAppender().apply {
                    redisUrl = streamUrl; timeoutMillis = TIMEOUT_MILLIS; pauseMillis = 0; context = loggerContext; start()
                })
            }
            loggerContext.getLogger("alert").info("alert:alert:콘솔 줄 하나")
            loggerContext.getLogger("alert").warn("alert:alert:콘솔 경고")
            loggerContext.getLogger("org.example.Library").error("라이브러리 오류", libraryFailure)
            loggerContext.stop()
            return output.out.substring(outBefore) to output.err.substring(errBefore)
        }

        val withoutStream = consoleLines(null)
        assertTrue(withoutStream.first.contains("INFO alert alert:alert:콘솔 줄 하나"))
        FakeRedisServer().use { redis -> assertEquals(withoutStream, consoleLines(redis.url)) }
        FakeRedisServer(FakeRedisReply.SILENT).use { redis -> assertEquals(withoutStream, consoleLines(redis.url)) }
        assertEquals(withoutStream, consoleLines("redis://127.0.0.1:${closedPort()}"))
    }
}
