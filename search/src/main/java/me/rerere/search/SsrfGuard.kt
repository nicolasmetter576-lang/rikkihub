package me.rerere.search

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException

enum class SsrfPolicy {
    WEB_CONTENT,
    SEARCH_SCRIPT,
}

class SsrfBlockedException(message: String) : IOException(message)

object SsrfGuard {
    private const val MAX_REDIRECTS = 5

    fun buildGuardedClient(base: OkHttpClient, policy: SsrfPolicy): OkHttpClient {
        val existingAppInterceptors = base.interceptors.toList()
        val builder = base.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(GuardingDns(base.dns, policy))
        builder.interceptors().clear()
        builder.addInterceptor(GuardingRedirectInterceptor(policy))
        for (ic in existingAppInterceptors) {
            builder.addInterceptor(ic)
        }
        return builder.build()
    }

    fun validateUrlHost(url: HttpUrl, policy: SsrfPolicy) {
        val scheme = url.scheme.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw SsrfBlockedException("Blocked non-HTTP(S) scheme: $scheme")
        }
        val rawHost = url.host.trim().trimEnd('.').lowercase()
        if (rawHost.isEmpty()) {
            throw SsrfBlockedException("Blocked empty host")
        }
        if (rawHost == "localhost" && policy == SsrfPolicy.SEARCH_SCRIPT) return
        if (rawHost == "localhost" || rawHost.endsWith(".localhost")) {
            throw SsrfBlockedException("Blocked loopback hostname: $rawHost")
        }
        if (policy == SsrfPolicy.WEB_CONTENT && rawHost == "metadata.google.internal") {
            throw SsrfBlockedException("Blocked local/internal hostname: $rawHost")
        }
        if (policy == SsrfPolicy.SEARCH_SCRIPT && (rawHost == "127.0.0.1" || rawHost == "::1")) return
        // Reject obfuscated IPv4 literals (single decimal integer, hex 0x7f000001, octal 0177.0.0.1).
        parsePossiblyObfuscatedIpv4(rawHost)?.let { bytes ->
            val addr = InetAddress.getByAddress(rawHost, bytes)
            validateAddress(addr, policy)
            return
        }
        // Reject standard IPv4 or IPv6 literal (OkHttp strips brackets from url.host, e.g. "::1" or "::ffff:127.0.0.1").
        if (isIpLiteral(rawHost)) {
            val addr = try {
                InetAddress.getByName(rawHost)
            } catch (e: UnknownHostException) {
                throw SsrfBlockedException("Blocked unparseable IP literal: $rawHost")
            }
            validateAddress(addr, policy)
        }
    }

    fun validateAddress(address: InetAddress, policy: SsrfPolicy) {
        val normalized = unwrapMappedIpv4(address)
        val raw = normalized.address

        if (normalized.isLoopbackAddress || normalized.isAnyLocalAddress) {
            throw SsrfBlockedException("Blocked loopback/unspecified address: ${address.hostAddress}")
        }
        if (normalized is Inet4Address && raw[0] == 0.toByte()) {
            throw SsrfBlockedException("Blocked unspecified IPv4 address: ${normalized.hostAddress}")
        }
        if (policy == SsrfPolicy.WEB_CONTENT &&
            (normalized.isLinkLocalAddress || normalized.isMulticastAddress ||
                normalized is Inet4Address && (raw[0].toInt() and 0xff) >= 224)
        ) {
            throw SsrfBlockedException("Blocked link-local or reserved address: ${normalized.hostAddress}")
        }
    }

    private fun unwrapMappedIpv4(address: InetAddress): InetAddress {
        val bytes = address.address
        if (bytes.size == 16) {
            val isV4Mapped = (0 until 10).all { bytes[it] == 0.toByte() } &&
                bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
            if (isV4Mapped) {
                return InetAddress.getByAddress(bytes.copyOfRange(12, 16))
            }
            // Also check IPv4-compatible deprecated ::a.b.c.d (excluding :: and ::1 which are already caught).
            val isV4Compat = (0 until 12).all { bytes[it] == 0.toByte() } &&
                !(bytes[12] == 0.toByte() && bytes[13] == 0.toByte() && bytes[14] == 0.toByte() && (bytes[15] == 0.toByte() || bytes[15] == 1.toByte()))
            if (isV4Compat) {
                return InetAddress.getByAddress(bytes.copyOfRange(12, 16))
            }
        }
        return address
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        return host.all { it in '0'..'9' || it == '.' }
    }

    private fun parsePossiblyObfuscatedIpv4(host: String): ByteArray? {
        if (host.contains(':')) return null
        val parts = host.split('.')
        if (parts.isEmpty() || parts.size > 4) return null
        val nums = LongArray(parts.size)
        for (i in parts.indices) {
            val p = parts[i]
            if (p.isEmpty()) return null
            val parsed = when {
                p.startsWith("0x") -> p.substring(2).toLongOrNull(16)
                p.length > 1 && p.startsWith("0") && p.all { it in '0'..'7' } -> p.toLongOrNull(8)
                p.all { it in '0'..'9' } -> p.toLongOrNull(10)
                else -> null
            } ?: return null
            if (parsed < 0) return null
            nums[i] = parsed
        }
        val combined: Long = when (parts.size) {
            1 -> if (nums[0] <= 0xFFFFFFFFL) nums[0] else return null
            2 -> if (nums[0] <= 0xFFL && nums[1] <= 0xFFFFFFL) (nums[0] shl 24) or nums[1] else return null
            3 -> if (nums[0] <= 0xFFL && nums[1] <= 0xFFL && nums[2] <= 0xFFFFL) (nums[0] shl 24) or (nums[1] shl 16) or nums[2] else return null
            4 -> if (nums.all { it <= 0xFFL }) (nums[0] shl 24) or (nums[1] shl 16) or (nums[2] shl 8) or nums[3] else return null
            else -> return null
        }
        return byteArrayOf(
            ((combined ushr 24) and 0xFF).toByte(),
            ((combined ushr 16) and 0xFF).toByte(),
            ((combined ushr 8) and 0xFF).toByte(),
            (combined and 0xFF).toByte(),
        )
    }

    private class GuardingDns(
        private val delegate: Dns,
        private val policy: SsrfPolicy,
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = delegate.lookup(hostname)
            if (resolved.isEmpty()) throw UnknownHostException("No addresses for $hostname")
            // Validate EVERY candidate so connection only uses vetted addresses.
            for (addr in resolved) {
                if (policy == SsrfPolicy.SEARCH_SCRIPT && addr.isLoopbackAddress &&
                    hostname in setOf("localhost", "127.0.0.1", "::1")
                ) continue
                validateAddress(addr, policy)
            }
            return resolved
        }
    }

    private class GuardingRedirectInterceptor(
        private val policy: SsrfPolicy,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            var request = chain.request()
            validateUrlHost(request.url, policy)
            var response = chain.proceed(request)
            var redirects = 0
            while (response.code in REDIRECT_CODES) {
                val location = response.header("Location") ?: return response
                if (redirects >= MAX_REDIRECTS) {
                    response.close()
                    throw SsrfBlockedException("Too many redirects (>$MAX_REDIRECTS)")
                }
                val nextUrl = request.url.resolve(location) ?: run {
                    response.close()
                    throw SsrfBlockedException("Invalid redirect target: $location")
                }
                try {
                    validateUrlHost(nextUrl, if (nextUrl.host == request.url.host) policy else SsrfPolicy.WEB_CONTENT)
                } catch (t: Throwable) {
                    response.close()
                    throw t
                }
                val nextMethod = when (response.code) {
                    307, 308 -> request.method
                    else -> if (request.method == "HEAD") "HEAD" else "GET"
                }
                val nextBody = if (nextMethod == request.method) request.body else null
                response.close()
                val nextReqBuilder = request.newBuilder().url(nextUrl).method(nextMethod, nextBody)
                if (nextUrl.host != request.url.host || nextUrl.port != request.url.port) {
                    nextReqBuilder.removeHeader("Authorization")
                    nextReqBuilder.removeHeader("Cookie")
                }
                request = nextReqBuilder.build()
                response = chain.proceed(request)
                redirects++
            }
            return response
        }

        private companion object {
            val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        }
    }
}
