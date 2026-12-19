package dev.novafile.nova.seal

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.HexFormat

class AgeTest {
    private val hex = HexFormat.of()

    @Test
    fun hchacha20MatchesTheDraftVector() {
        // draft-irtf-cfrg-xchacha-03 §2.2.1
        val key = hex.parseHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        val nonce = hex.parseHex("000000090000004a0000000031415927")
        assertEquals("82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc", hex.formatHex(Crypto.hchacha20(key, nonce)))
    }

    @Test
    fun xchachaMatchesTheDraftVector() {
        // draft-irtf-cfrg-xchacha-03 §A.3.1
        val plain = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.".toByteArray()
        val aad = hex.parseHex("50515253c0c1c2c3c4c5c6c7")
        val key = hex.parseHex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = hex.parseHex("404142434445464748494a4b4c4d4e4f5051525354555657")
        val ct = Crypto.xchachaSeal(key, nonce, plain, aad)
        assertEquals("c0875924c1c7987947deafd8780acf49", hex.formatHex(ct.copyOfRange(ct.size - 16, ct.size)))
        assertArrayEquals(plain, Crypto.xchachaOpen(key, nonce, ct, aad))
        ct[0] = (ct[0] + 1).toByte()
        assertNull(Crypto.xchachaOpen(key, nonce, ct, aad))
    }

    @Test
    fun postQuantumRoundTrip() {
        val (text, recipient) = AgeIdentity.generate()
        assertTrue(recipient.toString().startsWith("age1pq1"))
        assertEquals(recipient, AgeRecipient.parse(recipient.toString()))
        val id = AgeIdentity.parse(text)
        assertEquals(listOf(recipient), id.recipients())
        val key = DataKey.generate()
        val st = recipient.wrap(key)
        assertEquals("age", st.kind)
        assertEquals(key, id.unwrap(st))
        assertNull(AgeIdentity.parse(AgeIdentity.generate().first).unwrap(st), "another identity does not match")
        assertFalse(id.toString().contains("AGE-SECRET"))
    }

    @Test
    fun recipientsFileRefusesSecretKeys() {
        val (text, r) = AgeIdentity.generate()
        assertEquals(listOf(r), AgeRecipient.parseRecipients("# team\n$r\n$r # twice\n"))
        val e = assertThrows<IllegalArgumentException> { AgeRecipient.parseRecipients(text) }
        assertTrue(e.message!!.startsWith("line 2: a secret key"))
        assertFalse(e.message!!.contains("AGE-SECRET-KEY-PQ-1"))
        assertEquals("line 1: not an age recipient (age1…)", assertThrows<IllegalArgumentException> { AgeRecipient.parseRecipients("nope") }.message)
    }

    /** X25519 against the `age` tool, in both directions; skipped without it. */
    @Test
    fun x25519InteropWithAgeTool(@TempDir dir: File) {
        assumeTrue(runCatching { ProcessBuilder("age-keygen", "--version").start().waitFor() == 0 }.getOrDefault(false), "age not installed")
        val keyFile = File(dir, "key.txt")
        assertEquals(0, ProcessBuilder("age-keygen", "-o", keyFile.path).redirectErrorStream(true).start().waitFor())
        val id = AgeIdentity.parse(keyFile.readText())
        val recipient = id.recipients().single()
        assertTrue(keyFile.readText().contains(recipient.toString()))

        val key = DataKey.generate()
        val sealed = File(dir, "jvm.age").apply { writeBytes(recipient.wrap(key).body) }
        val out = ProcessBuilder("age", "-d", "-i", keyFile.path, sealed.path).start()
        assertArrayEquals(key.bytes(), out.inputStream.readBytes())

        val plain = File(dir, "dek").apply { writeBytes(key.bytes()) }
        val p = ProcessBuilder("age", "-r", recipient.toString(), plain.path).start()
        val body = p.inputStream.readBytes()
        assertEquals(0, p.waitFor())
        assertEquals(key, id.unwrap(Stanza("age", body = body)))
    }
}
