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
    # 根模块元数据（.module）与 jvm 变体都要进 ~/.m2：只发 jvm 变体时，
    # `moe.lolosia.keel:keel-host:<version>` 的变体选择会找不到根模块。
    Invoke-Gradle @(
        ':keel-abi-jvm:publishToMavenLocal',
        ':keel-plugin-ksp:publishToMavenLocal',
        ':keel-router-ksp:publishToMavenLocal',
        ':keel-ai-ksp:publishToMavenLocal',
        ':keel-orm-ksp:publishToMavenLocal',
        ':keel-logger-compiler-plugin:publishToMavenLocal',
        ':keel-classpath:publishKotlinMultiplatformPublicationToMavenLocal',
        ':keel-classpath:publishJvmPublicationToMavenLocal',
        ':keel-classpath-full:publishKotlinMultiplatformPublicationToMavenLocal',
        ':keel-classpath-full:publishJvmPublicationToMavenLocal',
        ':keel-api:publishKotlinMultiplatformPublicationToMavenLocal',
        ':keel-api:publishJvmPublicationToMavenLocal',
        ':keel-database-api:publishKotlinMultiplatformPublicationToMavenLocal',
        ':keel-database-api:publishJvmPublicationToMavenLocal',
        ':keel-orm:publishKotlinMultiplatformPublicationToMavenLocal',
        ':keel-orm:publishJvmPublicationToMavenLocal',
        ':keel-host:publishKotlinMultiplatformPublicationToMavenLocal',
        ':keel-host:publishJvmPublicationToMavenLocal'
    )
}

if (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue) {
    throw "端口 $Port 已被占用，先停掉残留的 Host"
}

New-Item -ItemType Directory -Force -Path $logDir | Out-Null
Remove-Item $log, $errLog -ErrorAction SilentlyContinue

# JVM 数据库能力：用临时 SQLite 文件跑一次 exec / query / 事务自检
$dbFile = Join-Path $logDir 'hello.db'
Remove-Item "$dbFile", "$dbFile-wal", "$dbFile-shm" -ErrorAction SilentlyContinue
$previousDbUrl = $env:KEEL_DB_URL
$env:KEEL_DB_URL = "sqlite://$($dbFile -replace '\\','/')"

$hostProcess = Start-Process -FilePath $gradlew -WorkingDirectory $repo -PassThru `
    -ArgumentList (@('-p', 'keel-example-hello', 'keelRunJvm', '--no-daemon') + $gradleArgs) `
    -RedirectStandardOutput $log -RedirectStandardError $errLog

