package me.rerere.rikkihub.data.sync

import me.rerere.rikkihub.data.sync.s3.S3Exception
import me.rerere.rikkihub.data.sync.webdav.WebDavException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** 列表和读取它的配置放在一起，下载和删除只认这份配置。普通类，避免 toString 带出密码。 */
class RemoteBackups<C, T>(val config: C, val items: List<T>)

/** 只留主机、端口和目录，用于界面。解析不了返回空串。 */
internal fun remoteLocation(url: String): String {
    val parsed = url.toHttpUrlOrNull() ?: return ""
    val port = if (parsed.port == HttpUrl.defaultPort(parsed.scheme)) "" else ":${parsed.port}"
    return (listOf(parsed.host + port) + parsed.pathSegments.filter { it.isNotEmpty() }).joinToString("/")
}

/** Ktor 的超时和地址解析错误会带上完整地址，里面可能有账号密码，界面只留前半句。 */
internal fun Throwable.remoteReason(): String =
    message.orEmpty().substringBefore(" [url=").substringBefore(" url: ").ifBlank { javaClass.simpleName }

/** 远端回应的 HTTP 状态，没有收到回应时为 null。 */
internal val Throwable.remoteStatus: Int?
    get() = when (this) {
        is WebDavException -> statusCode
        is S3Exception -> statusCode
        else -> null
    }

/**
 * 删除请求发出后说不准成没成：没有回应、网关超时（502、504，520–524 是 Cloudflare 的同类状态）、
 * 只说已接收（202），或者单项结果写在正文里（207）。
 */
internal val Throwable.isDeletionUnconfirmed: Boolean
    get() = when (remoteStatus) {
        null, 202, 207, 502, 504, in 520..524 -> true
        else -> false
    }
