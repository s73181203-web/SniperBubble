package com.example.snipers

import android.app.*
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.*
import android.view.*
import android.widget.ImageView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import coil.load
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import kotlin.concurrent.thread

class FloatingService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: View
    private lateinit var cardView: View
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var cardParams: WindowManager.LayoutParams
    private val mainHandler = Handler(Looper.getMainLooper())
    private var serverSocket: ServerSocket? = null
    private var hideRunnable: Runnable? = null
    private var currentUrl: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        bubbleView = LayoutInflater.from(this).inflate(R.layout.bubble_layout, null)
        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20
            y = 350
        }

        setupBubbleDrag()
        windowManager.addView(bubbleView, bubbleParams)

        cardView = LayoutInflater.from(this).inflate(R.layout.alert_card_layout, null)
        cardParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 120
        }

        cardView.findViewById<TextView>(R.id.btn_close).setOnClickListener {
            hideCard()
        }

        cardView.setOnClickListener {
            if (currentUrl.isNotEmpty()) {
                val i = Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(i)
            }
            hideCard()
        }

        startLocalServer()
    }

    private fun setupBubbleDrag() {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f

        bubbleView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = bubbleParams.x
                    initY = bubbleParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    bubbleParams.x = initX + (event.rawX - touchX).toInt()
                    bubbleParams.y = initY + (event.rawY - touchY).toInt()
                    windowManager.updateViewLayout(bubbleView, bubbleParams)
                    true
                }
                else -> false
            }
        }
    }

    private fun startLocalServer() {
        thread(isDaemon = true) {
            try {
                serverSocket = ServerSocket(9999)
                while (!Thread.currentThread().isInterrupted) {
                    val client = serverSocket?.accept() ?: break
                    try {
                        val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                        var contentLength = 0
                        var line: String?
                        while (reader.readLine().also { line = it } != null && line!!.isNotEmpty()) {
                            if (line!!.lowercase().startsWith("content-length:")) {
                                contentLength = line!!.substring(15).trim().toInt()
                            }
                        }
                        if (contentLength > 0) {
                            val chars = CharArray(contentLength)
                            reader.read(chars, 0, contentLength)
                            val json = JSONObject(String(chars))
                            mainHandler.post { showAlertCard(json) }
                        }
                        client.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                        client.close()
                    } catch (_: Exception) {
                        client.close()
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun showAlertCard(json: JSONObject) {
        val price = json.optString("price", "")
        val title = json.optString("title", "")
        val imageUrl = json.optString("image_url", "")
        currentUrl = json.optString("url", "")

        cardView.findViewById<TextView>(R.id.item_price).text = price
        cardView.findViewById<TextView>(R.id.item_title).text = title
        val img = cardView.findViewById<ImageView>(R.id.item_image)
        if (imageUrl.isNotEmpty()) {
            img.visibility = View.VISIBLE
            img.load(imageUrl)
        } else {
            img.visibility = View.GONE
        }

        if (cardView.parent == null) {
            windowManager.addView(cardView, cardParams)
        } else {
            windowManager.updateViewLayout(cardView, cardParams)
        }

        hideRunnable?.let { mainHandler.removeCallbacks(it) }
        hideRunnable = Runnable { hideCard() }
        mainHandler.postDelayed(hideRunnable!!, 10_000)
    }

    private fun hideCard() {
        if (cardView.parent != null) {
            windowManager.removeView(cardView)
        }
    }

    private fun startForegroundNotification() {
        val channelId = "sniper_bubble_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Sniper Bubble", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Sniper Ready")
            .setContentText("Listening on 127.0.0.1:9999")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
        startForeground(1, notif)
    }

    override fun onDestroy() {
        serverSocket?.close()
        if (bubbleView.parent != null) windowManager.removeView(bubbleView)
        hideCard()
        super.onDestroy()
    }
}
