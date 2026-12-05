#requires -Version 7.2
[CmdletBinding()]
param(
    [ValidateSet('analyst','reviewer','operator')][string]$Role = 'analyst',
    [string]$PostgresBin, [ValidateRange(1,65535)][int]$Port = 8217,
    [switch]$ChooseRole, [switch]$NoBrowser, [switch]$PassThru, [switch]$Stop
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$dir = Join-Path $env:LOCALAPPDATA 'LedgerLens/product'
$database = Join-Path $dir 'pgdata'
$stateFile = Join-Path $dir 'installation.xml'
$processFile = Join-Path $dir 'process.json'
$base = "http://127.0.0.1:$Port"

function Get-FreePort {
    $socket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
    $socket.Start()
    try { $socket.LocalEndpoint.Port } finally { $socket.Stop() }
}
function To-Url64([byte[]]$Bytes) {
    [Convert]::ToBase64String($Bytes).TrimEnd('=').Replace('+','-').Replace('/','_')
}
function Get-AccessToken($Rsa, $Name) {
    $now = [DateTimeOffset]::UtcNow
    $scope = switch ($Name) { 'reviewer' { 'research review' } 'operator' { 'research ops' } default { 'research ingest' } }
    $claims = @{iss='https://demo.ledgerlens.invalid';aud='ledgerlens';tenant_id='local-desk';sub=$Name;scope=$scope
        iat=$now.ToUnixTimeSeconds();exp=$now.AddMinutes(60).ToUnixTimeSeconds()}
    $header = To-Url64 ([Text.Encoding]::UTF8.GetBytes('{"alg":"RS256","typ":"JWT"}'))
    $payload = To-Url64 ([Text.Encoding]::UTF8.GetBytes(($claims | ConvertTo-Json -Compress)))
    $signed = $Rsa.SignData([Text.Encoding]::ASCII.GetBytes("$header.$payload"),'SHA256',[Security.Cryptography.RSASignaturePadding]::Pkcs1)
    "$header.$payload.$(To-Url64 $signed)"
}
function Get-ProductProcess {
    if (!(Test-Path -LiteralPath $processFile)) { return }
    $mark = Get-Content -LiteralPath $processFile -Raw | ConvertFrom-Json
    $proc = Get-Process -Id $mark.pid -ErrorAction SilentlyContinue
    if ($proc -and $proc.ProcessName -in @('java','javaw') -and $proc.StartTime.ToUniversalTime().Ticks -eq [long]$mark.birth) { return $proc }
}
function Start-ProductJava($settings, $secret, $rsa, $jar) {
    $java = (Get-Command java.exe).Source
    $config = @{DB_URL="jdbc:postgresql://127.0.0.1:$($settings.port)/postgres";DB_USER='ledger_local';DB_PASSWORD=$secret
        JWT_ISSUER='https://demo.ledgerlens.invalid';JWT_AUDIENCE='ledgerlens';DEMO_PUBLIC_KEY=[Convert]::ToBase64String($rsa.ExportSubjectPublicKeyInfo())}
    $prior = @{}
    try {
        foreach ($k in $config.Keys) { $prior[$k] = [Environment]::GetEnvironmentVariable($k); [Environment]::SetEnvironmentVariable($k,$config[$k]) }
        $argsList = @('-jar',('"{0}"' -f $jar),'--spring.profiles.active=demo',"--server.port=$Port",
            '--server.address=127.0.0.1','--ledger.product.local-login=true',"--ledger.product.instance-id=$($settings.instance)")
        $logs = @{RedirectStandardOutput=(Join-Path $dir 'service.log');RedirectStandardError=(Join-Path $dir 'service.err')}
        Start-Process -FilePath $java -ArgumentList $argsList -WindowStyle Hidden -WorkingDirectory $dir -PassThru @logs
    } finally {
        foreach ($k in $prior.Keys) { [Environment]::SetEnvironmentVariable($k,$prior[$k]) }
    }
}

if ($ChooseRole) {
    Write-Host '澄衡 · 持仓复核工作台'
    Write-Host '1  研究员    导入估值、发起检查'
    Write-Host '2  复核员    查看待办、通过或退回'
    Write-Host '3  运营员    管理工具、模型和工作流配置'
    $choice = Read-Host '选择身份（回车使用研究员）'
    if ($choice -eq '2') { $Role = 'reviewer' }
    elseif ($choice -eq '3') { $Role = 'operator' }
    elseif ($choice -notin @('','1')) { throw '请选择 1、2 或 3。' }
}
if (!$PostgresBin) {
    $pg = Get-Command pg_ctl.exe -ErrorAction SilentlyContinue
    $candidates = @($env:POSTGRES_BIN, $(if ($pg) { Split-Path $pg.Source }), 'D:\db\PostgreSQL 18\bin')
    $installs = Join-Path $env:ProgramFiles 'PostgreSQL'
    if (Test-Path -LiteralPath $installs) { $candidates += Get-ChildItem -LiteralPath $installs -Directory | Sort-Object Name -Descending | ForEach-Object { Join-Path $_.FullName 'bin' } }
    $PostgresBin = $candidates | Where-Object { $_ -and (Test-Path -LiteralPath (Join-Path $_ 'pg_ctl.exe')) } | Select-Object -First 1
}
if (!$PostgresBin -or !(Test-Path -LiteralPath "$PostgresBin/pg_ctl.exe")) { throw '请用 -PostgresBin 指定已安装的 PostgreSQL bin 目录。' }
if ($Stop -and !(Test-Path -LiteralPath $stateFile)) { return }
$null = [IO.Directory]::CreateDirectory($dir)
$acl = Get-Acl -LiteralPath $dir
$acl.SetAccessRuleProtection($true,$false)
$acl.SetAccessRule([Security.AccessControl.FileSystemAccessRule]::new([Security.Principal.WindowsIdentity]::GetCurrent().User,'FullControl','ContainerInherit,ObjectInherit','None','Allow'))
Set-Acl -LiteralPath $dir -AclObject $acl
# 文件锁覆盖首次初始化，两个同时打开的窗口会复用同一个服务。
$lock = $null
for ($i=0; $i -lt 180 -and !$lock; $i++) {
    try { $lock = [IO.File]::Open((Join-Path $dir 'launcher.lock'),'OpenOrCreate','ReadWrite','None') }
    catch [IO.IOException] { Start-Sleep -Milliseconds 500 }
}
if (!$lock) { throw '另一启动器仍在操作本机服务，请稍后重试。' }
$rsa = [Security.Cryptography.RSA]::Create(2048)
try {
    if (!(Test-Path -LiteralPath $stateFile)) {
        $settings = @{instance=[guid]::NewGuid().ToString('N');port=Get-FreePort
            password=(ConvertTo-SecureString ([guid]::NewGuid().ToString('N')) -AsPlainText -Force)
            signing=(ConvertTo-SecureString ([Convert]::ToBase64String($rsa.ExportPkcs8PrivateKey())) -AsPlainText -Force)}
        $settings | Export-Clixml -LiteralPath "$stateFile.new"
        [IO.File]::Move("$stateFile.new",$stateFile)
    }
    $settings = Import-Clixml -LiteralPath $stateFile
    $secret = [Net.NetworkCredential]::new('local',$settings.password).Password
    $key = [Net.NetworkCredential]::new('local',$settings.signing).Password
    $rsa.ImportPkcs8PrivateKey([Convert]::FromBase64String($key),[ref]$null)
    $product = Get-ProductProcess
    if ($Stop) {
        if ($product) { $product.Kill(); $product.WaitForExit() }
        if (Test-Path -LiteralPath "$database/PG_VERSION") {
            & "$PostgresBin/pg_ctl.exe" -D $database status *> $null
            if ($LASTEXITCODE -eq 0) {
                & "$PostgresBin/pg_ctl.exe" -D $database -w -m fast stop | Out-Null
                if ($LASTEXITCODE) { throw '本机数据库停止失败。' }
            }
        }
        Write-Host "工作台已停止。数据保存在 $dir"
        return
    }
    if (!$product) {
        $jar = @("$root/ledgerlens-2.0.0.jar","$root/target/ledgerlens-2.0.0.jar") |
            Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } | Select-Object -First 1
        if (!$jar) { throw '找不到工作台 JAR，请先执行 mvn package。' }
        if ([Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners().Port -contains $Port) { throw "端口 $Port 已被其他程序占用，请使用 -Port 指定其他端口。" }
        if (!(Test-Path -LiteralPath "$database/PG_VERSION")) {
            $passfile = Join-Path $dir 'init-password'
            try {
                [IO.File]::WriteAllText($passfile,$secret)
                & "$PostgresBin/initdb.exe" -D $database -U ledger_local -A scram-sha-256 "--pwfile=$passfile" --encoding=UTF8 --locale=C *> (Join-Path $dir 'init.log')
                if ($LASTEXITCODE) { throw "初始化数据库失败，见 $dir/init.log" }
            } finally { if (Test-Path -LiteralPath $passfile) { Remove-Item -LiteralPath $passfile } }
        }
        & "$PostgresBin/pg_ctl.exe" -D $database status *> $null
        if ($LASTEXITCODE -ne 0) {
            $pgArgs = @('-D',('"{0}"' -f $database),'-l',('"{0}"' -f (Join-Path $dir 'postgres.log')),'-o',('"-h 127.0.0.1 -p {0}"' -f $settings.port),'-w','start')
            $pgStart = Start-Process -FilePath "$PostgresBin/pg_ctl.exe" -ArgumentList $pgArgs -WindowStyle Hidden -PassThru
            $pgStart.WaitForExit()
            if ($pgStart.ExitCode) { throw "启动数据库失败，见 $dir/postgres.log" }
        }
        $product = Start-ProductJava $settings $secret $rsa $jar
        @{pid=$product.Id;birth=[string]$product.StartTime.ToUniversalTime().Ticks;port=$Port} | ConvertTo-Json | Set-Content -LiteralPath $processFile
    } else {
        $usedPort = (Get-Content -LiteralPath $processFile -Raw | ConvertFrom-Json).port
        $base = "http://127.0.0.1:$usedPort"
    }
    $ready = $false
    for ($i=0; $i -lt 120; $i++) {
        if ($product.HasExited) { throw "工作台启动失败，见 $dir/service.log 和 service.err" }
        try {
            $ready = (Invoke-RestMethod "$base/review/config" -TimeoutSec 2).instanceId -ceq $settings.instance -and
                (Invoke-RestMethod "$base/actuator/health/readiness" -TimeoutSec 2).status -eq 'UP'
        } catch { }
        if ($ready) { break }
        Start-Sleep -Milliseconds 400
    }
    if (!$ready) { throw "未能确认本机工作台身份或就绪状态，见 $dir/service.log" }
    if ($NoBrowser -and !$PassThru) { Write-Host "工作台已就绪 $base/"; return }
    $link = Invoke-RestMethod -Method Post -Uri "$base/v1/session/links" -Headers @{Authorization="Bearer $(Get-AccessToken $rsa $Role)"}
    $entry = "$base/review/index.html#ticket=$($link.ticket)"
    if ($PassThru) { return $entry }
    Start-Process -FilePath $entry
    Write-Host "工作台已打开 $base/"
} finally { $rsa.Dispose(); $lock.Dispose() }
