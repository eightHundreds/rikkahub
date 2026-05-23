package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.WEB_SERVER_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.web.CloudflareTunnelManager
import me.rerere.rikkahub.web.WebServerManager
import org.koin.android.ext.android.inject

private const val TAG = "WebServerService"

class WebServerService : Service() {

    companion object {
        const val ACTION_START = "me.rerere.rikkahub.action.WEB_SERVER_START"
        const val ACTION_STOP = "me.rerere.rikkahub.action.WEB_SERVER_STOP"
        const val EXTRA_PORT = "port"
        const val EXTRA_LOCALHOST_ONLY = "localhost_only"
        const val NOTIFICATION_ID = 2001
    }

    private val webServerManager: WebServerManager by inject()
    private val cloudflareTunnelManager: CloudflareTunnelManager by inject()
    private val settingsStore: SettingsStore by inject()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateObserverJob: Job? = null
    private var tunnelStartedForSession = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                serviceScope.launch {
                    val settings = settingsStore.settingsFlowRaw.first()
                    val port = intent.getIntExtra(EXTRA_PORT, settings.webServerPort)
                    val localhostOnly = intent.getBooleanExtra(EXTRA_LOCALHOST_ONLY, false) ||
                        settings.webPublicTunnelEnabled
                    tunnelStartedForSession = false
                    startForegroundCompat()
                    startObservingState(
                        port = port,
                        publicTunnelEnabled = settings.webPublicTunnelEnabled,
                        tunnelToken = settings.webCloudflareTunnelToken,
                        tunnelHostname = settings.webCloudflareTunnelHostname,
                        httpProxy = settings.webCloudflareHttpProxy,
                    )
                    webServerManager.start(port = port, localhostOnly = localhostOnly)
                }
            }

            ACTION_STOP -> {
                stateObserverJob?.cancel()
                stateObserverJob = null
                cloudflareTunnelManager.stop()
                tunnelStartedForSession = false
                webServerManager.stop()
                serviceScope.launch {
                    settingsStore.update { it.copy(webServerEnabled = false) }
                }
            }

            null -> {
                startForegroundCompat()
                serviceScope.launch {
                    val settings = settingsStore.settingsFlowRaw.first()
                    if (settings.webServerEnabled) {
                        tunnelStartedForSession = false
                        startObservingState(
                            port = settings.webServerPort,
                            publicTunnelEnabled = settings.webPublicTunnelEnabled,
                            tunnelToken = settings.webCloudflareTunnelToken,
                            tunnelHostname = settings.webCloudflareTunnelHostname,
                            httpProxy = settings.webCloudflareHttpProxy,
                        )
                        webServerManager.start(
                            port = settings.webServerPort,
                            localhostOnly = settings.webServerLocalhostOnly || settings.webPublicTunnelEnabled,
                        )
                    } else {
                        stopSelf()
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        cloudflareTunnelManager.stop()
        serviceScope.cancel()
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildStartingNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, buildStartingNotification())
        }
    }

    private fun startObservingState(
        port: Int,
        publicTunnelEnabled: Boolean,
        tunnelToken: String,
        tunnelHostname: String,
        httpProxy: String,
    ) {
        if (stateObserverJob != null) return
        stateObserverJob = serviceScope.launch {
            var wasRunning = false
            combine(
                webServerManager.state,
                cloudflareTunnelManager.state,
            ) { webState, tunnelState ->
                webState to tunnelState
            }.collect { (webState, tunnelState) ->
                when {
                    webState.isRunning -> {
                        wasRunning = true
                        if (publicTunnelEnabled && !tunnelStartedForSession &&
                            !tunnelState.isRunning && !tunnelState.isLoading
                        ) {
                            tunnelStartedForSession = true
                            cloudflareTunnelManager.start(
                                localPort = webState.port,
                                tunnelToken = tunnelToken,
                                customHostname = tunnelHostname,
                                httpProxy = httpProxy,
                            )
                        }
                        val notificationText = buildNotificationText(webState.port, webState, tunnelState)
                        updateNotification(buildRunningNotification(notificationText))
                    }

                    wasRunning && !webState.isRunning && !webState.isLoading -> {
                        cloudflareTunnelManager.stop()
                        tunnelStartedForSession = false
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun buildNotificationText(
        port: Int,
        webState: me.rerere.rikkahub.web.WebServerState,
        tunnelState: me.rerere.rikkahub.web.CloudflareTunnelState,
    ): String {
        tunnelState.publicUrl?.let { return it }
        val host = if (webState.localhostOnly) "localhost" else (webState.address ?: "localhost")
        return "http://$host:$port"
    }

    private fun updateNotification(notification: android.app.Notification) {
        val notificationManager =
            getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun buildLaunchPendingIntent() = PendingIntent.getActivity(
        this,
        0,
        packageManager.getLaunchIntentForPackage(packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun buildStartingNotification() = NotificationCompat.Builder(this, WEB_SERVER_NOTIFICATION_CHANNEL_ID)
        .setSmallIcon(R.drawable.small_icon)
        .setContentTitle(getString(R.string.notification_channel_web_server))
        .setContentText(getString(R.string.notification_web_server_starting))
        .setContentIntent(buildLaunchPendingIntent())
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .build()

    private fun buildRunningNotification(url: String): android.app.Notification {
        val stopIntent = Intent(this, WebServerService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, WEB_SERVER_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle(getString(R.string.notification_web_server_running))
            .setContentText(url)
            .setContentIntent(buildLaunchPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, getString(R.string.notification_web_server_stop), stopPendingIntent)
            .build()
    }
}
