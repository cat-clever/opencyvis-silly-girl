package ai.sillygirl.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "openvpn_profiles")
data class OpenVpnProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val server: String,
    val port: Int = 1194,
    val proto: String = "udp",
    val cipher: String = "AES-256-GCM",
    val dataCiphers: String? = null,
    val auth: String = "SHA1",
    /** OpenVPN LZO framing ("yes" enables 0xFA framing for servers pushing comp-lzo no/yes). */
    val compLzo: String? = null,
    val username: String? = null,
    /** Encrypted via ProxySecretCrypto (prefix "enc:v1:") when stored in DB. */
    val password: String? = null,
    val caCert: String,
    val clientCert: String? = null,
    val clientKey: String? = null,
    val tlsAuth: String? = null,
    val keyDirection: String? = null,
    val tlsCrypt: String? = null,
    val tlsCryptV2: String? = null,
    val customDns: String? = null,
    val rawOvpnBackup: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)
