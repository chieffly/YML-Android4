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
    private val keys: ByteArray by lazy { readOrCreateKeys() }

    @Synchronized
    fun all(): List<LegacyAccount> = read().entries

    @Synchronized
    fun active(): LegacyAccount? = read().let { set -> set.entries.firstOrNull { it.id == set.activeId } }

    @Synchronized
    fun add(account: LegacyAccount) {
        write(AccountList(read().entries.filterNot { it.id == account.id } + account, account.id))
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
        require(MessageDigest.isEqual(mac(payload), encoded.copyOfRange(end, encoded.size)))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, encryptionKey(), IvParameterSpec(payload, 0, 16))
        val plaintext = cipher.doFinal(payload, 16, payload.size - 16).toString(Charsets.UTF_8)
        return Json.decodeFromString(AccountList.serializer(), plaintext).also { loaded = it }
    }

    private fun write(accounts: AccountList) {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey(), IvParameterSpec(LegacyEntropy.bytes(16)))
        val plaintext = Json.encodeToString(AccountList.serializer(), accounts).toByteArray()
        val payload = cipher.iv + cipher.doFinal(plaintext)
        val encoded = Base64.encodeToString(payload + mac(payload), Base64.NO_WRAP)
        check(prefs.edit().putString("accounts", encoded).commit()) { "Не удалось сохранить аккаунты" }
        loaded = accounts
    }

    private fun encryptionKey() = SecretKeySpec(keys.copyOfRange(0, 32), "AES")

    private fun mac(data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(keys.copyOfRange(32, 64), "HmacSHA256"))
        doFinal(data)
    }

    private fun readOrCreateKeys(): ByteArray {
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val wrapped = prefs.getString("wrapped_keys", null)
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        if (wrapped != null) {
            val key = keystore.getKey(ALIAS, null) ?: error("Ключ аккаунтов недоступен")
            cipher.init(Cipher.DECRYPT_MODE, key)
            return cipher.doFinal(Base64.decode(wrapped, Base64.NO_WRAP)).also { require(it.size == 64) }
        }
        check(!prefs.contains("accounts")) { "Ключ аккаунтов недоступен" }
        val publicKey = keystore.getCertificate(ALIAS)?.publicKey ?: run {
            val start = Calendar.getInstance()
            val end = (start.clone() as Calendar).apply { add(Calendar.YEAR, 30) }
            val spec = KeyPairGeneratorSpec.Builder(context)
                .setAlias(ALIAS)
                .setSubject(X500Principal("CN=YML"))
                .setSerialNumber(BigInteger.ONE)
                .setStartDate(start.time)
                .setEndDate(end.time)
                .build()
            KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").run {
                initialize(spec)
                generateKeyPair().public
            }
        }
        val newKeys = LegacyEntropy.bytes(64)
        cipher.init(Cipher.ENCRYPT_MODE, publicKey, LegacyEntropy.random)
        val secret = Base64.encodeToString(cipher.doFinal(newKeys), Base64.NO_WRAP)
        check(prefs.edit().putString("wrapped_keys", secret).commit()) { "Не удалось сохранить ключ аккаунтов" }
        return newKeys
    }

    private companion object {
        const val ALIAS = "yml-legacy-accounts"
    }
}
