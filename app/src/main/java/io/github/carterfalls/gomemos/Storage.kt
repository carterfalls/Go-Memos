package io.github.carterfalls.gomemos

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteProgram
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.carterfalls.gomemos.sync.Row
import io.github.carterfalls.gomemos.sync.SqlDb
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** [SqlDb] over Android's SQLite. Arguments are bound with their real types (not as strings). */
class AndroidSqlDb(context: Context, name: String) : SqlDb {
    private val helper = object : SQLiteOpenHelper(context, name, null, 1) {
        override fun onCreate(db: SQLiteDatabase) = Unit // Replica creates its own schema
        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit
    }
    private val db: SQLiteDatabase get() = helper.writableDatabase
    fun close() = helper.close()

    private fun SQLiteProgram.bindAll(args: Array<out Any?>) = args.forEachIndexed { i, a ->
        when (a) {
            null -> bindNull(i + 1)
            is Boolean -> bindLong(i + 1, if (a) 1 else 0)
            is Int -> bindLong(i + 1, a.toLong())
            is Long -> bindLong(i + 1, a)
            is Double -> bindDouble(i + 1, a)
            else -> bindString(i + 1, a.toString())
        }
    }

    override fun exec(sql: String, vararg args: Any?) {
        if (args.isEmpty()) { db.execSQL(sql); return }
        db.compileStatement(sql).use { st -> st.bindAll(args); st.execute() }
    }

    override fun <T> query(sql: String, vararg args: Any?, row: (Row) -> T): List<T> {
        val factory = SQLiteDatabase.CursorFactory { _, driver, table, q ->
            q.bindAll(args)
            android.database.sqlite.SQLiteCursor(driver, table ?: "", q) // edit table is unused for reads
        }
        return db.rawQueryWithFactory(factory, sql, null, "").use { c ->
            val r = CursorRow(c)
            buildList { while (c.moveToNext()) add(row(r)) }
        }
    }

    override fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private class CursorRow(val c: Cursor) : Row {
        override fun string(column: String): String? = c.getColumnIndex(column).let { if (it < 0 || c.isNull(it)) null else c.getString(it) }
        override fun long(column: String): Long? = c.getColumnIndex(column).let { if (it < 0 || c.isNull(it)) null else c.getLong(it) }
    }
}

/** Encrypts small secrets with an AES key that never leaves the Android Keystore. */
object SecureStore {
    private const val ALIAS = "memos-offline-token-key"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val out = c.iv + c.doFinal(plain.toByteArray())
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    fun decrypt(stored: String): String {
        val raw = Base64.decode(stored, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12)) }
        return String(c.doFinal(raw, 12, raw.size - 12))
    }
}

/**
 * The server account this phone mirrors, and the phone's own Memos server account.
 * Addresses and identities are not secret; tokens and the phone server password are stored encrypted.
 */
data class Account(
    val lanUrl: String,
    val tailscaleUrl: String,
    val user: String, // server account, e.g. users/alice
    /** Public identity of the server server recorded at setup; checked before the token is sent anywhere. */
    val serverFingerprint: String,
    val phoneUser: String, // account on the phone's own server (same username)
    /** Public identity of the phone's own server, so the token is never sent to another app's port. */
    val phoneFingerprint: String,
) {
    /** Sync bookkeeping, separate per server server + account. */
    val baselineName: String get() = "mirror-" + sha256("$serverFingerprint#$user").take(16) + ".db"
    val urls: List<String> get() = listOf(lanUrl, tailscaleUrl).map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }
    /** Used on this phone only: no server connected (yet). */
    val standalone: Boolean get() = user.isEmpty()
}

class AccountStore(context: Context) {
    private val prefs = context.getSharedPreferences("mirror-account", Context.MODE_PRIVATE)

    fun load(): Account? {
        val user = prefs.getString("user", null) ?: return null
        return Account(prefs.getString("lan", "")!!, prefs.getString("tailscale", "")!!, user, prefs.getString("fingerprint", "")!!,
            prefs.getString("phone_user", "")!!, prefs.getString("phone_fingerprint", "")!!)
    }

