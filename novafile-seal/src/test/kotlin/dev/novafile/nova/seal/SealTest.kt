package dev.novafile.nova.seal

import dev.novafile.nova.IntValue
import dev.novafile.nova.NovaPath
import dev.novafile.nova.NovaText
import dev.novafile.nova.StringValue
import dev.novafile.nova.Value
import dev.novafile.nova.schema.Schema
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Files

class SealTest {
    private val schema = Schema.parse(
        """
        @schema acme.test/s@1.0.0
        @root R
        record R:
          token?: string @secret
          port?: u16
          tags?: list<string @secret>
          note?: string
        """.trimIndent() + "\n",
    )

    private fun at(v: Value, p: String) = NovaPath.parse(p).get(v)

    @Test
    fun stanzasRoundTripAndRejectMalformedLines() {
        val st = Stanza.parse("argon2id(m=65536,t=3,p=4,salt=AAAA) AQID label text")
        assertEquals("argon2id(m=65536,t=3,p=4,salt=AAAA)", st.mechanism())
        assertEquals("label text", st.label)
        assertEquals(st, Stanza.parse(st.toArg()))
        assertEquals(0, Stanza.parse("age").body.size)
        for (bad in listOf("Age x", "age(x) AA", "age(a=1,a=2) AA", "age(a=1 AA", "age(a=1)AA", "age !!!")) {
            assertThrows<SealException.Format>(bad) { Stanza.parse(bad) }
        }
    }

    @Test
    fun pskAndPassphraseWrapTheKey() {
        val key = DataKey.generate()
        val psk = PskKey("deploy-2026", ByteArray(32) { 9 })
        val st = psk.wrap(key)
        assertEquals("psk(id=deploy-2026)", st.mechanism())
        assertEquals(key, psk.unwrap(st))
        assertNull(PskKey("other", ByteArray(32) { 9 }).unwrap(st))
        assertThrows<SealException.Provider> { PskKey("deploy-2026", ByteArray(32) { 8 }).unwrap(st) }

        val pp = PassphraseKey("hunter2")
        val ps = pp.wrap(key)
        assertEquals(key, pp.unwrap(ps))
        assertThrows<SealException.Provider> { PassphraseKey("hunter3").unwrap(ps) }
        // Parameters outside the limits are refused before any work: a header can neither weaken nor exhaust the KDF.
        val weak = Stanza("argon2id", ps.params.map { if (it.first == "m") "m" to "8" else it }, ps.body)
        assertTrue(assertThrows<SealException.Format> { pp.unwrap(weak) }.message!!.contains("`m` must be between"))
        assertThrows<SealException.Format> { PassphraseKey("") }
        assertTrue(key.id().matches(Regex("k:[A-Za-z0-9_-]{16}")))
        assertEquals("DataKey(…)", key.toString())
    }

    @Test
    fun unwrapTriesStanzasInOrderAndReportsTheFirstError() {
        val key = DataKey.generate()
        val psk = PskKey("a", ByteArray(32) { 1 })
        val stanzas = listOf(Stanza("aws-kms", body = byteArrayOf(1)), PskKey("a", ByteArray(32) { 2 }).wrap(DataKey.generate()), psk.wrap(key))
        assertEquals(key to 2, Seal.unwrapKeyAt(stanzas, listOf(psk)))
        assertThrows<SealException.NoKey> { Seal.unwrapKey(stanzas.take(1), listOf(psk)) }
        assertThrows<SealException.Provider> { Seal.unwrapKey(stanzas.take(2), listOf(psk)) }
    }

