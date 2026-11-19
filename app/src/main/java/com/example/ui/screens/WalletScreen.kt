package com.example.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.util.Locale

@Composable
fun WalletScreen(address: String, apiKeySaved: Boolean, balanceSol: Double?, refreshing: Boolean,
  onSave: (String, String) -> Unit, onRefresh: () -> Unit, onDisconnect: () -> Unit, feedback: (String) -> Unit) {
  var addressInput by remember(address) { mutableStateOf(address) }
  var keyInput by remember { mutableStateOf("") }
  val clipboard = LocalClipboardManager.current
  val uri = LocalUriHandler.current
  Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
    Text("LIGHTNING WALLET", style = MaterialTheme.typography.titleLarge)
    Text("Wallet trading khusus teleBOT. Deposit SOL ke alamat ini untuk mendanai Sniper.")
    Card { Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text("WALLET BALANCE", style = MaterialTheme.typography.labelMedium)
      Text(balanceSol?.let { String.format(Locale.US, "%.6f SOL", it) } ?: "Belum tersambung", style = MaterialTheme.typography.headlineMedium)
      OutlinedButton(onClick = onRefresh, enabled = address.isNotBlank() && !refreshing) {
        if (refreshing) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Icon(Icons.Outlined.Refresh, null)
        Spacer(Modifier.width(6.dp)); Text("Refresh")
      }
    } }
    Card { Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text("DEPOSIT ADDRESS", style = MaterialTheme.typography.labelMedium)
      Text(address.ifBlank { "Belum ada alamat wallet" })
      if (address.isNotBlank()) OutlinedButton(onClick = { clipboard.setText(AnnotatedString(address)); feedback("Alamat wallet disalin") }) {
        Icon(Icons.Outlined.ContentCopy, null); Spacer(Modifier.width(6.dp)); Text("Copy Address")
      }
      Text("Hanya kirim SOL melalui jaringan Solana. Jangan kirim aset dari jaringan lain.", style = MaterialTheme.typography.bodySmall)
    } }
    Card { Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text("PUMPORTAL LIGHTNING", style = MaterialTheme.typography.titleMedium)
      Text(if (apiKeySaved) "API key tersimpan terenkripsi di Android Keystore." else "Buat Lightning wallet dan API key di PumpPortal.")
      OutlinedButton(onClick = { uri.openUri("https://pumpportal.fun/trading-api/setup/") }) { Text("Create Lightning Wallet") }
      OutlinedTextField(addressInput, { addressInput = it }, Modifier.fillMaxWidth(), label = { Text("Wallet public address") }, singleLine = true)
      OutlinedTextField(keyInput, { keyInput = it }, Modifier.fillMaxWidth(), label = { Text("PumpPortal API key") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
      Button(onClick = {
        if (addressInput.isBlank() || keyInput.isBlank()) feedback("Masukkan public address dan API key")
        else { onSave(addressInput.trim(), keyInput.trim()); keyInput = ""; feedback("Lightning wallet tersimpan") }
      }, modifier = Modifier.fillMaxWidth()) { Text("Save Wallet Connection") }
      if (apiKeySaved) OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) { Text("Disconnect Wallet") }
    } }
    Text("Gunakan hot wallet khusus trading dan isi seperlunya. Siapa pun yang memperoleh API key dapat mengirim trade; jangan bagikan API key atau private key.", style = MaterialTheme.typography.bodySmall)
  }
}
