package ai.sillygirl.db

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "proxy_subscriptions")
data class ProxySubscriptionEntity(
    @PrimaryKey val id: String,
    val name: String,
    val url: String? = null,
    val rawYaml: String,
    val nodeCount: Int = 0,
    val groupCount: Int = 0,
    val ruleCount: Int = 0,
    val primaryGroupName: String? = null,
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val totalBytes: Long? = null,
    val expireTimestamp: Long? = null,
    val lastUpdatedAt: Long,
    val createdAt: Long,
)
