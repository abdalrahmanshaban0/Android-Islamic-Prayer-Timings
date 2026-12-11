package com.example.islamicprayertimings

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class RefreshResult { OK, NETWORK_ERROR, SERVER_ERROR, BAD_DATA }

private class HttpStatusException(val code: Int) : Exception("HTTP $code")

/**
 * Runs [work] on [executor]. Callers that arrive while it is running share that run instead of
 * starting a second one. Call [run] from the main thread; callbacks come back on the main thread.
 * [work] must not throw.
 */
private class SingleFlight<T>(
  private val main: Handler,
  private val executor: Executor,
  private val work: () -> T
) {
  private val waiting = ArrayList<(T) -> Unit>()
  private var running = false

  fun run(callback: (T) -> Unit) {
    waiting += callback
    if (running) return
    running = true
    executor.execute {
      val result = work()
      main.post {
        running = false
        val callbacks = waiting.toList()
        waiting.clear()
        callbacks.forEach { it(result) }
      }
    }
  }
}

/**
 * Single source of truth for settings, cached prayer times and the downloaded adhan.
 * Shared by MainActivity, NextPrayService and BootReceiver, so the service never depends on data
 * being passed through Intents (which is lost whenever Android restarts it).
 */
class PrayerRepository private constructor(context: Context) {

  private val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
  private val main = Handler(Looper.getMainLooper())
  private val client = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .build()

  @Volatile private var cached: PrayerSchedule? = null

  private val refreshFlight = SingleFlight(main, Executors.newSingleThreadExecutor()) { fetchAndStore(location) }
  private val adhanFlight = SingleFlight(main, Executors.newSingleThreadExecutor()) { downloadAdhanBlocking() }

  /** Where the downloaded adhan lives (app-private storage, no permission needed). */
  val adhanFile: File = File(context.filesDir, "adhan/adhan.mp3")

  // ---- Settings (same preference keys as the original app, so existing installs keep working) ----

  var use24h: Boolean
    get() = prefs.getBoolean("s24", true)
    set(value) = prefs.edit { putBoolean("s24", value) }

  var adhanEnabled: Boolean
    get() = prefs.getBoolean("s_sound", false)
    set(value) = prefs.edit { putBoolean("s_sound", value) }

  /** Last city/country the user entered; kept even while coordinates are selected. */
  val savedCityCountry: PrayerLocation.CityCountry
    get() = PrayerLocation.CityCountry(
      prefs.getString("city", null) ?: "Cairo",
      prefs.getString("country", null) ?: "Egypt"
    )

  /** Last coordinates the user entered, or null if they never used that option. */
  val savedCoordinates: PrayerLocation.Coordinates?
    get() {
      val lat = prefs.getString("lat", null)?.toDoubleOrNull()
      val lon = prefs.getString("lon", null)?.toDoubleOrNull()
      return if (lat != null && lon != null) PrayerLocation.Coordinates(lat, lon) else null
    }

  /** The selected location. Setting it does not fetch anything; call [refresh] afterwards. */
  var location: PrayerLocation
    get() = if (prefs.getString("loc_mode", "city") == "coords") {
      savedCoordinates ?: savedCityCountry
    } else {
      savedCityCountry
    }
    set(value) = prefs.edit {
      when (value) {
        is PrayerLocation.CityCountry -> {
          putString("loc_mode", "city")
          putString("city", value.city.trim())
          putString("country", value.country.trim())
        }
        is PrayerLocation.Coordinates -> {
          putString("loc_mode", "coords")
          putString("lat", coordinateParam(value.latitude))
          putString("lon", coordinateParam(value.longitude))
        }
      }
    }

  // ---- Prayer times ----

  /** Cached schedule for the *currently selected* location, or null if there is none. */
  fun schedule(): PrayerSchedule? {
    val s = cached
      ?: prefs.getString(KEY_SCHEDULE, null)?.let { PrayerSchedule.fromJson(it) }?.also { cached = it }
    return s?.takeIf { it.locationKey == location.key }
  }

  fun needsRefresh(nowMillis: Long = System.currentTimeMillis()): Boolean {
    val s = schedule() ?: return true
    return s.remainingDays(nowMillis) < MIN_DAYS_AHEAD
  }

  /**
   * Downloads the current month (and next month when the end of the month is near) and merges it
   * into the cache. Call from the main thread; [onResult] is delivered on the main thread.
   * Concurrent callers share one request.
   */
  fun refresh(onResult: (RefreshResult) -> Unit) {
    refreshFlight.run { result ->
      if (result == RefreshResult.OK && schedule() == null) {
        // The location was changed while that request was running: fetch again, once.
        refreshFlight.run(onResult)
      } else {
        onResult(result)
      }
    }
  }

