#requires -Version 7.2
[CmdletBinding()]
param([string]$PostgresBin, [string]$Jar, [switch]$Interactive, [switch]$AllWorkflows)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (!$Jar) {
    $Jar = @("$root/ledgerlens-2.0.0.jar","$root/target/ledgerlens-2.0.0.jar") |
        Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } | Select-Object -First 1
}
if (!$Jar -or !(Test-Path -LiteralPath $Jar)) { throw '先执行 mvn package 或把交付的 JAR 放在项目根目录。' }
$Jar = (Resolve-Path -LiteralPath $Jar).Path
if (!$PostgresBin) {
    $pg = Get-Command pg_ctl -ErrorAction SilentlyContinue
    if ($pg) { $PostgresBin = Split-Path $pg.Source }
}
if (!$PostgresBin -or !(Test-Path -LiteralPath "$PostgresBin/pg_ctl.exe")) { throw '用 -PostgresBin 指定 Windows PostgreSQL 的 bin 目录。' }
$java = (Get-Command java).Source
function Free-Port {
    $socket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
    $socket.Start()
    try { $socket.LocalEndpoint.Port } finally { $socket.Stop() }
}
function Base64Url([byte[]]$value) {
    [Convert]::ToBase64String($value).TrimEnd('=').Replace('+','-').Replace('/','_')
}
$rsa = [Security.Cryptography.RSA]::Create(2048)
function Demo-Token($name,$scope) {
    $header = Base64Url ([Text.Encoding]::UTF8.GetBytes('{"alg":"RS256","typ":"JWT"}'))
    $claims = @{iss='https://demo.ledgerlens.invalid';aud='ledgerlens';sub=$name;tenant_id='demo-bank';scope=$scope;exp=[DateTimeOffset]::UtcNow.AddMinutes(15).ToUnixTimeSeconds()}
    $payload = Base64Url ([Text.Encoding]::UTF8.GetBytes(($claims | ConvertTo-Json -Compress)))
    $bytes = [Text.Encoding]::ASCII.GetBytes("$header.$payload")
    $signature = $rsa.SignData($bytes,[Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1)
    "$header.$payload.$(Base64Url $signature)"
}
$runName = [guid]::NewGuid().ToString('N')
$demoRoot = [IO.Path]::GetFullPath((Join-Path $root '.demo'))
$dir = [IO.Directory]::CreateDirectory((Join-Path $demoRoot $runName)).FullName
$data = Join-Path $dir 'pgdata'
$passfile = Join-Path $dir 'pg-pass'
$secret = [guid]::NewGuid().ToString('N')
$startedPg = $false
$api = $null
$passed = $false
try {
    [IO.File]::WriteAllText($passfile,$secret)
    & "$PostgresBin/initdb.exe" -D $data -U ledger_demo -A scram-sha-256 "--pwfile=$passfile" --encoding=UTF8 --locale=C | Out-Null
    if ($LASTEXITCODE) { throw 'initdb 失败' }
    Remove-Item -LiteralPath $passfile
    $pgPort = Free-Port
    # 只等待 pg_ctl 本身。Windows 管道的写端可能被数据库子进程继承，等待 EOF 会卡到停库。
    $pgStart = [Diagnostics.ProcessStartInfo]::new("$PostgresBin/pg_ctl.exe")
    $pgStart.UseShellExecute = $false
    $pgStart.CreateNoWindow = $true
    foreach ($arg in @('-D',$data,'-l',"$dir/postgres.log",'-o',"-h 127.0.0.1 -p $pgPort",'-w','start')) {
        $pgStart.ArgumentList.Add($arg)
    }
    $starter = [Diagnostics.Process]::Start($pgStart)
    $starter.WaitForExit()
    if ($starter.ExitCode) { throw '临时 PostgreSQL 启动失败' }
    $startedPg = $true
    $port = Free-Port
    $start = [Diagnostics.ProcessStartInfo]::new($java)
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.WorkingDirectory = $dir
    foreach ($arg in @('-jar',$Jar,'--spring.profiles.active=demo')) { $start.ArgumentList.Add($arg) }
    $config = @{
        DB_URL="jdbc:postgresql://127.0.0.1:$pgPort/postgres"; DB_USER='ledger_demo'; DB_PASSWORD=$secret
        PORT="$port"; JWT_ISSUER='https://demo.ledgerlens.invalid'; JWT_AUDIENCE='ledgerlens'
        DEMO_PUBLIC_KEY=[Convert]::ToBase64String($rsa.ExportSubjectPublicKeyInfo())
        LOGGING_FILE_NAME="$dir/api.log"
    }
    foreach ($k in $config.Keys) { $start.Environment[$k]=$config[$k] }
    $api = [Diagnostics.Process]::Start($start)
    $base = "http://127.0.0.1:$port"
    $ready = $false
    for ($i=0; $i -lt 100; $i++) {
        if ($api.HasExited) { throw "API 启动失败，见 $dir/api.log" }
        try { $ready = (Invoke-RestMethod "$base/actuator/health/readiness" -TimeoutSec 2).status -eq 'UP' } catch { }
        if ($ready) { break }
        Start-Sleep -Milliseconds 400
    }
    if (!$ready) { throw "等待 API 就绪超时，见 $dir/api.log" }
    & "$PSScriptRoot/scenario.ps1" -BaseUrl $base -IngestToken (Demo-Token feeder ingest) -ResearchToken (Demo-Token analyst research) -ReviewToken (Demo-Token reviewer review)
    & "$PSScriptRoot/platform-example.ps1" -BaseUrl $base -ResearchToken (Demo-Token analyst research) -OpsToken (Demo-Token operator ops)
    & "$PSScriptRoot/a2a.ps1" -BaseUrl $base -ResearchToken (Demo-Token analyst research)
    & "$PSScriptRoot/approvals.ps1" -BaseUrl $base -RequesterToken (Demo-Token analyst 'research transfer review') -ReviewerToken (Demo-Token reviewer review)
    if ($AllWorkflows) {
        & "$PSScriptRoot/workflows.ps1" -BaseUrl $base -OperatorToken (Demo-Token operator ops) -ResearchToken (Demo-Token analyst research) -Execute
    }
    if($Interactive){
        Write-Host "请在另一个 PowerShell 窗口进入 frontend 目录，设置本次演示的后端地址并启动 Vite"
        Write-Host "`$env:LEDGER_BACKEND_ORIGIN='$base'"
        Write-Host "npm run dev"
        Write-Host "研究助手 http://127.0.0.1:5173/workbench/#assistant"
        Write-Host "配置运营 http://127.0.0.1:5173/workbench/#operations"
        Write-Host "本次本机演示的临时访问令牌（15 分钟有效）"
        $learningScopes=if($env:LEDGER_SANDBOX_RUNTIME -in @('docker','podman')){'ops research sandbox'}else{'ops research'}
        Write-Host (Demo-Token learner $learningScopes)
        $null=Read-Host '按回车结束演示并清理本次数据库'
    }
    $passed = $true
} finally {
    if ($api -and !$api.HasExited) { $api.Kill(); $api.WaitForExit() }
    if ($startedPg) { & "$PostgresBin/pg_ctl.exe" -D $data -m fast -w stop | Out-Null }
    $rsa.Dispose()
    if (Test-Path -LiteralPath $passfile) { Remove-Item -LiteralPath $passfile }
    if ($passed -and (Split-Path -Parent $dir) -eq $demoRoot -and (Split-Path -Leaf $dir) -eq $runName) {
        Remove-Item -LiteralPath $dir -Recurse -Force
    } else { Write-Host "诊断文件位于 $dir" }
}
