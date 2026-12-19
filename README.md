# study-note-deploy-system-alert

알림 서버 — 서비스가 죽거나, 의존 서비스가 안 되거나, 배포가 실패하면 사람에게 알린다. Kotlin · Spring Boot.

```
감시 대상(front · backend · llm · 배포 시스템 · 관측 서버 · 어드민 · Claude 실행 자리 · 실습 채점 러너)  ◀── 30초마다 확인 ── 알림 서버 ──▶ 디스코드 → (실패 시) 슬랙 → (실패 시) 메일
다른 서버(ci-cd 등) ── POST /events ──────────────────────────────▶    │
집 밖의 감시자(엣지) ── 알림 서버가 죽으면 직접 알린다                    └── 매일 09:00 요약
```

## 판정

- 30초마다 모든 대상을 동시에 확인한다(대상별 시간 제한 5초, 한 바퀴 10초). 느린 대상이 다른 대상을 붙잡지 않는다.
- **3번 연속 실패하면** 알린다(약 1분 30초). 한두 번의 실패로는 알리지 않는다.
- 복구되면 끊긴 시간과 함께 알리고, 계속 죽어 있으면 1시간마다 다시 알린다.
- 같은 바퀴에 여러 대상이 죽으면 알림 하나로 묶는다.
- 재시작해도 이미 알린 장애를 다시 알리지 않는다. 재시작 직후에는 3번 확인하기 전까지 알리지 않는다.
- 스스로 시작하는 주기 호출 둘(대상 확인 · 활성 자리 확인)은 호출마다 새 추적 ID 를 `X-Request-Id`(16진수 소문자 32자)로 싣는다 — 받는 쪽 nginx 의 접속 기록에 남는다. 바깥 호출(디스코드 · 슬랙 웹훅 · 메일)에는 싣지 않는다. 알려진 것: 알림 서버가 받는 요청의 로그는 아직 들어온 ID 를 쓰지 않는다.
- 같은 두 호출은 호출자 `X-Caller-Service: alert`(코드의 상수)도 싣는다 — 감시는 우리 서비스일 때만(앞에 nginx 가 없는 `claude-runner` · `practice-runner` 는 빼고), 자리 확인은 늘. 들어온 값을 옮기지 않고, 웹훅 · 메일에는 싣지 않는다.

## 감시 대상

감시 대상은 `alert.db` 의 **판(revision)** 으로 저장된다. 판 한 줄은 이름 · 주소 설정의 이름(`MONITOR_*_URL`) · 경로 · 정상의 기준(`status` · `components`)이고, 주소 = 그 설정의 값 + 경로다(경로는 치환하지 않는다). 어드민의 "알림 설정" 화면이 아래의 판 경로로 더하고 · 고치고 · 빼고 · 앞 판으로 되돌린다.

