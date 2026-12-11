package ai.sillygirl.proxy

import ai.sillygirl.db.OpenVpnProfileEntity
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.sec.ECPrivateKey
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openssl.PEMEncryptedKeyPair
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8DecryptorProviderBuilder
import org.bouncycastle.openssl.jcajce.JcePEMDecryptorProviderBuilder
import org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo
import org.bouncycastle.util.io.pem.PemObject
import org.bouncycastle.util.io.pem.PemReader
import org.bouncycastle.util.io.pem.PemWriter
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.io.StringWriter
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID

/**
 * Parses and validates `.ovpn` configuration files according to the mihomo
 * OpenVPN outbound specification.
 */
object OvpnParser {

    data class RemoteEndpoint(
        val server: String,
        val port: Int,
        val proto: String?,
    )

    data class ExternalFileRef(
        val directive: String, // "ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2"
        val fileName: String,
    )

    sealed class ParseResult {
        data class Success(
            val profile: OpenVpnProfileEntity,
            val allRemotes: List<RemoteEndpoint>,
            val requiresAuthUserPass: Boolean,
        ) : ParseResult()

        data class MissingExternalFiles(
            val missingRefs: List<ExternalFileRef>,
            val rawContent: String,
        ) : ParseResult()

        data class NeedsKeyPassphrase(
            val rawContent: String,
            val externalFiles: Map<String, String>,
        ) : ParseResult()

        data class Error(val message: String) : ParseResult()
    }

    private val INLINE_TAGS = listOf("ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2")

    fun parse(
        rawContent: String,
        defaultName: String = "OpenVPN",
        externalFiles: Map<String, String> = emptyMap(),
        usernameOverride: String? = null,
        passwordOverride: String? = null,
        existingId: String? = null,
        keyPassphrase: String? = null,
    ): ParseResult {
        if (rawContent.isBlank()) {
            return ParseResult.Error("OpenVPN 配置内容为空")
        }

        val inlineBlocks = mutableMapOf<String, String>()
        val directives = mutableListOf<Pair<String, List<String>>>()

        var currentTag: String? = null
        val blockBuf = StringBuilder()

        for (rawLine in rawContent.lines()) {
            val trimmed = rawLine.trim()
            if (currentTag != null) {
                if (trimmed.equals("</$currentTag>", ignoreCase = true)) {
                    inlineBlocks[currentTag] = blockBuf.toString().trim()
                    blockBuf.setLength(0)
                    currentTag = null
                } else {
                    if (blockBuf.isNotEmpty()) blockBuf.append('\n')
                    blockBuf.append(rawLine.trimEnd())
                }
                continue
            }

            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                continue
            }

            val matchedTag = INLINE_TAGS.firstOrNull { tag ->
                trimmed.equals("<$tag>", ignoreCase = true)
            }
            if (matchedTag != null) {
                currentTag = matchedTag
                blockBuf.setLength(0)
                continue
            }

            val tokens = tokenizeDirective(trimmed)
            if (tokens.isNotEmpty()) {
                directives += tokens.first().lowercase() to tokens.drop(1)
            }
        }

        if (currentTag != null) {
            return ParseResult.Error("配置格式错误：未闭合的 <$currentTag> 块")
        }

        val remotes = mutableListOf<RemoteEndpoint>()
        var globalProto: String? = null
        var devType: String? = null
        var cipher: String? = null
        var dataCiphers: String? = null
        var auth: String? = null
        var compLzo: String? = null
        var keyDirection: String? = null
        var hasAuthUserPass = false
        val dnsServers = mutableListOf<String>()
        val externalRefs = mutableListOf<ExternalFileRef>()

