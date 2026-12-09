package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.MainActivity
import com.example.R
import com.example.SolBotApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class TradingForegroundService : Service() {

  companion object {
    private const val CHANNEL_ID = "solbot_trading_engine"
    private const val NOTIFICATION_ID = 1001
    private const val ACTION_START = "com.example.action.START_ENGINE"
    private const val ACTION_STOP = "com.example.action.STOP_ENGINE"

    private val _isServiceRunning = MutableStateFlow(false)
    val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

    fun startService(context: Context) {
      val intent = Intent(context, TradingForegroundService::class.java).apply {
        action = ACTION_START
      }
      context.startForegroundService(intent)
    }

    fun stopService(context: Context) {
      val intent = Intent(context, TradingForegroundService::class.java).apply {
        action = ACTION_STOP
      }
      context.startService(intent)
    }
  }

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var statusCollectorJob: Job? = null
  private var logCollectorJob: Job? = null
  @Volatile private var latestAgentIndex: Int = -1
  @Volatile private var latestCoinName: String = ""
  @Volatile private var stoppingStarted: Boolean = false

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      stopEngineAndSelf()
      return START_NOT_STICKY
    }
    stoppingStarted = false

    val app = application as SolBotApplication
    ServiceCompat.startForeground(
      this,
      NOTIFICATION_ID,
      buildNotification(),
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
      } else 0
    )

    _isServiceRunning.value = true
    app.orchestrator.start()

    statusCollectorJob?.cancel()
    statusCollectorJob = serviceScope.launch {
      preferencesBoot(app)
      combine(app.preferences.agentConfigFlow, app.orchestrator.status) { cfg, orch ->
        val mode = if (cfg.isLiveMode) "LIVE" else "PAPER"
        "$mode • PumpPortal Lightning • ${orch.runningCount}/5 agents active"
      }.collect {
        getSystemService(NotificationManager::class.java)
          .notify(NOTIFICATION_ID, buildNotification())
      }
    }

    logCollectorJob?.cancel()
    logCollectorJob = serviceScope.launch {
      var initialized = false
      var lastSeenLogId = 0L
      app.repository.observeLatestLogs().collect { logs ->
        if (!initialized) {
          lastSeenLogId = logs.maxOfOrNull { it.id } ?: 0L
          initialized = true
        } else {
          val freshLogs = logs.filter { it.id > lastSeenLogId }.sortedBy { it.id }
          freshLogs.forEach { log ->
            val agentNumber = when (log.agentName) {
              "SCOUT" -> 1
              "ANALYST" -> 2
              "SNIPER" -> 3
              "RISK" -> 4
              "BANK" -> 5
              else -> null
            } ?: return@forEach

            latestAgentIndex = agentNumber - 1
            val mint = log.contractAddress
            if (!mint.isNullOrBlank()) {
              val audit = app.orchestrator.analystAudits.value.firstOrNull {
                it.mint.equals(mint, ignoreCase = true)
              }
              val activePosition = app.repository.getActivePositionsOnce(
                app.preferences.agentConfigFlow.first().isLiveMode.not()
              ).firstOrNull { it.contractAddress.equals(mint, ignoreCase = true) }
              val symbol = audit?.symbol?.takeIf { it.isNotBlank() }
                ?: activePosition?.symbol?.takeIf { it.isNotBlank() }
              if (symbol != null) latestCoinName = symbol
            }
            getSystemService(NotificationManager::class.java)
              .notify(NOTIFICATION_ID, buildNotification())
          }
          lastSeenLogId = maxOf(lastSeenLogId, logs.maxOfOrNull { it.id } ?: lastSeenLogId)
        }
      }
    }

    return START_STICKY
  }

  private suspend fun preferencesBoot(app: SolBotApplication) {
    app.preferences.setEngineEnabled(true)
  }

  private fun stopEngineAndSelf() {
    if (stoppingStarted) return
    stoppingStarted = true
    val app = application as SolBotApplication
    latestCoinName = "Closing positions..."
    getSystemService(NotificationManager::class.java)
      .notify(NOTIFICATION_ID, buildNotification())
    serviceScope.launch {
      try {
        app.orchestrator.stopAndLiquidate()
        kotlinx.coroutines.withContext(Dispatchers.IO) {
          app.preferences.setEngineEnabled(false)
        }
      } finally {
        _isServiceRunning.value = false
        stoppingStarted = false
        ServiceCompat.stopForeground(this@TradingForegroundService, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
    }
  }

  override fun onDestroy() {
    _isServiceRunning.value = false
    statusCollectorJob?.cancel()
    logCollectorJob?.cancel()
    serviceScope.cancel()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun createNotificationChannel() {
    val channel = NotificationChannel(
      CHANNEL_ID,
      getString(R.string.fgs_channel_name),
      NotificationManager.IMPORTANCE_LOW
    ).apply {
      description = getString(R.string.fgs_channel_desc)
      setShowBadge(false)
    }
    getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
  }

  private fun buildNotification(): Notification {
    val openIntent = PendingIntent.getActivity(
      this, 0, Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
    val stopIntent = PendingIntent.getService(
      this, 1,
      Intent(this, TradingForegroundService::class.java).apply { action = ACTION_STOP },
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    val compact = RemoteViews(packageName, R.layout.notification_agents)
    val icons = intArrayOf(
      R.id.agent_scout, R.id.agent_analyst, R.id.agent_sniper,
      R.id.agent_risk, R.id.agent_bank
    )
    val labels = intArrayOf(
      R.id.agent_number_1, R.id.agent_number_2, R.id.agent_number_3,
      R.id.agent_number_4, R.id.agent_number_5
    )
    val glyphs = arrayOf("📡", "🧠", "🎯", "🛡️", "🏦")
    glyphs.forEachIndexed { index, glyph ->
      compact.setTextViewText(icons[index], glyph)
      compact.setTextViewText(labels[index], (index + 1).toString())
      val tint = if (index == latestAgentIndex) 0xFFFFFFFF.toInt() else 0xFF737B88.toInt()
      compact.setTextColor(icons[index], tint)
      compact.setTextColor(labels[index], tint)
    }
    compact.setTextViewText(
      R.id.notification_coin_name,
      latestCoinName.ifBlank { " " }
    )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setCustomContentView(compact)
      .setCustomBigContentView(compact)
      .setContentTitle(getString(R.string.app_name))
      .setContentText(latestCoinName.ifBlank { "5-agent trading pipeline" })
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setContentIntent(openIntent)
      .addAction(0, "Stop", stopIntent)
      .build()
  }
}
