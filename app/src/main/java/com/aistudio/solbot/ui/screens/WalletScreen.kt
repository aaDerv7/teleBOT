package com.aistudio.solbot.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aistudio.solbot.model.WalletUiState
import com.aistudio.solbot.ui.components.TerminalCard
import com.aistudio.solbot.ui.theme.TerminalPalette

@Composable
fun WalletScreen(
    walletUi: WalletUiState,
    solPriceUsd: Double,
    onSaveWallet: (publicAddress: String, apiKey: String) -> Unit,
    onClearWallet: () -> Unit,
    onRefreshBalance: () -> Unit,
    onSaveWithdrawal: (privateKeyBase58: String, recipientAddress: String) -> Unit,
    onQuoteWithdrawal: () -> Unit,
    onSubmitWithdrawal: (recipientAddress: String, amountSol: Double, sendMax: Boolean) -> Unit
) {
    var pubAddress by remember(walletUi.publicAddress) { mutableStateOf(walletUi.publicAddress) }
    var pumpKey by remember { mutableStateOf("") }
    var privKey by remember { mutableStateOf("") }
    var recipient by remember(walletUi.recipientAddress) { mutableStateOf(walletUi.recipientAddress) }
    var withdrawAmt by remember { mutableStateOf("0.1") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(TerminalPalette.Background)
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "PUMPPORTAL LIGHTNING WALLET",
                fontFamily = FontFamily.Monospace,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = TerminalPalette.TextPrimary
            )
        }

        item {
            TerminalCard {
                Text(
                    text = "LIVE WALLET BALANCE",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = TerminalPalette.TextMuted
                )
                Spacer(modifier = Modifier.height(4.dp))
                val sol = walletUi.balanceSol ?: 0.0
                Text(
                    text = "${"%.4f".format(sol)} SOL",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalPalette.ProfitGreen
                )
                Text(
                    text = "≈ $${"%.2f".format(sol * solPriceUsd)} USD • API Key ${if (walletUi.apiKeySaved) "SAVED" else "NOT SET"}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = TerminalPalette.TextSecondary
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onRefreshBalance,
                        enabled = !walletUi.isRefreshing,
                        border = BorderStroke(1.dp, TerminalPalette.BorderStrong),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = if (walletUi.isRefreshing) "SYNCING..." else "SYNC BALANCE",
                            fontFamily = FontFamily.Monospace,
                            color = TerminalPalette.CyanAccent
                        )
                    }
                    OutlinedButton(
                        onClick = onClearWallet,
                        border = BorderStroke(1.dp, TerminalPalette.BorderStrong)
                    ) {
                        Text(
                            text = "WIPE",
                            fontFamily = FontFamily.Monospace,
                            color = TerminalPalette.DangerRed
                        )
                    }
                }
            }
        }

        item {
            TerminalCard {
                Text(
                    text = "PUMPPORTAL LIGHTNING CREDENTIALS",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalPalette.CyanAccent
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = pubAddress,
                    onValueChange = { pubAddress = it },
                    label = { Text("Solana Public Wallet Address") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = pumpKey,
                    onValueChange = { pumpKey = it },
                    label = { Text(if (walletUi.apiKeySaved) "PumpPortal Lightning API Key (Saved)" else "PumpPortal Lightning API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = { onSaveWallet(pubAddress, pumpKey) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TerminalPalette.ProfitGreen,
                        contentColor = TerminalPalette.Background
                    )
                ) {
                    Text("SAVE WALLET & API KEY", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                }
            }
        }

        item {
            TerminalCard {
                Text(
                    text = "DIRECT SOL WITHDRAWAL (ON-DEVICE ED25519)",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TerminalPalette.LavenderAccent
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = privKey,
                    onValueChange = { privKey = it },
                    label = { Text(if (walletUi.withdrawalKeySaved) "Base58 Private Key (Saved)" else "Base58 Private Key (32 or 64 bytes)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = recipient,
                    onValueChange = { recipient = it },
                    label = { Text("Destination Solana Address") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { onSaveWithdrawal(privKey, recipient) },
                        border = BorderStroke(1.dp, TerminalPalette.BorderStrong),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("SAVE KEY", fontFamily = FontFamily.Monospace, color = TerminalPalette.TextPrimary)
                    }
                    OutlinedButton(
                        onClick = onQuoteWithdrawal,
                        border = BorderStroke(1.dp, TerminalPalette.BorderStrong)
                    ) {
                        Text("QUOTE FEE", fontFamily = FontFamily.Monospace, color = TerminalPalette.CyanAccent)
                    }
                }

                if (walletUi.withdrawalMaxSendableSol != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Est. fee ${"%.6f".format(walletUi.withdrawalFeeSol ?: 0.000005)} SOL • Max sendable ${"%.6f".format(walletUi.withdrawalMaxSendableSol)} SOL",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = TerminalPalette.TextSecondary
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = withdrawAmt,
                    onValueChange = { withdrawAmt = it },
                    label = { Text("Amount SOL") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val amt = withdrawAmt.toDoubleOrNull() ?: 0.0
                            onSubmitWithdrawal(recipient, amt, false)
                        },
                        enabled = !walletUi.withdrawalBusy,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TerminalPalette.CyanAccent,
                            contentColor = TerminalPalette.Background
                        )
                    ) {
                        Text(
                            text = if (walletUi.withdrawalBusy) "SENDING..." else "SEND SOL",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    OutlinedButton(
                        onClick = { onSubmitWithdrawal(recipient, 0.0, true) },
                        enabled = !walletUi.withdrawalBusy,
                        border = BorderStroke(1.dp, TerminalPalette.BorderStrong)
                    ) {
                        Text("SEND MAX", fontFamily = FontFamily.Monospace, color = TerminalPalette.WarnAmber)
                    }
                }

                if (walletUi.withdrawalError.isNotBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = walletUi.withdrawalError,
                        fontSize = 12.sp,
                        color = TerminalPalette.DangerRed
                    )
                }
                if (walletUi.withdrawalSignature.isNotBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Tx Confirmed: ${walletUi.withdrawalSignature}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = TerminalPalette.ProfitGreen
                    )
                }
            }
        }

        item { Spacer(modifier = Modifier.height(14.dp)) }
    }
}
