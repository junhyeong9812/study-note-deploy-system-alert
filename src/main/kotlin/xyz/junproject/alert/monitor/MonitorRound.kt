package xyz.junproject.alert.monitor

import org.slf4j.LoggerFactory
import xyz.junproject.alert.incident.Incident
import xyz.junproject.alert.incident.IncidentStore
import xyz.junproject.alert.incident.MonitorChange
import xyz.junproject.alert.notify.FallbackNotifier
import xyz.junproject.alert.notify.Notification
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 감시 한 바퀴 — 모든 대상을 동시에 확인하고, 생긴 변화를 알린다.
 * 대상 하나가 느려도 다른 대상의 확인을 기다리게 하지 않고, 발송이 느려도 다음 바퀴를 붙잡지 않는다(발송은 발송기의 스레드가 한다).
 * 활성 자리일 때만 돈다([ActiveSlot]).
 * 감시 목록은 도는 판([MonitorSet])에서 읽는다 — 바퀴를 시작할 때 [monitorSetSource] 가 정한 판으로 갈아 끼운다.
 * [builtInWatches] 는 판에 들지 않고 알림 서버가 스스로 더하는 감시다([ObserveUndeliveredWatch]) — 판의 대상과 같은 바퀴 · 상태 · 알림의 흐름을 탄다.
 */