- 판은 덧붙이기만 한다(누가 · 언제 · 목록 전체). 되돌리기는 앞 판의 목록으로 새 판을 만든다. 새 판은 **다음 감시 바퀴(30초 안)** 에 켜진다 — 그때 설정 변경 알림이 한 번 나가고(누가 · 더한 것 · 뺀 것 · 고친 것), 뺀 대상의 진행 중 장애는 "감시에서 뺌"으로 그 알림에 실린 채 닫힌다. 남는 대상의 연속 실패 수 · 진행 중 장애는 이어진다.
- 주소 설정은 서버 `.env` 에 먼저 있어야 고를 수 있다(값이 비지 않은 http(s) 주소인 `MONITOR_*_URL` 만). 새 서비스를 감시하려면 `.env` 에 그 주소를 더하고 다시 띄운 뒤 화면에서 고른다.
- 판이 하나도 없으면 처음 뜰 때 `src/main/resources/monitors.yml` 의 목록이 1번 판(씨앗)이 된다 — 파일의 모든 줄이 `${MONITOR_*_URL}` + 경로의 꼴일 때만(아니면 파일로 돌고 `GET /settings` 에 `emergency_reason = seed_unconvertible`).
- **판이 있으면 `monitors.yml` 을 고쳐도 감시는 바뀌지 않는다** — 파일은 씨앗과 비상용이다. 저장소(`alert.db`)를 쓸 수 없거나 이 서버에서 풀리는 판이 없을 때만 파일로 돌고, 그 사실을 `GET /settings` 의 `emergency` · `emergency_reason` 에 드러낸다(`/health` 는 그대로). 판이 없을 때 파일의 형식이 틀리거나 가리킨 환경변수가 없으면 뜨지 않는다.
- **판을 쓰기 전의 이미지로 되돌리면 감시 대상이 `monitors.yml` 의 목록으로 돌아간다**(옛 이미지는 판을 모른다) — 화면에서 더한 대상은 감시에서 빠지고 뺀 대상은 돌아온다. 되돌린 뒤 `GET /monitors` 로 목록을 확인한다.
- 앞 이미지로 되돌렸다가 다시 올리면, 그 사이 남은 판 대상의 DOWN 기록을 이어받아 가짜 복구(또는 "아직 응답 없음") 알림이 나갈 수 있다 — 다시 올린 뒤에도 `GET /monitors` 로 목록과 상태를 확인한다.
- 이름에 묶인 동작은 그대로다: `claude-runner` · `practice-runner` 는 `X-Caller-Service` 를 싣지 않는다(다른 이름으로 더한 바깥 대상에는 실린다).

`claude-runner`(Claude 실행 자리의 `/health`)는 죽음 · 토큰 없음 · 장부 못 씀과, 실제 호출이 3번 이어서 실패한 상태(`claude_failing` — 토큰의 만료가 이렇게 드러난다)를 200 이 아닌 답으로 낸다.

`practice-runner`(실습 채점 러너의 `/health`)는 Docker 엔진에 닿지 못함 · 채점 이미지 없음을 503 으로 낸다. 러너가 죽으면 연결이 되지 않아 같은 실패로 본다.

`observe-undelivered`(관측 서버의 미발송)는 판에 들지 않고 알림 서버가 스스로 더하는 감시다 — `MONITOR_OBSERVE_URL` 이 있으면 켜진다(없으면 꺼지고 warn 한 줄). 관측 서버의 `/health` 본문의 `metrics.oldest_undelivered_alert_age_seconds` 가 `ALERT_OBSERVE_UNDELIVERED_SECONDS`(기본 600) 이상이면 실패로 세고(미발송 건수 `metrics.undelivered_alerts` 가 0 이면 나이와 상관없이 정상 — 건수를 읽지 못하면 나이로 판정한다), 3번 이어지면 "관측 서버의 알림이 나가지 못하고 있다"(미발송 건수 · 가장 오래된 것의 나이 · 마지막 실패의 까닭)를 알린다 — 마지막 실패의 까닭은 `metrics.oldest_undelivered_alert_last_failure`(가장 오래된 미발송 줄의 실패 까닭)이고, 그 칸이 비었거나 없으면(옛 관측 서버) `metrics.last_dispatch_failure` 다(둘 다 판정에는 쓰지 않는다). 관측 서버에 닿지 못함 · 200 이 아님 · 나이 칸 `oldest_undelivered_alert_age_seconds` 가 없음(옛 관측 서버) · 수가 아님 · 음수(관측 서버가 나이를 읽지 못함)이면 판정하지 않고 저장하는 상태를 그대로 둔다 — 관측 서버가 죽은 것은 `observe` 감시가 알린다. 판정하지 못하는 동안 `GET /monitors` 에는 `UNKNOWN` 과 그 까닭으로 보인다(문제 중이면 `DOWN` 그대로). `GET /monitors` 와 하루 요약에는 다른 대상과 같은 꼴로 나오고, `GET /settings` 의 감시 대상 · 판에는 나오지 않는다. 판에 같은 이름(`observe-undelivered`)의 대상이 있어도 이 감시가 이긴다 — 판의 그 대상은 확인하지 않고, 알림 서버가 뜰 때와 판이 바뀌어 겹침이 생길 때 error 로그를 한 줄 남긴다.

