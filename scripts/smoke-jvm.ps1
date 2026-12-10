<#
.SYNOPSIS
    JVM 调试回路冒烟：发布 jvm 调试工件、启动 keelRunJvm、请求 hello 接口。

.DESCRIPTION
    走 `keel.jvmDebug`（见 doc/jvm-debug-runtime-design.md）。脚本先用根 composite 构建
    把 jvm 变体重新发布到本机 ~/.m2，再用 keel-example-hello 的 `keelRunJvm` 启动 Host，
    校验 `/api/hello/greeting` 与 `/api/hello/echo`。

    前置条件：本机已至少执行过一次 `gradlew publishAllToMavenLocal`（补齐非 jvm 工件）；
    之后只需本脚本即可反复验证 JVM 回路。

.EXAMPLE
    pwsh scripts/smoke-jvm.ps1
    pwsh scripts/smoke-jvm.ps1 -SkipBuild -Port 7192
#>
param(
    [int]$Port = 7191,
    [int]$TimeoutSec = 180,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$gradlew = Join-Path $repo 'gradlew.bat'
$logDir = Join-Path $repo 'work/jvm-smoke'
$log = Join-Path $logDir 'host.log'
$errLog = Join-Path $logDir 'host.err.log'
$gradleArgs = @('--console=plain', '-Dhttp.proxyHost=', '-Dhttps.proxyHost=')

function Invoke-Gradle([string[]]$tasks) {
    & $gradlew @tasks @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw "Gradle 失败：$($tasks -join ' ')" }
}

if (-not $SkipBuild) {
    # jvm 变体不进远程发布（见 gradle/publishing.gradle.kts），本地调试必须显式发到 ~/.m2
    Invoke-Gradle @(
        ':keel-abi-jvm:publishToMavenLocal',
        ':keel-classpath:publishJvmPublicationToMavenLocal',
        ':keel-classpath-full:publishJvmPublicationToMavenLocal',
        ':keel-api:publishJvmPublicationToMavenLocal',
        ':keel-host:publishJvmPublicationToMavenLocal'
    )
}

if (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue) {
    throw "端口 $Port 已被占用，先停掉残留的 Host"
}

New-Item -ItemType Directory -Force -Path $logDir | Out-Null
Remove-Item $log, $errLog -ErrorAction SilentlyContinue

$hostProcess = Start-Process -FilePath $gradlew -WorkingDirectory $repo -PassThru `
    -ArgumentList (@('-p', 'keel-example-hello', 'keelRunJvm', '--no-daemon') + $gradleArgs) `
    -RedirectStandardOutput $log -RedirectStandardError $errLog

$base = "http://127.0.0.1:$Port"
try {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $response = $null
    while (-not $response) {
        if ((Get-Date) -gt $deadline) { throw "等待 Host 就绪超时（${TimeoutSec}s），日志：$log" }
        if ($hostProcess.HasExited) {
            throw "Host 提前退出（exit=$($hostProcess.ExitCode)），日志：$log / $errLog"
        }
        Start-Sleep -Milliseconds 500
        try {
            $response = Invoke-WebRequest "$base/api/hello/greeting?name=jvm" -UseBasicParsing -TimeoutSec 3
        } catch { }
    }

    $greeting = ($response.Content | ConvertFrom-Json).data
    Write-Host "greeting: $($greeting | ConvertTo-Json -Compress)"
    if ($greeting.message -notmatch 'hello') { throw "greeting 响应异常：$($response.Content)" }

    $echo = (Invoke-RestMethod "$base/api/hello/echo" -Method Post `
            -ContentType 'application/json' -Body '{"text":"jvm-smoke"}').data
    Write-Host "echo: $($echo | ConvertTo-Json -Compress)"
    if ($echo.echo -ne 'jvm-smoke') { throw "echo 响应异常：$($echo | ConvertTo-Json -Compress)" }

    Write-Host "JVM 调试回路冒烟通过（$base）"
} finally {
    if ($hostProcess -and -not $hostProcess.HasExited) {
        & taskkill /T /F /PID $hostProcess.Id | Out-Null
    }
}
