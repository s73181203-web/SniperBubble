package com.example.snipers

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.*
import android.view.*
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import kotlin.concurrent.thread
import kotlin.math.abs

data class AlertMessage(
    val id: String,
    val price: String,
    val title: String,
    val url: String,
    val imageUrl: String,
    val time: String,
    var read: Boolean = false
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

    private val ntfyTopicUrl = "https://ntfy.sh/saif_sniper_9999/json"
    private val prefsName = "sniper_bubble_prefs"
    private val keyMessages = "saved_messages"

    private lateinit var windowManager: WindowManager
    private lateinit var bubbleView: View
    private lateinit var toastStackView: LinearLayout
    private lateinit var chatView: View
    private lateinit var recyclerView: RecyclerView
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var toastParams: WindowManager.LayoutParams
    private lateinit var chatParams: WindowManager.LayoutParams
    private lateinit var badgeView: TextView
    private lateinit var emptyHint: TextView
    private lateinit var adapter: MessagesAdapter

    private val messages = mutableListOf<AlertMessage>()
    private var unreadCount = 0
    private var isChatOpen = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var serverSocket: ServerSocket? = null
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var toneGen: ToneGenerator? = null

    private val homeKeyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_CLOSE_SYSTEM_DIALOGS && isChatOpen) {
                closeChat()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        // صوت إشعار جديد أعلى وأوضح (TONE_PROP_ACK) على قناة الميديا عشان يكون مسموع دايماً
        try {
            toneGen = ToneGenerator(AudioManager.STREAM_MUSIC, 95)
        } catch (_: Exception) {}

        val filter = IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(homeKeyReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(homeKeyReceiver, filter)
            }
        } catch (_: Exception) {}

        loadMessages()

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
        safeAddView(bubbleView, bubbleParams)

        // 2. Stacked Toast Container
        toastStackView = LayoutInflater.from(this).inflate(R.layout.alert_stack_layout, null) as LinearLayout
        toastParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        // 3. Chat Window
        chatView = LayoutInflater.from(this).inflate(R.layout.chat_window_layout, null)
        chatParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        chatView.isFocusableInTouchMode = true
        chatView.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                closeChat()
                true
            } else {
                false
            }
        }
        chatView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE && isChatOpen) {
                closeChat()
                true
            } else {
                false
            }
        }

        emptyHint = chatView.findViewById(R.id.empty_hint)
        recyclerView = chatView.findViewById(R.id.chat_recycler)
        adapter = MessagesAdapter(messages) { msg ->
            msg.read = true
            saveMessages()
            openUrl(msg.url)
            closeChat()
        }
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter
        updateBadge()

        chatView.findViewById<TextView>(R.id.btn_minimize).setOnClickListener { closeChat() }
        chatView.findViewById<TextView>(R.id.btn_clear).setOnClickListener {
            messages.clear()
            unreadCount = 0
            saveMessages()
            updateBadge()
            adapter.notifyDataSetChanged()
            emptyHint.visibility = View.VISIBLE
        }

        startLocalServer()
        startCloudListener()
    }

    private fun safeAddView(view: View, params: WindowManager.LayoutParams) {
        try {
            if (view.parent == null) windowManager.addView(view, params)
        } catch (_: Exception) {}
    }

    private fun safeRemoveView(view: View) {
        try {
            if (view.parent != null) windowManager.removeView(view)
        } catch (_: Exception) {}
    }

    private fun safeUpdateView(view: View, params: WindowManager.LayoutParams) {
        try {
            if (view.parent != null) windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {}
    }

    private fun saveMessages() {
        try {
            val arr = JSONArray()
            messages.take(100).forEach { m ->
                arr.put(JSONObject().apply {
                    put("id", m.id)
                    put("price", m.price)
                    put("title", m.title)
                    put("url", m.url)
                    put("imageUrl", m.imageUrl)
                    put("time", m.time)
                    put("read", m.read)
                })
            }
            getSharedPreferences(prefsName, MODE_PRIVATE)
                .edit()
                .putString(keyMessages, arr.toString())
                .apply()
        } catch (_: Exception) {}
    }

    private fun loadMessages() {
        try {
            val raw = getSharedPreferences(prefsName, MODE_PRIVATE).getString(keyMessages, null) ?: return
            val arr = JSONArray(raw)
            messages.clear()
            var unread = 0
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val read = o.optBoolean("read", true)
                if (!read) unread++
                messages.add(
                    AlertMessage(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        price = o.optString("price", ""),
                        title = o.optString("title", ""),
                        url = o.optString("url", ""),
                        imageUrl = o.optString("imageUrl", ""),
                        time = o.optString("time", ""),
                        read = read
                    )
                )
            }
            unreadCount = unread
        } catch (_: Exception) {}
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
                    safeUpdateView(bubbleView, bubbleParams)
                    if (toastStackView.parent != null) updateToastPosition()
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
        clearToastStack()
        unreadCount = 0
        messages.forEach { it.read = true }
        saveMessages()
        updateBadge()
        emptyHint.visibility = if (messages.isEmpty()) View.VISIBLE else View.GONE
        safeAddView(chatView, chatParams)
        chatView.requestFocus()
        isChatOpen = true
        if (messages.isNotEmpty()) {
            recyclerView.post { recyclerView.scrollToPosition(0) }
        }
    }

    private fun closeChat() {
        safeRemoveView(chatView)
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
            bubbleParams.x + (56 * resources.displayMetrics.density).toInt()
        } else {
            (bubbleParams.x - toastW).coerceAtLeast(10)
        }
        safeUpdateView(toastStackView, toastParams)
    }

    private fun playLoudAlertSound() {
        try {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(45, 180))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(45)
            }
        } catch (_: Exception) {}

        try {
            toneGen?.startTone(ToneGenerator.TONE_PROP_ACK, 140)
        } catch (_: Exception) {}
    }

    private fun onNewAlert(json: JSONObject) {
        val msg = AlertMessage(
            id = UUID.randomUUID().toString(),
            price = json.optString("price", ""),
            title = json.optString("title", ""),
            url = json.optString("url", ""),
            imageUrl = json.optString("image_url", ""),
            time = timeFmt.format(Date()),
            read = isChatOpen
        )
        messages.add(0, msg)
        if (messages.size > 100) messages.removeAt(messages.size - 1)
        saveMessages()
        adapter.notifyItemInserted(0)
        emptyHint.visibility = View.GONE

        playLoudAlertSound()

        if (isChatOpen) {
            recyclerView.scrollToPosition(0)
        } else {
            unreadCount++
            updateBadge()
            pushStackedToast(msg)
        }
    }

    private fun pushStackedToast(msg: AlertMessage) {
        val card = LayoutInflater.from(this).inflate(R.layout.alert_card_layout, toastStackView, false)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = (5 * resources.displayMetrics.density).toInt()
        }
        card.layoutParams = lp

        card.findViewById<TextView>(R.id.toast_price).text = msg.price
        card.findViewById<TextView>(R.id.toast_title).text = msg.title
        val img = card.findViewById<ImageView>(R.id.toast_image)
        if (msg.imageUrl.isNotEmpty()) {
            img.visibility = View.VISIBLE
            img.load(msg.imageUrl) { crossfade(false) }
        } else {
            img.visibility = View.GONE
        }

        val removeCardSafe = {
            mainHandler.post {
                try {
                    if (card.parent != null) {
                        toastStackView.removeView(card)
                    }
                    if (toastStackView.childCount == 0) {
                        safeRemoveView(toastStackView)
                    }
                } catch (_: Exception) {}
            }
        }

        val markRead = {
            if (!msg.read) {
                msg.read = true
                unreadCount = (unreadCount - 1).coerceAtLeast(0)
                saveMessages()
                updateBadge()
            }
        }

        card.findViewById<TextView>(R.id.toast_close).setOnClickListener {
            markRead()
            removeCardSafe()
        }

        var downX = 0f
        var downY = 0f
        var isSwiping = false
        val dismissThreshold = 75 * resources.displayMetrics.density

        card.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    isSwiping = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        isSwiping = true
                        v.translationX = dx
                        v.translationY = dy
                        v.alpha = (1f - (maxOf(abs(dx), abs(dy)) / (dismissThreshold * 2f))).coerceIn(0.2f, 1f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (isSwiping && (abs(dx) > dismissThreshold || abs(dy) > dismissThreshold)) {
                        markRead()
                        removeCardSafe()
                    } else if (!isSwiping) {
                        markRead()
                        openUrl(msg.url)
                        removeCardSafe()
                    } else {
                        v.animate().translationX(0f).translationY(0f).alpha(1f).setDuration(120).start()
                    }
                    true
                }
                else -> false
            }
        }

        if (toastStackView.childCount >= 6) {
            toastStackView.removeViewAt(toastStackView.childCount - 1)
        }
        toastStackView.addView(card, 0)

        updateToastPosition()
        safeAddView(toastStackView, toastParams)
    }

    private fun clearToastStack() {
        try {
            toastStackView.removeAllViews()
        } catch (_: Exception) {}
        safeRemoveView(toastStackView)
    }

    private fun openUrl(url: String) {
        if (url.isBlank()) return
        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url.trim())).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
        } catch (_: Exception) {}
    }

    private fun startLocalServer() {
        thread(isDaemon = true) {
            try {
                serverSocket = ServerSocket(9999)
                while (!Thread.currentThread().isInterrupted) {
                    val client = serverSocket?.accept() ?: break
                    thread(isDaemon = true) {
                        try {
                            client.soTimeout = 1500
                            val input = client.getInputStream()
                            val headerBuf = StringBuilder()
                            var prev = -1
                            var cur: Int
                            while (input.read().also { cur = it } != -1) {
                                headerBuf.append(cur.toChar())
                                if (headerBuf.length >= 4 && headerBuf.endsWith("\r\n\r\n")) break
                                prev = cur
                            }
                            val headerStr = headerBuf.toString()
                            val clMatch = Regex("content-length:\\s*(\\d+)", RegexOption.IGNORE_CASE).find(headerStr)
                            val contentLength = clMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            if (contentLength > 0) {
                                val bodyBytes = ByteArray(contentLength)
                                var readTotal = 0
                                while (readTotal < contentLength) {
                                    val r = input.read(bodyBytes, readTotal, contentLength - readTotal)
                                    if (r == -1) break
                                    readTotal += r
                                }
                                val json = JSONObject(String(bodyBytes, 0, readTotal, Charsets.UTF_8))
                                mainHandler.post { onNewAlert(json) }
                            }
                            val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray()
                            client.getOutputStream().write(resp)
                            client.getOutputStream().flush()
                        } catch (_: Exception) {
                        } finally {
                            try { client.close() } catch (_: Exception) {}
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun startCloudListener() {
        thread(isDaemon = true) {
            while (!Thread.currentThread().isInterrupted) {
                try {
                    val conn = URL(ntfyTopicUrl).openConnection() as HttpURLConnection
                    conn.connectTimeout = 10000
                    conn.readTimeout = 0
                    val reader = BufferedReader(InputStreamReader(conn.inputStream))
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        if (line!!.isBlank()) continue
                        val outer = JSONObject(line!!)
                        if (outer.optString("event") == "message") {
                            val msgStr = outer.optString("message", "")
                            if (msgStr.startsWith("{")) {
                                val payload = JSONObject(msgStr)
                                mainHandler.post { onNewAlert(payload) }
                            }
                        }
                    }
                    conn.disconnect()
                } catch (_: Exception) {
                    Thread.sleep(3000)
                }
            }
        }
    }

    private fun startForegroundNotification() {
        val channelId = "sniper_bubble_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Sniper Bubble", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Sniper Bubble v6 (Saved + Fixed)")
            .setContentText("Listening: Local 9999 & Cloud ntfy")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
        startForeground(1, notif)
    }

    override fun onDestroy() {
        try { unregisterReceiver(homeKeyReceiver) } catch (_: Exception) {}
        toneGen?.release()
        try { serverSocket?.close() } catch (_: Exception) {}
        safeRemoveView(bubbleView)
        clearToastStack()
        closeChat()
        super.onDestroy()
    }
}
