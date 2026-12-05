#requires -Version 7.2
param([Parameter(Mandatory)][string]$BaseUrl,[Parameter(Mandatory)][string]$RequesterToken,[Parameter(Mandatory)][string]$ReviewerToken)
$ErrorActionPreference='Stop'
$requester=@{Authorization="Bearer $RequesterToken"}
$reviewer=@{Authorization="Bearer $ReviewerToken"}
function Wait-State($runId,$state) {
    $deadline=[DateTime]::UtcNow.AddMinutes(2)
    do {
        $run=Invoke-RestMethod "$BaseUrl/v2/runs/$runId" -Headers $requester
        if($run.status -eq $state){return $run}
        if($run.status -eq 'FAILED'){throw "模拟审批任务失败 $runId"}
        Start-Sleep -Milliseconds 250
    } while([DateTime]::UtcNow -lt $deadline)
    throw "任务 $runId 未达到 $state，当前状态 $($run.status)"
}
foreach($approve in @($false,$true)) {
    $run=Invoke-RestMethod "$BaseUrl/v2/runs" -Method Post -Headers $requester -ContentType 'application/json; charset=utf-8' -Body '{"question":"发起一笔模拟转账"}'
    $null=Wait-State $run.runId 'PAUSED'
    $pending=Invoke-RestMethod "$BaseUrl/v1/runs/$($run.runId)/hitl" -Headers $reviewer
    if($pending.Count -ne 1 -or $pending[0].arguments.amount -ne 100){throw '待复核工具或参数错误'}
    $url="$BaseUrl/v1/runs/$($run.runId)/hitl/$($pending[0].id)/decision"
    $instruction=if($approve){'同意执行'}else{'拒绝执行'}
    $decision=@{instruction=$instruction;reason='独立核对本次教学回单金额和收款方'} | ConvertTo-Json
    $self=Invoke-WebRequest $url -Method Post -Headers $requester -ContentType 'application/json; charset=utf-8' -Body $decision -SkipHttpErrorCheck
    if([int]$self.StatusCode -ne 403){throw "发起人自审得到 $($self.StatusCode)"}
    $null=Invoke-RestMethod $url -Method Post -Headers $reviewer -ContentType 'application/json; charset=utf-8' -Body $decision
    $final=Wait-State $run.runId 'DONE'
    if($approve -and !$final.text.Contains('模拟转账已复核')){throw '同意后未取得模拟回单'}
    if(!$approve -and !$final.text.Contains('REJECTED')){throw '拒绝后未保留拒绝状态'}
    $replay=Invoke-WebRequest $url -Method Post -Headers $reviewer -ContentType 'application/json; charset=utf-8' -Body $decision -SkipHttpErrorCheck
    if([int]$replay.StatusCode -ne 409){throw '重复决策未被拒绝'}
    Write-Host "$($run.runId)  $($final.text)"
}
