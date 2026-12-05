#requires -Version 7.2
param([Parameter(Mandatory)][string]$BaseUrl,[Parameter(Mandatory)][string]$ResearchToken,[Parameter(Mandatory)][string]$OpsToken)
$ErrorActionPreference='Stop'
$research=@{Authorization="Bearer $ResearchToken"}
$ops=@{Authorization="Bearer $OpsToken"}
function Post-Json($path,$headers,$value){
    Invoke-RestMethod -Method Post -Uri "$BaseUrl$path" -Headers $headers -ContentType 'application/json; charset=utf-8' -Body ($value|ConvertTo-Json -Depth 15 -Compress) -TimeoutSec 60
}
function Wait-Run($id){
    $until=[datetime]::UtcNow.AddMinutes(4)
    do {
        $s=Invoke-RestMethod "$BaseUrl/v2/runs/$id" -Headers $research
        if($s.status -eq 'DONE'){return $s}
        if($s.status -in @('FAILED','PAUSED')){throw "运行 $id 状态 $($s.status)"}
        Start-Sleep -Milliseconds 250
    } while([datetime]::UtcNow -lt $until)
    throw "任务 $id 等待超时"
}
function Publish($type,$key,$config){
    $url="/v1/ops/assets/$type/$key"
    $new=Post-Json "$url/versions" $ops @{expectedRevision=0; body=$config}
    $null=Post-Json "$url/releases" $ops @{expectedRevision=$new.revision;action='PUBLISH';version=$new.latest;percent=100;reason='教学示例'}
}
$id=[guid]::NewGuid().ToString()
$q=@{runId=$id;question='教学制度如何判断集中度越限？'}
$ticket=Post-Json '/v2/runs' $research $q
$again=Post-Json '/v2/runs' $research $q
if($again.runId -ne $ticket.runId){throw '未重放同一任务'}
$result=Wait-Run $ticket.runId
Write-Host "单 Agent 回答：$($result.text)"
$timeline=Invoke-RestMethod "$BaseUrl/v2/runs/$id/timeline" -Headers $research
$kinds=@($timeline|ForEach-Object {$_.event.type})
foreach($kind in @('RUN_STARTED','TOOL_CALL_START','RUN_FINISHED')){if($kind -notin $kinds){throw "缺少事件 $kind"}}
$short=[guid]::NewGuid().ToString('N').Substring(0,8)
$name="review-$short"
Publish WORKFLOW $name @{strategy='GRAPH';rounds=1;nodes=@(
    @{id='policy';agent='researcher';task='检索集中度制度';dependsOn=@()},
    @{id='disclosure';agent='checker';task='列出披露清单';dependsOn=@()},
    @{id='editor';agent='editor';task='将上游结果合并成复核备忘';dependsOn=@('policy','disclosure')})}
$graph=Post-Json '/v2/runs' $research @{threadId=$ticket.threadId;workflow=$name;question='按集中度制度准备复核说明'}
$null=Wait-Run $graph.runId
$flow=Invoke-RestMethod "$BaseUrl/v1/flows/$($graph.runId)" -Headers $research
Write-Host "已发布并运行三节点 DAG。流程记录：$($graph.runId)"
Publish AGENT "lead-$short" @{systemPrompt='可按需调用已挂载的取证工作流。';mountedWorkflow=$name;requiredScopes=@('research')}
$mounted=Post-Json '/v2/runs' $research @{agent="lead-$short";question='请调用子流程，核对集中度制度和报告披露清单'}
$null=Wait-Run $mounted.runId
$childEvents=Invoke-RestMethod "$BaseUrl/v2/runs/$($mounted.runId)/timeline" -Headers $research
$childEvents=@($childEvents | Where-Object { $_.event.name -eq 'child_workflow' })
if ('RUN_FINISHED' -notin $childEvents.event.value.phase) { throw '父任务没有收到子工作流的完成事件' }
Write-Host "OneAgent 已调用挂载工作流。子流程 $($childEvents[0].event.value.childRunId)"
$envelope=@{runId=[guid]::NewGuid().ToString();threadId=$ticket.threadId;messages=@(@{role='user';content='查茅台股票代码'});forwardedProps=@{}}
$stream=Invoke-WebRequest -Method Post -Uri "$BaseUrl/v2/ag-ui" -ContentType 'application/json; charset=utf-8' -Headers $research -Body ($envelope|ConvertTo-Json -Depth 8) -TimeoutSec 120
$data=if($stream.Content -is [byte[]]){[Text.Encoding]::UTF8.GetString($stream.Content)}else{[string]$stream.Content}
if($data -notmatch 'RUN_FINISHED' -or $data -notmatch 'RUN_STARTED'){throw 'AG-UI 流未完整结束'}
Write-Host "AG-UI 实际响应 $($stream.Headers['Content-Type'])。会话 $($ticket.threadId)。"
$todo=Post-Json '/v2/runs' $research @{question='列一份复核任务清单'}
$null=Wait-Run $todo.runId
$progress=Invoke-RestMethod "$BaseUrl/v1/flows/$($todo.runId)" -Headers $research
if($progress.todoList.Count -ne 3 -or $progress.todoList[0].status -ne 'IN_PROGRESS'){throw '未通过自然语言路由创建两级任务清单'}
Write-Host "已创建任务清单，当前步骤 $($progress.todoList[0].title)"
