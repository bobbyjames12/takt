package dev.takt.app.protocol.xiaomi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class XiaomiCloudAuthTest {

    @Test
    fun `rc4Drop1024 encrypt and decrypt roundtrip matches exact plaintext`() {
        val ssecurity = Base64.getEncoder().encodeToString("0123456789abcdef".toByteArray())
        val nonce = XiaomiCloudAuthClient.generateNonce(1_700_000_000_000L)
        val signedNonce = XiaomiCloudAuthClient.computeSignedNonce(ssecurity, nonce)

        val payload = """{"get_bind_list":true,"source":"redmi_watch_6_lite"}"""
        val encrypted = XiaomiCloudAuthClient.encryptRc4Base64(signedNonce, payload)
        assertTrue(encrypted != payload)

        val decrypted = XiaomiCloudAuthClient.decryptRc4Base64(signedNonce, encrypted)
        assertEquals(payload, decrypted)
    }

    @Test
    fun `parseXiaomiJson strips passport prefix cleanly`() {
        val raw = """&&&START&&&{"code":0,"_sign":"abc123","userId":987654321}"""
        val obj = XiaomiCloudAuthClient.parseXiaomiJson(raw)
        assertNotNull(obj)
        assertEquals("abc123", obj!!["_sign"]!!.toString().trim('"'))
    }

    @Test
    fun `extractKeysFromJson finds nested encrypt_key and token entries`() {
        val sampleResponse = XiaomiCloudAuthClient.parseXiaomiJson(
            """
            {
              "code": 0,
              "result": {
                "list": [
                  {
                    "name": "Redmi Watch 6 Lite",
                    "model": "miwear.watch.n67",
                    "mac": "aa:bb:cc:dd:ee:ff",
                    "detail": {
                      "encrypt_key": "0123456789abcdef0123456789abcdef"
                    }
                  },
                  {
                    "name": "Mi Smart Lamp",
                    "model": "yeelink.light.lamp1",
                    "mac": "11:22:33:44:55:66",
                    "token": "fedcba9876543210fedcba9876543210"
                  }
                ]
              }
            }
            """.trimIndent()
        )!!

        val keys = XiaomiCloudAuthClient.extractKeysFromJson(sampleResponse, "ru")
        assertEquals(2, keys.size)
        val watch = keys.first { it.name == "Redmi Watch 6 Lite" }
        assertEquals("AA:BB:CC:DD:EE:FF", watch.mac)
        assertEquals("0123456789abcdef0123456789abcdef", watch.authKeyHex)
        assertEquals("ru", watch.region)
    }

    @Test
    fun `extractKeysFromJson finds camelCase encryptKey inside stringified detail`() {
        val sampleResponse = XiaomiCloudAuthClient.parseXiaomiJson(
            """
            {
              "code": 0,
              "result": {
                "list": [
                  {
                    "name": "REDMI Watch 6 Lite",
                    "model": "miwear.watch.q65bgl",
                    "mac": "20:25:cc:4d:e1:ba",
                    "detail": "{\"encryptKey\":\"abcdef0123456789abcdef0123456789\",\"beaconKey\":\"00112233445566778899aabbccddeeff\"}"
                  }
                ]
              }
            }
            """.trimIndent()
        )!!

        val keys = XiaomiCloudAuthClient.extractKeysFromJson(sampleResponse, "ru")
        assertEquals(1, keys.size)
        val watch = keys.first()
        assertEquals("REDMI Watch 6 Lite", watch.name)
        assertEquals("20:25:CC:4D:E1:BA", watch.mac)
        assertEquals("abcdef0123456789abcdef0123456789", watch.authKeyHex)
        assertEquals("ru", watch.region)
    }
}
