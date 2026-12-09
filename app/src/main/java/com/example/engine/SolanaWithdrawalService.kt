package com.example.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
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
  val error: String? = null,
  val pendingOnChain: Boolean = false
)

internal interface WithdrawalRpcGateway {
  suspend fun quote(sender: Keypair): WithdrawalQuote
  suspend fun submitTransfer(sender: Keypair, receiver: PublicKey, lamports: Long): String
  suspend fun awaitConfirmationState(signature: String, timeoutMs: Long): TxConfirmationState
  suspend fun getSignatureChainState(signature: String): SignatureChainState
}

internal interface WithdrawalWalletPort {
  fun publicAddress(): String?
  fun withdrawalPrivateKey(): String?
  fun saveWithdrawalPrivateKey(privateKey: String)
  fun savePendingWithdrawal(record: PendingWithdrawalRecord)
  fun updatePendingWithdrawalStatus(status: String)
  fun pendingWithdrawal(): PendingWithdrawalRecord?
  fun clearPendingWithdrawal()
}

private class LightningWalletPort(
  private val store: LightningWalletStore
) : WithdrawalWalletPort {
  override fun publicAddress(): String? = store.publicAddress()
  override fun withdrawalPrivateKey(): String? = store.withdrawalPrivateKey()
  override fun saveWithdrawalPrivateKey(privateKey: String) = store.saveWithdrawalPrivateKey(privateKey)
  override fun savePendingWithdrawal(record: PendingWithdrawalRecord) = store.savePendingWithdrawal(record)
  override fun updatePendingWithdrawalStatus(status: String) = store.updatePendingWithdrawalStatus(status)
  override fun pendingWithdrawal(): PendingWithdrawalRecord? = store.pendingWithdrawal()
  override fun clearPendingWithdrawal() = store.clearPendingWithdrawal()
}