    @Test
    fun sealUnsealAndResealKeepUnchangedCiphertexts() {
        val key = DataKey.generate()
        val clear = NovaText.parse("token: t0p\nport: 80\ntags: [a, b]\nnote: hi\n")
        val sealed = Seal.seal(clear, schema, key, personal = false)
        assertTrue(at(sealed, "token").asSealed() != null && at(sealed, "tags[1]").asSealed() != null)
        assertEquals(IntValue(80), at(sealed, "port"))
        assertEquals(clear, Seal.unseal(sealed, schema, key))

        val edited = NovaText.parse("token: t0p\nport: 80\ntags: [b, c]\nnote: hi\n")
        val resealed = Seal.reseal(sealed, edited, schema, key, personal = false)
        assertEquals(at(sealed, "token"), at(resealed, "token"))
        assertEquals(at(sealed, "tags[1]"), at(resealed, "tags[0]"), "an unkeyed element keeps its ciphertext when it moves")
        assertNotEquals(at(sealed, "tags[0]"), at(resealed, "tags[1]"))
        assertEquals(edited, Seal.unseal(resealed, schema, key))
    }

    @Test
    fun payloadsNameTheirKeyAndHideShortLengths() {
        val key = DataKey.generate()
        val p = NovaPath.parse("token")
        val short = Seal.sealValue(StringValue("a"), schema, p, key).asSealed()!!
        val longer = Seal.sealValue(StringValue("abcdefghijklmnop"), schema, p, key).asSealed()!!
        assertEquals(1 + 12 + 24 + 32 + 16, short.size)
        assertEquals(short.size, longer.size)
        assertEquals(Seal.SUITE_KEYED_PADDED, Seal.payloadSuite(short))
        assertEquals(key.id(), Seal.payloadKeyId(short))
        val other = assertThrows<SealException.OtherKey> { Seal.unsealValue(short, schema, p, DataKey.generate()) }
        assertEquals(key.id(), other.found)
        assertEquals(StringValue("a"), Seal.unsealValue(short, schema, p, key))
    }

    @Test
    fun writeOnlyValuesOpenWithAnIdentityAndAreResealed() {
        val key = DataKey.generate()
        val (meText, me) = AgeIdentity.generate()
        val (_, other) = AgeIdentity.generate()
        val sealed = Seal.seal(NovaText.parse("token: a\nnote: n\n"), schema, key, false)
        val doc = Document.parse(Document.parse("@schema acme.test/s@1.0.0\nnote: n\n").render(sealed, listOf(me.wrap(key))))
        val written = doc.setWriteOnly(schema, NovaPath.parse("token"), StringValue("b"), listOf(other, me))
        val payload = at(written, "token")!!.asSealed()!!
        assertEquals(Seal.SUITE_WRITE_ONLY, Seal.payloadSuite(payload))
        assertThrows<SealException.WriteOnly> { Seal.unseal(written, schema, key) }
        val id = AgeIdentity.parse(meText)
        assertEquals(StringValue("b"), at(Seal.unsealWith(written, schema, key, listOf(id)), "token"))
        assertThrows<SealException.Unclassified> { doc.setWriteOnly(schema, NovaPath.parse("note"), StringValue("x"), listOf(me)) }

        val resealed = Document.parse(doc.render(written, doc.stanzas)).let { d -> d.reseal(schema, d.clearWith(schema, key, listOf(id)), key) }
        assertEquals(Seal.SUITE_KEYED_PADDED, Seal.payloadSuite(at(resealed, "token")!!.asSealed()!!))
    }

    @Test
    fun renderKeepsBodyComments() {
        val key = DataKey.generate()
        val src = "@schema acme.test/s@1.0.0\n\n# the token\ntoken: a   # rotate monthly\nnote: n\n"
        val doc = Document.parse(src)
        val out = doc.render(Seal.seal(doc.value, schema, key, false), listOf(PassphraseKey("p").wrap(key)))
        assertTrue(out.contains("# the token\ntoken: @sealed(\"") && out.contains("\")   # rotate monthly\nnote: n\n"), out)
        assertEquals(StringValue("a"), at(Seal.unseal(NovaText.parse(out), schema, key), "token"))
    }

    @Test
    fun sealingUpdatesANova01Declaration() {
        val st = Stanza("age", body = byteArrayOf(1, 2, 3), label = "age1x")
        assertEquals("@nova 0.2\n@schema a.b/c@1.0.0\n@seal age AQID age1x\nx: 1\n", Seal.withSealLines("@nova 0.1\n@schema a.b/c@1.0.0\nx: 1\n", listOf(st)))
        assertEquals("@nova 0.1\nx: 1\n", Seal.withSealLines("@nova 0.1\nx: 1\n", emptyList()))
    }

