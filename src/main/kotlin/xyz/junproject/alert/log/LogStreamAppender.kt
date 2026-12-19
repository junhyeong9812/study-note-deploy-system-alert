package xyz.junproject.alert.log

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.UnsynchronizedAppenderBase
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.locks.ReentrantLock

/**
 * 로그 규약 — 표준 출력에 남는 로그를 Redis Stream 에도 넣는다(관측 서버가 모은다).
 * `XADD <stream> MAXLEN ~ 10000 * level <info|warning|error> line <requestId:server-name:message>`
 *
 * - [redisUrl](`LOG_REDIS_URL`, `redis://host:port`)이 비었거나 해석할 수 없으면 아무것도 보내지 않는다.
 * - 실패는 무해: 연결 · 응답 읽기 각각 [timeoutMillis] 제한, 실패하면 [pauseMillis] 동안 보내지 않는다, 오류는 모두 삼킨다.
 *   로그를 남기는 스레드(감시 바퀴 등)가 Redis 때문에 오래 붙잡히지 않게 하는 것이 목적이다.
 * - 외부 redis 클라이언트 없이 RESP 를 직접 쓴다 — 알림 서버는 Redis 없이도 떠서 감시한다.
 * - 이 appender 는 스스로 로그를 남기지 않고, 보내는 동안 같은 스레드에서 생긴 로그는 보내지 않는다(되먹임 막기).
 *
 * 설정은 `logback-spring.xml` 에서 환경 변수로 넣는다.
 */
class LogStreamAppender : UnsynchronizedAppenderBase<ILoggingEvent>() {
    var redisUrl: String = ""
    var stream: String = "logs"
    var serverName: String = "alert"
    var timeoutMillis: Int = 300
    var pauseMillis: Long = 30_000

    private var redisHost: String? = null
    private var redisPort: Int = 6379
    private val sendLock = ReentrantLock()
    private val sending: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    @Volatile private var pausedUntil: Long = 0

    override fun start() {
        val parsed = runCatching { URI(redisUrl.trim()) }.getOrNull()
        redisHost = parsed?.host?.takeIf { it.isNotBlank() }
        redisPort = parsed?.port?.takeIf { it > 0 } ?: 6379
        if (redisUrl.isNotBlank() && redisHost == null) addWarn("LOG_REDIS_URL is not redis://host:port — logs are not sent to the stream")
        super.start()
    }

    override fun append(event: ILoggingEvent) {
        val host = redisHost ?: return
        if (sending.get() || System.currentTimeMillis() < pausedUntil) return
        sending.set(true)
        sendLock.lock()
        try {
            if (System.currentTimeMillis() < pausedUntil) return
            if (!send(host, levelName(event.level), line(event))) pausedUntil = System.currentTimeMillis() + pauseMillis
        } catch (error: Exception) {
            pausedUntil = System.currentTimeMillis() + pauseMillis
        } finally {
            sendLock.unlock()
            sending.set(false)
        }
    }

    /** `requestId:server-name:message` — 앱의 줄은 이미 `alert:alert:` 로 시작한다(요청과 무관한 줄의 요청 ID 는 `alert`) */
    internal fun line(event: ILoggingEvent): String {
        val formatted = event.formattedMessage ?: ""
        val name = serverName.ifBlank { "alert" }
        val body = if (event.loggerName == APP_LOGGER && formatted.startsWith(APP_PREFIX)) {
            "$APP_REQUEST_ID:$name:${formatted.removePrefix(APP_PREFIX)}"
        } else {
            "-:$name:[${event.loggerName.substringAfterLast('.')}] $formatted"
        }
        val throwable = event.throwableProxy?.let { "\n" + ThrowableProxyUtil.asString(it) } ?: ""
        return body + throwable
    }

    /** 응답의 첫 바이트가 오류(`-`)가 아니면 성공 */
    private fun send(host: String, level: String, line: String): Boolean {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, redisPort), timeoutMillis)
            socket.soTimeout = timeoutMillis
            val output = socket.getOutputStream()
            output.write(respArray("XADD", stream.ifBlank { "logs" }, "MAXLEN", "~", "10000", "*", "level", level, "line", line))
            output.flush()
            val first = socket.getInputStream().read()
            return first != -1 && first != '-'.code
        }
    }

    companion object {
        private const val APP_LOGGER = "alert"
        private const val APP_REQUEST_ID = "alert"
        private const val APP_PREFIX = "alert:alert:"

        internal fun levelName(level: Level): String = when {
            level.isGreaterOrEqual(Level.ERROR) -> "error"
            level.isGreaterOrEqual(Level.WARN) -> "warning"
            else -> "info"
        }

        /** RESP 배열 — 길이는 UTF-8 바이트 수 */
        internal fun respArray(vararg parts: String): ByteArray {
            val buffer = ByteArrayOutputStream()
            buffer.write("*${parts.size}\r\n".toByteArray())
            for (part in parts) {
                val bytes = part.toByteArray(Charsets.UTF_8)
                buffer.write("\$${bytes.size}\r\n".toByteArray())
                buffer.write(bytes)
                buffer.write("\r\n".toByteArray())
            }
            return buffer.toByteArray()
        }
    }
}
