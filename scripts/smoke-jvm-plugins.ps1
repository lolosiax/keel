<#
.SYNOPSIS
    JVM 调试回路多插件冒烟：basic-biz + rbac + image + ai。

.DESCRIPTION
    把四个插件的 JVM 调试清单汇到 basic-biz 的 `build/keel-dev/plugins` 下，
    用 `keelRunJvm` 启动一个 JVM Host（SQLite），验证：

    - basic-biz：注册 / 登录 / 鉴权（401） / 我的信息；
    - rbac：`/api/permission/my`；
    - image：PNG 上传 → 默认 WebP 缩略图（JVM 侧编码）→ WebP 再上传（JVM 侧解码）→ 原图 / Range；
    - ai：未配置密钥时的 503 与无权限时的 403。

    前置条件：本机已至少执行过一次 `gradlew publishAllToMavenLocal`；
    `keel-image` 改过之后需要 `publishJvmPublicationToMavenLocal`。

.EXAMPLE
    pwsh scripts/smoke-jvm-plugins.ps1
    pwsh scripts/smoke-jvm-plugins.ps1 -SkipBuild -Port 7193
#>
param(
    [int]$Port = 7193,
    [int]$TimeoutSec = 240,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$gradlew = Join-Path $repo 'gradlew.bat'
$logDir = Join-Path $repo 'work/jvm-smoke'
$log = Join-Path $logDir 'plugins.log'
$errLog = Join-Path $logDir 'plugins.err.log'
$gradleArgs = @('--console=plain', '-Dhttp.proxyHost=', '-Dhttps.proxyHost=')

# 插件清单：顺序即构建顺序；basic-biz 同时充当 keelRunJvm 的宿主工程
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

# Host 只扫一个 dev-plugins 根目录：把其它插件的清单拷到 basic-biz 的构建目录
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

# 每次用全新的 SQLite 文件，注册的用户不会互相干扰
$dbFile = Join-Path $logDir 'plugins.db'
Remove-Item "$dbFile", "$dbFile-wal", "$dbFile-shm" -ErrorAction SilentlyContinue
$previousDbUrl = $env:KEEL_DB_URL
$env:KEEL_DB_URL = "sqlite://$($dbFile -replace '\\','/')"

$hostProcess = Start-Process -FilePath $gradlew -WorkingDirectory $repo -PassThru `
    -ArgumentList (@(
        '-p', 'keel-plugin-basic-biz', '-Pkeel.jvmDebug=true',
        "-Pkeel.run.port=$Port", 'keelRunJvm', '--no-daemon'
    ) + $gradleArgs) `
    -RedirectStandardOutput $log -RedirectStandardError $errLog

$base = "http://127.0.0.1:$Port"
try {
    # 就绪探测：/api/permission/my 需要登录，Host 起来后至少会返回 401
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $ready = $false
    while (-not $ready) {
        if ((Get-Date) -gt $deadline) { throw "等待 Host 就绪超时（${TimeoutSec}s），日志：$log" }
        if ($hostProcess.HasExited) {
            throw "Host 提前退出（exit=$($hostProcess.ExitCode)），日志：$log / $errLog"
        }
        Start-Sleep -Milliseconds 600
        try {
            $probe = Invoke-WebRequest "$base/api/permission/my" -Method Post -ContentType 'application/json' `
                -Body '{}' -UseBasicParsing -SkipHttpErrorCheck -TimeoutSec 3
            $ready = $true
        } catch { }
    }

    # 四个插件都得真的加载进来（按 mainClass 匹配，避免日志中文编码问题）
    foreach ($mainClass in @(
            'moe.lolosia.keel.plugins.ai.AiPlugin',
            'moe.lolosia.keel.plugins.basic.biz.BasicBizPlugin',
            'moe.lolosia.keel.plugins.image.ImagePlugin',
            'moe.lolosia.keel.plugins.rbac.BasicRbacPlugin')) {
        $loaded = Select-String -Path $log -Pattern "main=$mainClass" -SimpleMatch
        if (-not $loaded) { throw "插件未加载：$mainClass，日志：$log" }
    }
    Write-Host 'plugins: ai / basic-biz / image / rbac 已加载'

    # ------------------------------------------------ basic-biz：注册 / 登录 / 鉴权
    $user = "smoke$([DateTime]::Now.ToString('HHmmss'))"
    $phone = "138" + (Get-Random -Minimum 10000000 -Maximum 99999999)
    $register = Invoke-WebRequest "$base/api/register" -Method Post -ContentType 'application/json' `
        -Body (@{ userName = $user; password = 'smoke-123'; phone = $phone } | ConvertTo-Json -Compress) `
        -UseBasicParsing -SkipHttpErrorCheck
    if ($register.StatusCode -ne 200) { throw "注册失败：$($register.StatusCode) $($register.Content)" }

    $login = Invoke-WebRequest "$base/api/login" -Method Post -ContentType 'application/json' `
        -Body (@{ userName = $user; password = 'smoke-123' } | ConvertTo-Json -Compress) `
        -UseBasicParsing -SkipHttpErrorCheck
    if ($login.StatusCode -ne 200) { throw "登录失败：$($login.StatusCode) $($login.Content)" }
    $token = ($login.Content | ConvertFrom-Json).data.authorization
    if (-not $token) { throw "登录未返回 Authorization：$($login.Content)" }
    $auth = @{ Authorization = "Bearer $token" }
    Write-Host "login: $user ok"

    $anonymous = Invoke-WebRequest "$base/api/user/list" -Method Post -ContentType 'application/json' `
        -Body '{}' -UseBasicParsing -SkipHttpErrorCheck
    if ($anonymous.StatusCode -ne 401) { throw "未登录应返回 401，实际 $($anonymous.StatusCode)" }

    $myInfo = Invoke-RestMethod "$base/api/user/myInfo" -Method Post -Headers $auth `
        -ContentType 'application/json' -Body '{}'
    if ($myInfo.data.userName -ne $user) { throw "myInfo 用户不一致：$($myInfo | ConvertTo-Json -Compress)" }
    Write-Host "myInfo: $($myInfo.data.userName)"

    # ------------------------------------------------ rbac：当前用户权限
    $permission = Invoke-WebRequest "$base/api/permission/my" -Method Post -Headers $auth `
        -ContentType 'application/json' -Body '{}' -UseBasicParsing -SkipHttpErrorCheck
    if ($permission.StatusCode -ne 200) { throw "permission/my 失败：$($permission.StatusCode) $($permission.Content)" }
    Write-Host "permission/my: $($permission.Content)"

    # ------------------------------------------------ image：PNG 上传 → WebP 缩略图 → WebP 再上传
    # 样例在内存里生成，不依赖外部图片文件；缩略图默认 image/webp，正好验证 JVM 侧编码/解码
    Add-Type -AssemblyName System.Drawing
    $bitmap = [System.Drawing.Bitmap]::new(64, 48)
    $pngStream = [System.IO.MemoryStream]::new()
    try {
        for ($y = 0; $y -lt 48; $y++) {
            for ($x = 0; $x -lt 64; $x++) {
                $bitmap.SetPixel(
                    $x, $y,
                    [System.Drawing.Color]::FromArgb(255, ($x * 4), ($y * 5), (($x + $y) * 2))
                )
            }
        }
        $bitmap.Save($pngStream, [System.Drawing.Imaging.ImageFormat]::Png)
        $original = $pngStream.ToArray()
    } finally {
        $bitmap.Dispose()
        $pngStream.Dispose()
    }

    $ingest = Invoke-WebRequest "$base/api/image/ingest" -Method Post -Headers $auth `
        -ContentType 'application/octet-stream' -Body $original -UseBasicParsing -SkipHttpErrorCheck
    if ($ingest.StatusCode -ne 200) { throw "图片上传失败：$($ingest.StatusCode) $($ingest.Content)" }
    $imageId = ($ingest.Content | ConvertFrom-Json).data
    $hash = $imageId.hash
    Write-Host "ingest: $hash ($($imageId.format))"

    $meta = (Invoke-RestMethod "$base/api/image/$hash/meta" -Headers $auth).data
    Write-Host "meta: $($meta.width)x$($meta.height) $($meta.format)"
    if ($meta.format -ne 'image/png') { throw "元信息格式异常：$($meta.format)" }
    if ($meta.width -ne 64 -or $meta.height -ne 48) {
        throw "元信息尺寸异常：$($meta.width)x$($meta.height)"
    }

    # 默认缩略图格式是 image/webp：这条同时验证 JVM 侧 WebP 编码
    $thumbFile = Join-Path $logDir 'thumb.webp'
    Invoke-WebRequest "$base/api/image/$hash/thumb?edge=128" -Headers $auth -OutFile $thumbFile -UseBasicParsing
    $thumb = [IO.File]::ReadAllBytes($thumbFile)
    $riff = [Text.Encoding]::ASCII.GetString($thumb[0..3])
    $webp = [Text.Encoding]::ASCII.GetString($thumb[8..11])
    if ($riff -ne 'RIFF' -or $webp -ne 'WEBP') { throw "缩略图不是 WebP：$riff/$webp" }
    Write-Host "thumb: $($thumb.Length) bytes webp"

    # 把缩略图（WebP）再传一次：验证 JVM 侧 WebP 解码 + 再次编码
    $reIngest = Invoke-WebRequest "$base/api/image/ingest" -Method Post -Headers $auth `
        -ContentType 'application/octet-stream' -Body $thumb -UseBasicParsing -SkipHttpErrorCheck
    if ($reIngest.StatusCode -ne 200) { throw "WebP 再上传失败：$($reIngest.StatusCode) $($reIngest.Content)" }
    $webpId = ($reIngest.Content | ConvertFrom-Json).data
    if ($webpId.format -ne 'image/webp') { throw "WebP 识别异常：$($webpId.format)" }
    $webpMeta = (Invoke-RestMethod "$base/api/image/$($webpId.hash)/meta" -Headers $auth).data
    Write-Host "webp re-ingest: $($webpMeta.width)x$($webpMeta.height) $($webpMeta.format)"
    if ($webpMeta.format -ne 'image/webp') { throw "WebP 元信息异常：$($webpMeta.format)" }

    $originalFile = Join-Path $logDir 'original.png'
    Invoke-WebRequest "$base/api/image/$hash" -Headers $auth -OutFile $originalFile -UseBasicParsing
    $roundTrip = [IO.File]::ReadAllBytes($originalFile)
    if ($roundTrip.Length -ne $original.Length) {
        throw "原图长度不一致：$($roundTrip.Length) != $($original.Length)"
    }

    $range = Invoke-WebRequest "$base/api/image/$hash" -Headers ($auth + @{ Range = 'bytes=0-9' }) `
        -UseBasicParsing -SkipHttpErrorCheck
    if ($range.StatusCode -ne 206) { throw "Range 应返回 206，实际 $($range.StatusCode)" }
    Write-Host 'image: ingest(png) / meta / thumb(webp) / re-ingest(webp) / original / range ok'

    # ------------------------------------------------ ai：无密钥 503 / 无权限 403
    $chat = Invoke-WebRequest "$base/api/ai/chat" -Method Post -Headers $auth `
        -ContentType 'application/json' -Body '{"messages":[{"role":"user","content":"hi"}]}' `
        -UseBasicParsing -SkipHttpErrorCheck
    if ($chat.StatusCode -ne 503) { throw "AI 未配置密钥应返回 503，实际 $($chat.StatusCode)：$($chat.Content)" }
    if ($chat.Content -notmatch 'apiKey|密钥') { throw "AI 503 响应缺少提示：$($chat.Content)" }

    $usage = Invoke-WebRequest "$base/api/ai/usage" -Method Post -Headers $auth `
        -ContentType 'application/json' -Body '{}' -UseBasicParsing -SkipHttpErrorCheck
    if ($usage.StatusCode -ne 403) { throw "AI 用量接口应 403（普通用户无 ai.usage），实际 $($usage.StatusCode)" }
    Write-Host 'ai: 503（缺密钥）/ 403（无权限）ok'

    Write-Host "JVM 多插件冒烟通过（$base）"
} finally {
    if ($hostProcess -and -not $hostProcess.HasExited) {
        & taskkill /T /F /PID $hostProcess.Id | Out-Null
    }
    if ($null -eq $previousDbUrl) {
        Remove-Item Env:KEEL_DB_URL -ErrorAction SilentlyContinue
    } else {
        $env:KEEL_DB_URL = $previousDbUrl
    }
}
