package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.engine.RouteAction
import com.example.engine.RouteProtocol
import com.example.engine.RoutingRule
import com.example.vpn.TrustTunnelProfile
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "routing_rules")
data class RoutingRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val matchersRaw: String,
    val action: String,
    val protocol: String,
    val ports: String,
    val enabled: Boolean,
    val priority: Int
) {
    fun toDomain(): RoutingRule = RoutingRule(
        id = id,
        name = name,
        matchers = matchersRaw.lines().map { it.trim() }.filter { it.isNotEmpty() },
        action = RouteAction.entries.firstOrNull { it.name == action } ?: RouteAction.PROXY,
        protocol = RouteProtocol.entries.firstOrNull { it.name == protocol } ?: RouteProtocol.ANY,
        ports = ports,
        enabled = enabled,
        priority = priority
    )

    companion object {
        fun fromDomain(rule: RoutingRule): RoutingRuleEntity = RoutingRuleEntity(
            id = rule.id,
            name = rule.name,
            matchersRaw = rule.matchers.joinToString("\n"),
            action = rule.action.name,
            protocol = rule.protocol.name,
            ports = rule.ports,
            enabled = rule.enabled,
            priority = rule.priority
        )
    }
}

@Entity(tableName = "query_history")
data class QueryHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val queryInput: String,
    val port: Int?,
    val protocol: String,
    val action: String,
    val matchedRuleName: String?,
    val matchedToken: String?,
    val latencyMicros: Long,
    val timestampMs: Long
)

@Entity(tableName = "geo_assets_meta")
data class GeoAssetMetaEntity(
    @PrimaryKey val assetType: String,
    val sourceLabel: String,
    val sourceUrl: String,
    val fileSizeBytes: Long,
    val sha256: String,
    val categoryCount: Int,
    val totalEntries: Int,
    val parseTimeMs: Long,
    val updatedAtMs: Long
)

@Entity(tableName = "tunnel_profiles")
data class TrustTunnelProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val hostname: String,
    val address: String,
    val port: Int,
    val customSni: String,
    val username: String,
    val password: String,
    val hasIpv6: Boolean,
    val skipVerification: Boolean,
    val usePadding: Boolean,
    val dnsServer: String,
    val isActive: Boolean,
    val certificateDerBase64: String = ""
) {
    fun toDomain(): TrustTunnelProfile = TrustTunnelProfile(
        id = id,
        name = name,
        hostname = hostname,
        address = address,
        port = port,
        customSni = customSni,
        username = username,
        password = password,
        hasIpv6 = hasIpv6,
        skipVerification = skipVerification,
        usePadding = usePadding,
        dnsServer = dnsServer,
        isActive = isActive,
        certificateDerBase64 = certificateDerBase64
    )

    companion object {
        fun fromDomain(profile: TrustTunnelProfile): TrustTunnelProfileEntity = TrustTunnelProfileEntity(
            id = profile.id,
            name = profile.name,
            hostname = profile.hostname,
            address = profile.address,
            port = profile.port,
            customSni = profile.customSni,
            username = profile.username,
            password = profile.password,
            hasIpv6 = profile.hasIpv6,
            skipVerification = profile.skipVerification,
            usePadding = profile.usePadding,
            dnsServer = profile.dnsServer,
            isActive = profile.isActive,
            certificateDerBase64 = profile.certificateDerBase64
        )
    }
}

@Dao
interface RoutingRuleDao {
    @Query("SELECT * FROM routing_rules ORDER BY priority ASC, id ASC")
    fun observeAll(): Flow<List<RoutingRuleEntity>>

    @Query("SELECT * FROM routing_rules ORDER BY priority ASC, id ASC")
    suspend fun getAll(): List<RoutingRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(rule: RoutingRuleEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rules: List<RoutingRuleEntity>)

    @Update
    suspend fun update(rule: RoutingRuleEntity)

    @Update
    suspend fun updateAll(rules: List<RoutingRuleEntity>)

    @Query("DELETE FROM routing_rules WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM routing_rules")
    suspend fun deleteAll()
}

@Dao
interface QueryHistoryDao {
    @Query("SELECT * FROM query_history ORDER BY timestampMs DESC LIMIT 50")
    fun observeRecent(): Flow<List<QueryHistoryEntity>>

    @Insert
    suspend fun insert(entry: QueryHistoryEntity)

    @Query("DELETE FROM query_history")
    suspend fun clearAll()
}

@Dao
interface GeoAssetMetaDao {
    @Query("SELECT * FROM geo_assets_meta")
    fun observeAll(): Flow<List<GeoAssetMetaEntity>>

    @Query("SELECT * FROM geo_assets_meta")
    suspend fun getAll(): List<GeoAssetMetaEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(meta: GeoAssetMetaEntity)

    @Query("DELETE FROM geo_assets_meta WHERE assetType = :type")
    suspend fun delete(type: String)
}

@Dao
interface TrustTunnelProfileDao {
    @Query("SELECT * FROM tunnel_profiles ORDER BY id ASC")
    fun observeAll(): Flow<List<TrustTunnelProfileEntity>>

    @Query("SELECT * FROM tunnel_profiles ORDER BY id ASC")
    suspend fun getAll(): List<TrustTunnelProfileEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(profile: TrustTunnelProfileEntity): Long

    @Update
    suspend fun update(profile: TrustTunnelProfileEntity)

    @Query("UPDATE tunnel_profiles SET isActive = (id = :activeId)")
    suspend fun setActive(activeId: Long)

    @Query("DELETE FROM tunnel_profiles WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Database(
    entities = [
        RoutingRuleEntity::class,
        QueryHistoryEntity::class,
        GeoAssetMetaEntity::class,
        TrustTunnelProfileEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun routingRuleDao(): RoutingRuleDao
    abstract fun queryHistoryDao(): QueryHistoryDao
    abstract fun geoAssetMetaDao(): GeoAssetMetaDao
    abstract fun tunnelProfileDao(): TrustTunnelProfileDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS tunnel_profiles (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        name TEXT NOT NULL,
                        hostname TEXT NOT NULL,
                        address TEXT NOT NULL,
                        port INTEGER NOT NULL,
                        customSni TEXT NOT NULL,
                        username TEXT NOT NULL,
                        password TEXT NOT NULL,
                        hasIpv6 INTEGER NOT NULL,
                        skipVerification INTEGER NOT NULL,
                        usePadding INTEGER NOT NULL,
                        dnsServer TEXT NOT NULL,
                        isActive INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE tunnel_profiles ADD COLUMN certificateDerBase64 TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        fun getInstance(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "trustroute.db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
