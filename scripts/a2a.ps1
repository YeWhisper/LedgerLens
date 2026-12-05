#requires -Version 7.2
param([Parameter(Mandatory)][string]$BaseUrl,[Parameter(Mandatory)][string]$ResearchToken,[string]$Peer)
$ErrorActionPreference='Stop'
$auth=@{Authorization="Bearer $ResearchToken"}
$card=Invoke-RestMethod "$BaseUrl/.well-known/agent-card.json"
if($card.protocolVersion -ne '0.3.0' -or !$card.capabilities.streaming){throw '服务发现失败'}
$id=[guid]::NewGuid().ToString()
$q='教学制度怎么判断集中度？'
function Rpc($method,$params){
    $body=@{jsonrpc='2.0';id=3;method=$method;params=$params}|ConvertTo-Json -Depth 10 -Compress
    Invoke-WebRequest "$BaseUrl/v2/a2a" -Method Post -Headers $auth -ContentType 'application/json; charset=utf-8' -Body $body -TimeoutSec 60
}
$params=@{message=@{kind='message';role='user';messageId=$id;parts=@(@{kind='text';text=$q})};configuration=@{blocking=$true}}
$task=((Rpc 'message/send' $params).Content | ConvertFrom-Json).result
if($task.status.state -ne 'completed'){throw "A2A 同步任务状态 $($task.status.state)"}
$roundTrip=((Rpc 'tasks/get' @{id=$task.id}).Content | ConvertFrom-Json).result
if($roundTrip.id -ne $task.id){throw 'A2A 查询任务失败'}
$stream=(Rpc 'message/stream' $params).Content
if($stream -is [byte[]]){$stream=[Text.Encoding]::UTF8.GetString($stream)}
if($stream -notmatch 'artifact-update' -or $stream -notmatch '"final":true'){throw 'A2A 流不完整'}
Write-Host "A2A 发现、同步查询和流式重放通过。任务 $($task.id)"
if($Peer){
    $query=@{question=$q;messageId=$id}|ConvertTo-Json
    foreach($mode in 'send','stream'){
        $res=Invoke-WebRequest "$BaseUrl/v2/peers/$Peer/$mode" -Method Post -Headers $auth -ContentType 'application/json; charset=utf-8' -Body $query -TimeoutSec 60
        $content=if($res.Content -is [byte[]]){[Text.Encoding]::UTF8.GetString($res.Content)}else{[string]$res.Content}
        if($mode -eq 'stream' -and ($content -notmatch 'RUN_FINISHED' -or $content -match 'RUN_ERROR')){throw '对端流式调用失败'}
    }
    Write-Host "已调用已配置的对端 $Peer"
}
