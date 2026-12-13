package app.clipsync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import javax.crypto.spec.SecretKeySpec

/** Checks the shared vectors in protocol/vectors.json; the Mac tests check the same file. */
class CryptoTest {
    private val v = JSONObject(File("../../protocol/vectors.json").readText())
    private val master = Crypto.unhex(v.getString("masterHex"))

    @Test fun hkdfMatches() {
        val (enc, fp) = Crypto.deriveKeys(master)
        assertEquals(v.getString("encKeyHex"), Crypto.hex(enc))
        assertEquals(v.getString("fpKeyHex"), Crypto.hex(fp))
    }

    @Test fun fingerprintsMatch() {
        val fpKey = Crypto.unhex(v.getString("fpKeyHex"))
        val cases = v.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            assertEquals(c.getString("fp"), Crypto.fingerprint(fpKey, c.getString("text")))
        }
    }

    @Test fun sealAndOpenMatch() {
        val key = SecretKeySpec(Crypto.unhex(v.getString("encKeyHex")), "AES")
        val cases = v.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val blob = Crypto.seal(key, c.getString("text"), c.getString("id"), c.getString("from"), c.getLong("ts"), Crypto.unhex(c.getString("nonceHex")))
            assertEquals(c.getString("blob"), blob)
            assertEquals(c.getString("text"), Crypto.open(key, c.getString("blob"), c.getString("id"), c.getString("from"), c.getLong("ts")))
        }
    }

    @Test fun tamperedAssociatedDataFails() {
        val key = SecretKeySpec(Crypto.unhex(v.getString("encKeyHex")), "AES")
        val c = v.getJSONArray("cases").getJSONObject(0)
        assertThrows(Exception::class.java) { Crypto.open(key, c.getString("blob"), "other-id", c.getString("from"), c.getLong("ts")) }
    }
}
