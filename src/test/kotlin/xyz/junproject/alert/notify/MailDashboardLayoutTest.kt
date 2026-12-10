package xyz.junproject.alert.notify

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.alert.incident.Incident
import xyz.junproject.alert.incident.MonitorChange
import xyz.junproject.alert.monitor.MonitorState
import xyz.junproject.alert.monitor.MonitorStatus
import xyz.junproject.alert.monitor.readable
import xyz.junproject.alert.summary.DailySummary
import java.time.Duration
import java.time.Instant

/**
 * 메일의 디자인 — 시안 A(대시보드형). 명세 끝 절 「메일의 디자인 — 시안 A(대시보드형)로 확정」의 지킬 것:
 * 읽어 내지 못하면 원래 줄을 그대로 보인다(본문의 어떤 줄도 사라지지 않는다) · 지어내지 않는다(숫자 카드는 본문의 그 줄에서 온 수만) ·
 * 읽어 낸 꾸밈(상태 칩 · 굵은 지속 시간 · 심각도 배지의 낱말) · 앞의 불변식(무력화 · 바깥 것 없음 · 이미지 없음 · 글자 본문 · 제목 줄).
 *
 * 테스트가 알아보는 꼴(구현이 맞춰야 할 것):
 * - 숫자 카드 = 가장 안쪽 표 칸(td · th) 하나의 보이는 글이 "<수> <낱말>" 또는 "<낱말> <수>" (낱말: 정상 · 장애 · 확인 전 · DOWN…).
 * - 상태 칩 = 잎 요소(안에 다른 태그가 없는 요소)의 글이 정확히 "정상" · "장애" · "확인 전". 대상 줄의 칩은 그 대상 이름 뒤 · 다음 대상 이름 앞에 있다.
 * - 심각도 배지 = 잎 요소의 글이 "장애" · "경고" · "알림"(앞에 기호 한 글자는 있어도 된다 — `✕ 장애`).
 * - 지속 시간의 굵음 = 그 글을 바로 담은 요소가 b · strong · font-weight 600 이상.
 */
class MailDashboardLayoutTest {
    private val sender = MimeRecordingMailSender()
    private val channel = MailChannel(sender, PrettyMarkers.MAIL_FROM, PrettyMarkers.MAIL_TO)
    private val now = Instant.parse("2026-12-10T00:00:00Z")

    private fun send(notification: Notification): String {
        sender.mimeMessages.clear(); sender.simpleMessages.clear()
        channel.send(notification)
        assertEquals(0, sender.simpleMessages.size, "HTML 없이 글자로만 보냈다: ${notification.title}")
        val read = ReadMail(sender.mimeMessages.single())
        assertEquals(notification.asText(), read.text, "글자 본문이 asText 와 다르다: ${notification.title}")
        return read.html
    }

    // ---------- 알림 일곱 가지의 실제 꼴(main 의 문자열 틀 · DailySummary.compose) ----------

    private fun dailySummary(): Notification = DailySummary.compose(
        linkedMapOf(
            "front" to MonitorState(MonitorStatus.UP),
            "backend" to MonitorState(MonitorStatus.DOWN, 3, now.minus(Duration.ofMinutes(25)), now.minus(Duration.ofMinutes(25)), "status 502"),
            "llm" to MonitorState(MonitorStatus.UP),
            "observe" to MonitorState(MonitorStatus.UNKNOWN),
        ),
        listOf(
            MonitorChange(now.minus(Duration.ofMinutes(25)), "backend", MonitorStatus.DOWN, null),
            MonitorChange(now.minus(Duration.ofHours(3)), "llm", MonitorStatus.DOWN, null),
            MonitorChange(now.minus(Duration.ofHours(3)).plusSeconds(200), "llm", MonitorStatus.UP, 200),
        ),
        listOf(Incident(now.minus(Duration.ofHours(2)), "event", "deploy", "[ci-cd] 배포 실패", "", "discord")),
        0, now,
    )

    private fun kinds(): Map<String, Notification> = linkedMapOf(
        "monitor_down" to Notification("응답 없음: backend", "status 502", Notification.Severity.CRITICAL),
        "monitor_down 묶음" to Notification("응답 없음: 대상 3개",
            "- front: status 502\n- backend: 5초 안에 응답이 끝나지 않았다\n- observe: 정상이 아닌 구성 요소: elasticsearch, redis", Notification.Severity.CRITICAL),
        "monitor_up" to Notification("복구: llm", "끊긴 시간 ${readable(Duration.ofSeconds(185))}", Notification.Severity.INFO),
        "monitor_still_down" to Notification("아직 응답 없음: backend (${readable(Duration.ofMinutes(30))}째)", "status 502", Notification.Severity.CRITICAL),
        "event" to Notification("[ci-cd] 배포 실패", "단계: 이미지 빌드\n커밋: 1a2b3c4\n이미지를 올리지 못했다 — 직전 판이 그대로 돈다.", Notification.Severity.WARNING),
        "test_send" to Notification("시험 알림", "알림 설정 화면에서 보낸 시험입니다 — 장애가 아닙니다.\n보낸 사람: jun\n시각: 2026-12-10 09:00:00 (KST)", Notification.Severity.INFO),
        "daily_summary" to dailySummary(),
    )

    // ---------- 1. 본문의 어떤 줄도 사라지지 않는다 ----------

    private val states = listOf("정상", "장애", "확인 전")
    private fun withoutMarker(line: String) = line.removePrefix("- ").removePrefix("* ")

    /** 줄의 낱말 — 목록 표시와 나눔 기호(빈칸 · `:` · `,` · `—` · `·` · 괄호)를 뺀 것 */
    private fun words(line: String) = withoutMarker(line).split(Regex("[\\s:,—·()]+")).filter { it.isNotBlank() }

