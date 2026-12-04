package com.httpkiwi.melocontrol

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

/**
 * AirPods-style popup. A system-held, low-power BLE scan (PendingIntent
 * based, keeps running while the app is closed) watches for QCY
 * advertisements. When the earbuds appear (case opened) we show:
 *  - an overlay card at the bottom of the screen (like iPhone), and
 *  - a promoted "Live Update" notification, which Android 16 / HyperOS 3
 *    show in the status bar chip / island.
 * Both stay until the case is closed (match lost), the user dismisses the
 * card, or a safety timeout.
 */
object BudsPopup {
    private const val TAG = "BudsPopup"
    const val QCY_COMPANY_ID = 0x521c
    private const val CHANNEL_POPUP = "buds_popup"
    private const val CHANNEL_LIVE = "buds_live"
    private const val ID_POPUP = 0x521c
    private const val ID_LIVE = 0x521d
    private const val PREFS = "buds_popup"
    private const val KEY_LAST_SEEN = "last_seen"
    private const val KEY_LAST_START = "last_start"

    /** Debounce for scanners that report continuously (batched fallback). */
    private const val ABSENCE_MS = 45_000L

    const val ACTION_SCAN_RESULT = "com.httpkiwi.melocontrol.BUDS_SCAN_RESULT"

    private fun hasScanPermission(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun canNotify(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun scanIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, BudsScanReceiver::class.java).setAction(ACTION_SCAN_RESULT)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags = flags or PendingIntent.FLAG_MUTABLE
        return PendingIntent.getBroadcast(ctx, 0, intent, flags)
    }