        for ((cmd, args) in directives) {
            when (cmd) {
                "remote" -> {
                    val host = args.getOrNull(0)?.trim().orEmpty()
                    if (host.isNotEmpty()) {
                        val port = args.getOrNull(1)?.toIntOrNull() ?: 1194
                        val proto = args.getOrNull(2)?.let(::normalizeProto)
                        remotes += RemoteEndpoint(host, port, proto)
                    }
                }
                "proto" -> {
                    args.getOrNull(0)?.let { globalProto = normalizeProto(it) }
                }
                "dev" -> {
                    devType = args.getOrNull(0)?.lowercase()
                }
                "dev-type" -> {
                    devType = args.getOrNull(0)?.lowercase()
                }
                "cipher" -> {
                    args.getOrNull(0)?.let { cipher = normalizeCipher(it) }
                }
                "data-ciphers" -> {
                    val raw = args.getOrNull(0)
                    if (!raw.isNullOrBlank()) {
                        val mapped = raw.split(':', ',')
                            .map { normalizeCipher(it.trim()) }
                            .filter { it.isNotEmpty() }
                        if (mapped.isNotEmpty()) {
                            dataCiphers = mapped.joinToString(",")
                        }
                    }
                }
                "auth" -> {
                    args.getOrNull(0)?.let { auth = it.uppercase() }
                }
                "comp-lzo" -> {
                    // In OpenVPN, comp-lzo (yes/adaptive/no) requires LZO framing (0xFA/0x66).
                    // Mihomo enables LZO framing when comp-lzo: yes is configured.
                    compLzo = "yes"
                }
                "compress" -> {
                    val mode = args.getOrNull(0)?.lowercase().orEmpty()
                    if (mode.isEmpty() || mode.contains("lzo") || mode == "stub" || mode == "stub-v2") {
                        compLzo = "yes"
                    }
                }
                "key-direction" -> {
                    args.getOrNull(0)?.let { dir ->
                        if (dir == "0" || dir == "1") {
                            keyDirection = dir
                        }
                    }
                }
                "auth-user-pass" -> {
                    hasAuthUserPass = true
                }
                "dhcp-option" -> {
                    if (args.size >= 2 && args[0].equals("DNS", ignoreCase = true)) {
                        val dns = args[1].trim()
                        if (dns.isNotEmpty() && dns !in dnsServers) {
                            dnsServers += dns
                        }
                    }
                }
                "ca", "cert", "key", "tls-crypt", "tls-crypt-v2" -> {
                    val path = args.getOrNull(0)
                    if (!path.isNullOrBlank() && !path.equals("[inline]", ignoreCase = true)) {
                        if (inlineBlocks[cmd].isNullOrBlank() && externalFiles[cmd].isNullOrBlank()) {
                            externalRefs += ExternalFileRef(cmd, path)
                        }
                    }
                }
                "tls-auth" -> {
                    val path = args.getOrNull(0)
                    val dirArg = args.getOrNull(1)
                    if (dirArg == "0" || dirArg == "1") {
                        keyDirection = dirArg
                    }
                    if (!path.isNullOrBlank() && !path.equals("[inline]", ignoreCase = true)) {
                        if (inlineBlocks["tls-auth"].isNullOrBlank() && externalFiles["tls-auth"].isNullOrBlank()) {
                            externalRefs += ExternalFileRef("tls-auth", path)
                        }
                    }
                }
            }
        }

        // Strict validation: dev tap is not supported by mihomo OpenVPN outbound
        if (devType != null && devType.startsWith("tap")) {
            return ParseResult.Error("不支持 dev tap 模式，mihomo 内核仅支持 dev tun")
        }

        // Remote endpoint required
        if (remotes.isEmpty()) {
            return ParseResult.Error("缺少 remote 服务器地址指令")
        }

        // Check external file references that haven't been supplied yet
        if (externalRefs.isNotEmpty()) {
            return ParseResult.MissingExternalFiles(
                missingRefs = externalRefs,
                rawContent = rawContent,
            )
        }

        val caCert = (inlineBlocks["ca"] ?: externalFiles["ca"])?.trim().orEmpty()
        if (caCert.isEmpty()) {
            return ParseResult.Error("缺少必填的 <ca> 根证书")
        }

        val clientCert = (inlineBlocks["cert"] ?: externalFiles["cert"])?.trim()?.ifEmpty { null }
        val rawClientKey = (inlineBlocks["key"] ?: externalFiles["key"])?.trim()?.ifEmpty { null }
        val decryptedClientKey = if (rawClientKey != null && isEncryptedPrivateKey(rawClientKey)) {
            if (keyPassphrase == null) {
                return ParseResult.NeedsKeyPassphrase(
                    rawContent = rawContent,
                    externalFiles = externalFiles,
                )
            }
            decryptPrivateKeyPem(rawClientKey, keyPassphrase).getOrElse { err ->
                return ParseResult.Error("私钥密码错误或无法解密客户端私钥：${err.message ?: "解密失败"}")
            }
        } else {
            rawClientKey
        }
        val clientKey = decryptedClientKey?.let { normalizeClientKeyPem(it, clientCert) }
        val tlsAuth = (inlineBlocks["tls-auth"] ?: externalFiles["tls-auth"])?.trim()?.ifEmpty { null }
        val tlsCrypt = (inlineBlocks["tls-crypt"] ?: externalFiles["tls-crypt"])?.trim()?.ifEmpty { null }
        val tlsCryptV2 = (inlineBlocks["tls-crypt-v2"] ?: externalFiles["tls-crypt-v2"])?.trim()?.ifEmpty { null }

