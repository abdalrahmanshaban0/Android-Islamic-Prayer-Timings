package com.example.islamicprayertimings

import org.json.JSONObject

class ParsedMonth(val timeZoneId: String, val days: Map<Int, IntArray>)

/** Parses the response of /v1/calendarByCity and /v1/calendar (identical shape). */
object AladhanParser {

  private val API_KEYS = arrayOf("Fajr", "Sunrise", "Dhuhr", "Asr", "Maghrib", "Isha")
  private val TIME_REGEX = Regex("""(\d{1,2}):(\d{2})""")

  /**
   * "data" holds one element per day of the requested month, in order, so the day number comes
   * from the position instead of from parsing date strings.
   * Throws (JSONException / IllegalArgumentException) when the body isn't a valid month.
   */
  fun parseCalendar(body: String, year: Int, month: Int): ParsedMonth {
    val data = JSONObject(body).getJSONArray("data") // an error response has a String here -> throws
    require(data.length() > 0) { "Empty month" }

    val timeZoneId = data.getJSONObject(0).getJSONObject("meta").getString("timezone")
    val days = HashMap<Int, IntArray>()
    for (i in 0 until data.length()) {
      val timings = data.getJSONObject(i).getJSONObject("timings")
      days[year * 10000 + month * 100 + (i + 1)] =
        IntArray(PRAYER_COUNT) { idx -> parseMinutes(timings.getString(API_KEYS[idx])) }
    }
    return ParsedMonth(timeZoneId, days)
  }

  /** Accepts "05:12" as well as "05:12 (EET)", which the calendar endpoints return. */
  fun parseMinutes(raw: String): Int {
    val match = TIME_REGEX.find(raw) ?: throw IllegalArgumentException("Bad time: $raw")
    val hours = match.groupValues[1].toInt()
    val minutes = match.groupValues[2].toInt()
    require(hours in 0..23 && minutes in 0..59) { "Time out of range: $raw" }
    return hours * 60 + minutes
  }
}
