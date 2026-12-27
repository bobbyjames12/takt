package dev.takt.app.protocol.xiaomi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import dev.takt.app.data.SecureStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.time.ZoneOffset
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Fetches free, zero-API-key weather snapshots from Open-Meteo for Redmi Watch 6 Lite.
 * Location resolution is VPN-safe (never relies on IP geolocation):
 *  1. Manual city override stored in [SecureStore.weatherCity]
 *  2. OS [LocationManager] last-known location when COARSE/FINE permission is granted
 *  3. Timezone city fallback (e.g. "Europe/Moscow" -> "Москва")
 */
class XiaomiWeatherFetcher(
    private val context: Context,
    private val secureStore: SecureStore
) {
    companion object {
        private const val TAG = "TaktWeather"
        private const val CACHE_TTL_MS = 25 * 60_000L

        /**
         * Maps WMO weather interpretation code (Open-Meteo) to Xiaomi condition ID.
         * Safety invariant: Xiaomi watch firmware may crash on values > 33.
         */
        internal fun mapWmoToXiaomiCondition(wmo: Int): Int = when (wmo) {
            0 -> 0          // CLEAR_SKY
            1, 2 -> 1       // CLOUDY
            3 -> 2          // OVERCAST
            45, 48 -> 18    // MIST
            51, 53, 55, 61 -> 7   // LIGHT_RAIN
            56, 57, 66, 67 -> 19  // FREEZING_RAIN
            63 -> 8         // MODERATE_RAIN
            65 -> 9         // HEAVY_RAINFALL
            71, 77 -> 14    // LIGHT_SNOW
            73 -> 15        // MODERATE_SNOW
            75 -> 16        // HEAVY_SNOW
            80 -> 3         // SHOWER
            81, 82 -> 9     // HEAVY_RAINFALL
            85 -> 13        // SNOW_SHOWERS
            86 -> 16        // HEAVY_SNOW
            95 -> 4         // THUNDERSTORM
            96, 99 -> 5     // HAIL
            else -> 0
        }.coerceIn(0, 33)

        /** Converts wind speed in m/s to Beaufort scale (0..12). */
        internal fun windMsToBeaufort(ms: Double): Int = when {
            ms < 0.3 -> 0
            ms < 1.6 -> 1
            ms < 3.4 -> 2
            ms < 5.5 -> 3
            ms < 8.0 -> 4
            ms < 10.8 -> 5
            ms < 13.9 -> 6
            ms < 17.2 -> 7
            ms < 20.8 -> 8
            ms < 24.5 -> 9
            ms < 28.5 -> 10
            ms < 32.7 -> 11
            else -> 12
        }

        internal fun makeLocationKey(locationName: String): String =
            String.format(Locale.ROOT, "accu:%d", (locationName.hashCode() and 0x7FFFFFFF) % 1_000_000)

        internal fun timezoneCityQuery(tzId: String = TimeZone.getDefault().id): String {
            val city = tzId.substringAfterLast('/', missingDelimiterValue = "").replace('_', ' ').trim()
            return if (city.isBlank() || city.equals("GMT", ignoreCase = true) || city.equals("UTC", ignoreCase = true)) {
                "Moscow"
            } else {
                city
            }
        }
    }

    data class WatchWeatherSnapshot(
        val locationName: String,
        val locationKey: String,
        val publicationIso: String,
        val currentTempC: Int,
        val conditionXiaomi: Int,
        val humidityPct: Int,
        val windBeaufort: Int,
        val windDirDeg: Int,
        val uvIndex: Int,
        val pressureHpa: Float,
        val daily: List<DailyItem>,
        val hourly: List<HourlyItem>,
        val fetchedEpochMs: Long
    )

    data class DailyItem(
        val conditionXiaomi: Int,
        val maxTempC: Int,
        val minTempC: Int,
        val sunriseIso: String,
        val sunsetIso: String
    )

    data class HourlyItem(
        val conditionXiaomi: Int,
        val tempC: Int,
        val windBeaufort: Int,
        val windDirDeg: Int
    )

    private data class ResolvedLocation(val name: String, val lat: Double, val lon: Double)

    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cachedSnapshot: WatchWeatherSnapshot? = null

    @Volatile
    private var cachedCitySetting: String = ""

    @Volatile
    private var cachedAutoLocation: ResolvedLocation? = null

    suspend fun fetchWeather(forceRefresh: Boolean = false): WatchWeatherSnapshot? = withContext(Dispatchers.IO) {
        val cityPref = secureStore.weatherCity.trim()
        val now = System.currentTimeMillis()
        val existing = cachedSnapshot
        if (!forceRefresh &&
            existing != null &&
            cachedCitySetting == cityPref &&
            (now - existing.fetchedEpochMs) < CACHE_TTL_MS
        ) {
            return@withContext existing
        }

        val loc = resolveLocation(cityPref) ?: run {
            Log.w(TAG, "Unable to resolve weather location for pref='$cityPref'")
            return@withContext existing
        }

        val url = String.format(
            Locale.US,
            "https://api.open-meteo.com/v1/forecast" +
                "?latitude=%.4f&longitude=%.4f" +
                "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m,wind_direction_10m,surface_pressure" +
                "&hourly=temperature_2m,weather_code,wind_speed_10m,wind_direction_10m" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset,uv_index_max" +
                "&wind_speed_unit=ms&timezone=auto&forecast_days=7",
            loc.lat, loc.lon
        )

        val body = runCatching {
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Open-Meteo HTTP ${resp.code}")
                    return@use null
                }
                resp.body?.string()
            }
        }.onFailure {
            Log.w(TAG, "Open-Meteo request failed: ${it.message}")
        }.getOrNull() ?: return@withContext existing

        val parsed = runCatching { parseForecast(body, loc.name, now) }
            .onFailure { Log.w(TAG, "Open-Meteo parse failed: ${it.message}") }
            .getOrNull() ?: return@withContext existing

        cachedSnapshot = parsed
        cachedCitySetting = cityPref
        Log.i(
            TAG,
            "Fetched ${parsed.locationName}: ${parsed.currentTempC}°C cond=${parsed.conditionXiaomi} " +
                "daily=${parsed.daily.size} hourly=${parsed.hourly.size}"
        )
        parsed
    }

    private fun resolveLocation(cityPref: String): ResolvedLocation? {
        // 1. Explicit manual city override (VPN-safe)
        if (cityPref.isNotBlank()) {
            val cName = secureStore.weatherCachedName
            val cLat = secureStore.weatherCachedLat
            val cLon = secureStore.weatherCachedLon
            if (cName.isNotBlank() && cLat != null && cLon != null) {
                return ResolvedLocation(cName, cLat, cLon)
            }
            val geo = geocodeCity(cityPref) ?: return null
            secureStore.weatherCachedName = geo.name
            secureStore.weatherCachedLat = geo.lat
            secureStore.weatherCachedLon = geo.lon
            return geo
        }

        // 2. Android OS LocationManager (only if user granted COARSE/FINE permission)
        val osLoc = getFreshestLocationIfPermitted()
        if (osLoc != null) {
            val cityName = reverseGeocodeCity(osLoc.latitude, osLoc.longitude)
                ?: timezoneCityQuery().let { cachedAutoLocation?.name ?: it }
            return ResolvedLocation(cityName, osLoc.latitude, osLoc.longitude).also { cachedAutoLocation = it }
        }

        // 3. Zero-permission, VPN-safe timezone city fallback
        cachedAutoLocation?.let { return it }
        val tzQuery = timezoneCityQuery()
        val geo = geocodeCity(tzQuery)
        if (geo != null) {
            cachedAutoLocation = geo
            return geo
        }
        if (!tzQuery.equals("Moscow", ignoreCase = true)) {
            return geocodeCity("Moscow")?.also { cachedAutoLocation = it }
        }
        return null
    }

    private fun geocodeCity(query: String): ResolvedLocation? {
        val encoded = URLEncoder.encode(query.trim(), Charsets.UTF_8.name())
        val url = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1&language=ru&format=json"
        val body = runCatching {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()
            }
        }.onFailure {
            Log.w(TAG, "Geocoding failed for '$query': ${it.message}")
        }.getOrNull() ?: return null

        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            val first = root["results"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@runCatching null
            val name = first["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: query
            val lat = first["latitude"]?.jsonPrimitive?.doubleOrNull ?: return@runCatching null
            val lon = first["longitude"]?.jsonPrimitive?.doubleOrNull ?: return@runCatching null
            ResolvedLocation(name, lat, lon)
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun getFreshestLocationIfPermitted(): Location? {
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasCoarse && !hasFine) return null

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
        }
        var best: Location? = null
        for (p in providers) {
            val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (best == null || loc.time > best.time) best = loc
        }
        return best
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocodeCity(lat: Double, lon: Double): String? {
        if (!Geocoder.isPresent()) return null
        return runCatching {
            val geocoder = Geocoder(context, Locale("ru"))
            val addr = geocoder.getFromLocation(lat, lon, 1)?.firstOrNull()
            addr?.locality?.takeIf { it.isNotBlank() }
                ?: addr?.subAdminArea?.takeIf { it.isNotBlank() }
                ?: addr?.adminArea?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    internal fun parseForecast(rawJson: String, locationName: String, nowMs: Long): WatchWeatherSnapshot {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val offsetSec = root["utc_offset_seconds"]?.jsonPrimitive?.intOrNull ?: 0
        val offsetStr = formatOffset(offsetSec)

        val current = root["current"]?.jsonObject ?: error("missing current")
        val currentTimeStr = current["time"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val pubIso = toIsoWithOffset(currentTimeStr, offsetStr)
        val currentTempC = (current["temperature_2m"]?.jsonPrimitive?.doubleOrNull ?: 0.0).roundToInt()
        val humidityPct = (current["relative_humidity_2m"]?.jsonPrimitive?.doubleOrNull ?: 0.0).roundToInt().coerceIn(0, 100)
        val currentWmo = current["weather_code"]?.jsonPrimitive?.intOrNull ?: 0
        val currentWindMs = current["wind_speed_10m"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val currentWindDir = (current["wind_direction_10m"]?.jsonPrimitive?.doubleOrNull ?: 0.0).roundToInt()
        val pressureHpa = (current["surface_pressure"]?.jsonPrimitive?.doubleOrNull ?: 1013.0).toFloat()

        val dailyObj = root["daily"]?.jsonObject
        val dailyCodes = dailyObj?.get("weather_code")?.jsonArray
        val dailyMax = dailyObj?.get("temperature_2m_max")?.jsonArray
        val dailyMin = dailyObj?.get("temperature_2m_min")?.jsonArray
        val dailyRise = dailyObj?.get("sunrise")?.jsonArray
        val dailySet = dailyObj?.get("sunset")?.jsonArray
        val dailyUv = dailyObj?.get("uv_index_max")?.jsonArray

        val uvToday = (dailyUv?.firstOrNull()?.jsonPrimitive?.doubleOrNull ?: 0.0).roundToInt().coerceAtLeast(0)

        val dayCount = minOf(7, dailyMax?.size ?: 0, dailyMin?.size ?: 0)
        val dailyItems = ArrayList<DailyItem>(dayCount)
        for (i in 0 until dayCount) {
            dailyItems.add(
                DailyItem(
                    conditionXiaomi = mapWmoToXiaomiCondition(dailyCodes?.intAt(i) ?: currentWmo),
                    maxTempC = (dailyMax?.doubleAt(i) ?: currentTempC.toDouble()).roundToInt(),
                    minTempC = (dailyMin?.doubleAt(i) ?: currentTempC.toDouble()).roundToInt(),
                    sunriseIso = toIsoWithOffset(dailyRise?.stringAt(i).orEmpty(), offsetStr),
                    sunsetIso = toIsoWithOffset(dailySet?.stringAt(i).orEmpty(), offsetStr)
                )
            )
        }

        val hourlyObj = root["hourly"]?.jsonObject
        val hTimes = hourlyObj?.get("time")?.jsonArray
        val hTemps = hourlyObj?.get("temperature_2m")?.jsonArray
        val hCodes = hourlyObj?.get("weather_code")?.jsonArray
        val hWinds = hourlyObj?.get("wind_speed_10m")?.jsonArray
        val hDirs = hourlyObj?.get("wind_direction_10m")?.jsonArray

        val hourlyItems = mutableListOf<HourlyItem>()
        if (hTimes != null && hTemps != null) {
            val currentHourPrefix = currentTimeStr.take(13) // e.g. "2026-12-23T09"
            var startIdx = 0
            if (currentHourPrefix.length == 13) {
                for (i in 0 until hTimes.size) {
                    val t = hTimes.stringAt(i) ?: continue
                    if (t >= currentHourPrefix) {
                        startIdx = i
                        break
                    }
                }
            }
            val endIdx = minOf(hTimes.size, hTemps.size, startIdx + 23)
            for (i in startIdx until endIdx) {
                hourlyItems.add(
                    HourlyItem(
                        conditionXiaomi = mapWmoToXiaomiCondition(hCodes?.intAt(i) ?: currentWmo),
                        tempC = (hTemps.doubleAt(i) ?: currentTempC.toDouble()).roundToInt(),
                        windBeaufort = windMsToBeaufort(hWinds?.doubleAt(i) ?: 0.0),
                        windDirDeg = (hDirs?.doubleAt(i) ?: 0.0).roundToInt()
                    )
                )
            }
        }

        return WatchWeatherSnapshot(
            locationName = locationName,
            locationKey = makeLocationKey(locationName),
            publicationIso = pubIso,
            currentTempC = currentTempC,
            conditionXiaomi = mapWmoToXiaomiCondition(currentWmo),
            humidityPct = humidityPct,
            windBeaufort = windMsToBeaufort(currentWindMs),
            windDirDeg = currentWindDir,
            uvIndex = uvToday,
            pressureHpa = pressureHpa,
            daily = dailyItems,
            hourly = hourlyItems,
            fetchedEpochMs = nowMs
        )
    }

    private fun formatOffset(offsetSec: Int): String {
        val zoneOffset = ZoneOffset.ofTotalSeconds(offsetSec)
        val id = zoneOffset.id
        return if (id == "Z") "+00:00" else id
    }

    private fun toIsoWithOffset(raw: String, offsetStr: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        return when {
            t.length == 16 -> "$t:00$offsetStr" // yyyy-MM-ddTHH:mm
            t.length == 19 -> "$t$offsetStr"    // yyyy-MM-ddTHH:mm:ss
            else -> t
        }
    }

    private fun JsonArray.doubleAt(idx: Int): Double? =
        if (idx in 0 until size) this[idx].jsonPrimitive.doubleOrNull else null

    private fun JsonArray.intAt(idx: Int): Int? =
        if (idx in 0 until size) this[idx].jsonPrimitive.intOrNull else null

    private fun JsonArray.stringAt(idx: Int): String? =
        if (idx in 0 until size) this[idx].jsonPrimitive.contentOrNull else null
}
