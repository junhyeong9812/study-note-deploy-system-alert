package xyz.junproject.alert

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.annotation.SchedulingConfigurer
import org.springframework.scheduling.config.CronTask
import org.springframework.scheduling.config.ScheduledTaskRegistrar
import org.springframework.scheduling.support.CronExpression
import org.springframework.scheduling.support.CronTrigger
import org.springframework.stereotype.Component
import xyz.junproject.alert.backup.DatabaseBackup
import xyz.junproject.alert.incident.Incident
import xyz.junproject.alert.monitor.MonitorRound
import xyz.junproject.alert.notify.FallbackNotifier
import xyz.junproject.alert.notify.MailChannel
import xyz.junproject.alert.notify.NotificationChannel
import xyz.junproject.alert.summary.DailySummary
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** 주기 작업 — 30초마다 한 바퀴, 매일 09:00(KST) 요약, 하루 한 번 오래된 기록 삭제, 매일 04:10(KST) `alert.db` 백업 */
@Component
class AlertSchedule(
    private val round: MonitorRound,
    private val notifier: FallbackNotifier,
    private val channels: List<NotificationChannel>,
    private val storeHolder: StoreHolder,
    private val backup: DatabaseBackup,
    @Value("\${alert.backup-cron:0 10 4 * * *}") private val backupCron: String,
) : SchedulingConfigurer {
    private val log = LoggerFactory.getLogger("alert")
    /** 백업 예약의 꼴이 틀려 아직 알리지 않았다 — 이 자리가 처음 감시를 맡은 때 한 번 알린다(뜨는 순간에는 맡았는지 모른다) */
    private val scheduleInvalidPending = AtomicBoolean(false)

    @Scheduled(fixedDelayString = "\${alert.round-interval-ms:30000}", initialDelayString = "\${alert.round-initial-delay-ms:5000}")
    fun runRound() {
        try { round.run() } catch (error: Exception) { log.error("alert:alert:round failed: {}", error.message, error) }
        notifyScheduleInvalidIfActive()
    }

    /** 맡은 자리로 판정됐으면 틀린 예약을 한 번 알린다 — 알리다 실패해도 바퀴는 그대로 돈다 */
    private fun notifyScheduleInvalidIfActive() {
        if (!round.active || !scheduleInvalidPending.compareAndSet(true, false)) return
        runCatching { backup.notifyScheduleInvalid(Instant.now()) }.onFailure { log.warn("alert:alert:backup schedule_invalid not notified") }
    }

    @Scheduled(cron = "\${alert.summary-cron:0 0 9 * * *}", zone = SUMMARY_ZONE)
    fun sendDailySummary() {
        if (!round.active) return   // 대기 자리는 보내지 않는다 — 활성 자리 하나만
        val now = Instant.now()
        val store = storeHolder.store
        val from = now.minus(Duration.ofDays(1))
        // 기록을 못 읽으면 null — 요약이 0건으로 꾸미지 않고 "읽지 못했다"고 적는다
        val changes = runCatching { store?.changesSince(from) }.getOrNull()
        val lastDay = runCatching { store?.since(from) }.getOrNull()
        val summary = DailySummary.compose(round.snapshot(), changes, lastDay, notifier.undeliveredCount, now, from)
        val id = runCatching { store?.record(Incident(now, "summary", "daily", summary.title, summary.body, null, severity = summary.severity.name)) }.getOrNull()
        notifier.submit(summary) { channel ->
            if (id != null) runCatching { store?.markDelivered(id, channel) }
            // 요약은 메일로도 보낸다(나간 채널이 메일이 아니었다면)
            if (channel != "mail") channels.filterIsInstance<MailChannel>().firstOrNull()?.let { mail ->
                runCatching { mail.send(summary) }.onFailure { log.warn("alert:alert:summary mail failed: {}", it.javaClass.simpleName) }
            }
        }
    }

    @Scheduled(cron = "0 30 3 * * *", zone = "Asia/Seoul")
    fun deleteOldIncidents() {
        runCatching { storeHolder.store?.deleteOlderThan(Instant.now().minus(Duration.ofDays(30))) }
            .onSuccess { log.info("alert:alert:deleted {} incidents older than 30 days", it ?: 0) }
            .onFailure { log.warn("alert:alert:retention failed: {}", it.message) }
    }

    /**
     * 백업의 예약 — 빈 값 · `-` 면 등록하지 않는다(끔). 꼴이 틀리면 앱은 뜨고 백업만 예약하지 않는다 — error 한 줄(뜰 때 · 자리마다)과
     * 알림 한 건(이 자리가 처음 감시를 맡은 바퀴에서 — 대기 자리는 내지 않는다). 백업 설정의 오타가 감시를 멈추지 않는다.
     * `@Scheduled` 의 cron 은 빈 값 · 틀린 값에서 앱을 띄우지 않아 여기서 건다.
     */
    override fun configureTasks(registrar: ScheduledTaskRegistrar) {
        val cron = backupCron.trim()
        if (cron.isEmpty() || cron == ScheduledTaskRegistrar.CRON_DISABLED) return
        if (!CronExpression.isValidExpression(cron)) {
            backup.scheduleInvalid()
            scheduleInvalidPending.set(true)
            notifyScheduleInvalidIfActive()   // 자리 이름이 없으면 늘 맡은 자리 — 곧바로
            return
        }
        registrar.addCronTask(CronTask({ backupDatabase() }, CronTrigger(cron, ZoneId.of(SUMMARY_ZONE))))
    }

    /** 예약 입구 — 지금 시각으로 한 번 백업한다 */
    fun backupDatabase() = backupDatabase(Instant.now())

    /** [now] 를 지금으로 보고 백업한다 — 감시를 맡은 자리만(대기 자리는 로그도 남기지 않는다). 실패는 던지지 않고 로그 · 알림으로 드러낸다. */
    fun backupDatabase(now: Instant) {
        if (!round.active) return
        backup.run(now)
    }

    companion object {
        /** 하루 요약의 시간대 — 설정 보기도 이 값을 낸다 */
        const val SUMMARY_ZONE = "Asia/Seoul"
    }
}
