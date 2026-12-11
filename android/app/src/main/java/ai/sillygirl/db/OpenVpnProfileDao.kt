package ai.sillygirl.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface OpenVpnProfileDao {

    @Query("SELECT * FROM openvpn_profiles ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<OpenVpnProfileEntity>>

    @Query("SELECT * FROM openvpn_profiles ORDER BY updatedAt DESC")
    suspend fun getAll(): List<OpenVpnProfileEntity>

    @Query("SELECT * FROM openvpn_profiles WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): OpenVpnProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: OpenVpnProfileEntity)

    @Update
    suspend fun update(profile: OpenVpnProfileEntity)

    @Query("DELETE FROM openvpn_profiles WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("SELECT COUNT(*) FROM openvpn_profiles")
    suspend fun count(): Int
}
