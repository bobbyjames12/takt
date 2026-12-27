package dev.takt.app.protocol.xiaomi

import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.CCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Byte-verified passive BLE broadcast decoder for Xiaomi Body Composition Scale S400 (MJTZC01YM).
 *
 * Protocol:
 *  - Broadcasts encrypted MiBeacon v5 frames under Service Data UUID 0xFE95 (Product ID 0x3BD5)
 *  - AES-128-CCM with 32-bit (4-byte) MIC tag, AAD = [0x11], 12-byte nonce:
 *      macReversed(6) || productIdLE(2) || frameCounter(1) || counterExt(3)
 *  - Decrypted object 0x6E16 (9 bytes):
 *      data[0]     = profileId (uint8)
 *      data[1..4]  = uint32 LE packed bitfield:
 *                      bits  0..10 (0x7FF)  : mass * 0.1 kg (0 on Packet 2 = high-freq BIA!)
 *                      bits 11..17 (0x7F)   : heartRate - 50 bpm (0 if not measured)
 *                      bits 18..31 (0x3FFF) : impedance * 0.1 Ohm (50kHz on Pkt1, 250kHz on Pkt2)
 *      data[5..8]  = uint32 LE measurement timestamp / sequence ID (used to pair Pkt1 + Pkt2 & dedup)
 */
object XiaomiScaleS400Decoder {

    const val PRODUCT_ID_S400 = 0x3BD5
    const val OBJECT_ID_MEASUREMENT = 0x6E16

    /** All known Xiaomi Body Composition Scale S400 / S400 Pro / S200 / 4 Pro MiBeacon product IDs */
    val KNOWN_SCALE_PRODUCT_IDS: Set<Int> = setOf(
        0x30D9, // MJTZC01YM (Scale S400)
        0x3BD5, // MJTZC01YM (Scale S400)
        0x48CF, // MJTZC01YM (Scale S400)
        0x4FC2, // MJTZC01YM (Scale S400)
        0x4B05, // MJTZC03YM (Scale S400 Pro)
        0x78BD, // MJTZC03YM (Scale S400 Pro)
        0x45C9, // MJTZC02YM (Scale S200)
        0x4C04, // MJTZC02YM (Scale S200)
        0x4DCB, // MJTZC02YM (Scale S200)
        0x8C98  // MJTZC05YM (Scale 4 Pro)
    )

    sealed class DecodeAttempt {
        data class Ok(val packet: DecodedPacket) : DecodeAttempt()
        data class Idle(val productId: Int, val frameCtrl: Int, val reason: String) : DecodeAttempt()
        data class Failed(val productId: Int, val frameCtrl: Int, val reason: String) : DecodeAttempt()
    }

    data class DecodedPacket(
        val productId: Int,
        val frameCounter: Int,
        val profileId: Int,
        val weightKg: Double?,          // non-null on Packet 1 (mass > 0)
        val heartRateBpm: Int?,         // non-null if measured on scale
        val impedanceLowOhm: Double?,   // 50 kHz (Packet 1 when barefoot)
        val impedanceHighOhm: Double?,  // 250 kHz (Packet 2 when barefoot)
        val measurementSeq: Long        // data[5..8] uint32 timestamp/sequence
    )

    data class BodyComposition(
        val bmi: Double,
        val bodyFatPct: Double?,
        val muscleMassKg: Double?,
        val waterPct: Double?,
        val boneMassKg: Double?,
        val visceralFat: Int?,
        val bmrKcal: Int?,
        val leanBodyMassKg: Double?
    )

    /** Quick non-decrypting check whether 0xFE95 service data belongs to Xiaomi Scale S400/S200/Pro */
    fun isS400ServiceData(serviceData: ByteArray): Boolean {
        if (serviceData.size < 5) return false
        val productId = (serviceData[2].toInt() and 0xFF) or ((serviceData[3].toInt() and 0xFF) shl 8)
        return productId in KNOWN_SCALE_PRODUCT_IDS
    }

    /**
     * Decrypt and parse a raw 0xFE95 MiBeacon v5 service data payload from Xiaomi Scale S400.
     * Returns null if packet isn't an encrypted S400 measurement or bindKey/MAC fails CCM auth.
     */
    fun decodeMiBeacon(
        serviceData: ByteArray,
        macAddress: String,
        bindKeyHex: String
    ): DecodedPacket? = (decodeMiBeaconVerbose(serviceData, macAddress, bindKeyHex) as? DecodeAttempt.Ok)?.packet

