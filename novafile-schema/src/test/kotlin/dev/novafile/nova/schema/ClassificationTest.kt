package dev.novafile.nova.schema

import dev.novafile.nova.NovaText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Classified values (proposal 0009): classes in the schema language, classification paths and class changes. */
class ClassificationTest {
    private val text = """
        @schema acme.example/ops@1.0.0
        @root Ops
        record Ops:
          token: string @secret
          owner: Person?
          services: list<Service>
          pins: list<u16 @secret>
          note: Note?
        record Person @personal:
          name: string
          email: string @secret
        record Service:
          id: string @key
          db_url: string @secret
        enum Note @secret:
          text(string)
          none
    """.trimIndent() + "\n"

    private val schema = Schema.parse(text)

    @Test
    fun canonicalTextAndFingerprintMatchTheReference() {
        // From `nvf schema fmt` and `nvf schema fingerprint` of the same schema.
        assertEquals("cfae44d372961813", schema.fingerprint())
        assertTrue(schema.canonicalText().contains("enum Note @secret:\n"))
        assertTrue(schema.canonicalText().contains("record Person @personal:\n  name: string\n  email: string @secret\n"))
        assertTrue(schema.canonicalText().contains("  pins: list<u16 @secret>\n"))
        assertTrue(schema.hasClasses())
    }

    @Test
    fun stablePathsNameKeyedElementsAndStars() {
        val doc = NovaText.parse(
            """
            token: t
            owner: {name: Ada, email: a@example.org}
            services:
              - id: api
                db_url: postgres://a
            pins: [1, 2]
            note: !none
            """.trimIndent(),
        )
        val places = schema.classifyStable(doc).map { "${it.path} ${it.stable} ${it.classification.className}" }
        assertEquals(
            listOf(
                "token token secret",
                "owner.email owner.email secret",
                "owner owner personal",
                "services[0].db_url services[id=api].db_url secret",
                "pins[0] pins[*] secret",
                "pins[1] pins[*] secret",
                "note note secret",
            ),
            places,
        )
    }

    @Test
    fun messagesDoNotShowClassifiedValues() {
        val s = Schema.parse("@root R\nrecord R:\n  pin: u8 @secret\n  open: u8\n")
        val issues = s.validate(NovaText.parse("pin: 4711\nopen: 4711\n")).map { it.toString() }
        assertEquals(listOf("pin: value is out of range for u8", "open: 4711 is out of range for u8"), issues)
    }

    @Test
    fun classesAreParsedOnce() {
        assertThrows<SchemaException> { Schema.parse("@root R\nrecord R:\n  a: string @secret @personal\n") }
        assertThrows<SchemaException> { Schema.parse("@root R\nrecord R @secret @personal:\n  a: string\n") }
        assertThrows<SchemaException> { Schema.parse("@root R\nrecord R:\n  a: string @secret(x)\n") }
    }

    @Test
    fun declassifyingBreaksAndRaisingDoesNot() {
        val old = Schema.parse("@schema a.b/c@1.0.0\n@root R\nrecord R:\n  a: string @personal\n  b: string @secret\n")
        val new = Schema.parse("@schema a.b/c@1.1.0\n@root R\nrecord R:\n  a: string @secret\n  b: string\n")
        val changes = Compatibility.changes(old, new).associate { it.at to it }
        assertFalse(changes.getValue("R.a").breaking)
        assertEquals("class raised from @personal to @secret", changes.getValue("R.a").message)
        assertTrue(changes.getValue("R.b").breaking)
        assertEquals("declassified from @secret to no class", changes.getValue("R.b").message)
    }
}
