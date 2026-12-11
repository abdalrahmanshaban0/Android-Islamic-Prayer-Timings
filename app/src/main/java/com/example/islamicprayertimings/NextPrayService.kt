package com.example.islamicprayertimings

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.widget.RemoteViews
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the sticky "next prayer" notification up to date and handles the moment a prayer starts.
 *
 * The sticky notification uses a live Chronometer in a custom layout so the countdown is big and
 * visible both collapsed and expanded. The Chronometer is drawn by Android itself — no 1-second
 * loop, no wake-ups.
 */
class NextPrayService : Service() {

  private lateinit var repo: PrayerRepository
  private lateinit var adhan: AdhanPlayer
  private val handler = Handler(Looper.getMainLooper())
  private val retry = Runnable { update() }
  private var destroyed = false
  private var lastRefreshAttempt = -RETRY_MS

  private val openAppIntent by lazy {
    PendingIntent.getActivity(
      this, 0, Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
  }

  private val stopAdhanIntent by lazy {
    PendingIntent.getService(
      this, REQUEST_STOP_ADHAN,
      Intent(this, NextPrayService::class.java).setAction(ACTION_STOP_ADHAN),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    repo = PrayerRepository.get(this)
    adhan = AdhanPlayer(this, repo.adhanFile) {
      repo.deleteAdhan()
      repo.downloadAdhan { }
    }
    createChannels()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_PRAYER_TIME -> onPrayerTime(intent)
      ACTION_STOP_ADHAN -> {
        adhan.stop()
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID_ALERT)
        update()
      }
      else -> update()
    }
    return START_STICKY
  }

  override fun onDestroy() {
    destroyed = true
    handler.removeCallbacksAndMessages(null)
    adhan.stop()
    super.onDestroy()
  }

  // ---- The moment a prayer starts ----

  private fun onPrayerTime(intent: Intent) {
    val firedFor = intent.getLongExtra(EXTRA_TIME, 0L)
    val index = intent.getIntExtra(EXTRA_INDEX, -1)
    val minutes = intent.getIntExtra(EXTRA_MINUTES, -1)

    update(from = maxOf(System.currentTimeMillis(), firedFor + 1))

    val isPrayer = index in 0 until PRAYER_COUNT && index != SUNRISE
    val onTime = System.currentTimeMillis() - firedFor < MAX_LATE_MS
    if (!isPrayer || !onTime || repo.schedule() == null) return

    var adhanStarted = false
    if (repo.adhanEnabled) {
      if (repo.isAdhanReady()) {
        adhanStarted = adhan.play()
      } else {
        repo.downloadAdhan { }
      }
    }
    showAlert(index, minutes, withAdhan = adhanStarted)
  }

  @SuppressLint("MissingPermission")
  private fun showAlert(index: Int, minutes: Int, withAdhan: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) return

    val builder = NotificationCompat.Builder(this, if (withAdhan) CHANNEL_ALERT_ADHAN else CHANNEL_ALERT_SOUND)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(getString(R.string.prayer_time_title, getString(prayerNameRes(index))))
      .setContentText(if (minutes >= 0) formatMinutes(minutes, repo.use24h) else null)
      .setCategory(NotificationCompat.CATEGORY_REMINDER)
      .setPriority(NotificationCompat.PRIORITY_HIGH)
      .setSortKey("0")
      .setAutoCancel(true)
      .setTimeoutAfter(ALERT_TIMEOUT_MS)
      .setContentIntent(openAppIntent)
    if (withAdhan) builder.addAction(0, getString(R.string.stop_adhan), stopAdhanIntent)

