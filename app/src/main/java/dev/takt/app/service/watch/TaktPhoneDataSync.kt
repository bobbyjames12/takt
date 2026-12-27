package dev.takt.app.service.watch

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import dev.takt.app.protocol.xiaomi.XiaomiWireProto

/**
 * Reads standard Android providers (CalendarContract for Fossify/Etar/DAVx5/system calendars,
 * ContactsContract for caller ID & favorites) and streams 1 Hz GPS fixes while a watch workout is open.
 */
class TaktPhoneDataSync(private val context: Context) {
    companion object {
        private const val TAG = "TaktPhoneDataSync"
    }

    private var gpsListener: LocationListener? = null

    fun hasCalendarPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    fun hasFineLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Reads upcoming events (next 14 days) from any standard Android calendar provider. */
    fun readUpcomingCalendarEvents(maxEvents: Int = 30): List<XiaomiWireProto.WatchCalendarEvent> {
        if (!hasCalendarPermission()) return emptyList()
        val nowMs = System.currentTimeMillis()
        val endMs = nowMs + 14L * 24 * 60 * 60 * 1000L
        val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(builder, nowMs)
        ContentUris.appendId(builder, endMs)

        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY
        )

        val events = mutableListOf<XiaomiWireProto.WatchCalendarEvent>()
        runCatching {
            context.contentResolver.query(
                builder.build(),
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { c ->
                while (c.moveToNext() && events.size < maxEvents) {
                    val title = c.getString(0)?.trim().orEmpty()
                    if (title.isEmpty()) continue
                    val desc = c.getString(1)?.trim().orEmpty().take(180)
                    val loc = c.getString(2)?.trim().orEmpty().take(120)
                    val startSec = (c.getLong(3) / 1000L).coerceAtLeast(0L)
                    val endSec = (c.getLong(4) / 1000L).coerceAtLeast(startSec)
                    val allDay = c.getInt(5) != 0
                    events.add(
                        XiaomiWireProto.WatchCalendarEvent(
                            title = title.take(100),
                            description = desc,
                            location = loc,
                            startSec = startSec,
                            endSec = endSec,
                            allDay = allDay,
                            notifyMinBefore = 10
                        )
                    )
                }
            }
        }.onFailure { Log.w(TAG, "Calendar query failed: ${it.message}") }
        return events
    }