## API

| 경로 | 인증 | 설명 |
|---|---|---|
| `GET /health` | 없음 | 감시 루프가 살아 있는가. `ok`(마지막 한 바퀴가 2분 안) · `starting`(뜬 지 2분 안) · `standby`(대기 자리, 200) · `stalled`(활성인데 멈춤, 503) |
| `POST /events` | `X-Alert-Secret` | 다른 서버가 알릴 일을 보낸다: `{source, kind, severity, key, title, detail}`. 같은 `key` 는 10분에 한 번만 발송 |
| `GET /monitors` | `X-Alert-Secret` | 대상별 현재 상태 |
| `GET /incidents?limit=` | `X-Alert-Secret` | 알린 일의 기록(30일 보관) |
| `GET /settings` | `X-Alert-Settings-Secret` | 지금 설정 — 감시 대상(이름 · 기준 · 가린 주소: 환경 변수 이름과 경로만 — 도는 판에서) · 채널(종류 · 설정됨 · 순서) · 규칙 · 맡은 자리 여부 · `revision`(도는 판, 파일로 돌면 null) · `latest_revision`(저장된 최신) · `emergency` · `emergency_reason` · `address_variables`(고를 수 있는 주소 설정의 이름). 비밀값 · 호스트 · IP · 포트는 내지 않는다 |
| `POST /settings/test-send` | `X-Alert-Settings-Secret` | `{requested_by}`(200자까지). 설정된 채널마다 따로 한 번 시험 알림을 보내고 채널별 결과를 답한다. 사건 · 미발송 보관함에 남지 않는다. 두 자리를 합쳐 30초에 한 번(넘으면 429) |
| `GET /settings/revisions` | `X-Alert-Settings-Secret` | 최근 50판(번호 내림차순): 번호 · 언제 · 누가 · 대상 수 · 앞 판과의 차이(더함 · 뺌 · 고침) · 적용 여부 |
| `GET /settings/revisions/{id}` | `X-Alert-Settings-Secret` | 그 판의 목록(이름 · 주소 설정 · 경로 · 기준 · 가린 주소). 없으면 404 |
| `POST /settings/revisions` | `X-Alert-Settings-Secret` | `{requested_by, base_revision, monitors[]}` — 새 판. `base_revision` 은 지금의 `latest_revision`(판이 없으면 0) — 다르면 409 `stale_revision`. 틀린 칸은 422 `errors[]`(index · field · code) — 아무것도 저장하지 않는다. 같은 목록이면 422 `no_change` |
| `POST /settings/revisions/{id}/restore` | `X-Alert-Settings-Secret` | `{requested_by, base_revision}` — 그 판의 목록으로 새 판(검사는 새 판과 같다) |
| `POST /settings/monitors/probe` | `X-Alert-Settings-Secret` | `{address_variable, path, expect}` — 한 번 불러 본 결과 `{healthy, reason}`(기한 3초 · 저장 · 알림 없음). 이 자리에서 5초에 한 번(넘으면 429) |
| `POST /admin/drain` | 자리의 로컬 포트로만 | 무중단 배포의 정리 알림 — 구 자리가 곧바로 감시를 내려놓는다 |

## 무중단 배포와 활성 자리

배포 중에는 두 자리(blue·green)가 잠시 함께 떠 있다. 감시·발송·요약은 **프록시(nginx)가 실제로 요청을 보내는 자리 하나만** 한다 — 같은 알림이 두 번 가지 않고, 아무도 감시하지 않는 공백도 생기지 않게.

