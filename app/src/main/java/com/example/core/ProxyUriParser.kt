package com.example.core

import com.example.data.local.ServerProfileEntity
import com.example.data.model.NodeFeatureOverrides
import com.example.data.model.ProxyProtocol
import com.example.data.model.SecurityType
import com.example.data.model.SourceType
import com.example.data.model.TransportType
import kotlinx.coroutines.CancellationException
import java.util.Locale
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

data class BatchParseReport(
    val nodes: List<ServerProfileEntity>,
    val totalParsed: Int,
    val trimmedCount: Int,
    val strippedDirectives: List<String>,
    val failures: List<ImportFailure> = emptyList()
)

sealed interface ProxyParseResult {
    data class Success(val profile: ServerProfileEntity) : ProxyParseResult
    data class Failure(val reason: ProxyRejectionReason) : ProxyParseResult
}

object ProxyUriParser {
    private class RejectedLink(val reason: ProxyRejectionReason) : RuntimeException(null, null, false, false)

    private fun reject(reason: ProxyRejectionReason): Nothing = throw RejectedLink(reason)

    private data class UrlParts(
        val host: String,
        val port: Int?,
        val userInfo: String,
        val rawPath: String,
        val rawQuery: String,
        val rawFragment: String
    )

    private fun decodeBase64Safe(input: String): String? {
        val cleaned = input.trim().replace("\n", "").replace("\r", "")
        if (cleaned.isEmpty()) return null
        return try {
            val bytes = Base64Compat.decode(cleaned)
            val str = String(bytes, Charsets.UTF_8)
            if (str.any { it.code < 9 }) null else str
        } catch (_: Exception) {
            null
        }
    }

    private fun urlDecode(value: String): String = try {
        decodeUriComponent(value)
    } catch (_: Exception) {
        value
    }

    private fun decodeUriComponent(value: String): String =
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")

    private fun urlEncode(value: String): String = try {
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    } catch (_: Exception) {
        value
    }

