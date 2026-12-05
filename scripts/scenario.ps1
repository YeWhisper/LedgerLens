#requires -Version 7.2
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$BaseUrl,
    [Parameter(Mandatory)][string]$IngestToken,
    [Parameter(Mandatory)][string]$ResearchToken,
    [Parameter(Mandatory)][string]$ReviewToken
)
$ErrorActionPreference = 'Stop'
function Invoke-Api($Method, $Path, $Token, $Body, $Extra = @{}) {
    $headers = @{ Authorization = "Bearer $Token" } + $Extra
    $options = @{ Method=$Method; Uri="$BaseUrl$Path"; Headers=$headers; TimeoutSec=20 }
    if ($null -ne $Body) {
        $options.ContentType = 'application/json; charset=utf-8'
        $options.Body = $Body | ConvertTo-Json -Depth 8 -Compress
    }
    Invoke-RestMethod @options
}
function Wait-Result($RunId) {
    $until = [datetime]::UtcNow.AddSeconds(240)
    do {
        $run = Invoke-Api Get "/v1/runs/$RunId" $ResearchToken
        if ($run.status -notin @('QUEUED','RUNNING')) { return $run }
        Start-Sleep -Milliseconds 250
    } while ([datetime]::UtcNow -lt $until)
    throw "任务 $RunId 超时"
}
$snapshotId = [guid]::NewGuid().ToString()
$snapshot = @{
    portfolio='教学组合'; asOf='2025-01-02'; currency='CNY'; sourceRef='DEMO-NAV-001'; policyRef='DEMO-LIMIT-V1'; limitPct=30
    positions=@(@{instrument='AAA';marketValue=300.04},@{instrument='BBB';marketValue=300.00},@{instrument='CCC';marketValue=399.96})
}
$null = Invoke-Api Put "/v1/snapshots/$snapshotId" $IngestToken $snapshot
$question = @{snapshotId=$snapshotId; question='请检查这个组合的持仓集中度'}
$headers = @{'Idempotency-Key'=[guid]::NewGuid().ToString()}
$ticket = Invoke-Api Post '/v1/runs' $ResearchToken $question $headers
$replay = Invoke-Api Post '/v1/runs' $ResearchToken $question $headers
if (!$replay.replay -or $replay.id -ne $ticket.id) { throw '幂等回放失败' }
$draft = Wait-Result $ticket.id
if ($draft.status -ne 'DRAFT') { throw "预期 DRAFT，实际 $($draft.status)" }
$exposures = $draft.result.concentration.exposures
$aaa = $exposures | Where-Object instrument -eq AAA
$bbb = $exposures | Where-Object instrument -eq BBB
if ($null -eq $aaa -or $null -eq $bbb -or !$aaa.exceedsLimit -or $bbb.exceedsLimit) { throw '集中度边界计算失败' }
Write-Host "快照 $snapshotId → 任务 $($ticket.id)"
$exposures | Format-Table instrument,marketValue,weightPct,exceedsLimit
$pending = @(Invoke-Api Get '/v1/reviews?limit=100' $ReviewToken)
if ($ticket.id -notin $pending.id) { throw '演示任务未出现在复核队列' }
$review = Invoke-Api Post "/v1/runs/$($ticket.id)/review" $ReviewToken @{decision='APPROVE';reason='已按原始估值核对分母与限额版本'}
if ($review.status -ne 'APPROVED') { throw '独立复核失败' }
$events = Invoke-Api Get "/v1/runs/$($ticket.id)/events" $ReviewToken
$events | Format-Table seq,kind,actor,detail
$follow = Invoke-Api Post '/v1/runs' $ResearchToken @{previousRunId=$ticket.id;question='再生成标准复核包';workflow='REVIEW_PACKET'} @{'Idempotency-Key'=[guid]::NewGuid().ToString()}
$result = Wait-Result $follow.id
if ($result.status -ne 'DRAFT' -or $result.snapshotId -ne $snapshotId -or $result.result.overview.totalMarketValue -ne 1000) { throw '上下文或标准复核包校验失败' }
Write-Host "追问沿用同一快照。标准复核包总市值 $($result.result.overview.totalMarketValue) CNY。"
