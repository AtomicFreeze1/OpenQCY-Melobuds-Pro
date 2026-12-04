package com.httpkiwi.melocontrol

import io.flutter.embedding.android.FlutterActivity

class MainActivity : FlutterActivity() {
    override fun onResume() {
        super.onResume()
        BudsPopup.ensureScanning(this)
    }
}
