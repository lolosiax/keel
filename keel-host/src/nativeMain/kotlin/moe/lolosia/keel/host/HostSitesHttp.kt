package moe.lolosia.keel.host

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.res.Resource
import moe.lolosia.keel.api.res.ResourceAuth
import moe.lolosia.keel.api.res.ResourcePolicy
import moe.lolosia.keel.host.auth.*
import moe.lolosia.keel.host.res.HostSites
import moe.lolosia.keel.host.res.SiteMatch

/**
 * 站点出口：鉴权、条件请求、单段 Range、Content-Type 与流式写出。
 *
 * resolver 只提供元数据与内容流；files / web / 编程式挂载共用这一套 HTTP 语义。
 */
internal object HostSitesHttp {

    suspend fun handle(call: ApplicationCall, match: SiteMatch) {
        val method = call.request.httpMethod.value
        val path = call.request.path()
        if (!requireResourceAccess(call, match.policy, "$method $path")) return

        val resolved = try {
            HostSites.resolve(match)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.warn("$method $path 站点解析失败：${e.message}", tag = "Site")
            HostHttpSupport.respondFailure(call, HttpStatusCode.InternalServerError, "资源解析失败")
            return
        }
        if (resolved == null) {
            HostHttpSupport.respondLoggedText(call, "not found", HttpStatusCode.NotFound)
            return
        }
        serveResource(call, resolved.lookupName, resolved.resource, match.policy)
    }

    /**
     * 资源鉴权：默认放行；`bearer` 要求登录，配置 permission 时继续校验权限。
     *
     * `signed` 只在注册阶段拒绝，这里保留兜底分支，避免未来数据绕过校验。
     */
    private suspend fun requireResourceAccess(
        call: ApplicationCall,
        policy: ResourcePolicy,
        label: String,
    ): Boolean {
        when (policy.auth) {
            ResourceAuth.None -> return true
            ResourceAuth.Signed -> {
                HostHttpSupport.respondFailure(call, HttpStatusCode.NotImplemented, "签名资源尚未启用")
                return false
            }

            ResourceAuth.Bearer -> Unit
        }

        val headers = call.request.headers.entries()
            .associate { it.key to it.value.joinToString(",") }
        val token = HostHttpSupport.bearerToken(headers)
        val user = if (token == null) {
            null
        } else {
            try {
                HostAuth.authenticate(token)
            } catch (e: AuthUnavailableException) {
                Log.warn("$label 认证失败：${e.message}", tag = "Auth")
                HostHttpSupport.respondFailure(
                    call,
                    HttpStatusCode.ServiceUnavailable,
                    e.message ?: "认证服务不可用",
                )
                return false
            }
        }
        if (user == null) {
            HostHttpSupport.respondFailure(call, HttpStatusCode.Unauthorized, "身份认证失败，请重新登录")
            return false
        }

        val permission = policy.permission ?: return true
        if (!HostAuth.hasAuthorizer()) {
            HostHttpSupport.respondFailure(call, HttpStatusCode.ServiceUnavailable, "服务未安装授权实现")
            return false
        }
        val granted = try {
            HostAuth.authorize(user.id, listOf(permission))
        } catch (e: AuthUnavailableException) {
            Log.warn("$label 授权失败：${e.message}", tag = "Auth")
            HostHttpSupport.respondFailure(
                call,
                HttpStatusCode.ServiceUnavailable,
                e.message ?: "授权服务不可用",
            )
            return false
        }
        if (!granted) {
            HostHttpSupport.respondFailure(call, HttpStatusCode.Forbidden, "没有权限访问该资源")
            return false
        }
        return true
    }

