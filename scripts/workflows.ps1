#requires -Version 7.2
[CmdletBinding()]
param(
    [string]$BaseUrl='http://127.0.0.1:8080',
    [string]$OperatorToken=$env:LEDGERLENS_OPS_TOKEN,
    [string]$ResearchToken=$env:LEDGERLENS_RESEARCH_TOKEN,
    [string[]]$Strategy=@(),
    [switch]$Execute
)
$ErrorActionPreference='Stop'
if (!$OperatorToken -or ($Execute -and !$ResearchToken)) { throw '需要运营令牌，执行工作流时还需要研究令牌。' }
function SendJson($Path,$Token,$Body) {
    Invoke-RestMethod -Method Post -Uri ($BaseUrl.TrimEnd('/')+$Path) -Headers @{Authorization="Bearer $Token"} -ContentType 'application/json; charset=utf-8' -Body ($Body | ConvertTo-Json -Depth 20 -Compress)
}
$examples = Get-Content -Raw -Encoding utf8 (Join-Path $PSScriptRoot '../examples/workflows.json') | ConvertFrom-Json
if ($Strategy.Count -gt 0) {
    foreach ($s in $Strategy) { if ($s -notin $examples.plan.strategy) { throw "未知策略 $s" } }
    $examples = @($examples | Where-Object { $_.plan.strategy -in $Strategy })
}
$batch = [guid]::NewGuid().ToString('N').Substring(0,10)
foreach ($ex in $examples) {
    $key = "learning-$batch-$($ex.name)"
    $base = "/v1/ops/assets/WORKFLOW/$key"
    $asset = SendJson "$base/versions" $OperatorToken @{expectedRevision=0;body=$ex.plan}
    $preview = SendJson "$base/preview" $OperatorToken @{version=$asset.latest;input=@{}}
    Write-Host "$($ex.plan.strategy) → $($preview.selected.output.steps.Count) 次节点调用"
    if (!$Execute) { continue }
    $null = SendJson "$base/releases" $OperatorToken @{expectedRevision=$asset.revision;version=$asset.latest;action='PUBLISH';reason='隔离学习示例'}
    $ticket = SendJson '/v2/runs' $ResearchToken @{workflow=$key;question='请说明如何复核集中度，缺少数据时指出缺少的证据。'}
    $deadline = [datetime]::UtcNow.AddMinutes(10)
    do {
        $run = Invoke-RestMethod "$BaseUrl/v2/runs/$($ticket.runId)" -Headers @{Authorization="Bearer $ResearchToken"}
        if ($run.status -in @('DONE','FAILED','PAUSED')) { break }
        Start-Sleep -Milliseconds 500
    } while ([datetime]::UtcNow -lt $deadline)
    if ($run.status -ne 'DONE') { throw "任务 $($ticket.runId) 状态 $($run.status)，查看 /v1/flows/$($ticket.runId)/events" }
    Write-Host "$key　$($run.runId)　$($run.text)"
}
