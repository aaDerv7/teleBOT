package com.example.engine

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class PendingWithdrawalRecord(
  val signature: String,
  val destination: String,
  val amountSol: String,
  val createdAtMillis: Long,
  val status: String = "SUBMITTED"
)

class LightningWalletStore(context: Context) {
  private val prefs = context.getSharedPreferences("lightning_wallet", Context.MODE_PRIVATE)
  @Volatile private var cachedJupiterKey: String? = null
  @Volatile private var jupiterKeyLoaded = false
  companion object {
    private const val ALIAS = "telebot_lightning_api_key"
    private const val JUPITER_ALIAS = "telebot_jupiter_api_key"
    private const val RUGCHECK_ALIAS = "telebot_rugcheck_api_key"
    private const val WITHDRAWAL_ALIAS = "telebot_withdrawal_secret"
    private const val KEY_PENDING_WD_SIG = "pending_withdrawal_signature"
    private const val KEY_PENDING_WD_DEST = "pending_withdrawal_destination"
    private const val KEY_PENDING_WD_AMOUNT = "pending_withdrawal_amount"
    private const val KEY_PENDING_WD_TIME = "pending_withdrawal_created_at"
    private const val KEY_PENDING_WD_STATUS = "pending_withdrawal_status"
    private const val IV_SIZE = 12
  }
  @Synchronized fun save(address: String, apiKey: String) {
    require(address.isNotBlank() && apiKey.isNotBlank())
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, secretKey())
    val encrypted = cipher.iv + cipher.doFinal(apiKey.trim().toByteArray(Charsets.UTF_8))
    prefs.edit().putString("address", address.trim()).putString("api_key", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
  }
  @Synchronized fun saveJupiterApiKey(apiKey: String) {
    require(apiKey.isNotBlank())
    val clean = apiKey.trim()
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, secretKey(JUPITER_ALIAS))
    val encrypted = cipher.iv + cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
    prefs.edit().putString("jupiter_api_key", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
    cachedJupiterKey = clean
    jupiterKeyLoaded = true
  }
  @Synchronized fun jupiterApiKey(): String? {
    if (jupiterKeyLoaded) return cachedJupiterKey
    val stored = prefs.getString("jupiter_api_key", null)
    if (stored == null) {
      cachedJupiterKey = null
      jupiterKeyLoaded = true
      return null
    }
    val decrypted = runCatching {
      val bytes = Base64.decode(stored, Base64.NO_WRAP)
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, secretKey(JUPITER_ALIAS), GCMParameterSpec(128, bytes.copyOfRange(0, IV_SIZE)))
      String(cipher.doFinal(bytes.copyOfRange(IV_SIZE, bytes.size)), Charsets.UTF_8)
    }.getOrNull()
    cachedJupiterKey = decrypted
    jupiterKeyLoaded = true
    return decrypted
  }
  fun hasJupiterApiKey(): Boolean = !prefs.getString("jupiter_api_key", null).isNullOrBlank()

  @Synchronized fun saveRugCheckApiKey(apiKey: String) {
    require(apiKey.isNotBlank())
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, secretKey(RUGCHECK_ALIAS))
    val encrypted = cipher.iv + cipher.doFinal(apiKey.trim().toByteArray(Charsets.UTF_8))
    prefs.edit().putString("rugcheck_api_key", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
  }
  @Synchronized fun rugCheckApiKey(): String? {
    val stored = prefs.getString("rugcheck_api_key", null) ?: return null
    return runCatching {
      val bytes = Base64.decode(stored, Base64.NO_WRAP)
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, secretKey(RUGCHECK_ALIAS), GCMParameterSpec(128, bytes.copyOfRange(0, IV_SIZE)))
      String(cipher.doFinal(bytes.copyOfRange(IV_SIZE, bytes.size)), Charsets.UTF_8)
    }.getOrNull()
  }
  fun hasRugCheckApiKey(): Boolean = !prefs.getString("rugcheck_api_key", null).isNullOrBlank()
  @Synchronized fun clearRugCheckApiKey() {
    prefs.edit().remove("rugcheck_api_key").apply()
    runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(RUGCHECK_ALIAS) } }
  }

  @Synchronized fun saveWithdrawalPrivateKey(privateKey: String) {
    require(privateKey.isNotBlank())
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, secretKey(WITHDRAWAL_ALIAS))
    val encrypted = cipher.iv + cipher.doFinal(privateKey.trim().toByteArray(Charsets.UTF_8))
    prefs.edit().putString("withdrawal_secret", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
  }
  @Synchronized fun withdrawalPrivateKey(): String? {
    val stored = prefs.getString("withdrawal_secret", null) ?: return null
    return runCatching {
      val bytes = Base64.decode(stored, Base64.NO_WRAP)
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, secretKey(WITHDRAWAL_ALIAS), GCMParameterSpec(128, bytes.copyOfRange(0, IV_SIZE)))
      String(cipher.doFinal(bytes.copyOfRange(IV_SIZE, bytes.size)), Charsets.UTF_8)
    }.getOrNull()
  }
  fun hasWithdrawalPrivateKey(): Boolean = !prefs.getString("withdrawal_secret", null).isNullOrBlank()

  @Synchronized fun savePendingWithdrawal(record: PendingWithdrawalRecord) {
    require(record.signature.isNotBlank())
    prefs.edit()
      .putString(KEY_PENDING_WD_SIG, record.signature.trim())
      .putString(KEY_PENDING_WD_DEST, record.destination.trim())
      .putString(KEY_PENDING_WD_AMOUNT, record.amountSol.trim())
      .putLong(KEY_PENDING_WD_TIME, record.createdAtMillis)
      .putString(KEY_PENDING_WD_STATUS, record.status)
      .commit()
  }

  @Synchronized fun updatePendingWithdrawalStatus(status: String) {
    if (prefs.getString(KEY_PENDING_WD_SIG, null).isNullOrBlank()) return
    prefs.edit().putString(KEY_PENDING_WD_STATUS, status).commit()
  }

  @Synchronized fun pendingWithdrawal(): PendingWithdrawalRecord? {
    val sig = prefs.getString(KEY_PENDING_WD_SIG, null)?.takeIf { it.isNotBlank() } ?: return null
    return PendingWithdrawalRecord(
      signature = sig,
      destination = prefs.getString(KEY_PENDING_WD_DEST, "").orEmpty(),
      amountSol = prefs.getString(KEY_PENDING_WD_AMOUNT, "").orEmpty(),
      createdAtMillis = prefs.getLong(KEY_PENDING_WD_TIME, 0L),
      status = prefs.getString(KEY_PENDING_WD_STATUS, "SUBMITTED").orEmpty()
    )
  }

  @Synchronized fun clearPendingWithdrawal() {
    prefs.edit()
      .remove(KEY_PENDING_WD_SIG)
      .remove(KEY_PENDING_WD_DEST)
      .remove(KEY_PENDING_WD_AMOUNT)
      .remove(KEY_PENDING_WD_TIME)
      .remove(KEY_PENDING_WD_STATUS)
      .commit()
  }

  @Synchronized fun clearLegacyHeliusCredentials() {
    prefs.edit().remove("helius_api_key").apply()
    runCatching {
      KeyStore.getInstance("AndroidKeyStore").apply {
        load(null)
        deleteEntry("telebot_helius_api_key")
      }
    }
  }

  @Synchronized fun clearLegacyQuickNodeCredentials() {
    prefs.edit().remove("quicknode_endpoint").remove("quicknode_token").apply()
    runCatching {
      KeyStore.getInstance("AndroidKeyStore").apply {
        load(null)
        deleteEntry("telebot_quicknode_token")
      }
    }
  }

  fun publicAddress(): String? = prefs.getString("address", null)
  fun recipientAddress(): String? = prefs.getString("recipient_address", null)
  @Synchronized fun saveRecipientAddress(address: String) {
    require(address.isNotBlank())
    prefs.edit().putString("recipient_address", address.trim()).apply()
  }
  @Synchronized fun apiKey(): String? {
    val stored = prefs.getString("api_key", null) ?: return null
    return runCatching {
      val bytes = Base64.decode(stored, Base64.NO_WRAP)
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes.copyOfRange(0, IV_SIZE)))
      String(cipher.doFinal(bytes.copyOfRange(IV_SIZE, bytes.size)), Charsets.UTF_8)
    }.getOrNull()
  }
  @Synchronized fun clear() {
    prefs.edit()
      .remove("address")
      .remove("api_key")
      .remove("withdrawal_secret")
      .remove(KEY_PENDING_WD_SIG)
      .remove(KEY_PENDING_WD_DEST)
      .remove(KEY_PENDING_WD_AMOUNT)
      .remove(KEY_PENDING_WD_TIME)
      .remove(KEY_PENDING_WD_STATUS)
      .commit()
    runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(ALIAS); deleteEntry(WITHDRAWAL_ALIAS) } }
  }
  private fun secretKey(alias: String = ALIAS): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey)?.let { return it }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
      .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
    return generator.generateKey()
  }
}
