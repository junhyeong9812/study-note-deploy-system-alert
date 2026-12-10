package xyz.junproject.alert.settings

import com.sun.net.httpserver.HttpServer
import org.springframework.beans.factory.config.BeanDefinitionCustomizer
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.TypeExcludeFilter
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.type.classreading.MetadataReader
import org.springframework.core.type.classreading.MetadataReaderFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import xyz.junproject.alert.AlertApplication
import xyz.junproject.alert.AlertSchedule
import xyz.junproject.alert.notify.DiscordChannel
import xyz.junproject.alert.notify.FallbackNotifier
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.function.Supplier

/*
 * A1(감시 대상의 판) 테스트의 받침 — 구현을 보지 않고 명세의 「A1 의 계약」에서 쓴다.
 * 알림 서버를 **진짜로 띄워**(스프링 앱 · 진짜 포트 · 진짜 SQLite 파일) HTTP 경로 · DB 파일 · 기존 공개 타입으로만 본다:
 *  - 같은 DB 파일로 앱 둘을 띄우면 두 자리(blue/green)다. 앱을 닫고 다시 띄우면 재시작이다.
 *  - 감시 한 바퀴 = `AlertSchedule.runRound()`(운영의 @Scheduled 입구). 자동 바퀴는 돌지 않게 1시간 뒤로 민다.
 *  - 알림은 진짜 디스코드 채널 부품이 가짜 받는 쪽([FakeWebhookReceiver])으로 보낸다 — 발송기는 그 자리에서 보내는 것으로 바꾼다(@Primary).
 *  - 감시 대상은 가짜 HTTP 서버([FakeTargets]) — 경로마다 정상 · 503 · 구성 요소 DOWN · 응답 없음을 고른다.
 *  - 주소 설정(`MONITOR_*_URL`)은 앱의 설정(스프링 Environment — 운영의 OS 환경 변수가 그 안에 든다)으로 넣는다.
 */

object RevisionMarkers {
    const val SETTINGS_SECRET = "MARKER-rev-settings-secret-Jq5w"
    const val ALERT_SECRET = "MARKER-rev-alert-secret-Ub2c"
    const val SETTINGS_HEADER = "X-Alert-Settings-Secret"
    /** 가짜 대상이 실패로 답할 때 본문의 status 글 — 대상이 답한 상태 글은 사유에 실려도 된다(계약: 지금 있는 사유의 꼴 그대로) */
    const val TARGET_BODY_STATUS = "model_missing"
    /**
     * 실패 사유가 가질 수 있는 꼴(계약 「사유에 예외의 문구를 싣지 않는다」): 지금 있는 꼴(`status <n>` 과 대상이 답한 상태 글 ·
     * 구성 요소의 이름 · 시간 제한의 고정 문구 — 기존 `HttpMonitorProbeTest` 가 고정한 것) 또는 예외로 끝난 경우의 고정 낱말.
     */
    val reasonCategory = Regex("^(status [0-9]{3}( \\([A-Za-z0-9_.\\-]+\\))?|[0-9]+초 안에 응답이 끝나지 않았다|정상이 아닌 구성 요소: [a-z0-9_.\\-]+(, [a-z0-9_.\\-]+)*|components 가 비어 있다|components 본문을 읽을 수 없다|unreachable|failed)$")
    const val STATUS_503 = "status 503 (model_missing)"
    const val COMPONENTS_REDIS = "정상이 아닌 구성 요소: redis"
    /** 예외로 끝난 확인의 사유 — 고정 낱말 둘 가운데 하나 */
    val exceptionWords = setOf("unreachable", "failed")
    /** 쓰지 않는 표식 주소(부르지 않는다) — 응답 · 기록에 이 대역이 보이면 값이 샌 것이다 */
    const val UNUSED_HOST = "203.0.113.61"
}

/** 감시 대상 노릇을 하는 가짜 HTTP 서버. 주소 설정의 값은 `http://127.0.0.1:<port>/<표식 머리>` 꼴이다. */
class FakeTargets : AutoCloseable {
    enum class Behavior { OK, DOWN, COMPONENTS_DOWN, STALL }

