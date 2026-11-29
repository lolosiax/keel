<#
.SYNOPSIS
    Linux 目标的插件冒烟：构建 Host + hello，本地跑 WSL（linuxX64）或产出可上传的 linuxArm64 目录。

.DESCRIPTION
    默认走 linuxX64 + WSL：构建 release Host 与 hello 的 `.keel`，在 WSL 里启动、
    请求 /healthz、/hello、/echo，并检查退出码与崩溃报告。
    `-SingleFile` 改为构建单 exe（内嵌 bundle + Linux trailer），不依赖 plugins 目录。
    `-Target linuxArm64` 只产出运行目录，不执行（Windows 无法直接跑 arm64），
    目录可直接打包上传到 RK3566。

.EXAMPLE
    pwsh scripts/smoke-linux.ps1
    pwsh scripts/smoke-linux.ps1 -SingleFile
    pwsh scripts/smoke-linux.ps1 -Target linuxArm64 -ServeMs 12000
#>
param(
    [ValidateSet('linuxX64', 'linuxArm64')]
    [string]$Target = 'linuxX64',
    [int]$ServeMs = 12000,
    [int]$Port = 18191,
    [switch]$SingleFile,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$gradlew = Join-Path $repo 'gradlew.bat'
$jvmArgs = '-Dorg.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=1g'
$includes = @(
    '--include-build=../keel-api',
    '--include-build=../keel-classpath',
    '--include-build=../keel-classpath-full',
    '--include-build=../keel-abi',
    '--include-build=../keel-logger-compiler-plugin'
)
$suffix = $Target.Substring(0, 1).ToUpper() + $Target.Substring(1)

function Invoke-Gradle([string]$projectDir, [string[]]$tasks, [string[]]$extra = @()) {
    $args = @('-p', (Join-Path $repo $projectDir)) + $tasks + $includes + $extra +
        @('-Dhttp.proxyHost=', '-Dhttps.proxyHost=', $jvmArgs)
    & $gradlew @args
    if ($LASTEXITCODE -ne 0) { throw "Gradle 失败：$projectDir $($tasks -join ' ')" }
}

if (-not $SkipBuild) {
    if ($SingleFile) {
        # 单 exe 使用 mavenLocal 里的 release launcher；先确保是当前源码构建的版本
        Invoke-Gradle 'keel-launcher' @(
            "keelLauncherPackageRelease$suffix",
            "publishLauncherRelease${suffix}PublicationToMavenLocal"
        ) @('--include-build=../keel-host')
        Invoke-Gradle 'keel-example-hello' @(
            'keelExecutable',
            '-Pkeel.executable=true',
            "-Pkeel.targets=$Target",
            '-Pkeel.buildType=RELEASE'
        )
    } else {
        Invoke-Gradle 'keel-host' @("linkReleaseExecutable$Target")
        Invoke-Gradle 'keel-example-hello' @(
            'keelPackageRelease',
            "-Pkeel.targets=$Target",
            '-Pkeel.buildType=RELEASE'
        )
    }
}

$runDir = Join-Path $repo "build/smoke-linux/$Target"
if (Test-Path $runDir) { Remove-Item -Recurse -Force $runDir }
New-Item -ItemType Directory -Force -Path $runDir | Out-Null

if ($SingleFile) {
    $appExe = Join-Path $repo "keel-example-hello/build/keel/$Target/keel-example-hello"
    if (-not (Test-Path $appExe)) { throw "找不到单 exe：$appExe" }
    Copy-Item $appExe (Join-Path $runDir 'keel-example-hello')
    $runExe = 'keel-example-hello'
    $mode = 'single'
} else {
    $hostExe = Join-Path $repo "keel-host/build/bin/$Target/releaseExecutable/keel-host.kexe"
    if (-not (Test-Path $hostExe)) { throw "找不到 Host：$hostExe" }
    $pluginPackage = Get-ChildItem (Join-Path $repo 'keel-example-hello/build/keel') -Filter '*-release.keel' |
        Sort-Object LastWriteTime | Select-Object -Last 1
    if (-not $pluginPackage) { throw '找不到 hello 的 release .keel，请先构建 keelPackageRelease' }
    New-Item -ItemType Directory -Force -Path (Join-Path $runDir 'plugins') | Out-Null
    Copy-Item $hostExe (Join-Path $runDir 'keel-host.kexe')
    Copy-Item $pluginPackage.FullName (Join-Path $runDir 'plugins/keel-example-hello.keel')
    $runExe = 'keel-host.kexe'
    $mode = 'plugins'
}
Write-Host "运行目录：$runDir"

if ($Target -eq 'linuxArm64') {
    Write-Host 'linuxArm64 产物已就绪；把整个目录传到板子后执行：'
    Write-Host "  chmod +x $runExe"
    if ($SingleFile) {
        Write-Host "  KEEL_DATA_HOME=`$PWD/data KEEL_CACHE_HOME=`$PWD/cache ./$runExe --http=$Port --serve-ms=$ServeMs"
    } else {
        Write-Host "  KEEL_DATA_HOME=`$PWD/data KEEL_CACHE_HOME=`$PWD/cache ./$runExe --plugins ./plugins --http=$Port --serve-ms=$ServeMs"
    }
    return
}

# WSL 里跑：路径经 /mnt 映射；脚本单独写入，避免 PowerShell 引号层层转义
$wslDir = "/tmp/keel-smoke-$Target"
$linuxRepo = '/mnt/' + $repo.Substring(0, 1).ToLower() + $repo.Substring(2).Replace('\', '/')
$runScript = Join-Path $runDir 'run.sh'
$bash = @'
set -e
MODE="$1"
EXE="$2"
PORT="$3"
SERVE_MS="$4"
rm -rf data cache logs
export KEEL_DATA_HOME="$PWD/data"
export KEEL_CACHE_HOME="$PWD/cache"
export NO_COLOR=1
if [ "$MODE" = "single" ]; then
    ./"$EXE" --http="$PORT" --serve-ms="$SERVE_MS" > host.log 2>&1 &
else
    ./"$EXE" --plugins ./plugins --http="$PORT" --serve-ms="$SERVE_MS" > host.log 2>&1 &
fi
pid=$!
trap 'kill $pid 2>/dev/null || true' EXIT
sleep 5
check() {
    code=$(curl -sS -m 5 -o /dev/null -w '%{http_code}' "$1")
    if [ "$code" != "200" ]; then
        echo "FAIL $1 -> $code"
        cat host.log
        exit 1
    fi
    echo "PASS $1 -> 200"
}
check "http://127.0.0.1:$PORT/healthz"
check "http://127.0.0.1:$PORT/hello"
code=$(curl -sS -m 5 -o /tmp/keel-echo -w '%{http_code}' -X POST \
    -H 'Content-Type: application/json' --data '{"a":1}' "http://127.0.0.1:$PORT/echo")
[ "$code" = "200" ] || { echo "FAIL /echo -> $code"; exit 1; }
[ "$(cat /tmp/keel-echo)" = '{"a":1}' ] || { echo "FAIL /echo body"; exit 1; }
echo "PASS /echo -> 200"
wait $pid
trap - EXIT
if [ "$MODE" = "single" ]; then
    grep -q 'source: embedded://' data/logs/keel-*.log || {
        echo 'FAIL 未从内嵌 bundle 加载插件'
        exit 1
    }
fi
if ls data/logs/crash/*.log >/dev/null 2>&1; then
    echo 'FAIL 出现崩溃报告'
    ls data/logs/crash
    exit 1
fi
echo 'PASS 启动 / HTTP / 优雅停机'
'@
Set-Content -Path $runScript -Value $bash -Encoding utf8NoBOM
# 统一成 LF，WSL 下 bash 才不报 $'\r'
(Get-Content $runScript -Raw).Replace("`r`n", "`n") | Set-Content -Path $runScript -Encoding utf8NoBOM -NoNewline

$wslRun = "$linuxRepo/build/smoke-linux/$Target/run.sh"
& wsl -e bash -lc "rm -rf $wslDir && cp -r '$linuxRepo/build/smoke-linux/$Target' $wslDir && cd $wslDir && chmod +x '$runExe' run.sh && bash run.sh $mode '$runExe' $Port $ServeMs"
if ($LASTEXITCODE -ne 0) { throw "冒烟失败（退出码 $LASTEXITCODE），日志：$runDir/host.log" }
Write-Host '冒烟通过'
