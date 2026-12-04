package com.example.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.sol4k.Base58
import org.sol4k.Connection
import org.sol4k.Keypair
import org.sol4k.PublicKey
import org.sol4k.RpcUrl
import org.sol4k.TransactionMessage
import org.sol4k.VersionedTransaction
import org.sol4k.instruction.TransferInstruction
import java.math.BigDecimal
import java.math.RoundingMode

data class WithdrawalQuote(
  val balanceSol: BigDecimal,
  val networkFeeSol: BigDecimal,
  val maxSendableSol: BigDecimal
)

data class WithdrawalResult(
  val signature: String? = null,
  val confirmed: Boolean = false,
  val error: String? = null
)

class SolanaWithdrawalService(
  private val walletStore: LightningWalletStore,
  private val lightningClient: PumpPortalLightningClient
) {
  private val connection by lazy { Connection(RpcUrl.MAINNET) }

  suspend fun verifyAndStorePrivateKey(privateKey: String): Boolean =
    verifyAndStorePrivateKeyDetailed(privateKey).first

  suspend fun verifyAndStorePrivateKeyDetailed(privateKey: String): Pair<Boolean, String?> = withContext(Dispatchers.IO) {
    val result = runCatching {
      val connected = walletStore.publicAddress()?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("Connect trading wallet first before verifying signing key")
      val keypair = keypairFromInput(privateKey)
      require(keypair.publicKey.toString() == connected) {
        "Private key tidak cocok dengan public address trading wallet."
      }
      walletStore.saveWithdrawalPrivateKey(privateKey.trim())
    }
    if (result.isSuccess) true to null else false to (result.exceptionOrNull()?.message ?: "Verifikasi private key gagal.")
  }

  suspend fun quote(): WithdrawalQuote? = withContext(Dispatchers.IO) {
    runCatching {
      val sender = loadSender()
      val balance = connection.getBalance(sender.publicKey)
      val blockhash = connection.getLatestBlockhash()
      val placeholder = TransferInstruction(sender.publicKey, sender.publicKey, 1L)
      val message = TransactionMessage.newMessage(sender.publicKey, blockhash, placeholder)
      val fee = connection.getFeeForMessage(message) ?: 5000L
      val balanceSol = BigDecimal(balance).movePointLeft(9)
      val feeSol = BigDecimal(fee).movePointLeft(9)
      WithdrawalQuote(balanceSol, feeSol, balanceSol.subtract(feeSol).max(BigDecimal.ZERO))
    }.getOrNull()
  }

  suspend fun withdraw(destination: String, amountSol: String): WithdrawalResult = withContext(Dispatchers.IO) {
    var signature: String? = null
    try {
      require(destination.matches(Regex("^[1-9A-HJ-NP-Za-km-z]{32,44}$"))) { "Invalid Solana destination address" }
      val amount = BigDecimal(amountSol.trim())
      require(amount > BigDecimal.ZERO) { "Withdrawal amount must be greater than zero" }
      require(amount.stripTrailingZeros().scale() <= 9) { "Maximum 9 decimal places allowed for SOL" }
      val lamportsDecimal = amount.movePointRight(9).setScale(0, RoundingMode.UNNECESSARY)
      val lamports = lamportsDecimal.longValueExact()
      val sender = loadSender()
      val receiver = PublicKey(destination)
      require(receiver != sender.publicKey) { "Destination cannot be the trading wallet itself" }
      val balance = connection.getBalance(sender.publicKey)
      val blockhash = connection.getLatestBlockhash()
      val instruction = TransferInstruction(sender.publicKey, receiver, lamports)
      val message = TransactionMessage.newMessage(sender.publicKey, blockhash, instruction)
      val fee = connection.getFeeForMessage(message) ?: 5000L
      require(BigDecimal(balance) >= BigDecimal(lamports).add(BigDecimal(fee))) {
        "Insufficient SOL for amount plus network fee"
      }
      val transaction = VersionedTransaction(message)
      transaction.sign(sender)
      signature = connection.sendTransaction(transaction)
      val confirmed = lightningClient.awaitConfirmation(signature, 45000)
      WithdrawalResult(signature = signature, confirmed = confirmed)
    } catch (t: Throwable) {
      WithdrawalResult(signature = signature, error = t.message ?: "Withdrawal failed")
    }
  }

  private fun loadSender(): Keypair {
    val secret = walletStore.withdrawalPrivateKey()
      ?: throw IllegalStateException("Withdrawal signing key has not been verified")
    val keypair = keypairFromInput(secret)
    require(keypair.publicKey.toString() == walletStore.publicAddress()) {
      "Stored signing key no longer matches the connected trading wallet"
    }
    return keypair
  }

  private fun keypairFromInput(value: String): Keypair {
    val decoded = Base58.decode(value.trim())
    val seed = when (decoded.size) {
      32 -> decoded
      64 -> decoded.copyOfRange(0, 32)
      else -> throw IllegalArgumentException("Private key must be a Base58 Solana key (32 or 64 bytes)")
    }
    return Keypair.fromSecretKey(seed)
  }
}
