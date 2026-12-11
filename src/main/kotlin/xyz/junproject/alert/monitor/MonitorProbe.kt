package xyz.junproject.alert.monitor

import tools.jackson.databind.ObjectMapper
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.channels.UnresolvedAddressException
import java.time.Duration

/** 대상 하나를 한 번 확인한다 */
fun interface MonitorProbe {
    fun check(definition: MonitorDefinition): ProbeResult
}

/**
 * `X-Caller-Service` 를 싣지 않는 감시 대상의 이름.
 * 규약 2.1 의 서비스 목록에 없고 앞에 nginx 가 없는 대상 — 새 감시 대상을 더할 때 여기에 넣을지 본다.
 */
private val OUTSIDE_MONITORS = setOf("claude-runner", "practice-runner")

/**
 * 답을 얻지 못한 대상의 결과 — 실패로 센다. 다만 본문으로 판정하는 감시([MonitorDefinition.Expectation.UNDELIVERED_ALERTS])는
 * 판정하지 않는다(대상이 죽은 것은 그 대상의 상태 감시가 알린다 — 같은 일로 알림이 둘 나가지 않게).
 */
fun unanswered(definition: MonitorDefinition, reason: String): ProbeResult =
    if (definition.expect == MonitorDefinition.Expectation.UNDELIVERED_ALERTS) ProbeResult.notJudged(reason) else ProbeResult.failed(reason)

/** HTTP 로 확인한다 — 시간 제한을 넘기면 실패. 어떤 예외도 밖으로 내보내지 않고 실패 결과로 돌려준다. */
class HttpMonitorProbe(
    private val objectMapper: ObjectMapper,
    private val timeout: Duration = Duration.ofSeconds(5),
    /** 관측 서버의 미발송 감시의 기준 — 가장 오래된 미발송이 이만큼 묵으면 실패 */
    private val undeliveredThreshold: Duration = ObserveUndeliveredWatch.DEFAULT_THRESHOLD,
) : MonitorProbe {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

    override fun check(definition: MonitorDefinition): ProbeResult = try {
        val builder = HttpRequest.newBuilder(URI.create(definition.url)).timeout(timeout)
            .header(REQUEST_ID_HEADER, newRequestId())
        if (definition.name !in OUTSIDE_MONITORS) builder.header(CALLER_SERVICE_HEADER, CALLER_SERVICE)
        val request = builder.GET().build()
        // 본문까지 포함해 시간 제한 안에 끝나야 한다(헤더만 보내고 본문을 끄는 대상도 실패)
        val response = client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            .get(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
        when {
            response.statusCode() != 200 -> unanswered(definition, "status ${response.statusCode()}${describe(response.body())}")
            definition.expect == MonitorDefinition.Expectation.COMPONENTS -> componentsResult(response.body())
            definition.expect == MonitorDefinition.Expectation.UNDELIVERED_ALERTS -> undeliveredResult(response.body())
            else -> ProbeResult.HEALTHY
        }
    } catch (error: java.util.concurrent.TimeoutException) {
        unanswered(definition, timedOut())
    } catch (error: Exception) {
        // 예외의 문구는 싣지 않는다 — 주소를 읽지 못한 예외 · 연결 실패의 문구에는 풀어 쓴 주소(IP · 포트)가 든다
        unanswered(definition, when ((error as? java.util.concurrent.ExecutionException)?.cause ?: error) {
            is HttpConnectTimeoutException, is ConnectException, is UnknownHostException, is UnresolvedAddressException -> "unreachable"
            is HttpTimeoutException -> timedOut()
            else -> "failed"
        })
    }

    /** 관측 서버의 `/health` 본문 — JSON 으로 읽지 못하면 판정하지 않는다 */
    private fun undeliveredResult(body: String): ProbeResult = try {
        ObserveUndeliveredWatch.judge(objectMapper.readTree(body), undeliveredThreshold)
    } catch (_: Exception) { ProbeResult.notJudged("본문을 JSON 으로 읽을 수 없다") }

    private fun timedOut() = "${timeout.seconds}초 안에 응답이 끝나지 않았다"

    /** 실패 응답 본문에 status 문자열이 있으면 이유로 덧붙인다(예: llm 의 model_missing·ollama_unreachable) */
    private fun describe(body: String): String = try {
        objectMapper.readTree(body).path("status").asString("").takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
    } catch (_: Exception) { "" }

    /** `{"components": {"elasticsearch": {"status": "UP"}, ...}}` — UP 이 아닌 것을 모두 이유로 든다 */
    private fun componentsResult(body: String): ProbeResult = try {
        val components = objectMapper.readTree(body).path("components")
        val unhealthy = components.properties().filter { it.value.path("status").asString("") != "UP" }.map { it.key }
        when {
            components.isEmpty -> ProbeResult.failed("components 가 비어 있다")
            unhealthy.isEmpty() -> ProbeResult.HEALTHY
            else -> ProbeResult.failed("정상이 아닌 구성 요소: ${unhealthy.joinToString(", ")}")
        }
    } catch (_: Exception) { ProbeResult.failed("components 본문을 읽을 수 없다") }
}
