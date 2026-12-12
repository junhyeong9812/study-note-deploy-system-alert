package xyz.junproject.alert.monitor

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import xyz.junproject.alert.monitor.FakeObserveHealth.Companion.MISSING
import xyz.junproject.alert.monitor.FakeObserveHealth.Companion.healthBody
import java.time.Duration

/**
 * 명세 alert-path-watch 2절 [alert] — 관측 서버의 `/health` 본문 하나를 판정하는 규칙.
 * 기준 10분(600초) 이상이면 문제 · 미만 또는 0 이면 정상 · 칸이 없거나(옛 관측 서버) 읽을 수 없는 값이면 판정하지 않는다.
 */
class ObserveUndeliveredWatchTest {
    private val mapper = ObjectMapper()
    private val tenMinutes = Duration.ofSeconds(600)

    private fun judge(age: Any?, count: Any? = 3, failure: Any? = MISSING, threshold: Duration = tenMinutes) =
        ObserveUndeliveredWatch.judge(mapper.readTree(healthBody(age, count, failure)), threshold)

    /** 판정한 실패(문제)인가 */
    private fun ProbeResult.isProblem() = judged && !healthy

    @Test
    fun `미발송이 십 분을 넘으면 문제로 판정한다`() {
        for (age in listOf(600, 601, 7_200)) {
            val result = judge(age)
            assertTrue(result.judged, "age=$age 를 판정하지 않았다")
            assertFalse(result.healthy, "age=$age 를 정상으로 봤다")
        }
    }

    @Test
    fun `십 분 미만이면 정상이다`() {
        assertEquals(ProbeResult.HEALTHY, judge(599), "599초는 기준 미만")
        assertEquals(ProbeResult.HEALTHY, judge(0, count = 0), "미발송 0 은 정상")
        assertEquals(ProbeResult.HEALTHY, judge(1), "1초")
    }

    @Test
    fun `옛 응답에는 판정하지 않는다`() {
        val missing = judge(MISSING)
        assertFalse(missing.judged, "칸이 없는 본문(옛 관측 서버)을 판정했다: $missing")
        val noMetrics = ObserveUndeliveredWatch.judge(mapper.readTree("""{"status":"ok"}"""), tenMinutes)
        assertFalse(noMetrics.judged, "metrics 가 없는 본문을 판정했다: $noMetrics")
    }

    @Test
    fun `나이를 읽을 수 없는 값이면 판정하지 않는다`() {
        for (age in listOf<Any?>(null, "600", "abc", true, listOf(600), mapOf("seconds" to 600))) {
            val result = judge(age)
            assertFalse(result.judged, "age=$age 를 판정했다: $result")
        }
    }

    @Test
    fun `나이가 음수면 판정하지 않는다`() {
        for (age in listOf(-1, -600, -100_000)) {
            val result = judge(age)
            assertFalse(result.judged, "음수 나이(age=$age)를 판정했다(정상이나 문제로 읽었다): $result")
        }
    }

    @Test
    fun `미발송 건수가 0 이면 나이가 기준을 넘어도 정상이다`() {
        for (age in listOf(600, 7_200)) {
            assertEquals(ProbeResult.HEALTHY, judge(age, count = 0), "건수 0 · age=$age 를 문제로 봤다")
        }
    }

    @Test
    fun `미발송 건수를 읽지 못하면 나이로 판정한다`() {
        for (count in listOf<Any?>(MISSING, null, "0", -1, 0.5)) {
            assertTrue(judge(600, count = count).isProblem(), "count=$count 일 때 600초를 문제로 보지 않았다")
            assertEquals(ProbeResult.HEALTHY, judge(599, count = count), "count=$count 일 때 599초")
        }
    }

    @Test
    fun `설정한 기준이 있으면 그 기준으로 판정한다`() {
        val twoMinutes = Duration.ofSeconds(120)
        assertEquals(ProbeResult.HEALTHY, judge(119, threshold = twoMinutes))
        assertTrue(judge(120, threshold = twoMinutes).isProblem(), "기준 120초에 120초를 문제로 보지 않았다")
        assertEquals(ProbeResult.HEALTHY, judge(1_799, threshold = Duration.ofSeconds(1_800)), "기준 1800초에 1799초(600초를 넘음)를 문제로 봤다")
        assertTrue(judge(1_800, threshold = Duration.ofSeconds(1_800)).isProblem())
    }

