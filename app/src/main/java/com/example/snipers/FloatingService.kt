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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.*
import kotlin.concurrent.thread
import kotlin.math.abs

data class AlertMessage(
    val price: String,
    val title: String,
    val url: String,
    val imageUrl: String,
    val time: String
)

class MessagesAdapter(
    private val items: MutableList<AlertMessage>,
    private val onClick: (AlertMessage) -> Unit
) : RecyclerView.Adapter<MessagesAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val img: ImageView = v.findViewById(R.id.msg_image)
        val price: TextView = v.findViewById(R.id.msg_price)
        val title: TextView = v.findViewById(R.id.msg_title)
        val time: TextView = v.findViewById(R.id.msg_time)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_message, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val m = items[position]
        holder.price.text = m.price
        holder.title.text = m.title
        holder.time.text = m.time
        if (m.imageUrl.isNotEmpty()) {
            holder.img.visibility = View.VISIBLE
            holder.img.load(m.imageUrl) { crossfade(false) }
        } else {
            holder.img.visibility = View.GONE
        }
        holder.itemView.setOnClickListener { onClick(m) }
    }

    override fun getItemCount(): Int = items.size
}

class FloatingService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: View
    private lateinit var toastView: View
    private lateinit var chatView: View
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var toastParams: WindowManager.LayoutParams
    private lateinit var chatParams: WindowManager.LayoutParams
    private lateinit var badgeView: TextView
    private lateinit var emptyHint: TextView
    private lateinit var adapter: MessagesAdapter

    private val messages = mutableListOf<AlertMessage>()
    private var unreadCount = 0
    private var isChatOpen = false
    private var currentToastUrl = ""

    private val mainHandler = Handler(Looper.getMainLooper())
    private var serverSocket: ServerSocket? = null
    private var hideToastRunnable: Runnable? = null
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        // 1. Bubble View
        bubbleView = LayoutInflater.from(this).inflate(R.layout.bubble_layout, null)
        badgeView = bubbleView.findViewById(R.id.bubble_badge)
        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 16
            y = 320
        }
        setupBubbleTouch()
        windowManager.addView(bubbleView, bubbleParams)

        // 2. Mini Toast Card (pops right next to bubble)
        toastView = LayoutInflater.from(this).inflate(R.layout.alert_card_layout, null)
        toastParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        toastView.findViewById<TextView>(R.id.toast_close).setOnClickListener { hideToast() }
        toastView.setOnClickListener {
            openUrl(currentToastUrl)
            hideToast()
        }

        // 3. Full Chat Window
        chatView = LayoutInflater.from(this).inflate(R.layout.chat_window_layout, null)
        chatParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        emptyHint = chatView.findViewById(R.id.empty_hint)
        val rv = chatView.findViewById<RecyclerView>(R.id.chat_recycler)
        adapter = MessagesAdapter(messages) { msg -> openUrl(msg.url) }
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        chatView.findViewById<TextView>(R.id.btn_minimize).setOnClickListener { closeChat() }
        chatView.findViewById<TextView>(R.id.btn_clear).setOnClickListener {
            messages.clear()
            adapter.notifyDataSetChanged()
            emptyHint.visibility = View.VISIBLE
        }

        startLocalServer()
    }

    private fun setupBubbleTouch() {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        bubbleView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = bubbleParams.x
                    initY = bubbleParams.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    bubbleParams.x = initX + dx
                    bubbleParams.y = initY + dy
                    windowManager.updateViewLayout(bubbleView, bubbleParams)
                    if (toastView.parent != null) updateToastPosition()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleChat()
                    true
                }
                else -> false
            }
        }
    }

    private fun toggleChat() {
        if (isChatOpen) closeChat() else openChat()
    }

    private fun openChat() {
        hideToast()
        unreadCount = 0
        updateBadge()
        emptyHint.visibility = if (messages.isEmpty()) View.VISIBLE else View.GONE
        if (chatView.parent == null) {
            windowManager.addView(chatView, chatParams)
        }
        isChatOpen = true
    }

    private fun closeChat() {
        if (chatView.parent != null) {
            windowManager.removeView(chatView)
        }
        isChatOpen = false
    }

    private fun updateBadge() {
        if (unreadCount > 0 && !isChatOpen) {
            badgeView.text = if (unreadCount > 99) "99+" else unreadCount.toString()
            badgeView.visibility = View.VISIBLE
        } else {
            badgeView.visibility = View.GONE
        }
    }

    private fun updateToastPosition() {
        val screenW = resources.displayMetrics.widthPixels
        val toastW = (260 * resources.displayMetrics.density).toInt()
        toastParams.y = bubbleParams.y
        toastParams.x = if (bubbleParams.x < screenW / 2) {
            bubbleParams.x + (64 * resources.displayMetrics.density).toInt()
        } else {
            (bubbleParams.x - toastW).coerceAtLeast(10)
        }
        if (toastView.parent != null) {
            windowManager.updateViewLayout(toastView, toastParams)
        }
    }

    private fun onNewAlert(json: JSONObject) {
        val msg = AlertMessage(
            price = json.optString("price", ""),
            title = json.optString("title", ""),
            url = json.optString("url", ""),
            imageUrl = json.optString("image_url", ""),
            time = timeFmt.format(Date())
        )
        messages.add(0, msg)
        if (messages.size > 100) messages.removeAt(messages.size - 1)
        adapter.notifyItemInserted(0)
        emptyHint.visibility = View.GONE

        if (!isChatOpen) {
            unreadCount++
            updateBadge()
            showToastNextToBubble(msg)
        }
    }

    private fun showToastNextToBubble(msg: AlertMessage) {
        currentToastUrl = msg.url
        toastView.findViewById<TextView>(R.id.toast_price).text = msg.price
        toastView.findViewById<TextView>(R.id.toast_title).text = msg.title
        val img = toastView.findViewById<ImageView>(R.id.toast_image)
        if (msg.imageUrl.isNotEmpty()) {
            img.visibility = View.VISIBLE
            img.load(msg.imageUrl) { crossfade(false) }
        } else {
            img.visibility = View.GONE
        }

        updateToastPosition()
        if (toastView.parent == null) {
            windowManager.addView(toastView, toastParams)
        } else {
            windowManager.updateViewLayout(toastView, toastParams)
        }

        hideToastRunnable?.let { mainHandler.removeCallbacks(it) }
        hideToastRunnable = Runnable { hideToast() }
        mainHandler.postDelayed(hideToastRunnable!!, 6500)
    }

    private fun hideToast() {
        if (toastView.parent != null) {
            windowManager.removeView(toastView)
        }
    }

    private fun openUrl(url: String) {
        if (url.isNotEmpty()) {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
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
                            mainHandler.post { onNewAlert(json) }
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

    private fun startForegroundNotification() {
        val channelId = "sniper_bubble_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Sniper Bubble", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Sniper Bubble v2 Ready")
            .setContentText("Listening on 127.0.0.1:9999")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
        startForeground(1, notif)
    }

    override fun onDestroy() {
        serverSocket?.close()
        if (bubbleView.parent != null) windowManager.removeView(bubbleView)
        hideToast()
        closeChat()
        super.onDestroy()
    }
}
