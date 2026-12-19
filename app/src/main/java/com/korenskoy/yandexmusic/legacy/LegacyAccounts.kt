package com.korenskoy.yandexmusic.legacy

import android.content.Context
import android.security.KeyPairGeneratorSpec
import android.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.math.BigInteger
import java.util.Calendar
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal

@Serializable
internal data class LegacyAccount(val id: String, val name: String, val token: String)

@Serializable
private data class AccountList(val entries: List<LegacyAccount> = emptyList(), val activeId: String? = null)

internal class LegacyAccounts(private val context: Context) {
    private val prefs = context.getSharedPreferences("legacy_accounts", Context.MODE_PRIVATE)
    private var loaded: AccountList? = null
    private var loadedKeys: ByteArray? = null

    private data class NewKeys(val alias: String, val wrapped: String, val bytes: ByteArray)

    @Synchronized
    fun all(): List<LegacyAccount> = read().entries

    @Synchronized
    fun active(): LegacyAccount? = read().let { set -> set.entries.firstOrNull { it.id == set.activeId } }

    @Synchronized
    fun add(account: LegacyAccount, recoverUnreadable: Boolean = false) {
        val current = try {
            read()
        } catch (failure: Exception) {
            if (!recoverUnreadable) throw failure
            null
        }
        val accounts = AccountList(current?.entries.orEmpty().filterNot { it.id == account.id } + account, account.id)
        val replacement = if (current == null || !prefs.contains("accounts")) createKeys() else null
        write(accounts, replacement)
    }

    @Synchronized
    fun switch(id: String) {
        val current = read()
        if (current.entries.any { it.id == id }) write(current.copy(activeId = id))
    }

    @Synchronized
    fun remove(id: String) {
        val current = read()
        val remaining = current.entries.filterNot { it.id == id }
        write(AccountList(remaining, if (current.activeId == id) remaining.firstOrNull()?.id else current.activeId))
    }

    private fun read(): AccountList {
        loaded?.let { return it }
        val stored = prefs.getString("accounts", null) ?: return AccountList().also { loaded = it }
        val encoded = Base64.decode(stored, Base64.NO_WRAP)
        require(encoded.size >= 64)
        val end = encoded.size - 32
        val payload = encoded.copyOfRange(0, end)
        val keys = readKeys()
        require(MessageDigest.isEqual(mac(keys, payload), encoded.copyOfRange(end, encoded.size)))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, encryptionKey(keys), IvParameterSpec(payload, 0, 16))
        val plaintext = cipher.doFinal(payload, 16, payload.size - 16).toString(Charsets.UTF_8)
        return Json.decodeFromString(AccountList.serializer(), plaintext).also { loaded = it }
    }

    private fun write(accounts: AccountList, replacement: NewKeys? = null) {
        val keys = replacement?.bytes ?: readKeys()
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey(keys), IvParameterSpec(LegacyEntropy.bytes(16)))
        val plaintext = Json.encodeToString(AccountList.serializer(), accounts).toByteArray()
        val payload = cipher.iv + cipher.doFinal(plaintext)
        val encoded = Base64.encodeToString(payload + mac(keys, payload), Base64.NO_WRAP)
        val previousAlias = if (replacement != null && prefs.contains("wrapped_keys")) {
            runCatching { storedAlias() }.getOrNull()
        } else null
        val editor = prefs.edit().putString("accounts", encoded)
        if (replacement != null) editor.putString("key_alias", replacement.alias).putString("wrapped_keys", replacement.wrapped)
        if (!editor.commit()) {
            loaded = null
            loadedKeys = null
            error("Не удалось сохранить аккаунты")
        }
        loadedKeys = keys
        loaded = accounts
        previousAlias?.let { alias ->
            runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
        }
    }

    private fun encryptionKey(keys: ByteArray) = SecretKeySpec(keys.copyOfRange(0, 32), "AES")

    private fun mac(keys: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(keys.copyOfRange(32, 64), "HmacSHA256"))
        doFinal(data)
    }

    private fun storedAlias() = prefs.getString("key_alias", null) ?: ALIAS

    private fun readKeys(): ByteArray {
        loadedKeys?.let { return it }
        val wrapped = prefs.getString("wrapped_keys", null) ?: error("Ключ аккаунтов недоступен")
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = keystore.getKey(storedAlias(), null) ?: error("Ключ аккаунтов недоступен")
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.DECRYPT_MODE, key)
        return cipher.doFinal(Base64.decode(wrapped, Base64.NO_WRAP)).also {
            require(it.size == 64)
            loadedKeys = it
        }
    }

    private fun createKeys(): NewKeys {
        val suffix = Base64.encodeToString(LegacyEntropy.bytes(16), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val alias = "$ALIAS-$suffix"
        val start = Calendar.getInstance()
        val end = (start.clone() as Calendar).apply { add(Calendar.YEAR, 30) }
        val spec = KeyPairGeneratorSpec.Builder(context)
            .setAlias(alias)
            .setSubject(X500Principal("CN=YML"))
            .setSerialNumber(BigInteger.ONE)
            .setStartDate(start.time)
            .setEndDate(end.time)
            .build()
        val publicKey = KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").run {
            initialize(spec)
            generateKeyPair().public
        }
        val newKeys = LegacyEntropy.bytes(64)
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey, LegacyEntropy.random)
        val secret = Base64.encodeToString(cipher.doFinal(newKeys), Base64.NO_WRAP)
        return NewKeys(alias, secret, newKeys)
    }

    private companion object {
        const val ALIAS = "yml-legacy-accounts"
    }
}