  private fun fetchAndStore(location: PrayerLocation): RefreshResult = try {
    val now = Calendar.getInstance()
    val daysLeftInMonth = now.getActualMaximum(Calendar.DAY_OF_MONTH) - now.get(Calendar.DAY_OF_MONTH) + 1

    val thisMonth = fetchMonth(location, now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1)
    val fetched = HashMap<Int, IntArray>(thisMonth.days)
    if (daysLeftInMonth < MIN_DAYS_AHEAD) {
      val next = (now.clone() as Calendar).apply { add(Calendar.MONTH, 1) }
      fetched.putAll(fetchMonth(location, next.get(Calendar.YEAR), next.get(Calendar.MONTH) + 1).days)
    }

    val merged = HashMap<Int, IntArray>()
    schedule()?.takeIf { it.locationKey == location.key }?.let { merged.putAll(it.days) }
    merged.putAll(fetched)
    val cutoff = dayKey(Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, -1) })
    merged.keys.removeAll { it < cutoff }

    val updated = PrayerSchedule(location.key, thisMonth.timeZoneId, merged)
    cached = updated
    prefs.edit { putString(KEY_SCHEDULE, updated.toJson()) }
    RefreshResult.OK
  } catch (_: IOException) {
    RefreshResult.NETWORK_ERROR
  } catch (_: HttpStatusException) {
    RefreshResult.SERVER_ERROR
  } catch (_: Exception) {
    RefreshResult.BAD_DATA
  }

  private fun fetchMonth(location: PrayerLocation, year: Int, month: Int): ParsedMonth {
    // HttpUrl encodes query values, so "New York" or Arabic city names work.
    val builder = when (location) {
      is PrayerLocation.CityCountry ->
        "$API_BASE/calendarByCity/$year/$month".toHttpUrl().newBuilder()
          .addQueryParameter("city", location.city)
          .addQueryParameter("country", location.country)
      is PrayerLocation.Coordinates ->
        "$API_BASE/calendar/$year/$month".toHttpUrl().newBuilder()
          .addQueryParameter("latitude", coordinateParam(location.latitude))
          .addQueryParameter("longitude", coordinateParam(location.longitude))
    }

    client.newCall(Request.Builder().url(builder.build()).build()).execute().use { response ->
      if (!response.isSuccessful) throw HttpStatusException(response.code)
      return AladhanParser.parseCalendar(response.body?.string().orEmpty(), year, month)
    }
  }

  // ---- Adhan audio (downloaded once instead of being bundled in the APK) ----

  fun isAdhanReady(): Boolean = adhanFile.length() >= MIN_ADHAN_BYTES

  /**
   * Makes sure the adhan file exists, downloading it if needed. Main thread in, main thread out.
   * [onResult] gets true when the file is ready to play.
   */
  fun downloadAdhan(onResult: (Boolean) -> Unit) {
    if (isAdhanReady()) onResult(true) else adhanFlight.run(onResult)
  }

  /** Removes a bad file so the next [downloadAdhan] fetches a fresh copy. */
  fun deleteAdhan() {
    adhanFile.delete()
  }

  private fun downloadAdhanBlocking(): Boolean {
    val dir = adhanFile.parentFile ?: return false
    val temp = File(dir, "adhan.part")
    return try {
      dir.mkdirs()
      val downloaded = client.newCall(Request.Builder().url(ADHAN_URL).build()).execute().use { response ->
        val body = response.body
        if (!response.isSuccessful || body == null) {
          false
        } else {
          body.byteStream().use { input ->
            temp.outputStream().use { output -> copyCapped(input, output, MAX_ADHAN_BYTES) }
          }
        }
      }
      // Write to a temp file and rename, so a half-finished download is never played.
      if (downloaded && temp.length() >= MIN_ADHAN_BYTES) {
        adhanFile.delete()
        temp.renameTo(adhanFile)
      } else {
        temp.delete()
        false
      }
    } catch (_: Exception) {
      temp.delete()
      false
    }
  }

  /** Copies [input] to [output]; returns false (and stops) if more than [maxBytes] arrive. */
  private fun copyCapped(input: InputStream, output: OutputStream, maxBytes: Long): Boolean {
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
      val read = input.read(buffer)
      if (read < 0) return true
      total += read
      if (total > maxBytes) return false
      output.write(buffer, 0, read)
    }
  }

  private fun coordinateParam(value: Double): String = String.format(Locale.US, "%.6f", value)

  companion object {
    private const val API_BASE = "https://api.aladhan.com/v1"
    private const val KEY_SCHEDULE = "schedule"
    private const val MIN_DAYS_AHEAD = 5

    /**
     * Where the adhan is downloaded from (must be https). This is the AlAdhan CDN copy of the
     * Mansour Al-Zahrani recording. For a link you control (recommended), upload the file you
     * already ship in res/raw to a GitHub Release or your own server and put that URL here.
     */
    private const val ADHAN_URL = "https://cdn.aladhan.com/audio/adhans/a11-mansour-al-zahrani.mp3"
    private const val MIN_ADHAN_BYTES = 50_000L           // smaller than this is an error page, not audio
    private const val MAX_ADHAN_BYTES = 15L * 1024 * 1024  // refuse to store anything bigger

    @Volatile private var instance: PrayerRepository? = null

    fun get(context: Context): PrayerRepository =
      instance ?: synchronized(this) {
        instance ?: PrayerRepository(context.applicationContext).also { instance = it }
      }
  }
}
