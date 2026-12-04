package com.httpkiwi.melocontrol

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
 * AirPods-style popup: a system-held, low-power BLE scan (PendingIntent based,
 * keeps running while the app is closed) watches for QCY advertisements.
 * When the earbuds appear after being absent (case opened), a heads-up
 * notification with the battery levels is shown at the top of the screen.
 */
object BudsPopup {
    private const val TAG = "BudsPopup"
    private const val QCY_COMPANY_ID = 0x521c
    private const val CHANNEL_ID = "buds_popup"
    private const val NOTIFICATION_ID = 0x521c
    private const val PREFS = "buds_popup"
    private const val KEY_LAST_SEEN = "last_seen"
    private const val KEY_LAST_START = "last_start"

    /** Absence after which a new sighting counts as "case opened". */
    private const val ABSENCE_MS = 45_000L
    /** How long the popup stays before it disappears on its own. */
    private const val POPUP_TIMEOUT_MS = 20_000L

    const val ACTION_SCAN_RESULT = "com.httpkiwi.melocontrol.BUDS_SCAN_RESULT"

    private fun hasScanPermission(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }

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
            // Preferred: the Bluetooth chip only reports when the earbuds
            // appear (case opened), so the app is not woken constantly.
            val firstMatch = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_FIRST_MATCH)
                .build()
            var rc = scanner.startScan(listOf(filter), firstMatch, scanIntent(ctx))
            if (rc != 0) {
                // Chip without hardware filter support: batch results instead.
                Log.i(TAG, "FIRST_MATCH unsupported ($rc), using batched scan")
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

    fun onScanResults(
        ctx: Context,
        results: List<ScanResult>,
        pending: BroadcastReceiver.PendingResult? = null,
    ) {
        val result = results.lastOrNull()
        val data = result?.scanRecord?.getManufacturerSpecificData(QCY_COMPANY_ID)
        if (data == null || data.size < 20) { pending?.finish(); return }
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastSeen = prefs.getLong(KEY_LAST_SEEN, 0L)
        prefs.edit().putLong(KEY_LAST_SEEN, now).apply()
        if (now - lastSeen < ABSENCE_MS) { pending?.finish(); return }

        val vendorId = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        fun level(b: Byte) = b.toInt() and 0x7F
        fun charging(b: Byte) = (b.toInt() and 0x80) != 0
        val name = productName(vendorId)
        val items = listOf(
            BudsOverlay.Item("L", level(data[5]), charging(data[5])),
            BudsOverlay.Item("R", level(data[6]), charging(data[6])),
            BudsOverlay.Item("Case", level(data[7]), charging(data[7])),
        ).filter { it.level in 1..100 }
        // Preferred: AirPods-style card over the screen. Falls back to a
        // heads-up notification without "Display over other apps".
        if (BudsOverlay.show(ctx, name, items, pending)) return
        showPopup(
            ctx,
            name,
            level(data[5]), charging(data[5]),
            level(data[6]), charging(data[6]),
            level(data[7]), charging(data[7]),
        )
        pending?.finish()
    }

    private fun productName(vendorId: Int) = when (vendorId) {
        19786 -> "QCY MeloBuds Pro"
        23155 -> "QCY MeloBuds Neo"
        21020 -> "QCY MeloBuds"
        else -> "QCY"
    }

    private fun fmt(label: String, level: Int, charging: Boolean): String? {
        if (level <= 0 || level > 100) return null
        return "$label $level %" + if (charging) " ⚡" else ""
    }

    private fun showPopup(
        ctx: Context, name: String,
        left: Int, leftCharging: Boolean,
        right: Int, rightCharging: Boolean,
        box: Int, boxCharging: Boolean,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Earbuds popup", NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Shows battery when the earbuds case is opened"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
        val text = listOfNotNull(
            fmt("L", left, leftCharging),
            fmt("R", right, rightCharging),
            fmt("Case", box, boxCharging),
        ).joinToString("  ·  ").ifEmpty { "Earbuds nearby" }

        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(ctx, CHANNEL_ID)
        } else {
            android.app.Notification.Builder(ctx).setPriority(android.app.Notification.PRIORITY_HIGH)
        }
        builder
            .setSmallIcon(R.drawable.ic_stat_buds)
            .setContentTitle(name)
            .setContentText(text)
            .setCategory(android.app.Notification.CATEGORY_STATUS)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) builder.setTimeoutAfter(POPUP_TIMEOUT_MS)
        try {
            nm.notify(NOTIFICATION_ID, builder.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "notify failed", e)
        }
    }
}

class BudsScanReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BudsPopup.ACTION_SCAN_RESULT) return
        if (intent.hasExtra(BluetoothLeScanner.EXTRA_ERROR_CODE)) return
        val results: List<ScanResult> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(
                    BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java,
                )
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
            } ?: return
        // Keep the process alive while the overlay card is on screen.
        BudsPopup.onScanResults(context, results, goAsync())
    }
}

/** Re-arms the background scan after reboot, app update, or a Bluetooth connection. */
class BudsBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> BudsPopup.ensureScanning(context, force = true)
            // Exempt from Android's implicit-broadcast limits; used to re-arm
            // the scan if the system dropped it (e.g. Bluetooth toggled).
            android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED ->
                BudsPopup.ensureScanning(context, force = true)
        }
    }
}