    private val countLine = Regex("^대상 \\d+개: 정상 \\d+, 장애 \\d+, 확인 전 \\d+$")

    /** 낱말들이 그 차례로 이어져 있는가 — 사이에는 나눔 기호(빈칸 · `:` · `,` · `—` · `·` · 괄호)만 */
    private fun inOrder(tokens: List<String>, visible: String): Boolean =
        tokens.isEmpty() || Regex(tokens.joinToString("[\\s:,—·()]*") { Regex.escape(it) }).containsMatchIn(visible)

    /**
     * 줄 하나가 보이는 글에 있는가.
     * - 카드로 쓴 첫 `대상 N개:` 줄 · 복구의 `끊긴 시간 …` 줄: 낱말이 모두 있다(카드로 차례가 바뀌어도 된다).
     * - 읽어 낼 수 있는 대상 줄(`- 이름: 정상|장애|확인 전…`): 머리의 상태 낱말(칩으로 옮겨 간다)을 뺀 낱말이 그 차례로 이어져 있다.
     * - 둘째 이후의 `대상 N개:` 줄: 낱말이 모두 그 차례로 이어져 있다(원래 글 그대로 남는다).
     * - 그 밖의 `이름: 값` 줄: 이름과 값이 각각 그대로 있다(읽어 내지 못한 줄은 원래 글 그대로).
     * - 콜론이 없는 줄: 줄 전체가 그대로 있다.
     * 같은 낱말이 다른 자리(카드 · 다른 줄)에 있어도 그 줄이 사라지면 잡는다 — 낱말 하나씩이 아니라 이어진 차례로 찾는다.
     */
    private fun lineProblems(line: String, visible: String, cardLine: Boolean = false): List<String> {
        if (line.isBlank()) return emptyList()
        val bare = withoutMarker(line)
        val value = bare.substringAfter(": ", "")
        // 상태 낱말은 값의 머리에 홀로(뒤가 끝이거나 빈칸) — '정상이 아닌 …' 은 상태가 아니다
        val stateOf = { text: String -> states.firstOrNull { text == it || text.startsWith("$it ") } }
        val readableTarget = line.startsWith("- ") && bare.contains(": ") && stateOf(value) != null
        return when {
            cardLine || line.startsWith("끊긴 시간 ") -> words(line).filter { !visible.contains(it) }.map { "'$line' 의 낱말 '$it'" }
            readableTarget -> {
                val state = stateOf(value)!!
                val tokens = words(bare.substringBefore(": ")) + words(value.removePrefix(state))
                if (inOrder(tokens, visible)) emptyList() else listOf("'$line' 의 낱말 $tokens 이 차례로 이어져 있지 않다")
            }
            countLine.matches(line) -> if (inOrder(words(line), visible)) emptyList() else listOf("'$line' 의 낱말이 차례로 이어져 있지 않다")
            bare.contains(": ") -> listOf(bare.substringBefore(": "), value).map { it.trim() }
                .filter { it.isNotEmpty() && !visible.contains(HtmlLook.collapse(it)) }.map { "'$line' 의 '$it'" }
            else -> if (visible.contains(HtmlLook.collapse(bare))) emptyList() else listOf("'$line' 전체")
        }
    }

    private fun assertNoLineLost(label: String, notification: Notification, html: String) {
        val visible = HtmlLook.visibleText(html)
        assertTrue(visible.contains(HtmlLook.collapse(notification.title.removePrefix("[ci-cd] "))), "$label: 제목이 없다")
        val lines = notification.body.lines()
        val firstCount = lines.indexOfFirst { countLine.matches(it) }
        val lost = lines.withIndex().flatMap { (index, line) -> lineProblems(line, visible, cardLine = index == firstCount) }
        assertEquals(emptyList<String>(), lost, "$label: 본문의 글이 사라졌다 — 보이는 글: $visible")
    }

    @Test
    fun `알림 일곱 가지의 실제 꼴에서 본문의 모든 줄의 글이 보이는 글에 있다`() {
        for ((label, notification) in kinds()) assertNoLineLost(label, notification, send(notification))
    }

    private val perturbedSummary = Notification("하루 요약 — 장애 2개", listOf(
        "대상 4개: 장애 1, 정상 3",                                       // 차례가 다른 대상 수 줄 — 못 읽는다
        "- svc-maint: 점검 중 — 배포 창 열림",                             // 모르는 상태 낱말
        "- svc-nodur: 장애 — status 503",                                 // …째 가 없는 장애 줄
        "- " + "아주긴대상이름".repeat(10) + ": 정상",                     // 아주 긴 이름
        "- svc-empty: ",                                                  // 빈 값
        "* svc-star: 정상",                                               // 목록 표시가 * 인 줄
        "url: http://x:8080/a/b",                                         // 콜론이 여럿인 줄
        "지난 24시간: 복구 1회, 접수한 사건 0건(반복이라 발송 안 함 0건)",  // DOWN n회 가 없다
        "끝내 못 보낸 알림 0건",
    ).joinToString("\n"), Notification.Severity.WARNING)