- 각 자리는 매 바퀴 프록시의 `X-Deploy-Slot` 을 보고 자기 자리면 감시하고, 아니면 대기한다(`standby`).
- 대기에서 활성이 될 때 기록에서 직전의 DOWN 상태와 못 보낸 알림을 이어받는다. 앞 자리가 이미 알린 장애·복구를 다시 알리지 않는다.
- `/admin/drain` 은 구 자리를 곧바로 대기로 내린다. 전환이 되돌려져 프록시가 여전히 그 자리로 보내면 다음 바퀴에 다시 맡는다.
- 프록시에 물어볼 수 없으면 직전 판단을 유지한다. 뜬 뒤 2분 동안 한 번도 묻지 못하면 스스로 맡는다(알리지 않는 쪽보다 알리는 쪽으로 실패).
- 사건(`/events`)은 받은 자리가 처리한다. 같은 key 의 10분 억제는 기록으로 판단하므로 자리가 바뀌어도 이어진다.

## 독립성

- 다른 DB 서버나 Redis 에 기대지 않는다. 기록은 파일(SQLite, `data/alert.db`)이고, 기록에 실패해도 감시와 발송은 계속한다.
- 발송은 전용 스레드가 한다 — 채널이 느리거나 죽어도 다음 바퀴와 사건 접수가 밀리지 않는다.
- 알림은 채널마다 그 채널의 꼴로 꾸며 나간다 — 디스코드는 임베드(심각도 색 · "이름: 값" 줄은 칸), 슬랙은 블록, 메일은 HTML(글자 본문을 함께 싣는다). 채널의 한도를 넘는 글은 자르고 잘렸다고 적는다. 바깥에서 온 글은 멘션과 링크로 풀리지 않게 막는다(디스코드는 멘션을 끄고 `\ [ ]` 를 막는다 — 상대 시각 `<t:…>` · 채널 알약 · 작은 글 · 스포일러 같은 꾸밈은 그대로 그려진다, 핑은 나가지 않는다 · 슬랙은 `& < >` 를 막고 자동 풀기를 끈다). 채널이 꾸민 본문을 400 으로 거절하면 같은 채널에 글자 본문으로 한 번 다시 보낸다(그 밖의 실패에는 다시 보내지 않는다). 메일의 HTML 을 만들다 실패하면 글자 메일로 보낸다.
- 모든 채널이 실패한 알림은 버리지 않고 보관했다가 다음 바퀴에 다시 보낸다(상한 200건, 넘으면 오래된 것부터 버리고 error 로그). 재시작해도 최근 24시간의 미발송 건은 기록에서 되살린다.
- 채널 주소 같은 비밀값은 서버 `.env` 에만 둔다. `.env.example` 에 항목 이름이 있다.
- `/settings` 경로들은 여럿이 쓰는 `ALERT_SECRET` 이 아니라 `ALERT_SETTINGS_SECRET`(어드민과 알림 서버만)으로 연다. 비어 있으면 늘 거절하고, 앱과 다른 경로는 그대로 돈다. 판을 만들거나 되돌리는 것도 이 비밀값으로만 된다.
- 감시의 실패 사유는 상태 코드와 대상이 답한 상태 글 · 구성 요소의 이름 · 시간 제한 문구, 아니면 고정 낱말(`unreachable` · `failed`)이다 — 예외의 문구(풀어 쓴 주소가 들 수 있다)는 싣지 않는다.

## 백업 (`alert.db`)

