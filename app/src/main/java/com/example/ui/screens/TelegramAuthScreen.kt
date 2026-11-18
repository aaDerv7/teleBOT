package com.example.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.domain.model.AgentConfig
import com.example.domain.model.TelegramAuthState
import com.example.telegram.TelegramClientManager
import com.example.ui.components.TerminalCard
import com.example.ui.theme.LossRed
import com.example.ui.theme.LossRedMuted
import com.example.ui.theme.ProfitGreen
import com.example.ui.theme.ProfitGreenMuted
import com.example.ui.theme.TerminalBackground
import com.example.ui.theme.TerminalBorder
import com.example.ui.theme.TerminalSurfaceElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.theme.WarningAmber
import com.example.ui.theme.WarningAmberMuted

@Composable
fun TelegramAuthScreen(
  config: AgentConfig,
  authState: TelegramAuthState,
  resolvedBots: Map<String, Long>,
  isServiceRunning: Boolean,
  onInitializeTdlib: (String, String, String) -> Unit,
  onSubmitPhone: (String) -> Unit,
  onSubmitCode: (String) -> Unit,
  onSubmitPassword: (String) -> Unit,
  onLogout: () -> Unit,
  onToggleService: () -> Unit,
  onShowFeedback: (String) -> Unit,
  modifier: Modifier = Modifier
) {
  val context = LocalContext.current

  var apiIdInput by remember { mutableStateOf(if (config.apiId > 0) config.apiId.toString() else "") }
  var apiHashInput by remember { mutableStateOf(config.apiHash) }
  var phoneInput by remember { mutableStateOf(config.phoneNumber) }
  var otpCodeInput by remember { mutableStateOf("") }
  var passwordInput by remember { mutableStateOf("") }
  var requestOtpAfterInit by remember { mutableStateOf(false) }

  LaunchedEffect(authState, requestOtpAfterInit) {
    if (requestOtpAfterInit && authState is TelegramAuthState.WaitPhoneNumber) {
      requestOtpAfterInit = false
      onSubmitPhone(phoneInput)
    }
  }

  LaunchedEffect(config.apiId, config.apiHash, config.phoneNumber) {
    if (apiIdInput.isBlank() && config.apiId > 0) apiIdInput = config.apiId.toString()
    if (apiHashInput.isBlank() && config.apiHash.isNotBlank()) apiHashInput = config.apiHash
    if (phoneInput.isBlank() && config.phoneNumber.isNotBlank()) phoneInput = config.phoneNumber
  }

  var hasNotificationPermission by remember {
    mutableStateOf(
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
          PackageManager.PERMISSION_GRANTED
      } else {
        true
      }
    )
  }

  val notificationLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestPermission()
  ) { granted ->
    hasNotificationPermission = granted
    if (granted) {
      onShowFeedback("Notification permission granted")
    }
  }

  val powerManager = remember { context.getSystemService(PowerManager::class.java) }
  val isIgnoringBatteryOpt = remember(authState, isServiceRunning) {
    powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
  }

  Box(
    modifier = modifier
      .fillMaxSize()
      .background(TerminalBackground),
    contentAlignment = Alignment.TopCenter
  ) {
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .widthIn(max = 600.dp),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      item {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = stringResource(R.string.telegram_auth_title),
            style = MaterialTheme.typography.headlineMedium,
            color = TextPrimary
          )
          Text(
            text = stringResource(R.string.telegram_auth_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = TextSecondary
          )
        }
      }

      // Live TDLib Status Card
      item {
        val (statusText, statusColor, statusBg) = when (authState) {
          is TelegramAuthState.Ready -> Triple("CONNECTED • READY", ProfitGreen, ProfitGreenMuted)
          is TelegramAuthState.Initializing -> Triple("INITIALIZING TDLIB", WarningAmber, WarningAmberMuted)
          is TelegramAuthState.WaitingTdlibParameters -> Triple("AWAITING API PARAMS", WarningAmber, WarningAmberMuted)
          is TelegramAuthState.WaitPhoneNumber -> Triple("AWAITING PHONE NUMBER", WarningAmber, WarningAmberMuted)
          is TelegramAuthState.WaitCode -> Triple("AWAITING OTP CODE", WarningAmber, WarningAmberMuted)
          is TelegramAuthState.WaitPassword -> Triple("AWAITING 2FA PASSWORD", WarningAmber, WarningAmberMuted)
          is TelegramAuthState.Error -> Triple("ERROR: ${authState.message}", LossRed, LossRedMuted)
          is TelegramAuthState.Disconnected -> Triple("DISCONNECTED", TextMuted, TerminalSurfaceElevated)
        }

        TerminalCard {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(
                text = "TDLib Session Status",
                style = MaterialTheme.typography.titleMedium,
                color = TextPrimary
              )
              Surface(
                shape = RoundedCornerShape(10.dp),
                color = statusBg
              ) {
                Row(
                  modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                  verticalAlignment = Alignment.CenterVertically
                ) {
                  Box(
                    modifier = Modifier
                      .size(6.dp)
                      .clip(CircleShape)
                      .background(statusColor)
                  )
                  Spacer(modifier = Modifier.width(6.dp))
                  Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor
                  )
                }
              }
            }

            // Bot resolution status list
            val targetBots = remember(config.sourceBotUsername) {
              (listOf(config.sourceBotUsername) + TelegramClientManager.CORE_BOTS).distinct()
            }
            targetBots.forEach { bot ->
              val resolvedId = resolvedBots[bot.lowercase()]
              Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
              ) {
                Text(
                  text = bot,
                  style = MaterialTheme.typography.bodySmall,
                  color = TextSecondary
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                  if (resolvedId != null) {
                    Icon(
                      imageVector = Icons.Rounded.CheckCircle,
                      contentDescription = "Resolved",
                      tint = ProfitGreen,
                      modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                      text = "chat $resolvedId",
                      style = MaterialTheme.typography.labelSmall,
                      color = ProfitGreen
                    )
                  } else {
                    Text(
                      text = "unresolved",
                      style = MaterialTheme.typography.labelSmall,
                      color = TextMuted
                    )
                  }
                }
              }
            }
          }
        }
      }

      // TDLib Credentials & Auth State Machine Card
      item {
        TerminalCard {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            Text(
              text = "Session Credentials",
              style = MaterialTheme.typography.titleMedium,
              color = TextPrimary
            )

            OutlinedTextField(
              value = apiIdInput,
              onValueChange = { input ->
                if (input.isEmpty() || input.all { it.isDigit() }) apiIdInput = input
              },
              label = { Text(stringResource(R.string.telegram_api_id_label)) },
              singleLine = true,
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
              textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
              colors = terminalTextFieldColors(),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier
                .fillMaxWidth()
                .testTag("telegram_api_id_input")
            )

            OutlinedTextField(
              value = apiHashInput,
              onValueChange = { apiHashInput = it },
              label = { Text(stringResource(R.string.telegram_api_hash_label)) },
              singleLine = true,
              textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
              colors = terminalTextFieldColors(),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier
                .fillMaxWidth()
                .testTag("telegram_api_hash_input")
            )

            OutlinedTextField(
              value = phoneInput,
              onValueChange = { phoneInput = it },
              label = { Text(stringResource(R.string.telegram_phone_label)) },
              singleLine = true,
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
              textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
              colors = terminalTextFieldColors(),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier
                .fillMaxWidth()
                .testTag("telegram_phone_input")
            )

            Text(
              text = "OTP Verification",
              style = MaterialTheme.typography.titleSmall,
              color = TextPrimary
            )
            if (authState !is TelegramAuthState.WaitCode) {
              Text(
                text = "Enter your phone number and tap GET OTP. The code field appears here when Telegram sends the login code.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
              )
            }

            if (authState is TelegramAuthState.WaitCode) OutlinedTextField(
              value = otpCodeInput,
              onValueChange = { otpCodeInput = it },
              label = { Text(stringResource(R.string.telegram_code_label)) },
              singleLine = true,
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
              textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
              colors = terminalTextFieldColors(),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier
                .fillMaxWidth()
                .testTag("telegram_otp_input")
            )

            if (authState is TelegramAuthState.WaitPassword) OutlinedTextField(
              value = passwordInput,
              onValueChange = { passwordInput = it },
              label = { Text(stringResource(R.string.telegram_password_label)) },
              singleLine = true,
              visualTransformation = PasswordVisualTransformation(),
              textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
              colors = terminalTextFieldColors(),
              shape = RoundedCornerShape(10.dp),
              modifier = Modifier
                .fillMaxWidth()
                .testTag("telegram_password_input")
            )

            // Keep the OTP action visible while TDLib initializes. If the client
            // is not ready yet, queue the phone submission for WaitPhoneNumber.
            when (authState) {
              is TelegramAuthState.WaitCode -> {
                Button(
                  onClick = { onSubmitCode(otpCodeInput) },
                  modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("telegram_verify_code_btn"),
                  shape = RoundedCornerShape(10.dp),
                  colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = TerminalBackground)
                ) {
                  Text("Verify OTP")
                }
              }
              is TelegramAuthState.WaitPassword -> {
                Button(
                  onClick = { onSubmitPassword(passwordInput) },
                  modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("telegram_verify_password_btn"),
                  shape = RoundedCornerShape(10.dp),
                  colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = TerminalBackground)
                ) {
                  Text(stringResource(R.string.telegram_verify_password_btn))
                }
              }
              is TelegramAuthState.Ready -> {
                OutlinedButton(
                  onClick = onLogout,
                  modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("telegram_logout_btn"),
                  shape = RoundedCornerShape(10.dp),
                  border = BorderStroke(1.dp, LossRed.copy(alpha = 0.5f)),
                  colors = ButtonDefaults.outlinedButtonColors(contentColor = LossRed)
                ) {
                  Text(stringResource(R.string.telegram_logout_btn))
                }
              }
              else -> {
                Button(
                  onClick = {
                    if (authState is TelegramAuthState.WaitPhoneNumber) {
                      requestOtpAfterInit = false
                      onSubmitPhone(phoneInput)
                    } else {
                      requestOtpAfterInit = true
                      onInitializeTdlib(apiIdInput, apiHashInput, phoneInput)
                    }
                  },
                  modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("telegram_send_phone_btn"),
                  shape = RoundedCornerShape(10.dp),
                  colors = ButtonDefaults.buttonColors(containerColor = ProfitGreen, contentColor = TerminalBackground)
                ) {
                  Text("Get OTP")
                }
              }
            }
          }
        }
      }

      // Background ForegroundService & System Permissions Card
      item {
        TerminalCard {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
          ) {
            Text(
              text = "Background Orchestrator Service",
              style = MaterialTheme.typography.titleMedium,
              color = TextPrimary
            )
            Text(
              text = if (isServiceRunning) {
                stringResource(R.string.telegram_service_active)
              } else {
                stringResource(R.string.telegram_service_stopped)
              },
              style = MaterialTheme.typography.bodySmall,
              color = if (isServiceRunning) ProfitGreen else TextSecondary
            )

            Button(
              onClick = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
                  notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                onToggleService()
              },
              modifier = Modifier
                .fillMaxWidth()
                .minimumInteractiveComponentSize()
                .testTag("toggle_fgs_button"),
              shape = RoundedCornerShape(10.dp),
              colors = ButtonDefaults.buttonColors(
                containerColor = if (isServiceRunning) TerminalSurfaceElevated else ProfitGreen,
                contentColor = if (isServiceRunning) TextPrimary else TerminalBackground
              )
            ) {
              Text(
                if (isServiceRunning) {
                  stringResource(R.string.telegram_stop_service)
                } else {
                  stringResource(R.string.telegram_start_service)
                }
              )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
              OutlinedButton(
                onClick = { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                modifier = Modifier
                  .fillMaxWidth()
                  .minimumInteractiveComponentSize(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, TerminalBorder),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextPrimary)
              ) {
                Icon(
                  imageVector = Icons.Rounded.NotificationsActive,
                  contentDescription = null,
                  modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Allow Foreground Notifications")
              }
            }

            if (!isIgnoringBatteryOpt) {
              OutlinedButton(
                onClick = {
                  val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${context.packageName}")
                  }
                  runCatching { context.startActivity(intent) }
                },
                modifier = Modifier
                  .fillMaxWidth()
                  .minimumInteractiveComponentSize(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, TerminalBorder),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = TextSecondary)
              ) {
                Icon(
                  imageVector = Icons.Rounded.BatteryChargingFull,
                  contentDescription = null,
                  modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.telegram_battery_opt_btn))
              }
            }
          }
        }
      }

      item { Spacer(modifier = Modifier.height(8.dp)) }
    }
  }
}
