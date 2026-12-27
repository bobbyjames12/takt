package dev.takt.app.protocol.xiaomi

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Minimal, byte-exact Proto2 wire codec matching Gadgetbridge's verified Xiaomi .proto files:
 *  - xiaomi.proto (Command)
 *  - wear_account.proto (Account, Auth.AppVerify, Auth.DeviceVerify, Auth.AppConfirm, CompanionDevice)
 *  - wear_common.proto (Date, Time, TimeZone)
 *  - wear_system.proto (System, Power, Battery, DeviceInfo, Clock)
 *  - wear_fitness.proto (Health, ActivitySyncRequestToday, RealTimeStats)
 *
 * Uses proto2 semantics (always emits explicit default/zero fields such as unknown1 = 0).
 */
object XiaomiWireProto {

    // Command types & subtypes
    const val TYPE_AUTH = 1
    const val SUBTYPE_AUTH_NONCE = 26
    const val SUBTYPE_AUTH_CONFIRM = 27

    const val TYPE_SYSTEM = 2
    const val SUBTYPE_BATTERY = 1
    const val SUBTYPE_DEVICE_INFO = 2
    const val SUBTYPE_CLOCK = 3
    const val SUBTYPE_CAMERA_GET = 7
    const val SUBTYPE_CAMERA_SET = 8
    const val SUBTYPE_MISC_SET = 15
    const val SUBTYPE_FIND_PHONE = 17
    const val SUBTYPE_FIND_WATCH = 18
    const val SUBTYPE_DND_SET = 23
    const val SUBTYPE_RAISE_SET = 25
    const val SUBTYPE_DISPLAY_ITEMS_GET = 29
    const val SUBTYPE_SILENT_GET = 43
    const val SUBTYPE_SILENT_SET_FROM_PHONE = 44
    const val SUBTYPE_SILENT_SET_FROM_WATCH = 45
    const val SUBTYPE_WIDGET_SCREENS_GET = 51
    const val SUBTYPE_DEVICE_STATE_GET = 78

    const val TYPE_WATCHFACE = 4
    const val SUBTYPE_WF_LIST = 0
    const val SUBTYPE_WF_SET = 1
    const val SUBTYPE_WF_DELETE = 2
    const val SUBTYPE_WF_INSTALL = 4

    const val TYPE_NOTIFICATION = 7
    const val SUBTYPE_NOTIF_SEND = 0
    const val SUBTYPE_NOTIF_DISMISS = 1
    const val SUBTYPE_CALL_REJECT = 2
    const val SUBTYPE_CALL_IGNORE = 5
    const val SUBTYPE_SCREEN_ON_SET = 7
    const val SUBTYPE_OPEN_ON_PHONE = 8
    const val SUBTYPE_CANNED_SET = 12
    const val SUBTYPE_CALL_REPLY = 13

    const val TYPE_HEALTH = 8
    const val SUBTYPE_USER_INFO = 0
    const val SUBTYPE_ACTIVITY_FETCH_TODAY = 1
    const val SUBTYPE_ACTIVITY_FETCH_PAST = 2
    const val SUBTYPE_ACTIVITY_FETCH_REQUEST = 3
    const val SUBTYPE_ACTIVITY_FETCH_ACK = 5
    const val SUBTYPE_SPO2_SET = 9
    const val SUBTYPE_HR_SET = 11
    const val SUBTYPE_STANDING_SET = 13
    const val SUBTYPE_STRESS_SET = 15
    const val SUBTYPE_WORKOUT_STATUS = 26
    const val SUBTYPE_WORKOUT_STATUS_V2 = 29
    const val SUBTYPE_WORKOUT_OPEN = 30
    const val SUBTYPE_REALTIME_START = 45
    const val SUBTYPE_REALTIME_STOP = 46
    const val SUBTYPE_REALTIME_STATS = 47
    const val SUBTYPE_WORKOUT_LOCATION = 48

    const val TYPE_WEATHER = 10
    const val SUBTYPE_WEATHER_CURRENT = 0
    const val SUBTYPE_WEATHER_DAILY = 1
    const val SUBTYPE_WEATHER_HOURLY = 2
    const val SUBTYPE_WEATHER_REQUEST = 3
    const val SUBTYPE_WEATHER_GET_LOCATIONS = 5
    const val SUBTYPE_WEATHER_SET_LOCATIONS = 6
    const val SUBTYPE_WEATHER_ADD_LOCATION = 7
    const val SUBTYPE_WEATHER_SET_PREFS = 10

    const val TYPE_CALENDAR = 12
    const val SUBTYPE_CALENDAR_SET = 1

    const val TYPE_GNSS = 16
    const val SUBTYPE_GNSS_REQUEST = 3

    const val TYPE_SCHEDULE = 17
    const val SUBTYPE_ALARMS_GET = 0
    const val SUBTYPE_ALARM_CREATE = 1
    const val SUBTYPE_ALARM_EDIT = 3
    const val SUBTYPE_ALARM_DELETE = 4
    const val SUBTYPE_SLEEP_GET = 8
    const val SUBTYPE_SLEEP_SET = 9
    const val SUBTYPE_WORLD_CLOCKS_GET = 10
    const val SUBTYPE_WORLD_CLOCKS_SET = 11
    const val SUBTYPE_REMINDERS_GET = 14
    const val SUBTYPE_REMINDER_CREATE = 15
    const val SUBTYPE_REMINDER_EDIT = 17
    const val SUBTYPE_REMINDER_DELETE = 18

    const val TYPE_MUSIC = 18
    const val SUBTYPE_MUSIC_GET = 0
    const val SUBTYPE_MUSIC_SEND = 1
    const val SUBTYPE_MUSIC_BUTTON = 2

    const val TYPE_PHONEBOOK = 21
    const val SUBTYPE_CONTACT_GET = 2
    const val SUBTYPE_CONTACT_RESPONSE = 3
    const val SUBTYPE_CONTACT_LIST_SET = 7

    const val TYPE_DATA_UPLOAD = 22
    const val SUBTYPE_UPLOAD_START = 0

    private val NOTIF_TS_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

    data class WatchfaceInfo(
        val id: String,
        val name: String,
        val active: Boolean,
        val canDelete: Boolean
    )

    data class WatchAlarm(
        val id: Int,
        val hour: Int,
        val minute: Int,
        val repeatMode: Int = 1, // 0 once, 1 daily, 5 weekly
        val repeatFlags: Int = 0,
        val enabled: Boolean = true,
        val smart: Int = 2 // 1 smart, 2 normal
    )

    data class WatchReminder(
        val id: Int,
        val year: Int,
        val month: Int,
        val day: Int,
        val hour: Int,
        val minute: Int,
        val title: String,
        val repeatMode: Int = 0
    )

    data class WatchCalendarEvent(
        val title: String,
        val description: String,
        val location: String,
        val startSec: Long,
        val endSec: Long,
        val allDay: Boolean,
        val notifyMinBefore: Int = 10
    )

    data class ContactEntry(
        val displayName: String,
        val phoneNumber: String
    )

    data class DataUploadAck(
        val errno: Int,
        val resumePosition: Int,
        val chunkSize: Int
    )

    data class DismissTarget(
        val id: Int,
        val pkg: String,
        val key: String
    )

    data class DecodedCommand(
        val type: Int = 0,
        val subtype: Int = 0,
        val status: Int? = null,
        val deviceVerifyNonce: ByteArray? = null,
        val deviceVerifyHmac: ByteArray? = null,
        val authStep4Ok: Boolean = false,
        val batteryLevel: Int? = null,
        val batteryCharging: Boolean? = null,
        val deviceModel: String? = null,
        val deviceFirmware: String? = null,
        val deviceSerial: String? = null,
        val activityFileIdsBytes: ByteArray? = null,
        val realtimeHeartRate: Int? = null,
        val realtimeSteps: Int? = null,
        val watchfaces: List<WatchfaceInfo> = emptyList(),
        val watchfaceInstallStatus: Int? = null,
        val dataUploadAck: DataUploadAck? = null,
        val findPhoneCode: Int? = null,
        val mediaKey: Int? = null,
        val mediaVolume: Int? = null,
        val dismissTargets: List<DismissTarget> = emptyList(),
        val requestedPhoneNumber: String? = null,
        val silentModeFromWatch: Boolean? = null,
        val alarms: List<WatchAlarm> = emptyList(),
        val reminders: List<WatchReminder> = emptyList(),
        val worldClocks: List<String> = emptyList(),
        val workoutOpenSport: Int? = null,
        val workoutStatus: Int? = null,
        val rawPayloadHex: String? = null
    )

