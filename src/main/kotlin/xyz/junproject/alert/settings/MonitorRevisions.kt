package xyz.junproject.alert.settings

import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import xyz.junproject.alert.incident.AppliedRevision
import xyz.junproject.alert.incident.Incident
import xyz.junproject.alert.incident.IncidentStore
import xyz.junproject.alert.incident.RevisionRow
import xyz.junproject.alert.monitor.MonitorDefinition
import xyz.junproject.alert.monitor.MonitorSet
import xyz.junproject.alert.monitor.MonitorSetSource
import xyz.junproject.alert.monitor.MonitorsFile
import xyz.junproject.alert.monitor.readable
import xyz.junproject.alert.notify.FallbackNotifier
import xyz.junproject.alert.notify.Notification
import java.net.URI
import java.time.Duration
import java.time.Instant

/** 감시 대상 한 줄 — 주소 = [addressVariable] 의 값 + [path](치환하지 않는다). 가린 꼴은 `${addressVariable}` + [path]. */
data class MonitorLine(val name: String, val addressVariable: String, val path: String, val expect: String) {
    val maskedAddress: String get() = "\${$addressVariable}$path"
}

/** 검사에서 떨어진 칸 하나 — [index] 는 목록의 몇째 줄(0 부터 · 목록 밖의 칸이면 null) */
data class FieldError(val index: Int?, val field: String, val code: String)

/** 판 경로의 결과(한 판 읽기 · 새 판 · 되돌리기) */
sealed interface RevisionOutcome {
    data class Found(val row: RevisionRow, val lines: List<MonitorLine>) : RevisionOutcome
    data class Created(val revision: Int) : RevisionOutcome
    data class Stale(val latest: Int) : RevisionOutcome
    data class Rejected(val errors: List<FieldError>) : RevisionOutcome
    data object NoChange : RevisionOutcome
    data object NotFound : RevisionOutcome
    data object Unavailable : RevisionOutcome
}

/**
 * 감시 대상의 판 — 저장(`alert.db` 의 `settings_revision`) · 검사 · 풀기(주소 설정의 값을 채워 감시 대상으로) · 뜰 때의 차례 · 바퀴의 적용.
 * 주소 설정의 원천은 앱의 설정이다(운영에서는 OS 환경 변수가 그 안에 든다) — [addressVariables] 는 뜰 때 한 번 읽은 이름 → 값.
 * 값(풀어 쓴 주소)은 감시 대상([MonitorDefinition])에만 들어가고 응답 · 기록 · 알림에는 이름과 경로만 나간다.
 */