$base = "http://127.0.0.1:$Port"
try {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $auth = @{ Authorization = 'Bearer hello' }
    $response = $null
    while (-not $response) {
        if ((Get-Date) -gt $deadline) { throw "等待 Host 就绪超时（${TimeoutSec}s），日志：$log" }
        if ($hostProcess.HasExited) {
            throw "Host 提前退出（exit=$($hostProcess.ExitCode)），日志：$log / $errLog"
        }
        Start-Sleep -Milliseconds 500
        try {
            $response = Invoke-WebRequest "$base/api/hello/greeting?name=jvm" -Headers $auth `
                -UseBasicParsing -TimeoutSec 3
        } catch { }
    }

    $greeting = ($response.Content | ConvertFrom-Json).data
    Write-Host "greeting: $($greeting | ConvertTo-Json -Compress)"
    if ($greeting.message -notmatch 'hello') { throw "greeting 响应异常：$($response.Content)" }
    if ($greeting.user -ne 'hello') { throw "鉴权后 user 未注入：$($response.Content)" }

    # JVM 数据库能力：hello 在 onLoad 里跑 exec / query / 参数绑定 / 事务回滚
    $dbDeadline = (Get-Date).AddSeconds(30)
    $dbLine = $null
    while (-not $dbLine -and (Get-Date) -lt $dbDeadline) {
        Start-Sleep -Milliseconds 300
        if (Test-Path $log) {
            $dbLine = Get-Content $log -ErrorAction SilentlyContinue |
                Where-Object { $_ -match 'database-jvm\[' } | Select-Object -Last 1
        }
    }
    Write-Host "database: $dbLine"
    if (-not $dbLine) { throw "JVM 数据库自检未通过，日志：$log" }
    $dbFailure = Select-String -Path $log -Pattern 'database-jvm: 自检失败' -ErrorAction SilentlyContinue
    if ($dbFailure) { throw "JVM 数据库自检失败：$($dbFailure.Line)" }

    # ORM 垂直切片（EntityMetas 注册 / insert / 条件 / 分页 / 软删除 / 事务）
    $ormLine = $null
    $ormDeadline = (Get-Date).AddSeconds(30)
    while (-not $ormLine -and (Get-Date) -lt $ormDeadline) {
        $ormLine = Get-Content $log -ErrorAction SilentlyContinue |
            Where-Object { $_ -match 'orm-jvm\[' } | Select-Object -Last 1
        if (-not $ormLine) { Start-Sleep -Milliseconds 300 }
    }
    Write-Host "orm: $ormLine"
    if (-not $ormLine) { throw "JVM ORM 自检未通过，日志：$log" }

    # 未登录 / 无权限：/api/ 下必须 401 / 403
    $anonymous = Invoke-WebRequest "$base/api/hello/greeting" -UseBasicParsing -SkipHttpErrorCheck
    if ($anonymous.StatusCode -ne 401) { throw "未登录应返回 401，实际 $($anonymous.StatusCode)" }
    $guest = Invoke-WebRequest "$base/api/hello/greeting" -Headers @{ Authorization = 'Bearer guest' } `
        -UseBasicParsing -SkipHttpErrorCheck
    if ($guest.StatusCode -ne 403) { throw "无权限应返回 403，实际 $($guest.StatusCode)" }

    $echo = (Invoke-RestMethod "$base/api/hello/echo" -Method Post -Headers $auth `
            -ContentType 'application/json' -Body '{"text":"jvm-smoke"}').data
    Write-Host "echo: $($echo | ConvertTo-Json -Compress)"
    if ($echo.echo -ne 'jvm-smoke') { throw "echo 响应异常：$($echo | ConvertTo-Json -Compress)" }

    # Context 跨插件句柄：经 Host 回环读组件与请求路径
    $bridge = (Invoke-RestMethod "$base/api/hello/context-bridge" -Headers $auth).data
    Write-Host "context-bridge: $($bridge.echo)"
    if ($bridge.echo -notmatch 'components=keel.web.request') {
        throw "Context 共享异常：$($bridge | ConvertTo-Json -Compress)"
    }
    if ($bridge.echo -notmatch 'path=/api/hello/context-bridge') {
        throw "Context 请求快照异常：$($bridge.echo)"
    }

    # 站点与静态挂载：根跳转、web index、private（bearer+permission）、storage files
    $handler = [System.Net.Http.HttpClientHandler]::new()
    $handler.AllowAutoRedirect = $false
    $client = [System.Net.Http.HttpClient]::new($handler)
    try {
        $rootRedirect = $client.GetAsync("$base/").GetAwaiter().GetResult()
        if ([int]$rootRedirect.StatusCode -ne 302) {
            throw "根路径应 302，实际 $([int]$rootRedirect.StatusCode)"
        }
    } finally {
        $client.Dispose()
        $handler.Dispose()
    }
    $index = Invoke-WebRequest "$base/hello/" -UseBasicParsing
    Write-Host "site /hello/: $($index.StatusCode) $($index.Headers['Content-Type'])"
    if ($index.StatusCode -ne 200) { throw "/hello/ 应返回 index" }
    $private = Invoke-WebRequest "$base/res/hello/private/index.html" -Headers $auth -UseBasicParsing
    if ($private.StatusCode -ne 200) { throw "private 资源应 200，实际 $($private.StatusCode)" }
    $storage = Invoke-WebRequest "$base/res/hello/files/hello.txt" -UseBasicParsing
    if ($storage.StatusCode -ne 200 -or $storage.Content -notmatch 'hello storage') {
        throw "storage 挂载异常：$($storage.StatusCode) $($storage.Content)"
    }

    # WebSocket 回显：握手 → 发文本 → 收文本
    $ws = [System.Net.WebSockets.ClientWebSocket]::new()
    $cts = [System.Threading.CancellationTokenSource]::new()
    try {
        $ws.ConnectAsync([Uri]"ws://127.0.0.1:$Port/ws/echo", $cts.Token).GetAwaiter().GetResult() | Out-Null
        $payload = [Text.Encoding]::UTF8.GetBytes('ws-jvm')
        $ws.SendAsync(
            [System.ArraySegment[byte]]::new($payload),
            [System.Net.WebSockets.WebSocketMessageType]::Text,
            $true,
            $cts.Token
        ).GetAwaiter().GetResult() | Out-Null
        $buffer = New-Object byte[] 1024
        $received = $ws.ReceiveAsync(
            [System.ArraySegment[byte]]::new($buffer),
            $cts.Token
        ).GetAwaiter().GetResult()
        $text = [Text.Encoding]::UTF8.GetString($buffer, 0, $received.Count)
        Write-Host "websocket: $text"
        if ($text -ne 'ws-jvm') { throw "WebSocket 回显异常：$text" }
        $ws.CloseAsync(
            [System.Net.WebSockets.WebSocketCloseStatus]::NormalClosure,
            'smoke',
            $cts.Token
        ).GetAwaiter().GetResult() | Out-Null
    } finally {
        $ws.Dispose()
        $cts.Dispose()
    }

    # 出站 HTTP（ctx.http）：Host 代发，插件只拿状态码与字节
    $target = [uri]::EscapeDataString("$base/hello/")
    $fetch = (Invoke-RestMethod "$base/api/hello/fetch?url=$target" -Headers $auth).data
    Write-Host "fetch: $($fetch.echo)"
    if ($fetch.echo -notmatch 'status=200') { throw "出站请求异常：$($fetch.echo)" }

    # 内嵌 Lua：默认脚本装载、列出并调用 summarize
    $lua = (Invoke-RestMethod "$base/api/hello/lua" -Headers $auth).data
    Write-Host "lua: $($lua.echo)"
    if ($lua.echo -notmatch 'scripts=audit,\s*guard') { throw "Lua 默认脚本未装载：$($lua.echo)" }
    if ($lua.echo -notmatch 'lua:keel') { throw "Lua 调用结果异常：$($lua.echo)" }

    # 脚本 preRoute 中间件：/api/hello/plain 被 audit 拦成 403
    $plain = Invoke-WebRequest "$base/api/hello/plain" -Headers $auth -UseBasicParsing -SkipHttpErrorCheck
    Write-Host "lua preRoute: $($plain.StatusCode) $($plain.Content)"
    if ($plain.StatusCode -ne 403 -or $plain.Content -notmatch 'blocked by lua') {
        throw "脚本 preRoute 中间件未生效：$($plain.StatusCode) $($plain.Content)"
    }

    # 脚本 outbound 中间件：命中 /blocked 的 URL 不发出网络请求
    $guardTarget = [uri]::EscapeDataString("$base/api/hello/blocked")
    $guarded = Invoke-WebRequest "$base/api/hello/fetch?url=$guardTarget" -Headers $auth `
        -UseBasicParsing -SkipHttpErrorCheck
    Write-Host "lua outbound: $($guarded.StatusCode)"
    if ($guarded.StatusCode -ne 403) { throw "脚本 outbound 中间件未生效：$($guarded.StatusCode)" }

    # 流式请求体：小请求体随事件下发，大请求体走 Host 在途队列分块拉取
    $smallBody = [byte[]]::new(1024)
    for ($i = 0; $i -lt $smallBody.Length; $i++) { $smallBody[$i] = $i -band 0xFF }
    $smallRaw = (Invoke-RestMethod "$base/api/hello/raw" -Method Post -Headers $auth `
            -ContentType 'application/octet-stream' -Body $smallBody).data
    Write-Host "raw(small): $($smallRaw.echo)"
    if ($smallRaw.echo -notmatch 'bytes=1024 chunks=1') {
        throw "小请求体读取异常：$($smallRaw.echo)"
    }

    $largeBody = [byte[]]::new(200 * 1024)
    for ($i = 0; $i -lt $largeBody.Length; $i++) { $largeBody[$i] = $i -band 0xFF }
    $largeRaw = (Invoke-RestMethod "$base/api/hello/raw" -Method Post -Headers $auth `
            -ContentType 'application/octet-stream' -Body $largeBody).data
    Write-Host "raw(large): $($largeRaw.echo)"
    if ($largeRaw.echo -notmatch 'bytes=204800') { throw "大请求体字节数异常：$($largeRaw.echo)" }
    if ($largeRaw.echo -notmatch 'streaming=true') { throw "大请求体未走流式读取：$($largeRaw.echo)" }

    # 流式响应：应分块写出，而不是先整包拼好
    $stream = (Invoke-WebRequest "$base/api/hello/stream" -Headers $auth -UseBasicParsing).Content
    Write-Host "stream: $($stream.Length) bytes"
    if ($stream -notmatch 'chunk-1' -or $stream -notmatch 'chunk-3') {
        throw "流式响应内容异常：$stream"
    }

    # Host 统计：出站计数与 Top Host 已累加；STATS_SERIES 返回空序列
    $stats = (Invoke-RestMethod "$base/api/hello/stats" -Headers $auth).data
    Write-Host "stats: $($stats.echo)"
    if ($stats.echo -notmatch 'outbound\.total=[1-9]\d*') { throw "出站统计未累加：$($stats.echo)" }

    # SSE：POST 换标识 → GET 建流（首帧 status）→ POST /registry 绑定用户
    $sseId = (Invoke-RestMethod "$base/api/sse" -Method Post -Headers @{ 'x-upgrade' = 'event-source' }).data
    if (-not $sseId) { throw 'SSE 未返回连接标识' }
    $registered = Invoke-RestMethod "$base/api/sse/registry" -Method Post -Headers $auth `
        -ContentType 'application/json' -Body (@{ sseId = $sseId } | ConvertTo-Json -Compress)
    if ($registered.code -ne 200) { throw "SSE 绑定失败：$($registered | ConvertTo-Json -Compress)" }
    $sseClient = [System.Net.Http.HttpClient]::new()
    $sseCts = [System.Threading.CancellationTokenSource]::new(8000)
    try {
        $sseRequest = [System.Net.Http.HttpRequestMessage]::new(
            [System.Net.Http.HttpMethod]::Get,
            "$base/api/sse?eventSourceId=$sseId"
        )
        $sseResponse = $sseClient.SendAsync(
            $sseRequest,
            [System.Net.Http.HttpCompletionOption]::ResponseHeadersRead,
            $sseCts.Token
        ).GetAwaiter().GetResult()
        $sseStream = $sseResponse.Content.ReadAsStreamAsync().GetAwaiter().GetResult()
        $sseBuffer = New-Object byte[] 4096
        $sseRead = $sseStream.ReadAsync($sseBuffer, 0, $sseBuffer.Length, $sseCts.Token).GetAwaiter().GetResult()
        $sseHead = [Text.Encoding]::UTF8.GetString($sseBuffer, 0, $sseRead)
        Write-Host "sse: $($sseHead.Trim())"
        if ($sseHead -notmatch 'connect successful') { throw "SSE 首帧异常：$sseHead" }
    } finally {
        $sseClient.Dispose()
        $sseCts.Dispose()
    }

    Write-Host "JVM 调试回路冒烟通过（$base）"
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