    // ── Outbound Builders ───────────────────────────────────────────────────

    /** Step 1: Command(type=1, subtype=26, auth=Account(appVerify=AppVerify(nonce))) */
    fun buildAuthStep1(phoneNonce16: ByteArray, deviceId: String? = null): ByteArray {
        val appVerify = ProtoWriter().apply {
            writeBytes(1, phoneNonce16)
            if (!deviceId.isNullOrBlank()) writeString(2, deviceId)
        }.toByteArray()
        val account = ProtoWriter().apply {
            writeBytes(30, appVerify)
        }.toByteArray()
        return buildCommand(TYPE_AUTH, SUBTYPE_AUTH_NONCE, fieldTag = 3, fieldBytes = account)
    }

    /** CompanionDevice payload (encrypted via AES-128-CCM inside Auth Step 3) */
    fun buildCompanionDevice(
        platformType: Int = 0, // 0 = Android (unlocks full feature set, matching AstroBox/Mi Fitness)
        apiLevel: Float,
        phoneModel: String,
        region2: String
    ): ByteArray = ProtoWriter().apply {
        writeVarint(1, platformType.toLong())
        writeFloat32(2, apiLevel)
        writeString(3, phoneModel)
        // Unlock full companion capability bitmask (0xFFFFFFFF) so watchface/mass commands are permitted
        writeVarint(4, 0xFFFFFFFFL)
        writeString(5, region2.take(2).uppercase())
    }.toByteArray()

    /** Step 3: Command(type=1, subtype=27, auth=Account(appConfirm=AppConfirm(hmac, encDevInfo))) */
    fun buildAuthStep3(encryptedNonces32: ByteArray, encryptedDeviceInfo: ByteArray): ByteArray {
        val appConfirm = ProtoWriter().apply {
            writeBytes(1, encryptedNonces32)
            writeBytes(2, encryptedDeviceInfo)
        }.toByteArray()
        val account = ProtoWriter().apply {
            writeBytes(32, appConfirm)
        }.toByteArray()
        return buildCommand(TYPE_AUTH, SUBTYPE_AUTH_CONFIRM, fieldTag = 3, fieldBytes = account)
    }

    fun buildGetBattery(): ByteArray = buildCommand(TYPE_SYSTEM, SUBTYPE_BATTERY)

    fun buildGetDeviceInfo(): ByteArray = buildCommand(TYPE_SYSTEM, SUBTYPE_DEVICE_INFO)

    fun buildSetClock(now: ZonedDateTime = ZonedDateTime.now()): ByteArray {
        val date = ProtoWriter().apply {
            writeVarint(1, now.year.toLong())
            writeVarint(2, now.monthValue.toLong())
            writeVarint(3, now.dayOfMonth.toLong())
        }.toByteArray()
        val time = ProtoWriter().apply {
            writeVarint(1, now.hour.toLong())
            writeVarint(2, now.minute.toLong())
            writeVarint(3, now.second.toLong())
            writeVarint(4, (now.nano / 1_000_000).toLong())
        }.toByteArray()
        val totalQuarterHours = now.offset.totalSeconds / 900
        val dstQuarterHours = if (now.zone.rules.isDaylightSavings(now.toInstant())) {
            (now.zone.rules.getDaylightSavings(now.toInstant()).seconds / 900).toInt()
        } else 0
        val stdQuarterHours = totalQuarterHours - dstQuarterHours
        val tz = ProtoWriter().apply {
            writeSint32(1, stdQuarterHours)
            writeSint32(2, dstQuarterHours)
            writeString(3, now.zone.id)
        }.toByteArray()
        val clock = ProtoWriter().apply {
            writeBytes(1, date)
            writeBytes(2, time)
            writeBytes(3, tz)
            writeVarint(4, 0L) // 24-hour clock
        }.toByteArray()
        val system = ProtoWriter().apply {
            writeBytes(4, clock)
        }.toByteArray()
        return buildCommand(TYPE_SYSTEM, SUBTYPE_CLOCK, fieldTag = 4, fieldBytes = system)
    }

    fun buildActivityFetchToday(forceFull: Boolean = false): ByteArray {
        val req = ProtoWriter().apply {
            writeVarint(1, if (forceFull) 1L else 0L)
        }.toByteArray()
        val health = ProtoWriter().apply {
            writeBytes(5, req)
        }.toByteArray()
        return buildCommand(TYPE_HEALTH, SUBTYPE_ACTIVITY_FETCH_TODAY, fieldTag = 10, fieldBytes = health)
    }

    fun buildActivityFetchPast(): ByteArray = buildCommand(TYPE_HEALTH, SUBTYPE_ACTIVITY_FETCH_PAST)

    fun buildActivityFetchRequest(fileId7: ByteArray): ByteArray {
        require(fileId7.size == 7)
        val health = ProtoWriter().apply {
            writeBytes(2, fileId7)
        }.toByteArray()
        return buildCommand(TYPE_HEALTH, SUBTYPE_ACTIVITY_FETCH_REQUEST, fieldTag = 10, fieldBytes = health)
    }

    fun buildActivityFetchAck(fileIds: ByteArray): ByteArray {
        require(fileIds.isNotEmpty() && fileIds.size % 7 == 0)
        val health = ProtoWriter().apply {
            writeBytes(3, fileIds)
        }.toByteArray()
        return buildCommand(TYPE_HEALTH, SUBTYPE_ACTIVITY_FETCH_ACK, fieldTag = 10, fieldBytes = health)
    }

    // ── Weather Builders (wear_weather.proto, Command field 12) ─────────────

    fun buildWeatherPrefsCelsius(): ByteArray {
        val prefs = ProtoWriter().apply {
            writeVarint(1, 1L) // 1 = Celsius
        }.toByteArray()
        val weather = ProtoWriter().apply {
            writeBytes(6, prefs)
        }.toByteArray()
        return buildCommand(TYPE_WEATHER, SUBTYPE_WEATHER_SET_PREFS, fieldTag = 12, fieldBytes = weather)
    }

    fun buildWeatherGetLocations(): ByteArray =
        buildCommand(TYPE_WEATHER, SUBTYPE_WEATHER_GET_LOCATIONS)

    fun buildWeatherAddLocation(code: String, name: String): ByteArray {
        val loc = encodeWeatherLocation(code, name)
        val weather = ProtoWriter().apply {
            writeBytes(5, loc)
        }.toByteArray()
        return buildCommand(TYPE_WEATHER, SUBTYPE_WEATHER_ADD_LOCATION, fieldTag = 12, fieldBytes = weather)
    }

    fun buildWeatherSetLocations(code: String, name: String): ByteArray {
        val locations = ProtoWriter().apply {
            writeBytes(1, encodeWeatherLocation(code, name))
        }.toByteArray()
        val weather = ProtoWriter().apply {
            writeBytes(4, locations)
        }.toByteArray()
        return buildCommand(TYPE_WEATHER, SUBTYPE_WEATHER_SET_LOCATIONS, fieldTag = 12, fieldBytes = weather)
    }

    fun buildWeatherCurrent(snap: XiaomiWeatherFetcher.WatchWeatherSnapshot): ByteArray {
        val current = ProtoWriter().apply {
            writeBytes(1, encodeWeatherMetadata(snap))
            writeVarint(2, snap.conditionXiaomi.coerceIn(0, 33).toLong())
            writeBytes(3, encodeWeatherUnitValue("℃", snap.currentTempC))
            writeBytes(4, encodeWeatherUnitValue("%", snap.humidityPct))
            writeBytes(5, encodeWeatherUnitValue(snap.windDirDeg.toString(), snap.windBeaufort))
            writeBytes(6, encodeWeatherUnitValue("", snap.uvIndex))
            writeBytes(7, encodeWeatherUnitValue("Unknown", 0))
            writeBytes(8, ByteArray(0)) // WeatherWarnings
            writeFloat32(9, snap.pressureHpa * 100f) // Pa
        }.toByteArray()
        val weather = ProtoWriter().apply {
            writeBytes(1, current)
        }.toByteArray()
        return buildCommand(TYPE_WEATHER, SUBTYPE_WEATHER_CURRENT, fieldTag = 12, fieldBytes = weather)
    }

