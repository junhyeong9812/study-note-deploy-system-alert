package xyz.junproject.alert.monitor

import com.sun.net.httpserver.HttpServer
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * 관측 서버의 `/health` 노릇을 하는 가짜(127.0.0.1 에서만 듣는다) — 답할 상태 코드 · 본문 · 멈춤을 테스트가 바퀴 사이에 바꾼다.
 * 어느 경로로 불러도 같은 답을 한다(기존 `observe` 감시와 미발송 감시가 같은 `/health` 를 부른다).
 */
class FakeObserveHealth : AutoCloseable {
    @Volatile var status = 200
    @Volatile var body = healthBody(age = 0, count = 0)
    /** true 면 답하지 않고 붙든다(닫을 때 풀린다) */
    @Volatile var stall = false
    val paths = CopyOnWriteArrayList<String>()
    private val release = CountDownLatch(1)

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            paths += exchange.requestURI.rawPath
            try {
                if (stall) release.await()
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            } catch (_: Exception) {
            } finally {
                exchange.close()
            }
        }
        executor = Executors.newCachedThreadPool { task -> Thread(task, "fake-observe").apply { isDaemon = true } }
        start()
    }

    /** `MONITOR_OBSERVE_URL` 에 넣을 값(끝에 `/` 없음) */
    val base: String get() = "http://127.0.0.1:${server.address.port}"

    /** 가장 오래된 미발송이 [age] 초인 새 관측 서버의 본문으로 답한다 */
    fun answer(age: Any?, count: Any? = 3, failure: Any? = MISSING, oldestFailure: Any? = MISSING) {
        status = 200
        body = healthBody(age, count, failure, oldestFailure)
    }

    override fun close() { release.countDown(); server.stop(0) }

    companion object {
        /** 칸 자체를 넣지 않는다(옛 관측 서버) */
        val MISSING: Any = object { override fun toString() = "(칸 없음)" }
        private val mapper = ObjectMapper()

        /**
         * 관측 서버의 `/health` 본문 — 기존 칸(status · undelivered_alerts · rejected_alerts · last_dispatch_failure) + 새 칸
         * (나이 · [oldestFailure] = 가장 오래된 미발송 줄의 마지막 실패 까닭 `oldest_undelivered_alert_last_failure`)
         */
        fun healthBody(age: Any? = MISSING, count: Any? = 0, failure: Any? = MISSING, oldestFailure: Any? = MISSING): String {
            val metrics = linkedMapOf<String, Any?>("status" to "ok", "rejected_alerts" to 0)
            if (count !== MISSING) metrics["undelivered_alerts"] = count
            if (failure !== MISSING) metrics["last_dispatch_failure"] = failure
            if (age !== MISSING) metrics["oldest_undelivered_alert_age_seconds"] = age
            if (oldestFailure !== MISSING) metrics["oldest_undelivered_alert_last_failure"] = oldestFailure
            return mapper.writeValueAsString(linkedMapOf("status" to "ok", "metrics" to metrics))
        }
    }
}
