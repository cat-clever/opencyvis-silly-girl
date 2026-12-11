package ai.sillygirl.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "proxy_profiles")
data class ProxyProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val type: String,
    val server: String,
    val port: Int,
    val yamlSnippet: String,
    val rawShareUri: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)