    /** Diagnostic-rich MiBeacon v4/v5 decoder (verified against xiaomi-ble parser.py) */
    fun decodeMiBeaconVerbose(
        serviceData: ByteArray,
        macAddress: String,
        bindKeyHex: String
    ): DecodeAttempt {
        if (serviceData.size < 5) return DecodeAttempt.Failed(0, 0, "too_short(${serviceData.size})")

        val frameCtrl = (serviceData[0].toInt() and 0xFF) or ((serviceData[1].toInt() and 0xFF) shl 8)
        val productId = (serviceData[2].toInt() and 0xFF) or ((serviceData[3].toInt() and 0xFF) shl 8)
        val frameCounter = serviceData[4].toInt() and 0xFF

        val isEncrypted = (frameCtrl and 0x0008) != 0
        val hasMac = (frameCtrl and 0x0010) != 0
        val hasCapability = (frameCtrl and 0x0020) != 0
        val hasObject = (frameCtrl and 0x0040) != 0
        val version = (frameCtrl ushr 12) and 0x0F

        if (!hasObject) {
            return DecodeAttempt.Idle(productId, frameCtrl, "idle_no_object")
        }

        val keyBytes = parseHex16(bindKeyHex)
            ?: return DecodeAttempt.Failed(productId, frameCtrl, "invalid_bindkey_format")
        val macRev = parseMacReversed(macAddress)
            ?: return DecodeAttempt.Failed(productId, frameCtrl, "invalid_mac")

        var offset = 5
        val effectiveMacRev = if (hasMac && serviceData.size >= offset + 6) {
            val fromPacket = serviceData.copyOfRange(offset, offset + 6)
            offset += 6
            fromPacket
        } else {
            macRev
        }

        if (hasCapability) {
            if (serviceData.size <= offset) return DecodeAttempt.Failed(productId, frameCtrl, "truncated_cap")
            val cap = serviceData[offset].toInt() and 0xFF
            offset += 1
            if ((cap and 0x20) != 0) {
                offset += 1 // IO capability is 1 byte in MiBeacon v4/v5 (verified in xiaomi-ble)
            }
        }

        val plaintext = if (isEncrypted) {
            if (version < 4) return DecodeAttempt.Failed(productId, frameCtrl, "legacy_v$version")
            // Remaining layout: [cipherPayload] + [counterExt(3)] + [micTag(4)]
            val tailLen = 3 + 4
            if (serviceData.size <= offset + tailLen) {
                return DecodeAttempt.Failed(productId, frameCtrl, "truncated_enc(len=${serviceData.size},off=$offset)")
            }

            val cipherLen = serviceData.size - offset - tailLen
            val cipherAndTag = ByteArray(cipherLen + 4)
            System.arraycopy(serviceData, offset, cipherAndTag, 0, cipherLen)
            val counterExtStart = offset + cipherLen
            val micStart = counterExtStart + 3
            System.arraycopy(serviceData, micStart, cipherAndTag, cipherLen, 4)

            // 12-byte MiBeacon v4/v5 CCM nonce: macReversed(6) || productId(2) || frameCnt(1) || counterExt(3)
            val nonce = ByteArray(12)
            System.arraycopy(effectiveMacRev, 0, nonce, 0, 6)
            nonce[6] = serviceData[2]
            nonce[7] = serviceData[3]
            nonce[8] = serviceData[4]
            nonce[9] = serviceData[counterExtStart]
            nonce[10] = serviceData[counterExtStart + 1]
            nonce[11] = serviceData[counterExtStart + 2]

            decryptCcm(keyBytes, nonce, cipherAndTag)
                ?: return DecodeAttempt.Failed(productId, frameCtrl, "ccm_tag_mismatch(len=$cipherLen)")
        } else {
            if (serviceData.size < offset + 3) {
                return DecodeAttempt.Failed(productId, frameCtrl, "truncated_plain")
            }
            serviceData.copyOfRange(offset, serviceData.size)
        }

        val parsed = parseDecryptedObject(plaintext, productId, frameCounter)
        return if (parsed != null) {
            DecodeAttempt.Ok(parsed)
        } else {
            val objIdHex = if (plaintext.size >= 2) {
                val oid = (plaintext[0].toInt() and 0xFF) or ((plaintext[1].toInt() and 0xFF) shl 8)
                "0x${oid.toString(16)}"
            } else "short"
            DecodeAttempt.Idle(productId, frameCtrl, "obj_ignored($objIdHex,len=${plaintext.size})")
        }
    }

