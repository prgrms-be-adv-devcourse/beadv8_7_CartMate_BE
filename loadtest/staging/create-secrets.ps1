# 스테이징(Docker Desktop k8s) Secret 만들기. 값은 화면 · 파일에 남기지 않는다
#   앱 Secret: 매번 무작위 값으로 만든다(스테이징 전용, 운영 값과 무관). 이미 있으면 그대로 둔다
#   Grafana Cloud Secret: GC_*_URL · GC_*_USER는 loadtest/.env에서 읽고, 토큰만 직접 입력한다(-Cloud)
#
#   pwsh loadtest/staging/create-secrets.ps1           # 앱 Secret
#   pwsh loadtest/staging/create-secrets.ps1 -Cloud    # + Grafana Cloud Secret (토큰 입력, 다시 만들면 덮어씀)
param([switch]$Cloud)
$ErrorActionPreference = 'Stop'
$repo = Resolve-Path "$PSScriptRoot/../.."

if ((kubectl config current-context) -ne 'docker-desktop') { throw '스테이징은 docker-desktop 컨텍스트에서만 만든다' }

kubectl apply -f "$repo/k8s/namespace.yaml" -f "$repo/observability/k8s/namespace.yaml" | Out-Null

function New-Random([int]$bytes, [switch]$Base64) {
    $b = [byte[]]::new($bytes)
    [Security.Cryptography.RandomNumberGenerator]::Fill($b)
    if ($Base64) { return [Convert]::ToBase64String($b) }
    return ([Convert]::ToHexString($b)).ToLower()
}

function Set-Secret([string]$ns, [string]$name, [hashtable]$data, [switch]$Overwrite) {
    $exists = kubectl -n $ns get secret $name --ignore-not-found -o name
    if ($exists -and -not $Overwrite) { Write-Host "  $ns/$name 이미 있음 (그대로 둠)"; return }
    $kargs = @('-n', $ns, 'create', 'secret', 'generic', $name, '--dry-run=client', '-o', 'yaml')
    foreach ($k in $data.Keys) { $kargs += "--from-literal=$k=$($data[$k])" }
    (kubectl @kargs) | kubectl apply -f - | Out-Null
    Write-Host "  $ns/$name 만듦 (키: $($data.Keys -join ', '))"
}

Write-Host '== 앱 Secret'
$redis = New-Random 24
Set-Secret cartmate cartmate-app-secret @{
    JWT_SECRET       = New-Random 48          # HMAC-SHA 키: UTF-8 바이트 32 이상
    INTERNAL_API_KEY = New-Random 24          # 시험 스크립트가 같은 값을 Secret에서 읽어 쓴다
    REDIS_PASSWORD   = $redis
}
Set-Secret cartmate payment-service-secret @{
    DB_URL                        = 'jdbc:mysql://mysql-payment:3306/cartmate_payment?serverTimezone=Asia/Seoul'
    DB_USERNAME                   = 'payment'
    DB_PASSWORD                   = New-Random 24
    WALLET_ACCOUNT_ENCRYPTION_KEY = New-Random 32 -Base64
}
Set-Secret cartmate cartmate-mysql-root @{ MYSQL_ROOT_PASSWORD = New-Random 24 }

if ($Cloud) {
    Write-Host '== Grafana Cloud Secret (monitoring/alloy-grafana-cloud)'
    $envFile = "$repo/loadtest/.env"
    if (-not (Test-Path $envFile)) { throw "loadtest/.env가 없다 (.env.example 참고: GC_*_URL · GC_*_USER)" }
    $data = @{}
    Get-Content $envFile | Where-Object { $_ -match '^(GC_[A-Z_]+)=(.+)$' } | ForEach-Object { $data[$Matches[1]] = $Matches[2].Trim() }
    $sec = Read-Host 'Grafana Cloud 토큰(cartmate-alloy, 화면에 안 보임)' -AsSecureString
    $data['GC_TOKEN'] = [Net.NetworkCredential]::new('', $sec).Password
    if (-not $data['GC_TOKEN']) { throw '토큰이 비었다' }
    Set-Secret monitoring alloy-grafana-cloud $data -Overwrite
    $data.Clear()
}