    private val behaviors = ConcurrentHashMap<String, Behavior>()
    val received = CopyOnWriteArrayList<String>()
    @Volatile private var release = CountDownLatch(1)

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val path = exchange.requestURI.rawPath
            received += path
            val behavior = behaviors[path] ?: Behavior.OK
            val stalledOn = release
            try {
                val (status, body) = when (behavior) {
                    Behavior.OK -> 200 to """{"status":"UP","components":{"redis":{"status":"UP"}}}"""
                    Behavior.DOWN -> 503 to """{"status":"${RevisionMarkers.TARGET_BODY_STATUS}"}"""
                    Behavior.COMPONENTS_DOWN -> 200 to """{"status":"DOWN","components":{"redis":{"status":"DOWN"},"db":{"status":"UP"}}}"""
                    Behavior.STALL -> { stalledOn.await(); 200 to "{}" }
                }
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            } catch (_: Exception) {
            } finally {
                exchange.close()
            }
        }
        executor = Executors.newCachedThreadPool { task -> Thread(task, "fake-target").apply { isDaemon = true } }
        start()
    }

    val port: Int get() = server.address.port

    /** 주소 설정 하나의 값 — 머리에 표식을 넣어 값이 어디에 새는지 찾는다 */
    fun base(head: String) = "http://127.0.0.1:$port/marker-$head"

    fun set(fullPath: String, behavior: Behavior) { behaviors[fullPath] = behavior }
    fun set(head: String, path: String, behavior: Behavior) = set("/marker-$head$path", behavior)
    fun receivedFor(head: String, path: String) = received.count { it == "/marker-$head$path" }
    fun releaseStalled() { val stalled = release; release = CountDownLatch(1); stalled.countDown() }

    override fun close() { release.countDown(); server.stop(0) }
}

/** 자리 확인(프록시의 `X-Deploy-Slot`) 노릇을 하는 가짜 — 테스트가 지금 요청을 받는 자리를 정한다 */
class FakeSlotProxy : AutoCloseable {
    @Volatile var serving: String = "blue"
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.responseHeaders.add("X-Deploy-Slot", serving)
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        executor = Executors.newCachedThreadPool { task -> Thread(task, "fake-slot").apply { isDaemon = true } }
        start()
    }
    val url: String get() = "http://127.0.0.1:${server.address.port}/slot"
    override fun close() = server.stop(0)
}

/** 아무도 듣지 않는 포트 — 연결 거절(unreachable)을 만든다 */
fun closedPort(): Int = ServerSocket(0).use { it.localPort }

/**
 * 손으로 띄운 스프링 앱에서 테스트 소스의 다른 테스트 부품(@TestConfiguration · 테스트 클래스 안의 컨트롤러)을 줍지 않게 한다 —
 * @SpringBootTest 가 해 주는 거름을 손으로 띄운 앱에도 건다.
 */
class ExcludeOtherTestComponents : TypeExcludeFilter() {
    override fun match(metadataReader: MetadataReader, metadataReaderFactory: MetadataReaderFactory): Boolean {
        val metadata = metadataReader.classMetadata
        val enclosing = metadata.enclosingClassName
        return metadataReader.annotationMetadata.hasAnnotation(TestConfiguration::class.java.name) ||
            (enclosing != null && enclosing.endsWith("Test")) || metadata.className.endsWith("Test")
    }
    override fun equals(other: Any?) = other is ExcludeOtherTestComponents
    override fun hashCode() = ExcludeOtherTestComponents::class.hashCode()
}

data class Reply(val status: Int, val text: String, val headers: Map<String, List<String>> = emptyMap()) {
    fun json(): JsonNode = ObjectMapper().readTree(text)
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

/** 띄울 앱 하나의 설정 */
data class AlertSetup(
    val dataPath: Path,
    val monitorsYaml: String,
    val variables: Map<String, String>,
    val receiver: FakeWebhookReceiver,
    val slot: String = "",
    val slotProbeUrl: String? = null,
    val extra: Map<String, String> = emptyMap(),
)

/** 진짜로 띄운 알림 서버 하나(한 자리). 받은 응답 본문은 모두 [responses] 에 남는다(새는지 전수로 본다). */
class AlertInstance private constructor(val context: ConfigurableApplicationContext) : AutoCloseable {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val mapper = ObjectMapper()
    val responses = CopyOnWriteArrayList<String>()
    val port: Int = context.environment.getProperty("local.server.port")!!.toInt()

