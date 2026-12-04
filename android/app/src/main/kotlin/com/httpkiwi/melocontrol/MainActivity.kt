package com.httpkiwi.melocontrol

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity

class MainActivity : FlutterActivity() {
    override fun onResume() {
        super.onResume()
        BudsPopup.ensureScanning(this)
        askOverlayPermissionOnce()
    }

    /** Opens the "Display over other apps" screen once, for the popup card. */
    private fun askOverlayPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (Settings.canDrawOverlays(this)) return
        val prefs = getSharedPreferences("buds_popup", Context.MODE_PRIVATE)
        if (prefs.getBoolean("overlay_asked", false)) return
        prefs.edit().putBoolean("overlay_asked", true).apply()
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
        }
    }
}