        // Mutual exclusion validation: tls-auth vs tls-crypt vs tls-crypt-v2
        val tlsModes = listOfNotNull(
            if (tlsAuth != null) "tls-auth" else null,
            if (tlsCrypt != null) "tls-crypt" else null,
            if (tlsCryptV2 != null) "tls-crypt-v2" else null,
        )
        if (tlsModes.size > 1) {
            return ParseResult.Error("TLS 认证方式冲突：${tlsModes.joinToString(" 与 ")} 互斥，只能保留其一")
        }

        if ((clientCert != null) xor (clientKey != null)) {
            return ParseResult.Error("客户端证书 <cert> 与私钥 <key> 必须成对出现")
        }

        val primaryRemote = remotes.first()
        val resolvedProto = primaryRemote.proto ?: globalProto ?: "udp"
        val resolvedCipher = cipher ?: dataCiphers?.substringBefore(',') ?: "AES-256-GCM"
        // OpenVPN official default when `auth` directive is omitted is SHA1 (not SHA256).
        val resolvedAuth = auth ?: "SHA1"
        val now = System.currentTimeMillis()

        val profile = OpenVpnProfileEntity(
            id = existingId ?: UUID.randomUUID().toString(),
            name = defaultName.removeSuffix(".ovpn").trim().ifEmpty { primaryRemote.server },
            server = primaryRemote.server,
            port = primaryRemote.port,
            proto = resolvedProto,
            cipher = resolvedCipher,
            dataCiphers = dataCiphers,
            auth = resolvedAuth,
            compLzo = compLzo,
            username = usernameOverride?.trim()?.ifEmpty { null },
            password = passwordOverride?.ifEmpty { null },
            caCert = caCert,
            clientCert = clientCert,
            clientKey = clientKey,
            tlsAuth = tlsAuth,
            keyDirection = if (tlsAuth != null) keyDirection else null,
            tlsCrypt = tlsCrypt,
            tlsCryptV2 = tlsCryptV2,
            customDns = dnsServers.takeIf { it.isNotEmpty() }?.joinToString(","),
            rawOvpnBackup = rawContent,
            createdAt = now,
            updatedAt = now,
        )