    @Test
    fun `문구를 조금씩 바꾼 본문에서도 어느 줄의 글도 사라지지 않는다`() {
        val cases = listOf(
            perturbedSummary,
            Notification("하루 요약 — 모두 정상", "대상 3개: 정상 여럿, 장애 0, 확인 전 0\n- svc-a: 정상\n지난 24시간: DOWN 0회, 복구 0회", Notification.Severity.INFO),
            Notification("하루 요약 — 모두 정상", "오늘은 기록을 읽지 못했다 — 횟수 · 시간 · 발송 실패 수를 알 수 없다", Notification.Severity.INFO),
            Notification("하루 요약 — 모두 정상", "", Notification.Severity.INFO),
            Notification("응답 없음: 대상 2개", "- svc-p: 점검 중\n- svc-q: 장애 12분 0초째 — status 500 · 또 다른 설명", Notification.Severity.CRITICAL),
        )
        for (notification in cases) assertNoLineLost(notification.title + " / " + notification.body.take(20), notification, send(notification))
    }

    // ---------- 2. 지어내지 않는다 ----------

    private val countLabels = listOf("정상", "장애", "확인 전")

    /** 숫자 카드 — 가장 안쪽 칸의 글이 "<수> <낱말>" 또는 "<낱말> <수>" */
    private fun cards(html: String): Map<String, String> {
        val found = linkedMapOf<String, String>()
        val label = "(정상|장애|확인 전|DOWN.*?)"
        for (cell in HtmlLook.cells(html)) {
            val numberFirst = Regex("^(\\d+) $label$").matchEntire(cell)
            val labelFirst = Regex("^$label (\\d+)$").matchEntire(cell)
            when {
                numberFirst != null -> found[key(numberFirst.groupValues[2])] = numberFirst.groupValues[1]
                labelFirst != null -> found[key(labelFirst.groupValues[1])] = labelFirst.groupValues[2]
            }
        }
        return found
    }

    private fun key(label: String) = if (label.startsWith("DOWN")) "DOWN" else label.trim()

    private fun expectedCards(body: String): Map<String, String> {
        val expected = linkedMapOf<String, String>()
        body.lines().firstNotNullOfOrNull { Regex("^대상 \\d+개: 정상 (\\d+), 장애 (\\d+), 확인 전 (\\d+)$").matchEntire(it) }?.let {
            expected["정상"] = it.groupValues[1]; expected["장애"] = it.groupValues[2]; expected["확인 전"] = it.groupValues[3]
        }
        body.lines().firstOrNull { it.startsWith("지난 24시간:") }?.let { line ->
            Regex("DOWN (\\d+)회").find(line)?.let { expected["DOWN"] = it.groupValues[1] }
        }
        return expected
    }

    private fun summaryBody(up: Int, down: Int, unknown: Int, downs: Int) = buildList {
        add("대상 ${up + down + unknown}개: 정상 $up, 장애 $down, 확인 전 $unknown")
        repeat(up) { add("- up-$it: 정상") }
        repeat(down) { add("- down-$it: 장애 ${it + 3}분 0초째 — status 502 · 24시간 DOWN 1회, 합계 ${it + 3}분 0초") }
        repeat(unknown) { add("- unknown-$it: 확인 전") }
        add("지난 24시간: DOWN ${downs}회, 복구 ${downs - down}회, 접수한 사건 0건(반복이라 발송 안 함 0건)")
        add("끝내 못 보낸 알림 0건")
        add("지금 보관 중인 미발송 알림 0건")
    }.joinToString("\n")

    @Test
    fun `하루 요약의 숫자 카드는 본문의 그 줄의 수와 같다 - 2 1 1 2 와 5 0 3 7`() {
        val real = dailySummary()
        val realExpected = expectedCards(real.body)
        assertEquals(4, realExpected.size, "준비: 실제 하루 요약에서 대상 수 줄과 DOWN 수를 읽지 못했다: ${real.body}")
        assertEquals(realExpected, cards(send(real)), "실제 하루 요약의 카드가 본문의 수와 다르다")

        for ((up, down, unknown, downs) in listOf(listOf(2, 1, 1, 2), listOf(5, 0, 3, 7))) {
            val body = summaryBody(up, down, unknown, downs)
            val expected = mapOf("정상" to "$up", "장애" to "$down", "확인 전" to "$unknown", "DOWN" to "$downs")
            assertEquals(expected, cards(send(Notification("하루 요약 — 장애 ${down}개", body, Notification.Severity.WARNING))), "카드가 본문의 수($expected)와 다르다")
        }
    }

    @Test
    fun `대상 수 줄을 못 읽으면 그 수의 카드가 없고 DOWN 수가 없으면 DOWN 카드가 없다`() {
        val html = send(perturbedSummary)
        val cards = cards(html)
        assertEquals(emptyList<String>(), cards.keys.filter { it in countLabels }, "못 읽은 대상 수 줄로 카드를 지어냈다: $cards")
        assertFalse(cards.containsKey("DOWN"), "본문에 DOWN 수가 없는데 DOWN 카드가 있다: $cards")
        val visible = HtmlLook.visibleText(html)
        assertFalse(visible.contains("확인 전"), "본문에 '확인 전'이 없는데 보이는 글에 있다(지어낸 카드 · 칩)")
        assertFalse(visible.contains("DOWN"), "본문에 'DOWN'이 없는데 보이는 글에 있다")
        for (invented in listOf("%", "가동률", "가동")) assertFalse(visible.contains(invented), "본문에 없는 '$invented' 가 있다")

        val notNumbers = send(Notification("하루 요약 — 모두 정상", "대상 3개: 정상 여럿, 장애 0, 확인 전 0\n- svc-a: 정상", Notification.Severity.INFO))
        assertEquals(emptyList<String>(), cards(notNumbers).keys.filter { it in countLabels }, "수가 아닌 대상 수 줄로 카드를 지어냈다")
        assertEquals(emptyMap<String, String>(), cards(send(Notification("하루 요약 — 모두 정상", "", Notification.Severity.INFO))), "빈 본문에 카드가 있다")
    }

