package me.rerere.workspace.sandbox

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

/** 连接一个 E2B 协议云沙箱服务所需的参数，凭据为明文（仅驻留内存，toString 已脱敏） */
data class SandboxConnectionConfig(
    val apiUrl: String,
    /** sandbox 所在域名（如 e2b.app，自定义网关或本地测试可含 :port）；服务端返回域名时受其约束，可留空 */
    val domain: String,
    val apiKey: String,
    val template: String,
    val workspaceDir: String = DEFAULT_WORKSPACE_DIR,
    /** 最后一次操作之后还要保持运行多久（秒） */
    val idleTimeoutSeconds: Int = DEFAULT_IDLE_TIMEOUT_SECONDS,
    /** 到时间后暂停并保留文件；为 false 时直接终止，文件随之丢失 */
    val autoPause: Boolean = true,
    /** 允许公网访问沙箱端口；仅在创建时生效，方案 A 下代表当前活实例的权威配置 */
    val publicAccess: Boolean = false,
    val dialect: SandboxDialect = SandboxDialect.E2B,
    /** 配置修订号，配合 [SandboxIdStore.saveCreated] 做 CAS */
    val revision: String = "",
) {
    fun effectiveIdleTimeoutSeconds(): Int = when (dialect) {
        SandboxDialect.QWEN -> maxOf(idleTimeoutSeconds, QWEN_MIN_IDLE_TIMEOUT_SECONDS)
        SandboxDialect.E2B -> idleTimeoutSeconds.coerceAtLeast(1)
    }

    /** 比较规范化后的服务端点（dialect、apiUrl 含端口与路径前缀、domain）；用于判断留空 apiKey 时是否允许复用旧密钥 */
    fun sameEndpointAs(other: SandboxConnectionConfig): Boolean =
        dialect == other.dialect &&
            normalizeSandboxApiUrl(apiUrl) == normalizeSandboxApiUrl(other.apiUrl) &&
            normalizeSandboxDomain(domain) == normalizeSandboxDomain(other.domain)

    /** 比较方案 A 下创建期不可变参数（端点、模板、自动暂停、公网开关），用于区分当前生效配置与待重置草稿 */
    fun sameCreationConfigAs(other: SandboxConnectionConfig): Boolean =
        sameEndpointAs(other) &&
            template == other.template &&
            autoPause == other.autoPause &&
            publicAccess == other.publicAccess

    override fun toString(): String =
        "SandboxConnectionConfig(apiUrl=${sanitizeAddress(apiUrl)}, domain=$domain, apiKey=***, " +
            "template=$template, workspaceDir=$workspaceDir, idleTimeoutSeconds=$idleTimeoutSeconds, " +
            "autoPause=$autoPause, publicAccess=$publicAccess, dialect=$dialect, revision=$revision)"

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_SECONDS = 5 * 60
        const val QWEN_MIN_IDLE_TIMEOUT_SECONDS = 5 * 60
        const val DEFAULT_WORKSPACE_DIR = "/home/user"
        const val E2B_DEFAULT_API_URL = "https://api.e2b.app"
        const val E2B_DEFAULT_DOMAIN = "e2b.app"
        const val E2B_DEFAULT_TEMPLATE = "base"
        const val QWEN_DEFAULT_API_URL = "https://cn-beijing.maas.qianwenaiapi.com/api/v1/agentstudio/sandbox"
    }
}

/** 兼容 E2B 协议的服务在控制面上的差别 */
enum class SandboxDialect {
    E2B,

    /** 千问 AI 平台：Bearer 鉴权，创建/连接走无 /v2 路径，需传 secure=true，不支持 setTimeout 缩短 */
    QWEN,
}

enum class SandboxStatus {
    NONE,
    RUNNING,
    PAUSED,

    /** 持久化记录仍有 sandboxId，但服务端返回 404（过期或被外部删除），需显式重置后才能新建 */
    LOST,
}

/** 将 [me.rerere.workspace.WorkspaceBackend] 的 `root` 解析为云沙箱工作区 ID 与当前配置快照 */
data class SandboxWorkspaceTarget(
    val workspaceId: String,
    val config: SandboxConnectionConfig,
)

