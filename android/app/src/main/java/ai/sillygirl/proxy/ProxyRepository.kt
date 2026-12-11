package ai.sillygirl.proxy

import android.content.Context
import ai.sillygirl.db.AppDatabase
import ai.sillygirl.db.OpenVpnProfileEntity
import ai.sillygirl.db.ProxyProfileEntity
import ai.sillygirl.db.ProxySubscriptionEntity
import kotlinx.coroutines.flow.Flow

/**
 * Unified repository for the independent OpenVPN profile pool, Proxy node pool,
 * full Clash/mihomo Subscription profiles, and active selection / routing state.
 */
class ProxyRepository(context: Context) {

    companion object {
        val MESH_TYPES = setOf("easytier", "tailscale", "zerotier")
    }

    private val db = AppDatabase.getInstance(context.applicationContext)
    private val openVpnDao = db.openVpnProfileDao()
    private val proxyDao = db.proxyProfileDao()
    private val subscriptionDao = db.proxySubscriptionDao()
    val preferences = ProxyPreferences(context.applicationContext)

    // --- OpenVPN Profiles ---

    fun observeOpenVpnProfiles(): Flow<List<OpenVpnProfileEntity>> = openVpnDao.observeAll()

    suspend fun getAllOpenVpnProfiles(): List<OpenVpnProfileEntity> = openVpnDao.getAll()

    suspend fun getOpenVpnProfile(id: String): OpenVpnProfileEntity? = openVpnDao.getById(id)

    suspend fun getOpenVpnProfileDecrypted(id: String): OpenVpnProfileEntity? {
        val entity = openVpnDao.getById(id) ?: return null
        return entity.copy(password = ProxySecretCrypto.decrypt(entity.password))
    }

    suspend fun saveOpenVpnProfile(profile: OpenVpnProfileEntity) {
        val secured = profile.copy(
            password = ProxySecretCrypto.encrypt(profile.password),
            updatedAt = System.currentTimeMillis(),
        )
        openVpnDao.upsert(secured)
    }

    suspend fun deleteOpenVpnProfile(id: String) {
        openVpnDao.deleteById(id)
        if (preferences.current().selectedOpenVpnId == id) {
            preferences.setSelectedOpenVpnId(null)
        }
    }

    // --- Single Proxy Nodes ---

    fun observeProxyProfiles(): Flow<List<ProxyProfileEntity>> = proxyDao.observeAll()

    suspend fun getAllProxyProfiles(): List<ProxyProfileEntity> = proxyDao.getAll()

    suspend fun getProxyProfile(id: String): ProxyProfileEntity? = proxyDao.getById(id)

    suspend fun saveProxyProfile(profile: ProxyProfileEntity) {
        proxyDao.upsert(profile.copy(updatedAt = System.currentTimeMillis()))
    }

    suspend fun saveProxyProfiles(profiles: List<ProxyProfileEntity>) {
        if (profiles.isEmpty()) return
        val now = System.currentTimeMillis()
        proxyDao.upsertAll(profiles.map { it.copy(updatedAt = now) })
    }

    suspend fun deleteProxyProfile(id: String) {
        proxyDao.deleteById(id)
        val cur = preferences.current()
        if (cur.selectedProxyId == id) {
            preferences.setSelectedProxyId(null)
        }
        if (cur.selectedMeshProfileId == id) {
            preferences.setSelectedMeshProfileId(null)
        }
    }

    // --- Full Mihomo Subscription Profiles (with proxy-groups & rules) ---

    fun observeSubscriptions(): Flow<List<ProxySubscriptionEntity>> = subscriptionDao.observeAll()

    suspend fun getAllSubscriptions(): List<ProxySubscriptionEntity> = subscriptionDao.getAll()

    suspend fun getSubscription(id: String): ProxySubscriptionEntity? = subscriptionDao.getById(id)

    suspend fun saveSubscription(subscription: ProxySubscriptionEntity) {
        subscriptionDao.upsert(subscription.copy(lastUpdatedAt = System.currentTimeMillis()))
    }

    suspend fun deleteSubscription(id: String) {
        subscriptionDao.deleteById(id)
        if (preferences.current().selectedSubscriptionId == id) {
            preferences.setSelectedSubscriptionId(null)
        }
    }

    // --- Active Selection ---

    suspend fun getSelectedOpenVpnDecrypted(): OpenVpnProfileEntity? {
        val id = preferences.current().selectedOpenVpnId ?: return null
        return getOpenVpnProfileDecrypted(id)
    }

    suspend fun getSelectedMeshTunnel(): ProxyProfileEntity? {
        val id = preferences.current().selectedMeshProfileId ?: return null
        return getProxyProfile(id)
    }

    suspend fun getSelectedProxy(): ProxyProfileEntity? {
        val id = preferences.current().selectedProxyId ?: return null
        return getProxyProfile(id)
    }

    suspend fun getSelectedSubscription(): ProxySubscriptionEntity? {
        val id = preferences.current().selectedSubscriptionId ?: return null
        return getSubscription(id)
    }
}
