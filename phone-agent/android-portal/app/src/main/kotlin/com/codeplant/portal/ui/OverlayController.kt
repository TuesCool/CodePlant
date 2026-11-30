package com.codeplant.portal.ui

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Native Accessibility Overlay Floating Stop Pill (TYPE_ACCESSIBILITY_OVERLAY).
 * - Requires ZERO extra system overlay permission on MI14 / HyperOS!
 * - Floats over WeChat & any foreground app during task execution.
 * - Tapping "停止" immediately cancels running macros + LLM HTTP requests (<200ms).
 * - Automatically hides right before taking screenshots so it never obstructs vision.
 */
object OverlayController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var statusText: TextView? = null
    private var onStopCallback: (() -> Unit)? = null

    fun show(service: AccessibilityService, label: String, onStop: () -> Unit) {
        onStopCallback = onStop
        mainHandler.post {
            runCatching {
                val manager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm = manager
                if (rootView != null) {
                    statusText?.text = label.take(26)
                    rootView?.visibility = View.VISIBLE
                    return@post
                }

                val density = service.resources.displayMetrics.density
                fun dp(v: Int): Int = (v * density).toInt()

                val container = LinearLayout(service).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(7), dp(8), dp(7))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#EE14161C"))
                        cornerRadius = dp(24).toFloat()
                        setStroke(dp(1), Color.parseColor("#FF5A26"))
                    }
                    elevation = dp(8).toFloat()
                }

                val dot = View(service).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor("#2EE59D"))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                        marginEnd = dp(8)
                    }
                }

                val tv = TextView(service).apply {
                    text = label.take(26)
                    setTextColor(Color.parseColor("#F2EFE9"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(10) }
                }

                val stopBtn = TextView(service).apply {
                    text = "■ 停止"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#FF4D4F"))
                        cornerRadius = dp(16).toFloat()
                    }
                    setOnClickListener {
                        tv.text = "正在急停..."
                        onStopCallback?.invoke()
                        mainHandler.postDelayed({ hide() }, 600L)
                    }
                }

                container.addView(dot)
                container.addView(tv)
                container.addView(stopBtn)

                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(44)
                }

                manager.addView(container, lp)
                rootView = container
                statusText = tv
            }
        }
    }

    fun updateStatus(label: String) {
        mainHandler.post {
            statusText?.text = label.take(26)
        }
    }

    fun setTemporarilyHidden(hidden: Boolean) {
        mainHandler.post {
            rootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        }
    }

    fun hide() {
        mainHandler.post {
            runCatching {
                rootView?.let { wm?.removeViewImmediate(it) }
            }
            rootView = null
            statusText = null
        }
    }
}