/** 已创建云沙箱实例的持久化绑定记录（方案 A 下反映当前活实例的生效事实） */
data class SandboxRecord(
    val sandboxId: String,
    /** 经主机语法校验后的生效域名（不含 scheme 与路径）；供数据面与提示词使用 */
    val appliedDomain: String? = null,
    /** 实例创建时实际生效的公网端口开关；为 null 时由方案 A 权威配置列提供 */
    val appliedPublicAccess: Boolean? = null,
)

/**
 * 持久化每个工作区对应的云沙箱实例绑定与配置修订号，方法均为阻塞 IO。
 *
 * 契约：
 * - [saveCreated] 按 `(workspaceId, expectedRevision)` 且当前无 `sandboxId` 做原子 CAS。
 * - [clear] 仅在显式终止（reset/kill）成功后调用；远端 404 进入 LOST 时不清空原 ID。
 */
interface SandboxIdStore {
    fun load(workspaceId: String): SandboxRecord?

    /** 原子写入新建沙箱记录；仅当工作区存在、修订号匹配且尚无 sandboxId 时返回 true */
    fun saveCreated(workspaceId: String, expectedRevision: String, record: SandboxRecord): Boolean

    /** 仅在显式终止成功后清空 sandboxId；仅当持久化记录仍等于 [expectedSandboxId] 时生效 */
    fun clear(workspaceId: String, expectedSandboxId: String): Boolean

    /** 当前配置修订号；工作区已删除时返回 null */
    fun revision(workspaceId: String): String?

    /** 连接已有实例获取到已校验生效域名时回写；不改变 revision */
    fun updateAppliedDomain(workspaceId: String, sandboxId: String, appliedDomain: String) {}
}

/** 经语法校验后的域名主机与可选端口 */
data class ParsedSandboxDomain(
    val host: String,
    val port: Int? = null,
) {
    fun canonical(): String = if (port != null) "$host:$port" else host
}

open class SandboxException(message: String, cause: Throwable? = null) : IOException(message, cause)

class SandboxAuthException(val code: Int, val detail: String) :
    SandboxException("Sandbox service rejected the API key (HTTP $code): $detail")

class SandboxRequestException(val code: Int, val detail: String) :
    SandboxException("Sandbox service request failed (HTTP $code): $detail")

class SandboxRedirectException(val code: Int, val target: String?) : SandboxException(
    "Sandbox service redirected the request${target?.let { " to $it" }.orEmpty()} (HTTP $code). " +
        "Redirects are not followed to keep credentials safe. Check the API URL and sandbox domain."
)

class SandboxAddressException(val address: String, reason: String? = null) : SandboxException(
    buildString {
        append("Invalid sandbox address: ")
        append(address)
        if (!reason.isNullOrBlank()) {
            append(" (")
            append(reason)
            append(')')
        }
    }
)

/** 沙箱尚未配置或密钥缺失（如备份恢复后），需用户补全配置，绝不回落本地 */
class SandboxConfigMissingException(message: String) : SandboxException(message)

/** 沙箱尚未创建（只读/预览等不触发懒创建的路径） */
class SandboxNotCreatedException : SandboxException("Sandbox has not been created yet")

/** 沙箱当前处于暂停状态，且本次调用禁止自动唤醒（如只读预览/快照） */
class SandboxPausedException(val sandboxId: String) :
    SandboxException("Sandbox is paused and was not woken for this read-only operation")

/** 原来的 sandbox 已不存在（过期或被删除）。保留原 ID 进入 LOST，不静默新建；请先在工作区详情页重置后再新建 */
class SandboxLostException(val sandboxId: String? = null) : SandboxException(
    "The previous sandbox no longer exists (it expired or was deleted) and all files in it are gone. " +
        "Nothing was executed. Please reset the sandbox on the workspace details page before creating a new one."
)

class SandboxBusyException : SandboxException("A command or file operation is still running in the sandbox")

/** 只读状态查询已被更新的状态转换、配置修订变化或更晚发起的查询取代 */
class SandboxStatusSupersededException :
    SandboxException("Sandbox status query was superseded by a newer state change")

/** 创建请求已发出但未收到响应，远端可能已创建实例并开始计费；不再自动创建，需用户核查控制台或重置 */
class SandboxUncertainCreateException(message: String, cause: Throwable? = null) : SandboxException(message, cause)

/** 原子写目标已存在且 overwrite=false */
class SandboxFileExistsException(val path: String) : SandboxException("File already exists: $path")

