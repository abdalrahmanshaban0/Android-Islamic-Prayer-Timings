
package com.example.islamicprayertimings

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.net.toUri
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import java.util.Locale

class MainActivity : AppCompatActivity() {

  private lateinit var repo: PrayerRepository

  // Main views
  private lateinit var swipeRefreshLayout: SwipeRefreshLayout
  private lateinit var locationSummary: TextView
  private lateinit var selectLocationButton: Button
  private lateinit var prayerViews: List<TextView>

  // Controls
  private lateinit var updateBtn: Button
  private lateinit var switch24h: SwitchCompat
  private lateinit var switchSound: SwitchCompat

  // Notification permission
  private val notificationPermission =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) {
      NextPrayService.start(this)
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    setContentView(R.layout.main_activity)

    repo = PrayerRepository.get(this)

    bindViews()
    loadSettings()
    setupListeners()

    requestNotificationPermission()

    if (repo.needsRefresh()) {
      fetchTimings()
    }

    // Download Adhan quietly in the background if necessary.
    ensureAdhan(userInitiated = false)
  }

  override fun onStart() {
    super.onStart()

    render()
    renderLocation()

    // Restart service and refresh notification.
    NextPrayService.start(this)
  }

  // --------------------------------------------------
  // View Binding
  // --------------------------------------------------

  private fun bindViews() {

    swipeRefreshLayout =
      findViewById(R.id.swipeRefreshLayout)

    locationSummary =
      findViewById(R.id.text_location_summary)

    selectLocationButton =
      findViewById(R.id.button_select_location)

    prayerViews = listOf(
      R.id.fajr,
      R.id.sunrise,
      R.id.dhuhr,
      R.id.asr,
      R.id.maghrib,
      R.id.isha
    ).map { findViewById<TextView>(it) }

    updateBtn =
      findViewById(R.id.button)

    switch24h =
      findViewById(R.id.switch_24hour)

    switchSound =
      findViewById(R.id.switch_sound)
  }

  // --------------------------------------------------
  // Settings
  // --------------------------------------------------

  private fun loadSettings() {

    renderLocation()

    switch24h.isChecked = repo.use24h
    switchSound.isChecked = repo.adhanEnabled
  }

  private fun setupListeners() {

    // Pull to refresh.
    swipeRefreshLayout.setOnRefreshListener {
      fetchTimings()
    }

    // Update prayer times.
    updateBtn.setOnClickListener {
      fetchTimings()
    }

    // Select location.
    selectLocationButton.setOnClickListener {
      showLocationDialog()
    }

    // 24-hour format.
    switch24h.setOnCheckedChangeListener { _, checked ->

      repo.use24h = checked

      render()

      NextPrayService.start(this)
    }

    // Adhan sound.
    switchSound.setOnCheckedChangeListener { _, checked ->

      repo.adhanEnabled = checked

      if (checked) {
        requestExactAlarmAccess()
        ensureAdhan(userInitiated = true)
      }

      NextPrayService.start(this)
    }
  }

  // --------------------------------------------------
  // Location
  // --------------------------------------------------

  private fun showLocationDialog() {

    LocationDialog.show(
      activity = this,
      current = repo.location,
      savedCityCountry = repo.savedCityCountry,
      savedCoordinates = repo.savedCoordinates
    ) { chosen ->

      // Save the selected location.
      repo.location = chosen

      // Update location display.
      renderLocation()

      // Clear old prayer times from the screen.
      render()

      // Update notification and remove old location alarm.
      NextPrayService.start(this)

      // Fetch prayer times for the new location.
      fetchTimings()
    }
  }

  /**
   * Displays the selected location in the main screen.
   */
  private fun renderLocation() {

    when (val location = repo.location) {

      is PrayerLocation.CityCountry -> {

        locationSummary.text =
          "${location.city}, ${location.country}"
      }

      is PrayerLocation.Coordinates -> {

        val coordinates = String.format(
          Locale.US,
          "%.4f, %.4f",
          location.latitude,
          location.longitude
        )

        locationSummary.text =
          "${getString(R.string.location_coordinates)}: $coordinates"
      }
    }
  }

  // --------------------------------------------------
  // Prayer Times
  // --------------------------------------------------

  /**
   * Displays today's cached prayer times.
   * Does not perform a network request.
   */
  private fun render() {

    val timings = repo.schedule()
      ?.timingsFor(System.currentTimeMillis())

    val is24h = switch24h.isChecked

    prayerViews.forEachIndexed { index, view ->

      view.text = timings?.let {
        formatMinutes(it[index], is24h)
      } ?: "--:--"
    }
  }

  /**
   * Fetches prayer times from the repository.
   */
  private fun fetchTimings() {

    swipeRefreshLayout.isRefreshing = true

    repo.refresh { result ->

      // Update notification service even if activity is no longer visible.
      if (result == RefreshResult.OK) {
        NextPrayService.start(applicationContext)
      }

      if (isFinishing || isDestroyed) {
        return@refresh
      }

      // Always stop refresh animation.
      swipeRefreshLayout.isRefreshing = false

      when (result) {

        RefreshResult.OK -> {
          render()
        }

        RefreshResult.NETWORK_ERROR -> {
          toast(R.string.error_no_internet)
        }

        RefreshResult.SERVER_ERROR -> {
          toast(R.string.error_server)
        }

        RefreshResult.BAD_DATA -> {
          toast(R.string.error_parse)
        }
      }
    }
  }

  // --------------------------------------------------
  // Adhan Audio
  // --------------------------------------------------

  /**
   * Downloads the Adhan if it is not already available.
   */
  private fun ensureAdhan(userInitiated: Boolean) {

    if (repo.isAdhanReady()) {
      return
    }

    if (userInitiated) {
      toast(R.string.adhan_downloading)
    }

    repo.downloadAdhan { ready ->

      if (userInitiated && !isFinishing && !isDestroyed) {

        toast(
          if (ready) {
            R.string.adhan_ready
          } else {
            R.string.adhan_download_failed
          }
        )
      }
    }
  }

  // --------------------------------------------------
  // Permissions & Helpers
  // --------------------------------------------------

  private fun toast(@StringRes message: Int) {

    Toast.makeText(
      this,
      message,
      Toast.LENGTH_LONG
    ).show()
  }

  /**
   * Android 13+ notification permission.
   */
  private fun requestNotificationPermission() {

    if (
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
      != PackageManager.PERMISSION_GRANTED
    ) {

      notificationPermission.launch(
        Manifest.permission.POST_NOTIFICATIONS
      )
    }
  }

  /**
   * Android 12+ exact alarm permission.
   */
  private fun requestExactAlarmAccess() {

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {

      val alarmManager =
        getSystemService(ALARM_SERVICE) as AlarmManager

      if (!alarmManager.canScheduleExactAlarms()) {

        startActivity(
          Intent(
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            "package:$packageName".toUri()
          )
        )
      }
    }
  }
}