class SolanaWithdrawalService internal constructor(
  private val walletStore: WithdrawalWalletPort,
  private val gateway: WithdrawalRpcGateway
) {
  constructor(
    walletStore: LightningWalletStore,
    lightningClient: PumpPortalLightningClient
  ) : this(
    walletStore = LightningWalletPort(walletStore),
    gateway = DefaultWithdrawalRpcGateway(lightningClient)
  )

  private val withdrawalMutex = Mutex()

  private class DefaultWithdrawalRpcGateway(
    private val lightningClient: PumpPortalLightningClient
  ) : WithdrawalRpcGateway {
    private val connection by lazy { Connection(RpcUrl.MAINNET) }

    override suspend fun quote(sender: Keypair): WithdrawalQuote {
      val balance = connection.getBalance(sender.publicKey)
      val blockhash = connection.getLatestBlockhash()
      val placeholder = TransferInstruction(sender.publicKey, sender.publicKey, 1L)
      val message = TransactionMessage.newMessage(sender.publicKey, blockhash, placeholder)
      val fee = connection.getFeeForMessage(message) ?: 5000L
      val balanceSol = BigDecimal(balance).movePointLeft(9)
      val feeSol = BigDecimal(fee).movePointLeft(9)
      return WithdrawalQuote(balanceSol, feeSol, balanceSol.subtract(feeSol).max(BigDecimal.ZERO))
    }

    override suspend fun submitTransfer(sender: Keypair, receiver: PublicKey, lamports: Long): String {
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
      return connection.sendTransaction(transaction)
    }

    override suspend fun awaitConfirmationState(signature: String, timeoutMs: Long): TxConfirmationState =
      lightningClient.awaitConfirmationState(signature, timeoutMs)

    override suspend fun getSignatureChainState(signature: String): SignatureChainState =
      lightningClient.getSignatureChainState(signature)
  }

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
      gateway.quote(sender)
    }.getOrNull()
  }

  fun pendingWithdrawal(): PendingWithdrawalRecord? = walletStore.pendingWithdrawal()

  suspend fun reconcilePendingWithdrawal(): WithdrawalResult? = withContext(Dispatchers.IO) {
    if (!withdrawalMutex.tryLock()) {
      val pending = walletStore.pendingWithdrawal()
      return@withContext pending?.let {
        WithdrawalResult(
          signature = it.signature,
          confirmed = false,
          pendingOnChain = true,
          error = "Withdrawal operation already in progress."
        )
      }
    }
    try {
      reconcilePendingLocked()
    } finally {
      withdrawalMutex.unlock()
    }
  }

  private suspend fun reconcilePendingLocked(): WithdrawalResult? {
    val pending = walletStore.pendingWithdrawal() ?: return null
    val chainState = runCatching { gateway.getSignatureChainState(pending.signature) }
      .getOrDefault(SignatureChainState.UNKNOWN)
    return when (chainState) {
      SignatureChainState.CONFIRMED -> {
        walletStore.clearPendingWithdrawal()
        WithdrawalResult(signature = pending.signature, confirmed = true, pendingOnChain = false)
      }
      SignatureChainState.FAILED_ON_CHAIN -> {
        walletStore.clearPendingWithdrawal()
        WithdrawalResult(
          signature = pending.signature,
          confirmed = false,
          pendingOnChain = false,
          error = "Previous withdrawal failed on-chain; safe to submit a new withdrawal."
        )
      }
      SignatureChainState.PENDING, SignatureChainState.UNKNOWN -> {
        walletStore.updatePendingWithdrawalStatus(chainState.name)
        WithdrawalResult(
          signature = pending.signature,
          confirmed = false,
          pendingOnChain = true,
          error = "Previous withdrawal ${pending.signature.take(10)}... is still ${chainState.name} on-chain; check status again before retrying."
        )
      }
    }
  }

  suspend fun withdraw(destination: String, amountSol: String): WithdrawalResult = withContext(Dispatchers.IO) {
    if (!withdrawalMutex.tryLock()) {
      return@withContext WithdrawalResult(
        pendingOnChain = walletStore.pendingWithdrawal() != null,
        error = "Withdrawal is already in progress."
      )
    }
    var signature: String? = null
    try {
      val existingPending = walletStore.pendingWithdrawal()
      if (existingPending != null) {
        val checked = reconcilePendingLocked()
        if (checked != null && checked.pendingOnChain) {
          return@withContext checked
        }
        if (checked != null && checked.confirmed) {
          return@withContext WithdrawalResult(
            signature = checked.signature,
            confirmed = true,
            pendingOnChain = false,
            error = "Previous pending withdrawal just confirmed on-chain (${checked.signature?.take(10)}...). Verify balance before sending another withdrawal."
          )
        }
      }

      require(destination.matches(Regex("^[1-9A-HJ-NP-Za-km-z]{32,44}$"))) { "Invalid Solana destination address" }
      val amount = BigDecimal(amountSol.trim())
      require(amount > BigDecimal.ZERO) { "Withdrawal amount must be greater than zero" }
      require(amount.stripTrailingZeros().scale() <= 9) { "Maximum 9 decimal places allowed for SOL" }
      val lamportsDecimal = amount.movePointRight(9).setScale(0, RoundingMode.UNNECESSARY)
      val lamports = lamportsDecimal.longValueExact()
      val sender = loadSender()
      val receiver = PublicKey(destination)
      require(receiver != sender.publicKey) { "Destination cannot be the trading wallet itself" }

      signature = gateway.submitTransfer(sender, receiver, lamports)
      walletStore.savePendingWithdrawal(
        PendingWithdrawalRecord(
          signature = signature,
          destination = destination.trim(),
          amountSol = amountSol.trim(),
          createdAtMillis = System.currentTimeMillis(),
          status = "SUBMITTED"
        )
      )

      when (gateway.awaitConfirmationState(signature, 45_000L)) {
        TxConfirmationState.CONFIRMED -> {
          walletStore.clearPendingWithdrawal()
          WithdrawalResult(signature = signature, confirmed = true, pendingOnChain = false)
        }
        TxConfirmationState.FAILED_ON_CHAIN -> {
          walletStore.clearPendingWithdrawal()
          WithdrawalResult(
            signature = signature,
            confirmed = false,
            pendingOnChain = false,
            error = "Withdrawal failed on-chain; safe to retry."
          )
        }
        TxConfirmationState.TIMEOUT -> {
          walletStore.updatePendingWithdrawalStatus("TIMEOUT_PENDING")
          WithdrawalResult(
            signature = signature,
            confirmed = false,
            pendingOnChain = true,
            error = "Confirmation timed out; transaction saved as pending. Check status before retrying."
          )
        }
      }
    } catch (t: Throwable) {
      val stillPending = signature != null && walletStore.pendingWithdrawal()?.signature == signature
      WithdrawalResult(
        signature = signature,
        confirmed = false,
        pendingOnChain = stillPending,
        error = t.message ?: "Withdrawal failed"
      )
    } finally {
      withdrawalMutex.unlock()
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
