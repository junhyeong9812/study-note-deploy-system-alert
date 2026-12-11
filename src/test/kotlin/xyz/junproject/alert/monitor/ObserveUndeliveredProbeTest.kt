package xyz.junproject.alert.monitor

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import java.net.ServerSocket
import java.time.Duration

/**
 * 명세 alert-path-watch 2절 [alert] — 진짜 HTTP 확인([HttpMonitorProbe])이 관측 서버의 답을 어떻게 판정하는가.
 * 관측 서버에 닿지 못함 · 200 이 아님 · JSON 이 아님 · 시간 초과는 이 감시로는 판정하지 않는다(관측 서버가 죽은 것은 기존 `/health` 감시의 몫).
 * 기존 감시(status · components)는 같은 경우를 지금처럼 실패로 센다.
 */
class ObserveUndeliveredProbeTest {
    private val observe = FakeObserveHealth()

    @AfterEach
    fun stop() = observe.close()

    private val probe = HttpMonitorProbe(ObjectMapper(), Duration.ofMillis(500))
    private fun watchAt(base: String) = ObserveUndeliveredWatch.definitionFor(base)!!
    private fun closedBase() = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}"

    @Test
    fun `관측 서버에 닿지 못하면 이 감시는 판정하지 않는다`() {
        val refused = probe.check(watchAt(closedBase()))
        assertFalse(refused.judged, "연결 거부를 판정했다: $refused")

        observe.status = 503
        val down = probe.check(watchAt(observe.base))
        assertFalse(down.judged, "503 을 판정했다: $down")

        observe.status = 500
        observe.body = "<html>oops</html>"
        assertFalse(probe.check(watchAt(observe.base)).judged, "500 을 판정했다")
    }

    @Test
    fun `관측 서버가 시간 안에 답하지 않으면 이 감시는 판정하지 않는다`() {
        observe.stall = true
        val started = System.nanoTime()
        val result = probe.check(watchAt(observe.base))
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(3), "시간 제한을 넘겨 기다렸다")
        assertFalse(result.judged, "시간 초과를 판정했다: $result")
    }

    @Test
    fun `200 이어도 본문이 JSON 이 아니면 판정하지 않는다`() {
        observe.body = "not json at all"
        assertFalse(probe.check(watchAt(observe.base)).judged)
        observe.body = ""
        assertFalse(probe.check(watchAt(observe.base)).judged, "빈 본문")
    }

    @Test
    fun `200 이고 옛 본문이면 판정하지 않는다`() {
        observe.answer(FakeObserveHealth.MISSING)
        assertFalse(probe.check(watchAt(observe.base)).judged)
    }

    @Test
    fun `관측 서버의 답으로 십 분 경계를 판정한다`() {
        observe.answer(599)
        assertEquals(ProbeResult.HEALTHY, probe.check(watchAt(observe.base)), "599초")
        observe.answer(600)
        val atLimit = probe.check(watchAt(observe.base))
        assertTrue(atLimit.judged && !atLimit.healthy, "600초: $atLimit")
        observe.answer(0, count = 0)
        assertEquals(ProbeResult.HEALTHY, probe.check(watchAt(observe.base)), "0")
        assertEquals(listOf("/health", "/health", "/health"), observe.paths, "관측 서버의 /health 를 불러야 한다")
    }

    @Test
    fun `확인기에 준 기준으로 판정한다`() {
        val custom = HttpMonitorProbe(ObjectMapper(), Duration.ofMillis(500), undeliveredThreshold = Duration.ofSeconds(120))
        observe.answer(119)
        assertEquals(ProbeResult.HEALTHY, custom.check(watchAt(observe.base)))
        observe.answer(120)
        assertFalse(custom.check(watchAt(observe.base)).healthy)
    }

    @Test
    fun `기존 감시는 닿지 못하면 지금처럼 실패로 센다`() {
        for (expect in listOf(MonitorDefinition.Expectation.STATUS, MonitorDefinition.Expectation.COMPONENTS)) {
            val refused = probe.check(MonitorDefinition("observe", closedBase() + "/health", expect))
            assertEquals(ProbeResult.failed("unreachable"), refused, "$expect 연결 거부")

            observe.stall = false
            observe.status = 503
            observe.body = """{"status":"down"}"""
            assertEquals(ProbeResult.failed("status 503 (down)"), probe.check(MonitorDefinition("observe", observe.base + "/health", expect)), "$expect 503")

            observe.stall = true
            val timedOut = probe.check(MonitorDefinition("observe", observe.base + "/health", expect))
            assertTrue(timedOut.judged && !timedOut.healthy, "$expect 시간 초과: $timedOut")
            observe.stall = false
        }
    }
}