    private fun formatHost(host: String): String =
        if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isBlank()) continue
            val key = decodeUriComponent(pair.substringBefore('='))
            if (key.isBlank()) reject(ProxyRejectionReason.MALFORMED_LINK)
            val value = decodeUriComponent(pair.substringAfter('=', ""))
            if (out.put(key, value) != null) reject(ProxyRejectionReason.CONFLICTING_QUERY_OPTIONS)
        }
        // Check for duplicates first so a blank option cannot hide a conflicting value.
        out.entries.removeAll { (key, value) -> (key == "security" || key == "type") && value.isBlank() }
        return out
    }

    private fun requireSupportedQueryOptions(params: Map<String, String>, supported: Set<String> = emptySet()) {
        when (params.keys.firstOrNull { it !in supported }) {
            null -> return
            "type" -> reject(ProxyRejectionReason.UNSUPPORTED_TRANSPORT)
            "security" -> reject(ProxyRejectionReason.UNSUPPORTED_SECURITY)
            else -> reject(ProxyRejectionReason.UNKNOWN_QUERY_OPTION)
        }
    }

    private fun parseUrlParts(raw: String): UrlParts {
        val schemeEnd = raw.indexOf("://")
        if (schemeEnd < 0) reject(ProxyRejectionReason.MALFORMED_LINK)
        val withoutScheme = raw.substring(schemeEnd + 3)
        val hashIdx = withoutScheme.indexOf('#')
        val rawFragment = if (hashIdx >= 0) withoutScheme.substring(hashIdx + 1) else ""
        val beforeHash = if (hashIdx >= 0) withoutScheme.substring(0, hashIdx) else withoutScheme
        val qIdx = beforeHash.indexOf('?')
        val rawQuery = if (qIdx >= 0) beforeHash.substring(qIdx + 1) else ""
        val authorityAndPath = if (qIdx >= 0) beforeHash.substring(0, qIdx) else beforeHash
        val slashIdx = authorityAndPath.indexOf('/')
        val authority = if (slashIdx >= 0) authorityAndPath.substring(0, slashIdx) else authorityAndPath
        val rawPath = if (slashIdx >= 0) authorityAndPath.substring(slashIdx + 1) else ""

        val atIdx = authority.lastIndexOf('@')
        val userInfo = if (atIdx >= 0) authority.substring(0, atIdx) else ""
        val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
        val (host, port) = parseHostPort(hostPort)
        return UrlParts(host, port, userInfo, rawPath, rawQuery, rawFragment)
    }

    private fun parseHostPort(hostPort: String): Pair<String, Int?> {
        if (hostPort.isEmpty()) reject(ProxyRejectionReason.MISSING_HOST)

        val host: String
        val port: Int?
        if (hostPort.startsWith("[")) {
            val closeIdx = hostPort.indexOf(']')
            if (closeIdx <= 1) reject(ProxyRejectionReason.INVALID_HOST)
            host = hostPort.substring(1, closeIdx)
            if (':' !in host) reject(ProxyRejectionReason.INVALID_HOST)
            val rest = hostPort.substring(closeIdx + 1)
            port = if (rest.isEmpty()) null else {
                if (!rest.startsWith(":")) reject(ProxyRejectionReason.INVALID_HOST)
                parsePort(rest.substring(1))
            }
        } else {
            val colonIdx = hostPort.indexOf(':')
            if (colonIdx != hostPort.lastIndexOf(':')) reject(ProxyRejectionReason.IPV6_NEEDS_BRACKETS)
            if (colonIdx >= 0) {
                host = hostPort.substring(0, colonIdx)
                port = parsePort(hostPort.substring(colonIdx + 1))
            } else {
                host = hostPort
                port = null
            }
        }
        if (host.isEmpty()) reject(ProxyRejectionReason.MISSING_HOST)
        if (host.any { it.isWhitespace() || it.isISOControl() || it == '@' || it == '[' || it == ']' || it == '/' }) {
            reject(ProxyRejectionReason.INVALID_HOST)
        }
        return host to port
    }

    private fun parsePort(raw: String): Int =
        raw.toIntOrNull()?.takeIf { it in 1..65535 } ?: reject(ProxyRejectionReason.INVALID_PORT)


    private fun parseVmess(raw: String, subscriptionId: String?, groupName: String): ServerProfileEntity? {
        val beforeFragment = raw.substring(raw.indexOf("://") + 3).substringBefore('#')
        requireSupportedQueryOptions(parseQueryParams(beforeFragment.substringAfter('?', "")))
        val payload = beforeFragment.substringBefore('?').trim()
        val jsonStr = decodeBase64Safe(payload) ?: return null
        ImportInput.checkJsonStructure(jsonStr, "VMess JSON")
        val json = JSONObject(jsonStr)
        val address = json.optString("add", "").trim()
        val port = json.optString("port", "").toIntOrNull() ?: return null
        val uuid = json.optString("id", "").trim()
        if (address.isEmpty() || port !in 1..65535 || uuid.isEmpty()) return null

        val remark = json.optString("ps", "").trim().ifEmpty { "$address:$port" }
        val net = json.optString("net").ifBlank { "tcp" }
        if (net.lowercase(Locale.ROOT) !in supportedTransports) reject(ProxyRejectionReason.UNSUPPORTED_TRANSPORT)
        val tls = json.optString("tls").ifBlank { "none" }
        if (!tls.equals("none", ignoreCase = true) && !tls.equals("tls", ignoreCase = true)) {
            reject(ProxyRejectionReason.UNSUPPORTED_SECURITY)
        }
        val security = if (tls.equals("tls", ignoreCase = true)) SecurityType.TLS else SecurityType.NONE
        val headerType = json.optString("type").ifBlank { "none" }
        if (json.optInt("aid", 0) != 0 || (headerType != "none" &&
                !(TransportType.parse(net) == TransportType.GRPC && headerType == "gun"))) return null

        return ServerProfileEntity(
            name = remark,
            protocol = ProxyProtocol.VMESS.name,
            address = address,
            port = port,
            uuidOrPassword = uuid,
            encryption = json.optString("scy", "auto").trim().ifEmpty { "auto" },
            transport = TransportType.parse(net).name,
            security = security.name,
            sni = json.optString("sni", ""),
            alpn = json.optString("alpn", ""),
            fingerprint = json.optString("fp", "chrome"),
            path = json.optString("path", ""),
            serviceName = if (TransportType.parse(net) == TransportType.GRPC) json.optString("path", "") else "",
            hostHeader = json.optString("host", ""),
            cipherSuites = json.optString("cs", json.optString("cipherSuites", "")),
            finalMask = json.optString("fm", json.optString("finalMask", "")),
            echConfigList = json.optString("ech", json.optString("echConfigList", "")),
            echForceQuery = json.optString("echForceQuery", "none"),
            subscriptionId = subscriptionId,
            groupName = groupName,
            rawUri = raw,
            sourceType = if (subscriptionId != null) SourceType.SUBSCRIPTION.name else SourceType.MANUAL.name
        )
    }

    private val vlessAndTrojanParams = setOf(
        "encryption", "type", "security", "sni", "alpn", "fp", "pbk", "sid", "spx",
        "path", "host", "serviceName", "flow", "allowInsecure", "insecure", "cs", "cipherSuites",
        "fm", "finalMask", "finalmask", "ech", "echConfigList", "echForceQuery", "pqv", "mldsa65Verify",
        "headerType", "mode", "authority", "packetEncoding", "extra", "pcs", "vcn"
    )
    private val pathTransports = setOf(TransportType.WS, TransportType.HTTPUPGRADE, TransportType.XHTTP)

    private fun isEmptyJsonObject(value: String): Boolean =
        value.startsWith('{') && value.endsWith('}') &&
            (1 until value.lastIndex).all { value[it] in " \t\r\n" }

    private fun Map<String, String>.option(key: String): String? = get(key)?.takeUnless(String::isBlank)

    private fun Map<String, String>.alias(key: String, alternate: String): String {
        val primary = option(key)
        val secondary = option(alternate)
        if (primary != null && secondary != null && primary != secondary) {
            reject(ProxyRejectionReason.CONFLICTING_QUERY_OPTIONS)
        }
        return (primary ?: secondary).orEmpty()
    }

    private fun disablesTlsVerification(params: Map<String, String>): Boolean {
        val flags = listOfNotNull(params["allowInsecure"], params["insecure"])
            .map { it.trim().lowercase(Locale.ROOT) }
        if (flags.any { it == "1" || it == "true" }) return true
        if (flags.any { it !in setOf("", "0", "false") }) reject(ProxyRejectionReason.INVALID_TLS_VERIFICATION_OPTION)
        return false
    }

    private fun parseVlessOrTrojan(
        raw: String,
        protocol: ProxyProtocol,
        subscriptionId: String?,
        groupName: String
    ): ServerProfileEntity {
        val parts = parseUrlParts(raw)
        val credential = if (protocol == ProxyProtocol.VLESS) decodeUriComponent(parts.userInfo) else urlDecode(parts.userInfo)
        if (credential.isBlank()) reject(ProxyRejectionReason.MISSING_CREDENTIAL)
        val params = parseQueryParams(parts.rawQuery)
        requireSupportedQueryOptions(params, vlessAndTrojanParams)
        val allowInsecure = disablesTlsVerification(params)
        val transport = params["type"]?.trim()?.lowercase(Locale.ROOT)
        if (transport != null && transport !in supportedTransports) reject(ProxyRejectionReason.UNSUPPORTED_TRANSPORT)
        val transportType = TransportType.parse(transport)
        val security = params["security"]?.trim()?.lowercase(Locale.ROOT)
        if (security != null && security !in setOf("none", "tls", "reality")) {
            reject(ProxyRejectionReason.UNSUPPORTED_SECURITY)
        }
        val defaultSec = if (protocol == ProxyProtocol.TROJAN) SecurityType.TLS else SecurityType.NONE
        val secType = if (security != null) SecurityType.parse(security) else defaultSec
        val headerType = params["headerType"]?.trim().orEmpty()
        if (headerType.isNotEmpty() && headerType != "none") reject(ProxyRejectionReason.UNSUPPORTED_HEADER_TYPE)
        val mode = params["mode"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (mode.isNotEmpty()) when (transportType) {
            TransportType.XHTTP -> if (mode !in ClientPolicy.xhttpModes) reject(ProxyRejectionReason.UNSUPPORTED_XHTTP_MODE)
            TransportType.GRPC -> if (mode != "gun" && mode != "multi") reject(ProxyRejectionReason.UNSUPPORTED_GRPC_MODE)
            else -> reject(ProxyRejectionReason.UNSUPPORTED_TRANSPORT_OPTION)
        }
        val packetEncoding = params["packetEncoding"]?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (packetEncoding.isNotEmpty() && (protocol != ProxyProtocol.VLESS || packetEncoding != "xudp")) {
            reject(ProxyRejectionReason.UNSUPPORTED_PACKET_ENCODING)
        }
        val extra = params["extra"]?.trim().orEmpty()
        if (extra.isNotEmpty() && (transportType != TransportType.XHTTP || !isEmptyJsonObject(extra))) {
            reject(ProxyRejectionReason.UNSUPPORTED_XHTTP_EXTRA)
        }
        if (params.option("pcs") != null) reject(ProxyRejectionReason.UNSUPPORTED_CERTIFICATE_PIN)
        if (params.option("vcn") != null) reject(ProxyRejectionReason.UNSUPPORTED_CERTIFICATE_NAME)

        val port = parts.port ?: 443
        val finalMasks = listOfNotNull(params.option("fm"), params.option("finalMask"), params.option("finalmask"))
        // A nonempty alias must never be hidden by an earlier default.
        if (finalMasks.any { protocol == ProxyProtocol.VLESS || !it.equals("none", ignoreCase = true) }) {
            reject(ProxyRejectionReason.UNSUPPORTED_FINAL_MASK)
        }
        val ech = (params.option("ech") ?: params.option("echConfigList")).orEmpty()
        val publicKey = params.option("pbk").orEmpty()
        val shortId = params.option("sid").orEmpty()
        val spiderX = params.option("spx").orEmpty()
        val alpn = params.option("alpn").orEmpty()
        val cipherSuites = params.alias("cs", "cipherSuites")
        val path = params.option("path").orEmpty()
        val serviceName = params.option("serviceName").orEmpty()
        val sni = params.option("sni").orEmpty()
        val fingerprint = params.option("fp")
        val hostHeader = if (transportType == TransportType.GRPC) params.alias("authority", "host")
            else params.option("host").orEmpty()
        if (protocol == ProxyProtocol.VLESS) {
            if (parts.rawPath.isNotEmpty() ||
                (transportType != TransportType.GRPC && (serviceName.isNotEmpty() || params.option("authority") != null)) ||
                (path.isNotEmpty() && transportType !in pathTransports)
            ) {
                reject(ProxyRejectionReason.UNSUPPORTED_TRANSPORT_OPTION)
            }
            // RAW has no Host header; the value is only usable as a fallback server name.
            if (transportType == TransportType.TCP && hostHeader.isNotEmpty() &&
                (secType == SecurityType.NONE || sni.isNotEmpty())
            ) {
                reject(ProxyRejectionReason.UNSUPPORTED_TRANSPORT_OPTION)
            }
            if (secType != SecurityType.REALITY && (publicKey.isNotEmpty() || shortId.isNotEmpty())) {
                reject(ProxyRejectionReason.REALITY_OPTION_REQUIRES_REALITY)
            }
            // Validate new share links without changing admission of existing profiles or Backup v2.
            if (secType == SecurityType.REALITY && (shortId.length > 16 || shortId.length % 2 != 0 ||
                    shortId.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' })
            ) {
                reject(ProxyRejectionReason.INVALID_REALITY_SHORT_ID)
            }
            if ((secType != SecurityType.TLS && (alpn.isNotEmpty() || cipherSuites.isNotEmpty())) ||
                (secType == SecurityType.NONE && (sni.isNotEmpty() || fingerprint != null))
            ) {
                reject(ProxyRejectionReason.UNSUPPORTED_SECURITY_OPTION)
            }
        }
        val featureOverrides = NodeFeatureOverrides(
            packetEncoding = packetEncoding,
            spiderX = spiderX,
            xhttpMode = mode.takeIf { transportType == TransportType.XHTTP && it != "auto" }.orEmpty(),
            grpcMultiMode = transportType == TransportType.GRPC && mode == "multi"
        ).encode()
        return ServerProfileEntity(
            name = urlDecode(parts.rawFragment).trim().ifEmpty { "${parts.host}:$port" },
            protocol = protocol.name,
            address = parts.host,
            port = port,
            uuidOrPassword = credential,
            encryption = if (protocol == ProxyProtocol.VLESS) ClientPolicy.canonicalVlessEncryption(params["encryption"].orEmpty())
                else params["encryption"] ?: "none",
            transport = transportType.name,
            security = secType.name,
            sni = sni,
            alpn = alpn,
            fingerprint = fingerprint ?: "chrome",
            publicKey = publicKey,
            shortId = shortId,
            path = path,
            hostHeader = hostHeader,
            serviceName = serviceName,
            flow = params["flow"]?.trim().orEmpty(),
            allowInsecure = allowInsecure,
            cipherSuites = cipherSuites,
            finalMask = finalMasks.firstOrNull().orEmpty(),
            echConfigList = ech,
            echForceQuery = params["echForceQuery"] ?: if (ech.isNotBlank()) "half" else "none",
            mldsa65Verify = (params.option("pqv") ?: params.option("mldsa65Verify")).orEmpty(),
            subscriptionId = subscriptionId,
            groupName = groupName,
            rawUri = raw,
            featureOverrides = featureOverrides,
            sourceType = if (subscriptionId != null) SourceType.SUBSCRIPTION.name else SourceType.MANUAL.name
        )
    }

    private fun parseShadowsocks(raw: String, subscriptionId: String?, groupName: String): ServerProfileEntity? {
        val withoutScheme = raw.substring(raw.indexOf("://") + 3)
        val beforeFragment = withoutScheme.substringBefore('#')
        requireSupportedQueryOptions(parseQueryParams(beforeFragment.substringAfter('?', "")))
        val remark = urlDecode(withoutScheme.substringAfter('#', "")).trim()
        val mainPart = beforeFragment.substringBefore('?')

        val methodAndPass: String
        val hostAndPort: String
        if (mainPart.contains('@')) {
            val atIdx = mainPart.lastIndexOf('@')
            val userPart = mainPart.substring(0, atIdx)
            hostAndPort = mainPart.substring(atIdx + 1).removeSuffix("/")
            methodAndPass = if (userPart.contains(':')) urlDecode(userPart)
                else decodeBase64Safe(userPart) ?: urlDecode(userPart)
        } else {
            val decodedAll = decodeBase64Safe(mainPart) ?: return null
            val atIdx = decodedAll.lastIndexOf('@')
            if (atIdx < 0) return null
            methodAndPass = decodedAll.substring(0, atIdx)
            hostAndPort = decodedAll.substring(atIdx + 1)
        }

        val colonIdx = methodAndPass.indexOf(':')
        if (colonIdx <= 0) return null
        val method = methodAndPass.substring(0, colonIdx)
        val password = methodAndPass.substring(colonIdx + 1)
        val (host, port) = parseHostPort(hostAndPort)
        if (port == null) reject(ProxyRejectionReason.INVALID_PORT)

        return ServerProfileEntity(
            name = remark.ifEmpty { "$host:$port" },
            protocol = ProxyProtocol.SHADOWSOCKS.name,
            address = host,
            port = port,
            uuidOrPassword = password,
            encryption = method,
            transport = TransportType.TCP.name,
            security = SecurityType.NONE.name,
            subscriptionId = subscriptionId,
            groupName = groupName,
            rawUri = raw,
            sourceType = if (subscriptionId != null) SourceType.SUBSCRIPTION.name else SourceType.MANUAL.name
        )
    }

    private fun parseSocks(raw: String, subscriptionId: String?, groupName: String): ServerProfileEntity? {
        val parts = parseUrlParts(raw)
        val params = parseQueryParams(parts.rawQuery)
        requireSupportedQueryOptions(params, setOf("security", "sni", "peer", "allowInsecure", "insecure", "fp"))
        if (params["security"]?.lowercase()?.let { it !in setOf("none", "tls") } == true) {
            reject(ProxyRejectionReason.UNSUPPORTED_SECURITY)
        }
        val decodedUser = if (parts.userInfo.isNotEmpty()) {
            if (parts.userInfo.contains(':')) urlDecode(parts.userInfo)
            else decodeBase64Safe(parts.userInfo)?.takeIf { it.contains(':') } ?: urlDecode(parts.userInfo)
        } else {
            ""
        }
        val port = parts.port ?: 1080
        val remark = urlDecode(parts.rawFragment).trim().ifEmpty { "${parts.host}:$port" }
        return ServerProfileEntity(
            name = remark,
            protocol = ProxyProtocol.SOCKS.name,
            address = parts.host,
            port = port,
            uuidOrPassword = decodedUser,
            encryption = "none",
            transport = TransportType.TCP.name,
            security = if (params["security"].equals("tls", true)) SecurityType.TLS.name else SecurityType.NONE.name,
            sni = params["sni"] ?: params["peer"].orEmpty(),
            fingerprint = params["fp"] ?: "chrome",
            allowInsecure = disablesTlsVerification(params),
            subscriptionId = subscriptionId,
            groupName = groupName,
            rawUri = raw,
            sourceType = if (subscriptionId != null) SourceType.SUBSCRIPTION.name else SourceType.MANUAL.name
        )
    }



    fun parseSingleProxyUri(
        uriString: String,
        subscriptionId: String? = null,
        groupName: String = "Local"
    ): ProxyParseResult {
        val clean = ImportInput.trimEntry(uriString)
        val lower = clean.lowercase()
        return try {
            val parsed = when {
                lower.startsWith("vmess://") -> parseVmess(clean, subscriptionId, groupName)
                lower.startsWith("vless://") -> parseVlessOrTrojan(clean, ProxyProtocol.VLESS, subscriptionId, groupName)
                lower.startsWith("trojan://") -> parseVlessOrTrojan(clean, ProxyProtocol.TROJAN, subscriptionId, groupName)
                lower.startsWith("ss://") -> parseShadowsocks(clean, subscriptionId, groupName)
                lower.startsWith("socks://") || lower.startsWith("socks5://") -> parseSocks(clean, subscriptionId, groupName)
                "://" in clean -> reject(ProxyRejectionReason.UNSUPPORTED_PROTOCOL)
                else -> reject(ProxyRejectionReason.MALFORMED_LINK)
            } ?: reject(ProxyRejectionReason.MALFORMED_LINK)
            val reason = ClientPolicy.rejectionReason(parsed)
            if (reason == null) ProxyParseResult.Success(parsed) else ProxyParseResult.Failure(reason)
        } catch (rejection: RejectedLink) {
            ProxyParseResult.Failure(rejection.reason)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ProxyParseResult.Failure(ProxyRejectionReason.MALFORMED_LINK)
        }
    }

    private val supportedTransports = setOf("tcp", "raw", "ws", "websocket", "grpc", "httpupgrade", "xhttp", "splithttp")

    internal fun expandLinkList(rawInput: String): String {
        val trimmed = ImportInput.trimEntry(rawInput)
        if (trimmed.contains("://") || RawXrayJsonSanitizer.looksLikeJsonConfig(trimmed)) return rawInput
        val decoded = decodeBase64Safe(trimmed) ?: return rawInput
        // The tolerant base64 decoder also accepts ordinary text; keep its source lines intact.
        return decoded.takeIf { it.contains("://") || RawXrayJsonSanitizer.looksLikeJsonConfig(ImportInput.trimEntry(it)) }
            ?: rawInput
    }

    fun parseBatchWithReport(
        rawInput: String,
        subscriptionId: String? = null,
        groupName: String = "Local",
        topN: Int = 0,
        checkCancelled: () -> Unit = {}
    ): BatchParseReport {
        if (!ImportInput.isWithinLimit(rawInput)) {
            return BatchParseReport(emptyList(), 0, 0, emptyList(), listOf(ImportFailure.Message(ImportInput.TOO_LARGE)))
        }
        val decoded = expandLinkList(rawInput)
        if (!ImportInput.isWithinLimit(decoded)) {
            return BatchParseReport(emptyList(), 0, 0, emptyList(), listOf(ImportFailure.Message(ImportInput.TOO_LARGE)))
        }
        val trimmed = ImportInput.trimEntry(decoded)
        if (RawXrayJsonSanitizer.looksLikeJsonConfig(trimmed)) {
            val result = RawXrayJsonSanitizer.sanitizeRawXrayJson(
                trimmed, subscriptionId, groupName, includeSanitizedJson = false, checkCancelled = checkCancelled
            )
            val kept = if (topN > 0) result.extractedNodes.take(topN) else result.extractedNodes
            return BatchParseReport(kept, result.extractedNodes.size, result.extractedNodes.size - kept.size,
                result.strippedDirectives, result.failures.map(ImportFailure::Message))
        }
        val nodes = mutableListOf<ServerProfileEntity>()
        val failures = mutableListOf<ImportFailure>()
        ImportInput.entries(decoded).forEachIndexed { index, (sourceIndex, line) ->
            checkCancelled()
            if (index >= ImportInput.MAX_NODES) {
                return BatchParseReport(emptyList(), 0, 0, emptyList(), listOf(ImportFailure.Message(ImportInput.TOO_MANY_NODES)))
            }
            when (val parsed = parseSingleProxyUri(line, subscriptionId, groupName)) {
                is ProxyParseResult.Success -> nodes += parsed.profile
                is ProxyParseResult.Failure -> failures += ImportFailure.Link(sourceIndex + 1, parsed.reason)
            }
        }
        val kept = if (topN > 0) nodes.take(topN) else nodes
        return BatchParseReport(kept, nodes.size, nodes.size - kept.size, emptyList(), failures)
    }

    fun toShareUri(profile: ServerProfileEntity): String {
        val protocol = ProxyProtocol.parse(profile.protocol)
        require(ClientPolicy.isSupported(profile)) { "This profile is not supported by the stable Xray client" }
        if (protocol != ProxyProtocol.SOCKS && profile.rawUri.isNotBlank()) {
            if (protocol != ProxyProtocol.VLESS) return profile.rawUri
            val original = parseSingleProxyUri(profile.rawUri)
            if (original is ProxyParseResult.Success &&
                ConfigFingerprint.compute(original.profile) == ConfigFingerprint.compute(profile)
            ) return profile.rawUri
        }
        val remark = urlEncode(profile.name)

        return when (protocol) {
            ProxyProtocol.VMESS -> {
                val jsonObj = JSONObject().apply {
                    put("v", "2")
                    put("ps", profile.name)
                    put("add", profile.address)
                    put("port", profile.port.toString())
                    put("id", profile.uuidOrPassword)
                    put("aid", "0")
                    put("scy", profile.encryption.ifEmpty { "auto" })
                    put("net", profile.transport.lowercase())
                    put("type", "none")
                    put("host", profile.hostHeader)
                    put("path", profile.path)
                    put("tls", if (profile.security == SecurityType.TLS.name) "tls" else "")
                    put("sni", profile.sni)
                    put("alpn", profile.alpn)
                    put("fp", profile.fingerprint)
                    if (profile.cipherSuites.isNotBlank()) put("cs", profile.cipherSuites)
                    if (profile.finalMask.isNotBlank()) put("fm", profile.finalMask)
                    if (profile.echConfigList.isNotBlank()) put("ech", profile.echConfigList)
                }
                "vmess://" + Base64Compat.encodeToString(jsonObj.toString().toByteArray(Charsets.UTF_8))
            }
            ProxyProtocol.VLESS, ProxyProtocol.TROJAN -> {
                val isVless = protocol == ProxyProtocol.VLESS
                val transport = TransportType.parse(profile.transport)
                val security = SecurityType.parse(profile.security)
                val features = if (profile.featureOverrides.isBlank()) null else NodeFeatureOverrides.decode(profile.featureOverrides)
                val q = mutableListOf<String>()
                if (isVless) q += "encryption=${urlEncode(ClientPolicy.canonicalVlessEncryption(profile.encryption))}"
                q += "security=${security.name.lowercase()}"
                q += "type=${transport.name.lowercase()}"
                if (security != SecurityType.NONE) {
                    if (profile.sni.isNotBlank()) q += "sni=${urlEncode(profile.sni)}"
                    if (profile.fingerprint.isNotBlank()) q += "fp=${urlEncode(profile.fingerprint)}"
                }
                if (security == SecurityType.TLS) {
                    if (profile.alpn.isNotBlank()) q += "alpn=${urlEncode(profile.alpn)}"
                    if (profile.cipherSuites.isNotBlank()) q += "cs=${urlEncode(profile.cipherSuites)}"
                }
                if (security == SecurityType.REALITY) {
                    if (profile.publicKey.isNotBlank()) q += "pbk=${urlEncode(profile.publicKey)}"
                    if (profile.shortId.isNotBlank()) q += "sid=${urlEncode(profile.shortId)}"
                }
                if (features?.spiderX?.isNotBlank() == true) q += "spx=${urlEncode(features.spiderX)}"
                if (profile.path.isNotBlank() && (!isVless || transport in pathTransports)) q += "path=${urlEncode(profile.path)}"
                when (transport) {
                    TransportType.GRPC -> {
                        if (profile.hostHeader.isNotBlank()) q += "authority=${urlEncode(profile.hostHeader)}"
                        if (profile.serviceName.isNotBlank()) q += "serviceName=${urlEncode(profile.serviceName)}"
                    }
                    TransportType.TCP -> if (profile.hostHeader.isNotBlank() &&
                        (!isVless || (profile.sni.isBlank() && security != SecurityType.NONE))
                    ) q += "host=${urlEncode(profile.hostHeader)}"
                    else -> if (profile.hostHeader.isNotBlank()) q += "host=${urlEncode(profile.hostHeader)}"
                }
                if (profile.flow.isNotBlank()) q += "flow=${urlEncode(profile.flow)}"
                if (isVless && features?.packetEncoding?.isNotBlank() == true) {
                    q += "packetEncoding=${urlEncode(features.packetEncoding)}"
                }
                if (transport == TransportType.XHTTP &&
                    features?.xhttpMode?.isNotBlank() == true && features.xhttpMode != "auto") {
                    q += "mode=${urlEncode(features.xhttpMode)}"
                }
                if (features?.grpcMultiMode == true) q += "mode=multi"
                "${protocol.scheme}://${urlEncode(profile.uuidOrPassword)}@${formatHost(profile.address)}:${profile.port}?${q.joinToString("&")}#$remark"
            }
            ProxyProtocol.SHADOWSOCKS -> {
                val creds = "${profile.encryption.ifEmpty { "aes-256-gcm" }}:${profile.uuidOrPassword}"
                val b64 = Base64Compat.encodeToString(creds.toByteArray(Charsets.UTF_8), urlSafe = true)
                "ss://$b64@${formatHost(profile.address)}:${profile.port}#$remark"
            }
            ProxyProtocol.SOCKS -> {
                val userPart = if (profile.uuidOrPassword.isNotBlank()) "${urlEncode(profile.uuidOrPassword)}@" else ""
                val parameters = buildList {
                    if (SecurityType.parse(profile.security) == SecurityType.TLS) add("security=tls")
                    if (profile.sni.isNotBlank()) add("sni=${urlEncode(profile.sni)}")
                    if (profile.fingerprint.isNotBlank()) add("fp=${urlEncode(profile.fingerprint)}")
                }
                val query = if (parameters.isEmpty()) "" else parameters.joinToString("&", prefix = "?")
                val uri = "socks://$userPart${formatHost(profile.address)}:${profile.port}$query#$remark"
                val parsed = parseSingleProxyUri(uri)
                // JSON can express options the SOCKS URI format cannot represent (e.g. ALPN).
                require(parsed is ProxyParseResult.Success && ConfigFingerprint.compute(parsed.profile) == ConfigFingerprint.compute(profile)) {
                    "This SOCKS configuration cannot be represented losslessly as a share link"
                }
                uri
            }
            else -> error("This protocol is not supported by the stable Xray client")
        }
    }
}