        return ParseResult.Success(
            profile = profile,
            allRemotes = remotes,
            requiresAuthUserPass = hasAuthUserPass || (clientCert == null && clientKey == null),
        )
    }

    fun isEncryptedPrivateKey(pem: String): Boolean {
        val upper = pem.uppercase()
        return upper.contains("BEGIN ENCRYPTED PRIVATE KEY") ||
            (upper.contains("ENCRYPTED") && upper.contains("PROC-TYPE:"))
    }

    fun decryptPrivateKeyPem(pem: String, passphrase: String): Result<String> = runCatching {
        val provider = BouncyCastleProvider()
        val obj = PEMParser(StringReader(pem.trim())).use { it.readObject() }
            ?: throw IllegalArgumentException("无法解析私钥 PEM 内容")
        val privateKeyInfo: PrivateKeyInfo = when (obj) {
            is PKCS8EncryptedPrivateKeyInfo -> {
                val decryptor = JceOpenSSLPKCS8DecryptorProviderBuilder()
                    .setProvider(provider)
                    .build(passphrase.toCharArray())
                obj.decryptPrivateKeyInfo(decryptor)
            }
            is PEMEncryptedKeyPair -> {
                val decryptor = JcePEMDecryptorProviderBuilder()
                    .setProvider(provider)
                    .build(passphrase.toCharArray())
                obj.decryptKeyPair(decryptor).privateKeyInfo
            }
            is PEMKeyPair -> obj.privateKeyInfo
            is PrivateKeyInfo -> obj
            else -> throw IllegalArgumentException("不支持的私钥格式: ${obj.javaClass.simpleName}")
        }
        // Always emit standard PKCS#8 ("BEGIN PRIVATE KEY") instead of JcaPEMWriter's
        // legacy SEC1 "BEGIN EC PRIVATE KEY", because JcaPEMWriter strips the outer PKCS#8
        // AlgorithmIdentifier curve OID (e.g. prime256v1) when the inner SEC1 ECPrivateKey
        // omits [0] parameters, which causes Go crypto/tls to fail with "failed to parse private key".
        encodePkcs8PrivateKeyPem(privateKeyInfo)
    }

    /**
     * Repairs legacy SEC1 `EC PRIVATE KEY` blocks that omit the `[0] parameters` curve OID
     * (such as keys decrypted by earlier builds using JcaPEMWriter) by reconstructing a
     * standard PKCS#8 `PRIVATE KEY` using the EC algorithm/curve OID from [certPem].
     */
    fun normalizeClientKeyPem(keyPem: String, certPem: String?): String {
        val trimmedKey = keyPem.trim()
        if (trimmedKey.isEmpty() || certPem.isNullOrBlank()) return trimmedKey
        return runCatching {
            val pemObj = PemReader(StringReader(trimmedKey)).use { it.readPemObject() }
                ?: return@runCatching trimmedKey
            if (!pemObj.type.equals("EC PRIVATE KEY", ignoreCase = true)) {
                return@runCatching trimmedKey
            }
            val ecKey = ECPrivateKey.getInstance(pemObj.content)
            if (ecKey.parametersObject != null) {
                return@runCatching trimmedKey
            }
            val cf = CertificateFactory.getInstance("X.509")
            val cert = cf.generateCertificate(
                ByteArrayInputStream(certPem.trim().toByteArray(Charsets.UTF_8))
            ) as X509Certificate
            val spki = SubjectPublicKeyInfo.getInstance(cert.publicKey.encoded)
            val pkcs8 = PrivateKeyInfo(spki.algorithm, ecKey)
            encodePkcs8PrivateKeyPem(pkcs8)
        }.getOrDefault(trimmedKey)
    }

    private fun encodePkcs8PrivateKeyPem(privateKeyInfo: PrivateKeyInfo): String {
        val sw = StringWriter()
        PemWriter(sw).use { writer ->
            writer.writeObject(PemObject("PRIVATE KEY", privateKeyInfo.encoded))
        }
        return sw.toString().trim()
    }

    /**
     * Validates that a profile has sufficient authentication material before starting VPN.
     */
    fun validateForConnect(profile: OpenVpnProfileEntity): String? {
        if (profile.server.isBlank()) return "OpenVPN 服务器地址不能为空"
        if (profile.port !in 1..65535) return "OpenVPN 端口无效: ${profile.port}"
        if (profile.caCert.isBlank()) return "OpenVPN 缺少 CA 证书"

        if (!profile.clientKey.isNullOrBlank() && isEncryptedPrivateKey(profile.clientKey)) {
            return "OpenVPN 配置「${profile.name}」包含未解密的加密私钥，请重新导入并输入私钥密码"
        }
        val hasCertPair = !profile.clientCert.isNullOrBlank() && !profile.clientKey.isNullOrBlank()
        val hasUserPass = !profile.username.isNullOrBlank() && !profile.password.isNullOrBlank()
        if (!hasCertPair && !hasUserPass) {
            return "OpenVPN 配置「${profile.name}」既无客户端证书也未填写账号密码，请先编辑补全认证信息"
        }
        return null
    }

    internal fun normalizeProto(raw: String): String {
        val lower = raw.trim().lowercase()
        return if (lower.startsWith("tcp")) "tcp" else "udp"
    }

    internal fun normalizeCipher(raw: String): String {
        val upper = raw.trim().uppercase()
        return if (upper == "AES-CBC") "AES-128-CBC" else upper
    }

    private fun tokenizeDirective(line: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var quoteChar = '"'
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (inQuotes) {
                if (c == quoteChar) {
                    inQuotes = false
                } else {
                    current.append(c)
                }
            } else {
                when {
                    c == '#' || c == ';' -> break
                    c == '"' || c == '\'' -> {
                        inQuotes = true
                        quoteChar = c
                    }
                    c.isWhitespace() -> {
                        if (current.isNotEmpty()) {
                            tokens += current.toString()
                            current.setLength(0)
                        }
                    }
                    else -> current.append(c)
                }
            }
            i++
        }
        if (current.isNotEmpty()) {
            tokens += current.toString()
        }
        return tokens
    }
}
