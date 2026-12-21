# 스테이징 장애 주입 (Docker Desktop k8s)

운영 k8s 매니페스트(`k8s/`, `k8s/infra/`, `observability/k8s/`)를 그대로 쓰고, 인박스 장애 주입에 필요한 것만 띄운다. 결과는 [../RESULTS.md "스테이징 장애 주입 (k8s)"](../RESULTS.md).

- 띄우는 것: payment-service · mysql-payment · redis-cache · redis-core · kafka, 관측은 Alloy · kube-state-metrics → Grafana Cloud(`env=staging`)
- 운영과 다른 점은 `kustomization.yaml`과 `monitoring/kustomization.yaml`의 patches뿐이다(다른 서비스 삭제, 노드 라벨 · 이미지 받기 로그인 제거, 저장소 클래스 `hostpath`, Kafka · Alloy 메모리, env 이름). 운영 파일은 건드리지 않는다.
- overlay가 `k8s/` 안에 있으면 kustomize가 순환 참조로 거부해서 여기(`loadtest/staging/`)에 둔다.
- 이 DB · Kafka는 시험 전용이다. `inject.ps1`은 결제 · 지갑 · 인박스를 비운다.

## 1. 띄우기

```powershell
kubectl config use-context docker-desktop
docker build --build-arg SERVICE=payment-service -t cartmate-payment-service:staging .
pwsh loadtest/staging/create-secrets.ps1          # 앱 Secret (무작위 값, 이미 있으면 그대로)
kubectl apply -k loadtest/staging
pwsh loadtest/staging/create-secrets.ps1 -Cloud   # Grafana Cloud 토큰 직접 입력 (화면에 안 보임)
kubectl apply -k loadtest/staging/monitoring
kubectl -n cartmate rollout restart deploy/payment-service   # Alloy를 띄운 뒤 앱 재시작(지표 전송)
```

- Cloud 토큰: Cloud 포털 → Access Policies → `cartmate-alloy` → Add token (만료 짧게, 시험 뒤 삭제). `GC_*_URL` · `GC_*_USER`는 `loadtest/.env`에서 읽는다.
- 확인: Grafana Cloud Explore → `inbox_pending_events{env="staging"}`
- Docker Desktop VM 메모리(약 3.7GB)가 빠듯하다. 다른 컨테이너는 `docker stop`으로 멈춘다(지우지 않음).

## 2. 알림이 팀 채널로 가지 않게 (Grafana Cloud, 한 번만)

- 로그 알림 3개는 `env!~"loadtest|staging"`이라 스테이징 로그로 울리지 않는다.
- 인박스 적체 알림은 `max by (job, env)`라 알림에 `env` 라벨이 남는다.
- Alerting → Notification policies → 하위 정책 **맨 앞에** `env = staging` → 받는 곳 `empty`(보내지 않음)를 넣는다. 팀 정책(`grafana_folder = CartMate` → `discord-cartmate`)보다 앞이어야 한다. 알림 상태 기록은 그대로 남는다(알림 규칙 → History).

## 3. 이벤트 넣기

```powershell
pwsh loadtest/staging/watch.ps1 -Out phase.csv     # 다른 창: 5초마다 DB 인박스 상태 기록 (Ctrl+C로 끝)
pwsh loadtest/staging/inject.ps1 -Count 300        # 초기화 → 결제 300건(k6) → 주문 취소 이벤트 → Kafka
```

- 수는 작게(수백 건). 12-21에 2,000건을 넣었더니 쌓인 일을 처리하는 동안 CPU가 모자라 liveness probe(timeout 1초)로 앱이 한 번 더 재시작돼, 장애가 두 번 겹쳤다.
- `shedlock` 행은 앱이 떠 있을 때 지우지 않는다. ShedLock은 행이 있다고 기억한 뒤 UPDATE만 해서, 지우면 잠금을 영영 못 얻고 처리가 멈춘다.

## 4. 장애 주입

`shedlock` 시각은 **UTC**, `inbox_event.received_at`은 KST다. 잠금 시각은 꼭 `UTC_TIMESTAMP()`로 쓴다(`NOW()`로 쓰면 9시간 어긋난다).

DB 명령은 이렇게 실행한다(비밀번호는 파드 안 환경 변수로만 쓴다).

```powershell
kubectl -n cartmate exec mysql-payment-0 -- sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" cartmate_payment -e "<SQL>"'
```

### 1단계: 처리 중 앱 강제 종료 → 짧은 정지에는 알림이 울리지 않아야 한다

1. 이벤트를 넣고, 처리기가 잠금을 잡고 있을 때(아래 값이 60보다 크고 대기 > 0) 죽인다.
   ```sql
   SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(), lock_until),
          (SELECT COUNT(*) FROM inbox_event WHERE status <> 'PROCESSED')
   FROM shedlock WHERE name = 'inboxProcessor';
   ```
2. 결제 컨테이너를 SIGKILL로 죽인다(프로세스가 갑자기 죽는 경우. kubelet이 같은 파드에서 다시 띄움).
   ```bash
   docker kill $(docker ps --format '{{.Names}}' | grep '^k8s_payment-service_payment-service')
   ```
3. 죽은 앱의 잠금(`lockAtMostFor` 5분)이 풀릴 때까지 처리가 멈춘다. 유효 조건: 재시작 1번뿐(`kubectl describe pod`에 probe 재시작 없음).

### 2단계: 앱은 살리고 처리만 멈춤 → 약 7분 뒤 알림이 울려야 한다

```sql
-- 잠금을 15분 잡기 (넣기 전에)
UPDATE shedlock SET lock_until = UTC_TIMESTAMP(3) + INTERVAL 15 MINUTE, locked_at = UTC_TIMESTAMP(3),
       locked_by = 'fault-injection' WHERE name = 'inboxProcessor';
-- 알림(Alerting) 확인 뒤 풀기
UPDATE shedlock SET lock_until = UTC_TIMESTAMP(3) WHERE name = 'inboxProcessor' AND locked_by = 'fault-injection';
```

- 잠그고 5초 뒤 `SELECT lock_until, locked_by FROM shedlock WHERE name='inboxProcessor'`로 값이 그대로인지 본다(처리기가 그 순간 돌고 있었다면 덮어쓸 수 있다).
- 앱을 0개로 줄이는 방법은 쓰지 않는다. 지표를 앱이 직접 내서, 앱이 없으면 값이 NaN → 알림 `noData = OK`라 울리지 않는다.

## 5. 내리기

```powershell
kubectl delete -k loadtest/staging/monitoring
kubectl delete -k loadtest/staging
kubectl -n cartmate get pvc     # 남은 PVC(Kafka · MySQL · Redis 데이터). 필요 없으면 kubectl -n cartmate delete pvc --all
```

- `monitoring/`은 Namespace까지 들고 있어서 `delete -k`가 `monitoring` 네임스페이스와 그 안의 Secret(Cloud 토큰)까지 지운다. `cartmate` 네임스페이스와 앱 Secret은 남는다(`kubectl delete ns cartmate`로 정리).
- 시험용 Cloud 토큰은 Cloud 포털에서도 지운다.
- Grafana Cloud의 `env = staging` 정책은 남겨도 된다(스테이징이 없으면 아무 일도 안 함).