- **어디에 · 언제 · 몇 개**: 매일 04:10(KST) 감시를 맡은 자리가 데이터 폴더(`ALERT_DATA_PATH` 의 폴더 — 운영은 `./data`)의 `backup/alert-YYYYMMDD.db`(날짜는 KST)에 사본을 만든다. 그날의 사본과 그보다 앞의 날짜 여섯, 모두 일곱 개를 남긴다. 지우는 것은 `backup/` 바로 안의 `alert-YYYYMMDD.db` 꼴 평범한 파일뿐이다(다른 이름 · 하위 폴더 · 링크는 그대로). 같은 날 다시 돌면 그날의 파일을 갈아 쓴다.
- 사본은 도는 중의 일관된 모습이다(SQLite `VACUUM INTO` — 커밋된 것만). 임시 이름(`.alert-YYYYMMDD.db.<무작위>.tmp`)에 다 쓰고, 따로 열어 **적용된 판이 한 줄 이상** 읽히는지 본 뒤에 그날의 이름으로 바꾼다 — 반쯤 쓴 파일이나 확인에서 떨어진 사본은 그날의 이름을 얻지 못하고, 같은 날의 앞 사본은 그대로 남는다.
- 실패는 error 로그 한 줄(실패마다)과 알림 한 건(사건 `backup_failed` — 같은 날은 한 번)으로 드러나고, 감시와 기록은 그대로 돈다. 대기 자리는 하지 않고, 저장소 없이 뜬 자리는 warn 한 줄로 건너뛴다. 로그 · 알림에는 갈래 낱말과 `backup/` 아래의 이름만 실린다(절대 경로 · 예외의 문구 없음).
- **끄는 법 · 시각 바꾸기**: `.env` 에 `ALERT_BACKUP_CRON=`(빈 값) 또는 `ALERT_BACKUP_CRON=-` 이면 끔, `ALERT_BACKUP_CRON=0 10 4 * * *` 꼴(여섯 칸: 초 분 시 일 월 요일 · KST)이면 그 시각. 다시 띄워야 반영된다. 꼴이 틀린 값(다섯 칸 등)이면 알림 서버는 뜨고 백업만 예약되지 않는다 — error 한 줄(뜰 때 · 자리마다)과 `schedule_invalid` 알림 한 건(그 자리가 처음 감시를 맡을 때 · 떠 있는 동안 한 번).

### 도는지 확인하는 법

- `ls -l data/backup/` — 오늘(KST) 날짜의 `alert-YYYYMMDD.db` 가 있고 시각이 04:10 무렵인가, 일곱 개 안팎인가.
- 로그: `docker logs alert-app-blue 2>&1 | grep 'backup written'`(맡은 자리의 이름으로) — `backup written: backup/alert-YYYYMMDD.db (kept 7 · removed n)`.
- **백업이 아예 돌지 않은 날은 알림이 없다**(예약이 꺼짐 · 맡은 자리가 그 시각에 없었음 · 앱이 죽어 있었음). 실패 알림이 없다는 것이 백업이 됐다는 뜻은 아니다 — 가끔 위의 둘로 본다.

### 실패 알림의 갈래별로 볼 것

| 갈래 | 뜻 | 볼 것 |
|---|---|---|
| `folder_unwritable` | `backup/` 을 만들 수 없다 | `data/` 의 권한 · `backup` 이라는 이름의 파일이 막고 있지 않은가 |
| `copy_failed` | 사본을 쓰지 못했다 | 디스크 여유(`df -h`) · `backup/` 의 쓰기 권한 · `alert.db` 가 열리는가 |
| `copy_unreadable` | 쓴 사본에서 적용된 판이 읽히지 않는다 | 원본에 적용된 판이 있는가(`GET /settings` 의 `revision` · `emergency_reason`) · 원본이 깨지지 않았는가 |
| `rename_failed` | 다 쓴 사본을 그날의 이름으로 바꾸지 못했다 | 그날의 이름에 폴더 등 다른 것이 있지 않은가 · 권한 |
| `cleanup_failed` | **사본은 만들었고** 옛 사본을 지우지 못했다 | `backup/` 안 파일의 주인 · 권한 · 사본이 쌓이는 디스크 |
| `schedule_invalid` | `ALERT_BACKUP_CRON` 의 꼴이 틀려 예약되지 않았다(알림은 그 자리가 처음 감시를 맡을 때 한 번 — error 로그는 뜰 때) | `.env` 의 값을 여섯 칸으로 고치고 다시 띄운다 |

