package com.httpkiwi.melocontrol

import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * AirPods-style card that slides up at the bottom of the screen, over any
 * app, when the earbuds case is opened. Like on iPhone it goes away on its
 * own: when the earbuds are taken out of the case, when they connect for
 * audio, or when the case is closed (advertising stops). While shown, a
 * short in-process BLE scan keeps the battery values live and detects
 * those events. Needs "Display over other apps".
 */
object BudsOverlay {
    private const val TAG = "BudsOverlay"
    const val MAX_SHOW_MS = 30_000L
    /** No advertisement for this long = case closed / earbuds gone. */
    private const val GONE_MS = 5_000L
    /** Small delay so the user still sees the change, like on iPhone. */
    private const val HIDE_DELAY_MS = 1_500L

    private val main = Handler(Looper.getMainLooper())
    private var dismissCurrent: (() -> Unit)? = null
    private var hideScheduled = false

    data class Item(val label: String, val level: Int, val charging: Boolean)

    fun canShow(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Settings.canDrawOverlays(ctx)

    /** Hides the card now if shown. */
    fun dismiss() {
        main.post { dismissCurrent?.invoke() }
    }

    /** Hides the card after a short delay (earbuds out / connected). */
    fun dismissSoon() {
        main.post {
            if (dismissCurrent == null || hideScheduled) return@post
            hideScheduled = true
            main.postDelayed({ dismissCurrent?.invoke() }, HIDE_DELAY_MS)
        }
    }

    fun parse(data: ByteArray): List<Item>? {
        if (data.size < 20) return null
        fun level(b: Byte) = b.toInt() and 0x7F
        fun charging(b: Byte) = (b.toInt() and 0x80) != 0
        return listOf(
            Item("L", level(data[5]), charging(data[5])),
            Item("R", level(data[6]), charging(data[6])),
            Item("Case", level(data[7]), charging(data[7])),
        )
    }

    /** Returns false if the overlay could not be shown (caller falls back). */
    fun show(
        ctx: Context,
        title: String,
        items: List<Item>,
        onDismiss: () -> Unit,
    ): Boolean {
        if (!canShow(ctx)) return false
        val app = ctx.applicationContext
        val wm = app.getSystemService(WindowManager::class.java) ?: return false

        fun dp(v: Int) = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), app.resources.displayMetrics,
        ).toInt()

        dismissCurrent?.invoke()
        hideScheduled = false

        val card = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(14), dp(24), dp(24))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F21C1B22"))
                cornerRadius = dp(28).toFloat()
            }
            elevation = dp(12).toFloat()
        }
        val close = TextView(app).apply {
            text = "✕"
            setTextColor(Color.parseColor("#B8B5C0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.END
        }
        card.addView(close, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        card.addView(TextView(app).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        })

        val row = LinearLayout(app).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, 0)
        }
        val valueViews = HashMap<String, TextView>()
        val columns = HashMap<String, View>()
        for (label in listOf("L", "R", "Case")) {
            val col = LinearLayout(app).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(14), 0, dp(14), 0)
            }
            col.addView(ImageView(app).apply {
                setImageResource(if (label == "Case") R.drawable.ic_case else R.drawable.ic_stat_buds)
                setColorFilter(Color.parseColor("#CFBCFF"))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            })
            col.addView(TextView(app).apply {
                text = label
                setTextColor(Color.parseColor("#B8B5C0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            })
            val value = TextView(app).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            col.addView(value)
            valueViews[label] = value
            columns[label] = col
            row.addView(col)
        }
        card.addView(row)

        fun render(list: List<Item>) {
            for ((label, view) in valueViews) {
                val item = list.firstOrNull { it.label == label && it.level in 1..100 }
                // The case often reports no level: hide its column then.
                columns[label]?.visibility = if (item == null) View.GONE else View.VISIBLE
                view.text = item?.let { "${it.level}%" + if (it.charging) " ⚡" else "" } ?: ""
                view.setTextColor(levelColor(item?.level ?: 100))
            }
        }
        render(items)

        val root = LinearLayout(app).apply {
            setPadding(dp(12), 0, dp(12), dp(24))
            addView(card, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }

        @Suppress("DEPRECATION")
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM }

        // Were the earbuds in the case (charging) when the card appeared?
        val budsInCaseAtStart = items.any { it.label != "Case" && it.charging }
        var lastSeen = SystemClock.elapsedRealtime()
        val watch = LiveWatch(app) { list ->
            lastSeen = SystemClock.elapsedRealtime()
            render(list)
            val budsCharging = list.any { it.label != "Case" && it.charging }
            if (budsInCaseAtStart && !budsCharging) dismissSoon() // taken out
        }
        val goneCheck = object : Runnable {
            override fun run() {
                if (SystemClock.elapsedRealtime() - lastSeen > GONE_MS) {
                    dismissCurrent?.invoke() // case closed
                } else {
                    main.postDelayed(this, 1_000L)
                }
            }
        }

        var finished = false
        lateinit var hide: () -> Unit
        hide = {
            if (!finished) {
                finished = true
                if (dismissCurrent === hide) dismissCurrent = null
                hideScheduled = false
                watch.stop()
                main.removeCallbacks(goneCheck)
                runCatching { onDismiss() }
                root.animate().translationY(root.height.toFloat() + dp(40)).alpha(0f)
                    .setDuration(220).withEndAction {
                        runCatching { wm.removeView(root) }
                    }.start()
            }
        }

        close.setOnClickListener { hide() }
        root.setOnClickListener {
            hide()
            runCatching {
                app.startActivity(
                    Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }

        return try {
            root.alpha = 0f
            root.translationY = dp(200).toFloat()
            wm.addView(root, params)
            dismissCurrent = hide
            root.animate().translationY(0f).alpha(1f).setDuration(280).start()
            if (watch.start()) main.postDelayed(goneCheck, GONE_MS)
            main.postDelayed({ hide() }, MAX_SHOW_MS)
            true
        } catch (e: Exception) {
            Log.w(TAG, "overlay failed", e)
            watch.stop()
            false
        }
    }

    private fun levelColor(level: Int): Int = when {
        level <= 15 -> Color.parseColor("#FF6B6B")
        level <= 30 -> Color.parseColor("#FFC857")
        else -> Color.WHITE
    }

    /** Short, fast BLE scan that only runs while the card is visible. */
    private class LiveWatch(
        private val ctx: Context,
        private val onData: (List<Item>) -> Unit,
    ) {
        private var callback: ScanCallback? = null

        fun start(): Boolean = try {
            val scanner = ctx.getSystemService(BluetoothManager::class.java)
                ?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            if (scanner == null) {
                false
            } else {
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val data = result.scanRecord
                            ?.getManufacturerSpecificData(BudsPopup.QCY_COMPANY_ID) ?: return
                        val list = parse(data) ?: return
                        main.post { onData(list) }
                    }
                }
                scanner.startScan(
                    listOf(
                        ScanFilter.Builder()
                            .setManufacturerData(BudsPopup.QCY_COMPANY_ID, ByteArray(0))
                            .build(),
                    ),
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    cb,
                )
                callback = cb
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "live scan failed", e)
            false
        }

        fun stop() {
            val cb = callback ?: return
            callback = null
            runCatching {
                ctx.getSystemService(BluetoothManager::class.java)
                    ?.adapter?.bluetoothLeScanner?.stopScan(cb)
            }
        }
    }
}