    fun buildWeatherDailyForecast(snap: XiaomiWeatherFetcher.WatchWeatherSnapshot): ByteArray {
        val entries = ProtoWriter().apply {
            for (item in snap.daily.take(7)) {
                val sunriseSunset = ProtoWriter().apply {
                    writeString(1, item.sunriseIso)
                    writeString(2, item.sunsetIso)
                }.toByteArray()
                val cond = item.conditionXiaomi.coerceIn(0, 33)
                val entry = ProtoWriter().apply {
                    writeBytes(1, encodeWeatherUnitValue("Unknown", 0))
                    writeBytes(2, encodeWeatherRange(cond, cond))
                    // Xiaomi firmware expects from=maxTempC, to=minTempC
                    writeBytes(3, encodeWeatherRange(from = item.maxTempC, to = item.minTempC))
                    writeString(4, "℃")
                    writeBytes(5, sunriseSunset)
                }.toByteArray()
                writeBytes(1, entry)
            }
        }.toByteArray()
        val forecast = ProtoWriter().apply {
            writeBytes(1, encodeWeatherMetadata(snap))
            writeBytes(2, entries)
        }.toByteArray()
        val weather = ProtoWriter().apply {
            writeBytes(2, forecast)
        }.toByteArray()
        return buildCommand(TYPE_WEATHER, SUBTYPE_WEATHER_DAILY, fieldTag = 12, fieldBytes = weather)
    }

    fun buildWeatherHourlyForecast(snap: XiaomiWeatherFetcher.WatchWeatherSnapshot): ByteArray {
        val entries = ProtoWriter().apply {
            for (item in snap.hourly.take(23)) {
                val cond = item.conditionXiaomi.coerceIn(0, 33)
                val entry = ProtoWriter().apply {
                    writeBytes(1, encodeWeatherUnitValue("Unknown", 0))
                    writeBytes(2, encodeWeatherRange(from = 0, to = cond))
                    writeBytes(3, encodeWeatherRange(from = 0, to = item.tempC))
                    writeString(4, "℃")
                    writeBytes(6, encodeWeatherUnitValue(item.windDirDeg.toString(), item.windBeaufort))
                }.toByteArray()
                writeBytes(1, entry)
            }
        }.toByteArray()
        val forecast = ProtoWriter().apply {
            writeBytes(1, encodeWeatherMetadata(snap))
            writeBytes(2, entries)
        }.toByteArray()
        val weather = ProtoWriter().apply {
            writeBytes(2, forecast)
        }.toByteArray()
        return buildCommand(TYPE_WEATHER, SUBTYPE_WEATHER_HOURLY, fieldTag = 12, fieldBytes = weather)
    }

    private fun encodeWeatherLocation(code: String, name: String): ByteArray = ProtoWriter().apply {
        writeString(1, code)
        writeString(2, name)
    }.toByteArray()

    private fun encodeWeatherMetadata(snap: XiaomiWeatherFetcher.WatchWeatherSnapshot): ByteArray = ProtoWriter().apply {
        writeString(1, snap.publicationIso)
        writeString(2, "") // cityName empty matches Gadgetbridge XiaomiWeatherService
        writeString(3, snap.locationName)
        writeString(4, snap.locationKey)
        writeVarint(5, 1L) // isCurrentLocation = true
    }.toByteArray()

    private fun encodeWeatherUnitValue(unit: String, value: Int): ByteArray = ProtoWriter().apply {
        writeString(1, unit)
        writeSint32(2, value) // sint32 zigzag for negative temperatures
    }.toByteArray()

    private fun encodeWeatherRange(from: Int, to: Int): ByteArray = ProtoWriter().apply {
        writeSint32(1, from)
        writeSint32(2, to)
    }.toByteArray()

    private fun encodeHourMinute(hour: Int, minute: Int): ByteArray = ProtoWriter().apply {
        writeVarint(1, hour.coerceIn(0, 23).toLong())
        writeVarint(2, minute.coerceIn(0, 59).toLong())
    }.toByteArray()

    private fun encodeDate(year: Int, month: Int, day: Int): ByteArray = ProtoWriter().apply {
        writeVarint(1, year.toLong())
        writeVarint(2, month.coerceIn(1, 12).toLong())
        writeVarint(3, day.coerceIn(1, 31).toLong())
    }.toByteArray()

    private fun encodeTime(hour: Int, minute: Int, second: Int = 0): ByteArray = ProtoWriter().apply {
        writeVarint(1, hour.coerceIn(0, 23).toLong())
        writeVarint(2, minute.coerceIn(0, 59).toLong())
        writeVarint(3, second.coerceIn(0, 59).toLong())
    }.toByteArray()

    // ── #1 Notifications & Calls (wear_notification.proto, field 9) ──────────

    fun buildNotificationSend(
        id: Int,
        pkg: String,
        appName: String,
        title: String,
        body: String,
        key: String,
        isCall: Boolean,
        timestampMs: Long
    ): ByteArray {
        val ts = Instant.ofEpochMilli(timestampMs).atZone(ZoneId.systemDefault()).format(NOTIF_TS_FMT)
        val n3 = ProtoWriter().apply {
            writeString(1, pkg)
            writeString(2, appName.ifBlank { "UNKNOWN" })
            writeString(3, title)
            writeString(4, "")
            writeString(5, body)
            writeString(6, ts)
            writeVarint(7, id.toLong() and 0xFFFFFFFFL)
            if (isCall) {
                writeBool(8, true)
                writeBool(11, false)
            }
            if (key.isNotBlank()) {
                writeString(12, key)
                writeBool(13, true)
            }
        }.toByteArray()
        val n2 = ProtoWriter().apply { writeBytes(1, n3) }.toByteArray()
        val notif = ProtoWriter().apply { writeBytes(3, n2) }.toByteArray()
        return buildCommand(TYPE_NOTIFICATION, SUBTYPE_NOTIF_SEND, fieldTag = 9, fieldBytes = notif)
    }

    fun buildNotificationDismiss(id: Int, pkg: String, key: String): ByteArray {
        val nid = ProtoWriter().apply {
            writeVarint(1, id.toLong() and 0xFFFFFFFFL)
            writeString(2, pkg)
            if (key.isNotBlank()) writeString(4, key)
        }.toByteArray()
        val dismiss = ProtoWriter().apply { writeBytes(1, nid) }.toByteArray()
        val notif = ProtoWriter().apply { writeBytes(4, dismiss) }.toByteArray()
        return buildCommand(TYPE_NOTIFICATION, SUBTYPE_NOTIF_DISMISS, fieldTag = 9, fieldBytes = notif)
    }

    fun buildScreenOnOnNotifications(enabled: Boolean): ByteArray {
        val notif = ProtoWriter().apply { writeBool(7, enabled) }.toByteArray()
        return buildCommand(TYPE_NOTIFICATION, SUBTYPE_SCREEN_ON_SET, fieldTag = 9, fieldBytes = notif)
    }

    // ── #2 Music Control (wear_media.proto, field 20) ────────────────────────

    fun buildMusicInfo(
        state: Int,
        volume: Int,
        track: String,
        artist: String,
        positionSec: Int,
        durationSec: Int
    ): ByteArray {
        val info = ProtoWriter().apply {
            writeVarint(1, state.coerceIn(0, 2).toLong())
            writeVarint(2, volume.coerceIn(0, 100).toLong())
            if (track.isNotEmpty()) writeString(4, track)
            if (artist.isNotEmpty()) writeString(5, artist)
            writeVarint(6, positionSec.coerceAtLeast(0).toLong())
            writeVarint(7, durationSec.coerceAtLeast(0).toLong())
        }.toByteArray()
        val music = ProtoWriter().apply { writeBytes(1, info) }.toByteArray()
        return buildCommand(TYPE_MUSIC, SUBTYPE_MUSIC_SEND, fieldTag = 20, fieldBytes = music)
    }

    // ── #3 Find Watch / #4 Camera / #6 DND & Silent (wear_system.proto, 4) ───

    fun buildFindWatch(start: Boolean): ByteArray {
        val sys = ProtoWriter().apply { writeVarint(5, if (start) 0L else 1L) }.toByteArray()
        return buildCommand(TYPE_SYSTEM, SUBTYPE_FIND_WATCH, fieldTag = 4, fieldBytes = sys)
    }