- warn `copies named after today`: 오늘보다 앞날인 이름(서버 시계가 앞섰던 흔적 · 손으로 둔 파일 · 날짜로 읽히지 않는 여덟 자리)의 사본이 있다. 일곱에 세지도 지우지도 않는다 — 필요 없으면 손으로 지운다.
- warn `is a symbolic link`: `backup/` 이 링크다. 사본은 링크 너머에 만들지만 정리하지 않는다(링크 너머의 파일을 지우지 않는다) — 사본이 쌓이므로 링크를 풀거나 손으로 지운다.
- 사본을 쓰던 중에 프로세스가 죽으면 `backup/.alert-*.tmp` 가 남는다. 저절로 지우지 않으므로 손으로 지운다(쓰는 중이 아닐 때 — 04:10 무렵을 피해).

### 되살리는 법

배포 중이 아닐 때 한다. 멈춰 있는 동안 집 밖의 감시자(엣지)가 알림 서버 끊김을 알린다 — 그 알림은 이 작업 때문이다.

1. 지금 떠 있는 자리를 적어 두고(`docker ps --filter name=alert-app`) 멈춘다 — `docker compose stop alert-blue alert-green`.
2. 원본 세 파일 `alert.db` · `alert.db-wal` · `alert.db-shm` 을 **함께** 다른 곳으로 옮겨 둔다(컨테이너가 root 라 `sudo`). `-wal` · `-shm` 을 남겨 두면 옛 일지가 사본 위에 얹힌다.
   `sudo mkdir -p data/replaced && sudo mv data/alert.db data/alert.db-wal data/alert.db-shm data/replaced/`(없는 파일은 빼고)
3. 고른 사본을 복사하고 주인 · 권한을 옮겨 둔 원본과 같게 맞춘다:
   `sudo cp data/backup/alert-YYYYMMDD.db data/alert.db && sudo chown --reference=data/replaced/alert.db data/alert.db && sudo chmod --reference=data/replaced/alert.db data/alert.db`
4. **1에서 멈춘 그 컨테이너만** 그대로 다시 시작한다(`docker compose start alert-blue` 처럼 — `up -d` 는 `IMAGE_TAG` 없이 부르면 배포된 판이 아닌 이미지로 컨테이너를 다시 만들 수 있다. 두 자리를 함께 띄우지 않는다. 자리를 바꾸는 것은 ci-cd 저장소 README 의 "무중단 배포" 절차로). 그 사본에 **적용된 최신 판**의 감시 대상으로 뜨고, 사본 뒤에 생긴 판 · 사건 · 상태는 없다(`GET /settings` 의 `revision` · `GET /monitors` 로 확인).

### 디스크와 한계

- 디스크: DB 크기 × 7, 쓰는 동안은 임시 사본 하나가 더(× 8).
- 사본은 같은 디스크(같은 볼륨)에 있다 — 디스크가 통째로 죽거나 서버를 잃으면 함께 잃는다. 다른 서버로 옮기는 것은 아직 없다.
- 원본이 비거나 잘못된 채로(적용된 판은 있지만 기록이 사라진 DB 등) 일주일이 지나면 좋은 사본이 모두 밀려난다 — 이상을 알게 되면 먼저 `backup/` 의 사본을 다른 곳에 복사해 둔다.

## 구동

배포는 ci-cd 파이프라인이 한다(테스트 → 이미지 빌드 → 무중단 전환). 처음 올릴 때와 수동 조작은 ci-cd 저장소 README 의 "무중단 배포" 절을 따른다.

```
cp .env.example .env    # 값 채우기
mkdir -p deploy/active data
cp deploy/nginx/nginx.conf deploy/active/nginx.conf
cp deploy/nginx/upstream-blue.conf deploy/active/upstream.conf
docker compose up -d --build alert-blue nginx
```

