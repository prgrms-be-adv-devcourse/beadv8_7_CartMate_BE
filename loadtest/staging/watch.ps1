# 스테이징 인박스 상태를 5초마다 CSV로 남긴다 (DB 직접 조회 · Grafana 지표와 대조용). Ctrl+C로 끝
#   pwsh loadtest/staging/watch.ps1 -Out phase1.csv
param([Parameter(Mandatory)] [string]$Out, [int]$IntervalSec = 5)
$ctx = 'docker-desktop'
$sql = "SELECT COUNT(*), COALESCE(TIMESTAMPDIFF(SECOND, MIN(received_at), NOW()), 0), " +
       "(SELECT COUNT(*) FROM inbox_event WHERE status='PROCESSED'), " +
       "(SELECT COALESCE(DATE_FORMAT(lock_until, '%H:%i:%s'), '-') FROM shedlock WHERE name='inboxProcessor') " +
       "FROM inbox_event WHERE status <> 'PROCESSED'"
'time,pending,oldest_age_s,processed,inbox_lock_until,payment_pods' | Set-Content $Out
while ($true) {
    $row = kubectl --context $ctx -n cartmate exec mysql-payment-0 -- sh -c "mysql -uroot -p`"`$MYSQL_ROOT_PASSWORD`" cartmate_payment -N -B -e `"$sql`" 2>/dev/null"
    $pods = (kubectl --context $ctx -n cartmate get pods -l app=payment-service --no-headers 2>$null |
        ForEach-Object { ($_ -split '\s+')[0..2] -join ' ' }) -join ' / '
    $line = "$(Get-Date -Format 'HH:mm:ss'),$(($row -split "`t") -join ','),$pods"
    Add-Content $Out $line
    Write-Host $line
    Start-Sleep $IntervalSec
}
