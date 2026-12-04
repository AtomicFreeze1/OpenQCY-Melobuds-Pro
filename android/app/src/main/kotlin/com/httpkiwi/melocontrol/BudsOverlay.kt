package com.httpkiwi.melocontrol

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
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
 * app, when the earbuds case is opened. Needs "Display over other apps".
 */
object BudsOverlay {
    private const val TAG = "BudsOverlay"
    private const val SHOW_MS = 7_000L
    private var current: View? = null

    fun canShow(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && Settings.canDrawOverlays(ctx)

    data class Item(val label: String, val level: Int, val charging: Boolean)

    /** Returns false if the overlay could not be shown (caller falls back). */
    fun show(
        ctx: Context,
        title: String,
        items: List<Item>,
        pending: BroadcastReceiver.PendingResult?,
    ): Boolean {
        if (!canShow(ctx)) return false
        val app = ctx.applicationContext
        val wm = app.getSystemService(WindowManager::class.java) ?: return false
        val main = Handler(Looper.getMainLooper())

        fun dp(v: Int) = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), app.resources.displayMetrics,
        ).toInt()

        current?.let { runCatching { wm.removeView(it) } }

        val card = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(20), dp(24), dp(24))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F21C1B22"))
                cornerRadius = dp(28).toFloat()
            }
            elevation = dp(12).toFloat()
        }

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
        for (item in items) {
            val col = LinearLayout(app).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(14), 0, dp(14), 0)
            }
            col.addView(ImageView(app).apply {
                setImageResource(
                    if (item.label == "Case") R.drawable.ic_case else R.drawable.ic_stat_buds,
                )
                setColorFilter(Color.parseColor("#CFBCFF"))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            })
            col.addView(TextView(app).apply {
                text = item.label
                setTextColor(Color.parseColor("#B8B5C0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            })
            col.addView(TextView(app).apply {
                text = "${item.level} %" + if (item.charging) " ⚡" else ""
                setTextColor(levelColor(item.level))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            })
            row.addView(col)
        }
        card.addView(row)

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

        var finished = false
        fun dismiss() {
            if (finished) return
            finished = true
            root.animate().translationY(root.height.toFloat() + dp(40)).alpha(0f)
                .setDuration(220).withEndAction {
                    runCatching { wm.removeView(root) }
                    if (current === root) current = null
                    runCatching { pending?.finish() }
                }.start()
        }

        root.setOnClickListener {
            dismiss()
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
            current = root
            root.animate().translationY(0f).alpha(1f).setDuration(280).start()
            main.postDelayed({ dismiss() }, SHOW_MS)
            true
        } catch (e: Exception) {
            Log.w(TAG, "overlay failed", e)
            false
        }
    }

    private fun levelColor(level: Int): Int = when {
        level <= 15 -> Color.parseColor("#FF6B6B")
        level <= 30 -> Color.parseColor("#FFC857")
        else -> Color.WHITE
    }
}
