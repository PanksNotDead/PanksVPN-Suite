package com.wdtt.plus.panks.vless

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.wdtt.plus.MainActivity
import com.wdtt.plus.R
import com.wdtt.plus.panks.XrayNative
import java.io.File

/**
 * PanksVPN: VPN через VLESS (Xray-core).
 *
 * Работает в отдельном процессе :vless (см. AndroidManifest), чтобы Go-среда
 * Xray не делила процесс с WireGuard режима WDTT. Само приложение исключено
 * из VPN, поэтому соединения Xray к серверам идут мимо туннеля.
 */
class PanksXrayVpnService : VpnService() {
    companion object {
        const val ACTION_START = "com.wdtt.plus.panks.vless.START"
        const val ACTION_STOP = "com.wdtt.plus.panks.vless.STOP"
        const val EXTRA_SERVER = "server"
        private const val CHANNEL = "panks_vless"
        private const val NOTIFICATION_ID = 0x7A55

        fun start(context: Context, serverLabel: String) {
            val intent = Intent(context, PanksXrayVpnService::class.java)
                .setAction(ACTION_START).putExtra(EXTRA_SERVER, serverLabel)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            if (!isRunning(context)) {
                VlessStatus.write(context, VlessStatus.STOPPED)
                return
            }
            context.startService(Intent(context, PanksXrayVpnService::class.java).setAction(ACTION_STOP))
        }

        @Suppress("DEPRECATION")
        fun isRunning(context: Context): Boolean {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            return manager.getRunningServices(Int.MAX_VALUE).any {
                it.service.className == PanksXrayVpnService::class.java.name && it.foreground
            }
        }
    }

    private var tun: ParcelFileDescriptor? = null
    private var server: String = ""

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown(VlessStatus.STOPPED, "")
                return START_NOT_STICKY
            }
            else -> {
                server = intent?.getStringExtra(EXTRA_SERVER).orEmpty()
                goForeground("Подключение…")
                Thread({ connect() }, "panks-vless-start").start()
            }
        }
        return START_NOT_STICKY
    }

    @Synchronized
    private fun connect() {
        VlessStatus.write(this, VlessStatus.CONNECTING, server = server)
        try {
            stopXray()
            val config = VlessStatus.configFile(this).readBytes()
            val builder = Builder()
                .setSession("PanksVPN VLESS")
                .setMtu(1500)
                .addAddress("172.19.0.1", 30)
                .addRoute("0.0.0.0", 0)
                .addAddress("fdfe:dcba:9876::1", 126)
                .addRoute("::", 0)
                .addDnsServer("1.1.1.1")
                .addDisallowedApplication(packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
            val pfd = builder.establish() ?: throw IllegalStateException("Android не разрешил VPN (нет разрешения)")
            tun = pfd
            val assets = File(filesDir, "vless").apply { mkdirs() }.absolutePath
            val error = XrayNative.start(config, pfd.fd, assets.toByteArray())
            if (error.isNotEmpty()) throw IllegalStateException("Xray: $error")
            VlessStatus.write(this, VlessStatus.CONNECTED, server = server)
            goForeground("Подключено" + if (server.isNotBlank()) ": $server" else "")
        } catch (error: Throwable) {
            shutdown(VlessStatus.ERROR, error.message ?: error.javaClass.simpleName)
        }
    }

    private fun stopXray() {
        runCatching { XrayNative.stop() }
        runCatching { tun?.close() }
        tun = null
    }

    @Synchronized
    private fun shutdown(state: String, message: String) {
        stopXray()
        VlessStatus.write(this, state, message, server)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        // VPN забрало другое приложение или режим WDTT.
        shutdown(VlessStatus.STOPPED, "VPN отключён системой или другим подключением")
    }

    override fun onDestroy() {
        stopXray()
        if (VlessStatus.read(this).state != VlessStatus.ERROR) VlessStatus.write(this, VlessStatus.STOPPED)
        super.onDestroy()
    }

    private fun goForeground(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "VLESS", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, PanksXrayVpnService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile_logo)
            .setContentTitle("PanksVPN · VLESS")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Отключить", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
