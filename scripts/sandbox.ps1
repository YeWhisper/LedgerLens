#requires -Version 7.2
param([Parameter(Mandatory)][string]$BaseUrl,[Parameter(Mandatory)][string]$ResearchToken)
$ErrorActionPreference='Stop'
$auth=@{Authorization="Bearer $ResearchToken"}
$body=@{question='确认复核制度'} | ConvertTo-Json
$run=Invoke-RestMethod "$BaseUrl/v2/runs?waitSeconds=15" -Method Post -Headers $auth -ContentType 'application/json; charset=utf-8' -Body $body
$ws="$BaseUrl/v2/threads/$($run.threadId)/sandbox"
$null=Invoke-RestMethod $ws -Method Post -Headers $auth
$data=[Text.Encoding]::UTF8.GetBytes('{"amount":"300.04","total":"1000","limit":"30"}')
$upload=@{base64=[Convert]::ToBase64String($data)} | ConvertTo-Json
$null=Invoke-RestMethod "$ws/files/positions.json" -Method Put -Headers $auth -ContentType 'application/json' -Body $upload
$result=Invoke-RestMethod "$ws/limits/positions.json" -Method Post -Headers $auth
if($result.weightPct -ne '30.00' -or !$result.overLimit){throw '隔离复算未通过'}
$download=Invoke-WebRequest "$ws/files/positions.json" -Headers $auth
if([Convert]::ToBase64String([byte[]]$download.Content) -ne [Convert]::ToBase64String($data)){throw '下载内容不符'}
$result | Format-List