    /** Starts (or refreshes) the background scan. Safe to call often. */
    fun ensureScanning(ctx: Context, force: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!hasScanPermission(ctx)) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        // Android limits scan starts (5 per 30 s); don't restart needlessly.
        val minInterval = if (force) 60_000L else 10 * 60_000L
        if (now - prefs.getLong(KEY_LAST_START, 0L) < minInterval) return
        val scanner: BluetoothLeScanner = ctx.getSystemService(BluetoothManager::class.java)
            ?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return
        try {
            val filter = ScanFilter.Builder()
                .setManufacturerData(QCY_COMPANY_ID, ByteArray(0))
                .build()
            scanner.stopScan(scanIntent(ctx))
            // Preferred: the Bluetooth chip reports only when the earbuds
            // appear (case opened) and disappear (case closed).
            val hw = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(
                    ScanSettings.CALLBACK_TYPE_FIRST_MATCH or ScanSettings.CALLBACK_TYPE_MATCH_LOST,
                )
                .build()
            var rc = scanner.startScan(listOf(filter), hw, scanIntent(ctx))
            if (rc != 0) {
                Log.i(TAG, "hardware match unsupported ($rc), using batched scan")
                val batched = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                    .setReportDelay(5_000L)
                    .build()
                rc = scanner.startScan(listOf(filter), batched, scanIntent(ctx))
            }
            if (rc == 0) prefs.edit().putLong(KEY_LAST_START, now).apply()
        } catch (e: Exception) {
            Log.w(TAG, "startScan failed", e)
        }
    }

    /** Case closed / earbuds gone: hide card and island. */
    fun onLost(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_SEEN, 0L).apply()
        BudsOverlay.dismiss()
        clearLive(ctx)
    }

    fun clearLive(ctx: Context) {
        ctx.getSystemService(NotificationManager::class.java)?.cancel(ID_LIVE)
    }

    fun onScanResults(ctx: Context, results: List<ScanResult>, pending: BroadcastReceiver.PendingResult?) {
        try {
            handle(ctx, results)
        } finally {
            pending?.finish()
        }
    }

    private fun handle(ctx: Context, results: List<ScanResult>) {
        val data = results.lastOrNull()?.scanRecord
            ?.getManufacturerSpecificData(QCY_COMPANY_ID) ?: return
        if (data.size < 20) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastSeen = prefs.getLong(KEY_LAST_SEEN, 0L)
        prefs.edit().putLong(KEY_LAST_SEEN, now).apply()
        if (now - lastSeen < ABSENCE_MS) return

        val vendorId = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        val name = productName(vendorId)
        val items = (BudsOverlay.parse(data) ?: return).filter { it.level in 1..100 }

        val shownCard = BudsOverlay.show(ctx, name, items) { clearLive(ctx) }
        showLive(ctx, name, items)
        if (!shownCard) showHeadsUp(ctx, name, items)
    }

    private fun productName(vendorId: Int) = when (vendorId) {
        19786 -> "QCY MeloBuds Pro"
        23155 -> "QCY MeloBuds Neo"
        21020 -> "QCY MeloBuds"
        else -> "QCY"
    }

    private fun summary(items: List<BudsOverlay.Item>): String =
        items.joinToString("  ·  ") {
            "${it.label} ${it.level}%" + if (it.charging) " ⚡" else ""
        }.ifEmpty { "Earbuds nearby" }

    private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun channel(ctx: Context, id: String, name: String, importance: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(id, name, importance).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            },
        )
    }

    @Suppress("DEPRECATION")
    private fun builder(ctx: Context, channelId: String): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(ctx, channelId)
        } else {
            Notification.Builder(ctx).setPriority(Notification.PRIORITY_HIGH)
        }

    /**
     * Status bar chip / island. Uses Android 16 "Live Update" (promoted
     * ongoing notification); HyperOS 3 shows these in its island. Called via
     * reflection so older SDKs and phones simply get a silent notification.
     */
    private fun showLive(ctx: Context, name: String, items: List<BudsOverlay.Item>) {
        if (!canNotify(ctx)) return
        channel(ctx, CHANNEL_LIVE, "Earbuds status (island)", NotificationManager.IMPORTANCE_DEFAULT)
        val b = builder(ctx, CHANNEL_LIVE)
            .setSmallIcon(R.drawable.ic_stat_buds)
            .setContentTitle(name)
            .setContentText(summary(items))
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(openApp(ctx))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) b.setTimeoutAfter(BudsOverlay.MAX_SHOW_MS)
        if (Build.VERSION.SDK_INT >= 36) {
            val left = items.firstOrNull { it.label == "L" }?.level
            val right = items.firstOrNull { it.label == "R" }?.level
            val chip = when {
                left != null && right != null -> "${minOf(left, right)}%"
                else -> items.firstOrNull()?.let { "${it.level}%" } ?: ""
            }
            runCatching {
                Notification.Builder::class.java
                    .getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                    .invoke(b, true)
            }.onFailure { Log.w(TAG, "promoted ongoing unavailable", it) }
            runCatching {
                Notification.Builder::class.java
                    .getMethod("setShortCriticalText", String::class.java)
                    .invoke(b, chip)
            }
        }
        try {
            ctx.getSystemService(NotificationManager::class.java)?.notify(ID_LIVE, b.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "live notify failed", e)
        }
    }

    /** Fallback when "Display over other apps" is not allowed. */
    private fun showHeadsUp(ctx: Context, name: String, items: List<BudsOverlay.Item>) {
        if (!canNotify(ctx)) return
        channel(ctx, CHANNEL_POPUP, "Earbuds popup", NotificationManager.IMPORTANCE_HIGH)
        val b = builder(ctx, CHANNEL_POPUP)
            .setSmallIcon(R.drawable.ic_stat_buds)
            .setContentTitle(name)
            .setContentText(summary(items))
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) b.setTimeoutAfter(20_000L)
        try {
            ctx.getSystemService(NotificationManager::class.java)?.notify(ID_POPUP, b.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "notify failed", e)
        }
    }
}

class BudsScanReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BudsPopup.ACTION_SCAN_RESULT) return
        if (intent.hasExtra(BluetoothLeScanner.EXTRA_ERROR_CODE)) return
        val callbackType = intent.getIntExtra(BluetoothLeScanner.EXTRA_CALLBACK_TYPE, -1)
        if (callbackType == ScanSettings.CALLBACK_TYPE_MATCH_LOST) {
            BudsPopup.onLost(context)
            return
        }
        val results: List<ScanResult> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(
                    BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java,
                )
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
            } ?: return
        BudsPopup.onScanResults(context, results, goAsync())
    }
}

/** Re-arms the background scan after reboot, app update, or a Bluetooth connection. */
class BudsBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            // Exempt from Android's implicit-broadcast limits; re-arms the
            // scan if the system dropped it (e.g. Bluetooth toggled).
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                // Earbuds connected for audio: hide the card, like on iPhone.
                if (isQcy(context, intent)) BudsOverlay.dismissSoon()
                BudsPopup.ensureScanning(context, force = true)
            }
        }
    }

    private fun isQcy(context: Context, intent: Intent): Boolean = runCatching {
        val device: BluetoothDevice? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
        val name = device?.name?.lowercase() ?: ""
        name.contains("qcy") || name.contains("melo")
    }.getOrDefault(false)
}