    /** 统一的文件响应：ETag / Last-Modified / 缓存头、条件请求、单段 Range 与流式写出。 */
    private suspend fun serveResource(
        call: ApplicationCall,
        lookupName: String,
        resource: Resource,
        policy: ResourcePolicy,
    ) {
        val method = call.request.httpMethod.value
        val path = call.request.path()
        val size = resource.size
        val lastModified = resource.lastModified
        val etag = (resource.etag ?: if (size != null && lastModified != null) {
            """W/"$size-$lastModified""""
        } else {
            null
        })?.takeIf { value -> value.none { it == '\r' || it == '\n' } }

        etag?.let { call.response.headers.append(HttpHeaders.ETag, it, safeOnly = false) }
        lastModified?.let {
            call.response.headers.append(
                HttpHeaders.LastModified,
                GMTDate(it).toHttpDate(),
                safeOnly = false,
            )
        }
        if (policy.cacheControl.isNotBlank()) {
            call.response.headers.append(
                HttpHeaders.CacheControl,
                policy.cacheControl,
                safeOnly = false,
            )
        }
        if (resource.seekable && size != null) {
            call.response.headers.append(HttpHeaders.AcceptRanges, "bytes", safeOnly = false)
        }

        // 条件请求：If-None-Match 优先于 If-Modified-Since
        val ifNoneMatch = call.request.headers[HttpHeaders.IfNoneMatch]
        if (etagMatches(ifNoneMatch, etag)) {
            call.attributes.put(HostHttpSupport.ResponseSnippetKey, "[res ${lookupName} 304]")
            call.respond(HttpStatusCode.NotModified)
            return
        }
        if (ifNoneMatch == null && lastModified != null) {
            val since = call.request.headers[HttpHeaders.IfModifiedSince]
            val sinceMs = since?.let {
                runCatching { it.fromHttpToGmtDate().timestamp }.getOrNull()
            }
            if (sinceMs != null && lastModified / 1000 <= sinceMs / 1000) {
                call.attributes.put(HostHttpSupport.ResponseSnippetKey, "[res ${lookupName} 304]")
                call.respond(HttpStatusCode.NotModified)
                return
            }
        }

        // 单段 Range；资源不可 seek 或长度未知时按 RFC 忽略 Range，返回 200 全量
        var start = 0L
        var endExclusive: Long? = size
        var partial = false
        val rangeHeader = call.request.headers[HttpHeaders.Range]
        if (rangeHeader != null && resource.seekable && size != null && size > 0) {
            val spec = parseRangesSpecifier(rangeHeader)
            if (spec != null && spec.ranges.size == 1) {
                val range = resolveRange(spec.ranges.single(), size)
                if (range == null) {
                    call.response.headers.append(
                        HttpHeaders.ContentRange,
                        "bytes */$size",
                        safeOnly = false,
                    )
                    call.attributes.put(
                        HostHttpSupport.ResponseSnippetKey,
                        "[res ${lookupName} 416]",
                    )
                    HostHttpSupport.respondFailure(
                        call,
                        HttpStatusCode.RequestedRangeNotSatisfiable,
                        "请求的 Range 超出资源范围",
                    )
                    return
                }
                start = range.first
                endExclusive = range.last + 1
                partial = true
            }
        }

        val length = endExclusive?.let { it - start }
        val status = if (partial) HttpStatusCode.PartialContent else HttpStatusCode.OK
        val contentType = resource.contentType
            ?.let { runCatching { ContentType.parse(it) }.getOrNull() }
            ?: ContentType.defaultForFilePath(lookupName)

        if (partial) {
            call.response.headers.append(
                HttpHeaders.ContentRange,
                contentRangeHeaderValue(
                    range = start until endExclusive!!,
                    fullLength = size,
                    unit = RangeUnits.Bytes,
                ),
                safeOnly = false,
            )
        }
        val rangeText = if (partial) " range=$start-${endExclusive!! - 1}" else ""
        call.attributes.put(
            HostHttpSupport.ResponseSnippetKey,
            "[res ${lookupName} size=${size ?: "?"}$rangeText]",
        )

        if (method.equals(HttpMethod.Head.value, ignoreCase = true)) {
            // 用 writer 写空内容：contentLength 由 Ktor 统一写一次头，
            // 避免再手工 append 后与 respondBytes 的 0 长度头冲突。
            call.respondBytesWriter(contentType, status, length) { }
            return
        }

        try {
            call.respondBytesWriter(contentType, status, length) {
                resource.open(start, length).collect { chunk ->
                    if (chunk.isNotEmpty()) writeFully(chunk)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.warn("$method $path 资源写出失败：${e.message}", tag = "Res")
            throw e
        }
    }

    private fun resolveRange(range: ContentRange, size: Long): LongRange? = when (range) {
        is ContentRange.Bounded -> {
            if (range.from >= size) {
                null
            } else {
                val end = minOf(range.to, size - 1)
                if (end < range.from) null else range.from..end
            }
        }

        is ContentRange.TailFrom -> {
            if (range.from >= size) null else range.from..(size - 1)
        }

        is ContentRange.Suffix -> {
            if (range.lastCount <= 0) null
            else maxOf(0L, size - range.lastCount)..(size - 1)
        }
    }

    private fun etagMatches(header: String?, etag: String?): Boolean {
        if (header == null || etag == null) return false
        if (header.trim() == "*") return true
        val target = normalizeEtag(etag)
        return header.split(',').any { normalizeEtag(it.trim()) == target }
    }

    private fun normalizeEtag(value: String): String =
        value.trim().removePrefix("W/").trim().trim('"')
}
