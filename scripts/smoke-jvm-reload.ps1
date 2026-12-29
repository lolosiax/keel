<#
.SYNOPSIS
    JVM 调试回路热重载冒烟：basic-biz + rbac + image + ai，验证 `reload <id>`。

.DESCRIPTION
    启动多插件 JVM Host 后，通过 stdin 控制台依次执行：

    1. `reload image`：ClassLoader 丢弃重建，`module` 变化，缩略图接口仍可用；
    2. `reload basic-biz`：认证提供者重建，旧会话 token 仍有效（会话在库里，只清缓存）。

    控制台需要真实 stdin，所以这里用 .NET 进程 + 嵌套 pwsh 直接跑 `keelRunJvm`，
    而不是 `Start-Process`（后者只能重定向 stdin 到文件，无法追加命令）。

    前置条件：本机已发布 jvm 变体（`gradlew publishAllToMavenLocal`），
    `keel-image` 改过之后需要 `publishJvmPublicationToMavenLocal`。

.EXAMPLE
    pwsh scripts/smoke-jvm-reload.ps1
    pwsh scripts/smoke-jvm-reload.ps1 -SkipBuild -Port 7194
#>
param(
    [int]$Port = 7194,
    [int]$TimeoutSec = 240,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$gradlew = Join-Path $repo 'gradlew.bat'
$logDir = Join-Path $repo 'work/jvm-smoke'
$log = Join-Path $logDir 'reload.log'
$errLog = Join-Path $logDir 'reload.err.log'
$base = "http://127.0.0.1:$Port"
$gradleArgs = @('--console=plain', '-Dhttp.proxyHost=', '-Dhttps.proxyHost=')

$plugins = @(
    @{ Dir = 'keel-plugin-basic-biz'; Id = 'basic-biz' },
    @{ Dir = 'keel-plugin-basic-rbac'; Id = 'rbac' },
    @{ Dir = 'keel-plugin-image'; Id = 'image' },
    @{ Dir = 'keel-plugin-ai'; Id = 'ai' }
)

function Invoke-Gradle([string[]]$tasks) {
    & $gradlew @tasks @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw "Gradle 失败：$($tasks -join ' ')" }
}

if (-not $SkipBuild) {
    foreach ($plugin in $plugins) {
        Invoke-Gradle @('-p', $plugin.Dir, '-Pkeel.jvmDebug=true', 'keelJvmDevManifest', '-q')
    }
}

$pluginsRoot = Join-Path $repo 'keel-plugin-basic-biz/build/keel-dev/plugins'
foreach ($plugin in $plugins) {
    if ($plugin.Id -eq 'basic-biz') { continue }
    $source = Join-Path (Join-Path $repo $plugin.Dir) "build/keel-dev/plugins/$($plugin.Id)"
    if (-not (Test-Path $source)) { throw "缺少调试清单：$source" }
    Copy-Item $source -Destination $pluginsRoot -Recurse -Force
}

if (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue) {
    throw "端口 $Port 已被占用，先停掉残留的 Host"
}

New-Item -ItemType Directory -Force -Path $logDir | Out-Null
Remove-Item $log, $errLog -ErrorAction SilentlyContinue

$dbFile = Join-Path $logDir 'reload.db'
Remove-Item "$dbFile", "$dbFile-wal", "$dbFile-shm" -ErrorAction SilentlyContinue
$env:KEEL_DB_URL = "sqlite://$($dbFile -replace '\\','/')"

# gradlew.bat 需要 shell 才能执行；嵌套 pwsh 的 stdin 会透传到 JavaExec 的控制台
$runner = Join-Path $logDir 'run-host.ps1'
@"
& '$gradlew' -p keel-plugin-basic-biz '-Pkeel.jvmDebug=true' '-Pkeel.run.port=$Port' keelRunJvm --no-daemon --console=plain
"@ | Set-Content -Path $runner -Encoding UTF8

