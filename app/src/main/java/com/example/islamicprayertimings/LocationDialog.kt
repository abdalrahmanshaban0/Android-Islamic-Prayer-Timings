package com.example.islamicprayertimings

import android.content.DialogInterface
import android.view.View
import android.widget.EditText
import android.widget.RadioGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

/** "Choose location" dialog: either country + city, or latitude + longitude. */
object LocationDialog {

  fun show(
    activity: AppCompatActivity,
    current: PrayerLocation,
    savedCityCountry: PrayerLocation.CityCountry,
    savedCoordinates: PrayerLocation.Coordinates?,
    onSave: (PrayerLocation) -> Unit
  ) {
    val view = activity.layoutInflater.inflate(R.layout.dialog_location, null)
    val modeGroup = view.findViewById<RadioGroup>(R.id.location_mode)
    val cityGroup = view.findViewById<View>(R.id.group_city)
    val coordsGroup = view.findViewById<View>(R.id.group_coords)
    val countryInput = view.findViewById<EditText>(R.id.input_country)
    val cityInput = view.findViewById<EditText>(R.id.input_city)
    val latInput = view.findViewById<EditText>(R.id.input_lat)
    val lonInput = view.findViewById<EditText>(R.id.input_lon)

    // Both forms are pre-filled with the last values used, whichever mode is active.
    countryInput.setText(savedCityCountry.country)
    cityInput.setText(savedCityCountry.city)
    savedCoordinates?.let {
      latInput.setText(plain(it.latitude))
      lonInput.setText(plain(it.longitude))
    }

    fun showMode(coords: Boolean) {
      cityGroup.visibility = if (coords) View.GONE else View.VISIBLE
      coordsGroup.visibility = if (coords) View.VISIBLE else View.GONE
    }
    val startInCoords = current is PrayerLocation.Coordinates
    modeGroup.check(if (startInCoords) R.id.mode_coords else R.id.mode_city)
    showMode(startInCoords)
    modeGroup.setOnCheckedChangeListener { _, checkedId -> showMode(checkedId == R.id.mode_coords) }

    val dialog = AlertDialog.Builder(activity)
      .setTitle(R.string.location_title)
      .setView(view)
      .setPositiveButton(android.R.string.ok, null) // replaced below so bad input keeps the dialog open
      .setNegativeButton(android.R.string.cancel, null)
      .create()

    dialog.setOnShowListener {
      dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
        val location: PrayerLocation? =
          if (modeGroup.checkedRadioButtonId == R.id.mode_coords) {
            readCoordinates(activity, latInput, lonInput)
          } else {
            readCityCountry(activity, countryInput, cityInput)
          }
        if (location != null) {
          dialog.dismiss()
          onSave(location)
        }
      }
    }
    dialog.show()
  }

  private fun readCityCountry(
    activity: AppCompatActivity,
    countryInput: EditText,
    cityInput: EditText
  ): PrayerLocation? {
    val country = countryInput.text.toString().trim()
    val city = cityInput.text.toString().trim()
    if (country.isEmpty()) countryInput.error = activity.getString(R.string.error_required)
    if (city.isEmpty()) cityInput.error = activity.getString(R.string.error_required)
    return if (country.isNotEmpty() && city.isNotEmpty()) PrayerLocation.CityCountry(city, country) else null
  }

  private fun readCoordinates(
    activity: AppCompatActivity,
    latInput: EditText,
    lonInput: EditText
  ): PrayerLocation? {
    val lat = parseCoordinate(latInput.text.toString())
    val lon = parseCoordinate(lonInput.text.toString())
    val latOk = lat != null && isValidLatitude(lat)
    val lonOk = lon != null && isValidLongitude(lon)
    if (!latOk) latInput.error = activity.getString(R.string.error_latitude)
    if (!lonOk) lonInput.error = activity.getString(R.string.error_longitude)
    return if (latOk && lonOk) PrayerLocation.Coordinates(lat!!, lon!!) else null
  }

  /** 30.044400 -> "30.0444", 31.000000 -> "31" (always '.' as the decimal separator). */
  private fun plain(value: Double): String =
    String.format(Locale.US, "%.6f", value).trimEnd('0').trimEnd('.')
}