/** 原子写前目标文件 revision 与预期不符或已被删除 */
class SandboxRevisionConflictException(val path: String) : SandboxException("File revision conflict: $path")

/** 目标路径或真实父路径逃逸出允许根目录 */
class SandboxPathEscapeException(val path: String) : SandboxException("Path escapes allowed root: $path")

/** 拒绝覆盖符号链接目标 */
class SandboxSymlinkException(val path: String) : SandboxException("Refusing to overwrite symbolic link: $path")

internal class SandboxNotFoundException(val sandboxId: String) : SandboxException("Sandbox not found: $sandboxId")

/** 代理连不上 sandbox，请求尚未送达，唤醒后重试是安全的 */
internal class SandboxUnavailableException(message: String) : SandboxException(message)

/** 千问 AI 平台沙箱暂停后返回 500 而不是 502，需先查状态确认暂停再决定是否唤醒重试 */
internal fun SandboxException.mayBePaused(): Boolean =
    this is SandboxUnavailableException || (this is SandboxRequestException && code == 500)

/**
 * 按协议与主机语法校验并规范化控制面 API 基地址：
 * - 强制 https://（仅回环 localhost / 127.0.0.1 / ::1 允许 http:// 用于本地模拟测试）
 * - 拒绝 userinfo、query 与 fragment
 * - 保留自定义路径前缀并去除末尾多余空段，避免拼接时出现双斜杠
 */
fun parseSandboxApiUrl(raw: String): HttpUrl {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.any(::isControlChar)) {
        throw SandboxAddressException(sanitizeAddress(raw), "API URL is empty or contains control characters")
    }
    val url = trimmed.toHttpUrlOrNull()
        ?: throw SandboxAddressException(sanitizeAddress(trimmed), "Invalid HTTP(S) URL syntax")
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
        throw SandboxAddressException(sanitizeAddress(trimmed), "API URL must not contain userinfo credentials")
    }
    if (url.query != null || url.fragment != null) {
        throw SandboxAddressException(sanitizeAddress(trimmed), "API URL must not contain query or fragment")
    }
    when (url.scheme) {
        "https" -> Unit
        "http" -> if (!isLoopbackHost(url.host)) {
            throw SandboxAddressException(sanitizeAddress(trimmed), "HTTPS is required for non-loopback API URLs")
        }
        else -> throw SandboxAddressException(sanitizeAddress(trimmed), "Unsupported URL scheme")
    }
    return stripTrailingEmptyPathSegments(url)
}

/** 规范化 API 基地址字符串（用于端点相等性比对与凭据复用校验） */
fun normalizeSandboxApiUrl(raw: String): String {
    val url = parseSandboxApiUrl(raw)
    val defaultPort = if (url.scheme == "https") 443 else 80
    val hostPart = if (':' in url.host) "[${url.host}]" else url.host
    val portPart = if (url.port != defaultPort) ":${url.port}" else ""
    val pathPart = url.encodedPath.trimEnd('/')
    return "${url.scheme}://$hostPart$portPart$pathPart"
}

/**
 * 按 RFC 1123 主机名语法校验沙箱域名（可含可选 `:port`）。
 * 禁止 scheme、userinfo、路径、query、fragment、空白与控制字符，不加无依据长度上限。
 */
