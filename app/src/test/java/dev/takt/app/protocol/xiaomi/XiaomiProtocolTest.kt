package dev.takt.app.protocol.xiaomi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class XiaomiProtocolTest {

    @Test
    fun hkdfCcmAndCtrV2CryptoRoundTrip() {
        val authKey = XiaomiCrypto.parseAuthKeyHex("00112233445566778899aabbccddeeff")
        val phoneNonce = ByteArray(16) { (it + 1).toByte() }
        val watchNonce = ByteArray(16) { (0xF0 - it).toByte() }

        val keys = XiaomiCrypto.deriveSessionKeys(authKey, phoneNonce, watchNonce)
        val expectedWatchHmac = XiaomiCrypto.hmacSha256(keys.decryptionKey, watchNonce + phoneNonce)
        assertTrue(XiaomiCrypto.verifyWatchHmac(keys, watchNonce, phoneNonce, expectedWatchHmac))

        val devPayload = XiaomiWireProto.buildCompanionDevice(0, 35f, "Pixel 9", "RU")
        val encCcm = XiaomiCrypto.encryptCcm(keys.encryptionKey, keys.encryptionNonce, 0, devPayload)
        val decCcm = XiaomiCrypto.decryptCcm(keys.encryptionKey, keys.encryptionNonce, 0, encCcm)
        assertArrayEquals(devPayload, decCcm)

        val proto = XiaomiWireProto.buildActivityFetchToday()
        val encV2 = XiaomiCrypto.encryptV2(keys, proto)
        // Decrypt with same key (symmetric test)
        val decV2 = XiaomiCrypto.decryptV2(keys.copy(decryptionKey = keys.encryptionKey), encV2)
        assertArrayEquals(proto, decV2)
    }

    @Test
    fun packetV2StreamReassemblyAndCrc16Arc() {
        val f1 = XiaomiPacketV2.buildSessionConfigStart(seq = 0)
        val f2 = XiaomiPacketV2.buildData(seq = 1, channel = XiaomiPacketV2.CHANNEL_PROTOBUF, encrypted = false, body = byteArrayOf(1, 2, 3, 4))
        val combined = byteArrayOf(0x00, 0xFF.toByte()) + f1 + f2

        val parser = XiaomiPacketV2.StreamParser()
        val out = mutableListOf<XiaomiPacketV2.Frame>()
        for (i in combined.indices step 7) {
            out.addAll(parser.feed(combined.copyOfRange(i, minOf(i + 7, combined.size))))
        }
        assertEquals(2, out.size)
        assertTrue(out[0].crcOk)
        assertEquals(XiaomiPacketV2.TYPE_SESSION_CONFIG, out[0].packetType)
        assertTrue(out[1].crcOk)
        assertEquals(XiaomiPacketV2.CHANNEL_PROTOBUF, out[1].dataChannel)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), out[1].dataBody)
    }

    @Test
    fun activityFileIdBitUnpackingAndSortOrder() {
        fun makeId(ts: Int, subtype: Int, detailType: Int): ByteArray {
            val bb = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(ts)
            bb.put(12) // UTC+3 (12 * 15min)
            bb.put(6)  // version 6
            val flags = (1 shl 7) or ((subtype and 0x1F) shl 2) or (detailType and 0x03)
            bb.put(flags.toByte())
            return bb.array()
        }

        val gps = XiaomiWorkoutParser.ActivityFileId.parse(makeId(1_765_000_000, 0x16, XiaomiWorkoutParser.DETAIL_GPS_TRACK))
        val det = XiaomiWorkoutParser.ActivityFileId.parse(makeId(1_765_000_000, 0x16, XiaomiWorkoutParser.DETAIL_DETAILS))
        val sum = XiaomiWorkoutParser.ActivityFileId.parse(makeId(1_765_000_000, 0x16, XiaomiWorkoutParser.DETAIL_SUMMARY))

        val sorted = listOf(gps, det, sum).sorted()
        assertEquals(XiaomiWorkoutParser.DETAIL_SUMMARY, sorted[0].detailType)
        assertEquals(XiaomiWorkoutParser.DETAIL_DETAILS, sorted[1].detailType)
        assertEquals(XiaomiWorkoutParser.DETAIL_GPS_TRACK, sorted[2].detailType)
        assertTrue(sorted[0].isSport)
        assertEquals(0x16, sorted[0].subtype)

        // Verify file CRC32 guard
        val body = ByteArray(16) { it.toByte() }
        val crc = CRC32().apply { update(body) }.value
        val full = body + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc.toInt()).array()
        assertTrue(XiaomiWorkoutParser.verifyFileCrc32(full))
    }

    @Test
    fun weatherProtoEncodesNegativeCelsiusWithZigzagSint32AndField12() {
        val snap = XiaomiWeatherFetcher.WatchWeatherSnapshot(
            locationName = "Москва",
            locationKey = XiaomiWeatherFetcher.makeLocationKey("Москва"),
            publicationIso = "2026-12-23T09:15:00+03:00",
            currentTempC = -12,
            conditionXiaomi = 14,
            humidityPct = 88,
            windBeaufort = 2,
            windDirDeg = 180,
            uvIndex = 1,
            pressureHpa = 1012f,
            daily = listOf(
                XiaomiWeatherFetcher.DailyItem(
                    conditionXiaomi = 14,
                    maxTempC = -4,
                    minTempC = -15,
                    sunriseIso = "2026-12-23T08:58:00+03:00",
                    sunsetIso = "2026-12-23T15:58:00+03:00"
                )
            ),
            hourly = listOf(
                XiaomiWeatherFetcher.HourlyItem(
                    conditionXiaomi = 14,
                    tempC = -8,
                    windBeaufort = 2,
                    windDirDeg = 175
                )
            ),
            fetchedEpochMs = 1_765_000_000_000L
        )

        fun assertOuter(bytes: ByteArray, expectedSub: Int): ByteArray {
            val r = XiaomiWireProto.ProtoReader(bytes)
            var type = -1
            var sub = -1
            var weatherPayload: ByteArray? = null
            while (r.hasMore()) {
                val (f, w) = r.readTag() ?: break
                when (f) {
                    1 -> type = r.readVarint().toInt()
                    2 -> sub = r.readVarint().toInt()
                    12 -> weatherPayload = r.readLengthDelimited()
                    else -> r.skip(w)
                }
            }
            assertEquals(XiaomiWireProto.TYPE_WEATHER, type)
            assertEquals(expectedSub, sub)
            assertTrue(weatherPayload != null && weatherPayload.isNotEmpty())
            return weatherPayload!!
        }

        val currentPayload = assertOuter(XiaomiWireProto.buildWeatherCurrent(snap), XiaomiWireProto.SUBTYPE_WEATHER_CURRENT)
        // Zigzag(-12) = ((-12 << 1) xor (-12 >> 31)) = 23 = 0x17; field 2 varint tag = (2 << 3) | 0 = 0x10
        assertTrue(containsSubsequence(currentPayload, byteArrayOf(0x10, 0x17)))

        val dailyPayload = assertOuter(XiaomiWireProto.buildWeatherDailyForecast(snap), XiaomiWireProto.SUBTYPE_WEATHER_DAILY)
        // Zigzag(-4) = 7, Zigzag(-15) = 29 (0x1D); from=-4 (tag 0x08 0x07), to=-15 (tag 0x10 0x1D)
        assertTrue(containsSubsequence(dailyPayload, byteArrayOf(0x08, 0x07, 0x10, 0x1D)))

        val hourlyPayload = assertOuter(XiaomiWireProto.buildWeatherHourlyForecast(snap), XiaomiWireProto.SUBTYPE_WEATHER_HOURLY)
        // Zigzag(-8) = 15 (0x0F); from=0 (0x08 0x00), to=-8 (0x10 0x0F)
        assertTrue(containsSubsequence(hourlyPayload, byteArrayOf(0x08, 0x00, 0x10, 0x0F)))
    }

    @Test
    fun wmoAndBeaufortMappingStayWithinSafeXiaomiBounds() {
        for (wmo in 0..99) {
            val mapped = XiaomiWeatherFetcher.mapWmoToXiaomiCondition(wmo)
            assertTrue("WMO $wmo mapped to out-of-range $mapped", mapped in 0..33)
        }
        assertEquals(0, XiaomiWeatherFetcher.windMsToBeaufort(0.0))
        assertEquals(2, XiaomiWeatherFetcher.windMsToBeaufort(3.1))
        assertEquals(7, XiaomiWeatherFetcher.windMsToBeaufort(15.0))
        assertEquals(12, XiaomiWeatherFetcher.windMsToBeaufort(35.0))
    }

    @Test
    fun companionProtoBuildersEncodeExpectedTypesAndWorkoutLocationDoubles() {
        fun readTypeSub(bytes: ByteArray): Pair<Int, Int> {
            val dec = XiaomiWireProto.decodeCommand(bytes)
            return dec.type to dec.subtype
        }

        assertEquals(7 to 0, readTypeSub(XiaomiWireProto.buildNotificationSend(1, "org.telegram", "Telegram", "Hi", "Test", "k", false, 1_765_000_000_000L)))
        assertEquals(7 to 1, readTypeSub(XiaomiWireProto.buildNotificationDismiss(1, "org.telegram", "k")))
        assertEquals(18 to 1, readTypeSub(XiaomiWireProto.buildMusicInfo(1, 50, "Song", "Artist", 10, 180)))
        assertEquals(2 to 18, readTypeSub(XiaomiWireProto.buildFindWatch(true)))
        assertEquals(2 to 8, readTypeSub(XiaomiWireProto.buildCameraRemoteSet(true)))
        assertEquals(2 to 23, readTypeSub(XiaomiWireProto.buildDndSet(true)))
        assertEquals(21 to 7, readTypeSub(XiaomiWireProto.buildContactListSet(listOf(XiaomiWireProto.ContactEntry("Alex", "+79990001122")))))
        assertEquals(12 to 1, readTypeSub(XiaomiWireProto.buildCalendarSync(listOf(XiaomiWireProto.WatchCalendarEvent("Run", "", "Park", 1_765_000_000, 1_765_003_600, false)), false)))
        assertEquals(17 to 1, readTypeSub(XiaomiWireProto.buildAlarmCreate(7, 30, 1, 0, true, 2)))
        assertEquals(17 to 9, readTypeSub(XiaomiWireProto.buildSleepModeSet(true, 23, 0, 7, 0)))

        // Verify WorkoutLocation double IEEE-754 encoding (longitude=37.6173, latitude=55.7558)
        val locCmd = XiaomiWireProto.buildWorkoutLocation(1_765_000_123L, 55.7558, 37.6173, 150.5, 3.2f, 90.0f)
        val outer = XiaomiWireProto.ProtoReader(locCmd)
        var healthBytes: ByteArray? = null
        while (outer.hasMore()) {
            val (f, w) = outer.readTag() ?: break
            if (f == 10) healthBytes = outer.readLengthDelimited() else outer.skip(w)
        }
        val hr = XiaomiWireProto.ProtoReader(healthBytes!!)
        var locBytes: ByteArray? = null
        while (hr.hasMore()) {
            val (f, w) = hr.readTag() ?: break
            if (f == 40) locBytes = hr.readLengthDelimited() else hr.skip(w)
        }
        val lr = XiaomiWireProto.ProtoReader(locBytes!!)
        var lon = 0.0
        var lat = 0.0
        while (lr.hasMore()) {
            val (f, w) = lr.readTag() ?: break
            when (f) {
                3 -> lon = java.lang.Double.longBitsToDouble(lr.readFixed64())
                4 -> lat = java.lang.Double.longBitsToDouble(lr.readFixed64())
                else -> lr.skip(w)
            }
        }
        assertEquals(37.6173, lon, 1e-6)
        assertEquals(55.7558, lat, 1e-6)
    }

    @Test
    fun remindersEncodeUtcAndDecodeBackAcrossMidnightBoundary() {
        val msk = java.time.ZoneId.of("Europe/Moscow") // UTC+3
        // 2026-12-25 01:30 MSK == 2026-12-24 22:30 UTC
        val createCmd = XiaomiWireProto.buildReminderCreate(2026, 12, 25, 1, 30, "Тест", zoneId = msk)
        val createDec = XiaomiWireProto.decodeCommand(createCmd, msk)
        assertEquals(17, createDec.type)
        assertEquals(15, createDec.subtype)

        // Wrap ReminderInfo inside Schedule.Reminders (field 10) to verify UTC -> MSK decode
        val rdr = createCmd.let { bytes ->
            val outer = XiaomiWireProto.ProtoReader(bytes)
            var sched: ByteArray? = null
            while (outer.hasMore()) {
                val (f, w) = outer.readTag() ?: break
                if (f == 19) sched = outer.readLengthDelimited() else outer.skip(w)
            }
            val sr = XiaomiWireProto.ProtoReader(sched!!)
            var details: ByteArray? = null
            while (sr.hasMore()) {
                val (f, w) = sr.readTag() ?: break
                if (f == 14) details = sr.readLengthDelimited() else sr.skip(w)
            }
            details!!
        }
        // Assert UTC values on the wire (2026-12-24 22:30)
        val dr = XiaomiWireProto.ProtoReader(rdr)
        var utcDay = -1; var utcHour = -1
        while (dr.hasMore()) {
            val (f, w) = dr.readTag() ?: break
            when (f) {
                1 -> {
                    val d2 = XiaomiWireProto.ProtoReader(dr.readLengthDelimited())
                    while (d2.hasMore()) {
                        val (df, dw) = d2.readTag() ?: break
                        if (df == 3) utcDay = d2.readVarint().toInt() else d2.skip(dw)
                    }
                }
                2 -> {
                    val t2 = XiaomiWireProto.ProtoReader(dr.readLengthDelimited())
                    while (t2.hasMore()) {
                        val (tf, tw) = t2.readTag() ?: break
                        if (tf == 1) utcHour = t2.readVarint().toInt() else t2.skip(tw)
                    }
                }
                else -> dr.skip(w)
            }
        }
        assertEquals(24, utcDay)
        assertEquals(22, utcHour)

        // Round-trip via decodeCommand as Reminders list
        val info = XiaomiWireProto.ProtoWriter().apply {
            writeVarint(1, 7L)
            writeBytes(2, rdr)
        }.toByteArray()
        val rems = XiaomiWireProto.ProtoWriter().apply { writeBytes(1, info) }.toByteArray()
        val schedMsg = XiaomiWireProto.ProtoWriter().apply { writeBytes(10, rems) }.toByteArray()
        val fullCmd = XiaomiWireProto.ProtoWriter().apply {
            writeVarint(1, 17L)
            writeVarint(2, 14L)
            writeBytes(19, schedMsg)
        }.toByteArray()
        val decoded = XiaomiWireProto.decodeCommand(fullCmd, msk)
        assertEquals(1, decoded.reminders.size)
        val rem = decoded.reminders.first()
        assertEquals(2026, rem.year)
        assertEquals(12, rem.month)
        assertEquals(25, rem.day)
        assertEquals(1, rem.hour)
        assertEquals(30, rem.minute)
        assertEquals("Тест", rem.title)

        // Edit command encodes type=17, subtype=17
        val editCmd = XiaomiWireProto.buildReminderEdit(7, 2026, 12, 25, 2, 15, "Новый", zoneId = msk)
        val editDec = XiaomiWireProto.decodeCommand(editCmd, msk)
        assertEquals(17, editDec.type)
        assertEquals(17, editDec.subtype)
    }

    @Test
    fun watchfaceBinaryParserValidatesHeaderAndRejectsGarbage() {
        val fake = ByteArray(0xA8)
        fake[0] = 0x5A.toByte()
        fake[1] = 0xA5.toByte()
        val idBytes = "9001001".toByteArray(Charsets.US_ASCII)
        System.arraycopy(idBytes, 0, fake, 0x28, idBytes.size)
        val nameBytes = "ТАКТ OLED".toByteArray(Charsets.UTF_8)
        System.arraycopy(nameBytes, 0, fake, 0x68, nameBytes.size)

        val ok = XiaomiWatchfaceBinaryParser.parse(fake)
        assertTrue(ok.isSuccess)
        assertEquals("9001001", ok.getOrThrow().id)
        assertEquals("ТАКТ OLED", ok.getOrThrow().name)

        assertTrue(XiaomiWatchfaceBinaryParser.parse(ByteArray(32)).isFailure)
        val badMagic = fake.copyOf().also { it[0] = 0x00 }
        assertTrue(XiaomiWatchfaceBinaryParser.parse(badMagic).isFailure)
    }

    @Test
    fun watchfaceInstallEncodesVersionCodeAndDecodesPrepareReplyAndCapability() {
        // CompanionDevice must advertise full 0xFFFFFFFF capability bitmask
        val comp = XiaomiWireProto.buildCompanionDevice(0, 35f, "OnePlus", "RU")
        val cr = XiaomiWireProto.ProtoReader(comp)
        var cap = 0L
        while (cr.hasMore()) {
            val (f, w) = cr.readTag() ?: break
            if (f == 4) cap = cr.readVarint() else cr.skip(w)
        }
        assertEquals(0xFFFFFFFFL, cap)

        // PrepareInfo must encode id(1), size(2), version_code(3)=65536
        val startCmd = XiaomiWireProto.buildWatchfaceInstallStart("900100105", 58212, versionCode = 65536L)
        val outer = XiaomiWireProto.ProtoReader(startCmd)
        var wfBytes: ByteArray? = null
        while (outer.hasMore()) {
            val (f, w) = outer.readTag() ?: break
            if (f == 6) wfBytes = outer.readLengthDelimited() else outer.skip(w)
        }
        val wr = XiaomiWireProto.ProtoReader(wfBytes!!)
        var prepBytes: ByteArray? = null
        while (wr.hasMore()) {
            val (f, w) = wr.readTag() ?: break
            if (f == 6) prepBytes = wr.readLengthDelimited() else wr.skip(w)
        }
        val pr = XiaomiWireProto.ProtoReader(prepBytes!!)
        var gotId = ""; var gotSize = 0L; var gotVer = 0L
        while (pr.hasMore()) {
            val (f, w) = pr.readTag() ?: break
            when (f) {
                1 -> gotId = pr.readString()
                2 -> gotSize = pr.readVarint()
                3 -> gotVer = pr.readVarint()
                else -> pr.skip(w)
            }
        }
        assertEquals("900100105", gotId)
        assertEquals(58212L, gotSize)
        assertEquals(65536L, gotVer)

        // Decode PrepareReply (WatchFace field 9 -> {1: id, 2: prepare_status})
        val replyInner = XiaomiWireProto.ProtoWriter().apply {
            writeString(1, "900100105")
            writeVarint(2, 0L)
        }.toByteArray()
        val wfReply = XiaomiWireProto.ProtoWriter().apply { writeBytes(9, replyInner) }.toByteArray()
        val fullReply = XiaomiWireProto.ProtoWriter().apply {
            writeVarint(1, 4L)
            writeVarint(2, 4L)
            writeBytes(6, wfReply)
        }.toByteArray()
        val decoded = XiaomiWireProto.decodeCommand(fullReply)
        assertEquals(0, decoded.watchfaceInstallStatus)
        assertTrue(decoded.rawPayloadHex != null)
    }

    private fun containsSubsequence(haystack: ByteArray, needle: ByteArray): Boolean {
        for (i in 0..(haystack.size - needle.size)) {
            if (needle.indices.all { j -> haystack[i + j] == needle[j] }) return true
        }
        return false
    }
}
