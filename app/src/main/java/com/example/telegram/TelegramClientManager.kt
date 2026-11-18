package com.example.telegram

import android.content.Context
import android.os.Build
import android.util.Log
import com.example.domain.model.IncomingTelegramMessage
import com.example.domain.model.TelegramAuthState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

interface TelegramGateway {
  val authState: StateFlow<TelegramAuthState>
  val incomingMessages: SharedFlow<IncomingTelegramMessage>
  val resolvedBots: StateFlow<Map<String, Long>>

  fun initializeClient(apiId: Int, apiHash: String)
  fun submitPhoneNumber(phoneNumber: String)
  fun submitAuthCode(code: String)
  fun submitPassword(password: String)
  fun logout()
  suspend fun resolveBotChat(username: String): Result<Long>
  suspend fun sendMessageToBot(username: String, text: String): Result<Unit>
}

class TelegramClientManager(private val context: Context) :
  TelegramGateway,
  Client.ResultHandler,
  Client.ExceptionHandler {

  companion object {
    private const val TAG = "TelegramClientManager"
    val CORE_BOTS = listOf("@gmgnsignals", "@RickBurpBot", "@solana_trojanbot")
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private val _authState = MutableStateFlow<TelegramAuthState>(TelegramAuthState.Disconnected)
  override val authState: StateFlow<TelegramAuthState> = _authState.asStateFlow()

  private val _incomingMessages = MutableSharedFlow<IncomingTelegramMessage>(
    replay = 0,
    extraBufferCapacity = 128,
    onBufferOverflow = BufferOverflow.DROP_OLDEST
  )
  override val incomingMessages: SharedFlow<IncomingTelegramMessage> = _incomingMessages.asSharedFlow()

  private val _resolvedBots = MutableStateFlow<Map<String, Long>>(emptyMap())
  override val resolvedBots: StateFlow<Map<String, Long>> = _resolvedBots.asStateFlow()

  private val usernameToChatId = ConcurrentHashMap<String, Long>()
  private val chatIdToUsername = ConcurrentHashMap<Long, String>()

  @Volatile private var client: Client? = null
  @Volatile private var pendingApiId: Int = 0
  @Volatile private var pendingApiHash: String = ""
  @Volatile private var lastPhoneNumber: String = ""
  @Volatile private var awaitingTdlibParameters: Boolean = false

  override fun initializeClient(apiId: Int, apiHash: String) {
    if (apiId <= 0 || apiHash.isBlank()) {
      _authState.value = TelegramAuthState.Error("Valid api_id and api_hash from my.telegram.org are required.")
      return
    }
    pendingApiId = apiId
    pendingApiHash = apiHash.trim()

    val existing = client
    if (existing != null) {
      if (awaitingTdlibParameters) {
        sendTdlibParameters(existing, pendingApiId, pendingApiHash)
      }
      return
    }

    _authState.value = TelegramAuthState.Initializing
    scope.launch {
      try {
        try {
          Client.execute(TdApi.SetLogVerbosityLevel(1))
        } catch (t: Throwable) {
          Log.w(TAG, "SetLogVerbosityLevel skipped: ${t.message}")
        }
        val created = Client.create(this@TelegramClientManager, this@TelegramClientManager, this@TelegramClientManager)
        client = created
        if (awaitingTdlibParameters) {
          sendTdlibParameters(created, pendingApiId, pendingApiHash)
        }
      } catch (e: UnsatisfiedLinkError) {
        Log.e(TAG, "TDLib native library unavailable", e)
        _authState.value = TelegramAuthState.Error("TDLib native library unavailable on this ABI: ${e.message}")
      } catch (t: Throwable) {
        Log.e(TAG, "Failed to create TDLib client", t)
        _authState.value = TelegramAuthState.Error(t.message ?: "TDLib initialization failed")
      }
    }
  }

  private fun sendTdlibParameters(targetClient: Client, apiId: Int, apiHash: String) {
    val baseDir = File(context.filesDir, "tdlib").apply { mkdirs() }
    val filesDir = File(baseDir, "files").apply { mkdirs() }

    val params = TdApi.SetTdlibParameters().apply {
      useTestDc = false
      databaseDirectory = baseDir.absolutePath
      filesDirectory = filesDir.absolutePath
      databaseEncryptionKey = ByteArray(0)
      useFileDatabase = true
      useChatInfoDatabase = true
      useMessageDatabase = true
      useSecretChats = false
      this.apiId = apiId
      this.apiHash = apiHash
      systemLanguageCode = "en"
      deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".take(64).ifBlank { "Android" }
      systemVersion = Build.VERSION.RELEASE ?: "14"
      applicationVersion = "1.0.0"
    }

    targetClient.send(params) { result ->
      if (result is TdApi.Error) {
        Log.e(TAG, "SetTdlibParameters error: ${result.code} ${result.message}")
        _authState.value = TelegramAuthState.Error("TDLib params error: ${result.message}")
      } else {
        awaitingTdlibParameters = false
      }
    }
  }

  override fun submitPhoneNumber(phoneNumber: String) {
    val active = client ?: run {
      _authState.value = TelegramAuthState.Error("TDLib client not initialized.")
      return
    }
    val cleaned = phoneNumber.trim()
    if (cleaned.isBlank()) {
      _authState.value = TelegramAuthState.Error("Phone number cannot be empty.")
      return
    }
    lastPhoneNumber = cleaned
    val settings = TdApi.PhoneNumberAuthenticationSettings()
    active.send(TdApi.SetAuthenticationPhoneNumber(cleaned, settings)) { result ->
      if (result is TdApi.Error) {
        _authState.value = TelegramAuthState.Error("Phone rejected: ${result.message}")
      }
    }
  }

  override fun submitAuthCode(code: String) {
    val active = client ?: return
    val cleaned = code.trim()
    if (cleaned.isBlank()) return
    active.send(TdApi.CheckAuthenticationCode(cleaned)) { result ->
      if (result is TdApi.Error) {
        _authState.value = TelegramAuthState.Error("Invalid OTP code: ${result.message}")
      }
    }
  }

  override fun submitPassword(password: String) {
    val active = client ?: return
    active.send(TdApi.CheckAuthenticationPassword(password)) { result ->
      if (result is TdApi.Error) {
        _authState.value = TelegramAuthState.Error("2FA password error: ${result.message}")
      }
    }
  }

  override fun logout() {
    val active = client
    if (active == null) {
      _authState.value = TelegramAuthState.Disconnected
      return
    }
    active.send(TdApi.LogOut()) { result ->
      if (result is TdApi.Error) {
        Log.w(TAG, "LogOut error: ${result.message}")
      }
      usernameToChatId.clear()
      chatIdToUsername.clear()
      _resolvedBots.value = emptyMap()
      _authState.value = TelegramAuthState.Disconnected
    }
  }

  override suspend fun resolveBotChat(username: String): Result<Long> {
    val normalized = normalizeUsername(username)
    usernameToChatId[normalized]?.let { return Result.success(it) }

    val active = client ?: return Result.failure(IllegalStateException("TDLib client is not running"))
    if (_authState.value != TelegramAuthState.Ready) {
      return Result.failure(IllegalStateException("Telegram session is not authorized"))
    }

    val cleanHandle = normalized.removePrefix("@")
    return suspendCancellableCoroutine { cont ->
      active.send(TdApi.SearchPublicChat(cleanHandle)) { obj ->
        if (!cont.isActive) return@send
        when (obj) {
          is TdApi.Chat -> {
            usernameToChatId[normalized] = obj.id
            chatIdToUsername[obj.id] = normalized
            _resolvedBots.value = usernameToChatId.toMap()
            cont.resume(Result.success(obj.id))
          }
          is TdApi.Error -> {
            cont.resume(Result.failure(IllegalStateException("SearchPublicChat($normalized) failed: ${obj.message}")))
          }
          else -> {
            cont.resume(Result.failure(IllegalStateException("Unexpected response resolving $normalized")))
          }
        }
      }
    }
  }

  override suspend fun sendMessageToBot(username: String, text: String): Result<Unit> {
    val chatResult = resolveBotChat(username)
    val targetChatId = chatResult.getOrElse { return Result.failure(it) }
    val active = client ?: return Result.failure(IllegalStateException("TDLib client is not running"))

    val formatted = TdApi.FormattedText().apply {
      this.text = text
      this.entities = emptyArray()
    }
    val inputContent = TdApi.InputMessageText().apply {
      this.text = formatted
    }
    val request = TdApi.SendMessage().apply {
      this.chatId = targetChatId
      this.inputMessageContent = inputContent
    }

    return suspendCancellableCoroutine { cont ->
      active.send(request) { obj ->
        if (!cont.isActive) return@send
        when (obj) {
          is TdApi.Message -> cont.resume(Result.success(Unit))
          is TdApi.Error -> cont.resume(Result.failure(IllegalStateException("SendMessage error: ${obj.message}")))
          else -> cont.resume(Result.success(Unit))
        }
      }
    }
  }

  override fun onResult(obj: TdApi.Object?) {
    if (obj == null) return
    when (obj) {
      is TdApi.UpdateAuthorizationState -> handleAuthorizationState(obj.authorizationState)
      is TdApi.UpdateNewMessage -> handleIncomingMessage(obj.message)
      is TdApi.UpdateMessageContent -> handleEditedOrUpdatedContent(obj.chatId, obj.newContent)
    }
  }

  override fun onException(e: Throwable?) {
    Log.e(TAG, "TDLib callback exception", e)
  }

  private fun handleAuthorizationState(state: TdApi.AuthorizationState?) {
    when (state) {
      is TdApi.AuthorizationStateWaitTdlibParameters -> {
        awaitingTdlibParameters = true
        val active = client
        if (active != null && pendingApiId > 0 && pendingApiHash.isNotBlank()) {
          sendTdlibParameters(active, pendingApiId, pendingApiHash)
        } else {
          _authState.value = TelegramAuthState.WaitingTdlibParameters
        }
      }
      is TdApi.AuthorizationStateWaitPhoneNumber -> {
        _authState.value = TelegramAuthState.WaitPhoneNumber
      }
      is TdApi.AuthorizationStateWaitCode -> {
        _authState.value = TelegramAuthState.WaitCode(lastPhoneNumber)
      }
      is TdApi.AuthorizationStateWaitPassword -> {
        _authState.value = TelegramAuthState.WaitPassword(state.passwordHint ?: "")
      }
      is TdApi.AuthorizationStateReady -> {
        _authState.value = TelegramAuthState.Ready
        scope.launch {
          CORE_BOTS.forEach { bot -> resolveBotChat(bot) }
        }
      }
      is TdApi.AuthorizationStateClosing,
      is TdApi.AuthorizationStateClosed -> {
        client = null
        awaitingTdlibParameters = false
        _authState.value = TelegramAuthState.Disconnected
      }
      is TdApi.AuthorizationStateLoggingOut -> {
        _authState.value = TelegramAuthState.Initializing
      }
      else -> Unit
    }
  }

  private fun handleIncomingMessage(message: TdApi.Message?) {
    if (message == null) return
    // Ignore outgoing messages sent by our own client to avoid feedback loops
    if (message.isOutgoing) return
    val text = extractTextFromContent(message.content) ?: return
    val sender = chatIdToUsername[message.chatId] ?: resolveSenderLabel(message)
    _incomingMessages.tryEmit(
      IncomingTelegramMessage(
        chatId = message.chatId,
        senderUsername = sender,
        text = text,
        timestampMillis = message.date.toLong() * 1000L
      )
    )
  }

  private fun handleEditedOrUpdatedContent(chatId: Long, content: TdApi.MessageContent?) {
    val text = extractTextFromContent(content) ?: return
    val sender = chatIdToUsername[chatId] ?: "chat:$chatId"
    _incomingMessages.tryEmit(
      IncomingTelegramMessage(
        chatId = chatId,
        senderUsername = sender,
        text = text,
        timestampMillis = System.currentTimeMillis()
      )
    )
  }

  private fun extractTextFromContent(content: TdApi.MessageContent?): String? {
    return when (content) {
      is TdApi.MessageText -> content.text?.text?.takeIf { it.isNotBlank() }
      is TdApi.MessagePhoto -> content.caption?.text?.takeIf { it.isNotBlank() }
      is TdApi.MessageAnimation -> content.caption?.text?.takeIf { it.isNotBlank() }
      is TdApi.MessageDocument -> content.caption?.text?.takeIf { it.isNotBlank() }
      is TdApi.MessageVideo -> content.caption?.text?.takeIf { it.isNotBlank() }
      else -> null
    }
  }

  private fun resolveSenderLabel(message: TdApi.Message): String {
    return when (val senderId = message.senderId) {
      is TdApi.MessageSenderUser -> "user:${senderId.userId}"
      is TdApi.MessageSenderChat -> "chat:${senderId.chatId}"
      else -> "chat:${message.chatId}"
    }
  }

  private fun normalizeUsername(raw: String): String {
    val trimmed = raw.trim().lowercase()
    return if (trimmed.startsWith("@")) trimmed else "@$trimmed"
  }
}
