package xyz.junproject.alert.settings

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * A1 「검사」 — 새 판(과 되돌리기)은 하나라도 틀리면 아무것도 저장하지 않고 422 `errors[]`(틀린 것 전부 · index · field · code)로 답한다.
 * 앱 하나를 띄워 두고 테스트마다 지금의 최신 판을 base 로 쓴다(거절은 상태를 바꾸지 않는다).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RevisionValidationTest {
    private lateinit var lab: RevisionLab
    private lateinit var alert: AlertInstance
    private val counter = AtomicInteger()

    @BeforeAll fun open() { lab = RevisionLab(Files.createTempDirectory("alert-revision-validation")); alert = lab.start() }
    @AfterAll fun close() = lab.close()

    /** 받아들여질 줄 하나 — 이름이 매번 달라 지금의 최신 판과 같은 목록이 되지 않는다 */
    private fun fresh() = monitor("ok-${counter.incrementAndGet()}")

    private data class Problem(val index: Int?, val field: String, val code: String)

    private fun problems(reply: Reply): List<Problem> = nodes(reply.json().path("error").path("errors")).map {
        Problem(it.path("index").let { index -> if (index.isNull || index.isMissingNode) null else index.asInt() },
            it.path("field").asString(), it.path("code").asString())
    }

    /** 422 이고, 틀린 곳(index · field)이 정확히 [expected] 이며, 아무것도 저장되지 않았다(최신 판 · 도는 판 그대로) */
    private fun assertRejected(reply: Reply, expected: Set<Pair<Int?, String>>, what: String, latestBefore: Int, revisionBefore: Int) {
        assertEquals(422, reply.status, "$what: ${reply.text}")
        val found = problems(reply)
        assertEquals(expected, found.map { it.index to it.field }.toSet(), "$what: ${reply.text}")
        found.forEach { assertTrue(Regex("^[a-z_]{1,40}$").matches(it.code), "$what: code 가 갈래 낱말이 아니다 '${it.code}'") }
        assertNothingSaved(latestBefore, revisionBefore, what)
    }

    private fun assertNothingSaved(latestBefore: Int, revisionBefore: Int, what: String) {
        val settings = alert.settings()
        assertEquals(latestBefore, settings.path("latest_revision").asInt(), "$what: 거절했는데 판이 생겼다")
        assertEquals(revisionBefore, settings.path("revision").asInt(), "$what: 거절했는데 도는 판이 바뀌었다")
        assertEquals(latestBefore, lab.db().revisionCount(), "$what: 거절했는데 표에 줄이 생겼다")
    }

    private fun assertAccepted(reply: Reply, what: String) = assertEquals(201, reply.status, "$what: ${reply.text}")

    private fun now() = alert.settings().let { it.path("latest_revision").asInt() to it.path("revision").asInt() }

    /** 한 줄의 한 칸만 바꿔 보낸다 — 앞에 받아들여질 줄을 하나 둬 index 를 본다 */
    private fun rejectOne(field: String, value: Any?, what: String = "$field=$value") {
        val (latest, revision) = now()
        val line = monitor("bad-${counter.incrementAndGet()}").toMutableMap().apply { put(field, value) }
        assertRejected(alert.postRevision(latest, listOf(fresh(), line)), setOf(1 to field), what, latest, revision)
    }

    private fun acceptOne(field: String, value: Any?) {
        val (latest, _) = now()
        val line = monitor("good-${counter.incrementAndGet()}").toMutableMap().apply { put(field, value) }
        assertAccepted(alert.postRevision(latest, listOf(fresh(), line)), "$field=$value")
    }

    // ---------------------------------------------------------------- 이름 · 개수

    @Test
    fun `이름은 소문자 · 숫자 · 하이픈 1 ~ 40자만 받는다`() {
        for (name in listOf("Alpha", "al pha", "al_pha", "", "a".repeat(41), "알파", "alpha!", "al.pha")) rejectOne("name", name)
        acceptOne("name", "a".repeat(40))
        acceptOne("name", "a-1")
    }

    @Test
    fun `목록 안에서 이름이 겹치면 거절한다`() {
        val (latest, revision) = now()
        val reply = alert.postRevision(latest, listOf(monitor("same"), fresh(), monitor("same", "MONITOR_BETA_URL")))
        assertEquals(422, reply.status, reply.text)
        val places = problems(reply).map { it.index to it.field }.toSet()
        assertTrue((2 to "name") in places, "뒤에 겹친 줄을 짚지 않았다: ${reply.text}")
        assertTrue(places.all { it == (0 to "name") || it == (2 to "name") }, "겹침 말고 다른 것을 짚었다: ${reply.text}")
        assertNothingSaved(latest, revision, "겹침")
    }

    @Test
    fun `목록은 1 ~ 40줄 - 0줄과 41줄은 거절하고 40줄은 받는다`() {
        val (latest, revision) = now()
        assertRejected(alert.postRevision(latest, emptyList()), setOf(null to "monitors"), "0줄", latest, revision)
        val base = counter.incrementAndGet()
        val fortyOne = (1..41).map { monitor("many-$base-$it") }
        assertRejected(alert.postRevision(latest, fortyOne), setOf(null to "monitors"), "41줄", latest, revision)
        assertAccepted(alert.postRevision(latest, fortyOne.take(40)), "40줄")
    }

    @Test
    fun `줄 수가 한도를 넘으면 줄마다 검사하지 않고 목록의 수에 대한 오류 하나만 낸다`() {
        val (latest, revision) = now()
        val huge = (1..5000).map { monitor("Bad Name $it", "HOME", "/a?b", "fast") }   // 줄마다 넷씩 틀렸다
        val reply = alert.postRevision(latest, huge)
        assertEquals(422, reply.status, reply.text.take(300))
        val found = problems(reply)
        assertEquals(1, found.size, "오류가 하나가 아니다: ${found.size}개 ${found.take(3)}")
        assertEquals(null to "monitors", found.single().index to found.single().field)
        assertNothingSaved(latest, revision, "5000줄")
    }

    // ---------------------------------------------------------------- 주소 설정 이름

    @Test
    fun `주소 설정은 MONITOR_ 으로 시작해 _URL 로 끝나고 이 서버에 http(s) 값이 있는 이름만 고를 수 있다`() {
        for (name in lab.notSelectable + listOf("ALERT_SECRET", "ALERT_SETTINGS_SECRET", "SLACK_WEBHOOK_URL", "MAIL_PASSWORD",
                "monitor_alpha_url", "\${MONITOR_ALPHA_URL}", "MONITOR_ALPHA_URL ", "")) {
            rejectOne("address_variable", name)
        }
        for (name in lab.selectable) acceptOne("address_variable", name)
    }

    // ---------------------------------------------------------------- 경로

    @Test
    fun `경로는 슬래시로 시작하는 허용 글자 200자까지 - 슬래시 하나도 된다`() {
        for (path in listOf("/", "/health", "/a.b_c~d-e/F9", "/" + "a".repeat(200))) acceptOne("path", path)
    }

    @Test
    fun `경로의 길이 · 점 두 개 · 이중 슬래시 · 질의 · 조각 · 퍼센트 · 골뱅이 · 달러와 중괄호 · 파이프 · 역슬래시 · 빈칸은 거절한다`() {
        val refused = listOf(
            "", "health", "/" + "a".repeat(201), "/..", "/a/../b", "//", "/a//b", "/a?b=1", "/a#b", "/a%20b", "/a@b",
            "/\${MONITOR_BETA_URL}", "/a\$b", "/a{b}", "/a|b", "/a\\b", "/a b", "/a\tb", "/a\nb", "/é", "/a<b>",
        )
        for (path in refused) rejectOne("path", path, "path='${path.replace("\n", "\\n").replace("\t", "\\t")}'")
    }

    // ---------------------------------------------------------------- 정상의 기준 · 요청한 사람

    @Test
    fun `정상의 기준은 감시 파일이 받는 값만 받는다`() {
        acceptOne("expect", "status")
        acceptOne("expect", "components")
        for (expect in listOf("STATUS", "Components", "fast", "")) rejectOne("expect", expect)
    }

    @Test
    fun `요청한 사람은 1 ~ 200자 - 비거나 200자를 넘으면 거절하고 아무것도 남기지 않는다`() {
        for (requestedBy in listOf("", "   ", "가".repeat(200) + "X")) {
            val (latest, revision) = now()
            val reply = alert.postRevision(latest, listOf(fresh()), requestedBy)
            assertEquals(422, reply.status, "'${requestedBy.take(10)}…': ${reply.text}")
            val code = reply.json().path("error").path("code").asString()
            val places = problems(reply).map { it.index to it.field }.toSet()
            assertTrue(code == "invalid_request" || places == setOf(null to "requested_by"), "요청한 사람을 짚지 않았다: ${reply.text}")
            assertNothingSaved(latest, revision, "requested_by")
        }
        val (latest, _) = now()
        assertAccepted(alert.postRevision(latest, listOf(fresh()), "가".repeat(199) + "끝"), "200자")
    }

    // ---------------------------------------------------------------- 본문의 꼴

    @Test
    fun `본문이 JSON 이 아니거나 칸이 빠지면 422 invalid_request 이고 아무것도 남기지 않는다`() {
        val (latest, revision) = now()
        val line = """{"name":"x-1","address_variable":"MONITOR_ALPHA_URL","path":"/health","expect":"status"}"""
        val bodies = listOf(
            "", "not json", "{broken", "[]", "{}", "null",
            """{"base_revision":$latest,"monitors":[$line]}""",                                   // requested_by 없음
            """{"requested_by":"jun","monitors":[$line]}""",                                       // base_revision 없음
            """{"requested_by":"jun","base_revision":"abc","monitors":[$line]}""",
            """{"requested_by":"jun","base_revision":$latest}""",                                  // monitors 없음
            """{"requested_by":"jun","base_revision":$latest,"monitors":"x"}""",
        )
        for (body in bodies) {
            val reply = alert.post("/settings/revisions", body)
            assertEquals(422, reply.status, "'$body' → ${reply.text}")
            assertEquals("invalid_request", reply.json().path("error").path("code").asString(), "'$body' → ${reply.text}")
        }
        assertNothingSaved(latest, revision, "깨진 본문")
    }

    // ---------------------------------------------------------------- 같은 목록 · 전부 · 차례

    @Test
    fun `저장된 최신 판과 같은 목록이면 422 no_change 이고 빈 판을 만들지 않는다`() {
        val (latest, revision) = now()
        val detail = alert.get("/settings/revisions/$latest")
        assertEquals(200, detail.status, detail.text)
        val same = nodes(detail.json().path("data").path("monitors")).map {
            monitor(it.path("name").asString(), it.path("address_variable").asString(), it.path("path").asString(), it.path("expect").asString())
        }
        val reply = alert.postRevision(latest, same)
        assertEquals(422, reply.status, reply.text)
        assertEquals("no_change", reply.json().path("error").path("code").asString(), reply.text)
        assertNothingSaved(latest, revision, "같은 목록")
    }

    @Test
    fun `틀린 것을 전부 index 와 field 로 짚고 맞는 줄은 짚지 않는다`() {
        val (latest, revision) = now()
        val reply = alert.postRevision(latest, listOf(
            monitor("Bad"),                                                  // 0: 이름
            fresh(),                                                         // 1: 맞음
            monitor("two-wrongs", path = "/a?b=1", expect = "fast"),         // 2: 경로 · 기준
            monitor("var-wrong", "HOME"),                                    // 3: 주소 설정
        ))
        assertRejected(reply, setOf(0 to "name", 2 to "path", 2 to "expect", 3 to "address_variable"), "여럿", latest, revision)
    }

    @Test
    fun `낡은 base 와 틀린 목록이 함께면 409 가 검사보다 먼저다`() {
        val (first, _) = now()
        assertAccepted(alert.postRevision(first, listOf(fresh())), "준비")
        val (latest, revision) = now()
        val reply = alert.postRevision(latest - 1, listOf(monitor("Bad")))
        assertEquals(409, reply.status, reply.text)
        assertEquals(latest, reply.json().path("error").path("latest_revision").asInt(), reply.text)
        assertNothingSaved(latest, revision, "409")
    }
}
