#requires -Version 7.2
[CmdletBinding()]
param(
    [ValidateSet('analyst','reviewer','operator')][string]$Role = 'analyst',
    [string]$PostgresBin, [ValidateRange(1,65535)][int]$Port = 8217,
    [switch]$ChooseRole, [switch]$NoBrowser, [switch]$PassThru, [switch]$Stop, [switch]$DeepSeek, [switch]$Vue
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
function Start-Detached([string]$file, [string[]]$arguments) {
    $start = [Diagnostics.ProcessStartInfo]::new($file)
    $start.UseShellExecute = $true
    $start.WindowStyle = [Diagnostics.ProcessWindowStyle]::Hidden
    $start.WorkingDirectory = $dir
    foreach ($argument in $arguments) { $start.ArgumentList.Add($argument) }
    [Diagnostics.Process]::Start($start)
}
function Start-ProductJava($settings, $secret, $rsa, $jar, $modelKey) {
    $java = (Get-Command java.exe).Source
    $config = @{DB_URL="jdbc:postgresql://127.0.0.1:$($settings.port)/postgres";DB_USER='ledger_local';DB_PASSWORD=$secret
        JWT_ISSUER='https://demo.ledgerlens.invalid';JWT_AUDIENCE='ledgerlens';DEMO_PUBLIC_KEY=[Convert]::ToBase64String($rsa.ExportSubjectPublicKeyInfo())}
    if ($modelKey) { $config['DEEPSEEK_API_KEY'] = $modelKey }
    $prior = @{}
    try {
        foreach ($k in $config.Keys) { $prior[$k] = [Environment]::GetEnvironmentVariable($k); [Environment]::SetEnvironmentVariable($k,$config[$k]) }
        $profiles = if ($modelKey) { 'demo,deepseek' } else { 'demo' }
        $argsList = @('-jar',$jar,"--spring.profiles.active=$profiles","--server.port=$Port",
            '--server.address=127.0.0.1','--ledger.product.local-login=true',"--ledger.product.instance-id=$($settings.instance)",
            "--logging.file.name=$dir/service.log")
        Start-Detached $java $argsList
    } finally {
        foreach ($k in $prior.Keys) { [Environment]::SetEnvironmentVariable($k,$prior[$k]) }
    }
}

$switchModel = $false
$modelKey = $env:DEEPSEEK_API_KEY
if ($ChooseRole) {
    Write-Host '澄衡 · 持仓复核工作台'
    Write-Host '1  研究员    导入估值、发起检查'
    Write-Host '2  复核员    查看待办、通过或退回'
    Write-Host '3  运营员    管理工具、模型和工作流配置'
    Write-Host '4  使用 DeepSeek    输入 API Key，重启本机工作台并以研究员身份进入'
    $choice = Read-Host '选择身份（回车使用研究员）'
    if ($choice -eq '2') { $Role = 'reviewer' }
    elseif ($choice -eq '3') { $Role = 'operator' }
    elseif ($choice -eq '4') {
        $switchModel = $true
        $DeepSeek = $true
        if ([string]::IsNullOrWhiteSpace($modelKey)) {
            $enteredKey = Read-Host 'DeepSeek API Key（隐藏输入，仅供本次服务使用）' -AsSecureString
            $modelKey = [Net.NetworkCredential]::new('', $enteredKey).Password
            $enteredKey.Dispose()
        }
    }
    elseif ($choice -notin @('','1')) { throw '请选择 1、2、3 或 4。' }
}
$useDeepSeek = ![string]::IsNullOrWhiteSpace($modelKey)
if (!$useDeepSeek) { $modelKey = $null }
if (!$Stop -and $DeepSeek -and !$useDeepSeek) { throw '请设置 DEEPSEEK_API_KEY，或双击启动器后选择 4。' }
if (!$PostgresBin) {
    $pg = Get-Command pg_ctl.exe -ErrorAction SilentlyContinue
    $candidates = @($env:POSTGRES_BIN, $(if ($pg) { Split-Path $pg.Source }), 'D:\db\PostgreSQL 18\bin')
    $installs = Join-Path $env:ProgramFiles 'PostgreSQL'
    if (Test-Path -LiteralPath $installs) { $candidates += Get-ChildItem -LiteralPath $installs -Directory | Sort-Object Name -Descending | ForEach-Object { Join-Path $_.FullName 'bin' } }
    $PostgresBin = $candidates | Where-Object { $_ -and (Test-Path -LiteralPath (Join-Path $_ 'pg_ctl.exe')) } | Select-Object -First 1
}
if (!$PostgresBin -or !(Test-Path -LiteralPath "$PostgresBin/pg_ctl.exe")) { throw '请用 -PostgresBin 指定已安装的 PostgreSQL bin 目录。' }
if ($Stop -and !(Test-Path -LiteralPath $stateFile)) { return }
$folder = [IO.Directory]::CreateDirectory($dir)
# 只更新 DACL；普通桌面账号无需读取或改写系统审计规则。
$acl = [IO.FileSystemAclExtensions]::GetAccessControl($folder,[Security.AccessControl.AccessControlSections]::Access)
$acl.SetAccessRuleProtection($true,$false)
$acl.SetAccessRule([Security.AccessControl.FileSystemAccessRule]::new([Security.Principal.WindowsIdentity]::GetCurrent().User,'FullControl','ContainerInherit,ObjectInherit','None','Allow'))
[IO.FileSystemAclExtensions]::SetAccessControl($folder,$acl)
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
    if ($product -and $switchModel) {
        $product.Kill()
        $product.WaitForExit()
        $product = $null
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
            $pgArgs = @('-D',$database,'-l',(Join-Path $dir 'postgres.log'),'-o',("-h 127.0.0.1 -p {0}" -f $settings.port),'-w','start')
            $pgStart = Start-Detached "$PostgresBin/pg_ctl.exe" $pgArgs
            $pgStart.WaitForExit()
            if ($pgStart.ExitCode) { throw "启动数据库失败，见 $dir/postgres.log" }
        }
        $product = Start-ProductJava $settings $secret $rsa $jar $modelKey
        @{pid=$product.Id;birth=[string]$product.StartTime.ToUniversalTime().Ticks;port=$Port;deepseek=$useDeepSeek} | ConvertTo-Json | Set-Content -LiteralPath $processFile
    } else {
        $running = Get-Content -LiteralPath $processFile -Raw | ConvertFrom-Json
        if ($useDeepSeek -and !$running.deepseek) { throw '当前工作台使用离线模型，请选择启动器第 4 项切换，或先执行 -Stop 再用 -DeepSeek 启动。' }
        $base = "http://127.0.0.1:$($running.port)"
    }
    $ready = $false
    for ($i=0; $i -lt 120; $i++) {
        if ($product.HasExited) { throw "工作台启动失败，见 $dir/service.log" }
        try {
            $ready = (Invoke-RestMethod "$base/review/config" -TimeoutSec 2).instanceId -ceq $settings.instance -and
                (Invoke-RestMethod "$base/actuator/health/readiness" -TimeoutSec 2).status -eq 'UP'
        } catch { }
        if ($ready) { break }
        Start-Sleep -Milliseconds 400
    }
    if (!$ready) { throw "未能确认本机工作台身份或就绪状态，见 $dir/service.log" }
    if ($NoBrowser -and !$PassThru) { Write-Host "工作台已就绪 $base/"; return }
    $entryPage = "$base/review/index.html"
    if ($Vue) {
        # 票据只能在签发它的服务兑换，先核对 Vite 代理指向同一个本机实例。
        $frontend = 'http://127.0.0.1:5173'
        try { $frontendConfig = Invoke-RestMethod "$frontend/review/config" -TimeoutSec 3 }
        catch { throw '无法连接 Vue 工作台，请先在 frontend 目录执行 npm run dev，并检查后端代理端口。' }
        if ($frontendConfig.instanceId -cne $settings.instance) { throw 'Vite 代理连接了其他实例，请检查 LEDGER_BACKEND_ORIGIN。' }
        $entryPage = "$frontend/workbench/"
    }
    $link = Invoke-RestMethod -Method Post -Uri "$base/v1/session/links" -Headers @{Authorization="Bearer $(Get-AccessToken $rsa $Role)"}
    $entry = "$entryPage#ticket=$($link.ticket)"
    if ($PassThru) { return $entry }
    Start-Process -FilePath $entry
    Write-Host "工作台已打开 $entryPage"
} finally { $rsa.Dispose(); $lock.Dispose() }