    @Test
    fun `하루 요약이 아닌 알림에는 숫자 카드가 없고 복구의 끊긴 시간은 본문의 값 그대로다`() {
        for ((label, notification) in kinds().filterKeys { it != "daily_summary" }) {
            val html = send(notification)
            assertEquals(emptyMap<String, String>(), cards(html), "$label: 하루 요약이 아닌데 숫자 카드가 있다")
            if (label == "monitor_up") {
                val value = notification.body.removePrefix("끊긴 시간 ")
                val shown = HtmlLook.cells(html).filter { it.contains("끊긴 시간") }
                    .map { it.replace("끊긴 시간", "").trim() }.filter { it.isNotEmpty() }
                assertTrue(shown.all { it == value }, "끊긴 시간 카드의 값이 본문($value)과 다르다: $shown")
            }
        }
    }

    // ---------- 3. 읽어 낸 꾸밈 ----------

    /** 대상 이름마다 그 이름 뒤 · 다음 대상 이름 앞에 있는 상태 칩(잎 요소의 글이 정확히 정상 · 장애 · 확인 전) */
    private fun chipsByTarget(html: String, names: List<String>): Map<String, List<String>> {
        val positions = mutableListOf<Int>()
        var from = 0
        for (name in names) {
            val at = html.indexOf(name.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"), from)
            assertTrue(at >= 0, "대상 이름 '$name' 이 HTML 에 차례대로 없다")
            positions += at; from = at + name.length
        }
        val chips = HtmlLook.leaves(html).filter { it.text in states }
        return names.indices.associate { index ->
            val end = positions.getOrElse(index + 1) { html.length }
            names[index] to chips.filter { it.at > positions[index] && it.at < end }.map { it.text }
        }
    }

    @Test
    fun `하루 요약에서 대상마다 상태 칩의 낱말이 그 줄의 상태와 같다`() {
        for (body in listOf(summaryBody(2, 1, 1, 2), dailySummary().body)) {
            val targetLines = body.lines().filter { it.startsWith("- ") }
            val names = targetLines.map { it.removePrefix("- ").substringBefore(": ") }
            val chips = chipsByTarget(send(Notification("하루 요약 — 장애 1개", body, Notification.Severity.WARNING)), names)
            for (line in targetLines) {
                val name = line.removePrefix("- ").substringBefore(": ")
                val state = states.first { line.substringAfter(": ").startsWith(it) }
                assertEquals(listOf(state), chips[name], "'$line' 의 칩이 '$state' 하나가 아니다")
            }
        }
    }

    @Test
    fun `장애 묶음에서는 대상마다 장애 칩이 붙고 다른 상태 칩은 붙지 않는다`() {
        val notification = kinds().getValue("monitor_down 묶음")
        val names = listOf("front", "backend", "observe")
        val chips = chipsByTarget(send(notification), names)
        for (name in names) assertEquals(listOf("장애"), chips[name], "'$name' 의 칩이 '장애' 하나가 아니다(사유의 '정상이 아닌' 같은 낱말로 칩을 만들면 안 된다)")
    }

    @Test
    fun `읽지 못한 상태의 줄에는 칩을 붙이지 않고 지속 시간이 없는 장애 줄에는 다른 상태 칩이 붙지 않는다`() {
        val chips = chipsByTarget(send(perturbedSummary), listOf("svc-maint", "svc-nodur", "아주긴대상이름".repeat(10), "svc-empty"))
        assertEquals(emptyList<String>(), chips["svc-maint"], "모르는 상태('점검 중')에 칩을 지어냈다")
        assertTrue(chips.getValue("svc-nodur").all { it == "장애" }, "'장애 — …' 줄에 다른 칩: ${chips["svc-nodur"]}")
        assertEquals(listOf("정상"), chips["아주긴대상이름".repeat(10)], "긴 이름의 정상 줄의 칩")
        assertEquals(emptyList<String>(), chips["svc-empty"], "빈 값에 칩을 지어냈다")
    }

    @Test
    fun `장애 지속 시간은 굵게 그려진다`() {
        val html = send(Notification("하루 요약 — 장애 1개", summaryBody(1, 1, 0, 1), Notification.Severity.WARNING))
        assertTrue(HtmlLook.isBold(html, "3분 0초째"), "지속 시간 '3분 0초째' 가 굵은 요소에 바로 담기지 않았다")
        assertTrue(HtmlLook.isBold(send(dailySummary()), "25분 0초째"), "실제 하루 요약의 '25분 0초째' 가 굵지 않다")
    }

    @Test
    fun `심각도 배지의 낱말이 심각도와 같다 - 색만으로 말하지 않는다`() {
        val badge = Regex("^(?:\\S\\s?)?(장애|경고|알림)$")
        for ((severity, word) in listOf(Notification.Severity.CRITICAL to "장애", Notification.Severity.WARNING to "경고", Notification.Severity.INFO to "알림")) {
            val words = HtmlLook.leaves(send(Notification("응답 없음: svc", "status 503", severity)))
                .mapNotNull { badge.matchEntire(it.text)?.groupValues?.get(1) }.toSet()
            assertEquals(setOf(word), words, "$severity 의 배지 낱말")
        }
    }

    // ---------- 4. 앞의 불변식이 새 자리에서도 ----------

    @Test
    fun `읽어 낸 조각마다 무력화된다 - 대상 이름 상태 사유 제목 출처`() {
        val hostileName = "<script>alert(1)</script>"
        val cases = listOf(
            Notification("하루 요약 — 장애 1개 \"<b>\" & 끝", listOf(
                "대상 3개: 정상 1, 장애 1, 확인 전 1",
                "- $hostileName: 정상<img src=x onerror=alert(1)>",
                "- svc-\"q\"&: 장애 5분 0초째 — <img src=x onerror=alert(2)> · 24시간 DOWN 1회, 합계 5분 0초",
                "- svc-u: 확인 전 \"<i>\"",
                "지난 24시간: DOWN 1회, 복구 0회, 접수한 사건 0건(반복이라 발송 안 함 0건)",
            ).joinToString("\n"), Notification.Severity.WARNING),
            Notification("응답 없음: 대상 2개", "- $hostileName: status 502 & \"x\"\n- svc-b: <img src=x onerror=alert(3)>", Notification.Severity.CRITICAL),
            Notification("[<b onmouseover=alert(4)>ci</b> & \"x\"] 배포 실패", "단계: <img src=x onerror=alert(5)>\n이미지를 <script>alert(6)</script> 올리지 못했다 & \"끝\"", Notification.Severity.WARNING),
            Notification("복구: $hostileName", "끊긴 시간 3분 0초", Notification.Severity.INFO),
        )
        for (notification in cases) {
            val html = send(notification)
            val tags = HtmlLook.tags(html)
            for (forbidden in listOf("alert(", "onerror", "onmouseover", "<script", "javascript:")) {
                assertEquals(emptyList<String>(), tags.filter { it.contains(forbidden, ignoreCase = true) }, "${notification.title}: '$forbidden' 가 태그 · 속성이 됐다")
            }
            assertFalse(Regex("(?i)<img\\b").containsMatchIn(html), "${notification.title}: <img 가 있다")
            assertEquals(emptyList<String>(), HtmlLook.bareAmpersands(html), "${notification.title}: 날 & 가 있다")
            val visible = HtmlLook.visibleText(html)
            for (piece in listOf(hostileName, "<img src=x onerror=alert(1)>", "<img src=x onerror=alert(2)>", "<img src=x onerror=alert(3)>",
                    "<b onmouseover=alert(4)>ci</b> & \"x\"", "<img src=x onerror=alert(5)>", "<script>alert(6)</script>", "svc-\"q\"&", "\"<i>\"")) {
                val inSource = notification.title.contains(piece) || notification.body.contains(piece)
                if (inSource) assertTrue(visible.contains(piece), "${notification.title}: '$piece' 가 글자로 남지 않았다 — $visible")
            }
        }
    }

    @Test
    fun `일곱 가지 모두 바깥 것을 부르지 않고 이미지가 없으며 조건부 주석 안에도 주소 스타일 스크립트가 없다`() {
        for ((label, notification) in kinds()) {
            val html = send(notification)
            assertEquals(emptyList<String>(), HtmlLook.externalReferences(html), "$label: 바깥 것을 부른다")
            assertFalse(Regex("(?i)<img\\b").containsMatchIn(html), "$label: <img 가 있다")
            for (comment in HtmlLook.conditionalComments(html)) {
                for (forbidden in listOf("http:", "https:", "//", "<style", "<script", "<link", "url(", "@import")) {
                    assertFalse(comment.contains(forbidden, ignoreCase = true), "$label: 조건부 주석 안에 '$forbidden': $comment")
                }
            }
            val subject = sender.mimeMessages.single().subject
            val marker = when (notification.severity) {
                Notification.Severity.CRITICAL -> "[장애]"; Notification.Severity.WARNING -> "[경고]"; Notification.Severity.INFO -> "[알림]"
            }
            assertEquals("$marker ${notification.title}".take(200), subject, "$label: 제목 줄이 지금과 다르다")
        }
    }

    // ---------- 5. 더한 계약: 감시의 꾸밈은 스스로 만든 알림에만 · 줄 수 · 방향 · 0 의 색 · 빈 곳 ----------

    private fun stateLeaves(html: String) = HtmlLook.leaves(html).filter { it.text in states }.map { it.text }

    private val lookalikeBody = "대상 3개: 정상 3, 장애 0, 확인 전 0\n- api: 정상\n- db: 장애 5분 0초째 — 점검"

    @Test
    fun `다른 서버가 보낸 사건의 본문은 감시 요약 꼴이어도 카드 칩 굵은 지속 시간 없이 글 그대로 그린다`() {
        val event = Notification("[ci-cd] 배포 결과", lookalikeBody, Notification.Severity.WARNING)
        val html = send(event)
        assertEquals(emptyMap<String, String>(), cards(html), "사건 본문으로 숫자 카드를 그렸다")
        val chips = stateLeaves(html)
        assertFalse(chips.contains("장애") || chips.contains("확인 전"), "사건 본문에 상태 칩이 있다: $chips")
        assertTrue(chips.count { it == "정상" } <= 1, "사건 본문에 정상 칩이 있다(값 칸 하나 밖에): $chips")
        assertFalse(HtmlLook.isBold(html, "5분 0초째"), "사건 본문의 지속 시간을 굵게 그렸다")
        val visible = HtmlLook.visibleText(html)
        for (piece in listOf("대상 3개", "정상 3, 장애 0, 확인 전 0", "장애 5분 0초째 — 점검")) assertTrue(visible.contains(piece), "'$piece' 가 원래 글 그대로 없다")
        assertTrue(HtmlLook.sameRow(html, "api", "정상"), "'- api: 정상' 이 이름 · 값 줄이 아니다")
        assertTrue(HtmlLook.leaves(html).any { it.text == "ci-cd" }, "출처 칩(ci-cd)이 없다")
    }

    @Test
    fun `출처가 붙은 장애 묶음과 복구 제목에도 카드와 칩을 그리지 않는다`() {
        val group = send(Notification("[x] 응답 없음: 대상 3개", "- svc-a: status 502\n- svc-b: timeout\n- svc-c: 정상이 아님", Notification.Severity.CRITICAL))
        assertEquals(emptyList<String>(), stateLeaves(group), "출처가 붙은 장애 묶음에 상태 칩이 있다")
        assertEquals(emptyMap<String, String>(), cards(group))
        val recovered = send(Notification("[x] 복구: llm", "끊긴 시간 5분", Notification.Severity.INFO))
        val cells = HtmlLook.cells(recovered)
        assertFalse(cells.any { Regex("^(llm 복구|복구 llm|5분 끊긴 시간|끊긴 시간 5분 복구)$").matches(it) }, "출처가 붙은 복구에 복구 카드가 있다: $cells")
        assertTrue(HtmlLook.visibleText(recovered).contains("끊긴 시간 5분"), "'끊긴 시간 5분' 이 원래 글 그대로 없다")
        assertEquals(emptyMap<String, String>(), cards(recovered))
    }

    @Test
    fun `감시가 만든 같은 꼴의 본문은 꾸며진다 - 대조`() {
        val html = send(Notification("하루 요약 — 장애 1개", lookalikeBody, Notification.Severity.WARNING))
        assertEquals(mapOf("정상" to "3", "장애" to "0", "확인 전" to "0"), cards(html))
        assertEquals(mapOf("api" to listOf("정상"), "db" to listOf("장애")), chipsByTarget(html, listOf("api", "db")))
        assertTrue(HtmlLook.isBold(html, "5분 0초째"))
    }

    @Test
    fun `대상 수 줄이 둘이면 카드는 첫 줄의 수이고 둘째 줄의 글은 차례대로 남는다`() {
        val body = listOf("대상 4개: 정상 2, 장애 1, 확인 전 1", "- svc-a: 정상", "- svc-b: 정상", "- svc-c: 장애 4분 0초째 — status 502", "- svc-d: 확인 전",
            "대상 7개: 정상 1, 장애 6, 확인 전 0", "끝내 못 보낸 알림 0건").joinToString("\n")
        val notification = Notification("하루 요약 — 장애 1개", body, Notification.Severity.WARNING)
        val html = send(notification)
        assertEquals(mapOf("정상" to "2", "장애" to "1", "확인 전" to "1"), cards(html), "카드가 첫 대상 수 줄의 수가 아니다")
        assertTrue(inOrder(listOf("대상", "7개", "정상", "1", "장애", "6", "확인", "전", "0"), HtmlLook.visibleText(html)),
            "둘째 대상 수 줄의 글이 차례대로 남지 않았다 — ${HtmlLook.visibleText(html)}")
        assertNoLineLost("대상 수 줄 둘", notification, html)
    }

    @Test
    fun `장애 묶음의 대상 줄 수가 제목의 수와 다르면 장애 칩 없이 원래 줄로 그린다`() {
        val notification = Notification("응답 없음: 대상 2개", "- a: status 503 (bad\n- x: 정상)\n- b: status 502", Notification.Severity.CRITICAL)
        val html = send(notification)
        assertEquals(emptyList<String>(), stateLeaves(html), "제목의 수(2)와 줄 수(3)가 다른데 상태 칩을 그렸다")
        assertNoLineLost("줄 수가 다른 장애 묶음", notification, html)
        val matching = send(Notification("응답 없음: 대상 3개", "- svc-a: status 503 (bad\n- svc-x: 정상)\n- svc-b: status 502", Notification.Severity.CRITICAL))
        assertEquals(mapOf("svc-a" to listOf("장애"), "svc-x" to listOf("장애"), "svc-b" to listOf("장애")),
            chipsByTarget(matching, listOf("svc-a", "svc-x", "svc-b")), "수가 같으면 줄마다 장애 칩 — 대조")
    }

    /** 이름을 가둔 요소의 글 — `<bdi>` 이거나 dir 속성이 있는 요소(안의 글은 엔티티를 풀어 본다) */
    private fun isolatedTexts(html: String): List<String> {
        val bdi = Regex("(?is)<bdi\\b[^>]*>(.*?)</bdi\\s*>").findAll(html).map { it.groupValues[1] }
        val dir = Regex("(?is)<([a-z][a-z0-9]*)\\b[^>]*\\bdir\\s*=\\s*[\"']?(?:ltr|rtl|auto)[\"']?[^>]*>(.*?)</\\1\\s*>").findAll(html).map { it.groupValues[2] }
        return (bdi + dir).map { HtmlLook.collapse(HtmlLook.unescape(it.replace(Regex("<[^>]*>"), ""))) }.toList()
    }

    @Test
    fun `대상 이름에 방향 바꾸기 글자가 있으면 그 이름은 방향을 가둔 요소 안에 있다`() {
        val name = "svc\u202Eevil"
        for (notification in listOf(
            Notification("하루 요약 — 모두 정상", "대상 2개: 정상 2, 장애 0, 확인 전 0\n- $name: 정상\n- svc-b: 정상", Notification.Severity.INFO),
            Notification("응답 없음: 대상 2개", "- $name: status 502\n- svc-b: timeout", Notification.Severity.CRITICAL),
        )) {
            val isolated = isolatedTexts(send(notification))
            assertTrue(isolated.any { it == name }, "${notification.title}: 이름 '$name' 이 <bdi> · dir 요소에 홀로 갇혀 있지 않다: $isolated")
        }
    }

    /** 숫자 카드 칸에서 수를 그린 요소의 색 — 수를 바로 담은 요소의 style color, 없으면 칸의 style color */
    private fun cardNumberColor(html: String, number: String, label: String): String? {
        val colorOf = { tag: String -> Regex("(?i)(?<![-\\w])color\\s*:\\s*([^;\"']+)").find(tag)?.groupValues?.get(1)?.trim()?.lowercase() }
        val cell = Regex("(?is)<t([dh])\\b([^>]*)>((?:(?!<t[dh]\\b|<table\\b).)*?)</t\\1\\s*>").findAll(html).firstOrNull { match ->
            val text = HtmlLook.collapse(HtmlLook.unescape(match.groupValues[3].replace(Regex("<[^>]*>"), " ")))
            text == "$number $label" || text == "$label $number"
        } ?: return null
        val leaf = HtmlLook.leaves(cell.groupValues[3]).firstOrNull { it.text == number }
        return leaf?.let { colorOf(it.openTag) } ?: colorOf(cell.groupValues[2])
    }

    @Test
    fun `숫자 카드의 수가 0 이면 0 이 아닐 때와 다른 흐린 색이다`() {
        val zeroDown = send(Notification("하루 요약 — 모두 정상", summaryBody(1, 0, 0, 1), Notification.Severity.INFO))      // 정상 1 · 장애 0 · 확인 전 0
        val zeroUp = send(Notification("하루 요약 — 장애 1개", summaryBody(0, 1, 1, 1), Notification.Severity.WARNING))     // 정상 0 · 장애 1 · 확인 전 1
        for ((label, zeroHtml, oneHtml) in listOf(Triple("장애", zeroDown, zeroUp), Triple("정상", zeroUp, zeroDown), Triple("확인 전", zeroDown, zeroUp))) {
            val zero = cardNumberColor(zeroHtml, "0", label)
            val one = cardNumberColor(oneHtml, "1", label)
            assertNotNull(zero, "'0 $label' 카드의 수의 색을 찾지 못했다")
            assertNotNull(one, "'1 $label' 카드의 수의 색을 찾지 못했다")
            assertNotEquals(one, zero, "'$label 0' 의 수가 '$label 1' 과 같은 색($zero)이다 — 0 은 흐린 색이어야 한다")
        }
    }

    @Test
    fun `복구 카드의 이름 칸은 제목에서 복구 콜론을 뗀 대상 이름이다`() {
        val html = send(Notification("복구: svc-recover7", "끊긴 시간 ${readable(Duration.ofSeconds(185))}", Notification.Severity.INFO))
        val cells = HtmlLook.cells(html)
        assertTrue(cells.any { it == "svc-recover7 복구" || it == "복구 svc-recover7" }, "복구 카드에 대상 이름만 있는 칸이 없다: $cells")
        assertFalse(cells.any { it.contains("복구: svc-recover7") && it != "복구: svc-recover7" }, "복구 카드에 제목 전체를 넣었다: $cells")
    }

    @Test
    fun `꼬리에 보낸 시각이 한국 시각으로 있다`() {
        for ((instant, shown) in listOf(Instant.parse("2026-12-10T00:00:00Z") to "2026-12-10 09:00:00 (KST)", Instant.parse("2026-12-31T15:30:05Z") to "2027-01-01 00:30:05 (KST)")) {
            val timed = MailChannel(sender, PrettyMarkers.MAIL_FROM, PrettyMarkers.MAIL_TO, renderHtml = { mailHtml(it, instant) })
            sender.mimeMessages.clear()
            timed.send(Notification("응답 없음: svc", "status 503", Notification.Severity.CRITICAL))
            val visible = HtmlLook.visibleText(ReadMail(sender.mimeMessages.single()).html)
            assertTrue(visible.contains("보낸 시각 $shown"), "꼬리에 '보낸 시각 $shown' 이 없다: $visible")
        }
    }

    // ---------- 6. 더한 계약: 출처 판정은 제목의 줄바꿈에 속지 않는다 · 대상 줄은 하루 요약과 장애 묶음에서만 ----------

    /** 글자 본문 비교 없이 HTML 만 — 제목의 \r\n 은 전송 중 줄 끝이 바뀌어 asText 와 글자까지 견줄 수 없다 */
    private fun sendHtml(notification: Notification): String {
        sender.mimeMessages.clear(); sender.simpleMessages.clear()
        channel.send(notification)
        assertEquals(0, sender.simpleMessages.size, "HTML 없이 글자로만 보냈다")
        return ReadMail(sender.mimeMessages.single()).html
    }

    /**
     * 감시의 꾸밈이 없다: 숫자 카드 0 · 글이 상태 낱말인 잎은 본문의 `- 이름: <상태>` 줄 수까지(값 칸)이고 배경색이 없다 ·
     * 지속 시간이 굵지 않다 · 본문 줄의 글이 원래 그대로(이름 · 값 각각, 콜론 없는 줄은 통째로).
     */
    private fun assertNotMonitorDecorated(label: String, notification: Notification, html: String) {
        assertEquals(emptyMap<String, String>(), cards(html), "$label: 숫자 카드를 그렸다")
        val valueLines = notification.body.lines().count { line -> line.startsWith("- ") && states.any { line.substringAfter(": ", "") == it } }
        val stateLeaves = HtmlLook.leaves(html).filter { it.text in states }
        assertTrue(stateLeaves.size <= valueLines, "$label: 글이 상태 낱말인 잎이 값 칸 수($valueLines)보다 많다: ${stateLeaves.map { it.text }}")
        for (leaf in stateLeaves) {
            assertFalse(Regex("(?i)background|bgcolor").containsMatchIn(leaf.openTag), "$label: '${leaf.text}' 가 배경색이 있는 칸(칩)이다: ${leaf.openTag}")
        }
        Regex("\\d+분 \\d+초째").findAll(notification.body).forEach { duration ->
            assertFalse(HtmlLook.isBold(html, duration.value), "$label: 지속 시간 '${duration.value}' 를 굵게 그렸다")
        }
        val visible = HtmlLook.visibleText(html)
        for (line in notification.body.lines().filter { it.isNotBlank() }) {
            val bare = withoutMarker(line)
            val pieces = if (bare.contains(": ")) listOf(bare.substringBefore(": "), bare.substringAfter(": ")) else listOf(bare)
            for (piece in pieces.map { it.trim() }.filter { it.isNotEmpty() }) {
                assertTrue(visible.contains(HtmlLook.collapse(piece)), "$label: '$line' 의 '$piece' 가 원래 글 그대로 없다 — $visible")
            }
        }
    }

    @Test
    fun `제목 가운데 줄바꿈이 든 바깥 사건도 감시의 꾸밈 없이 그리고 출처 칩과 제목의 낱말은 남는다`() {
        for ((name, separator) in listOf("LF" to "\n", "CRLF" to "\r\n", "U+2028" to "\u2028", "U+2029" to "\u2029", "U+0085" to "\u0085")) {
            val event = Notification("[ci-cd] 배포${separator}결과", lookalikeBody, Notification.Severity.WARNING)
            val html = sendHtml(event)
            assertNotMonitorDecorated("제목에 $name", event, html)
            assertTrue(HtmlLook.leaves(html).any { it.text == "ci-cd" }, "제목에 $name: 출처 칩(ci-cd)이 없다")
            val visible = HtmlLook.visibleText(html)
            assertTrue(visible.contains("배포") && visible.contains("결과"), "제목에 $name: 제목의 낱말이 없다 — $visible")
        }
    }

    @Test
    fun `대괄호로 시작하지만 출처 꼴이 아닌 제목도 감시의 꾸밈을 하지 않고 글은 모두 보인다`() {
        for ((title, words) in listOf("[broken 배포 결과" to listOf("broken", "배포", "결과"), "[]" to emptyList(), "[ci-cd]" to listOf("ci-cd"))) {
            val event = Notification(title, lookalikeBody, Notification.Severity.WARNING)
            val html = sendHtml(event)
            assertNotMonitorDecorated("제목 '$title'", event, html)
            val visible = HtmlLook.visibleText(html)
            for (word in words) assertTrue(visible.contains(word), "제목 '$title': '$word' 가 보이는 글에 없다 — $visible")
        }
    }

    @Test
    fun `하루 요약과 장애 묶음이 아닌 알림의 대상 꼴 줄은 칩 없이 원래 글로 그린다`() {
        val cases = listOf(
            Notification("응답 없음: svc-a", "status 503 (bad\n- x: 정상", Notification.Severity.CRITICAL),
            Notification("아직 응답 없음: svc-a (${readable(Duration.ofMinutes(30))}째)", "status 503 (bad\n- x: 정상", Notification.Severity.CRITICAL),
            Notification("복구: svc-a", "끊긴 시간 5분\n- x: 장애", Notification.Severity.INFO),
            Notification("시험 알림", "알림 설정 화면에서 보낸 시험입니다 — 장애가 아닙니다.\n보낸 사람: jun\n- x: 정상", Notification.Severity.INFO),
            Notification("설정 변경: 감시 대상 판 4", "- 더함: llm\n- front: 정상", Notification.Severity.WARNING),
            Notification("응답 없음: 대상 2개", "- svc-a: status 503\n- x: 정상\n- svc-b: status 502", Notification.Severity.CRITICAL),
        )
        for (notification in cases) assertNotMonitorDecorated(notification.title, notification, sendHtml(notification))
    }

    @Test
    fun `설정 변경과 백업 실패 알림은 감시의 꾸밈 없이 글이 모두 보인다`() {
        // MonitorRevisions.changeNotification · DatabaseBackup.notifyFailure 의 제목 · 본문 틀 그대로
        val cases = listOf(
            Notification("설정 변경: 감시 대상 판 4", listOf("누가: admin·park", "더함: gamma, delta", "뺌: beta", "고침: alpha",
                "감시에서 뺌(진행 중이던 장애): beta — 끊긴 시간 ${readable(Duration.ofMinutes(12))}", "건너뛴 판: 3(jun)").joinToString("\n"), Notification.Severity.WARNING),
            Notification("설정 변경: 감시 대상 판 5", "누가: jun\n차이: 알 수 없음(앞 판의 글을 읽지 못함)", Notification.Severity.WARNING),
            Notification("alert.db 백업 실패", "2026-12-10 의 백업을 만들지 못했다(copy_failed). 감시와 기록은 계속된다 — 데이터 폴더의 backup 폴더와 디스크를 확인한다.", Notification.Severity.WARNING),
            Notification("alert.db 백업 — 옛 사본 정리 실패", "2026-12-10 의 사본은 만들었고 옛 사본을 지우지 못했다(cleanup_failed). 데이터 폴더의 backup 폴더의 권한과 디스크를 확인한다.", Notification.Severity.WARNING),
            Notification("alert.db 백업 예약 안 됨", "ALERT_BACKUP_CRON 의 꼴이 틀려 백업이 예약되지 않았다(schedule_invalid). 감시는 계속된다 — 여섯 칸(초 분 시 일 월 요일)으로 고쳐 다시 띄운다.", Notification.Severity.WARNING),
        )
        for (notification in cases) {
            val html = send(notification)
            assertNotMonitorDecorated(notification.title, notification, html)
            assertNoLineLost(notification.title, notification, html)
        }
    }
}
