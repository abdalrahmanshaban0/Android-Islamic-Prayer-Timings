package com.example.islamicprayertimings

import java.util.Locale

/** Where the prayer times are calculated for: a named city, or exact coordinates. */
sealed class PrayerLocation {

  /** Stable identity: cached times are only used while this matches the selected location. */
  abstract val key: String

  data class CityCountry(val city: String, val country: String) : PrayerLocation() {
    override val key: String
      get() = "city|${city.trim().lowercase(Locale.ROOT)}|${country.trim().lowercase(Locale.ROOT)}"
  }

  data class Coordinates(val latitude: Double, val longitude: Double) : PrayerLocation() {
    // Locale.US so the key never contains Arabic digits or a decimal comma.
    // 4 decimals is about 11 m, far finer than prayer times can tell apart.
    override val key: String
      get() = String.format(Locale.US, "geo|%.4f|%.4f", latitude, longitude)
  }
}

/**
 * Parses a coordinate typed by the user. Accepts "30.0444", "30,0444", "-33.8688",
 * a Unicode minus, and Arabic-Indic digits such as "٣٠٫٠٤٤٤". Returns null if it isn't a number.
 */
fun parseCoordinate(text: String): Double? {
  val normalized = StringBuilder()
  for (ch in text.trim()) {
    when (ch) {
      in '\u0660'..'\u0669' -> normalized.append('0' + (ch - '\u0660')) // Arabic-Indic digits
      in '\u06F0'..'\u06F9' -> normalized.append('0' + (ch - '\u06F0')) // Eastern Arabic-Indic digits
      '\u066B', ',' -> normalized.append('.')                           // Arabic / comma decimal separator
      '\u2212' -> normalized.append('-')                                // Unicode minus sign
      else -> normalized.append(ch)
    }
  }
  return normalized.toString().toDoubleOrNull()?.takeIf { it.isFinite() }
}

fun isValidLatitude(value: Double) = value in -90.0..90.0
fun isValidLongitude(value: Double) = value in -180.0..180.0