    fun buildCameraRemoteSet(enabled: Boolean): ByteArray {
        val cam = ProtoWriter().apply { writeBool(1, enabled) }.toByteArray()
        val sys = ProtoWriter().apply { writeBytes(15, cam) }.toByteArray()
        return buildCommand(TYPE_SYSTEM, SUBTYPE_CAMERA_SET, fieldTag = 4, fieldBytes = sys)
    }

    fun buildDndSet(enabled: Boolean): ByteArray {
        val dnd = ProtoWriter().apply { writeVarint(1, if (enabled) 0L else 2L) }.toByteArray()
        val sys = ProtoWriter().apply { writeBytes(11, dnd) }.toByteArray()
        return buildCommand(TYPE_SYSTEM, SUBTYPE_DND_SET, fieldTag = 4, fieldBytes = sys)
    }

    fun buildDndSyncMiscSet(enabled: Boolean): ByteArray {
        val sync = ProtoWriter().apply { writeVarint(1, if (enabled) 1L else 0L) }.toByteArray()
        val misc = ProtoWriter().apply { writeBytes(2, sync) }.toByteArray()
        val sys = ProtoWriter().apply { writeBytes(35, misc) }.toByteArray()
        return buildCommand(TYPE_SYSTEM, SUBTYPE_MISC_SET, fieldTag = 4, fieldBytes = sys)
    }

    fun buildPhoneSilentModeSet(silent: Boolean): ByteArray {
        val mode = ProtoWriter().apply { writeBool(1, silent) }.toByteArray()
        val wrap = ProtoWriter().apply { writeBytes(1, mode) }.toByteArray()
        val sys = ProtoWriter().apply { writeBytes(37, wrap) }.toByteArray()
        return buildCommand(TYPE_SYSTEM, SUBTYPE_SILENT_SET_FROM_PHONE, fieldTag = 4, fieldBytes = sys)
    }

    // ── #5 Contacts / Caller ID (wear_contact.proto, field 23) ───────────────

    fun buildContactResponse(name: String, phone: String): ByteArray {
        val info = ProtoWriter().apply {
            writeString(1, name)
            writeString(2, phone)
        }.toByteArray()
        val pb = ProtoWriter().apply { writeBytes(3, info) }.toByteArray()
        return buildCommand(TYPE_PHONEBOOK, SUBTYPE_CONTACT_RESPONSE, fieldTag = 23, fieldBytes = pb)
    }

    fun buildContactListSet(contacts: List<ContactEntry>): ByteArray {
        val list = ProtoWriter().apply {
            for (c in contacts.take(10)) {
                val info = ProtoWriter().apply {
                    writeString(1, c.displayName)
                    writeString(2, c.phoneNumber)
                }.toByteArray()
                writeBytes(1, info)
            }
        }.toByteArray()
        val pb = ProtoWriter().apply { writeBytes(4, list) }.toByteArray()
        return buildCommand(TYPE_PHONEBOOK, SUBTYPE_CONTACT_LIST_SET, fieldTag = 23, fieldBytes = pb)
    }

    // ── #6/#7 Schedule: Sleep, Alarms, Reminders, World Clocks (field 19) ────

    fun buildSleepModeSet(enabled: Boolean, startH: Int, startM: Int, endH: Int, endM: Int): ByteArray {
        val sched = ProtoWriter().apply {
            writeBytes(1, encodeHourMinute(startH, startM))
            writeBytes(2, encodeHourMinute(endH, endM))
            writeVarint(3, 0L)
        }.toByteArray()
        val sleep = ProtoWriter().apply {
            writeBool(1, enabled)
            writeBytes(2, sched)
        }.toByteArray()
        val s = ProtoWriter().apply { writeBytes(9, sleep) }.toByteArray()
        return buildCommand(TYPE_SCHEDULE, SUBTYPE_SLEEP_SET, fieldTag = 19, fieldBytes = s)
    }

    fun buildAlarmsGet(): ByteArray = buildCommand(TYPE_SCHEDULE, SUBTYPE_ALARMS_GET)

    fun buildAlarmCreate(
        hour: Int,
        minute: Int,
        repeatMode: Int = 1,
        repeatFlags: Int = 0,
        enabled: Boolean = true,
        smart: Int = 2
    ): ByteArray {
        val details = encodeAlarmDetails(hour, minute, repeatMode, repeatFlags, enabled, smart)
        val s = ProtoWriter().apply { writeBytes(2, details) }.toByteArray()
        return buildCommand(TYPE_SCHEDULE, SUBTYPE_ALARM_CREATE, fieldTag = 19, fieldBytes = s)
    }

    fun buildAlarmEdit(alarm: WatchAlarm): ByteArray {
        val info = ProtoWriter().apply {
            writeVarint(1, alarm.id.toLong())
            writeBytes(2, encodeAlarmDetails(alarm.hour, alarm.minute, alarm.repeatMode, alarm.repeatFlags, alarm.enabled, alarm.smart))
        }.toByteArray()
        val s = ProtoWriter().apply { writeBytes(3, info) }.toByteArray()
        return buildCommand(TYPE_SCHEDULE, SUBTYPE_ALARM_EDIT, fieldTag = 19, fieldBytes = s)
    }

    fun buildAlarmDelete(ids: List<Int>): ByteArray {
        val del = ProtoWriter().apply {
            for (id in ids) writeVarint(1, id.toLong())
        }.toByteArray()
        val s = ProtoWriter().apply { writeBytes(5, del) }.toByteArray()
        return buildCommand(TYPE_SCHEDULE, SUBTYPE_ALARM_DELETE, fieldTag = 19, fieldBytes = s)
    }

    private fun encodeAlarmDetails(
        hour: Int,
        minute: Int,
        repeatMode: Int,
        repeatFlags: Int,
        enabled: Boolean,
        smart: Int
    ): ByteArray = ProtoWriter().apply {
        writeBytes(2, encodeHourMinute(hour, minute))
        writeVarint(3, repeatMode.toLong())
        if (repeatMode == 5) writeVarint(4, repeatFlags.toLong())
        writeBool(5, enabled)
        writeVarint(7, smart.toLong())
    }.toByteArray()

    fun buildRemindersGet(): ByteArray = buildCommand(TYPE_SCHEDULE, SUBTYPE_REMINDERS_GET)

    private fun encodeReminderDetailsUtc(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        title: String,
        repeatMode: Int,
        zoneId: ZoneId
    ): ByteArray {
        val utc = LocalDateTime.of(
            year.coerceIn(2000, 2099),
            month.coerceIn(1, 12),
            day.coerceIn(1, 31),
            hour.coerceIn(0, 23),
            minute.coerceIn(0, 59)
        ).atZone(zoneId).withZoneSameInstant(ZoneOffset.UTC)
        return ProtoWriter().apply {
            writeBytes(1, encodeDate(utc.year, utc.monthValue, utc.dayOfMonth))
            writeBytes(2, encodeTime(utc.hour, utc.minute, 0))
            writeVarint(3, repeatMode.toLong())
            writeVarint(4, 64L)
            writeString(5, title)
        }.toByteArray()
    }

    fun buildReminderCreate(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        title: String,
        repeatMode: Int = 0,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): ByteArray {
        val details = encodeReminderDetailsUtc(year, month, day, hour, minute, title, repeatMode, zoneId)
        val s = ProtoWriter().apply { writeBytes(14, details) }.toByteArray()
        return buildCommand(TYPE_SCHEDULE, SUBTYPE_REMINDER_CREATE, fieldTag = 19, fieldBytes = s)
    }

    fun buildReminderEdit(
        id: Int,
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        title: String,
        repeatMode: Int = 0,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): ByteArray {
        val details = encodeReminderDetailsUtc(year, month, day, hour, minute, title, repeatMode, zoneId)
        val info = ProtoWriter().apply {
            writeVarint(1, id.toLong())
            writeBytes(2, details)
        }.toByteArray()
        val s = ProtoWriter().apply { writeBytes(15, info) }.toByteArray()
        return buildCommand(TYPE_SCHEDULE, SUBTYPE_REMINDER_EDIT, fieldTag = 19, fieldBytes = s)
    }

    fun buildReminderDelete(ids: List<Int>): ByteArray {
        val del = ProtoWriter().apply {
            for (id in ids) writeVarint(1, id.toLong())
        }.toByteArray()
        val s = ProtoWriter().apply { writeBytes(17, del) }.toByteArray()
        return buildCommand(TYPE_SCHEDULE, SUBTYPE_REMINDER_DELETE, fieldTag = 19, fieldBytes = s)
    }

