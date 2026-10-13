package com.zenmax.vpn.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.zenmax.vpn.BuildConfig

@Database(
    entities = [Profile::class, Server::class, NetStat::class],
    version = 4,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun profileDao(): ProfileDao
    abstract fun serverDao(): ServerDao
    abstract fun netStatDao(): NetStatDao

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

        /**
         * Real 2->3 migration (Sec A nullable states): latencyMs becomes
         * NULLABLE and values remap — stored 0 (dead) -> -1, stored -1
         * (old "untested") -> NULL, everything else kept. SQLite cannot
         * ALTER nullability, so the table is rebuilt; the result matches
         * Room's expected v3 schema exactly (columns, nullability, PK,
         * FK CASCADE, indices). Profiles table untouched.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            private val cols = listOf(
                "id", "profileId", "protocol", "name", "host", "port",
                "uuid", "password", "method", "network", "headerType",
                "sni", "hostHeader", "path", "security", "alpn",
                "fingerprint", "publicKey", "shortId", "spiderX", "flow",
                "encryption", "alterId", "plugin", "pluginOpts", "obfs",
                "obfsPassword", "insecure", "pinSHA256", "congestionControl",
                "udpRelayMode", "allowInsecure", "alpnOverride", "rawUri",
                "latencyMs", "latencyTestedAt", "isSelected",
                "lastProbeSource", "isTesting", "latencyDirty",
                "probeRuns", "probeWins", "lastWinAt"
            )

            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE servers_new (" +
                    "\"id\" INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "\"profileId\" INTEGER NOT NULL, " +
                    "\"protocol\" TEXT NOT NULL, \"name\" TEXT NOT NULL, " +
                    "\"host\" TEXT NOT NULL, \"port\" INTEGER NOT NULL, " +
                    "\"uuid\" TEXT, \"password\" TEXT, \"method\" TEXT, " +
                    "\"network\" TEXT, \"headerType\" TEXT, \"sni\" TEXT, " +
                    "\"hostHeader\" TEXT, \"path\" TEXT, \"security\" TEXT, " +
                    "\"alpn\" TEXT, \"fingerprint\" TEXT, \"publicKey\" TEXT, " +
                    "\"shortId\" TEXT, \"spiderX\" TEXT, \"flow\" TEXT, " +
                    "\"encryption\" TEXT, \"alterId\" INTEGER NOT NULL, " +
                    "\"plugin\" TEXT, \"pluginOpts\" TEXT, \"obfs\" TEXT, " +
                    "\"obfsPassword\" TEXT, \"insecure\" INTEGER NOT NULL, " +
                    "\"pinSHA256\" TEXT, \"congestionControl\" TEXT, " +
                    "\"udpRelayMode\" TEXT, \"allowInsecure\" INTEGER NOT NULL, " +
                    "\"alpnOverride\" TEXT, \"rawUri\" TEXT NOT NULL, " +
                    // NULLABLE in v3 — no NOT NULL, no default.
                    "\"latencyMs\" INTEGER, " +
                    "\"latencyTestedAt\" INTEGER NOT NULL, " +
                    "\"isSelected\" INTEGER NOT NULL, " +
                    "\"lastProbeSource\" TEXT NOT NULL, " +
                    "\"isTesting\" INTEGER NOT NULL, " +
                    "\"latencyDirty\" INTEGER NOT NULL, " +
                    "\"probeRuns\" INTEGER NOT NULL, " +
                    "\"probeWins\" INTEGER NOT NULL, " +
                    "\"lastWinAt\" INTEGER NOT NULL, " +
                    "FOREIGN KEY(\"profileId\") REFERENCES \"profiles\"(\"id\") " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                val colList = cols.joinToString(", ") { "\"$it\"" }
                val selectList = cols.joinToString(", ") {
                    if (it == "latencyMs")
                        "CASE WHEN \"latencyMs\" = 0 THEN -1 WHEN \"latencyMs\" = -1 THEN NULL ELSE \"latencyMs\" END"
                    else "\"$it\""
                }
                db.execSQL("INSERT INTO servers_new ($colList) SELECT $selectList FROM servers")
                db.execSQL("DROP TABLE servers")
                db.execSQL("ALTER TABLE servers_new RENAME TO servers")
                db.execSQL("CREATE INDEX index_servers_profileId ON servers(profileId)")
                db.execSQL("CREATE INDEX index_servers_protocol ON servers(protocol)")
                db.execSQL("CREATE INDEX index_servers_latencyMs ON servers(latencyMs)")
            }
        }

        /**
         * Real 3->4 migration (Sec F per-net memory): brand-new net_stats
         * table (no data to carry). Exact Room v4 shape: composite PK,
         * FK CASCADE to servers(id), auto index. Release upgrades never
         * wipe on this path (the DEBUG destructive fallback is dev-only).
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE net_stats (" +
                    "\"server_id\" INTEGER NOT NULL, \"net_key\" TEXT NOT NULL, " +
                    "\"runs\" INTEGER NOT NULL DEFAULT 0, " +
                    "\"wins\" INTEGER NOT NULL DEFAULT 0, " +
                    "\"last_win_at\" INTEGER NOT NULL DEFAULT 0, " +
                    "PRIMARY KEY(\"server_id\", \"net_key\"), " +
                    "FOREIGN KEY(\"server_id\") REFERENCES \"servers\"(\"id\") " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL("CREATE INDEX index_net_stats_server_id ON net_stats(server_id)")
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
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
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
