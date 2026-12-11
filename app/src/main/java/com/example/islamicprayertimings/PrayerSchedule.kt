package com.example.islamicprayertimings

import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormatSymbols
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** Order used everywhere: Fajr, Sunrise, Dhuhr, Asr, Maghrib, Isha. */
const val PRAYER_COUNT = 6
const val SUNRISE = 1

fun prayerNameRes(index: Int): Int = when (index) {
  0 -> R.string.Fajr
  1 -> R.string.Sunrise
  2 -> R.string.Dhuhr
  3 -> R.string.Asr
  4 -> R.string.Maghrib
  5 -> R.string.Isha
  else -> R.string.app_name
}

/** Display only. Times are stored as minutes after midnight, so nothing ever parses this back. */
fun formatMinutes(minutes: Int, is24h: Boolean): String {
  val locale = Locale.getDefault()
  val h = minutes / 60
  val m = minutes % 60
  if (is24h) return String.format(locale, "%02d:%02d", h, m)
  val h12 = if (h % 12 == 0) 12 else h % 12
  val amPm = DateFormatSymbols.getInstance(locale).amPmStrings[if (h < 12) 0 else 1]
  return String.format(locale, "%d:%02d %s", h12, m, amPm)
}

/** yyyyMMdd as an Int, e.g. 20261202. */
fun dayKey(cal: Calendar): Int =
  cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)

class NextPrayer(val index: Int, val atMillis: Long, val minutesOfDay: Int)

/**
 * Several days of prayer times for one location ([locationKey] = PrayerLocation.key).
 * [days] maps dayKey -> minutes-after-midnight for [Fajr, Sunrise, Dhuhr, Asr, Maghrib, Isha],
 * expressed in that location's own time zone ([timeZoneId]).
 */
class PrayerSchedule(
  val locationKey: String,
  val timeZoneId: String,
  val days: Map<Int, IntArray>
) {
  private fun calendarAt(millis: Long): Calendar =
    Calendar.getInstance(TimeZone.getTimeZone(timeZoneId)).apply { timeInMillis = millis }

  fun timingsFor(nowMillis: Long): IntArray? = days[dayKey(calendarAt(nowMillis))]

  /** How many days (today included) are cached. Used to decide when to refresh. */
  fun remainingDays(nowMillis: Long): Int {
    val today = dayKey(calendarAt(nowMillis))
    return days.keys.count { it >= today }
  }

  /** First timing strictly after [fromMillis]; rolls over to tomorrow. Null if the cache is too short. */
  fun nextPrayer(fromMillis: Long): NextPrayer? {
    for (offset in 0..1) {
      val cal = calendarAt(fromMillis).apply { add(Calendar.DAY_OF_MONTH, offset) }
      val timings = days[dayKey(cal)] ?: return null
      for (i in 0 until PRAYER_COUNT) {
        cal.set(Calendar.HOUR_OF_DAY, timings[i] / 60)
        cal.set(Calendar.MINUTE, timings[i] % 60)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (cal.timeInMillis > fromMillis) return NextPrayer(i, cal.timeInMillis, timings[i])
      }
    }
    return null
  }

  fun toJson(): String {
    val daysJson = JSONObject()
    for ((key, timings) in days) daysJson.put(key.toString(), JSONArray(timings.toList()))
    return JSONObject()
      .put("key", locationKey)
      .put("tz", timeZoneId)
      .put("days", daysJson)
      .toString()
  }

  companion object {
    fun fromJson(json: String): PrayerSchedule? = try {
      val root = JSONObject(json)
      val daysJson = root.getJSONObject("days")
      val days = HashMap<Int, IntArray>()
      val names = daysJson.names() ?: JSONArray()
      for (n in 0 until names.length()) {
        val key = names.getString(n)
        val arr = daysJson.getJSONArray(key)
        days[key.toInt()] = IntArray(PRAYER_COUNT) { arr.getInt(it) }
      }
      PrayerSchedule(root.getString("key"), root.getString("tz"), days)
    } catch (_: Exception) {
      null // corrupted cache -> behave as "no data"
    }
  }
}
