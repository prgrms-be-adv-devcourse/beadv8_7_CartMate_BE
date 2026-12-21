# 스테이징(Docker Desktop k8s)에 주문 취소 이벤트를 넣는다: 초기화 → 결제 준비(k6) → 이벤트 파일 → Kafka에 넣기
#   pwsh loadtest/staging/inject.ps1 -Count 2000
# 장애 주입(파드 강제 종료 · 처리 잠금 유지)은 README의 명령으로 따로 한다
# 비밀값(DB root 비밀번호 · 내부 API 키)은 출력하지 않는다: DB 비밀번호는 파드 안 환경 변수로, API 키는 프로세스 환경 변수로만 넘긴다
param(
    [Parameter(Mandatory)] [int]$Count,
    [int]$LocalPort = 18983
)
$ErrorActionPreference = 'Stop'
$lt = Split-Path -Parent $PSScriptRoot
$ctx = 'docker-desktop'
$ns = 'cartmate'
$topic = 'cartmate.order.order-canceled'
if ((kubectl config get-contexts -o name) -notcontains $ctx) { throw "kubectl 컨텍스트 $ctx 가 없습니다" }
$kc = @('--context', $ctx, '-n', $ns)   # 함수로 감싸면 PowerShell이 '--'를 먹어 kubectl exec가 깨진다
function Stamp([string]$msg) { Write-Host "[$(Get-Date -Format 'HH:mm:ss')] $msg" }

$runId = [int]([DateTimeOffset]::UtcNow.ToUnixTimeSeconds() % 100000000)

Stamp "초기화 (RUN_ID=$runId): 결제 · 지갑 · 인박스 비우고 시험 지갑 넣기"
Get-Content -Raw "$lt/sql/reset-seed.sql" |
    kubectl @kc exec -i mysql-payment-0 -- sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 2>/dev/null' | Out-Null
# shedlock 행은 지우지 않는다: ShedLock은 행이 있다고 기억한 뒤 UPDATE만 해서, 앱이 떠 있는 동안 지우면 잠금을 영영 못 얻는다 (12-21 확인)

Stamp "결제 서비스 포트 열기 (localhost:$LocalPort)"
$pf = Start-Process kubectl -ArgumentList '--context', $ctx, '-n', $ns, 'port-forward', '--address', '0.0.0.0',
    'svc/payment-service', "${LocalPort}:8983" -PassThru -WindowStyle Hidden
try {
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep 1
        try { if ((Invoke-RestMethod "http://localhost:$LocalPort/actuator/health" -TimeoutSec 2).status -eq 'UP') { break } } catch {}
    }

    Stamp "취소할 결제 $Count 건 만들기 (k6)"
    $env:INTERNAL_API_KEY = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String(
        (kubectl @kc get secret cartmate-app-secret -o jsonpath='{.data.INTERNAL_API_KEY}')))
    try {
        docker run --rm -m 256m -v "$lt/scripts:/scripts:ro" -e INTERNAL_API_KEY `
            -e BASE_URL="http://host.docker.internal:$LocalPort" -e RUN_ID=$runId -e COUNT=$Count `
            grafana/k6:2.3.0 run --quiet /scripts/kafka-prepare.js 2>&1 | Select-String '✗|checks_succeeded'
    } finally { Remove-Item Env:INTERNAL_API_KEY -ErrorAction SilentlyContinue }
} finally { Stop-Process -Id $pf.Id -Force -ErrorAction SilentlyContinue }

$file = "staging-events-$runId.txt"
Push-Location ([IO.Path]::GetTempPath())   # kubectl cp는 'C:\...'의 ':'를 파드 이름으로 읽어서 상대 경로로 넘긴다
try {
    python "$lt/kafka/make-events.py" --run-id $runId --count $Count --mode normal --out $file | Out-Null
    kubectl @kc cp $file "kafka-0:/tmp/events.txt" | Out-Null
    Remove-Item $file
} finally { Pop-Location }

Stamp "Kafka에 넣기 ($topic)"
kubectl @kc exec kafka-0 -- sh -c "/opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic $topic --property parse.key=true --property 'key.separator=|' --producer-property linger.ms=5 < /tmp/events.txt"
Stamp "넣기 끝"
