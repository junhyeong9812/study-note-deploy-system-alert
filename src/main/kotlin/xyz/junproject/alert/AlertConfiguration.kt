package xyz.junproject.alert

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.io.Resource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.mail.javamail.JavaMailSender
import tools.jackson.databind.ObjectMapper
import xyz.junproject.alert.backup.DatabaseBackup
import xyz.junproject.alert.event.EventIntake
import xyz.junproject.alert.incident.IncidentStore
import xyz.junproject.alert.monitor.ActiveSlot
import xyz.junproject.alert.monitor.HttpMonitorProbe
import xyz.junproject.alert.monitor.HttpServingSlotCheck
import xyz.junproject.alert.monitor.MonitorRound
import xyz.junproject.alert.monitor.MonitorTracker
import xyz.junproject.alert.monitor.ObserveUndeliveredWatch
import xyz.junproject.alert.notify.DiscordChannel
import xyz.junproject.alert.notify.FallbackNotifier
import xyz.junproject.alert.notify.MailChannel
import xyz.junproject.alert.notify.NotificationChannel
import xyz.junproject.alert.notify.SlackChannel
import xyz.junproject.alert.settings.MonitorRevisions
import xyz.junproject.alert.settings.TestSend
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.time.ZoneId

/** 조립 — 환경변수에서 연결 정보를 읽어 구성 요소를 엮는다. 채널 주소 같은 비밀값은 로그에 내지 않는다. */
@Configuration
class AlertConfiguration {
    private val log = LoggerFactory.getLogger("alert")

    /** 설정된 채널만 순서대로: 디스코드 → 슬랙 → 메일. 하나도 없으면 뜨지 않는다(알릴 수 없는 알림 서버는 의미가 없다). */
    @Bean
    fun notificationChannels(
        objectMapper: ObjectMapper,
        mailSender: ObjectProvider<JavaMailSender>,
        @Value("\${alert.discord-webhook-url:}") discordWebhookUrl: String,
        @Value("\${alert.slack-webhook-url:}") slackWebhookUrl: String,
        @Value("\${alert.mail-from:}") mailFrom: String,
        @Value("\${alert.mail-to:}") mailTo: String,
    ): List<NotificationChannel> {
        val channels = mutableListOf<NotificationChannel>()
        if (discordWebhookUrl.isNotBlank()) channels += DiscordChannel(discordWebhookUrl, objectMapper)
        if (slackWebhookUrl.isNotBlank()) channels += SlackChannel(slackWebhookUrl, objectMapper)
        val sender = mailSender.ifAvailable
        if (mailFrom.isNotBlank() && mailTo.isNotBlank() && sender != null) channels += MailChannel(sender, mailFrom, mailTo)
        check(channels.isNotEmpty()) { "발송 채널이 하나도 설정되지 않았다(DISCORD_WEBHOOK_URL·SLACK_WEBHOOK_URL·MAIL_*)" }
        log.info("alert:alert:channels in order: {}", channels.joinToString(" → ") { it.name })
        return channels
    }

    @Bean
    fun fallbackNotifier(channels: List<NotificationChannel>) = FallbackNotifier(channels)

    /** 기록용 파일 DB. 열지 못하면 기록 없이 뜬다 — 감시와 발송이 먼저다. */
    @Bean
    fun incidentStore(@Value("\${alert.data-path:data/alert.db}") dataPath: String): StoreHolder = try {
        File(dataPath).absoluteFile.parentFile?.mkdirs()
        val dataSource = SingleConnectionDataSource("jdbc:sqlite:$dataPath", true)   // 연결 하나 — 접근은 IncidentStore 가 한 번에 하나씩으로 묶는다
        StoreHolder(IncidentStore(JdbcTemplate(dataSource)))
    } catch (error: Exception) {
        log.error("alert:alert:incident store unavailable — running without history: {}", error.message)
        StoreHolder(null)
    }

    /**
     * 무중단 배포의 자리 이름(compose 가 준다)과, 지금 어느 자리가 요청을 받는지 물어볼 프록시 주소.
     * 자리 이름이 없으면 단독 실행으로 보고 항상 활성. 이름은 있는데 물어볼 주소가 없으면 뜨지 않는다.
     */
    @Bean
    fun activeSlot(
        @Value("\${alert.slot:}") slot: String,
        @Value("\${alert.slot-probe-url:}") slotProbeUrl: String,
    ): ActiveSlot {
        if (slot.isBlank()) return ActiveSlot.always()
        require(slotProbeUrl.startsWith("http://") || slotProbeUrl.startsWith("https://")) {
            "ALERT_SLOT 이 설정됐는데 ALERT_SLOT_PROBE_URL 이 http(s) 주소가 아니다"
        }
        log.info("alert:alert:slot {} — active only while the proxy serves this slot", slot)
        return ActiveSlot(slot, HttpServingSlotCheck(slotProbeUrl))
    }

