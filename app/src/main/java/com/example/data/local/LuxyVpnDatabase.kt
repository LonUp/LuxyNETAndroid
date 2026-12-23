package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ServerProfileEntity::class,
        SubscriptionEntity::class,
        StabilityEventEntity::class,
        NetworkStrategyEntity::class,
        DeletedProfileBackupEntity::class,
        PendingRestoreSettings::class
    ],
    version = 12,
    exportSchema = false
)
abstract class LuxyVpnDatabase : RoomDatabase() {
    abstract fun serverProfileDao(): ServerProfileDao
    abstract fun subscriptionDao(): SubscriptionDao
    abstract fun stabilityEventDao(): StabilityEventDao
    abstract fun networkStrategyDao(): NetworkStrategyDao
    abstract fun deletedProfileBackupDao(): DeletedProfileBackupDao
    internal abstract fun pendingRestoreSettingsDao(): PendingRestoreSettingsDao
    companion object {
        @Volatile
        private var INSTANCE: LuxyVpnDatabase? = null

        fun getInstance(context: Context): LuxyVpnDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildDatabase(context).also { INSTANCE = it }
            }
        }

        internal fun buildDatabase(context: Context): LuxyVpnDatabase =
            Room.databaseBuilder(context.applicationContext, LuxyVpnDatabase::class.java, "luxyvpn.db").build()
    }
}
