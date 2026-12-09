package xyz.junproject.alert.monitor

/**
 * 도는 판 — 이 자리가 지금 감시에 쓰는 목록과 그 출처. 바뀌지 않는 값 하나로 묶어 참조 하나로 갈아 끼운다
 * (감시 바퀴와 HTTP 가 한 번 읽어 쓰면 서로 다른 판의 칸이 섞이지 않는다).
 */
data class MonitorSet(
    val definitions: List<MonitorDefinition>,
    /** 판 번호 — 감시 파일(`monitors.yml`)로 돌면 null */
    val revision: Int? = null,
    /** 이름 → 가린 주소(주소 설정의 이름 + 경로) */
    val maskedAddresses: Map<String, String> = emptyMap(),
    /** 비상 설정으로 도는 까닭(`store_unavailable` · `revision_unresolvable` · `seed_unconvertible`) — 아니면 null */
    val emergencyReason: String? = null,
)

/** 바퀴를 시작할 때 다음 도는 판을 정한다(바뀌지 않으면 받은 값 그대로) — 감시를 맡은 자리의 바퀴만 부른다 */
fun interface MonitorSetSource {
    fun next(current: MonitorSet): MonitorSet
}