    fun call(method: String, path: String, body: String? = null, secret: String? = RevisionMarkers.SETTINGS_SECRET,
             headerName: String = RevisionMarkers.SETTINGS_HEADER, timeout: Duration = Duration.ofSeconds(30)): Reply {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(timeout)
        secret?.let { builder.header(headerName, it) }
        if (method == "POST") {
            builder.header("Content-Type", "application/json")
            builder.POST(if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
        } else builder.GET()
        val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        responses += response.body()
        return Reply(response.statusCode(), response.body(), response.headers().map())
    }

    fun get(path: String, secret: String? = RevisionMarkers.SETTINGS_SECRET, headerName: String = RevisionMarkers.SETTINGS_HEADER) =
        call("GET", path, secret = secret, headerName = headerName)

    fun post(path: String, body: String?, secret: String? = RevisionMarkers.SETTINGS_SECRET, headerName: String = RevisionMarkers.SETTINGS_HEADER) =
        call("POST", path, body, secret, headerName)

    /** 감시 한 바퀴 — 운영의 @Scheduled 입구 그대로 */
    fun runRound() = context.getBean(AlertSchedule::class.java).runRound()
    fun runRounds(times: Int) = repeat(times) { runRound() }

    /** `GET /settings` 의 data(200 이어야 한다) */
    fun settings(): JsonNode {
        val reply = get("/settings")
        check(reply.status == 200) { "GET /settings → ${reply.status} ${reply.text}" }
        return reply.json().path("data")
    }

    fun monitorNames(): List<String> = settings().path("monitors").let { list -> (0 until list.size()).map { list.get(it).path("name").asString() } }

    /** `GET /incidents` 의 사건들(최근 것부터) — 기존 경로 · `X-Alert-Secret` */
    fun incidents(): List<JsonNode> {
        val reply = get("/incidents?limit=200", RevisionMarkers.ALERT_SECRET, "X-Alert-Secret")
        check(reply.status == 200) { "GET /incidents → ${reply.status} ${reply.text}" }
        val list = reply.json().path("data").path("incidents")
        return (0 until list.size()).map { list.get(it) }
    }

    fun incidentsOf(kind: String) = incidents().filter { it.path("kind").asString() == kind }

    /** `GET /monitors` 의 대상들 — 기존 경로 · `X-Alert-Secret` */
    fun monitorStates(): Map<String, JsonNode> {
        val reply = get("/monitors", RevisionMarkers.ALERT_SECRET, "X-Alert-Secret")
        check(reply.status == 200) { "GET /monitors → ${reply.status} ${reply.text}" }
        val list = reply.json().path("data").path("monitors")
        return (0 until list.size()).associate { list.get(it).path("name").asString() to list.get(it) }
    }

    fun postRevision(base: Any?, monitors: List<Map<String, Any?>>, requestedBy: Any? = "jun") =
        post("/settings/revisions", revisionBody(base, monitors, requestedBy))

    /** 저장된 최신 판의 번호(`GET /settings` 의 latest_revision) — 없으면 0 */
    fun latest(): Int = settings().path("latest_revision").let { if (it.isNull || it.isMissingNode) 0 else it.asInt() }

    override fun close() = context.close()

    companion object {
        private val mapper = ObjectMapper()
        private val startupLock = java.util.concurrent.locks.ReentrantLock()

        fun revisionBody(base: Any?, monitors: List<Map<String, Any?>>, requestedBy: Any? = "jun"): String =
            mapper.writeValueAsString(mapOf("requested_by" to requestedBy, "base_revision" to base, "monitors" to monitors))

        fun start(setup: AlertSetup): AlertInstance {
            val monitorsFile = Files.createTempFile("alert-revisions-monitors", ".yml")
            Files.writeString(monitorsFile, setup.monitorsYaml)
            // 명령 줄 인자로 준다 — application.yml 의 값(`alert.secret: ${ALERT_SECRET:}` · `server.port: 16000` …)보다 앞서고,
            // 주소 설정(`MONITOR_*_URL`)은 운영의 OS 환경 변수처럼 이름 그대로 설정에 든다.
            val properties = linkedMapOf(
                "server.port" to "0",
                "spring.main.banner-mode" to "off",
                "alert.secret" to RevisionMarkers.ALERT_SECRET,
                "alert.settings-secret" to RevisionMarkers.SETTINGS_SECRET,
                "alert.discord-webhook-url" to setup.receiver.url,
                "alert.slack-webhook-url" to "",
                "alert.mail-from" to "",
                "alert.mail-to" to "",
                "alert.data-path" to setup.dataPath.toString(),
                "alert.monitors-file" to monitorsFile.toUri().toString(),
                "alert.round-initial-delay-ms" to "3600000",
                "alert.round-interval-ms" to "3600000",
                "alert.slot" to setup.slot,
                "alert.slot-probe-url" to (setup.slotProbeUrl ?: ""),
            )
            properties.putAll(setup.variables)
            properties.putAll(setup.extra)
            val arguments = properties.map { (key, value) -> "--$key=$value" }.toTypedArray()
            val receiverUrl = setup.receiver.url
            // 스프링의 로깅 초기화는 한 JVM 안에서 동시에 돌면 깨진다(실측: LoggingSystemProperties 의 ConcurrentModificationException).
            // 그 단계만 한 번에 하나씩 지나게 하고, 문맥이 초기화된 뒤(빈을 만드는 단계 — 씨앗 넣기 포함)부터는 두 자리가 함께 돈다.
            startupLock.lock()
            val releaseStartup = { if (startupLock.isHeldByCurrentThread) startupLock.unlock() }
            val context = try { SpringApplicationBuilder(AlertApplication::class.java)
                .listeners(org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationContextInitializedEvent> { releaseStartup() })
                .initializers(ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                    context.beanFactory.registerSingleton("revisionTestExclude", ExcludeOtherTestComponents())
                    (context as GenericApplicationContext).registerBean(
                        "revisionTestNotifier", FallbackNotifier::class.java,
                        Supplier { FallbackNotifier(listOf(DiscordChannel(receiverUrl, ObjectMapper())), pause = {}, worker = Executor { it.run() }) },
                        BeanDefinitionCustomizer { it.isPrimary = true },
                    )
                })
                .run(*arguments)
            } finally { releaseStartup() }
            return AlertInstance(context)
        }
    }
}

/** 감시 대상 한 줄(칸 넷) */
fun monitor(name: String, variable: String = "MONITOR_ALPHA_URL", path: String = "/health", expect: String = "status"): Map<String, Any?> =
    linkedMapOf("name" to name, "address_variable" to variable, "path" to path, "expect" to expect)

/** DB 파일을 앱 밖에서 직접 연다(두 번째 연결) — 계약의 표 · 칸 이름으로만 읽는다 */
class RawDatabase(path: Path) : AutoCloseable {
    private val dataSource = SingleConnectionDataSource("jdbc:sqlite:$path", true)
    val jdbc = JdbcTemplate(dataSource).apply { execute("PRAGMA busy_timeout = 5000") }

