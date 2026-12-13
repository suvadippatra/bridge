package com.omni.bridge.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Tink-backed encrypted [SharedPreferences] implementation using [AndroidKeysetManager]
 * and `AES256_GCM` AEAD (`minSdk >= 26`).
 *
 * - Automatically migrates plaintext entries from [legacyPlaintextPrefsName] on first
 *   initialization/read and immediately wipes the legacy plaintext store.
 * - Handles Android 8-10 OEM Keystore corruption by resetting only the corrupted store
 *   and exposing [keyResetNotice] so the UI can prompt the user to re-pair.
 */
class TinkEncryptedPrefs(
    context: Context,
    private val prefsName: String,
    private val legacyPlaintextPrefsName: String? = null,
    private val masterKeyAlias: String = "${prefsName}_master_key",
    private val keysetPrefName: String = "${prefsName}_keyset"
) : SharedPreferences {

    private val appContext: Context = context.applicationContext
    private val encryptedPrefs: SharedPreferences =
        appContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()
    private val lock = Any()

    @Volatile
    private var aead: Aead? = null

    @Volatile
    var keyResetNotice: Boolean = false
        private set

    init {
        ensureInitializedAndMigrated()
    }

    fun clearKeyResetNotice() {
        keyResetNotice = false
    }

    private fun ensureInitializedAndMigrated(): Aead? {
        aead?.let { return it }
        synchronized(lock) {
            aead?.let { return it }
            AeadConfig.register()
            val initialized = initAeadWithRecovery()
            aead = initialized
            if (initialized != null) {
                migrateLegacyPlaintextIfNeeded(initialized)
            }
            return initialized
        }
    }

    private fun initAeadWithRecovery(): Aead? {
        return try {
            buildAndroidKeysetAead()
        } catch (firstError: Exception) {
            Log.e(TAG, "Tink Keystore initialization failed for $prefsName; resetting corrupted store", firstError)
            resetCorruptedStore()
            keyResetNotice = true
            try {
                buildAndroidKeysetAead()
            } catch (secondError: Exception) {
                Log.e(TAG, "Tink Keystore re-init failed after reset; falling back to app-private keyset", secondError)
                runCatching { buildFallbackSoftwareKeysetAead() }.getOrNull()
            }
        }
    }

    private fun buildAndroidKeysetAead(): Aead {
        val handle = AndroidKeysetManager.Builder()
            .withSharedPref(appContext, keysetPrefName, keysetPrefName)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .withMasterKeyUri("android-keystore://$masterKeyAlias")
            .build()
            .keysetHandle
        return handle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    private fun buildFallbackSoftwareKeysetAead(): Aead {
        val handle = AndroidKeysetManager.Builder()
            .withSharedPref(appContext, keysetPrefName, keysetPrefName)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
            .build()
            .keysetHandle
        return handle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    private fun resetCorruptedStore() {
        runCatching {
            encryptedPrefs.edit().clear().commit()
        }
        runCatching {
            appContext.getSharedPreferences(keysetPrefName, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(masterKeyAlias)) {
                ks.deleteEntry(masterKeyAlias)
            }
        }
    }

    private fun migrateLegacyPlaintextIfNeeded(activeAead: Aead) {
        val legacyName = legacyPlaintextPrefsName ?: return
        val legacyPrefs = appContext.getSharedPreferences(legacyName, Context.MODE_PRIVATE)
        val legacyEntries = legacyPrefs.all
        if (legacyEntries.isEmpty()) return

        val editor = encryptedPrefs.edit()
        val keyIndex = readKeyIndex(activeAead)
        var migratedCount = 0
        for ((key, value) in legacyEntries) {
            if (key.isNullOrEmpty() || value == null) continue
            val encrypted = when (value) {
                is String -> encryptTypedValue(activeAead, key, TYPE_STRING, value)
                is Set<*> -> {
                    val strSet = value.filterIsInstance<String>()
                    encryptTypedValue(activeAead, key, TYPE_STRING_SET, JSONArray(strSet))
                }
                is Int -> encryptTypedValue(activeAead, key, TYPE_INT, value)
                is Long -> encryptTypedValue(activeAead, key, TYPE_LONG, value)
                is Float -> encryptTypedValue(activeAead, key, TYPE_FLOAT, value.toDouble())
                is Boolean -> encryptTypedValue(activeAead, key, TYPE_BOOLEAN, value)
                else -> null
            }
            if (encrypted != null) {
                editor.putString(storageKey(key), encrypted)
                keyIndex.add(key)
                migratedCount++
            }
        }
        if (keyIndex.isNotEmpty()) {
            writeKeyIndex(activeAead, editor, keyIndex)
        }

        if (editor.commit()) {
            legacyPrefs.edit().clear().commit()
            runCatching { appContext.deleteSharedPreferences(legacyName) }
            Log.i(TAG, "Migrated $migratedCount entries from legacy $legacyName to $prefsName and wiped plaintext store")
        } else {
            Log.w(TAG, "Failed to commit migrated entries from $legacyName; leaving legacy store intact")
        }
    }

    override fun getAll(): MutableMap<String, Any?> {
        val activeAead = ensureInitializedAndMigrated() ?: return mutableMapOf()
        val result = LinkedHashMap<String, Any?>()
        val indexedKeys = synchronized(lock) { readKeyIndex(activeAead) }
        for (origKey in indexedKeys) {
            val payload = readPayloadWithAead(activeAead, origKey) ?: continue
            val parsed: Any? = when (payload.optString(FIELD_TYPE)) {
                TYPE_STRING -> payload.optString(FIELD_VALUE)
                TYPE_STRING_SET -> {
                    val arr = payload.optJSONArray(FIELD_VALUE)
                    if (arr != null) {
                        MutableList(arr.length()) { idx -> arr.optString(idx) }.toMutableSet()
                    } else {
                        null
                    }
                }
                TYPE_INT -> payload.optInt(FIELD_VALUE)
                TYPE_LONG -> payload.optLong(FIELD_VALUE)
                TYPE_FLOAT -> payload.optDouble(FIELD_VALUE).toFloat()
                TYPE_BOOLEAN -> payload.optBoolean(FIELD_VALUE)
                else -> null
            }
            if (parsed != null) {
                result[origKey] = parsed
            }
        }
        return result
    }

    override fun getString(key: String?, defValue: String?): String? {
        if (key == null) return defValue
        val payload = readPayload(key) ?: return defValue
        return if (payload.optString(FIELD_TYPE) == TYPE_STRING) {
            payload.optString(FIELD_VALUE, defValue ?: "")
        } else {
            defValue
        }
    }

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
        if (key == null) return defValues
        val payload = readPayload(key) ?: return defValues
        if (payload.optString(FIELD_TYPE) != TYPE_STRING_SET) return defValues
        val arr = payload.optJSONArray(FIELD_VALUE) ?: return defValues
        val out = LinkedHashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            out.add(arr.optString(i))
        }
        return out
    }

    override fun getInt(key: String?, defValue: Int): Int {
        if (key == null) return defValue
        val payload = readPayload(key) ?: return defValue
        return if (payload.optString(FIELD_TYPE) == TYPE_INT) {
            payload.optInt(FIELD_VALUE, defValue)
        } else {
            defValue
        }
    }

    override fun getLong(key: String?, defValue: Long): Long {
        if (key == null) return defValue
        val payload = readPayload(key) ?: return defValue
        return if (payload.optString(FIELD_TYPE) == TYPE_LONG) {
            payload.optLong(FIELD_VALUE, defValue)
        } else {
            defValue
        }
    }

    override fun getFloat(key: String?, defValue: Float): Float {
        if (key == null) return defValue
        val payload = readPayload(key) ?: return defValue
        return if (payload.optString(FIELD_TYPE) == TYPE_FLOAT) {
            payload.optDouble(FIELD_VALUE, defValue.toDouble()).toFloat()
        } else {
            defValue
        }
    }

    override fun getBoolean(key: String?, defValue: Boolean): Boolean {
        if (key == null) return defValue
        val payload = readPayload(key) ?: return defValue
        return if (payload.optString(FIELD_TYPE) == TYPE_BOOLEAN) {
            payload.optBoolean(FIELD_VALUE, defValue)
        } else {
            defValue
        }
    }

    override fun contains(key: String?): Boolean {
        if (key == null) return false
        ensureInitializedAndMigrated()
        return encryptedPrefs.contains(storageKey(key))
    }

    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
        if (listener != null) listeners.add(listener)
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
        if (listener != null) listeners.remove(listener)
    }

    private fun readPayload(key: String): JSONObject? {
        val activeAead = ensureInitializedAndMigrated() ?: return null
        return readPayloadWithAead(activeAead, key)
    }

    private fun readPayloadWithAead(activeAead: Aead, key: String): JSONObject? {
        val encoded = encryptedPrefs.getString(storageKey(key), null) ?: return null
        return try {
            val cipherBytes = Base64.decode(encoded, Base64.NO_WRAP)
            val plainBytes = activeAead.decrypt(cipherBytes, key.toByteArray(Charsets.UTF_8))
            JSONObject(String(plainBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decrypt preference entry in $prefsName", e)
            null
        }
    }

    private fun readKeyIndex(activeAead: Aead): LinkedHashSet<String> {
        val out = LinkedHashSet<String>()
        val encoded = encryptedPrefs.getString(KEY_INDEX_STORAGE_KEY, null) ?: return out
        runCatching {
            val cipherBytes = Base64.decode(encoded, Base64.NO_WRAP)
            val plainBytes = activeAead.decrypt(cipherBytes, KEY_INDEX_AAD)
            val arr = JSONArray(String(plainBytes, Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "")
                if (item.isNotEmpty()) out.add(item)
            }
        }.onFailure { e ->
            Log.w(TAG, "Failed to decrypt key index in $prefsName", e)
        }
        return out
    }

    private fun writeKeyIndex(activeAead: Aead, editor: SharedPreferences.Editor, keys: Set<String>) {
        if (keys.isEmpty()) {
            editor.remove(KEY_INDEX_STORAGE_KEY)
            return
        }
        val arr = JSONArray()
        for (k in keys) arr.put(k)
        val cipherBytes = activeAead.encrypt(arr.toString().toByteArray(Charsets.UTF_8), KEY_INDEX_AAD)
        editor.putString(KEY_INDEX_STORAGE_KEY, Base64.encodeToString(cipherBytes, Base64.NO_WRAP))
    }

    private fun encryptTypedValue(activeAead: Aead, key: String, type: String, value: Any): String {
        val json = JSONObject()
            .put(FIELD_KEY, key)
            .put(FIELD_TYPE, type)
            .put(FIELD_VALUE, value)
        val cipherBytes = activeAead.encrypt(
            json.toString().toByteArray(Charsets.UTF_8),
            key.toByteArray(Charsets.UTF_8)
        )
        return Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
    }

    private inner class Editor : SharedPreferences.Editor {
        private val pendingWrites = LinkedHashMap<String, Pair<String, Any>?>()
        private var clearRequested = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
            if (key != null) {
                pendingWrites[key] = value?.let { TYPE_STRING to it }
            }
            return this
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
            if (key != null) {
                pendingWrites[key] = values?.let { TYPE_STRING_SET to JSONArray(it.toList()) }
            }
            return this
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
            if (key != null) {
                pendingWrites[key] = TYPE_INT to value
            }
            return this
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
            if (key != null) {
                pendingWrites[key] = TYPE_LONG to value
            }
            return this
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
            if (key != null) {
                pendingWrites[key] = TYPE_FLOAT to value.toDouble()
            }
            return this
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
            if (key != null) {
                pendingWrites[key] = TYPE_BOOLEAN to value
            }
            return this
        }

        override fun remove(key: String?): SharedPreferences.Editor {
            if (key != null) {
                pendingWrites[key] = null
            }
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            clearRequested = true
            return this
        }

        override fun commit(): Boolean {
            val changedKeys = applyPendingToDelegate(commitSync = true)
            notifyListeners(changedKeys)
            return changedKeys != null
        }

        override fun apply() {
            val changedKeys = applyPendingToDelegate(commitSync = false)
            notifyListeners(changedKeys)
        }

        private fun applyPendingToDelegate(commitSync: Boolean): List<String>? {
            val activeAead = ensureInitializedAndMigrated() ?: return null
            return synchronized(lock) {
                val delegateEditor = encryptedPrefs.edit()
                val keyIndex = if (clearRequested) {
                    delegateEditor.clear()
                    LinkedHashSet()
                } else {
                    readKeyIndex(activeAead)
                }
                val changed = ArrayList<String>(pendingWrites.size)
                for ((key, entry) in pendingWrites) {
                    val hashedKey = storageKey(key)
                    if (entry == null) {
                        delegateEditor.remove(hashedKey)
                        keyIndex.remove(key)
                    } else {
                        val encrypted = encryptTypedValue(activeAead, key, entry.first, entry.second)
                        delegateEditor.putString(hashedKey, encrypted)
                        keyIndex.add(key)
                    }
                    changed.add(key)
                }
                writeKeyIndex(activeAead, delegateEditor, keyIndex)
                if (commitSync) {
                    if (delegateEditor.commit()) changed else null
                } else {
                    delegateEditor.apply()
                    changed
                }
            }
        }

        private fun notifyListeners(changedKeys: List<String>?) {
            if (changedKeys.isNullOrEmpty() || listeners.isEmpty()) return
            for (key in changedKeys) {
                for (listener in listeners) {
                    listener.onSharedPreferenceChanged(this@TinkEncryptedPrefs, key)
                }
            }
        }
    }

    companion object {
        private const val TAG = "TinkEncryptedPrefs"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_INDEX_STORAGE_KEY = "__tink_encrypted_key_index__"
        private val KEY_INDEX_AAD = "__tink_encrypted_key_index_aad__".toByteArray(Charsets.UTF_8)

        private const val FIELD_KEY = "k"
        private const val FIELD_TYPE = "t"
        private const val FIELD_VALUE = "v"

        private const val TYPE_STRING = "s"
        private const val TYPE_STRING_SET = "ss"
        private const val TYPE_INT = "i"
        private const val TYPE_LONG = "l"
        private const val TYPE_FLOAT = "f"
        private const val TYPE_BOOLEAN = "b"

        private fun storageKey(key: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