    NotificationManagerCompat.from(this).notify(NOTIFICATION_ID_ALERT, builder.build())
  }

  // ---- Sticky countdown notification ----

  private fun update(from: Long = System.currentTimeMillis()) {
    if (destroyed) return

    val schedule = repo.schedule()
    val next = schedule?.nextPrayer(from)
    if (schedule == null || next == null) {
      cancelAlarm()
      showEmpty(getString(R.string.waiting_for_data))
      refreshInBackground()
      return
    }

    show(next, schedule.timingsFor(from), repo.use24h)
    scheduleAlarm(next)

    if (repo.needsRefresh(from)) refreshInBackground()
  }

  private fun showEmpty(message: String) {
    val builder = NotificationCompat.Builder(this, CHANNEL_COUNTDOWN)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(getString(R.string.app_name))
      .setContentText(message)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setShowWhen(false)
      .setSortKey("0")
      .setCategory(NotificationCompat.CATEGORY_STATUS)
      .setContentIntent(openAppIntent)
    startForegroundNotification(builder.build())
  }

  private fun show(next: NextPrayer, today: IntArray?, is24h: Boolean) {
    val prayerTime = formatMinutes(next.minutesOfDay, is24h)
    val prayerLabel = "${getString(prayerNameRes(next.index))} • $prayerTime"

    // RemoteViews.setChronometer() expects a base in the SystemClock.elapsedRealtime()
    // timebase, NOT a wall-clock timestamp. Convert remaining time to that timebase.
    val remaining = (next.atMillis - System.currentTimeMillis()).coerceAtLeast(0L)
    val chronometerBase = SystemClock.elapsedRealtime() + remaining

    // Resolve text colors explicitly. Theme attributes (?android:attr/textColorPrimary) do not
    // reliably resolve to notification colors when the layout is inflated by RemoteViews, which
    // is what makes text hard to read on dark-theme notifications. Set them programmatically.
    val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    val primaryText = if (night) 0xFFFFFFFF.toInt() else 0xDE000000.toInt()   // near-full / 87 %
    val secondaryText = if (night) 0xB3FFFFFF.toInt() else 0x8A000000.toInt() // 70 % / 54 %
    val dividerColor = if (night) 0x33FFFFFF else 0x1F000000                 // faint separator

    val builder = NotificationCompat.Builder(this, CHANNEL_COUNTDOWN)
      .setSmallIcon(R.mipmap.ic_launcher)
      // Kept for accessibility and as a fallback if the custom view can't be shown.
      .setContentTitle("${getString(prayerNameRes(next.index))} $prayerTime")
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setCategory(NotificationCompat.CATEGORY_STATUS)
      .setContentIntent(openAppIntent)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setShowWhen(false)           // we draw our own chronometer
      .setUsesChronometer(false)
      .setStyle(NotificationCompat.DecoratedCustomViewStyle())

    // ---------- Collapsed view: the countdown is the hero ----------
    val collapsed = RemoteViews(packageName, R.layout.notification_countdown_collapsed)
    collapsed.setChronometer(R.id.collapsed_chronometer, chronometerBase, null, true)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      collapsed.setChronometerCountDown(R.id.collapsed_chronometer, true)
    }
    collapsed.setTextViewText(R.id.collapsed_prayer_info, prayerLabel)
    collapsed.setTextColor(R.id.collapsed_chronometer, primaryText)
    collapsed.setTextColor(R.id.collapsed_prayer_info, secondaryText)
    builder.setCustomContentView(collapsed)

    // ---------- Expanded view: countdown + list of today's prayers ----------
    val expanded = RemoteViews(packageName, R.layout.notification_countdown_expanded)
    expanded.setChronometer(R.id.expanded_chronometer, chronometerBase, null, true)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      expanded.setChronometerCountDown(R.id.expanded_chronometer, true)
    }
    expanded.setTextViewText(R.id.expanded_prayer_info, prayerLabel)
    expanded.setTextColor(R.id.expanded_label, secondaryText)
    expanded.setTextColor(R.id.expanded_chronometer, primaryText)
    expanded.setTextColor(R.id.expanded_prayer_info, primaryText)
    expanded.setInt(R.id.expanded_divider, "setBackgroundColor", dividerColor)

    if (today != null) {
      expanded.removeAllViews(R.id.expanded_prayer_list)
      for (i in 0 until PRAYER_COUNT) {
        val row = RemoteViews(packageName, R.layout.notification_prayer_row)
        row.setTextViewText(R.id.prayer_name, getString(prayerNameRes(i)))
        row.setTextViewText(R.id.prayer_time, formatMinutes(today[i], is24h))
        row.setTextColor(R.id.prayer_name, secondaryText)
        row.setTextColor(R.id.prayer_time, primaryText)
        expanded.addView(R.id.expanded_prayer_list, row)
      }
    }
    builder.setCustomBigContentView(expanded)

    startForegroundNotification(builder.build())
  }

  private fun startForegroundNotification(notification: Notification) {
    val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    } else {
      0
    }
    ServiceCompat.startForeground(this, NOTIFICATION_ID_COUNTDOWN, notification, type)
  }

  private fun createChannels() {
    val manager = NotificationManagerCompat.from(this)
    manager.createNotificationChannel(
      NotificationChannelCompat.Builder(CHANNEL_COUNTDOWN, NotificationManagerCompat.IMPORTANCE_LOW)
        .setName(getString(R.string.notification_channel_name))
        .build()
    )
    manager.createNotificationChannel(
      NotificationChannelCompat.Builder(CHANNEL_ALERT_SOUND, NotificationManagerCompat.IMPORTANCE_HIGH)
        .setName(getString(R.string.channel_alert_sound))
        .setVibrationEnabled(true)
        .build()
    )
    manager.createNotificationChannel(
      NotificationChannelCompat.Builder(CHANNEL_ALERT_ADHAN, NotificationManagerCompat.IMPORTANCE_HIGH)
        .setName(getString(R.string.channel_alert_adhan))
        .setSound(null, null)
        .setVibrationEnabled(false)
        .build()
    )
  }

  // ---- Alarm ----

  private fun alarmPendingIntent(next: NextPrayer?, flags: Int): PendingIntent? {
    val intent = Intent(this, NextPrayService::class.java).setAction(ACTION_PRAYER_TIME)
    if (next != null) {
      intent.putExtra(EXTRA_INDEX, next.index)
        .putExtra(EXTRA_TIME, next.atMillis)
        .putExtra(EXTRA_MINUTES, next.minutesOfDay)
    }
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      PendingIntent.getForegroundService(this, REQUEST_ALARM, intent, flags)
    } else {
      PendingIntent.getService(this, REQUEST_ALARM, intent, flags)
    }
  }

  private fun scheduleAlarm(next: NextPrayer) {
    val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
    val pending = alarmPendingIntent(next, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) ?: return
    val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
    if (exactAllowed) {
      alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.atMillis, pending)
    } else {
      alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.atMillis, pending)
    }
  }

  private fun cancelAlarm() {
    val alarmManager = getSystemService(ALARM_SERVICE) as AlarmManager
    alarmPendingIntent(null, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
      ?.let { alarmManager.cancel(it) }
  }

  // ---- Data refresh ----

  private fun refreshInBackground() {
    val now = SystemClock.elapsedRealtime()
    if (now - lastRefreshAttempt < RETRY_MS) return
    lastRefreshAttempt = now
    repo.refresh { result ->
      if (destroyed) return@refresh
      if (result == RefreshResult.OK) {
        update()
      } else {
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, RETRY_MS)
      }
    }
  }

  companion object {
    private const val ACTION_PRAYER_TIME = "com.example.islamicprayertimings.PRAYER_TIME"
    private const val ACTION_STOP_ADHAN = "com.example.islamicprayertimings.STOP_ADHAN"
    private const val EXTRA_INDEX = "index"
    private const val EXTRA_TIME = "time"
    private const val EXTRA_MINUTES = "minutes"

    private const val CHANNEL_COUNTDOWN = "prayer_channel"
    private const val CHANNEL_ALERT_SOUND = "prayer_alert_sound"
    private const val CHANNEL_ALERT_ADHAN = "prayer_alert_adhan"
    private const val NOTIFICATION_ID_COUNTDOWN = 1
    private const val NOTIFICATION_ID_ALERT = 2

    private const val REQUEST_ALARM = 1
    private const val REQUEST_STOP_ADHAN = 2
    private const val RETRY_MS = 30 * 60 * 1000L
    private const val MAX_LATE_MS = 5 * 60 * 1000L
    private const val ALERT_TIMEOUT_MS = 15 * 60 * 1000L

    fun start(context: Context) {
      try {
        ContextCompat.startForegroundService(context, Intent(context, NextPrayService::class.java))
      } catch (_: IllegalStateException) {
      }
    }
  }
}