    @Test
    fun `문제의 이유에 건수와 나이와 마지막 실패의 까닭이 값으로 실린다`() {
        val reason = judge(725, count = 32, failure = "alert server answered 401 unauthorized").reason
        assertTrue(reason.contains("32건"), "건수: $reason")
        assertTrue(reason.contains("12분 5초"), "나이(725초 = 12분 5초): $reason")
        assertTrue(reason.contains("alert server answered 401 unauthorized"), "마지막 실패의 까닭: $reason")
    }

    @Test
    fun `나이는 분과 시간으로 읽히는 글로 싣는다`() {
        assertTrue(judge(600).reason.contains("10분 0초"), judge(600).reason)
        assertTrue(judge(3_700).reason.contains("1시간 1분"), judge(3_700).reason)
        assertFalse(judge(3_700).reason.contains("3700"), "초의 수 그대로 실었다: ${judge(3_700).reason}")
    }

    @Test
    fun `건수를 읽지 못하면 알 수 없음으로 싣는다`() {
        for (count in listOf<Any?>(MISSING, null, "many", -1)) {
            val reason = judge(900, count = count).reason
            assertTrue(reason.contains("알 수 없음"), "count=$count: $reason")
            assertFalse(reason.contains("0건"), "읽지 못한 건수를 0 으로 실었다(count=$count): $reason")
        }
    }

    @Test
    fun `마지막 실패의 까닭이 없으면 그 줄을 싣지 않는다`() {
        for (failure in listOf<Any?>(MISSING, null, "", "   ", 42)) {
            val reason = judge(900, failure = failure).reason
            assertFalse(reason.contains("마지막 실패"), "failure=$failure: $reason")
            assertTrue(reason.contains("3건"), "다른 칸까지 빠졌다(failure=$failure): $reason")
        }
    }

    @Test
    fun `마지막 실패의 긴 글은 잘라 싣는다`() {
        val long = "x".repeat(150) + "TAIL-MARKER" + "y".repeat(5_000)
        val reason = judge(900, failure = long).reason
        assertTrue(reason.contains("x".repeat(150)), "앞부분이 없다: ${reason.take(300)}")
        assertFalse(reason.contains("y".repeat(1_000)), "긴 글을 자르지 않았다 — 길이 ${reason.length}")
        assertTrue(reason.length < 1_000, "이유의 길이 ${reason.length}")
        assertTrue(reason.contains("…"), "잘렸다는 표시가 없다: ${reason.takeLast(50)}")
    }

    // 12-12 — "마지막 실패"는 가장 오래된 미발송 줄의 까닭(oldest_undelivered_alert_last_failure)을 먼저,
    // 그 칸이 비었거나 없으면(옛 관측 서버) 보내기 바퀴의 까닭(last_dispatch_failure)을 싣는다. 판정에는 쓰지 않는다.

    private fun judgeWithOldestFailure(age: Any?, oldestFailure: Any?, failure: Any? = MISSING, count: Any? = 3) =
        ObserveUndeliveredWatch.judge(mapper.readTree(healthBody(age, count, failure, oldestFailure)), tenMinutes)

    @Test
    fun `알림에 가장 오래된 미발송의 실패 까닭을 싣는다`() {
        val result = judgeWithOldestFailure(900, oldestFailure = "not_configured")
        assertTrue(result.isProblem(), "준비: $result")
        assertEquals("미발송: 3건 · 가장 오래된 것: 15분 0초 전 · 마지막 실패: not_configured", result.reason)
    }

    @Test
    fun `까닭 칸이 없으면 보내기 실패의 까닭을 싣는다`() {
        for (oldestFailure in listOf<Any?>(MISSING, "", "   ", "\n\t ", null, 42, true, listOf("not_configured"), mapOf("kind" to "not_configured"))) {
            val reason = judgeWithOldestFailure(900, oldestFailure = oldestFailure, failure = "ConnectException").reason
            assertTrue(reason.endsWith(" · 마지막 실패: ConnectException"), "oldestFailure=$oldestFailure: $reason")
            assertEquals(1, Regex("마지막 실패").findAll(reason).count(), "oldestFailure=$oldestFailure: $reason")
        }
    }