    /**
     * Exact openScale `S400Decryptor`-compatible decoder for 24-byte (or 26-byte UUID-prefixed)
     * Body Composition Service (0x181B) and MiBeacon (0xFE95) encrypted S400 advertisements.
     * Does not gate on frameControl bits so every regional S400 firmware revision decrypts cleanly.
     */
    fun decodeOpenScale24(
        rawServiceData: ByteArray,
        macAddress: String,
        bindKeyHex: String
    ): DecodeAttempt {
        val data = when (rawServiceData.size) {
            26 -> rawServiceData.copyOfRange(2, 26)
            24 -> rawServiceData
            else -> return DecodeAttempt.Failed(0, 0, "not_24b(${rawServiceData.size})")
        }
        val keyBytes = parseHex16(bindKeyHex)
            ?: return DecodeAttempt.Failed(0, 0, "invalid_bindkey_format")
        val macRev = parseMacReversed(macAddress)
            ?: return DecodeAttempt.Failed(0, 0, "invalid_mac")

        val frameCtrl = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val productId = (data[2].toInt() and 0xFF) or ((data[3].toInt() and 0xFF) shl 8)
        val frameCounter = data[4].toInt() and 0xFF

        // Nonce: macReversed(6) || data[2..4] || data[17..19]
        val nonce = ByteArray(12)
        System.arraycopy(macRev, 0, nonce, 0, 6)
        nonce[6] = data[2]
        nonce[7] = data[3]
        nonce[8] = data[4]
        nonce[9] = data[17]
        nonce[10] = data[18]
        nonce[11] = data[19]

        // Ciphertext = data[5..16] (12 bytes) + MIC = data[20..23] (4 bytes)
        val cipherAndTag = ByteArray(16)
        System.arraycopy(data, 5, cipherAndTag, 0, 12)
        System.arraycopy(data, 20, cipherAndTag, 12, 4)

        val plaintext = decryptCcm(keyBytes, nonce, cipherAndTag)
            ?: return DecodeAttempt.Failed(productId, frameCtrl, "ccm24_tag_mismatch")

        // Prefer standard 0x6E16 TLV parser; fall back to direct openScale offset-4 packed word
        val tlvParsed = parseDecryptedObject(plaintext, productId, frameCounter)
        if (tlvParsed != null) return DecodeAttempt.Ok(tlvParsed)

        if (plaintext.size < 12) {
            return DecodeAttempt.Idle(productId, frameCtrl, "plain24_short(${plaintext.size})")
        }
        val profileId = plaintext[3].toInt() and 0xFF
        val packed = readUint32Le(plaintext, 4)
        val seqTs = readUint32Le(plaintext, 8)
        var rawMass = (packed and 0x7FFL).toInt()
        if (rawMass == 0x7FF) rawMass = 0
        val rawHr = ((packed ushr 11) and 0x7FL).toInt()
        val rawImp = ((packed ushr 18) and 0x3FFFL).toInt()
        if (rawMass == 0 && rawHr == 0 && rawImp == 0) {
            return DecodeAttempt.Idle(productId, frameCtrl, "stepped_off_zero")
        }
        val weightKg = if (rawMass > 0) (rawMass * 0.1) else null
        val hrBpm = if (rawHr in 1..126) (rawHr + 50) else null
        val impOhm = if (rawImp > 0) (rawImp * 0.1) else null
        val impLow = if (weightKg != null) impOhm else null
        val impHigh = if (weightKg == null) impOhm else null
        if (weightKg == null && impHigh == null) {
            return DecodeAttempt.Idle(productId, frameCtrl, "no_mass_or_imp")
        }
        return DecodeAttempt.Ok(
            DecodedPacket(
                productId = productId,
                frameCounter = frameCounter,
                profileId = profileId,
                weightKg = weightKg,
                heartRateBpm = hrBpm,
                impedanceLowOhm = impLow,
                impedanceHighOhm = impHigh,
                measurementSeq = seqTs
            )
        )
    }

    internal fun decryptCcm(key16: ByteArray, nonce12: ByteArray, cipherAndTag4: ByteArray): ByteArray? {
        return runCatching {
            val ccm = CCMBlockCipher.newInstance(AESEngine.newInstance())
            val params = AEADParameters(KeyParameter(key16), 32, nonce12, byteArrayOf(0x11))
            ccm.init(false, params)
            val out = ByteArray(ccm.getOutputSize(cipherAndTag4.size))
            val len = ccm.processBytes(cipherAndTag4, 0, cipherAndTag4.size, out, 0)
            val fin = ccm.doFinal(out, len)
            out.copyOf(len + fin)
        }.getOrNull()
    }

