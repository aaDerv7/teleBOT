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
    private const val AGENT_CHANNEL_ID = "solbot_agent_events"
    private const val AGENT_NOTIFICATION_GROUP = "solbot_agents"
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

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
    createAgentNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      stopEngineAndSelf()
      return START_NOT_STICKY
    }

    val app = application as SolBotApplication
    val initialNotification = buildNotification("Initializing 5-agent trading pipeline...")

    ServiceCompat.startForeground(
      this,
      NOTIFICATION_ID,
      initialNotification,
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
      } else {
        0
      }
    )

    _isServiceRunning.value = true
    app.orchestrator.start()

    statusCollectorJob?.cancel()
    statusCollectorJob = serviceScope.launch {
      preferencesBoot(app)
      combine(app.preferences.agentConfigFlow, app.orchestrator.status) { cfg, orch ->
        val mode = if (cfg.isLiveMode) "LIVE" else "PAPER"
        "$mode • PumpPortal Lightning • ${orch.runningCount}/5 agents active"
      }.collect { summary ->
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(summary))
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
            val mode = if (app.preferences.agentConfigFlow.first().isLiveMode) "LIVE" else "PAPER"
            val eventNotification = NotificationCompat.Builder(this@TradingForegroundService, AGENT_CHANNEL_ID)
              .setSmallIcon(R.mipmap.ic_launcher)
              .setContentTitle("$agentNumber • ${log.agentName} • $mode")
              .setContentText(log.message)
              .setStyle(NotificationCompat.BigTextStyle().bigText(log.message))
              .setPriority(NotificationCompat.PRIORITY_DEFAULT)
              .setAutoCancel(true)
              .setContentIntent(PendingIntent.getActivity(
                this@TradingForegroundService,
                2000 + (log.id % 100000).toInt(),
                Intent(this@TradingForegroundService, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
              ))
              .setGroup(AGENT_NOTIFICATION_GROUP)
              .build()
            getSystemService(NotificationManager::class.java)
              .notify(2000 + (log.id % 100000).toInt(), eventNotification)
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
    val app = application as SolBotApplication
    app.orchestrator.stop()
    serviceScope.launch {
      app.preferences.setEngineEnabled(false)
    }
    _isServiceRunning.value = false
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    stopSelf()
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
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(channel)
  }

  private fun createAgentNotificationChannel() {
    val channel = NotificationChannel(
      AGENT_CHANNEL_ID,
      "5 Agent Activity",
      NotificationManager.IMPORTANCE_DEFAULT
    ).apply {
      description = "SCOUT, ANALYST, SNIPER, RISK, and BANK trading events"
      setShowBadge(true)
    }
    getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
  }

  private fun buildNotification(contentText: String): Notification {
    val openIntent = PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
    val stopIntent = PendingIntent.getService(
      this,
      1,
      Intent(this, TradingForegroundService::class.java).apply { action = ACTION_STOP },
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(getString(R.string.fgs_notification_title))
      .setContentText(contentText)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setContentIntent(openIntent)
      .addAction(0, "Stop", stopIntent)
      .build()
  }
}
