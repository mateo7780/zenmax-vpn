package com.zenmax.vpn.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.zenmax.vpn.BuildConfig

@Database(
    entities = [Profile::class, Server::class],
    version = 2,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun profileDao(): ProfileDao
    abstract fun serverDao(): ServerDao

    companion object {
        const val DB_NAME = "zenmax.db"

        /**
         * Real 1->2 migration. Every 1.x release shipped `version = 1` with a
         * DIFFERENT column set (v1.0.8 lacks lastProbeSource/isTesting/
         * latencyDirty/probeRuns/probeWins/lastWinAt; v1.0.47 lacks only the
         * last three), so a static ALTER would crash on old installs during
         * Room's schema validation. Instead: PRAGMA the existing table and
         * ADD only what's missing. ADD defaults are migration-only scaffolding
         * (Room's TableInfo equality ignores column defaults), chosen to match
         * Kotlin semantics (latencyDirty defaults dirty = re-probe).
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            // Full v2 column set minus the always-present PK.
            private val serverColumns = listOf(
                "profileId" to "INTEGER NOT NULL DEFAULT 0",
                "protocol" to "TEXT NOT NULL DEFAULT ''",
                "name" to "TEXT NOT NULL DEFAULT ''",
                "host" to "TEXT NOT NULL DEFAULT ''",
                "port" to "INTEGER NOT NULL DEFAULT 0",
                "uuid" to "TEXT",
                "password" to "TEXT",
                "method" to "TEXT",
                "network" to "TEXT",
                "headerType" to "TEXT",
                "sni" to "TEXT",
                "hostHeader" to "TEXT",
                "path" to "TEXT",
                "security" to "TEXT",
                "alpn" to "TEXT",
                "fingerprint" to "TEXT",
                "publicKey" to "TEXT",
                "shortId" to "TEXT",
                "spiderX" to "TEXT",
                "flow" to "TEXT",
                "encryption" to "TEXT",
                "alterId" to "INTEGER NOT NULL DEFAULT 0",
                "plugin" to "TEXT",
                "pluginOpts" to "TEXT",
                "obfs" to "TEXT",
                "obfsPassword" to "TEXT",
                "insecure" to "INTEGER NOT NULL DEFAULT 0",
                "pinSHA256" to "TEXT",
                "congestionControl" to "TEXT",
                "udpRelayMode" to "TEXT",
                "allowInsecure" to "INTEGER NOT NULL DEFAULT 0",
                "alpnOverride" to "TEXT",
                "rawUri" to "TEXT NOT NULL DEFAULT ''",
                "latencyMs" to "INTEGER NOT NULL DEFAULT -1",
                "latencyTestedAt" to "INTEGER NOT NULL DEFAULT 0",
                "isSelected" to "INTEGER NOT NULL DEFAULT 0",
                "lastProbeSource" to "TEXT NOT NULL DEFAULT ''",
                "isTesting" to "INTEGER NOT NULL DEFAULT 0",
                "latencyDirty" to "INTEGER NOT NULL DEFAULT 1",
                "probeRuns" to "INTEGER NOT NULL DEFAULT 0",
                "probeWins" to "INTEGER NOT NULL DEFAULT 0",
                "lastWinAt" to "INTEGER NOT NULL DEFAULT 0",
            )
            private val profileColumns = listOf(
                "name" to "TEXT NOT NULL DEFAULT ''",
                "url" to "TEXT NOT NULL DEFAULT ''",
                "lastUpdated" to "INTEGER NOT NULL DEFAULT 0",
                "isEnabled" to "INTEGER NOT NULL DEFAULT 1",
                "serverCount" to "INTEGER NOT NULL DEFAULT 0",
                "contentHash" to "TEXT",
                "remark" to "TEXT",
            )

            override fun migrate(db: SupportSQLiteDatabase) {
                ensureColumns(db, "servers", serverColumns)
                ensureColumns(db, "profiles", profileColumns)
            }

            private fun ensureColumns(
                db: SupportSQLiteDatabase,
                table: String,
                cols: List<Pair<String, String>>,
            ) {
                val existing = mutableSetOf<String>()
                db.query("PRAGMA table_info($table)").use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    while (c.moveToNext()) existing.add(c.getString(nameIdx))
                }
                for ((name, def) in cols) {
                    if (name !in existing) db.execSQL("ALTER TABLE $table ADD COLUMN $name $def")
                }
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildDatabase(context.applicationContext).also { INSTANCE = it }
            }

        private fun buildDatabase(context: Context): AppDatabase {
            val builder = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
                .addMigrations(MIGRATION_1_2)
                // Downgrade (sideloaded older APK over newer DB) has no down
                // path — wipe instead of crashing on open.
                .fallbackToDestructiveMigrationOnDowngrade()
            // Destructive stays for dev velocity only; release upgrades keep
            // every profile/server/latency/score row via MIGRATION_1_2.
            if (BuildConfig.DEBUG) builder.fallbackToDestructiveMigration()
            return builder.build()
        }

        /** For tests / previews: in-memory database. */
        fun createInMemory(context: Context): AppDatabase =
            Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
