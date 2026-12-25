package com.dpm.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Account(val id: String, val name: String, val token: String)

class DiscordApp(val id: String, val name: String)

object Store {
    private const val ABSENT = "\u0000"
    private const val KEY_ALIAS = "dpm_secure_store_key"
    private const val STORE_FILE = "secure_store.enc"
    private const val TMP_FILE = "secure_store.tmp"
    private const val LOCK_FILE = "secure_store.lock"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    private var data: JSONObject? = null
    private val cache = ConcurrentHashMap<String, String>()
    private val pkgMemo = ConcurrentHashMap<String, Pair<String, Set<String>>>()

    @Volatile
    private var accountList: List<Account>? = null

    private fun <T> locked(app: Context, block: () -> T): T {
        if (!app.filesDir.exists()) app.filesDir.mkdirs()
        return RandomAccessFile(File(app.filesDir, LOCK_FILE), "rw").use { raf ->
            val lock = raf.channel.lock()
            try {
                block()
            } finally {
                lock.release()
            }
        }
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        require(iv.size == IV_LEN) { "Unexpected GCM IV length: ${iv.size}" }
        val ct = cipher.doFinal(plain)
        return ByteArray(IV_LEN + ct.size).also { out ->
            System.arraycopy(iv, 0, out, 0, IV_LEN)
            System.arraycopy(ct, 0, out, IV_LEN, ct.size)
        }
    }

    private fun decrypt(blob: ByteArray): ByteArray? {
        if (blob.size <= IV_LEN) return null
        return try {
            val iv = blob.copyOfRange(0, IV_LEN)
            val ct = blob.copyOfRange(IV_LEN, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(ct)
        } catch (_: Exception) {
            null
        }
    }

    private fun writeRawLocked(app: Context, o: JSONObject) {
        val enc = encrypt(o.toString().toByteArray(Charsets.UTF_8))
        val target = File(app.filesDir, STORE_FILE)
        val tmp = File(app.filesDir, TMP_FILE)
        FileOutputStream(tmp).use { fos ->
            fos.write(enc)
            fos.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            FileOutputStream(target).use { fos ->
                fos.write(enc)
                fos.fd.sync()
            }
            tmp.delete()
        }
    }

    private fun migrateLegacyLocked(app: Context): JSONObject {
        val out = JSONObject()
        val legacyFile = File(app.applicationInfo.dataDir, "shared_prefs/secure_store.xml")
        if (!legacyFile.exists()) return out
        return try {
            val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            val esp = EncryptedSharedPreferences.create(
                app,
                "secure_store",
                key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            for ((k, v) in esp.all) {
                if (v is String) out.put(k, v)
            }
            writeRawLocked(app, out)
            out
        } catch (e: Exception) {
            Logs.add("store migration failed: ${e.message}")
            out
        }
    }

    private fun loadFromDiskLocked(app: Context): JSONObject {
        val file = File(app.filesDir, STORE_FILE)
        if (!file.exists()) return migrateLegacyLocked(app)
        return try {
            val plain = decrypt(file.readBytes())
            if (plain == null) {
                Logs.add("secure store unreadable; returning empty snapshot")
                JSONObject()
            } else {
                JSONObject(String(plain, Charsets.UTF_8))
            }
        } catch (e: Exception) {
            Logs.add("secure store read failed: ${e.message}")
            JSONObject()
        }
    }

    private fun ensureLoadedLocked(app: Context): JSONObject {
        data?.let { return it }
        val loaded = loadFromDiskLocked(app)
        data = loaded
        return loaded
    }

    private fun notifyChanged(app: Context) {
        if (Procs.inService) Procs.storeUpdatedFromService(app) else Procs.settingsChanged(app)
    }

    @Synchronized
    fun get(c: Context, k: String, d: String): String {
        val hit = cache[k]
        if (hit != null) return if (hit == ABSENT) d else hit
        val app = c.applicationContext
        val v = locked(app) {
            val o = ensureLoadedLocked(app)
            if (o.has(k) && !o.isNull(k)) o.getString(k) else null
        }
        cache[k] = v ?: ABSENT
        return v ?: d
    }

    fun put(c: Context, k: String, v: String) {
        val app = c.applicationContext
        synchronized(this) {
            locked(app) {
                val o = loadFromDiskLocked(app)
                o.put(k, v)
                writeRawLocked(app, o)
                data = o
                cache[k] = v
                if (k == "accounts") accountList = null
            }
        }
        notifyChanged(app)
    }

    @Synchronized
    fun reload() {
        data = null
        cache.clear()
        pkgMemo.clear()
        accountList = null
    }

    private fun drop(c: Context, vararg keys: String) {
        if (keys.isEmpty()) return
        val app = c.applicationContext
        synchronized(this) {
            locked(app) {
                val o = loadFromDiskLocked(app)
                keys.forEach {
                    o.remove(it)
                    cache[it] = ABSENT
                }
                writeRawLocked(app, o)
                data = o
                if ("accounts" in keys) accountList = null
            }
        }
        notifyChanged(app)
    }

    fun pkgs(c: Context, k: String): Set<String> {
        val raw = get(c, k, "")
        val memo = pkgMemo[k]
        if (memo != null && memo.first == raw) return memo.second
        val set = raw.split("\n").filter { it.isNotBlank() }.toSet()
        pkgMemo[k] = raw to set
        return set
    }

    fun putPkgs(c: Context, k: String, v: Set<String>) = put(c, k, v.joinToString("\n"))

    private fun save(c: Context, list: List<Account>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("token", it.token)) }
        val json = a.toString()
        val app = c.applicationContext
        synchronized(this) {
            locked(app) {
                val o = loadFromDiskLocked(app)
                o.put("accounts", json)
                writeRawLocked(app, o)
                data = o
                cache["accounts"] = json
                accountList = list
            }
        }
        notifyChanged(app)
    }