class MonitorRound(
    definitions: List<MonitorDefinition>,
    private val probe: MonitorProbe,
    val tracker: MonitorTracker,
    private val notifier: FallbackNotifier,
    private val store: IncidentStore?,
    private val roundBudget: Duration = Duration.ofSeconds(10),
    private val activeSlot: ActiveSlot = ActiveSlot.always(),
    monitorSet: MonitorSet = MonitorSet(definitions),
    private val monitorSetSource: MonitorSetSource? = null,
    private val builtInWatches: List<MonitorDefinition> = emptyList(),
    private val clock: () -> Instant = Instant::now,   // 끝에 둔다 — 기존 호출이 시계를 끝의 람다로 준다
) {
    /** 도는 판 — 바꾸는 것은 바퀴 스레드뿐이고 읽는 쪽(HTTP · 요약)은 한 번 읽어 쓴다 */
    @Volatile var monitorSet: MonitorSet = monitorSet
        private set

    val definitions: List<MonitorDefinition> get() = monitorSet.definitions

    /**
     * 실제로 확인하는 목록 — 도는 판의 대상 + 스스로 더하는 감시.
     * 판에 같은 이름이 있으면 스스로 더하는 감시가 이긴다(판의 그 대상은 확인하지 않는다 — 상태도 만들지 않아 그 DOWN 을 이 감시가 잇는 일이 없다).
     */
    private val watched: List<MonitorDefinition> get() = watchedIn(monitorSet)

    private fun watchedIn(set: MonitorSet): List<MonitorDefinition> {
        val builtInNames = builtInWatches.map { it.name }.toSet()
        return set.definitions.filter { it.name !in builtInNames } + builtInWatches
    }

    /** 판의 대상 가운데 스스로 더하는 감시와 이름이 같은 것 */
    private fun overlapIn(set: MonitorSet): Set<String> {
        val builtInNames = builtInWatches.map { it.name }.toSet()
        return set.definitions.map { it.name }.filter { it in builtInNames }.toSet()
    }

    /** 겹침이 생길 때만 error 한 줄(뜰 때 · 판이 바뀌어 새로 겹칠 때) — 바퀴마다 찍지 않는다 */
    private fun reportOverlap(previous: MonitorSet?, next: MonitorSet) {
        val overlap = overlapIn(next)
        if (overlap.isEmpty() || (previous != null && overlapIn(previous) == overlap)) return
        log.error("alert:alert:monitor set has targets named like built-in watches ({}) — the built-in watch is used and those targets are not checked",
            overlap.joinToString(", "))
    }

    private val log = LoggerFactory.getLogger("alert")

    init { reportOverlap(null, monitorSet) }
    private val states = ConcurrentHashMap<String, MonitorState>()
    /** 마지막 바퀴에 판정하지 못한 감시와 그 까닭 — 보이는 상태에만 쓴다(메모리에만 · 저장하는 상태와 판정은 그대로) */
    private val notJudged = ConcurrentHashMap<String, String>()
    private var holding = false            // 지금 감시를 맡고 있는가(대기 → 활성으로 바뀐 바퀴에 이어받기를 한다)
    private var tookOverAt: Instant? = null          // 이 시각까지의 미발송 기록은 앞 자리(또는 재시작 전)의 것 — 되살릴 대상
    private var restoreFinished = true
    private val restoredIds = HashSet<Long>()
    @Volatile var lastRoundAt: Instant? = null
        private set

    val active: Boolean get() = activeSlot.active

    /** 배포의 정리 알림 — 대기로 내려간다(프록시가 여전히 이 자리로 보내면 다음 바퀴에 다시 맡는다). */
    fun standDown() = activeSlot.standDown()

    /**
     * 보이는 상태(감시 목록 · 하루 요약). 마지막 바퀴에 판정하지 못한 감시는 DOWN 이 아니면 UNKNOWN 과 그 까닭으로 보인다 —
     * 판정하지 못하는 동안 앞의 UP 이 정상으로 남아 보이지 않게. DOWN 은 풀렸다고 볼 근거가 없어 그대로 둔다.
     */
    fun snapshot(): Map<String, MonitorState> = watched.associate { definition ->
        val state = states[definition.name] ?: MonitorState()
        val reason = notJudged[definition.name]
        definition.name to if (reason != null && state.status != MonitorStatus.DOWN) state.copy(status = MonitorStatus.UNKNOWN, lastReason = reason) else state
    }

    fun run() {
        if (!activeSlot.refresh()) {
            if (holding) {
                // 못 보낸 알림은 기록에 남아 있다 — 이어받은 자리가 되살려 보내므로 여기서는 내려놓는다(두 번 보내지 않게)
                val abandoned = notifier.abandonUndelivered()
                log.info("alert:alert:standing by — another slot is serving ({} undelivered left to it)", abandoned)
            }
            holding = false
            return
        }
        val now = clock()
        // 판을 먼저 정한 뒤 이어받는다 — 다른 자리가 더한 대상의 DOWN 도 이어받게
        monitorSetSource?.let { source -> switchTo(source.next(monitorSet)) }
        if (!holding) takeOver(now)
        restoreUndelivered(now)
        val definitions = watched
        val results = probeAll(definitions)
        if (!activeSlot.active) return   // 확인하는 사이 정리 알림을 받았다 — 이 결과로는 알리지 않는다
        val transitions = mutableListOf<MonitorTransition>()
        for (definition in definitions) {
            val result = results[definition.name] ?: unanswered(definition, "${roundBudget.seconds}초 안에 확인을 끝내지 못했다")
            val (next, transition) = tracker.advance(definition.name, states[definition.name] ?: MonitorState(), result, now)
            states[definition.name] = next
            if (result.judged) notJudged.remove(definition.name) else notJudged[definition.name] = result.reason
            runCatching { store?.saveState(definition.name, next, now) }
                .onFailure { log.warn("alert:alert:state not recorded for {}: {}", definition.name, it.message) }
            transition?.let(transitions::add)
        }
        lastRoundAt = now
        recordChanges(transitions)
        announce(transitions, now)
        notifier.retryUndelivered()
    }

    /**
     * 도는 판을 갈아 끼운다. 감시를 맡고 있으면 이름이 같은 대상의 상태는 그대로 잇고(주소 · 기준이 바뀌어도),
     * 없어진 이름의 상태는 치우고, 새로 보이는 이름은 기록에 DOWN 이 남아 있으면 이어받는다(없으면 처음 상태).
     * 맡기 전이면 이어받기([takeOver])가 새 목록으로 한다.
     */
    private fun switchTo(next: MonitorSet) {
        val previous = monitorSet
        if (next == previous) return
        monitorSet = next
        reportOverlap(previous, next)
        if (next.definitions == previous.definitions || !holding) return
        val names = watchedIn(next).map { it.name }.toSet()
        states.keys.retainAll(names)
        val added = names - watchedIn(previous).map { it.name }.toSet()
        if (added.isEmpty()) return
        runCatching { store?.loadDownStates() }
            .onFailure { log.warn("alert:alert:states of added monitors not loaded: {}", it.message) }
            .getOrNull()?.forEach { (name, state) -> if (name in added) states[name] = state }
    }

    /**
     * 감시를 이어받는다(기동 직후, 또는 배포로 이 자리가 활성이 된 때).
     * 직전까지 DOWN 이던 대상은 기록에서 이어 받고 — 같은 장애를 또 알리지 않는다 — 나머지는 모름에서 다시 센다.
     */
    private fun takeOver(now: Instant) {
        holding = true
        states.clear()
        notJudged.clear()
        runCatching { store?.loadDownStates() }
            .onFailure { log.warn("alert:alert:previous states not loaded: {}", it.message) }
            .getOrNull()?.forEach { (name, state) -> if (watched.any { it.name == name }) states[name] = state }
        log.info("alert:alert:taking over monitoring — {} monitors, {} already down", watched.size, states.size)
        tookOverAt = now
        restoreFinished = store == null
        restoredIds.clear()
    }

    /**
     * 앞 자리(또는 재시작 전의 이 자리)가 끝내 못 보낸 알림을 기록에서 되살려 보관함에 올린다.
     * 기록된 지 [HANDOVER_SETTLE] 이 안 된 것은 앞 자리가 아직 보내는 중일 수 있어 그 뒤의 바퀴로 미룬다.
     * 기록을 읽지 못하면 끝났다고 치지 않고 다음 바퀴에 다시 읽는다.
     */
    private fun restoreUndelivered(now: Instant) {
        if (restoreFinished) return
        val history = store ?: return
        val boundary = tookOverAt ?: return
        val rows = runCatching { history.undeliveredSince(boundary.minus(Duration.ofDays(1)), 200) }
            .onFailure { log.warn("alert:alert:undelivered notifications not restored yet: {}", it.message) }
            .getOrNull() ?: return
        val settled = now.minus(HANDOVER_SETTLE)
        for ((id, incident) in rows) {
            if (incident.at.isAfter(boundary) || incident.at.isAfter(settled) || !restoredIds.add(id)) continue
            val severity = runCatching { Notification.Severity.valueOf(incident.severity) }.getOrDefault(Notification.Severity.WARNING)
            notifier.restore(Notification(incident.title, incident.detail, severity)) { channel -> markDelivered(id, channel) }
        }
        if (!settled.isBefore(boundary)) restoreFinished = true   // 이어받은 시각까지의 기록을 모두 살폈다
    }

    private fun probeAll(definitions: List<MonitorDefinition>): Map<String, ProbeResult> {
        val results = ConcurrentHashMap<String, ProbeResult>()
        val executor = Executors.newVirtualThreadPerTaskExecutor()
        try {
            definitions.forEach { definition ->
                // 예외의 문구는 싣지 않는다 — 풀어 쓴 주소가 들어 있을 수 있다
                executor.submit { results[definition.name] = runCatching { probe.check(definition) }.getOrElse { unanswered(definition, "failed") } }
            }
            executor.shutdown()
            executor.awaitTermination(roundBudget.toMillis(), TimeUnit.MILLISECONDS)
        } finally {
            executor.shutdownNow()   // 예산을 넘긴 확인은 버린다 — 결과가 없는 대상은 실패로 센다
        }
        return results
    }

    /** 대상마다 한 줄 — 알림을 묶어 보내더라도 하루 요약이 대상별 횟수와 시간을 셀 수 있게. */
    private fun recordChanges(transitions: List<MonitorTransition>) {
        for (transition in transitions) {
            val change = when (transition) {
                is MonitorTransition.WentDown -> MonitorChange(transition.at, transition.monitor, MonitorStatus.DOWN, null)
                is MonitorTransition.Recovered -> MonitorChange(transition.at, transition.monitor, MonitorStatus.UP, transition.downFor.seconds)
                is MonitorTransition.StillDown -> continue
            }
            runCatching { store?.recordChange(change) }
                .onFailure { log.warn("alert:alert:change not recorded for {}: {}", change.monitor, it.message) }
        }
    }

    /**
     * 같은 바퀴에 DOWN 이 된 대상은 한 알림으로 묶는다(서버 한 대가 꺼졌을 때 알림이 쏟아지지 않게).
     * 관측 서버의 미발송 감시는 묶지 않고 제 글로 따로 알린다(응답이 없는 것이 아니다) — 사건의 종류 · key(감시 이름)는 다른 감시와 같은 꼴.
     */
    private fun announce(transitions: List<MonitorTransition>, now: Instant) {
        val undeliveredWatches = watched.filter { it.expect == MonitorDefinition.Expectation.UNDELIVERED_ALERTS }.map { it.name }.toSet()
        val (ownWording, plain) = transitions.partition { it.monitor in undeliveredWatches }
        announceUndelivered(ownWording, now)
        val wentDown = plain.filterIsInstance<MonitorTransition.WentDown>()
        if (wentDown.size > 1) {
            val body = wentDown.joinToString("\n") { "- ${it.monitor}: ${it.reason}" }
            send("monitor_down", wentDown.joinToString(",") { it.monitor },
                Notification("응답 없음: 대상 ${wentDown.size}개", body, severityOf("monitor_down")), now)
        } else wentDown.forEach {
            send("monitor_down", it.monitor,
                Notification("응답 없음: ${it.monitor}", it.reason, severityOf("monitor_down")), now)
        }
        plain.filterIsInstance<MonitorTransition.Recovered>().forEach {
            send("monitor_up", it.monitor,
                Notification("복구: ${it.monitor}", "끊긴 시간 ${readable(it.downFor)}", severityOf("monitor_up")), now)
        }
        plain.filterIsInstance<MonitorTransition.StillDown>().forEach {
            send("monitor_still_down", it.monitor,
                Notification("아직 응답 없음: ${it.monitor} (${readable(it.downFor)}째)", it.reason, severityOf("monitor_still_down")), now)
        }
    }

    private fun announceUndelivered(transitions: List<MonitorTransition>, now: Instant) {
        for (transition in transitions) when (transition) {
            is MonitorTransition.WentDown -> send("monitor_down", transition.monitor, Notification(ObserveUndeliveredWatch.downTitle(),
                ObserveUndeliveredWatch.body(transition.reason), severityOf("monitor_down")), now)
            is MonitorTransition.StillDown -> send("monitor_still_down", transition.monitor,
                Notification(ObserveUndeliveredWatch.stillDownTitle(transition.downFor), ObserveUndeliveredWatch.body(transition.reason),
                    severityOf("monitor_still_down")), now)
            is MonitorTransition.Recovered -> send("monitor_up", transition.monitor, Notification(ObserveUndeliveredWatch.recoveredTitle(),
                "끊긴 시간 ${readable(transition.downFor)}", severityOf("monitor_up")), now)
        }
    }

    /** 먼저 기록하고(발송 전에는 채널이 비어 있다) 발송을 맡긴다. 나가면 그 행에 채널을 적는다. */
    private fun send(kind: String, key: String, notification: Notification, now: Instant) {
        val id = runCatching { store?.record(Incident(now, kind, key, notification.title, notification.body, null, severity = notification.severity.name)) }
            .onFailure { log.warn("alert:alert:incident not recorded ({}): {}", kind, it.message) }.getOrNull()
        notifier.submit(notification) { channel -> if (id != null) markDelivered(id, channel) }
    }

    private fun markDelivered(id: Long, channel: String) {
        runCatching { store?.markDelivered(id, channel) }
            .onFailure { log.warn("alert:alert:delivery not recorded (incident {}): {}", id, it.message) }
    }

    private fun severityOf(kind: String) = when (kind) {
        "monitor_down", "monitor_still_down" -> Notification.Severity.CRITICAL
        "monitor_up" -> Notification.Severity.INFO
        else -> Notification.Severity.WARNING
    }
}

/** 자리 교대 때, 앞 자리가 보내던 알림이 끝나기를 기다리는 시간(한 건의 발송은 길어야 50초쯤) */
val HANDOVER_SETTLE: Duration = Duration.ofSeconds(60)

fun readable(duration: Duration): String {
    val seconds = duration.seconds
    return when {
        seconds < 60 -> "${seconds}초"
        seconds < 3600 -> "${seconds / 60}분 ${seconds % 60}초"
        else -> "${seconds / 3600}시간 ${(seconds % 3600) / 60}분"
    }
}