    @Test
    fun `두 까닭이 다 있으면 가장 오래된 미발송의 까닭을 싣는다`() {
        val reason = judgeWithOldestFailure(900, oldestFailure = "status_401", failure = "ConnectException").reason
        assertTrue(reason.endsWith(" · 마지막 실패: status_401"), reason)
        assertFalse(reason.contains("ConnectException"), "보내기 실패의 까닭까지 실었다: $reason")
    }

    @Test
    fun `두 까닭이 다 없으면 마지막 실패 칸이 빠진다`() {
        for (oldestFailure in listOf<Any?>(MISSING, "", "  ", null)) {
            for (failure in listOf<Any?>(MISSING, "", "  ", null)) {
                val reason = judgeWithOldestFailure(900, oldestFailure = oldestFailure, failure = failure).reason
                assertEquals("미발송: 3건 · 가장 오래된 것: 15분 0초 전", reason, "oldestFailure=$oldestFailure · failure=$failure")
            }
        }
    }

    @Test
    fun `가장 오래된 미발송의 까닭은 판정을 바꾸지 않는다`() {
        for (oldestFailure in listOf<Any?>(MISSING, "", "not_configured", "x".repeat(5_000))) {
            assertEquals(ProbeResult.HEALTHY, judgeWithOldestFailure(599, oldestFailure), "599초 · oldestFailure=$oldestFailure")
            assertEquals(ProbeResult.HEALTHY, judgeWithOldestFailure(0, oldestFailure, count = 0), "미발송 0 · oldestFailure=$oldestFailure")
            assertEquals(ProbeResult.HEALTHY, judgeWithOldestFailure(900, oldestFailure, count = 0), "건수 0 · 900초 · oldestFailure=$oldestFailure")
            assertTrue(judgeWithOldestFailure(600, oldestFailure).isProblem(), "600초 · oldestFailure=$oldestFailure")
            for (age in listOf<Any?>(MISSING, -1, "600", null)) {
                val result = judgeWithOldestFailure(age, oldestFailure)
                assertFalse(result.judged, "age=$age · oldestFailure=$oldestFailure 를 판정했다: $result")
            }
        }
    }

    @Test
    fun `가장 오래된 미발송의 까닭도 공백을 한 칸으로 줄이고 긴 글은 잘라 싣는다`() {
        val spaced = judgeWithOldestFailure(900, oldestFailure = "  status\n401\t\tunauthorized  ").reason
        assertTrue(spaced.endsWith(" · 마지막 실패: status 401 unauthorized"), spaced)

        val long = "x".repeat(150) + "TAIL-MARKER" + "y".repeat(5_000)
        val reason = judgeWithOldestFailure(900, oldestFailure = long, failure = "ConnectException").reason
        val shown = reason.substringAfter("마지막 실패: ")
        assertEquals(long.take(200) + "…", shown, "200자에서 자르고 표시를 붙여야 한다 — 길이 ${shown.length}")
    }

    @Test
    fun `새 감시는 기존 감시의 주소 설정을 쓴다`() {
        assertEquals("MONITOR_OBSERVE_URL", ObserveUndeliveredWatch.ADDRESS_VARIABLE)
        val base = "http://192.0.2.10:17000"
        // 저장소의 감시 파일이 기존 observe 감시에 쓰는 주소와 같은 /health 를 본다
        val text = javaClass.getResource("/monitors.yml")!!.readText()
        val observe = MonitorsFile.parse(text) { name -> if (name == "MONITOR_OBSERVE_URL") base else "http://example.invalid" }
            .single { it.name == "observe" }
        val watch = ObserveUndeliveredWatch.definitionFor(base)!!
        assertEquals(observe.url, watch.url)
        assertEquals("observe-undelivered", watch.name)
        assertEquals(MonitorDefinition.Expectation.UNDELIVERED_ALERTS, watch.expect)
        assertEquals("$base/health", ObserveUndeliveredWatch.definitionFor("$base/")!!.url, "끝의 / 를 겹쳐 붙였다")
    }

    @Test
    fun `관측 서버의 주소 설정이 없거나 http 주소가 아니면 이 감시는 없다`() {
        for (value in listOf(null, "", "   ", "ftp://192.0.2.10/x", "192.0.2.10:17000")) {
            assertNull(ObserveUndeliveredWatch.definitionFor(value), "value=$value")
        }
    }
}