- 로그: 표준 출력은 그대로이고, `LOG_REDIS_URL`(`redis://host:port`)이 있으면 같은 줄을 Redis Stream `LOG_STREAM`(기본 `logs`)에도 넣는다 — `XADD logs MAXLEN ~ 10000 * level <info|warning|error> line <requestId:server-name:message>`(관측 서버가 모은다). 서버 이름은 `SERVER_NAME`(compose 가 `alert`). 앱의 줄은 요청 ID `alert`, 라이브러리(Spring · Tomcat 등)의 줄은 `-` 에 `[로거 이름의 끝 낱말]` 을 붙이고, 예외가 있으면 스택을 줄 뒤에 잇는다. 로그를 남기는 스레드는 대기열(1024줄)에 넣고 바로 돌아오고 보내기는 일꾼 스레드 하나가 한다 — 대기열이 80% 넘게 차면 info 이하부터, 다 차면 모든 줄을 스트림에서 버린다(표준 출력에는 남는다). 연결 300ms, 연결 뒤의 쓰기 · 응답도 합쳐 300ms 가 지나면 소켓을 닫아 끊고, 정상 응답(항목 ID)이 아니면 실패로 세어 30초 동안 보내지 않는다(오류는 삼킨다) — Redis 가 없거나 느려도 감시는 그대로 돈다. 연결 300ms 는 주소가 IP 일 때의 값이다 — 호스트 이름의 이름 풀이에는 시간 제한이 없다(일꾼 스레드 안의 일이라 감시는 막지 않지만, 풀이가 멈추면 그동안 스트림 보내기가 멈추고 대기열이 차면 줄을 버린다). 비면 보내지 않는다. 쓸 수 있는 꼴은 `redis://host` · `redis://host:port`(포트가 없으면 6379)뿐이다 — 인증 · `rediss://` · DB 번호가 든 주소나 `redis://` 가 없는 값이면 보내지 않고, 뜰 때 표준 오류에 `log stream disabled: …` 한 줄을 남긴다(주소의 값은 싣지 않는다)(`src/main/resources/logback-spring.xml` · `log/LogStreamAppender.kt`).
- 접속 기록(nginx — 루트 프로젝트 `docs/cross-cutting/plans/2026-11-25/traffic-map/communication-protocol.md` 3절): 요청마다 표준 출력에 JSON 한 줄(14칸, `service` 는 `alert`). 접속 주소 · 쿼리 문자열 · 리퍼러 · User-Agent · 쿠키 · 인증 머리글은 싣지 않고, 경로는 첫 `?` 앞 1024자까지다. 오류 기록은 표준 오류(주소가 든다 — 수집하지 않는다). 도커 로그는 10MB × 3 으로 묶는다.
  - 요청 ID(`X-Request-Id`): 사설 대역 · 루프백에서 온 꼴(`^[A-Za-z0-9_-]{1,64}$`) 맞는 값만 믿고, 아니면 nginx 가 새로 만들어 앱에 넘기고 응답 머리글로 돌려준다. 호출자(`X-Caller-Service`)도 사설 대역의 아는 이름만 그대로, 나머지는 `outside` 로 덮어써 넘긴다 — 지도 표시용이지 인증이 아니다.
  - 배포: 이 변경을 병합 · 배포한 뒤 서버에서 한 번 `docker compose up -d --force-recreate nginx` 로 nginx 컨테이너를 다시 만든다(설정이 이미 반영된 서버에서는 그냥 `up -d` 가 다시 만들지 않는다). 다시 만드는 수 초 동안 연결이 끊기고, 열려 있던 긴 연결(채팅 스트림 · SSE)도 끊긴다 — 쓰는 사람이 없는 때에 한다. 다시 만들면 (가) 로그 크기 제한(10MB × 3)이 그때 걸린다(설정 복사 · reload 로는 걸리지 않는다) (나) 이전 형식으로 쌓인 접속 기록(방문자 주소 · 쿼리가 든 줄)이 컨테이너의 로그와 함께 지워진다 (다) reload 뒤 옛 워커가 끝날 때까지(`worker_shutdown_timeout`) 쓰던 옛 형식의 줄도 로그와 함께 지워진다.

테스트: `./gradlew test`

