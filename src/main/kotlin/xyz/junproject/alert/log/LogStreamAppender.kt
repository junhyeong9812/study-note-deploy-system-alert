package xyz.junproject.alert.log

import ch.qos.logback.classic.AsyncAppender
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.UnsynchronizedAppenderBase
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 로그 규약 — 표준 출력에 남는 로그를 Redis Stream 에도 넣는다(관측 서버가 모은다).
 * `XADD <stream> MAXLEN ~ 10000 * level <info|warning|error> line <requestId:server-name:message>`
 *
 * - [redisUrl](`LOG_REDIS_URL`, `redis://host:port`)이 비었거나 해석할 수 없으면 아무것도 보내지 않는다.
 * - 로그를 남기는 스레드(감시 바퀴 등)는 기다리지 않는다: logback 의 [AsyncAppender] 대기열에 넣고 바로 돌아오며,
 *   보내기는 대기열의 일꾼 스레드 하나가 한다. 대기열이 차면 그 줄은 스트림에 가지 않는다(표준 출력에는 남는다) —
 *   80% 가 차면 info 이하부터 버리고(AsyncAppender 의 기본), 다 차면 남은 줄도 버린다(neverBlock).
 * - 일꾼도 영영 멈추지 않는다: 연결은 [timeoutMillis], 연결 뒤의 쓰기 · 응답 읽기 전체도 [timeoutMillis] 기한 —
 *   기한이 지나면 소켓을 닫아 막힌 쓰기를 푼다. 실패하면 [pauseMillis] 동안 보내지 않는다, 오류는 모두 삼킨다.
 * - 외부 redis 클라이언트 없이 RESP 를 직접 쓴다 — 알림 서버는 Redis 없이도 떠서 감시한다.
 * - 이 appender 는 스스로 로그를 남기지 않고, 보내는 동안 일꾼 스레드에서 생긴 로그는 대기열에 넣지 않는다(되먹임 막기).
 *
 * 설정은 `logback-spring.xml` 에서 환경 변수로 넣는다.
 */
class LogStreamAppender : AsyncAppender() {
    var redisUrl: String = ""
    var stream: String = "logs"
    var serverName: String = "alert"
    var timeoutMillis: Int = 300
    var pauseMillis: Long = 30_000

    private var redisHost: String? = null
    private var redisPort: Int = 6379
    private val sending: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    @Volatile private var pausedUntil: Long = 0
    private var deadlines: ScheduledThreadPoolExecutor? = null
    /** 일꾼이 다룬 줄의 수(보냈든 쉬느라 넘겼든 실패했든) — 테스트가 일꾼을 기다리는 데 쓴다 */
    internal val handledLines = AtomicLong()

    init {
        queueSize = QUEUE_SIZE
        isNeverBlock = true
    }

    override fun start() {
        redisHost = null
        if (redisUrl.isNotBlank()) {
            val address = runCatching { URI(redisUrl.trim()) }.getOrNull()
            val unsupported = unsupportedAddress(address)
            if (unsupported == null) {
                redisHost = address!!.host
                redisPort = if (address.port == -1) 6379 else address.port   // -1 = 포트 없음(0 · 범위 밖은 위에서 갈랐다)
            } else {
                // 로거를 거치지 않고 표준 오류에 바로 쓴다 — 설정 중인 logback 을 다시 타지 않고(되먹임 없음) 컨테이너 출력에 남는다.
                // 주소의 글자는 싣지 않는다(비밀번호가 들어 있을 수 있다)
                System.err.println("log stream disabled: LOG_REDIS_URL $unsupported — only redis://host or redis://host:port is supported")
            }
        }
        deadlines = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "log-stream-deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
        addAppender(Sender().also { it.context = context; it.start() })
        super.start()
    }

    override fun stop() {
        super.stop()
        deadlines?.shutdownNow()
    }

    /** 로그를 남기는 스레드에서 돈다 — 대기열에 넣을지만 정한다(쉼은 일꾼이 본다 — 쉬는 동안의 줄은 일꾼이 곧바로 넘긴다) */
    override fun append(event: ILoggingEvent) {
        if (redisHost == null || sending.get()) return
        super.append(event)
    }

    /** 대기열의 일꾼 스레드에서 돈다 — 한 줄을 보낸다 */
    private inner class Sender : UnsynchronizedAppenderBase<ILoggingEvent>() {
        override fun append(event: ILoggingEvent) {
            val host = redisHost ?: return
            sending.set(true)
            try {
                if (System.currentTimeMillis() < pausedUntil) return
                if (!send(host, levelName(event.level), line(event))) pausedUntil = System.currentTimeMillis() + pauseMillis
            } catch (error: Exception) {
                pausedUntil = System.currentTimeMillis() + pauseMillis
            } finally {
                sending.set(false)
                handledLines.incrementAndGet()
            }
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

    /** 응답의 첫 바이트가 bulk string(`$`)이면 성공 — 끊김 · 오류(`-`) · Redis 가 아닌 서비스의 응답은 실패. 연결 뒤의 쓰기 · 읽기는 기한이 지나면 소켓을 닫아 끊는다 */
    private fun send(host: String, level: String, line: String): Boolean {
        val command = respArray("XADD", stream.ifBlank { "logs" }, "MAXLEN", "~", "10000", "*", "level", level, "line", line)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, redisPort), timeoutMillis)
            socket.soTimeout = timeoutMillis
            val deadline = deadlines!!.schedule({ runCatching { socket.close() } }, timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            try {
                val output = socket.getOutputStream()
                output.write(command)
                output.flush()
                return socket.getInputStream().read() == '$'.code   // XADD 의 정상 응답은 bulk string(항목 ID) 뿐이다
            } finally {
                deadline.cancel(false)
            }
        }
    }

    companion object {
        /** 대기열의 크기 — 80%(820줄)가 넘게 차면 info 이하를 버린다. 알림 서버가 한꺼번에 남기는 줄(시작 · 한 바퀴)은 수십 줄이다 */
        const val QUEUE_SIZE = 1024

        private const val APP_LOGGER = "alert"
        private const val APP_REQUEST_ID = "alert"
        private const val APP_PREFIX = "alert:alert:"

        /** 이 구현이 쓸 수 없는 주소의 갈래(주소의 글자 없이) — 쓸 수 있으면(`redis://host` · `redis://host:port`) null */
        internal fun unsupportedAddress(address: URI?): String? = when {
            address == null -> "is not a URL"
            address.scheme == "rediss" -> "uses TLS (rediss://)"
            address.scheme != "redis" -> "does not start with redis://"
            address.rawUserInfo != null -> "has credentials"
            address.host.isNullOrBlank() -> "has no host name"
            address.rawAuthority.endsWith(":") -> "has an empty port"   // URI 는 빈 포트도 -1(없음)로 준다
            address.port != -1 && address.port !in 1..65535 -> "has a port outside 1-65535"
            !(address.rawPath.isNullOrEmpty() || address.rawPath == "/") -> "has a database number or path"
            address.rawQuery != null || address.rawFragment != null -> "has options (?…)"
            else -> null
        }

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
