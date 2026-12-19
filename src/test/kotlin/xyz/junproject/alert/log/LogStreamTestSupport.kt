package xyz.junproject.alert.log

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.UnsynchronizedAppenderBase
import java.net.InetAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 관측 서버의 파서(`observe` `log/LogEntry.kt` 의 `LogLineParser.shape`)와 같은 정규식 — 줄의 꼴이 맞는지의 기준 */
val OBSERVE_LINE_SHAPE = Regex("""^([A-Za-z0-9_.-]{1,80}):([a-z0-9-]{1,40}):(.*)$""", RegexOption.DOT_MATCHES_ALL)

/** 스트림 appender 하나만 루트에 붙인 logback 맥락 — 앱의 로그 호출(`logger.info(...)`)과 같은 길로 부른다 */
class StreamLogging(
    redisUrl: String,
    timeoutMillis: Int = 200,
    pauseMillis: Long = 60_000,
    serverName: String = "alert",
    stream: String = "logs",
) : AutoCloseable {
    val loggerContext = LoggerContext().apply { setMDCAdapter(LogbackMDCAdapter()) }
    val appender = LogStreamAppender().apply {
        this.redisUrl = redisUrl
        this.stream = stream
        this.serverName = serverName
        this.timeoutMillis = timeoutMillis
        this.pauseMillis = pauseMillis
        context = loggerContext
        start()
    }

    /** 루트에 온 줄의 수 — appender 의 [LogStreamAppender.handledLines](일꾼이 다룬 줄의 수)와 견준다 */
    private val seen = CountingAppender(loggerContext)

    init {
        val root = loggerContext.getLogger(Logger.ROOT_LOGGER_NAME)
        root.level = Level.INFO
        root.addAppender(seen)       // 대기열에 넣기 전에 센다 — 다룬 수가 본 수를 앞지르지 않게
        root.addAppender(appender)
    }

    fun logger(name: String): Logger = loggerContext.getLogger(name)

    /**
     * 보내기는 appender 의 일꾼 스레드가 한다(로그 호출은 대기열에 넣고 돌아온다) — 지금까지 남긴 줄을 일꾼이 모두 다룰 때까지 기다린다.
     * 쉬는 중이라 보내지 않은 줄도 "다뤘다"에 든다(쉼은 일꾼이 본다). 대기열에 들지 않은 줄(주소 없음 · 되먹임 · 대기열이 참)이 있으면 참이 되지 않는다.
     */
    fun awaitHandled(limitMillis: Long = 3_000): Boolean {
        val deadline = System.currentTimeMillis() + limitMillis
        while (System.currentTimeMillis() < deadline) {
            if (appender.handledLines.get() == seen.count.get().toLong()) return true
            Thread.sleep(5)
        }
        return appender.handledLines.get() == seen.count.get().toLong()
    }

    override fun close() {
        loggerContext.stop()
    }
}

/** 받은 줄을 세기만 하는 appender */
class CountingAppender(loggerContext: LoggerContext) : UnsynchronizedAppenderBase<ILoggingEvent>() {
    val count = AtomicInteger()

    init {
        context = loggerContext
        start()
    }

    override fun append(event: ILoggingEvent) {
        count.incrementAndGet()
    }
}

/** 다른 스레드에서 [action] 을 부르고 [limitMillis] 까지 기다린다 — 그 안에 끝났는지 · 걸린 시간 · 밖으로 나온 예외 */
data class TimedCall(val finished: Boolean, val elapsedMillis: Long, val escaped: Throwable?)

fun callWithin(limitMillis: Long, action: () -> Unit): TimedCall {
    val escaped = AtomicReference<Throwable?>()
    val elapsed = AtomicReference<Long>()
    val worker = Thread({
        val start = System.nanoTime()
        try {
            action()
        } catch (thrown: Throwable) {
            escaped.set(thrown)
        } finally {
            elapsed.set((System.nanoTime() - start) / 1_000_000)
        }
    }, "log-call")
    worker.isDaemon = true
    worker.start()
    worker.join(limitMillis)
    return TimedCall(!worker.isAlive, elapsed.get() ?: limitMillis, escaped.get())
}

/** 열었다 닫은 포트 — 연결이 거절된다 */
fun closedPort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

/**
 * 기본 ProxySelector 를 잠시 바꾼다 — `Socket().connect` 는 연결 전에 기본 ProxySelector 에 묻는다(JDK 의 SocksSocketImpl).
 * 그래서 [onSelect] 가 불린 수 = 이 JVM 에서 시도한 소켓 연결 수이고, [onSelect] 는 연결하는 그 스레드에서 돈다.
 */
fun <T> withConnectionObserver(onSelect: (URI) -> Unit, block: (AtomicInteger) -> T): T {
    val previous = ProxySelector.getDefault()
    val selectCount = AtomicInteger()
    ProxySelector.setDefault(object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> {
            if (uri.scheme == "socket") {
                selectCount.incrementAndGet()
                onSelect(uri)
            }
            return listOf(Proxy.NO_PROXY)
        }

        override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) {}
    })
    try {
        return block(selectCount)
    } finally {
        ProxySelector.setDefault(previous)
    }
}