- PR 검사: `main` 을 향한 PR 을 열거나 새로 push 하거나 PR 의 대상 브랜치를 `main` 으로 바꾸면 `.github/workflows/pr-check.yml` 이 `docker build --target test .` 를 돈다 — 배포 때 ci-cd agent 가 도는 테스트와 같은 명령이다. 모든 PR 에서 돌고(경로 필터 없음), 같은 PR 의 새 push 는 앞선 실행을 취소한다. job 이름 `test` 가 `main` 보호 규칙의 필수 검사 이름이 되므로 바꾸면 규칙도 함께 바꾼다. 검사가 흔들려 빨강이면 그 실행의 "Re-run failed jobs" 로 다시 돌린다.
  - 한계: `pull_request` 는 PR 이 가져온 워크플로 파일로 돈다 — PR 이 `.github/workflows/` 를 바꿨으면 초록을 그대로 믿지 말고 그 변경을 사람이 읽는다(그 PR 이 검사 자체를 바꿨을 수 있다). 병합 뒤 서버의 배포도 같은 테스트를 다시 돌고 실패하면 배포하지 않는다 — 그 테스트가 잡는 결함은 `main` 에 들어가도 운영으로는 가지 않는다.
  - 명령은 배포 때와 같지만 의존성은 러너에서 매번 새로 받는다(서버는 이미지 층의 캐시를 쓴다) — 그래서 코드가 그대로인데 검사만 빨강일 수 있다. 다시 돌려도 빨강이면 테스트 출력에서 의존성의 판이 바뀌었는지부터 본다.
- `main` 의 보호: 저장소의 ruleset `main 보호`가 걸려 있다 — `main` 에는 PR 을 거쳐야 들어가고, 검사 `test`(GitHub Actions 가 낸 것)가 통과해야 병합된다. 승인 리뷰는 요구하지 않고 "브랜치가 최신이어야 함"도 끈다. 검사가 도는 중이거나 빨강인 PR 은 `gh pr merge` 가 거절한다.
  - 저장소 관리자는 우회할 수 있다(`gh pr merge --admin` · 관리자의 직접 push 는 경고만 뜨고 들어간다) — 급할 때의 출구이지 평소의 길이 아니다.
  - 보기: `gh api repos/<owner>/<repo>/rulesets` · 끄기: `gh api -X DELETE repos/<owner>/<repo>/rulesets/<id>`(다시 켜려면 같은 꼴로 새로 만든다). 워크플로 파일을 지울 때는 **규칙을 먼저 끈다** — 반대로 하면 필수 검사가 보고되지 않아 병합이 막힌다.

## 집 밖의 감시자 (`edge/watchdog.sh`)

알림 서버는 집 안에 있어서 집 전체나 자기 자신이 죽으면 스스로 알릴 수 없다. 엣지 서버에서 1분마다 이 스크립트를 돌려 사이트와 알림 서버를 직접 확인한다.

- 3번 연속(3분) 안 보이면 엣지가 디스코드로 직접 알리고, 다시 보이면 끊긴 시간을 알린다.
- 그보다 짧은 끊김은 알리지 않고 `outages.log` 에 시작·끝·길이만 남긴다(끊김 빈도를 재는 용도).
- 두 경로를 매번 따로 확인한다. 사이트가 안 보이는 동안에는 알림 서버 알림만 미룬다(집 전체가 끊기면 둘 다 실패하므로). 사이트가 돌아왔는데도 알림 서버가 안 보이면 그때 알린다.
- 알림 서버가 `standby` 로만 보이는 것도 실패로 센다(아무도 감시하지 않는 상태).
- 디스코드가 거절하면(4xx·5xx) 알렸다고 적지 않고 다음 실행에 다시 보낸다.

설치(엣지 서버에서):
```
sudo install -m 0755 watchdog.sh /usr/local/bin/alert-watchdog
sudo install -m 0600 /dev/null /etc/alert-watchdog.env     # HOME_TARGET · DISCORD_WEBHOOK_URL · ALERT_SECRET 를 적는다
sudo mkdir -p /var/lib/alert-watchdog
echo '* * * * * root /usr/local/bin/alert-watchdog' | sudo tee /etc/cron.d/alert-watchdog
```