class MonitorRevisions(
    private val store: IncidentStore?,
    private val addressVariables: Map<String, String>,
    private val monitorsFileText: () -> String,
    private val environment: (String) -> String?,
    private val notifier: FallbackNotifier,
    private val objectMapper: ObjectMapper,
    private val clock: () -> Instant = Instant::now,
) : MonitorSetSource {
    private val log = LoggerFactory.getLogger("alert")
    @Volatile private var readFailing = false

    /** 판을 쓸 수 있는 저장소 — 없거나 판 표를 만들지 못했으면 null */
    private val revisionStore: IncidentStore? get() = store?.takeIf { it.revisionsReady }

    /** 고를 수 있는 주소 설정의 이름(값은 내지 않는다) */
    val addressVariableNames: List<String> get() = addressVariables.keys.sorted()

    // ------------------------------------------------------------------ 뜰 때

    /**
     * 뜰 때의 도는 판: 적용된 판 가운데 가장 큰 것 → 풀 수 없으면 그 앞의 적용된 판을 차례로 → 판이 없으면 씨앗 →
     * 저장소를 못 쓰거나 풀리는 판이 없으면 감시 파일(비상) → 파일도 못 풀면 예외(기동 실패).
     * 판으로 뜨면 파일은 읽지 않는다. 뜨는 것은 적용이 아니다(표식 · 알림 · 닫기 없음).
     */
    fun startingSet(): MonitorSet {
        val history = revisionStore ?: return fileSet(STORE_UNAVAILABLE)
        val applied = try {
            if (history.latestRevisionId() == 0) {
                val seed = seedLines() ?: return fileSet(SEED_UNCONVERTIBLE)
                if (!trySeed(history, seed)) return fileSet(STORE_UNAVAILABLE)
            }
            history.appliedRevisions()
        } catch (error: Exception) {
            log.error("alert:alert:revisions not readable at start — monitors run from the file: {}", error.message)
            return fileSet(STORE_UNAVAILABLE)
        }
        applied.forEachIndexed { index, row ->
            val set = resolve(row) ?: return@forEachIndexed
            if (index > 0) log.error("alert:alert:revision {} cannot be resolved here — running revision {}", applied.first().id, row.id)
            return set.copy(emergencyReason = if (index == 0) null else REVISION_UNRESOLVABLE)
        }
        log.error("alert:alert:no revision can be resolved here — monitors run from the file")
        return fileSet(REVISION_UNRESOLVABLE)
    }

    /** 감시 파일로 도는 판(비상) — 형식이 틀리거나 가리킨 설정이 없으면 예외 */
    private fun fileSet(reason: String): MonitorSet {
        val text = monitorsFileText()
        val definitions = MonitorsFile.parse(text, environment)
        val masked = MonitorsFile.addressTemplates(text).mapValues { MonitorAddressMask.mask(it.value) }
        log.warn("alert:alert:watching {} monitors from the file ({}): {}", definitions.size, reason, definitions.joinToString(", ") { it.name })
        return MonitorSet(definitions, null, masked, reason)
    }

    /**
     * 감시 파일의 모든 줄이 `${MONITOR_*_URL}` + 허용 경로의 꼴이면 그 목록 — 아니면 null. 파일 자체를 못 풀면 예외.
     * 경로 안의 `${…}` 는 치환하지 않는다(검사에서 떨어진다).
     */
    private fun seedLines(): List<MonitorLine>? {
        val text = monitorsFileText()
        val definitions = MonitorsFile.parse(text, environment)
        val templates = MonitorsFile.addressTemplates(text)
        val lines = definitions.map { definition ->
            val match = SEED_TEMPLATE.matchEntire(templates[definition.name] ?: return null) ?: return null
            MonitorLine(definition.name, match.groupValues[1], match.groupValues[2], definition.expect.name.lowercase())
        }
        return lines.takeIf { validate(it).isEmpty() }
    }

    /** 씨앗을 넣어 본다 — 넣었거나 다른 자리가 먼저 넣었으면 true, 잠금 등으로 못 넣었으면 false */
    private fun trySeed(history: IncidentStore, seed: List<MonitorLine>): Boolean = runCatching {
        if (history.insertSeed(clock(), serialize(seed))) log.info("alert:alert:revision 1 seeded from the monitors file")
        true
    }.onFailure { log.warn("alert:alert:revision seed not stored yet: {}", it.message) }.getOrDefault(false)

    // ------------------------------------------------------------------ 바퀴

    /**
     * 바퀴의 시작 — 저장된 최신 판이 도는 판보다 크면 적용한다(감시를 맡은 자리만 부른다).
     * 읽기가 실패하면 도는 판 그대로(로그는 상태가 바뀔 때만). 풀 수 없는 판이면 갈아 끼우지 않고 `revision_unresolvable`.
     */
    override fun next(current: MonitorSet): MonitorSet {
        val history = revisionStore ?: return current
        val latest = try {
            history.latestRevisionId().let { found ->
                if (found == 0 && current.revision == null) {
                    // 판이 하나도 없다 — 씨앗을 다시 시도한다(뜰 때 잠금에 막혔을 수 있다)
                    val seed = runCatching { seedLines() }.getOrNull()
                    if (seed != null && trySeed(history, seed)) history.latestRevisionId() else found
                } else found
            }
        } catch (error: Exception) {
            if (!readFailing) log.warn("alert:alert:revisions not readable — keep watching revision {}: {}", current.revision, error.message)
            readFailing = true
            return current
        }
        if (readFailing) log.info("alert:alert:revisions readable again")
        readFailing = false
        val next = if (latest > (current.revision ?: 0)) applied(history, latest, current) else current
        if (next.revision != null) {
            runCatching { history.deleteStatesExcept(next.definitions.map { it.name }) }
                .onFailure { log.warn("alert:alert:stale monitor states not cleared: {}", it.message) }
        }
        return next
    }

    /** 판 [latest] 를 풀어 적용한다 — 풀 수 없거나 적용이 실패하면 [current] 그대로(까닭만 바꾼다) */
    private fun applied(history: IncidentStore, latest: Int, current: MonitorSet): MonitorSet {
        val row = runCatching { history.revisionRow(latest) }.getOrNull() ?: return current
        val set = resolve(row) ?: run {
            if (current.emergencyReason != REVISION_UNRESOLVABLE) log.error("alert:alert:revision {} cannot be resolved here — keep watching {}", latest, current.revision)
            return current.copy(emergencyReason = REVISION_UNRESOLVABLE)
        }
        val now = clock()
        var notification: Notification? = null
        val incidentId = try {
            history.applyRevision(latest, set.definitions.map { it.name }, now) { applied ->
                changeNotification(latest, applied, now).also { notification = it }
                    .let { Incident(now, SETTINGS_CHANGE, latest.toString(), it.title, it.body, null, severity = it.severity.name) }
            }
        } catch (error: Exception) {
            log.warn("alert:alert:revision {} not applied yet: {}", latest, error.message)
            return current
        }
        log.info("alert:alert:watching revision {} — {} monitors", latest, set.definitions.size)
        val sent = notification
        if (incidentId != null && sent != null) notifier.submit(sent) { channel ->
            runCatching { history.markDelivered(incidentId, channel) }
                .onFailure { log.warn("alert:alert:delivery not recorded (incident {}): {}", incidentId, it.message) }
        }
        return set
    }

    /** 설정 변경 알림 — 누가 · 더한 · 뺀 · 고친 이름(앞서 적용된 판과 견준다) · 닫힌 장애 · 건너뛴 판 */
    private fun changeNotification(revision: Int, applied: AppliedRevision, now: Instant): Notification {
        val target = applied.newlyApplied.last()
        val difference = difference(applied.previous?.let { linesOf(it) }.orEmpty(), linesOf(target))
        val lines = mutableListOf("누가: ${target.createdBy}")
        if (difference.added.isNotEmpty()) lines += "더함: ${difference.added.joinToString(", ")}"
        if (difference.removed.isNotEmpty()) lines += "뺌: ${difference.removed.joinToString(", ")}"
        if (difference.changed.isNotEmpty()) lines += "고침: ${difference.changed.joinToString(", ")}"
        applied.closed.forEach { closed ->
            val downFor = closed.downSince?.let { readable(Duration.between(it, now)) } ?: "?"
            lines += "감시에서 뺌(진행 중이던 장애): ${closed.name} — 끊긴 시간 $downFor"
        }
        val skipped = applied.newlyApplied.dropLast(1)
        if (skipped.isNotEmpty()) lines += "건너뛴 판: ${skipped.joinToString(", ") { "${it.id}(${it.createdBy})" }}"
        return Notification("설정 변경: 감시 대상 판 $revision", lines.joinToString("\n"), Notification.Severity.WARNING)
    }

    // ------------------------------------------------------------------ 경로

    /** 저장된 최신 판의 번호 — 없거나 읽지 못하면 null */
    fun latestRevision(): Int? = revisionStore?.let { history -> runCatching { history.latestRevisionId() }.getOrNull()?.takeIf { it > 0 } }

    /** 최근 [limit] 판(번호 내림차순) — 앞 번호 판과의 차이를 함께. 저장소를 쓸 수 없으면 null */
    fun recent(limit: Int): List<RevisionEntry>? {
        val history = revisionStore ?: return null
        val rows = runCatching { history.recentRevisions(limit + 1) }.getOrElse { return null }
        val lines = rows.map { linesOf(it) }
        return rows.take(limit).mapIndexed { index, row ->
            RevisionEntry(row, lines[index].size, difference(lines.getOrNull(index + 1).orEmpty(), lines[index]))
        }
    }

    data class RevisionEntry(val row: RevisionRow, val monitorCount: Int, val difference: Difference)

    /** 판 하나 — [RevisionOutcome.Found] · [RevisionOutcome.NotFound] · [RevisionOutcome.Unavailable] */
    fun find(id: Int): RevisionOutcome {
        val history = revisionStore ?: return RevisionOutcome.Unavailable
        val row = runCatching { history.revisionRow(id) }.getOrElse { return RevisionOutcome.Unavailable } ?: return RevisionOutcome.NotFound
        return RevisionOutcome.Found(row, linesOf(row))
    }

    /** 새 판 — 차례: 저장소 → 낡은 base(409) → 검사(422) → 같은 목록(422) → 넣기(409 · 503) */
    fun create(requestedBy: String, base: Long, monitors: List<MonitorLine>): RevisionOutcome {
        val history = revisionStore ?: return RevisionOutcome.Unavailable
        val latest = runCatching { history.latestRevisionId() }.getOrElse { return RevisionOutcome.Unavailable }
        if (base != latest.toLong()) return RevisionOutcome.Stale(latest)
        val errors = requestedByErrors(requestedBy) + validate(monitors)
        if (errors.isNotEmpty()) return RevisionOutcome.Rejected(errors)
        // 단순화: 같은 목록인지는 줄의 모음으로 견준다(차례 무시) — 차례만 바꾼 판은 no_change 로 거절된다(차이가 없어 빈 알림이 된다). 화면에서 차례를 바꿔야 하면 견주기를 고친다.
        if (latest > 0) {
            val current = runCatching { history.revisionRow(latest) }.getOrElse { return RevisionOutcome.Unavailable }
            if (current != null && linesOf(current).toSet() == monitors.toSet()) return RevisionOutcome.NoChange
        }
        val createdBy = TestSend.neutralized(requestedBy.trim())
        val created = try {
            history.insertRevision(latest, clock(), createdBy, serialize(monitors))
        } catch (error: Exception) {
            log.warn("alert:alert:revision not stored: {}", error.message)
            return RevisionOutcome.Unavailable
        }
        if (created == null) return RevisionOutcome.Stale(runCatching { history.latestRevisionId() }.getOrDefault(latest + 1))
        log.info("alert:alert:revision {} stored by '{}' — {} monitors", created, createdBy, monitors.size)
        return RevisionOutcome.Created(created)
    }

    /** 되돌리기 — 판 [id] 의 목록으로 새 판(차례: 저장소 → 404 → 새 판과 같다) */
    fun restore(id: Int, requestedBy: String, base: Long): RevisionOutcome {
        val history = revisionStore ?: return RevisionOutcome.Unavailable
        val row = runCatching { history.revisionRow(id) }.getOrElse { return RevisionOutcome.Unavailable } ?: return RevisionOutcome.NotFound
        return create(requestedBy, base, linesOf(row))
    }

    // ------------------------------------------------------------------ 검사 · 풀기

    /** 목록의 검사 — 틀린 것 전부(맞으면 빈 목록) */
    fun validate(monitors: List<MonitorLine>): List<FieldError> {
        val errors = mutableListOf<FieldError>()
        if (monitors.isEmpty() || monitors.size > MAX_MONITORS) errors += FieldError(null, "monitors", "invalid_count")
        val seen = HashSet<String>()
        monitors.forEachIndexed { index, line ->
            if (!NAME.matches(line.name)) errors += FieldError(index, "name", "invalid_name")
            else if (!seen.add(line.name)) errors += FieldError(index, "name", "duplicate_name")
            errors += addressErrors(line.addressVariable, line.path, line.expect).map { it.copy(index = index) }
        }
        return errors
    }

    /** 한 줄의 주소 · 기준 검사(probe 도 쓴다) — 풀어 쓴 주소가 URI 로 읽히는지까지 */
    fun addressErrors(addressVariable: String, path: String, expect: String): List<FieldError> {
        val errors = mutableListOf<FieldError>()
        val value = addressVariables[addressVariable]
        if (value == null) errors += FieldError(null, "address_variable", "unknown_address_variable")
        if (!validPath(path) || (value != null && runCatching { URI(value + path) }.isFailure)) errors += FieldError(null, "path", "invalid_path")
        if (expect !in EXPECTATIONS) errors += FieldError(null, "expect", "invalid_expect")
        return errors
    }

    /** 검사를 통과한 한 줄의 감시 대상(값을 채운 주소) */
    fun definitionOf(addressVariable: String, path: String, expect: String, name: String) =
        MonitorDefinition(name, addressVariables.getValue(addressVariable) + path, EXPECTATIONS.getValue(expect))

    private fun requestedByErrors(requestedBy: String): List<FieldError> {
        val trimmed = requestedBy.trim()
        val fits = trimmed.isNotEmpty() && trimmed.codePointCount(0, trimmed.length) <= SettingsController.REQUESTED_BY_LIMIT
        return if (fits) emptyList() else listOf(FieldError(null, "requested_by", "invalid_requested_by"))
    }

    /** 판을 이 자리의 설정으로 푼다 — 한 줄이라도 검사에 걸리면(주소 설정이 사라짐 등) null */
    private fun resolve(row: RevisionRow): MonitorSet? {
        val lines = runCatching { linesOf(row) }.getOrNull() ?: return null
        if (validate(lines).isNotEmpty()) return null
        return MonitorSet(lines.map { definitionOf(it.addressVariable, it.path, it.expect, it.name) }, row.id,
            lines.associate { it.name to it.maskedAddress })
    }

    // ------------------------------------------------------------------ 글

    fun linesOf(row: RevisionRow): List<MonitorLine> = nodesOf(objectMapper.readTree(row.monitors)).map(::lineOf)

    private fun serialize(lines: List<MonitorLine>): String = objectMapper.writeValueAsString(lines.map {
        linkedMapOf("name" to it.name, "address_variable" to it.addressVariable, "path" to it.path, "expect" to it.expect)
    })

    data class Difference(val added: List<String>, val removed: List<String>, val changed: List<String>)

    private fun difference(before: List<MonitorLine>, after: List<MonitorLine>): Difference {
        val old = before.associateBy { it.name }
        val new = after.associateBy { it.name }
        return Difference(
            after.map { it.name }.filter { it !in old },
            before.map { it.name }.filter { it !in new },
            after.filter { line -> old[line.name]?.let { it != line } == true }.map { it.name },
        )
    }

    companion object {
        const val STORE_UNAVAILABLE = "store_unavailable"
        const val REVISION_UNRESOLVABLE = "revision_unresolvable"
        const val SEED_UNCONVERTIBLE = "seed_unconvertible"
        const val SETTINGS_CHANGE = "settings_change"
        const val MAX_MONITORS = 40

        private val NAME = Regex("^[a-z0-9-]{1,40}$")
        private val ADDRESS_VARIABLE = Regex("^MONITOR_[A-Z0-9_]+_URL$")
        private val PATH = Regex("^/[A-Za-z0-9._~/-]{0,200}$")
        private val SEED_TEMPLATE = Regex("""^\$\{(MONITOR_[A-Z0-9_]+_URL)}(.*)$""", RegexOption.DOT_MATCHES_ALL)
        private val EXPECTATIONS = mapOf("status" to MonitorDefinition.Expectation.STATUS, "components" to MonitorDefinition.Expectation.COMPONENTS)

        fun validPath(path: String) = PATH.matches(path) && !path.contains("..") && !path.contains("//")

        /**
         * 고를 수 있는 주소 설정: 이름이 `MONITOR_*_URL` 이고 값이 비지 않은 http(s) 주소로 읽히는 것만
         * (다른 설정 이름 — 채널 · 비밀값 · 자리 확인 주소 — 은 이 꼴이 아니라 고를 수 없다).
         */
        fun addressVariablesOf(names: Collection<String>, value: (String) -> String?): Map<String, String> =
            names.filter { ADDRESS_VARIABLE.matches(it) }.mapNotNull { name ->
                val found = runCatching { value(name) }.getOrNull()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?.takeIf { runCatching { URI(it) }.isSuccess } ?: return@mapNotNull null
                name to found
            }.toMap()

        /** 요청 본문의 한 줄 — 칸이 없거나 글이 아니면 빈 글로 보고 그 칸의 검사에서 떨어진다 */
        fun lineOf(node: JsonNode): MonitorLine {
            fun text(field: String) = node.path(field).takeIf { it.isString }?.asString() ?: ""
            return MonitorLine(text("name"), text("address_variable"), text("path"), text("expect"))
        }

        fun nodesOf(array: JsonNode): List<JsonNode> = (0 until array.size()).map { array.get(it) }
    }
}