    @Synchronized
    fun accounts(c: Context): List<Account> {
        accountList?.let { return it }

        if (!Procs.inService && get(c, "token", "").isNotEmpty()) drop(c, "token")
        val raw = get(c, "accounts", "")
        if (raw.isEmpty()) return emptyList()
        val all = try {
            val a = JSONArray(raw)
            (0 until a.length()).map {
                val o = a.getJSONObject(it)
                Account(o.getString("id"), o.optString("name", "?"), o.getString("token"))
            }
        } catch (e: Exception) {
            return emptyList()
        }
        val list = all.filter { get(c, DiscordOAuth.refreshKey(it.id), "").isNotEmpty() }
        if (!Procs.inService && list.size != all.size) {
            save(c, list)
            if (list.isEmpty()) {
                drop(c, "active_id", "name", "uid")
            } else if (get(c, "active_id", "") !in list.map { it.id }) {
                setActive(c, list[0].id)
            }
        }
        accountList = list
        return list
    }

    fun active(c: Context): Account? {
        val list = accounts(c)
        val id = get(c, "active_id", "")
        return list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }

    fun token(c: Context): String? = active(c)?.token

    fun setActive(c: Context, id: String) {
        val a = accounts(c).firstOrNull { it.id == id } ?: return
        put(c, "active_id", a.id)
        put(c, "name", a.name)
        put(c, "uid", a.id)
    }

    fun updateToken(c: Context, id: String, token: String) {
        save(c, accounts(c).map { if (it.id == id) Account(it.id, it.name, token) else it })
    }

    fun addAccount(c: Context, token: String, name: String, id: String) {
        val list = accounts(c).filter { it.id != id } + Account(id, name, token)
        save(c, list)
        setActive(c, id)
    }

    fun removeAccount(c: Context, id: String) {
        val wasActive = active(c)?.id == id
        val list = accounts(c).filter { it.id != id }
        drop(c, DiscordOAuth.refreshKey(id))
        save(c, list)
        if (!wasActive) return
        if (list.isNotEmpty()) {
            setActive(c, list[0].id)
        } else {
            drop(c, "active_id", "name", "uid")
        }
    }

    fun apps(c: Context): List<DiscordApp> {
        val raw = get(c, "apps", "")
        if (raw.isEmpty()) {
            val legacy = get(c, "app_id", "").trim()
            if (!Art.validId(legacy)) return emptyList()
            val migrated = listOf(DiscordApp(legacy, ""))
            saveApps(c, migrated)
            put(c, "active_app", legacy)
            return migrated
        }
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).map {
                val o = a.getJSONObject(it)
                DiscordApp(o.getString("id"), o.optString("name", ""))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveApps(c: Context, list: List<DiscordApp>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name)) }
        put(c, "apps", a.toString())
    }

    fun activeApp(c: Context): DiscordApp? {
        val id = get(c, "active_app", "")
        return apps(c).firstOrNull { it.id == id }
    }
}