fun parseSandboxDomain(raw: String): ParsedSandboxDomain {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) {
        throw SandboxAddressException("", "Sandbox domain is empty")
    }
    if (trimmed.any { it.isWhitespace() || isControlChar(it) || it in FORBIDDEN_DOMAIN_CHARS }) {
        throw SandboxAddressException(sanitizeAddress(trimmed), "Domain contains illegal characters")
    }
    val firstColon = trimmed.indexOf(':')
    val lastColon = trimmed.lastIndexOf(':')
    if (firstColon != lastColon) {
        throw SandboxAddressException(sanitizeAddress(trimmed), "Invalid host:port syntax")
    }
    val rawHost: String
    val port: Int?
    if (firstColon >= 0) {
        rawHost = trimmed.substring(0, firstColon)
        val portText = trimmed.substring(firstColon + 1)
        if (portText.isEmpty() || portText[0] == '0' || portText.any { it !in '0'..'9' }) {
            throw SandboxAddressException(sanitizeAddress(trimmed), "Invalid port")
        }
        val parsedPort = portText.toIntOrNull()
        if (parsedPort == null || parsedPort !in 1..65535) {
            throw SandboxAddressException(sanitizeAddress(trimmed), "Port out of range")
        }
        port = parsedPort
    } else {
        rawHost = trimmed
        port = null
    }
    if (rawHost.isEmpty() || rawHost.startsWith('.') || rawHost.endsWith('.')) {
        throw SandboxAddressException(sanitizeAddress(trimmed), "Invalid hostname")
    }
    val labels = rawHost.split('.')
    for (label in labels) {
        if (!isValidHostnameLabel(label)) {
            throw SandboxAddressException(sanitizeAddress(trimmed), "Invalid DNS hostname label")
        }
    }
    val normalizedHost = rawHost.lowercase()
    val probe = "https://$normalizedHost${port?.let { ":$it" }.orEmpty()}".toHttpUrlOrNull()
    if (probe == null || probe.host != normalizedHost || (port != null && probe.port != port)) {
        throw SandboxAddressException(sanitizeAddress(trimmed), "Hostname failed URL syntax validation")
    }
    return ParsedSandboxDomain(host = normalizedHost, port = port)
}

/** 规范化域名字符串；留空返回空串，非空则按主机语法校验并小写化 */
fun normalizeSandboxDomain(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    return parseSandboxDomain(trimmed).canonical()
}

/**
 * 校验并规范化云沙箱内工作区根目录（POSIX 绝对路径，如 `/home/user`）。
 * 留空返回默认 `/home/user`；拒绝相对路径、反斜杠、控制字符与 `..` 路径穿越。
 */
fun normalizeSandboxWorkspaceDir(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR
    if ('\\' in trimmed || trimmed.any(::isControlChar)) {
        throw SandboxAddressException(sanitizeAddress(raw), "Workspace directory contains illegal characters")
    }
    if (!trimmed.startsWith('/')) {
        throw SandboxAddressException(sanitizeAddress(raw), "Workspace directory must be an absolute POSIX path")
    }
    val rawSegments = trimmed.split('/')
    val cleanSegments = ArrayList<String>(rawSegments.size)
    for (segment in rawSegments) {
        when (segment) {
            "", "." -> continue
            ".." -> throw SandboxAddressException(
                sanitizeAddress(raw),
                "Workspace directory must not contain '..'",
            )
            else -> cleanSegments += segment
        }
    }
    return if (cleanSegments.isEmpty()) "/" else "/" + cleanSegments.joinToString("/")
}

/**
 * 校验沙箱 ID 语法：只允许同时合法于 URL 路径段与主机名标签尾部 `[A-Za-z0-9_-]` 且不以 `-` 结尾；
 * 不设无依据长度上限，最终由实际 `HttpUrl` 组装校验主机合法性。
 */
fun validateSandboxId(sandboxId: String): String {
    if (sandboxId.isEmpty() || sandboxId != sandboxId.trim()) {
        throw SandboxAddressException(sanitizeAddress(sandboxId), "Sandbox ID is empty or has surrounding whitespace")
    }
    if (sandboxId.last() == '-' || sandboxId.any { !isSandboxIdChar(it) }) {
        throw SandboxAddressException(sanitizeAddress(sandboxId), "Sandbox ID contains illegal characters")
    }
    return sandboxId
}

/**
 * 解析并校验最终用于 envd 的域名：
 * - 若本地配置了非空域名，服务端返回的域名必须与其一致或为其合法子域，且端口必须一致；
 * - 若本地域名留空，仅在控制面为回环测试地址时允许服务端返回域名携带端口。
 */
fun resolveSandboxDomain(
    apiUrl: HttpUrl,
    configuredDomain: String,
    responseDomain: String?,
): ParsedSandboxDomain {
    val configured = configuredDomain.trim().takeIf { it.isNotEmpty() }?.let(::parseSandboxDomain)
    val returned = responseDomain?.trim()?.takeIf { it.isNotEmpty() }?.let(::parseSandboxDomain)
    return when {
        configured != null && returned != null -> {
            val hostMatches = returned.host == configured.host || returned.host.endsWith(".${configured.host}")
            if (!hostMatches) {
                throw SandboxAddressException(
                    returned.canonical(),
                    "Returned sandbox domain is not within configured domain ${configured.host}",
                )
            }
            if (returned.port != configured.port) {
                throw SandboxAddressException(
                    returned.canonical(),
                    "Returned sandbox domain port does not match configured domain",
                )
            }
            returned
        }
        configured != null -> configured
        returned != null -> {
            if (returned.port != null && !isLoopbackHost(apiUrl.host)) {
                throw SandboxAddressException(
                    returned.canonical(),
                    "Returned sandbox domain must not specify a port",
                )
            }
            returned
        }
        else -> throw SandboxException("Sandbox service did not return the sandbox domain")
    }
}