    private fun secret(key: String): String? = prefs.getString(key, null)?.let { runCatching { SecureStore.decrypt(it) }.getOrNull() }
    fun serverToken(): String? = secret("token")
    fun phoneToken(): String? = secret("phone_token")

    fun save(a: Account, serverToken: String) = prefs.edit()
        .putString("lan", a.lanUrl).putString("tailscale", a.tailscaleUrl).putString("user", a.user)
        .putString("fingerprint", a.serverFingerprint).putString("phone_user", a.phoneUser)
        .putString("phone_fingerprint", a.phoneFingerprint).putString("token", SecureStore.encrypt(serverToken)).apply()

    /** The phone server's own login. Kept across sign-outs so changes on the phone are never stranded. */
    fun savePhoneLogin(token: String) = prefs.edit().putString("phone_token", SecureStore.encrypt(token)).apply()

    /** Phone-side accounts (hidden admin, Space member stand-ins), stored encrypted. */
    fun phoneSecret(key: String): String? = secret("acct_$key")
    fun savePhoneSecret(key: String, token: String) = prefs.edit().putString("acct_$key", SecureStore.encrypt(token)).apply()

    // A rebuild on another Memos version creates a new phone server with new sign-ins. They are staged
    // first and replace the current ones in a single write once the new server runs (finishRebuild), so
    // the stored sign-ins always match the data the phone runs, even if the app stops half-way.

    /** [server] and [serverToken]: when connecting a phone-only setup to a server, its account becomes current in the same write. */
    fun stageRebuild(folder: String, token: String, secrets: Map<String, String>, server: Account? = null, serverToken: String? = null) {
        val e = prefs.edit().putString("rb_dir", folder).putString("rb_token", SecureStore.encrypt(token))
        secrets.forEach { (k, v) -> e.putString("rb_acct_$k", SecureStore.encrypt(v)) }
        if (server != null && serverToken != null) e.putString("rb_lan", server.lanUrl).putString("rb_tailscale", server.tailscaleUrl)
            .putString("rb_user", server.user).putString("rb_fingerprint", server.serverFingerprint).putString("rb_phone_user", server.phoneUser)
            .putString("rb_server_token", SecureStore.encrypt(serverToken))
        e.commit()
    }

    /** Folder of a rebuilt copy whose sign-ins are staged but not yet current, or null. */
    fun pendingRebuild(): String? = prefs.getString("rb_dir", null)

    fun finishRebuild(phoneFingerprint: String) {
        val all = prefs.all
        val e = prefs.edit()
        all.keys.filter { it.startsWith("acct_") }.forEach { e.remove(it) }
        all.forEach { (k, v) -> if (k.startsWith("rb_acct_") && v is String) e.putString(k.removePrefix("rb_"), v) }
        (all["rb_token"] as? String)?.let { e.putString("phone_token", it) }
        e.putString("phone_fingerprint", phoneFingerprint)
        (all["rb_user"] as? String)?.let { user ->
            e.putString("user", user).putString("lan", all["rb_lan"] as? String ?: "").putString("tailscale", all["rb_tailscale"] as? String ?: "")
                .putString("fingerprint", all["rb_fingerprint"] as? String ?: "").putString("phone_user", all["rb_phone_user"] as? String ?: "")
                .putString("token", all["rb_server_token"] as? String ?: "")
        }
        all.keys.filter { it.startsWith("rb_") }.forEach { e.remove(it) }
        e.commit()
    }

    fun abandonRebuild() {
        val e = prefs.edit(); prefs.all.keys.filter { it.startsWith("rb_") }.forEach { e.remove(it) }; e.commit()
    }

    fun saveAddresses(lan: String, tailscale: String) = prefs.edit().putString("lan", lan).putString("tailscale", tailscale).apply()

    /** Forgets the server sign-in only. */
    fun signOut() = prefs.edit().remove("user").remove("token").apply()
}

fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