# PowerShell 事件回调没有 Runspace，收流必须在 C# 侧做
Add-Type -TypeDefinition @'
using System;
using System.Diagnostics;
using System.IO;
using System.Text;

public static class KeelStreamPump {
    public static Process Start(string fileName, string arguments, string workingDir, string outFile, string errFile) {
        var psi = new ProcessStartInfo(fileName, arguments) {
            WorkingDirectory = workingDir,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        var process = new Process { StartInfo = psi };
        var outWriter = new StreamWriter(outFile, false, new UTF8Encoding(false)) { AutoFlush = true };
        var errWriter = new StreamWriter(errFile, false, new UTF8Encoding(false)) { AutoFlush = true };
        process.OutputDataReceived += (s, e) => { if (e.Data != null) outWriter.WriteLine(e.Data); };
        process.ErrorDataReceived += (s, e) => { if (e.Data != null) errWriter.WriteLine(e.Data); };
        process.Start();
        process.BeginOutputReadLine();
        process.BeginErrorReadLine();
        return process;
    }
}
'@

$pwsh = (Get-Process -Id $PID).Path
$hostProcess = [KeelStreamPump]::Start(
    $pwsh, "-NoProfile -ExecutionPolicy Bypass -File `"$runner`"", $repo, $log, $errLog)

function Send-Command([string]$text) {
    $hostProcess.StandardInput.WriteLine($text)
    $hostProcess.StandardInput.Flush()
}

function Wait-Until([scriptblock]$probe, [int]$seconds, [string]$what) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) {
        if (& $probe) { return }
        Start-Sleep -Milliseconds 400
    }
    throw "等待超时：$what（日志 $log）"
}

function Read-Log() {
    if (Test-Path $log) { Get-Content $log -Raw -ErrorAction SilentlyContinue } else { '' }
}

# 日志经过 Gradle 转码，中文可能乱码；只匹配稳定的 ASCII 片段
function Count-Load([string]$mainClass) {
    $text = Read-Log
    if (-not $text) { return 0 }
    ([regex]::Matches($text, [regex]::Escape("main=$mainClass"))).Count
}

try {
    Wait-Until {
        try {
            $probe = Invoke-WebRequest "$base/api/permission/my" -Method Post -ContentType 'application/json' `
                -Body '{}' -UseBasicParsing -SkipHttpErrorCheck -TimeoutSec 2
            $probe.StatusCode -eq 401
        } catch { $false }
    } $TimeoutSec 'Host 就绪'

    # ------------------------------------------------ 准备账号与一张 PNG
    $user = "reload$([DateTime]::Now.ToString('HHmmss'))"
    $phone = "139" + (Get-Random -Minimum 10000000 -Maximum 99999999)
    $register = Invoke-WebRequest "$base/api/register" -Method Post -ContentType 'application/json' `
        -Body (@{ userName = $user; password = 'reload-123'; phone = $phone } | ConvertTo-Json -Compress) `
        -UseBasicParsing -SkipHttpErrorCheck
    if ($register.StatusCode -ne 200) { throw "注册失败：$($register.StatusCode) $($register.Content)" }
    $login = Invoke-WebRequest "$base/api/login" -Method Post -ContentType 'application/json' `
        -Body (@{ userName = $user; password = 'reload-123' } | ConvertTo-Json -Compress) `
        -UseBasicParsing -SkipHttpErrorCheck
    if ($login.StatusCode -ne 200) { throw "登录失败：$($login.StatusCode) $($login.Content)" }
    $token = ($login.Content | ConvertFrom-Json).data.authorization
    $auth = @{ Authorization = "Bearer $token" }

    Add-Type -AssemblyName System.Drawing
    $bitmap = [System.Drawing.Bitmap]::new(64, 48)
    $pngStream = [System.IO.MemoryStream]::new()
    try {
        for ($y = 0; $y -lt 48; $y++) {
            for ($x = 0; $x -lt 64; $x++) {
                $bitmap.SetPixel($x, $y, [System.Drawing.Color]::FromArgb(255, ($x * 4), ($y * 5), (($x + $y) * 2)))
            }
        }
        $bitmap.Save($pngStream, [System.Drawing.Imaging.ImageFormat]::Png)
        $png = $pngStream.ToArray()
    } finally {
        $bitmap.Dispose()
        $pngStream.Dispose()
    }

    $ingest = Invoke-WebRequest "$base/api/image/ingest" -Method Post -Headers $auth `
        -ContentType 'application/octet-stream' -Body $png -UseBasicParsing -SkipHttpErrorCheck
    if ($ingest.StatusCode -ne 200) { throw "图片上传失败：$($ingest.StatusCode) $($ingest.Content)" }
    $hash = ($ingest.Content | ConvertFrom-Json).data.hash
    $thumb = Invoke-WebRequest "$base/api/image/$hash/thumb?edge=64" -Headers $auth `
        -UseBasicParsing -SkipHttpErrorCheck
    if ($thumb.StatusCode -ne 200) { throw "重载前缩略图失败：$($thumb.StatusCode)" }
    Write-Host "image: $hash"

    # ------------------------------------------------ reload image
    $imageMain = 'moe.lolosia.keel.plugins.image.ImagePlugin'
    if ((Count-Load $imageMain) -ne 1) { throw "image 启动次数异常：$(Count-Load $imageMain)" }

    Send-Command 'plugins info image'
    Start-Sleep -Milliseconds 1500
    $first = [regex]::Match((Read-Log), 'module\s*:\s*(\d+)')
    if (-not $first.Success) { throw "读不到 image module id（日志 $log）" }
    $moduleBefore = [int]$first.Groups[1].Value

    Send-Command 'reload image'
    Wait-Until { (Count-Load $imageMain) -ge 2 } 60 'image 重新加载'
    Send-Command 'plugins info image'
    Start-Sleep -Milliseconds 1500
    $modules = [regex]::Matches((Read-Log), 'module\s*:\s*(\d+)')
    $moduleAfter = [int]$modules[$modules.Count - 1].Groups[1].Value
    Write-Host "image module: $moduleBefore -> $moduleAfter"
    if ($moduleAfter -le $moduleBefore) { throw "module 未变化：$moduleBefore -> $moduleAfter" }

    $thumbAgain = Invoke-WebRequest "$base/api/image/$hash/thumb?edge=64" -Headers $auth `
        -UseBasicParsing -SkipHttpErrorCheck
    if ($thumbAgain.StatusCode -ne 200) { throw "重载后缩略图失败：$($thumbAgain.StatusCode)" }
    Write-Host 'image reload ok'

    # ------------------------------------------------ reload basic-biz（认证提供者）
    $bizMain = 'moe.lolosia.keel.plugins.basic.biz.BasicBizPlugin'
    Send-Command 'reload basic-biz'
    Wait-Until { (Count-Load $bizMain) -ge 2 } 60 'basic-biz 重新加载'
    $myInfo = Invoke-WebRequest "$base/api/user/myInfo" -Method Post -Headers $auth `
        -ContentType 'application/json' -Body '{}' -UseBasicParsing -SkipHttpErrorCheck
    if ($myInfo.StatusCode -ne 200) {
        throw "重载 authn 后旧 token 失效：$($myInfo.StatusCode) $($myInfo.Content)"
    }
    Write-Host 'basic-biz reload ok（旧 token 仍有效）'

    Write-Host "JVM 热重载冒烟通过（http://127.0.0.1:$Port）"
} finally {
    if ($hostProcess -and -not $hostProcess.HasExited) {
        & taskkill /T /F /PID $hostProcess.Id | Out-Null
    }
    Remove-Item Env:KEEL_DB_URL -ErrorAction SilentlyContinue
}
