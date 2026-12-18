package com.example.jarvis

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

class FloatingOrbService : Service() {
    private lateinit var windowManager: WindowManager
    private lateinit var orb: OrbView
    private lateinit var commandBar: LinearLayout
    private lateinit var commandInput: EditText
    private lateinit var root: LinearLayout
    private lateinit var params: WindowManager.LayoutParams
    private var overlayAdded = false
    private var expanded = false
    private var dragging = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var downX = 0
    private var downY = 0
    private var pulseAnimator: ObjectAnimator? = null
    private val pulseReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_PULSE) pulse()
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ContextCompat.registerReceiver(
            this,
            pulseReceiver,
            IntentFilter(ACTION_PULSE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        createOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PULSE -> pulse()
        }
        return START_STICKY
    }

    private fun createOverlay() {
        orb = OrbView(this).apply {
            contentDescription = "JARVIS floating assistant. Tap to open commands; double-tap to toggle listening."
            isClickable = true
        }
        commandInput = EditText(this).apply {
            hint = "Ask JARVIS..."
            setSingleLine(true)
            textSize = 14f
            setTextColor(0xFFFFF8E1.toInt())
            setHintTextColor(0xFFB7A978.toInt())
            background = roundedBackground(0xFF292315.toInt(), 16)
            setPadding(14, 0, 12, 0)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                    sendCommand()
                    true
                } else {
                    false
                }
            }
        }

        val listenButton = actionButton("MIC") {
            commandInput.clearFocus()
            ContextCompat.startForegroundService(
                this,
                Intent(this, WakeWordService::class.java).setAction(WakeWordService.ACTION_CAPTURE_COMMAND)
            )
        }
        val sendButton = actionButton("SEND", ::sendCommand)
        val closeButton = actionButton("×", ::collapse)
        commandBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBackground(0xEE17140D.toInt(), 22)
            setPadding(8, 6, 8, 6)
            visibility = View.GONE
            addView(commandInput, LinearLayout.LayoutParams(184, 44))
            addView(listenButton, buttonParams())
            addView(sendButton, buttonParams())
            addView(closeButton, buttonParams())
        }

        root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            addView(orb, LinearLayout.LayoutParams(60, 60))
            addView(commandBar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = 8 })
        }

        val overlayType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 14
            y = resources.displayMetrics.heightPixels / 2
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
                if (!dragging) expand()
                return true
            }

            override fun onDoubleTap(event: MotionEvent): Boolean {
                ContextCompat.startForegroundService(
                    this@FloatingOrbService,
                    Intent(this@FloatingOrbService, WakeWordService::class.java)
                        .setAction(WakeWordService.ACTION_TOGGLE_LISTENING)
                )
                pulse()
                return true
            }
        })

        orb.setOnTouchListener { _, event ->
            gestures.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = false
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downX = params.x
                    downY = params.y
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(event.rawX - downRawX) > 8 ||
                        kotlin.math.abs(event.rawY - downRawY) > 8
                    ) dragging = true
                    if (dragging) {
                        params.x = downX + (event.rawX - downRawX).toInt()
                        params.y = downY + (event.rawY - downRawY).toInt()
                        updateOverlay()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) snapToNearestEdge()
            }
            true
        }

        try {
            windowManager.addView(root, params)
            overlayAdded = true
        } catch (_: SecurityException) {
            stopSelf()
        }
    }

    private fun expand() {
        if (expanded) {
            collapse()
            return
        }
        expanded = true
        commandBar.visibility = View.VISIBLE
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        updateOverlay()
        commandInput.requestFocus()
        commandInput.post {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(commandInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun collapse() {
        expanded = false
        commandBar.visibility = View.GONE
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(commandInput.windowToken, 0)
        commandInput.clearFocus()
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        updateOverlay()
    }

    private fun sendCommand() {
        val text = commandInput.text.toString().trim()
        if (text.isEmpty()) return
        sendBroadcast(Intent(MainActivity.ACTION_OVERLAY_COMMAND)
            .setPackage(packageName)
            .putExtra(MainActivity.EXTRA_COMMAND, text))
        commandInput.text.clear()
        commandInput.clearFocus()
    }

    private fun snapToNearestEdge() {
        val availableWidth = resources.displayMetrics.widthPixels
        root.post {
            val maxX = (availableWidth - root.width).coerceAtLeast(0)
            val targetX = if (params.x + root.width / 2 < availableWidth / 2) 8 else maxX - 8
            val animator = android.animation.ValueAnimator.ofInt(params.x, targetX).apply {
                duration = 180
                addUpdateListener {
                    params.x = it.animatedValue as Int
                    updateOverlay()
                }
            }
            animator.start()
        }
    }

    private fun updateOverlay() {
        if (!overlayAdded) return
        try {
            windowManager.updateViewLayout(root, params)
        } catch (_: IllegalArgumentException) {
            overlayAdded = false
        }
    }

    private fun pulse() {
        pulseAnimator?.cancel()
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            orb,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.22f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.22f, 1f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.72f, 1f)
        ).apply {
            duration = 550
            start()
        }
    }

    private fun actionButton(label: String, action: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 11f
        setTextColor(0xFFFBBF24.toInt())
        gravity = Gravity.CENTER
        setPadding(9, 8, 9, 8)
        setOnClickListener { action() }
    }

    private fun buttonParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        44
    )

    private fun roundedBackground(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp * resources.displayMetrics.density
    }

    override fun onDestroy() {
        pulseAnimator?.cancel()
        unregisterReceiver(pulseReceiver)
        if (overlayAdded) {
            windowManager.removeView(root)
            overlayAdded = false
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private class OrbView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val radius = minOf(width, height) * 0.47f
            paint.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(0x99FBBF24.toInt(), 0x66F59E0B, 0x00F59E0B),
                floatArrayOf(0.52f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, radius, paint)
            paint.shader = null
            paint.color = 0xFFF59E0B.toInt()
            canvas.drawCircle(cx, cy, radius * 0.62f, paint)
            paint.color = 0xFFFBBF24.toInt()
            canvas.drawCircle(cx, cy, radius * 0.43f, paint)
            paint.color = 0xFFFFF3C4.toInt()
            canvas.drawCircle(cx, cy, radius * 0.18f, paint)
        }
    }

    companion object {
        const val ACTION_PULSE = "com.example.jarvis.action.PULSE_ORB"
    }
}