    /** Used by unit tests to build synthetic encrypted MiBeacon v5 frames */
    internal fun encryptCcm(key16: ByteArray, nonce12: ByteArray, plaintext: ByteArray): ByteArray {
        val ccm = CCMBlockCipher.newInstance(AESEngine.newInstance())
        val params = AEADParameters(KeyParameter(key16), 32, nonce12, byteArrayOf(0x11))
        ccm.init(true, params)
        val out = ByteArray(ccm.getOutputSize(plaintext.size))
        val len = ccm.processBytes(plaintext, 0, plaintext.size, out, 0)
        val fin = ccm.doFinal(out, len)
        return out.copyOf(len + fin)
    }

    internal fun parseDecryptedObject(
        plaintext: ByteArray,
        productId: Int,
        frameCounter: Int
    ): DecodedPacket? {
        // Walk MiBeacon object TLV stream: [objId:u16 LE][objLen:u8][objData:objLen]
        var pos = 0
        while (pos + 3 <= plaintext.size) {
            val objId = (plaintext[pos].toInt() and 0xFF) or ((plaintext[pos + 1].toInt() and 0xFF) shl 8)
            val objLen = plaintext[pos + 2].toInt() and 0xFF
            val dataStart = pos + 3
            val nextPos = dataStart + objLen
            if (nextPos > plaintext.size) break

            if (objId == OBJECT_ID_MEASUREMENT && objLen >= 9) {
                val profileId = plaintext[dataStart].toInt() and 0xFF
                val packed = readUint32Le(plaintext, dataStart + 1)
                val seqTs = readUint32Le(plaintext, dataStart + 5)

                var rawMass = (packed and 0x7FFL).toInt()
                if (rawMass == 0x7FF) rawMass = 0 // S400 Pro marks "no weight" with 0x7FF
                val rawHr = ((packed ushr 11) and 0x7FL).toInt()
                val rawImp = ((packed ushr 18) and 0x3FFFL).toInt()

                if (rawMass == 0 && rawHr == 0 && rawImp == 0) {
                    return null // Person stepped off reset frame
                }

                val weightKg = if (rawMass > 0) (rawMass * 0.1) else null
                val hrBpm = if (rawHr in 1..126) (rawHr + 50) else null
                val impOhm = if (rawImp > 0) (rawImp * 0.1) else null

                // Packet 1 carries mass (>0) + low-freq 50kHz impedance;
                // Packet 2 carries mass == 0 + high-freq 250kHz impedance!
                val impLow = if (weightKg != null) impOhm else null
                val impHigh = if (weightKg == null) impOhm else null

                if (weightKg != null || impHigh != null) {
                    return DecodedPacket(
                        productId = productId,
                        frameCounter = frameCounter,
                        profileId = profileId,
                        weightKg = weightKg,
                        heartRateBpm = hrBpm,
                        impedanceLowOhm = impLow,
                        impedanceHighOhm = impHigh,
                        measurementSeq = seqTs
                    )
                }
            }
            pos = nextPos
        }
        return null
    }