    fun buildWorldClocksGet(): ByteArray = buildCommand(TYPE_SCHEDULE, SUBTYPE_WORLD_CLOCKS_GET)

    // ── #8 Calendar Sync (wear_calendar.proto, field 14) ─────────────────────

    fun buildCalendarSync(events: List<WatchCalendarEvent>, disabled: Boolean): ByteArray {
        val list = ProtoWriter().apply {
            if (!disabled) {
                for (ev in events.take(30)) {
                    val info = ProtoWriter().apply {
                        writeString(1, ev.title)
                        if (ev.description.isNotBlank()) writeString(2, ev.description)
                        if (ev.location.isNotBlank()) writeString(3, ev.location)
                        writeVarint(4, ev.startSec.coerceAtLeast(0L))
                        writeVarint(5, ev.endSec.coerceAtLeast(ev.startSec))
                        writeBool(6, ev.allDay)
                        writeVarint(7, ev.notifyMinBefore.coerceAtLeast(0).toLong())
                    }.toByteArray()
                    writeBytes(1, info)
                }
            }
            writeBool(2, disabled)
        }.toByteArray()
        val cal = ProtoWriter().apply { writeBytes(2, list) }.toByteArray()
        return buildCommand(TYPE_CALENDAR, SUBTYPE_CALENDAR_SET, fieldTag = 14, fieldBytes = cal)
    }

    // ── #9 Live Running GPS Assist (wear_fitness.proto, field 10) ────────────

    fun buildWorkoutOpenReply(code: Int = 0, selectedVersion: Int = 2, gpsAccuracy: Int = 2): ByteArray {
        val reply = ProtoWriter().apply {
            writeVarint(1, code.toLong())
            writeVarint(2, selectedVersion.toLong())
            writeVarint(3, gpsAccuracy.toLong())
        }.toByteArray()
        val h = ProtoWriter().apply { writeBytes(26, reply) }.toByteArray()
        return buildCommand(TYPE_HEALTH, SUBTYPE_WORKOUT_OPEN, fieldTag = 10, fieldBytes = h)
    }

    fun buildWorkoutLocation(
        tsSec: Long,
        latitude: Double,
        longitude: Double,
        altitude: Double,
        speedMs: Float,
        bearingDeg: Float,
        horizontalAccuracyM: Float? = null
    ): ByteArray {
        val loc = ProtoWriter().apply {
            writeVarint(1, 2L)
            writeVarint(2, tsSec.coerceAtLeast(0L))
            writeDouble(3, longitude)
            writeDouble(4, latitude)
            writeDouble(5, altitude)
            writeFloat32(6, speedMs)
            writeFloat32(7, bearingDeg)
            if (horizontalAccuracyM != null && horizontalAccuracyM in 0.5f..50f) {
                writeFloat32(8, horizontalAccuracyM)
            }
        }.toByteArray()
        val h = ProtoWriter().apply { writeBytes(40, loc) }.toByteArray()
        return buildCommand(TYPE_HEALTH, SUBTYPE_WORKOUT_LOCATION, fieldTag = 10, fieldBytes = h)
    }

    // ── #10 Watchfaces & DataUpload (fields 6 & 24) ──────────────────────────

    fun buildWatchfaceListGet(): ByteArray = buildCommand(TYPE_WATCHFACE, SUBTYPE_WF_LIST)

    fun buildWatchfaceSet(id: String): ByteArray {
        val wf = ProtoWriter().apply { writeString(2, id) }.toByteArray()
        return buildCommand(TYPE_WATCHFACE, SUBTYPE_WF_SET, fieldTag = 6, fieldBytes = wf)
    }

    fun buildWatchfaceDelete(id: String): ByteArray {
        val wf = ProtoWriter().apply { writeString(2, id) }.toByteArray()
        return buildCommand(TYPE_WATCHFACE, SUBTYPE_WF_DELETE, fieldTag = 6, fieldBytes = wf)
    }

    fun buildWatchfaceInstallStart(
        id: String,
        sizeBytes: Int,
        versionCode: Long? = 65536L
    ): ByteArray {
        val start = ProtoWriter().apply {
            writeString(1, id)
            writeVarint(2, sizeBytes.toLong())
            if (versionCode != null) writeVarint(3, versionCode)
        }.toByteArray()
        val wf = ProtoWriter().apply { writeBytes(6, start) }.toByteArray()
        return buildCommand(TYPE_WATCHFACE, SUBTYPE_WF_INSTALL, fieldTag = 6, fieldBytes = wf)
    }

    fun prepareStatusName(status: Int): String = when (status) {
        0 -> "READY"
        1 -> "BUSY (часы заняты)"
        2 -> "DUPLICATED (уже установлен)"
        3 -> "LOW_STORAGE (нет памяти)"
        4 -> "LOW_BATTERY (низкий заряд)"
        5 -> "DOWNGRADE (ID уже занят)"
        6 -> "OP_NOT_SUPPORT (не поддерживается)"
        7 -> "EXCEED_QUANTITY_LIMIT (лимит слотов)"
        8 -> "NETWORK_ERROR"
        255 -> "FAILED"
        else -> "status=$status"
    }

    fun buildDataUploadRequest(type: Int, md5: ByteArray, sizeBytes: Int): ByteArray {
        val req = ProtoWriter().apply {
            writeVarint(1, type.toLong())
            writeBytes(2, md5)
            writeVarint(3, sizeBytes.toLong())
        }.toByteArray()
        val du = ProtoWriter().apply { writeBytes(1, req) }.toByteArray()
        return buildCommand(TYPE_DATA_UPLOAD, SUBTYPE_UPLOAD_START, fieldTag = 24, fieldBytes = du)
    }

    // ── #11 Remote Watch Settings (System field 4 & Health field 10) ─────────

    fun buildRaiseToWakeSet(mode: Int, startH: Int, startM: Int, endH: Int, endM: Int): ByteArray {
        val rtw = ProtoWriter().apply {
            writeVarint(1, mode.coerceIn(0, 2).toLong())
            if (mode == 1) {
                writeBytes(2, encodeHourMinute(startH, startM))
                writeBytes(3, encodeHourMinute(endH, endM))
            }
        }.toByteArray()
        val sys = ProtoWriter().apply { writeBytes(7, rtw) }.toByteArray()
        return buildCommand(TYPE_SYSTEM, SUBTYPE_RAISE_SET, fieldTag = 4, fieldBytes = sys)
    }

    fun buildDisplayItemsGet(): ByteArray = buildCommand(TYPE_SYSTEM, SUBTYPE_DISPLAY_ITEMS_GET)

    fun buildWidgetScreensGet(): ByteArray = buildCommand(TYPE_SYSTEM, SUBTYPE_WIDGET_SCREENS_GET)

    fun buildUserInfoGoals(
        heightCm: Int,
        weightKg: Float,
        maxHr: Int,
        goalSteps: Int,
        goalCalories: Int,
        goalStanding: Int
    ): ByteArray {
        val ui = ProtoWriter().apply {
            writeVarint(1, heightCm.coerceIn(110, 230).toLong())
            writeFloat32(2, weightKg.coerceIn(20f, 300f))
            writeVarint(5, maxHr.coerceIn(140, 220).toLong())
            writeVarint(6, goalCalories.coerceAtLeast(100).toLong())
            writeVarint(7, goalSteps.coerceAtLeast(1000).toLong())
            writeVarint(9, goalStanding.coerceIn(1, 24).toLong())
        }.toByteArray()
        val h = ProtoWriter().apply { writeBytes(1, ui) }.toByteArray()
        return buildCommand(TYPE_HEALTH, SUBTYPE_USER_INFO, fieldTag = 10, fieldBytes = h)
    }

    fun buildSpo2ConfigSet(mode: Int, lowAlertThreshold: Int = 90): ByteArray {
        val alarm = ProtoWriter().apply {
            writeBool(1, lowAlertThreshold > 0)
            if (lowAlertThreshold > 0) writeVarint(2, lowAlertThreshold.toLong())
        }.toByteArray()
        val spo2 = ProtoWriter().apply {
            writeVarint(1, 1L)
            writeVarint(2, mode.coerceIn(0, 2).toLong())
            writeVarint(3, 10L)
            writeBytes(4, alarm)
        }.toByteArray()
        val h = ProtoWriter().apply { writeBytes(7, spo2) }.toByteArray()
        return buildCommand(TYPE_HEALTH, SUBTYPE_SPO2_SET, fieldTag = 10, fieldBytes = h)
    }