    /**
     * 감시 대상의 판. 주소 설정(`MONITOR_*_URL`)은 앱의 설정에서 읽는다 — 운영에서는 OS 환경 변수가 그 안에 든다.
     * 고를 수 있는 이름은 뜰 때 한 번 정한다(설정은 다시 떠야 바뀐다).
     */
    @Bean
    fun monitorRevisions(
        environment: ConfigurableEnvironment,
        objectMapper: ObjectMapper,
        notifier: FallbackNotifier,
        storeHolder: StoreHolder,
        @Value("\${alert.monitors-file:classpath:monitors.yml}") monitorsFile: Resource,
    ): MonitorRevisions {
        val names = environment.propertySources.filterIsInstance<EnumerablePropertySource<*>>().flatMap { it.propertyNames.asList() }.toSet()
        val lookup: (String) -> String? = { name -> environment.getProperty(name) }
        return MonitorRevisions(storeHolder.store, MonitorRevisions.addressVariablesOf(names, lookup),
            { monitorsFile.getContentAsString(StandardCharsets.UTF_8) }, lookup, notifier, objectMapper,
            builtInWatchNames = listOfNotNull(observeUndeliveredWatch(environment)?.name))
    }

    /** 관측 서버의 미발송 감시 — 기존 `observe` 감시의 주소 설정(`MONITOR_OBSERVE_URL`)이 http(s) 주소일 때만 */
    private fun observeUndeliveredWatch(environment: ConfigurableEnvironment) =
        ObserveUndeliveredWatch.definitionFor(environment.getProperty(ObserveUndeliveredWatch.ADDRESS_VARIABLE))

    /** 미발송 감시의 기준(초) — 양의 정수가 아니면 기본값으로 뜨고 error 한 줄(설정의 오타가 감시 전체를 멈추지 않게) */
    private fun undeliveredThreshold(value: String): Duration {
        val seconds = value.trim().toLongOrNull()?.takeIf { it > 0 }
        if (seconds != null) return Duration.ofSeconds(seconds)
        log.error("alert:alert:ALERT_OBSERVE_UNDELIVERED_SECONDS is not a positive whole number — using {} seconds",
            ObserveUndeliveredWatch.DEFAULT_THRESHOLD.seconds)
        return ObserveUndeliveredWatch.DEFAULT_THRESHOLD
    }

    @Bean
    fun monitorRound(
        objectMapper: ObjectMapper,
        notifier: FallbackNotifier,
        storeHolder: StoreHolder,
        activeSlot: ActiveSlot,
        revisions: MonitorRevisions,
        environment: ConfigurableEnvironment,
        @Value("\${alert.observe-undelivered-seconds:600}") undeliveredSeconds: String,
    ): MonitorRound {
        // 판으로 뜨면 파일을 읽지 않는다. 파일로 떠야 하는데 형식이 틀리거나 가리킨 설정이 없으면 여기서 예외 → 기동 실패(조용히 대상을 빼지 않는다)
        val monitorSet = revisions.startingSet()
        log.info("alert:alert:watching {} monitors (revision {}): {}", monitorSet.definitions.size, monitorSet.revision ?: "file",
            monitorSet.definitions.joinToString(", ") { it.name })
        val threshold = undeliveredThreshold(undeliveredSeconds)
        val builtInWatches = listOfNotNull(observeUndeliveredWatch(environment))
        if (builtInWatches.isEmpty()) log.warn("alert:alert:{} not set — observe undelivered alerts are not watched", ObserveUndeliveredWatch.ADDRESS_VARIABLE)
        else log.info("alert:alert:watching observe undelivered alerts — problem after {} seconds", threshold.seconds)
        return MonitorRound(monitorSet.definitions, HttpMonitorProbe(objectMapper, undeliveredThreshold = threshold), MonitorTracker(), notifier,
            storeHolder.store, activeSlot = activeSlot, monitorSet = monitorSet, monitorSetSource = revisions, builtInWatches = builtInWatches)
    }

    /** `alert.db` 의 하루 백업 — 데이터 폴더(`alert.data-path` 의 부모) 아래 `backup/` 에 */
    @Bean
    fun databaseBackup(
        storeHolder: StoreHolder,
        notifier: FallbackNotifier,
        @Value("\${alert.data-path:data/alert.db}") dataPath: String,
    ) = DatabaseBackup(storeHolder.store, Path.of(dataPath).toAbsolutePath().parent.resolve(DatabaseBackup.FOLDER),
        ZoneId.of(AlertSchedule.SUMMARY_ZONE), notifier)

    @Bean
    fun eventIntake(notifier: FallbackNotifier, storeHolder: StoreHolder) = EventIntake(notifier, storeHolder.store)

    /** 시험 발송 — 같은 채널 부품을 쓰되 발송기(FallbackNotifier)를 거치지 않는다(실패한 시험 알림이 미발송 보관함에 들어가지 않게). */
    @Bean
    fun testSend(channels: List<NotificationChannel>, storeHolder: StoreHolder) = TestSend(channels, storeHolder.store)
}

/** 기록 저장소가 없을 수도 있다는 것을 타입으로 드러낸다 */
class StoreHolder(val store: IncidentStore?)