    /**
     * Scientific body composition calculator (openScale / Xiaomi dual-frequency BIA compatible).
     * Works gracefully even without impedance (weighing in socks -> computes BMI & BMR, leaves BIA null).
     */
    fun computeBodyComposition(
        weightKg: Double,
        heightCm: Int,
        ageYears: Int,
        isFemale: Boolean,
        impedanceLowOhm: Double?,
        impedanceHighOhm: Double?
    ): BodyComposition {
        if (!weightKg.isFinite() || weightKg <= 0.0) {
            return BodyComposition(0.0, null, null, null, null, null, 0, null)
        }
        val hCm = heightCm.coerceIn(110, 230)
        val hM = hCm / 100.0
        val bmi = ((weightKg / (hM * hM)) * 10.0).roundToInt() / 10.0
        val bmr = (10.0 * weightKg + 6.25 * hCm - 5.0 * ageYears + if (isFemale) -161.0 else 5.0)
            .roundToInt().coerceIn(800, 4500)

        // Normalize 250 kHz impedance onto the 50 kHz resistance scale (~0.86 physiological Z250/Z50 ratio)
        // BEFORE blending so Packet 1 (50 kHz), Packet 2 (250 kHz), and dual-frequency Packet 1+2 converge
        // continuously on the Sun et al. (2003) 50 kHz FFM scale without a fake ~2% body-fat jump.
        val z50Valid = impedanceLowOhm?.takeIf { it.isFinite() && it in 150.0..1500.0 }
        val z250As50 = impedanceHighOhm?.takeIf { it.isFinite() && it in 120.0..1350.0 }?.div(0.86)
        val effectiveImp = when {
            z50Valid != null && z250As50 != null -> 0.65 * z50Valid + 0.35 * z250As50
            z50Valid != null -> z50Valid
            z250As50 != null -> z250As50
            else -> null
        }

        if (effectiveImp == null || effectiveImp !in 150.0..1500.0) {
            return BodyComposition(
                bmi = bmi,
                bodyFatPct = null,
                muscleMassKg = null,
                waterPct = null,
                boneMassKg = null,
                visceralFat = null,
                bmrKcal = bmr,
                leanBodyMassKg = null
            )
        }

        // Validated Sun et al. (2003, NHANES III) adapted for foot-to-foot dual-frequency impedance
        // (scales foot-to-foot Z by 1.14 to approximate whole-body hand-to-foot resistance).
        val zEq = effectiveImp * 1.14
        val ri = (hCm.toDouble() * hCm.toDouble()) / zEq
        val ffm = if (isFemale) {
            -9.529 + 0.168 * weightKg + 0.696 * ri + 0.016 * zEq
        } else {
            -10.678 + 0.262 * weightKg + 0.652 * ri + 0.015 * zEq
        }

        val clampedLbm = ffm.coerceIn(weightKg * 0.45, weightKg * 0.94)
        val fatPct = (((weightKg - clampedLbm) / weightKg) * 100.0).coerceIn(6.0, 55.0)
        // Refine hydration estimate using S400 dual-frequency ratio Z250 / Z50 when both exist
        val ratioAdj = if (z50Valid != null && impedanceHighOhm != null && impedanceHighOhm.isFinite() && z50Valid > 100.0) {
            val ratio = (impedanceHighOhm / z50Valid).coerceIn(0.75, 0.98)
            (0.87 - ratio) * 20.0
        } else 0.0
        val waterPct = (((100.0 - fatPct) * 0.725) + ratioAdj).coerceIn(30.0, 78.0)
        // Strictly conserve mass across all body weights & lean athletes: boneMass + muscleMass == clampedLbm
        val boneFrac = if (isFemale) 0.052 else 0.055
        val boneMax = minOf(5.5, clampedLbm * 0.08).coerceAtLeast(clampedLbm * 0.04)
        val boneMass = (clampedLbm * boneFrac).coerceIn(clampedLbm * 0.04, boneMax)
        val muscleMass = (clampedLbm - boneMass).coerceAtLeast(0.0)
        val bmrKatch = (370.0 + 21.6 * clampedLbm).roundToInt().coerceIn(800, 4500)
        val visceral = (
            if (isFemale) {
                (weightKg * 0.24 + ageYears * 0.14 - hCm * 0.09 + (fatPct - 24.0) * 0.22)
            } else {
                (weightKg * 0.26 + ageYears * 0.15 - hCm * 0.10 + (fatPct - 15.0) * 0.25)
            }
            ).roundToInt().coerceIn(1, 30)

        return BodyComposition(
            bmi = bmi,
            bodyFatPct = (fatPct * 10.0).roundToInt() / 10.0,
            muscleMassKg = (muscleMass * 10.0).roundToInt() / 10.0,
            waterPct = (waterPct * 10.0).roundToInt() / 10.0,
            boneMassKg = (boneMass * 10.0).roundToInt() / 10.0,
            visceralFat = visceral,
            bmrKcal = bmrKatch,
            leanBodyMassKg = (clampedLbm * 10.0).roundToInt() / 10.0
        )
    }

    private fun readUint32Le(b: ByteArray, offset: Int): Long =
        ((b[offset].toLong() and 0xFF)) or
            ((b[offset + 1].toLong() and 0xFF) shl 8) or
            ((b[offset + 2].toLong() and 0xFF) shl 16) or
            ((b[offset + 3].toLong() and 0xFF) shl 24)

    internal fun parseHex16(hex: String): ByteArray? {
        val clean = hex.trim().replace(":", "").replace(" ", "")
        if (clean.length != 32) return null
        return runCatching {
            ByteArray(16) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    internal fun parseMacReversed(mac: String): ByteArray? {
        val parts = mac.trim().split(":")
        if (parts.size != 6) return null
        return runCatching {
            ByteArray(6) { i -> parts[5 - i].toInt(16).toByte() }
        }.getOrNull()
    }
}
