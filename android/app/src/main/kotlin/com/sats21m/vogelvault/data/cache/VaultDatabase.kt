package com.sats21m.vogelvault.data.cache

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Database(
    entities = [
        QuerySnapshotEntity::class,
        CacheGeneration::class,
        CachedTransactionEntity::class,
        CachedTodoEntity::class,
        CachedBtcBuyEntity::class,
        CachedBtcAccountEntity::class,
        CachedBudgetEntity::class,
        CachedIncomeEntity::class,
        CachedBtcBillPayEntity::class,
        CachedBtcTransferEntity::class,
        CachedBtcBalanceEntity::class,
    ],
    version = 7,
    exportSchema = true,
)
@TypeConverters(CacheTypeConverters::class)
abstract class VaultDatabase : RoomDatabase() {
    abstract fun cacheDao(): VaultCacheDao

    companion object {
        const val DATABASE_NAME = "vogel-vault.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE cached_btc_accounts " +
                        "ADD COLUMN fiat_available INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "UPDATE cached_btc_accounts SET fiat_available = 1 " +
                        "WHERE sats = 0 OR fiat_cents != 0",
                )
                db.execSQL(
                    "ALTER TABLE cached_btc_accounts ADD COLUMN fiat_price_cents INTEGER",
                )
                db.execSQL(
                    "ALTER TABLE cached_btc_accounts ADD COLUMN fiat_quoted_at TEXT",
                )
                db.execSQL(
                    "ALTER TABLE cached_btc_accounts ADD COLUMN fiat_source TEXT",
                )
                db.execSQL(
                    "ALTER TABLE cached_btc_accounts ADD COLUMN fiat_confidence TEXT",
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE cached_transactions ADD COLUMN amount_sats INTEGER",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE cached_transactions ADD COLUMN bitcoin_account_key TEXT",
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE cached_btc_buys " +
                        "ADD COLUMN fee_usd_cents INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cache_generations (" +
                        "id INTEGER NOT NULL, viewer_key TEXT NOT NULL, " +
                        "credential_epoch INTEGER NOT NULL, committed_at_ms INTEGER NOT NULL, " +
                        "PRIMARY KEY(id))",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_cache_generations_viewer_key_credential_epoch_committed_at_ms " +
                        "ON cache_generations(viewer_key, credential_epoch, committed_at_ms)",
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS cached_budgets (
                        query_key TEXT NOT NULL, generation INTEGER NOT NULL,
                        payload TEXT, updated_at_ms INTEGER NOT NULL,
                        PRIMARY KEY(query_key, generation),
                        FOREIGN KEY(query_key, generation) REFERENCES query_snapshots(query_key, generation) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS cached_income (
                        query_key TEXT NOT NULL, generation INTEGER NOT NULL,
                        income_id TEXT NOT NULL, payload TEXT NOT NULL, updated_at_ms INTEGER NOT NULL,
                        PRIMARY KEY(query_key, generation, income_id),
                        FOREIGN KEY(query_key, generation) REFERENCES query_snapshots(query_key, generation) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS cached_btc_bill_pays (
                        query_key TEXT NOT NULL, generation INTEGER NOT NULL,
                        bill_pay_id TEXT NOT NULL, payload TEXT NOT NULL, updated_at_ms INTEGER NOT NULL,
                        PRIMARY KEY(query_key, generation, bill_pay_id),
                        FOREIGN KEY(query_key, generation) REFERENCES query_snapshots(query_key, generation) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS cached_btc_transfers (
                        query_key TEXT NOT NULL, generation INTEGER NOT NULL,
                        transfer_id TEXT NOT NULL, payload TEXT NOT NULL, updated_at_ms INTEGER NOT NULL,
                        PRIMARY KEY(query_key, generation, transfer_id),
                        FOREIGN KEY(query_key, generation) REFERENCES query_snapshots(query_key, generation) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS cached_btc_balances (
                        query_key TEXT NOT NULL, generation INTEGER NOT NULL,
                        payload TEXT, updated_at_ms INTEGER NOT NULL,
                        PRIMARY KEY(query_key, generation),
                        FOREIGN KEY(query_key, generation) REFERENCES query_snapshots(query_key, generation) ON DELETE CASCADE
                    )
                """.trimIndent())
                // Room validates the declared (query_key, generation) index on
                // every entity; a CREATE TABLE alone leaves the schema mismatched.
                listOf("cached_budgets", "cached_income", "cached_btc_bill_pays", "cached_btc_transfers", "cached_btc_balances")
                    .forEach { table ->
                        db.execSQL(
                            "CREATE INDEX IF NOT EXISTS `index_${table}_query_key_generation` " +
                                "ON `$table` (`query_key`, `generation`)",
                        )
                    }
            }
        }


        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_transactions ADD COLUMN spend_amount INTEGER")
                db.execSQL("ALTER TABLE cached_transactions ADD COLUMN display_spend_amount INTEGER")
                db.execSQL("ALTER TABLE cached_transactions ADD COLUMN has_opposite_spend_sign INTEGER")
            }
        }


        /**
         * The cache is an encrypted, ephemeral mirror. A missing future schema
         * migration may therefore fall back to an empty database.
         */
        fun create(context: Context): VaultDatabase {
            val app = context.applicationContext
            val marker = app.getSharedPreferences(KEY_PREFERENCES, Context.MODE_PRIVATE)
            synchronized(marker) {
                if (!marker.getBoolean(KEY_MIGRATED, false)) {
                    // The legacy database was plaintext. Delete it before the
                    // first encrypted open and remember that this transition ran.
                    app.deleteDatabase(DATABASE_NAME)
                    check(marker.edit().putBoolean(KEY_MIGRATED, true).commit()) {
                        "encrypted cache migration marker could not be persisted"
                    }
                }
            }
            val passphrase = EncryptedCacheKeyStore(app).loadOrCreate()
            val builder = Room
                .databaseBuilder(
                    app,
                    VaultDatabase::class.java,
                    DATABASE_NAME,
                )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                .fallbackToDestructiveMigration()
            // SQLCipher's native library is unavailable in JVM/Robolectric.
            // Device builds always take the encrypted factory branch.
            if (!isJvmTestRuntime()) {
                System.loadLibrary("sqlcipher")
                builder.openHelperFactory(SupportOpenHelperFactory(passphrase))
            }
            return builder.build()
        }

        private const val KEY_PREFERENCES = "vogel_vault_cache_key"
        private const val KEY_MIGRATED = "plaintext_cache_removed"
        private const val KEY_WRAPPED = "wrapped_passphrase"

        private fun isJvmTestRuntime(): Boolean =
            Build.FINGERPRINT.contains("robolectric", ignoreCase = true) ||
                runCatching { Class.forName("org.robolectric.Robolectric") }.isSuccess
    }
}

/** 32-byte SQLCipher key wrapped by a Keystore AES-GCM key. */
internal class EncryptedCacheKeyStore(private val context: Context) {
    fun loadOrCreate(): ByteArray {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        // Robolectric/JVM has no AndroidKeyStore provider. Keep the production
        // path strict while allowing JVM tests to exercise Room transactions.
        if (!androidKeyStoreAvailable()) {
            if (!isJvmTestRuntime()) {
                throw IllegalStateException("AndroidKeyStore is unavailable")
            }
            return FALLBACK_KEY ?: ByteArray(32).also {
                SECURE_RANDOM.nextBytes(it)
                FALLBACK_KEY = it
            }
        }
        val wrapped = preferences.getString(KEY_WRAPPED, null)
        if (wrapped == null) {
            val plain = ByteArray(32).also(SECURE_RANDOM::nextBytes)
            val payload = encrypt(plain)
            check(preferences.edit().putString(KEY_WRAPPED, Base64.encodeToString(payload, Base64.NO_WRAP)).commit()) {
                "encrypted cache key could not be persisted"
            }
            return plain
        }
        return try {
            decrypt(Base64.decode(wrapped, Base64.NO_WRAP))
        } catch (error: Exception) {
            throw IllegalStateException("encrypted cache key could not be opened", error)
        }
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(plain)
        return cipher.iv + encrypted
    }

    private fun decrypt(payload: ByteArray): ByteArray {
        require(payload.size > IV_BYTES + TAG_BYTES)
        val iv = payload.copyOfRange(0, IV_BYTES)
        val encrypted = payload.copyOfRange(IV_BYTES, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(encrypted).also { require(it.size == 32) }
    }

    private fun key(): javax.crypto.SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? javax.crypto.SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
        }.generateKey()
    }

    private fun androidKeyStoreAvailable(): Boolean = runCatching {
        KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
    }.isSuccess

    private fun isJvmTestRuntime(): Boolean =
        Build.FINGERPRINT.contains("robolectric", ignoreCase = true) ||
            runCatching { Class.forName("org.robolectric.Robolectric") }.isSuccess

    private companion object {
        const val PREFERENCES = "vogel_vault_cache_key"
        const val KEY_WRAPPED = "wrapped_passphrase"
        const val KEY_ALIAS = "com.sats21m.vogelvault.cache-key.v1"
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val TAG_BYTES = TAG_BITS / 8
        val SECURE_RANDOM = SecureRandom()
        @Volatile var FALLBACK_KEY: ByteArray? = null
    }
}