internal fun buildValidatedEnvdBaseUrl(
    scheme: String,
    sandboxId: String,
    domain: ParsedSandboxDomain,
    envdPort: Int = ENVD_DEFAULT_PORT,
): HttpUrl {
    val validId = validateSandboxId(sandboxId)
    val expectedHost = "$envdPort-$validId.${domain.host}".lowercase()
    val rawUrl = "$scheme://$expectedHost${domain.port?.let { ":$it" }.orEmpty()}"
    val url = rawUrl.toHttpUrlOrNull()
        ?: throw SandboxAddressException(domain.canonical(), "Assembled envd URL failed host syntax validation")
    if (
        url.scheme != scheme ||
        url.host != expectedHost ||
        url.username.isNotEmpty() ||
        url.password.isNotEmpty() ||
        url.encodedPath != "/" ||
        url.query != null ||
        url.fragment != null ||
        (domain.port != null && url.port != domain.port)
    ) {
        throw SandboxAddressException(domain.canonical(), "Assembled envd URL did not match validated host")
    }
    return url
}

internal fun isLoopbackHost(host: String): Boolean =
    host.equals("localhost", ignoreCase = true) || host == "127.0.0.1" || host == "::1"

internal fun sanitizeAddress(raw: String): String {
    val cleaned = raw.trim().replace("\r", "").replace("\n", "")
    val schemeEnd = cleaned.indexOf("://")
    if (schemeEnd < 0) return cleaned.replace(Regex("[^/\\s]+@"), "***@")
    val authorityStart = schemeEnd + 3
    val authorityEnd = cleaned.indexOfAny(charArrayOf('/', '?', '#'), startIndex = authorityStart)
        .let { if (it < 0) cleaned.length else it }
    val authority = cleaned.substring(authorityStart, authorityEnd)
    val atIndex = authority.lastIndexOf('@')
    if (atIndex < 0) return cleaned
    return cleaned.substring(0, authorityStart) + "***@" +
        authority.substring(atIndex + 1) + cleaned.substring(authorityEnd)
}

internal fun sanitizeSecrets(text: String, secrets: Collection<String>): String {
    var result = text
    for (secret in secrets) {
        if (secret.isNotEmpty()) {
            result = result.replace(secret, "***")
        }
    }
    result = BEARER_TOKEN_REGEX.replace(result, "$1***")
    result = HEADER_TOKEN_REGEX.replace(result, "$1***")
    return result
}

private fun stripTrailingEmptyPathSegments(url: HttpUrl): HttpUrl {
    val segments = url.encodedPathSegments
    var end = segments.size
    while (end > 1 && segments[end - 1].isEmpty()) end--
    if (end == segments.size) return url
    val builder = url.newBuilder()
    for (i in segments.size - 1 downTo end) {
        builder.removePathSegment(i)
    }
    return builder.build()
}

private fun isControlChar(c: Char): Boolean = c.code < 0x20 || c.code == 0x7F

private fun isSandboxIdChar(c: Char): Boolean =
    c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_'

private fun isValidHostnameLabel(label: String): Boolean {
    if (label.isEmpty()) return false
    if (!isAsciiAlphaNum(label.first()) || !isAsciiAlphaNum(label.last())) return false
    return label.all { isAsciiAlphaNum(it) || it == '-' }
}

private fun isAsciiAlphaNum(c: Char): Boolean =
    c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

private const val ENVD_DEFAULT_PORT = 49983
private val FORBIDDEN_DOMAIN_CHARS = setOf('/', '\\', '?', '#', '@')
private val BEARER_TOKEN_REGEX = Regex("""(?i)\b(Bearer\s+)[^\s"',;]+""")
private val HEADER_TOKEN_REGEX = Regex("""(?i)\b((?:X-API-KEY|X-Access-Token|Authorization)\s*[:=]\s*)[^\s"',;]+""")
