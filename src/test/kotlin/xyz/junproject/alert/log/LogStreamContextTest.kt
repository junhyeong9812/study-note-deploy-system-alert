package xyz.junproject.alert.log

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.ConsoleAppender
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.util.UUID

/**
 * `logback-spring.xml` 로 뜬 실제 앱 맥락 — 스트림 appender 가 루트에 붙고(환경 변수로 설정), 콘솔은 Spring Boot 의 기본 그대로다.
 * 테스트의 환경에는 `LOG_REDIS_URL` 이 없다 → 보내지 않고 앱은 뜬다. `SERVER_NAME` 은 build.gradle.kts 가 `front` 로 준다.
 */
@SpringBootTest(properties = [
    "alert.secret=secret",
    "alert.discord-webhook-url=http://127.0.0.1:1/unused",
    "alert.monitors-file=classpath:monitors-test.yml",
    "alert.data-path=build/tmp/alert-log-stream-context-test.db",
    "alert.round-initial-delay-ms=3600000",
])
@ExtendWith(OutputCaptureExtension::class)
class LogStreamContextTest {
    private val root get() = (LoggerFactory.getILoggerFactory() as LoggerContext).getLogger(Logger.ROOT_LOGGER_NAME)

    @Test
    fun `스트림 appender 가 루트에 붙고 환경 변수의 값으로 설정된다`() {
        val stream = root.getAppender("STREAM")
        assertTrue(stream is LogStreamAppender, "루트에 STREAM 이 없다: ${root.iteratorForAppenders().asSequence().map { it.name }.toList()}")
        stream as LogStreamAppender
        assertTrue(stream.isStarted)
        assertEquals(System.getenv("LOG_REDIS_URL") ?: "", stream.redisUrl)
        assertEquals(System.getenv("LOG_STREAM") ?: "logs", stream.stream)
        assertEquals("front", stream.serverName, "SERVER_NAME 이 서버 이름으로 들어가지 않았다")
        assertEquals(300, stream.timeoutMillis)
        assertEquals(30_000L, stream.pauseMillis)
    }

    @Test
    fun `콘솔 appender 는 그대로 루트에 있고 한 줄은 Spring Boot 의 기본 꼴로 한 번만 나온다`(output: CapturedOutput) {
        assertTrue(root.getAppender("CONSOLE") is ConsoleAppender<*>, "콘솔 appender 가 루트에 없다")
        assertEquals(setOf("CONSOLE", "STREAM"), root.iteratorForAppenders().asSequence().map { it.name }.toSet())
        val marker = UUID.randomUUID().toString()
        LoggerFactory.getLogger("alert").info("alert:alert:맥락 표식 {}", marker)
        val printed = output.out.lines().filter { it.contains(marker) }
        assertEquals(1, printed.size, "표식 줄이 한 번이 아니다: $printed")
        assertTrue(Regex("""^\S+\s+INFO \d+ --- \[[^\]]*] \[[^\]]*] .*alert\s+: alert:alert:맥락 표식 $marker$""").matches(printed.single()),
            "Spring Boot 기본 콘솔 꼴이 아니다: ${printed.single()}")
    }
}