    /** Reads top favorite / frequently contacted numbers for the watch's contact book (up to 10). */
    fun readFavoriteContacts(limit: Int = 10): List<XiaomiWireProto.ContactEntry> {
        if (!hasContactsPermission()) return emptyList()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val out = mutableListOf<XiaomiWireProto.ContactEntry>()
        val seenNumbers = HashSet<String>()
        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.STARRED} DESC, ${ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED} DESC"
            )?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val name = c.getString(0)?.trim().orEmpty()
                    val num = c.getString(1)?.trim().orEmpty()
                    val norm = num.filter { it.isDigit() || it == '+' }
                    if (name.isEmpty() || norm.length < 4 || !seenNumbers.add(norm)) continue
                    out.add(XiaomiWireProto.ContactEntry(displayName = name.take(48), phoneNumber = num))
                }
            }
        }.onFailure { Log.w(TAG, "Contacts query failed: ${it.message}") }
        return out
    }

    /** Resolves caller display name for incoming calls or watch phonebook lookups. */
    fun lookupContactName(phoneNumber: String): String? {
        if (!hasContactsPermission() || phoneNumber.isBlank()) return null
        return runCatching {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber)
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim()?.takeIf { it.isNotEmpty() } else null
            }
        }.getOrNull()
    }

    /** Pure JVM-testable satellite GPS quality & anti-spoofing/teleport filter for watch GPS Assist. */
    class WorkoutGpsFilter(
        private val maxAccuracyMeters: Float = 25f,
        private val maxFixAgeMs: Long = 15_000L,
        private val maxSpeedMps: Double = 12.0,
        private val minTeleportDistM: Double = 20.0
    ) {
        data class Fix(
            val timeMs: Long,
            val lat: Double,
            val lon: Double,
            val accuracyM: Float
        )

        private var lastAccepted: Fix? = null
        private var lastRejectedRaw: Fix? = null
        private var consistentRejectedStreak: Int = 0

        fun accept(fix: Fix, nowMs: Long): Boolean {
            if (!fix.lat.isFinite() || !fix.lon.isFinite()) return false
            if (kotlin.math.abs(fix.lat) < 0.001 && kotlin.math.abs(fix.lon) < 0.001) return false
            if (fix.lat !in -90.0..90.0 || fix.lon !in -180.0..180.0) return false
            if (!fix.accuracyM.isFinite() || fix.accuracyM <= 0f || fix.accuracyM > maxAccuracyMeters) return false
            // Reject stale cached GPS fixes (e.g., 20-minute-old fix from another neighborhood on workout open)
            if (kotlin.math.abs(nowMs - fix.timeMs) > maxFixAgeMs) return false

            val prev = lastAccepted
            if (prev != null) {
                val dtSec = ((fix.timeMs - prev.timeMs) / 1000.0).coerceAtLeast(0.5)
                val distM = haversineMeters(prev.lat, prev.lon, fix.lat, fix.lon)
                if (distM > minTeleportDistM && (distM / dtSec) > maxSpeedMps) {
                    // Track whether a new stream is internally consistent at human speed (exiting an EW spoofing zone)
                    val prevRej = lastRejectedRaw
                    if (prevRej != null) {
                        val rDt = ((fix.timeMs - prevRej.timeMs) / 1000.0).coerceAtLeast(0.5)
                        val rDist = haversineMeters(prevRej.lat, prevRej.lon, fix.lat, fix.lon)
                        if (rDist <= minTeleportDistM || (rDist / rDt) <= maxSpeedMps) {
                            consistentRejectedStreak++
                        } else {
                            consistentRejectedStreak = 0
                        }
                    } else {
                        consistentRejectedStreak = 0
                    }
                    lastRejectedRaw = fix
                    // Re-anchor only after 3 consecutive internally consistent human-speed fixes (never on 33m/s spoofers!)
                    if (consistentRejectedStreak >= 3) {
                        lastAccepted = fix
                        lastRejectedRaw = null
                        consistentRejectedStreak = 0
                        return true
                    }
                    return false
                }
            }
            lastAccepted = fix
            lastRejectedRaw = null
            consistentRejectedStreak = 0
            return true
        }

        companion object {
            fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
                val r = 6371000.0
                val dLat = Math.toRadians(lat2 - lat1)
                val dLon = Math.toRadians(lon2 - lon1)
                val a = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
                    kotlin.math.cos(Math.toRadians(lat1)) * kotlin.math.cos(Math.toRadians(lat2)) *
                    kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
                return 2.0 * r * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1.0 - a))
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startWorkoutGps(onFix: (Location) -> Unit): Boolean {
        if (!hasFineLocationPermission()) return false
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        stopWorkoutGps()
        // Use pure satellite GPS_PROVIDER (NEVER FUSED_PROVIDER Wi-Fi/cell triangulation!)
        // so indoor/urban cell-tower jumps can NEVER inflate watch run distance to 42 km!
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            Log.w(TAG, "GPS_PROVIDER is disabled — refusing noisy network/fused fallback for workout GPS")
            return false
        }
        val filter = WorkoutGpsFilter()
        val listener = LocationListener { loc ->
            val acc = if (loc.hasAccuracy()) loc.accuracy else -1f
            val fix = WorkoutGpsFilter.Fix(
                timeMs = loc.time,
                lat = loc.latitude,
                lon = loc.longitude,
                accuracyM = acc
            )
            if (!filter.accept(fix, System.currentTimeMillis())) {
                return@LocationListener
            }
            onFix(loc)
        }
        return runCatching {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, listener, Looper.getMainLooper())
            gpsListener = listener
            Log.i(TAG, "Started 1Hz pure satellite GPS assist (GPS_PROVIDER, acc<=25m, stale<=15s)")
            true
        }.onFailure {
            Log.w(TAG, "Failed to start GPS assist: ${it.message}")
        }.getOrDefault(false)
    }

    fun stopWorkoutGps() {
        val listener = gpsListener ?: return
        gpsListener = null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        runCatching { lm.removeUpdates(listener) }
        Log.i(TAG, "Stopped GPS assist")
    }
}