    fun revisions(): List<Map<String, Any?>> =
        jdbc.queryForList("SELECT id, created_at, created_by, monitors, applied_at FROM settings_revision ORDER BY id")

    fun revisionCount(): Int = jdbc.queryForObject("SELECT COUNT(*) FROM settings_revision", Int::class.java)!!
    fun appliedAt(id: Int): Any? = jdbc.queryForList("SELECT applied_at FROM settings_revision WHERE id = ?", id).single()["applied_at"]
    fun stateRows(): Map<String, Map<String, Any?>> =
        jdbc.queryForList("SELECT * FROM monitor_state").associateBy { it["name"] as String }
    fun changeStatuses(): List<Pair<String, String>> =
        jdbc.queryForList("SELECT monitor, status FROM monitor_change ORDER BY id").map { it["monitor"] as String to it["status"] as String }

    /** 쓰기 잠금을 쥔다(다른 연결의 쓰기는 busy 로 기다린다). 돌려준 연결로 ROLLBACK 해 푼다. */
    fun holdWriteLock(): Connection {
        val connection = dataSource.connection
        connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
        return connection
    }

    override fun close() = dataSource.destroy()
}

/** 응답 · 기록 · 로그에서 찾을 글 — 주소 설정의 값 · 가짜 대상의 포트 · 쓰지 않는 표식 대역 · 표식 */
fun forbiddenFor(targets: FakeTargets, vararg extraPorts: Int): List<String> =
    listOf("127.0.0.1", ":${targets.port}", RevisionMarkers.UNUSED_HOST, "203.0.113.") + extraPorts.map { ":$it" }

fun nodes(array: JsonNode): List<JsonNode> = (0 until array.size()).map { array.get(it) }
fun JsonNode.textOrNull(): String? = if (isNull || isMissingNode) null else asString()