    fun buildHeartRateConfigSet(
        disabled: Boolean,
        intervalMin: Int,
        highAlert: Int,
        lowAlert: Int
    ): ByteArray {
        val adv = ProtoWriter().apply { writeBool(1, !disabled) }.toByteArray()
        val low = ProtoWriter().apply {
            writeBool(1, lowAlert > 0)
            if (lowAlert > 0) writeVarint(2, lowAlert.toLong())
        }.toByteArray()
        val hr = ProtoWriter().apply {
            writeBool(1, disabled)
            writeVarint(2, intervalMin.coerceAtLeast(0).toLong())
            writeBool(3, highAlert > 0)
            if (highAlert > 0) writeVarint(4, highAlert.toLong())
            writeBytes(5, adv)
            writeVarint(7, 1L)
            writeBytes(8, low)
        }.toByteArray()
        val h = ProtoWriter().apply { writeBytes(8, hr) }.toByteArray()
        return buildCommand(TYPE_HEALTH, SUBTYPE_HR_SET, fieldTag = 10, fieldBytes = h)
    }

    fun buildStandingReminderSet(enabled: Boolean): ByteArray {
        val sr = ProtoWriter().apply {
            writeBool(1, enabled)
            writeBytes(2, encodeHourMinute(8, 0))
            writeBytes(3, encodeHourMinute(22, 0))
            writeBool(4, false)
        }.toByteArray()
        val h = ProtoWriter().apply { writeBytes(9, sr) }.toByteArray()
        return buildCommand(TYPE_HEALTH, SUBTYPE_STANDING_SET, fieldTag = 10, fieldBytes = h)
    }

    fun buildStressConfigSet(allDay: Boolean, relaxReminder: Boolean): ByteArray {
        val relax = ProtoWriter().apply {
            writeBool(1, relaxReminder)
            writeVarint(2, 0L)
        }.toByteArray()
        val stress = ProtoWriter().apply {
            writeBool(1, allDay)
            writeBytes(2, relax)
        }.toByteArray()
        val h = ProtoWriter().apply { writeBytes(10, stress) }.toByteArray()
        return buildCommand(TYPE_HEALTH, SUBTYPE_STRESS_SET, fieldTag = 10, fieldBytes = h)
    }

    private fun buildCommand(
        type: Int,
        subtype: Int,
        fieldTag: Int? = null,
        fieldBytes: ByteArray? = null
    ): ByteArray = ProtoWriter().apply {
        writeVarint(1, type.toLong())
        writeVarint(2, subtype.toLong())
        if (fieldTag != null && fieldBytes != null) {
            writeBytes(fieldTag, fieldBytes)
        }
    }.toByteArray()

    // ── Inbound Decoder ─────────────────────────────────────────────────────

