package com.unscientificjszhai.justplayer.data.lan

import android.annotation.SuppressLint
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.HttpURLConnection.HTTP_OK
import java.net.HttpURLConnection.HTTP_PARTIAL
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.xml.parsers.SAXParserFactory

private const val HTTP_MULTI_STATUS = 207
private const val HTTP_SUCCESS_MIN = 200
private const val HTTP_SUCCESS_MAX = 299
private const val DIGEST_COUNT_DIGITS = 8
private const val HEX_RADIX = 16
private const val CONNECT_TIMEOUT_SECONDS = 4L
private const val READ_TIMEOUT_SECONDS = 10L

/**
 * 使用 HTTP 或 HTTPS 的 WebDAV 请求列目录、验证共享并读取文件。
 *
 * @param http 执行 WebDAV 请求的 HTTP 客户端。
 */
class WebDavProtocolClient(
    private val http: OkHttpClient,
) : LanProtocolClient {
    /** 保存同一 Digest nonce 的客户端随机值，并为并发请求分配不同的计数。 */
    private class DigestNonce {
        val cnonce = UUID.randomUUID().toString().replace("-", "")
        val count = AtomicLong()
    }

    /** 保存协商参数；仅在服务端接受认证后才主动附带当前用户的凭据。 */
    private class CachedAuth(
        val digestParams: Map<String?, String>?,
        val nonce: DigestNonce?,
    ) {
        @Volatile var verified = false

        /**
         * 为一次请求构建认证头，Digest 请求在此领取 nonce 计数。
         *
         * @param request 将要发送的请求。
         * @param credentials 此次访问提供的凭据。
         * @return 对应的 Authorization 头。
         */
        @SuppressLint("SyntheticAccessor") // Digest 计算仅供当前协议文件使用。
        fun header(
            request: Request,
            credentials: LanCredentials,
        ): String =
            if (digestParams == null) {
                Credentials.basic(credentials.username, credentials.password, Charsets.UTF_8)
            } else {
                val session = checkNotNull(nonce)
                val nc =
                    session.count
                        .incrementAndGet()
                        .toString(HEX_RADIX)
                        .padStart(DIGEST_COUNT_DIGITS, '0')
                if (nc.length > DIGEST_COUNT_DIGITS) throw IOException("Digest 请求计数已用尽")
                digestAuthorization(request, credentials, digestParams, session.cnonce, nc)
            }
    }

    private val authCache = ConcurrentHashMap<String, CachedAuth>()

    @Inject
    constructor() : this(
        OkHttpClient
            .Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build(),
    )

    private fun url(
        server: LanServerConfig,
        relative: String,
    ): HttpUrl {
        val builder =
            HttpUrl
                .Builder()
                .scheme(if (server.protocol == LanProtocol.WEBDAV_HTTPS) "https" else "http")
                .host(server.host)
                .port(server.port)
        (cleanPath(server.shareOrBasePath) + cleanPath(relative)).forEach(builder::addPathSegment)
        return builder.build()
    }

    private fun cacheKey(
        request: Request,
        credentials: LanCredentials,
    ): String = "${request.url.scheme}://${request.url.host.lowercase()}:${request.url.port}|${credentials.username}"

    private fun execute(
        request: Request,
        credentials: LanCredentials?,
        verifyIdentity: Boolean = false,
    ): Response {
        val key = credentials?.let { cacheKey(request, it) }
        val cached = key?.let(authCache::get)
        val challenge = initialChallenge(request, credentials, cached, verifyIdentity)
        if (challenge.code != HTTP_UNAUTHORIZED) {
            if (challenge.code == HTTP_FORBIDDEN) {
                challenge.close()
                throw AuthenticationRequired()
            }
            if (verifyIdentity && challenge.isSuccessful) {
                challenge.close()
                throw IOException("此资源支持匿名访问，服务器未验证输入的密码")
            }
            return challenge
        }
        val auth = challenge.use { resolveAuth(it, key) }
        return authenticatedResponse(request, checkNotNull(credentials), auth)
    }

    private fun initialChallenge(
        request: Request,
        credentials: LanCredentials?,
        cached: CachedAuth?,
        verifyIdentity: Boolean,
    ): Response {
        if (verifyIdentity || credentials == null || cached?.verified != true) return http.newCall(request).execute()
        val response = sendAuthorization(request, credentials, cached)
        if (response.code != HTTP_UNAUTHORIZED && response.code != HTTP_FORBIDDEN) return response
        cached.verified = false
        if (cached.digestParams != null && response.code == HTTP_UNAUTHORIZED && response.challenges().isNotEmpty()) {
            return response
        }
        response.close()
        return http.newCall(request).execute()
    }

    private fun resolveAuth(
        challenge: Response,
        key: String?,
    ): CachedAuth {
        if (key == null) throw AuthenticationRequired()
        val options = challenge.challenges()
        val params = options.firstOrNull { it.scheme.equals("Digest", ignoreCase = true) }?.authParams
        if (params == null && options.none { it.scheme.equals("Basic", ignoreCase = true) }) throw AuthenticationRequired()
        return checkNotNull(
            authCache.compute(key) { _, previous ->
                when {
                    previous != null && previous.digestParams == params -> previous
                    params == null -> CachedAuth(null, null)
                    else -> {
                        val previousParams = previous?.digestParams
                        val sameNonce =
                            previousParams != null && previousParams["nonce"] == params["nonce"] &&
                                previousParams["realm"] == params["realm"]
                        CachedAuth(params, if (sameNonce) previous.nonce else DigestNonce())
                    }
                }
            },
        )
    }

    private fun authenticatedResponse(
        request: Request,
        credentials: LanCredentials,
        auth: CachedAuth,
    ): Response {
        val result = sendAuthorization(request, credentials, auth)
        if (result.code == HTTP_UNAUTHORIZED || result.code == HTTP_FORBIDDEN) {
            auth.verified = false
            result.close()
            throw AuthenticationRequired()
        }
        auth.verified = result.isSuccessful
        return result
    }

    private fun sendAuthorization(
        request: Request,
        credentials: LanCredentials,
        auth: CachedAuth,
    ): Response =
        http.newCall(request.newBuilder().header("Authorization", auth.header(request, credentials)).build()).execute()

    override fun probeEndpoint(
        server: LanServerConfig,
        credentials: LanCredentials?,
    ) {
        val directory = url(server, "").newBuilder().addPathSegment("").build()
        val body = """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
        val request =
            Request
                .Builder()
                .url(directory)
                .header("Depth", "0")
                .method("PROPFIND", body.toRequestBody("application/xml".toMediaType()))
                .build()
        execute(request, credentials, verifyIdentity = false).use { response ->
            if (response.code != HTTP_MULTI_STATUS) throw ShareUnavailable("服务器未返回 WebDAV 目录")
        }
    }

    /**
     * 通过 PROPFIND 读取指定目录的直接子项。
     *
     * @param server WebDAV 服务器及根路径配置。
     * @param credentials 可选的 WebDAV 登录凭据。
     * @param relativePath 相对配置根目录的路径。
     * @return 解析后的 WebDAV 文件与目录。
     */
    override fun list(
        server: LanServerConfig,
        credentials: LanCredentials?,
        relativePath: String,
    ): List<LanRemoteNode> = readDirectory(server, credentials, relativePath, false)

    /**
     * 验证配置的 WebDAV 根是否可访问并检查认证响应。
     *
     * @param server 待验证的 WebDAV 配置。
     * @param credentials 验证时使用的登录凭据，可为空。
     * @param relativePath 发出认证挑战的实际目录。
     */
    override fun verify(
        server: LanServerConfig,
        credentials: LanCredentials?,
        relativePath: String,
    ) {
        readDirectory(server, credentials, relativePath, credentials != null)
    }

    override fun verifyFile(
        server: LanServerConfig,
        credentials: LanCredentials,
        relativePath: String,
    ) {
        val request = fileRequest(server, relativePath).newBuilder().header("Range", "bytes=0-0").build()
        execute(request, credentials, verifyIdentity = true).use { response ->
            if (response.code != HTTP_OK && response.code != HTTP_PARTIAL) throw IOException("服务器未允许读取此 WebDAV 文件")
        }
    }

    private fun fileRequest(
        server: LanServerConfig,
        relativePath: String,
    ): Request =
        Request
            .Builder()
            .url(url(server, relativePath))
            .header("Accept-Encoding", "identity")
            .build()

    private fun readDirectory(
        server: LanServerConfig,
        credentials: LanCredentials?,
        relativePath: String,
        verifyIdentity: Boolean,
    ): List<LanRemoteNode> {
        val directory = url(server, relativePath).newBuilder().addPathSegment("").build()
        val body =
            """<D:propfind xmlns:D="DAV:"><D:prop>""" +
                """<D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:creationdate/>""" +
                """</D:prop></D:propfind>"""
        val request =
            Request
                .Builder()
                .url(
                    directory,
                ).header("Depth", "1")
                .method("PROPFIND", body.toRequestBody("application/xml".toMediaType()))
                .build()
        return execute(request, credentials, verifyIdentity).use { response ->
            if (response.code != HTTP_MULTI_STATUS) throw ShareUnavailable("服务器未返回 WebDAV 目录")
            try {
                parseDav(directory, relativePath, response.body.byteStream())
            } catch (_: org.xml.sax.SAXException) {
                throw ShareUnavailable("服务器返回了无效的 WebDAV 目录")
            }
        }
    }

    /**
     * 探测并使用 HTTP Range 为 WebDAV 文件提供按偏移读取的入口。
     *
     * @param server WebDAV 服务器及根路径配置。
     * @param credentials 可选的 WebDAV 登录凭据。
     * @param file 目标远程文件节点。
     * @return 带服务器定位能力及文件长度的远程流。
     */
    override fun open(
        server: LanServerConfig,
        credentials: LanCredentials?,
        file: LanRemoteNode,
    ): RandomAccessRemoteStream {
        val request = fileRequest(server, file.relativePath)
        val send = { request: Request -> execute(request, credentials) }
        val (seekable, length) =
            send(request.newBuilder().header("Range", "bytes=0-0").build()).use {
                if (!it.isSuccessful) throw IOException("无法打开 WebDAV 文件")
                val range = it.header("Content-Range").orEmpty()
                val partial = it.code == HTTP_PARTIAL && range.startsWith("bytes 0-0/")
                val size =
                    when {
                        partial -> range.substringAfter('/').toLongOrNull()?.takeIf { total -> total > 0 }
                        it.code == HTTP_OK -> it.body.contentLength().takeIf { total -> total >= 0 }
                        else -> null
                    } ?: file.sizeBytes
                (partial && size > 0) to size
            }
        return object : RandomAccessRemoteStream {
            override val totalLengthBytes = length
            override val isExactSeekSupported = seekable

            override fun readRange(
                byteOffset: Long,
                count: Int,
            ): ByteArray {
                require(seekable && count >= 0 && byteOffset >= 0 && byteOffset + count <= length)
                if (count == 0) return ByteArray(0)
                val end = byteOffset + count - 1
                val get = request.newBuilder().header("Range", "bytes=$byteOffset-$end").build()
                return send(get).use { response ->
                    if (response.code != HTTP_PARTIAL || response.header("Content-Range") != "bytes $byteOffset-$end/$length") {
                        throw IOException("WebDAV 未返回请求的字节区间")
                    }
                    ByteArray(count).also { DataInputStream(response.body.byteStream()).readFully(it) }
                }
            }

            override fun openAt(byteOffset: Long): InputStream {
                require(byteOffset >= 0 && (byteOffset == 0L || seekable))
                val get = if (seekable) request.newBuilder().header("Range", "bytes=$byteOffset-").build() else request
                val response = send(get)
                if (!response.isSuccessful ||
                    (
                        byteOffset > 0 &&
                            (response.code != HTTP_PARTIAL || !response.header("Content-Range").orEmpty().startsWith("bytes $byteOffset-"))
                    )
                ) {
                    response.close()
                    throw IOException("WebDAV 随机读取失败")
                }
                return response.body.byteStream()
            }
        }
    }
}

private fun Map<String?, String>.requiredDigestField(name: String): String = get(name) ?: throw AuthenticationRequired()

private fun digestAuthorization(
    request: Request,
    credentials: LanCredentials,
    params: Map<String?, String>,
    cnonce: String,
    nc: String,
): String {
    val realm = params.requiredDigestField("realm")
    val nonce = params.requiredDigestField("nonce")
    val algorithm = params["algorithm"] ?: "MD5"
    val hashName = algorithm.uppercase().removeSuffix("-SESS")
    if (hashName !in setOf("MD5", "SHA-256", "SHA-512-256")) throw IOException("服务器使用了不支持的 Digest 算法")

    fun hash(value: String) =
        MessageDigest
            .getInstance(if (hashName == "SHA-512-256") "SHA-512/256" else hashName)
            .digest(value.toByteArray(if (params["charset"].equals("UTF-8", true)) Charsets.UTF_8 else Charsets.ISO_8859_1))
            .joinToString("") {
                "%02x".format(it)
            }

    fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    val uri = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
    val a1 = hash("${credentials.username}:$realm:${credentials.password}")
    val ha1 = if (algorithm.endsWith("-sess", true)) hash("$a1:$nonce:$cnonce") else a1
    val ha2 = hash("${request.method}:$uri")
    val qop = params["qop"]
    if (qop != null && qop.split(',').none { it.trim().equals("auth", true) }) throw IOException("不支持该 Digest 保护模式")
    val answer = if (qop == null) hash("$ha1:$nonce:$ha2") else hash("$ha1:$nonce:$nc:$cnonce:auth:$ha2")
    val fields =
        mutableListOf(
            "username=${quote(credentials.username)}",
            "realm=${quote(realm)}",
            "nonce=${quote(nonce)}",
            "uri=${quote(uri)}",
            "response=${quote(answer)}",
            "algorithm=$algorithm",
        )
    if (qop != null) fields += listOf("qop=auth", "nc=$nc")
    if (qop != null || algorithm.endsWith("-sess", true)) fields += "cnonce=${quote(cnonce)}"
    params["opaque"]?.let { fields += "opaque=${quote(it)}" }
    return fields.joinToString(", ", prefix = "Digest ")
}

/**
 * 解析 WebDAV 多状态响应，只接受属于所请求目录的直接子项。
 *
 * @param base 请求目录的基准 URL。
 * @param parent 该目录相对于配置根的路径。
 * @param input 服务器返回的 WebDAV XML 响应。
 * @return 校验并解析后的目录项。
 */
internal fun parseDav(
    base: HttpUrl,
    parent: String,
    input: InputStream,
): List<LanRemoteNode> {
    val nodes = mutableListOf<LanRemoteNode>()
    val parser =
        SAXParserFactory
            .newInstance()
            .apply {
                isNamespaceAware = true
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }.newSAXParser()
    val parentPath = base.pathSegments.filter(String::isNotEmpty)
    parser.parse(
        input,
        object : DefaultHandler() {
            var href = ""
            var collection = false
            var length = -1L
            var modified = 0L
            var created = 0L
            var propCollection = false
            var propLength: Long? = null
            var propModified: Long? = null
            var propCreated: Long? = null
            var propStatus = ""
            val value = StringBuilder()

            override fun startElement(
                uri: String,
                local: String,
                qualified: String,
                attrs: Attributes,
            ) {
                value.setLength(0)
                if (uri != "DAV:") return
                when (local) {
                    "response" -> {
                        href = ""
                        collection = false
                        length = -1L
                        modified = 0L
                        created = 0L
                    }

                    "propstat" -> {
                        propCollection = false
                        propLength = null
                        propModified = null
                        propCreated = null
                        propStatus = ""
                    }

                    "collection" -> {
                        propCollection = true
                    }
                }
            }

            @SuppressLint("NoOp") // appendRange 会修改解析缓冲区，返回值仍为同一个 StringBuilder。
            override fun characters(
                chars: CharArray,
                start: Int,
                count: Int,
            ) {
                value.appendRange(chars, start, start + count)
            }

            override fun endElement(
                uri: String,
                local: String,
                qualified: String,
            ) {
                if (uri != "DAV:") return
                val text = value.toString().trim()
                when (local) {
                    "href" -> {
                        href = text
                    }

                    "status" -> {
                        propStatus = text
                    }

                    "getcontentlength" -> {
                        propLength = text.toLongOrNull()
                    }

                    "getlastmodified" -> {
                        propModified = parseDavLastModified(text)
                    }

                    "creationdate" -> {
                        propCreated = parseDavCreationDate(text)
                    }

                    "propstat" -> {
                        if (isDavSuccessStatus(propStatus)) {
                            if (propCollection) collection = true
                            propLength?.let { length = it }
                            propModified?.takeIf { it > 0L }?.let { modified = it }
                            propCreated?.takeIf { it > 0L }?.let { created = it }
                        }
                    }

                    "response" -> {
                        val resolved = base.resolve(href) ?: return
                        val parts = resolved.pathSegments.filter(String::isNotEmpty)
                        val sameOrigin = resolved.host == base.host && resolved.port == base.port && resolved.scheme == base.scheme
                        if (!sameOrigin || parts.size != parentPath.size + 1 || parts.dropLast(1) != parentPath) {
                            return
                        }
                        val name = parts.last()
                        val path = childPath(parent, name) ?: return
                        val createdAt = if (created > 0L) created else modified
                        nodes += LanRemoteNode(path, name, collection, length, modified, createdAt)
                    }
                }
            }
        },
    )
    return nodes
}

private fun isDavSuccessStatus(status: String): Boolean {
    if (status.isEmpty()) return true
    val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: return false
    return code in HTTP_SUCCESS_MIN..HTTP_SUCCESS_MAX
}

private fun parseDavLastModified(text: String): Long? {
    if (text.isEmpty()) return null
    return runCatching {
        ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull()
}

private fun parseDavCreationDate(text: String): Long? {
    if (text.isEmpty()) return null
    return runCatching { Instant.parse(text).toEpochMilli() }
        .recoverCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }
        .recoverCatching { ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
        .getOrNull()
}
