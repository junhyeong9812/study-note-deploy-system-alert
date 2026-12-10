package xyz.junproject.alert.settings

import tools.jackson.databind.ObjectMapper
import java.nio.file.Path

/**
 * 테스트 하나의 실험대 — 가짜 감시 대상 · 가짜 디스코드 · DB 파일 하나 · 주소 설정 묶음을 두고, 그 위에 앱을 띄운다.
 * 주소 설정의 이름 → 가짜 대상의 머리(표식)는 [heads].
 */
class RevisionLab(val directory: Path) : AutoCloseable {
    val targets = FakeTargets()
    val receiver = FakeWebhookReceiver(SettingsMarkers.DISCORD_PATH, okStatus = 204)
    val refusedPort = closedPort()
    val dataPath: Path = directory.resolve("alert.db")
    private val started = java.util.concurrent.CopyOnWriteArrayList<AlertInstance>()
    private val databases = java.util.concurrent.CopyOnWriteArrayList<RawDatabase>()
    private val mapper = ObjectMapper()

    /** 감시 대상 이름 → 그 대상이 쓰는 가짜 대상의 머리 */
    val heads = mapOf("alpha" to "alpha-Wq", "beta" to "beta-Xr", "gamma" to "gamma-Ys", "delta" to "delta-Vn")

    /**
     * 이 서버의 설정에 넣는 이름들. 고를 수 있는 것: ALPHA · BETA · GAMMA · DELTA · REFUSED(연결 거절).
     * 고를 수 없는 것: 빈 값 · http(s) 아닌 값 · 꼴이 다른 이름 · 채널 비밀값 · 자리 확인 주소(값은 모두 표식).
     */
    val variables: Map<String, String> = linkedMapOf(
        "MONITOR_ALPHA_URL" to targets.base("alpha-Wq"),
        "MONITOR_BETA_URL" to targets.base("beta-Xr"),
        "MONITOR_GAMMA_URL" to targets.base("gamma-Ys"),
        "MONITOR_DELTA_URL" to targets.base("delta-Vn"),
        "MONITOR_REFUSED_URL" to "http://127.0.0.1:$refusedPort/marker-refused-Zt",
        "MONITOR_EMPTY_URL" to "",
        "MONITOR_FTP_URL" to "ftp://${RevisionMarkers.UNUSED_HOST}/marker-ftp-Ab",
        "MONITOR_NOSUFFIX" to "http://${RevisionMarkers.UNUSED_HOST}/marker-nosuffix-Bc",
        "DISCORD_WEBHOOK_URL" to receiver.url,
        "ALERT_SLOT_PROBE_URL" to "http://${RevisionMarkers.UNUSED_HOST}/marker-slot-De",
    )

    val selectable = listOf("MONITOR_ALPHA_URL", "MONITOR_BETA_URL", "MONITOR_GAMMA_URL", "MONITOR_DELTA_URL", "MONITOR_REFUSED_URL")
    val notSelectable = listOf("MONITOR_EMPTY_URL", "MONITOR_FTP_URL", "MONITOR_NOSUFFIX", "DISCORD_WEBHOOK_URL", "ALERT_SLOT_PROBE_URL", "HOME",
        "MONITOR_MISSING_URL")

    fun start(
        yaml: String = SEED_YAML,
        without: Set<String> = emptySet(),
        dataPath: Path = this.dataPath,
        slot: String = "",
        slotProbeUrl: String? = null,
    ): AlertInstance {
        val instance = AlertInstance.start(AlertSetup(dataPath, yaml, variables - without, receiver, slot, slotProbeUrl))
        started += instance
        return instance
    }

    fun db(path: Path = dataPath): RawDatabase = RawDatabase(path).also { databases += it }

    /** 대상 [name] 의 [path] 를 [behavior] 로 */
    fun set(name: String, path: String, behavior: FakeTargets.Behavior) = targets.set(heads.getValue(name), path, behavior)

    /** 가짜 디스코드가 받은 글들 */
    fun discordTexts(): List<String> = receiver.bodies.map { mapper.readTree(it).path("content").asString() }

    fun forbidden() = forbiddenFor(targets, refusedPort)

    override fun close() {
        started.forEach { runCatching { it.close() } }
        databases.forEach { runCatching { it.close() } }
        targets.close()
        receiver.close()
    }

    companion object {
        /** 씨앗이 되는 감시 파일 — 두 줄 모두 `${MONITOR_*_URL}` + 허용 경로 */
        const val SEED_YAML = "monitors:\n" +
            "  - { name: alpha, url: \"\${MONITOR_ALPHA_URL}/health\" }\n" +
            "  - { name: beta,  url: \"\${MONITOR_BETA_URL}/health\", expect: components }\n"

        fun yaml(vararg lines: String) = "monitors:\n" + lines.joinToString("") { "  - $it\n" }
    }
}