    fun decodeCommand(bytes: ByteArray, zoneId: ZoneId = ZoneId.systemDefault()): DecodedCommand {
        var type = 0
        var subtype = 0
        var status: Int? = null
        var authBytes: ByteArray? = null
        var systemBytes: ByteArray? = null
        var watchfaceBytes: ByteArray? = null
        var notificationBytes: ByteArray? = null
        var healthBytes: ByteArray? = null
        var scheduleBytes: ByteArray? = null
        var musicBytes: ByteArray? = null
        var phonebookBytes: ByteArray? = null
        var dataUploadBytes: ByteArray? = null

        val r = ProtoReader(bytes)
        while (r.hasMore()) {
            val (field, wire) = r.readTag() ?: break
            when (field) {
                1 -> type = r.readVarint().toInt()
                2 -> subtype = r.readVarint().toInt()
                3 -> authBytes = r.readLengthDelimited()
                4 -> systemBytes = r.readLengthDelimited()
                6 -> watchfaceBytes = r.readLengthDelimited()
                9 -> notificationBytes = r.readLengthDelimited()
                10 -> healthBytes = r.readLengthDelimited()
                19 -> scheduleBytes = r.readLengthDelimited()
                20 -> musicBytes = r.readLengthDelimited()
                23 -> phonebookBytes = r.readLengthDelimited()
                24 -> dataUploadBytes = r.readLengthDelimited()
                100 -> status = r.readVarint().toInt()
                else -> r.skip(wire)
            }
        }

        var devNonce: ByteArray? = null
        var devHmac: ByteArray? = null
        var authStep4Ok = false
        authBytes?.let { ab ->
            val ar = ProtoReader(ab)
            while (ar.hasMore()) {
                val (f, w) = ar.readTag() ?: break
                when (f) {
                    31 -> { // Auth.DeviceVerify
                        val dvr = ProtoReader(ar.readLengthDelimited())
                        while (dvr.hasMore()) {
                            val (df, dw) = dvr.readTag() ?: break
                            when (df) {
                                1 -> devNonce = dvr.readLengthDelimited()
                                2 -> devHmac = dvr.readLengthDelimited()
                                else -> dvr.skip(dw)
                            }
                        }
                    }
                    33 -> { // Auth.DeviceConfirm
                        ar.readLengthDelimited()
                        authStep4Ok = true
                    }
                    else -> ar.skip(w)
                }
            }
        }

        var batteryLevel: Int? = null
        var batteryCharging: Boolean? = null
        var model: String? = null
        var firmware: String? = null
        var serial: String? = null
        var findPhoneCode: Int? = null
        var silentModeFromWatch: Boolean? = null
        systemBytes?.let { sb ->
            val sr = ProtoReader(sb)
            while (sr.hasMore()) {
                val (f, w) = sr.readTag() ?: break
                when (f) {
                    2 -> { // Power -> Battery(1)
                        val pr = ProtoReader(sr.readLengthDelimited())
                        while (pr.hasMore()) {
                            val (pf, pw) = pr.readTag() ?: break
                            if (pf == 1) {
                                val br = ProtoReader(pr.readLengthDelimited())
                                while (br.hasMore()) {
                                    val (bf, bw) = br.readTag() ?: break
                                    when (bf) {
                                        1 -> batteryLevel = br.readVarint().toInt()
                                        2 -> batteryCharging = (br.readVarint().toInt() == 1)
                                        else -> br.skip(bw)
                                    }
                                }
                            } else pr.skip(pw)
                        }
                    }
                    3 -> { // DeviceInfo
                        val dr = ProtoReader(sr.readLengthDelimited())
                        while (dr.hasMore()) {
                            val (df, dw) = dr.readTag() ?: break
                            when (df) {
                                1 -> serial = dr.readString()
                                2 -> firmware = dr.readString()
                                4 -> model = dr.readString()
                                else -> dr.skip(dw)
                            }
                        }
                    }
                    5 -> findPhoneCode = sr.readVarint().toInt()
                    37 -> { // PhoneSilentModeSet -> PhoneSilentMode(1) -> silent(1)
                        val wr = ProtoReader(sr.readLengthDelimited())
                        while (wr.hasMore()) {
                            val (wf, ww) = wr.readTag() ?: break
                            if (wf == 1) {
                                val mr = ProtoReader(wr.readLengthDelimited())
                                while (mr.hasMore()) {
                                    val (mf, mw) = mr.readTag() ?: break
                                    if (mf == 1) silentModeFromWatch = (mr.readVarint() != 0L)
                                    else mr.skip(mw)
                                }
                            } else wr.skip(ww)
                        }
                    }
                    48 -> { // BasicDeviceState
                        val bsr = ProtoReader(sr.readLengthDelimited())
                        while (bsr.hasMore()) {
                            val (bf, bw) = bsr.readTag() ?: break
                            when (bf) {
                                1 -> batteryCharging = (bsr.readVarint() != 0L)
                                2 -> batteryLevel = bsr.readVarint().toInt()
                                else -> bsr.skip(bw)
                            }
                        }
                    }
                    else -> sr.skip(w)
                }
            }
        }

        val watchfaces = mutableListOf<WatchfaceInfo>()
        var wfInstallStatus: Int? = null
        watchfaceBytes?.let { wb ->
            val wr = ProtoReader(wb)
            while (wr.hasMore()) {
                val (f, w) = wr.readTag() ?: break
                when (f) {
                    1 -> { // WatchfaceList
                        val lr = ProtoReader(wr.readLengthDelimited())
                        while (lr.hasMore()) {
                            val (lf, lw) = lr.readTag() ?: break
                            if (lf == 1) {
                                val ir = ProtoReader(lr.readLengthDelimited())
                                var id = ""; var name = ""; var active = false; var canDel = false
                                while (ir.hasMore()) {
                                    val (iField, iWire) = ir.readTag() ?: break
                                    when (iField) {
                                        1 -> id = ir.readString()
                                        2 -> name = ir.readString()
                                        3 -> active = ir.readVarint() != 0L
                                        4 -> canDel = ir.readVarint() != 0L
                                        else -> ir.skip(iWire)
                                    }
                                }
                                if (id.isNotBlank()) watchfaces.add(WatchfaceInfo(id, name.ifBlank { id }, active, canDel))
                            } else lr.skip(lw)
                        }
                    }
                    5 -> wfInstallStatus = wr.readVarint().toInt()
                    7 -> { // InstallResult { 1: id, 2: code }
                        val ir = ProtoReader(wr.readLengthDelimited())
                        while (ir.hasMore()) {
                            val (ifd, iwr) = ir.readTag() ?: break
                            if (ifd == 2) wfInstallStatus = ir.readVarint().toInt()
                            else ir.skip(iwr)
                        }
                    }
                    9 -> { // PrepareReply { 1: id, 2: prepare_status, 3: select_compress_mode, 4: expected_slice_length }
                        val pr = ProtoReader(wr.readLengthDelimited())
                        while (pr.hasMore()) {
                            val (pfd, pwr) = pr.readTag() ?: break
                            if (pfd == 2) wfInstallStatus = pr.readVarint().toInt()
                            else pr.skip(pwr)
                        }
                    }
                    else -> wr.skip(w)
                }
            }
        }

        val dismissTargets = mutableListOf<DismissTarget>()
        notificationBytes?.let { nb ->
            val nr = ProtoReader(nb)
            while (nr.hasMore()) {
                val (f, w) = nr.readTag() ?: break
                if (f == 4) { // NotificationDismiss
                    val dr = ProtoReader(nr.readLengthDelimited())
                    while (dr.hasMore()) {
                        val (df, dw) = dr.readTag() ?: break
                        if (df == 1) {
                            val idr = ProtoReader(dr.readLengthDelimited())
                            var nid = 0; var pkg = ""; var key = ""
                            while (idr.hasMore()) {
                                val (ifd, iwr) = idr.readTag() ?: break
                                when (ifd) {
                                    1 -> nid = idr.readVarint().toInt()
                                    2 -> pkg = idr.readString()
                                    4 -> key = idr.readString()
                                    else -> idr.skip(iwr)
                                }
                            }
                            dismissTargets.add(DismissTarget(nid, pkg, key))
                        } else dr.skip(dw)
                    }
                } else nr.skip(w)
            }
        }

        var mediaKey: Int? = null
        var mediaVol: Int? = null
        musicBytes?.let { mb ->
            val mr = ProtoReader(mb)
            while (mr.hasMore()) {
                val (f, w) = mr.readTag() ?: break
                if (f == 2) {
                    val kr = ProtoReader(mr.readLengthDelimited())
                    while (kr.hasMore()) {
                        val (kf, kw) = kr.readTag() ?: break
                        when (kf) {
                            1 -> mediaKey = kr.readVarint().toInt()
                            2 -> mediaVol = kr.readVarint().toInt()
                            else -> kr.skip(kw)
                        }
                    }
                } else mr.skip(w)
            }
        }

        var requestedPhone: String? = null
        phonebookBytes?.let { pb ->
            val pr = ProtoReader(pb)
            while (pr.hasMore()) {
                val (f, w) = pr.readTag() ?: break
                if (f == 2) requestedPhone = pr.readString()
                else pr.skip(w)
            }
        }

        var uploadAck: DataUploadAck? = null
        dataUploadBytes?.let { db ->
            val dr = ProtoReader(db)
            while (dr.hasMore()) {
                val (f, w) = dr.readTag() ?: break
                if (f == 2) {
                    val ar = ProtoReader(dr.readLengthDelimited())
                    var errno = 0; var resume = 0; var chunk = 2048
                    while (ar.hasMore()) {
                        val (af, aw) = ar.readTag() ?: break
                        when (af) {
                            2 -> errno = ar.readVarint().toInt()
                            4 -> resume = ar.readVarint().toInt()
                            5 -> chunk = ar.readVarint().toInt().coerceAtLeast(256)
                            else -> ar.skip(aw)
                        }
                    }
                    uploadAck = DataUploadAck(errno, resume, chunk)
                } else dr.skip(w)
            }
        }

        val alarms = mutableListOf<WatchAlarm>()
        val reminders = mutableListOf<WatchReminder>()
        val worldClocks = mutableListOf<String>()
        scheduleBytes?.let { sb ->
            val sr = ProtoReader(sb)
            while (sr.hasMore()) {
                val (f, w) = sr.readTag() ?: break
                when (f) {
                    1 -> { // Alarms
                        val ar = ProtoReader(sr.readLengthDelimited())
                        while (ar.hasMore()) {
                            val (af, aw) = ar.readTag() ?: break
                            if (af == 1) {
                                val air = ProtoReader(ar.readLengthDelimited())
                                var id = 0; var h = 7; var m = 0; var rep = 1; var flags = 0; var en = true; var sm = 2
                                while (air.hasMore()) {
                                    val (aif, aiw) = air.readTag() ?: break
                                    when (aif) {
                                        1 -> id = air.readVarint().toInt()
                                        2 -> {
                                            val adr = ProtoReader(air.readLengthDelimited())
                                            while (adr.hasMore()) {
                                                val (adf, adw) = adr.readTag() ?: break
                                                when (adf) {
                                                    2 -> {
                                                        val hmr = ProtoReader(adr.readLengthDelimited())
                                                        while (hmr.hasMore()) {
                                                            val (hf, hw) = hmr.readTag() ?: break
                                                            when (hf) {
                                                                1 -> h = hmr.readVarint().toInt()
                                                                2 -> m = hmr.readVarint().toInt()
                                                                else -> hmr.skip(hw)
                                                            }
                                                        }
                                                    }
                                                    3 -> rep = adr.readVarint().toInt()
                                                    4 -> flags = adr.readVarint().toInt()
                                                    5 -> en = adr.readVarint() != 0L
                                                    7 -> sm = adr.readVarint().toInt()
                                                    else -> adr.skip(adw)
                                                }
                                            }
                                        }
                                        else -> air.skip(aiw)
                                    }
                                }
                                if (id > 0) alarms.add(WatchAlarm(id, h, m, rep, flags, en, sm))
                            } else ar.skip(aw)
                        }
                    }
                    10 -> { // Reminders
                        val rr = ProtoReader(sr.readLengthDelimited())
                        while (rr.hasMore()) {
                            val (rf, rw) = rr.readTag() ?: break
                            if (rf == 1) {
                                val rir = ProtoReader(rr.readLengthDelimited())
                                var id = 0; var y = 2026; var mo = 1; var d = 1; var h = 9; var mi = 0; var t = ""; var rep = 0
                                while (rir.hasMore()) {
                                    val (rif, riw) = rir.readTag() ?: break
                                    when (rif) {
                                        1 -> id = rir.readVarint().toInt()
                                        2 -> {
                                            val rdr = ProtoReader(rir.readLengthDelimited())
                                            while (rdr.hasMore()) {
                                                val (rdf, rdw) = rdr.readTag() ?: break
                                                when (rdf) {
                                                    1 -> {
                                                        val dr2 = ProtoReader(rdr.readLengthDelimited())
                                                        while (dr2.hasMore()) {
                                                            val (df2, dw2) = dr2.readTag() ?: break
                                                            when (df2) {
                                                                1 -> y = dr2.readVarint().toInt()
                                                                2 -> mo = dr2.readVarint().toInt()
                                                                3 -> d = dr2.readVarint().toInt()
                                                                else -> dr2.skip(dw2)
                                                            }
                                                        }
                                                    }
                                                    2 -> {
                                                        val tr2 = ProtoReader(rdr.readLengthDelimited())
                                                        while (tr2.hasMore()) {
                                                            val (tf2, tw2) = tr2.readTag() ?: break
                                                            when (tf2) {
                                                                1 -> h = tr2.readVarint().toInt()
                                                                2 -> mi = tr2.readVarint().toInt()
                                                                else -> tr2.skip(tw2)
                                                            }
                                                        }
                                                    }
                                                    3 -> rep = rdr.readVarint().toInt()
                                                    5 -> t = rdr.readString()
                                                    else -> rdr.skip(rdw)
                                                }
                                            }
                                        }
                                        else -> rir.skip(riw)
                                    }
                                }
                                if (id > 0) {
                                    val local = runCatching {
                                        LocalDateTime.of(y, mo, d, h, mi)
                                            .atOffset(ZoneOffset.UTC)
                                            .atZoneSameInstant(zoneId)
                                    }.getOrNull()
                                    reminders.add(
                                        WatchReminder(
                                            id = id,
                                            year = local?.year ?: y,
                                            month = local?.monthValue ?: mo,
                                            day = local?.dayOfMonth ?: d,
                                            hour = local?.hour ?: h,
                                            minute = local?.minute ?: mi,
                                            title = t,
                                            repeatMode = rep
                                        )
                                    )
                                }
                            } else rr.skip(rw)
                        }
                    }
                    11 -> { // WorldClocks
                        val wcr = ProtoReader(sr.readLengthDelimited())
                        while (wcr.hasMore()) {
                            val (wf, ww) = wcr.readTag() ?: break
                            if (wf == 1) worldClocks.add(wcr.readString())
                            else wcr.skip(ww)
                        }
                    }
                    else -> sr.skip(w)
                }
            }
        }

        var fileIds: ByteArray? = null
        var rtHr: Int? = null
        var rtSteps: Int? = null
        var workoutOpenSport: Int? = null
        var workoutStatus: Int? = null
        healthBytes?.let { hb ->
            val hr = ProtoReader(hb)
            while (hr.hasMore()) {
                val (f, w) = hr.readTag() ?: break
                when (f) {
                    2 -> fileIds = hr.readLengthDelimited()
                    20 -> { // WorkoutStatusWatch (8, 26)
                        val wsr = ProtoReader(hr.readLengthDelimited())
                        while (wsr.hasMore()) {
                            val (wf, ww) = wsr.readTag() ?: break
                            when (wf) {
                                4 -> workoutStatus = wsr.readVarint().toInt()
                                5 -> fileIds = wsr.readLengthDelimited()
                                else -> wsr.skip(ww)
                            }
                        }
                    }
                    24 -> { // WorkoutStatusWatchV2 (8, 29)
                        val wsr2 = ProtoReader(hr.readLengthDelimited())
                        while (wsr2.hasMore()) {
                            val (wf, ww) = wsr2.readTag() ?: break
                            if (wf == 1) workoutStatus = wsr2.readVarint().toInt()
                            else wsr2.skip(ww)
                        }
                    }
                    25 -> { // WorkoutOpenWatch
                        val wor = ProtoReader(hr.readLengthDelimited())
                        while (wor.hasMore()) {
                            val (wf, ww) = wor.readTag() ?: break
                            if (wf == 1) workoutOpenSport = wor.readVarint().toInt()
                            else wor.skip(ww)
                        }
                    }
                    39 -> { // RealTimeStats
                        val rtr = ProtoReader(hr.readLengthDelimited())
                        while (rtr.hasMore()) {
                            val (rf, rw) = rtr.readTag() ?: break
                            when (rf) {
                                1 -> rtSteps = rtr.readVarint().toInt()
                                4 -> rtHr = rtr.readVarint().toInt()
                                else -> rtr.skip(rw)
                            }
                        }
                    }
                    else -> hr.skip(w)
                }
            }
        }

        val rawHex = if (type == TYPE_GNSS || type == TYPE_WATCHFACE || (type == TYPE_HEALTH && subtype in listOf(1, 2, 26, 29, 30))) {
            bytes.joinToString("") { "%02X".format(it) }
        } else null

        return DecodedCommand(
            type = type,
            subtype = subtype,
            status = status,
            deviceVerifyNonce = devNonce,
            deviceVerifyHmac = devHmac,
            authStep4Ok = (status == null || status == 0) && (authStep4Ok || (type == TYPE_AUTH && subtype == SUBTYPE_AUTH_CONFIRM)),
            batteryLevel = batteryLevel,
            batteryCharging = batteryCharging,
            deviceModel = model,
            deviceFirmware = firmware,
            deviceSerial = serial,
            activityFileIdsBytes = fileIds,
            realtimeHeartRate = rtHr,
            realtimeSteps = rtSteps,
            watchfaces = watchfaces,
            watchfaceInstallStatus = wfInstallStatus,
            dataUploadAck = uploadAck,
            findPhoneCode = findPhoneCode,
            mediaKey = mediaKey,
            mediaVolume = mediaVol,
            dismissTargets = dismissTargets,
            requestedPhoneNumber = requestedPhone,
            silentModeFromWatch = silentModeFromWatch,
            alarms = alarms,
            reminders = reminders,
            worldClocks = worldClocks,
            workoutOpenSport = workoutOpenSport,
            workoutStatus = workoutStatus,
            rawPayloadHex = rawHex
        )
    }

