package ai.sillygirl.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ProxySubscriptionDao {

    @Query("SELECT * FROM proxy_subscriptions ORDER BY lastUpdatedAt DESC")
    fun observeAll(): Flow<List<ProxySubscriptionEntity>>

    @Query("SELECT * FROM proxy_subscriptions ORDER BY lastUpdatedAt DESC")
    suspend fun getAll(): List<ProxySubscriptionEntity>

    @Query("SELECT * FROM proxy_subscriptions WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ProxySubscriptionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(subscription: ProxySubscriptionEntity)

    @Query("DELETE FROM proxy_subscriptions WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT COUNT(*) FROM proxy_subscriptions")
    suspend fun count(): Int
}