    @Test
    fun clearValuesInASealedDocumentAreRefused() {
        val key = DataKey.generate()
        val sealed = Seal.seal(NovaText.parse("token: t0p\n"), schema, key, false)
        val forged = NovaText.parse(NovaText.write(sealed) + "tags: [planted]\n")
        val e = assertThrows<SealException.Clear> { Seal.unseal(forged, schema, key) }
        assertEquals(listOf("tags[0]"), e.paths)
        assertEquals(StringValue("planted"), at(Seal.unsealAllowingClear(forged, schema, key), "tags[0]"))
    }

    @Test
    fun documentsKeepTheirHeaderAndRefuseUnclassifiedSets() {
        assertEquals(
            "# c\n@schema a.b/c@1.0.0\n@seal age AQID age1x\nnote: |\n  @seal age keep\n",
            Seal.withSealLines("# c\n@schema a.b/c@1.0.0\n@seal age AAAA age1old\nnote: |\n  @seal age keep\n", listOf(Stanza("age", body = byteArrayOf(1, 2, 3), label = "age1x"))),
        )
        assertEquals("x: 1\n", Seal.withSealLines("x: 1\n", emptyList()))

        val psk = PskKey("p", ByteArray(32) { 3 })
        val d = Document.parse("@schema acme.test/s@1.0.0\nport: 80\n")
        val (key, stanzas) = d.keyOrNew(emptyList(), listOf(psk))
        val withToken = d.set(schema, key, NovaPath.parse("token"), StringValue("s3cret"))
        val text = d.render(withToken, stanzas)
        assertFalse(text.contains("s3cret"), text)
        val again = Document.parse(text)
        assertEquals(StringValue("s3cret"), at(again.clear(schema, again.key(listOf(psk))), "token"))
        assertThrows<SealException.Unclassified> { again.set(schema, key, NovaPath.parse("port"), IntValue(81)) }
        assertThrows<SealException.KeyLost> { Document.parse("@schema acme.test/s@1.0.0\ntoken: @sealed(\"AQ==\")\n").keyOrNew(emptyList(), listOf(psk)) }
        assertEquals(IntValue(8080), Document.inputValue(schema, NovaPath.parse("port"), "8080"))
        assertEquals(StringValue("8080"), Document.inputValue(schema, NovaPath.parse("token"), "8080"))
        assertEquals(StringValue("a # b"), Document.inputValue(schema, NovaPath.parse("port"), "a # b"))
    }

    @Test
    fun referencesStayInsideTheSecretsDirectoryAndAwayFromNovaKeys(@TempDir dir: File) {
        val secrets = File(dir, "secrets").apply { mkdirs() }
        File(secrets, "token").writeText("abc\n")
        File(dir, "outside").writeText("nope")
        Files.createSymbolicLink(File(secrets, "escape").toPath(), File(dir, "outside").toPath())
        assertEquals("abc\n", References.readUnder(secrets.toPath(), "token"))
        assertEquals("leads out of the secrets directory", assertThrows<IOException> { References.readUnder(secrets.toPath(), "escape") }.message)
        assertEquals("abc", References.withoutNewline("abc\r\n"))

        val sources = Sources(secretsDir = secrets.toPath(), environment = mapOf("PORT" to "8080", "NOVA_PASSPHRASE" to "x"))
        val doc = NovaText.parseDocument("token: @file(\"token\")\nport: @env(\"PORT\")\n")
        assertEquals(NovaText.parse("token: abc\nport: 8080\n"), sources.open(doc.directives, doc.value, schema))
        val own = NovaText.parseDocument("note: @env(\"NOVA_PASSPHRASE\")\n")
        val e = assertThrows<SealException.ReferenceFailed> { sources.open(own.directives, own.value, schema) }
        assertEquals("@env(\"NOVA_PASSPHRASE\") at note: names one of nova's own keys, which must not become configuration", e.message)
    }
}
