package com.yogi.patro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import java.util.Calendar
import java.util.TimeZone

/**
 * Today's BS date and the time, always in the notification panel (optional).
 * There is no background service: the clock ticks by itself (TextClock) and the date is renewed at midnight.
 */
object StatusDate {
    private const val CHANNEL = "today"
    private const val ID = 2

    val on: Boolean get() = try { Store.bool("status_date", false) } catch (_: Throwable) { false }

    fun allowed(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return Build.VERSION.SDK_INT < 24 || nm.areNotificationsEnabled()
    }

    /** Shows, renews or removes the notice, off the main thread. */
    fun update(ctx: Context, done: () -> Unit = {}) {
        val app = ctx.applicationContext
        Thread {
            try {
                Store.init(app)
                post(app)
            } catch (_: Throwable) {
            }
            done()
        }.start()
    }

    private fun post(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!on) { nm.cancel(ID); return }
        if (!allowed(ctx)) return
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Today's date and time", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
        val day = Bs.todayEpoch()
        val b = Bs.fromEpoch(day) ?: return
        val ad = Bs.adFromEpoch(day)
        val info = try { Patro.day(day) } catch (_: Throwable) { null }
        val title = Bs.format(b) + ", " + Bs.dayName(Bs.weekday(day))
        val adText = "${ad.d} ${Bs.AD_MONTHS[ad.m - 1].take(3)} ${ad.y}"
        val tithi = info?.tithiText() ?: ""
        val fest = info?.fests?.firstOrNull()?.let { it.emoji + " " + it.name() }
        val line = listOfNotNull(fest ?: info?.let { Astro.tithiName(it.tithi) }, adText).joinToString(" · ")

        val small = RemoteViews(ctx.packageName, R.layout.notif_small)
        small.setTextViewText(R.id.n_title, title)
        small.setTextViewText(R.id.n_line, line)
        val large = RemoteViews(ctx.packageName, R.layout.notif_big)
        large.setTextViewText(R.id.n_title, title)
        large.setTextViewText(R.id.n_line, listOf(tithi, adText).filter { it.isNotEmpty() }.joinToString("\n"))
        large.setTextViewText(R.id.n_fest, fest ?: "")
        large.setViewVisibility(R.id.n_fest, if (fest != null) View.VISIBLE else View.GONE)

        val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        // Android 14 and later let people swipe away even fixed notices: put it back
        val again = PendingIntent.getBroadcast(ctx, 3, Intent(ctx, AlarmReceiver::class.java).setAction(AlarmReceiver.ACTION_AGAIN),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setContentTitle(title)
            .setContentText(line)
            .setCustomContentView(small)
            .setCustomBigContentView(large)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setContentIntent(open)
            .setDeleteIntent(again)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (Build.VERSION.SDK_INT >= 23) n.setSmallIcon(IconCompat.createWithBitmap(dayBitmap(ctx, b.d))) else n.setSmallIcon(R.drawable.ic_stat)
        nm.notify(ID, n.build())
    }

    /** today's BS day number as a white icon for the status bar */
    fun dayBitmap(ctx: Context, d: Int): Bitmap {
        val s = (24 * ctx.resources.displayMetrics.density).toInt().coerceAtLeast(24)
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
            textSize = s * 0.86f
        }
        val text = Bs.num(d)
        val w = p.measureText(text)
        if (w > s * 0.98f) p.textSize = p.textSize * s * 0.98f / w
        val r = android.graphics.Rect()
        p.getTextBounds(text, 0, text.length, r)
        Canvas(bmp).drawText(text, s / 2f, s / 2f - r.exactCenterY(), p)
        return bmp
    }

    /** "२:०५", Nepal time */
    fun clock(): String {
        val c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kathmandu"))
        val hour = c.get(Calendar.HOUR).let { if (it == 0) 12 else it }
        val min = c.get(Calendar.MINUTE)
        return Bs.num(hour) + ":" + (if (min < 10) Bs.num(0) else "") + Bs.num(min)
    }
}

/** Quick Settings tile: date and time, renewed each time the control panel is opened and every minute while it is open. */
@RequiresApi(24)
class PatroTile : TileService() {
    private val h = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            show()
            h.postDelayed(this, 60000 - System.currentTimeMillis() % 60000 + 50)
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        Store.init(this)
        h.removeCallbacks(tick)
        tick.run()
    }

    override fun onStopListening() {
        h.removeCallbacks(tick)
        super.onStopListening()
    }

    override fun onDestroy() {
        h.removeCallbacks(tick)
        super.onDestroy()
    }

    private fun show() {
        try {
            val t = qsTile ?: return
            val day = Bs.todayEpoch()
            val b = Bs.fromEpoch(day) ?: return
            t.icon = Icon.createWithBitmap(StatusDate.dayBitmap(this, b.d))
            t.label = Bs.num(b.d) + " " + Bs.monthName(b.m) + " · " + StatusDate.clock()
            if (Build.VERSION.SDK_INT >= 29) t.subtitle = Bs.dayName(Bs.weekday(day))
            t.contentDescription = Bs.format(b) + ", " + Bs.dayName(Bs.weekday(day))
            t.state = Tile.STATE_ACTIVE
            t.updateTile()
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    override fun onClick() {
        super.onClick()
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= 34)
                startActivityAndCollapse(PendingIntent.getActivity(this, 4, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            else startActivityAndCollapse(i)
        } catch (_: Exception) {
        }
    }
}
