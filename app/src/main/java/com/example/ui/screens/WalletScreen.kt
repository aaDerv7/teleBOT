package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

@Composable
fun WalletScreen(
  address: String,
  apiKeySaved: Boolean,
  balanceSol: Double?,
  refreshing: Boolean,
  recipientAddress: String,
  solPriceUsd: Double,
  withdrawalKeySaved: Boolean,
  withdrawalBusy: Boolean,
  withdrawalSignature: String,
  withdrawalConfirmed: Boolean = false,
  withdrawalPendingOnChain: Boolean = false,
  withdrawalError: String,
  withdrawalFeeSol: Double?,
  withdrawalMaxSendableSol: Double?,
  canChangeWallet: Boolean,
  onSave: (String, String) -> Unit,
  onSaveRecipient: (String) -> Unit,
  onVerifyWithdrawalKey: (String) -> Unit,
  onWithdraw: (String) -> Unit,
  onResetWithdrawal: () -> Unit = {},
  onCheckWithdrawalStatus: () -> Unit = {},
  onRefresh: () -> Unit,
  onDisconnect: () -> Unit,
  feedback: (String) -> Unit
) {
  var addressInput by remember(address) { mutableStateOf(address) }
  var keyInput by remember { mutableStateOf("") }
  var recipientInput by remember(recipientAddress) { mutableStateOf(recipientAddress) }
  var editingRecipient by remember(recipientAddress) { mutableStateOf(recipientAddress.isBlank()) }
  var showChangeDialog by remember { mutableStateOf(false) }
  var withdrawalKeyInput by remember { mutableStateOf("") }
  var withdrawalAmount by remember { mutableStateOf("") }
  var confirmWithdrawal by remember { mutableStateOf(false) }
  val clipboard = LocalClipboardManager.current
  val uri = LocalUriHandler.current
  val walletConnected = apiKeySaved && address.isNotBlank()
  val colors = MaterialTheme.colorScheme

  Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 18.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp)
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text("WALLET CENTER", style = MaterialTheme.typography.labelMedium, color = colors.primary, fontWeight = FontWeight.Bold)
      Text("Funds & destinations", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
      Text("Kelola wallet trading dan alamat tujuan profit dalam satu tempat.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }

    Card(
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(22.dp),
      colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant.copy(alpha = 0.55f)),
      border = BorderStroke(1.dp, colors.outlineVariant)
    ) {
      Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
          Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("TRADING WALLET BALANCE", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, fontWeight = FontWeight.Bold)
            Text(balanceSol?.let { String.format(Locale.US, "%.6f SOL", it) } ?: "— SOL", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
            if (balanceSol != null && solPriceUsd > 0.0) {
              Text(String.format(Locale.US, "≈ $%.2f USD", balanceSol * solPriceUsd), style = MaterialTheme.typography.bodySmall, color = colors.primary, fontWeight = FontWeight.Medium)
            }
            Text(if (walletConnected) "PumpPortal Lightning" else "Wallet belum terhubung", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
          }
          Surface(shape = RoundedCornerShape(14.dp), color = colors.primaryContainer) {
            Icon(Icons.Outlined.AccountBalanceWallet, contentDescription = null, modifier = Modifier.padding(12.dp), tint = colors.onPrimaryContainer)
          }
        }
        OutlinedButton(
          onClick = onRefresh,
          enabled = walletConnected && !refreshing,
          modifier = Modifier.fillMaxWidth().testTag("wallet_refresh_button"),
          shape = RoundedCornerShape(12.dp)
        ) {
          if (refreshing) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
          else Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(Modifier.width(8.dp))
          Text(if (refreshing) "Refreshing..." else "Refresh balance")
        }
      }
    }

    WalletSection(title = "DEPOSIT", subtitle = "Top up saldo trading menggunakan jaringan Solana.") {
      Text("Trading wallet address", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
      Text(
        address.ifBlank { "Connect Lightning wallet untuk melihat alamat deposit." },
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis
      )
      if (address.isNotBlank()) {
        OutlinedButton(
          onClick = { clipboard.setText(AnnotatedString(address)); feedback("Deposit address disalin") },
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(12.dp)
        ) {
          Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(17.dp))
          Spacer(Modifier.width(8.dp))
          Text("Copy deposit address")
        }
      }
      Text("Kirim SOL saja melalui Solana network. Periksa alamat sebelum transfer.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }

    WalletSection(
      title = "TRADING CONNECTION",
      subtitle = "Kredensial PumpPortal dipakai Sniper untuk eksekusi trade."
    ) {
      if (walletConnected) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Icon(Icons.Outlined.Lock, contentDescription = null, tint = colors.primary)
          Text("Connection locked", color = colors.primary, fontWeight = FontWeight.SemiBold)
        }
        Text("Public address", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        Text(address, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text("API key tersimpan terenkripsi di Android Keystore dan tidak ditampilkan kembali.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        OutlinedButton(
          onClick = { showChangeDialog = true },
          enabled = canChangeWallet,
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(12.dp)
        ) { Text("Change trading wallet") }
        if (!canChangeWallet) {
          Text("Matikan Engine dan tutup semua posisi aktif sebelum mengganti wallet.", style = MaterialTheme.typography.bodySmall, color = colors.error)
        }
      } else {
        Text("Belum ada wallet yang tersimpan. Buat Lightning wallet, lalu masukkan pasangan address dan API key.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        OutlinedButton(
          onClick = { uri.openUri("https://pumpportal.fun/trading-api/setup/") },
          modifier = Modifier.fillMaxWidth(),
          shape = RoundedCornerShape(12.dp)
        ) { Text("Create PumpPortal Lightning wallet") }
        OutlinedTextField(
          value = addressInput,
          onValueChange = { addressInput = it },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("Wallet public address") },
          singleLine = true,
          shape = RoundedCornerShape(12.dp)
        )
        OutlinedTextField(
          value = keyInput,
          onValueChange = { keyInput = it },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("PumpPortal API key") },
          singleLine = true,
          visualTransformation = PasswordVisualTransformation(),
          shape = RoundedCornerShape(12.dp)
        )
        Button(
          onClick = {
            val cleanAddress = addressInput.trim()
            val cleanKey = keyInput.trim()
            when {
              !isSolanaAddress(cleanAddress) -> feedback("Format public address Solana tidak valid")
              cleanKey.isBlank() -> feedback("Masukkan PumpPortal API key")
              else -> {
                onSave(cleanAddress, cleanKey)
                keyInput = ""
                feedback("Trading wallet tersimpan dan dikunci")
              }
            }
          },
          modifier = Modifier.fillMaxWidth().testTag("wallet_save_button"),
          shape = RoundedCornerShape(12.dp)
        ) { Text("Save & lock wallet") }
      }
    }

    WalletSection(
      title = "SOLANA WITHDRAWAL DESTINATION",
      subtitle = "Alamat penerima SOL tersimpan dan terkunci sampai kamu memilih Change Address. Bisa berupa wallet pribadi atau alamat deposit exchange yang mendukung SOL di jaringan Solana."
    ) {
      if (recipientAddress.isNotBlank() && !editingRecipient) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Icon(Icons.Outlined.Lock, contentDescription = null, tint = colors.primary)
          Text("Destination locked", color = colors.primary, fontWeight = FontWeight.SemiBold)
        }
        Text("Saved recipient address", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        Text(recipientAddress, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedButton(
            onClick = {
              clipboard.setText(AnnotatedString(recipientAddress))
              feedback("Alamat Solana disalin")
            },
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(12.dp)
          ) {
            Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp)); Text("Copy address")
          }
          Button(
            onClick = { recipientInput = recipientAddress; editingRecipient = true },
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(12.dp)
          ) { Text("Change Address") }
        }
      } else {
        Text(
          if (recipientAddress.isBlank()) "Tambahkan alamat penerima SOL." else "Masukkan alamat Solana baru. Setelah disimpan, alamat akan terkunci kembali.",
          style = MaterialTheme.typography.bodySmall,
          color = colors.onSurfaceVariant
        )
        OutlinedTextField(
          value = recipientInput,
          onValueChange = { recipientInput = it },
          modifier = Modifier.fillMaxWidth(),
          placeholder = { Text("Paste Solana recipient address") },
          singleLine = false,
          minLines = 2,
          maxLines = 3,
          shape = RoundedCornerShape(12.dp)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          if (recipientAddress.isNotBlank()) {
            OutlinedButton(
              onClick = { recipientInput = recipientAddress; editingRecipient = false },
              modifier = Modifier.weight(1f),
              shape = RoundedCornerShape(12.dp)
            ) { Text("Cancel") }
          }
          Button(
            onClick = {
              val clean = recipientInput.trim()
              when {
                !isSolanaAddress(clean) -> feedback("Format alamat penerima Solana tidak valid")
                address.isNotBlank() && clean == address.trim() -> feedback("Alamat penerima tidak boleh sama dengan trading wallet")
                else -> {
                  onSaveRecipient(clean)
                  editingRecipient = false
                  feedback("Alamat penerima Solana tersimpan dan dikunci")
                }
              }
            },
            modifier = Modifier.weight(1f).testTag("wallet_recipient_save_button"),
            shape = RoundedCornerShape(12.dp)
          ) { Text("Save address") }
        }
      }
      Surface(
        color = colors.tertiaryContainer.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp)
      ) {
        Text(
          if (withdrawalKeySaved) {
            "Alamat penerima dan signing key siap digunakan untuk manual SOL withdrawal di bawah."
          } else {
            "Alamat penerima Solana tersimpan. Verifikasi private key trading wallet di bagian Manual SOL Withdrawal di bawah untuk mengaktifkan pengiriman."
          },
          modifier = Modifier.padding(12.dp),
          style = MaterialTheme.typography.bodySmall,
          color = colors.onTertiaryContainer
        )
      }
    }


    WalletSection(
      title = "MANUAL SOL WITHDRAWAL",
      subtitle = "Kirim SOL dari trading wallet ke alamat penerima yang sudah dikunci. Tidak ada penarikan otomatis."
    ) {
      if (!walletConnected) {
        Text("Hubungkan trading wallet terlebih dahulu.", color = colors.onSurfaceVariant)
      } else if (!withdrawalKeySaved) {
        Text("Masukkan private key Lightning wallet yang public address-nya sama dengan wallet trading. Kunci diverifikasi lalu disimpan terenkripsi.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        OutlinedTextField(
          value = withdrawalKeyInput,
          onValueChange = {
            withdrawalKeyInput = it
            if (withdrawalError.isNotBlank()) onResetWithdrawal()
          },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("Lightning wallet private key (Base58)") },
          singleLine = true,
          visualTransformation = PasswordVisualTransformation(),
          shape = RoundedCornerShape(12.dp)
        )
        Button(
          onClick = {
            if (withdrawalKeyInput.isBlank()) feedback("Masukkan private key Lightning wallet")
            else {
              onVerifyWithdrawalKey(withdrawalKeyInput.trim())
              withdrawalKeyInput = ""
              feedback("Memverifikasi private key terhadap public address...")
            }
          },
          modifier = Modifier.fillMaxWidth().testTag("wallet_verify_key_button")
        ) { Text("Verify & encrypt signing key") }
        if (withdrawalError.isNotBlank()) {
          Text(withdrawalError, color = colors.error, style = MaterialTheme.typography.bodySmall)
        }
      } else {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Icon(Icons.Outlined.Lock, contentDescription = null, tint = colors.primary)
          Text("Signing key verified & encrypted", color = colors.primary, fontWeight = FontWeight.SemiBold)
        }
        OutlinedTextField(
          value = withdrawalAmount,
          onValueChange = {
            if (it.matches(Regex("^\\d{0,9}(\\.\\d{0,9})?$"))) {
              withdrawalAmount = it
              if (withdrawalSignature.isNotBlank() || withdrawalError.isNotBlank()) {
                onResetWithdrawal()
              }
            }
          },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("Withdrawal amount (SOL)") },
          placeholder = { Text("0.50") },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
          trailingIcon = {
            val maxSol = withdrawalMaxSendableSol
            if (maxSol != null && maxSol > 0.0) {
              TextButton(
                onClick = {
                  withdrawalAmount = BigDecimal.valueOf(maxSol)
                    .setScale(9, RoundingMode.DOWN)
                    .stripTrailingZeros()
                    .toPlainString()
                  if (withdrawalSignature.isNotBlank() || withdrawalError.isNotBlank()) {
                    onResetWithdrawal()
                  }
                },
                modifier = Modifier.testTag("wallet_max_button")
              ) {
                Text("MAX", fontWeight = FontWeight.Bold)
              }
            }
          },
          shape = RoundedCornerShape(12.dp)
        )
        val amountValue = withdrawalAmount.toBigDecimalOrNull()
        val usdValue = amountValue?.multiply(BigDecimal.valueOf(solPriceUsd))
        Text(
          usdValue?.let { String.format(Locale.US, "≈ $%.2f USD", it.toDouble()) } ?: "USD estimate will appear here",
          style = MaterialTheme.typography.bodyMedium,
          color = colors.onSurfaceVariant
        )
        Text(
          withdrawalFeeSol?.let {
            "Estimated network fee: " + String.format(Locale.US, "%.9f SOL", it) +
              " (≈ $" + String.format(Locale.US, "%.4f", it * solPriceUsd) + ")"
          } ?: "Network fee akan diambil dari Solana RPC saat transaksi disiapkan.",
          style = MaterialTheme.typography.bodySmall,
          color = colors.onSurfaceVariant
        )
        val totalDebit = amountValue?.add(BigDecimal.valueOf(withdrawalFeeSol ?: 0.0))
        if (totalDebit != null) {
          Text(
            "Wallet debit estimate: " + String.format(Locale.US, "%.9f SOL", totalDebit.toDouble()) +
              (withdrawalMaxSendableSol?.let { " • Max sendable: " + String.format(Locale.US, "%.6f SOL", it) } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant
          )
        }
        val exceedsMax = amountValue != null && withdrawalMaxSendableSol != null &&
          amountValue > BigDecimal.valueOf(withdrawalMaxSendableSol)
        if (exceedsMax) {
          Text(
            "Nominal melebihi batas maksimal setelah memperhitungkan network fee.",
            color = colors.error,
            style = MaterialTheme.typography.bodySmall
          )
        }
        Button(
          onClick = {
            when {
              recipientAddress.isBlank() -> feedback("Simpan alamat penerima terlebih dahulu")
              address.isNotBlank() && recipientAddress.trim() == address.trim() ->
                feedback("Alamat penerima tidak boleh sama dengan trading wallet")
              amountValue == null || amountValue <= BigDecimal.ZERO -> feedback("Masukkan nominal SOL yang valid")
              amountValue.stripTrailingZeros().scale() > 9 -> feedback("Maksimal 9 angka desimal SOL")
              exceedsMax -> feedback("Nominal melebihi max sendable setelah fee jaringan")
              else -> confirmWithdrawal = true
            }
          },
          enabled = !withdrawalBusy && !withdrawalPendingOnChain && withdrawalSignature.isBlank(),
          modifier = Modifier.fillMaxWidth().testTag("wallet_withdraw_button")
        ) {
          if (withdrawalBusy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
          else if (withdrawalPendingOnChain) Text("Pending confirmation on-chain")
          else Text("Review & withdraw SOL")
        }
        if (withdrawalError.isNotBlank()) Text(withdrawalError, color = colors.error, style = MaterialTheme.typography.bodySmall)
        if (withdrawalSignature.isNotBlank()) {
          Surface(
            color = colors.surfaceVariant.copy(alpha = 0.55f),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, colors.outlineVariant)
          ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
              Text(
                if (withdrawalConfirmed) "Transaction confirmed on-chain" else "Transaction submitted (awaiting finality)",
                style = MaterialTheme.typography.labelMedium,
                color = if (withdrawalConfirmed) colors.primary else colors.tertiary,
                fontWeight = FontWeight.SemiBold
              )
              Text(withdrawalSignature, style = MaterialTheme.typography.bodySmall)
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                  onClick = { clipboard.setText(AnnotatedString(withdrawalSignature)); feedback("Transaction signature copied") },
                  modifier = Modifier.weight(1f),
                  shape = RoundedCornerShape(10.dp)
                ) {
                  Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                  Spacer(Modifier.width(6.dp))
                  Text("Copy sig")
                }
                OutlinedButton(
                  onClick = { uri.openUri("https://solscan.io/tx/$withdrawalSignature") },
                  modifier = Modifier.weight(1f),
                  shape = RoundedCornerShape(10.dp)
                ) {
                  Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                  Spacer(Modifier.width(6.dp))
                  Text("Solscan")
                }
              }
              if (withdrawalPendingOnChain && !withdrawalConfirmed) {
                Button(
                  onClick = onCheckWithdrawalStatus,
                  enabled = !withdrawalBusy,
                  modifier = Modifier.fillMaxWidth().testTag("wallet_check_withdrawal_button"),
                  shape = RoundedCornerShape(10.dp)
                ) {
                  Text(if (withdrawalBusy) "Checking on-chain status..." else "Check on-chain status")
                }
              } else {
                TextButton(
                  onClick = {
                    withdrawalAmount = ""
                    onResetWithdrawal()
                  },
                  modifier = Modifier.fillMaxWidth().testTag("wallet_new_withdrawal_button")
                ) {
                  Text("New withdrawal")
                }
              }
            }
          }
        }
      }
    }

    Text(
      "Private key dimasukkan hanya langsung di aplikasi, bukan lewat chat. Pastikan alamat exchange mendukung SOL via Solana dan tidak memerlukan memo/tag tambahan.",
      style = MaterialTheme.typography.bodySmall,
      color = colors.onSurfaceVariant
    )
  }


  if (confirmWithdrawal) {
    val parsedAmount = withdrawalAmount.toBigDecimalOrNull() ?: BigDecimal.ZERO
    val totalDebitDialog = parsedAmount.add(BigDecimal.valueOf(withdrawalFeeSol ?: 0.0))
    AlertDialog(
      onDismissRequest = { confirmWithdrawal = false },
      title = { Text("Confirm SOL withdrawal") },
      text = {
        Text(
          "Penerima akan mendapat " + withdrawalAmount + " SOL (≈ $" +
            String.format(Locale.US, "%.2f", parsedAmount.toDouble() * solPriceUsd) +
            "). Estimasi fee jaringan: " +
            (withdrawalFeeSol?.let { String.format(Locale.US, "%.9f SOL", it) } ?: "dihitung sebelum kirim") +
            ". Total debit wallet: " + String.format(Locale.US, "%.9f SOL", totalDebitDialog.toDouble()) +
            ".\n\nTujuan:\n" + recipientAddress +
            "\n\nTransaksi dikirim ke Solana mainnet. Pastikan alamat benar."
        )
      },
      confirmButton = { TextButton(onClick = { confirmWithdrawal = false; onWithdraw(withdrawalAmount) }) { Text("Send SOL") } },
      dismissButton = { TextButton(onClick = { confirmWithdrawal = false }) { Text("Cancel") } }
    )
  }

  if (showChangeDialog) {
    AlertDialog(
      onDismissRequest = { showChangeDialog = false },
      title = { Text("Change trading wallet?") },
      text = { Text("Kredensial trading saat ini akan dilepas dari aplikasi. Pastikan Engine OFF dan tidak ada posisi aktif. Alamat penerima Solana tetap tersimpan.") },
      confirmButton = {
        TextButton(onClick = {
          showChangeDialog = false
          if (canChangeWallet) {
            onDisconnect()
            addressInput = ""
            keyInput = ""
            feedback("Trading wallet dilepas. Masukkan koneksi baru.")
          } else {
            feedback("Perubahan dibatalkan: matikan Engine dan tutup posisi live terlebih dahulu.")
          }
        }) { Text("Continue") }
      },
      dismissButton = { TextButton(onClick = { showChangeDialog = false }) { Text("Cancel") } }
    )
  }
}

@Composable
private fun WalletSection(
  title: String,
  subtitle: String,
  content: @Composable ColumnScope.() -> Unit
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(20.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
  ) {
    Column(
      Modifier.fillMaxWidth().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
      Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      content()
    }
  }
}

private fun isSolanaAddress(value: String): Boolean =
  value.matches(Regex("^[1-9A-HJ-NP-Za-km-z]{32,44}$"))