    // ── Low-level Protobuf Wire Primitives ──────────────────────────────────

    internal class ProtoWriter {
        private val out = ByteArrayOutputStream()

        fun writeVarint(field: Int, value: Long) {
            writeRawVarint(((field shl 3) or 0).toLong())
            writeRawVarint(value)
        }

        fun writeBool(field: Int, value: Boolean) = writeVarint(field, if (value) 1L else 0L)

        fun writeSint32(field: Int, value: Int) {
            val zigzag = ((value shl 1) xor (value shr 31)).toLong() and 0xFFFFFFFFL
            writeVarint(field, zigzag)
        }

        fun writeFloat32(field: Int, value: Float) {
            writeRawVarint(((field shl 3) or 5).toLong())
            val bits = java.lang.Float.floatToRawIntBits(value)
            val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bits).array()
            out.write(b)
        }

        fun writeDouble(field: Int, value: Double) {
            writeRawVarint(((field shl 3) or 1).toLong())
            val bits = java.lang.Double.doubleToRawLongBits(value)
            val b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(bits).array()
            out.write(b)
        }

        fun writeBytes(field: Int, data: ByteArray) {
            writeRawVarint(((field shl 3) or 2).toLong())
            writeRawVarint(data.size.toLong())
            out.write(data)
        }

        fun writeString(field: Int, value: String) = writeBytes(field, value.toByteArray(Charsets.UTF_8))

        private fun writeRawVarint(v: Long) {
            var cur = v
            while (true) {
                if ((cur and 0x7FL.inv()) == 0L) {
                    out.write(cur.toInt())
                    return
                }
                out.write(((cur and 0x7FL) or 0x80L).toInt())
                cur = cur ushr 7
            }
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    internal class ProtoReader(private val data: ByteArray) {
        private var pos = 0

        fun hasMore(): Boolean = pos < data.size

        fun readTag(): Pair<Int, Int>? {
            if (!hasMore()) return null
            val key = readVarint().toInt()
            if (key == 0) return null
            return (key ushr 3) to (key and 0x07)
        }

        fun readVarint(): Long {
            var shift = 0
            var result = 0L
            while (pos < data.size && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return result
        }

        fun readLengthDelimited(): ByteArray {
            val rawLen = readVarint()
            val remaining = (data.size - pos).coerceAtLeast(0).toLong()
            val safeLen = rawLen.coerceIn(0L, remaining).toInt()
            val end = pos + safeLen
            val slice = data.copyOfRange(pos, end)
            pos = end
            return slice
        }

        fun readString(): String = readLengthDelimited().toString(Charsets.UTF_8)

        fun readFixed32(): Int {
            if (pos + 4 > data.size) return 0
            val v = ByteBuffer.wrap(data, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
            pos += 4
            return v
        }

        fun readFixed64(): Long {
            if (pos + 8 > data.size) return 0L
            val v = ByteBuffer.wrap(data, pos, 8).order(ByteOrder.LITTLE_ENDIAN).long
            pos += 8
            return v
        }

        fun skip(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> pos = (pos + 8).coerceAtMost(data.size)
                2 -> readLengthDelimited()
                5 -> pos = (pos + 4).coerceAtMost(data.size)
                else -> pos = data.size
            }
        }
    }
}
