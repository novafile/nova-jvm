# NOVA for the JVM

Kotlin and Java support for **NOVA** (Notation for Objects, Values & Agents): the value model, the text and binary representations, Jackson 3 data binding, and Spring Boot 4 integration. The specification lives in [novafile/spec](https://github.com/novafile/spec); the reference implementation is the Rust workspace [novafile/nova](https://github.com/novafile/nova).

| Module | Contents |
| --- | --- |
| `novafile-core` | Value model (§2), text reader and `human`/`compact`/`canonical` writers (§4), binary encoding, canonical encoding and revisions (§5.1–5.3), frames (§5.4), paths, queries and conditional patches (§7), NOVA Lines and binary record streams (proposal 0002). Depends only on the Kotlin standard library. |
| `novafile-schema` | Schemas (§6): the `.novs` language, schema-directed resolution and validation with issue paths, partial validation, fingerprints, compatibility and SemVer release checks, the bundled `novafile.dev/std` library. `@pattern` runs on RE2J, in linear time. `@secret` and `@personal` classes (proposal 0009) with classification paths. |
| `novafile-seal` | Sealed values (proposal 0012) and `@file`/`@env` references (proposal 0013): seal, unseal and edit classified values with age (post-quantum and X25519), passphrase (Argon2id) and pre-shared keys, and fetch references at load time. On Bouncy Castle. |
| `novafile-jackson` | `NovaMapper` and `NovaModule`: bind Java and Kotlin objects to NOVA text and frames with Jackson 3. |
| `novafile-spring-boot-starter` | Auto-configuration: a `NovaMapper` bean, HTTP message converters for Spring MVC, and `application.nova` configuration with sealed values. |

Requires Java 17+. Built against Spring Boot 4.2 (Jackson 3.1, Kotlin 2.4).

## Spring Boot

```xml
<dependency>
  <groupId>dev.novafile</groupId>
  <artifactId>novafile-spring-boot-starter</artifactId>
  <version>0.3.0</version>
</dependency>
```

Controllers then read and write NOVA without changes, in Spring MVC and in WebFlux, and so do clients built from the application's `RestClient.Builder`, `RestTemplateBuilder` or `WebClient.Builder`:

| Media type | Representation |
| --- | --- |
| `application/nova`, `application/*+nova` | NOVA text, UTF-8 |
| `application/vnd.nova+binary` | NOVA binary frame, compact encoding with CRC-32 |
| `application/nova-lines` | NOVA Lines: collections, arrays and `Flux`es, one record per line (proposal 0002) |

The specification does not register media types yet; these are the ones this package uses (`NovaMediaTypes`).

The converters and codecs are ordered after Spring's JSON support, so JSON stays the response format for clients that send no `Accept` header or accept anything, and client bodies without a content type are still sent as JSON. A client gets NOVA when it asks for it (`Accept: application/nova`), and a body is read as NOVA when its `Content-Type` says so. In WebFlux a `Flux` is written as one list document, and a list document can be read into a `Flux`; `String` and `byte[]` bodies are left to Spring's own codecs.

For exports and LLM pipelines, `application/nova-lines` writes one record per line. In WebFlux it streams: each element of a `Flux` is flushed as it is emitted, and a client reading `bodyToFlux(T::class.java)` receives records while the response is still arriving. A malformed line fails the request body; a `@NovaSchema` on the element class is applied to every record.

The `NovaMapper` bean is derived from the application's Jackson `JsonMapper`, so `spring.jackson.*` settings, naming strategies and registered modules apply to NOVA as well.

| Property | Default | Meaning |
| --- | --- | --- |
| `nova.profile` | `human` | Layout of NOVA text that is written: `human`, `compact` (lists of records with scalar fields as tables, for LLMs) or `canonical` |
| `nova.max-body-size` | `10MB` | Largest NOVA body that is read, in requests and in client responses. Longer bodies are refused before parsing: HTTP 413 on the server, a `PayloadTooLargeException` in clients |

### Configuration

`application.nova` (and `application-PROFILE.nova`) load like `application.yaml`. A schema next to it, `application.novs` (for a profile document also `application-PROFILE.novs`), checks the document and fills in its defaults before Spring binds it. Records become dotted names, lists indexes (`servers[0].host`), unit variants their tag, durations ISO-8601.

Sealed values and `@file`/`@env` references open at startup, before binding, with the keys the process environment names: `NOVA_IDENTITY` (an age identity, or the path of an identity file), `NOVA_PASSPHRASE` or `NOVA_PASSPHRASE_FILE`, and `NOVA_SECRETS_DIR` for `@file`. That needs the schema (it says what is classified) and the dependency `dev.novafile:novafile-seal`. The user's own identity file is never read implicitly; for local runs, point `NOVA_IDENTITY` at it.

### Schemas

Annotate a request body class with the schema it must satisfy:

```kotlin
@NovaSchema("schemas/deployment.novs")          // classpath resource; `type = "Name"` picks a definition other than @root
data class Deployment(val serviceName: String, val replicas: Int, val status: Status, val deployedAt: Instant)
```

The converters then check the document's `@schema` reference (§6.7), resolve the document against the schema before binding (§6.3: `status: active` becomes `!active`, defaults are filled in), and answer a violation with 400 and a problem detail listing every issue with its path:

```json
{"title": "NOVA schema violation", "status": 400,
 "issues": [{"path": "replicas", "message": "50 is outside @range(1..10)"}, {"path": "extra", "message": "unknown field"}]}
```

Without Spring: `Schema.parse(text).resolve(value)` throws `SchemaViolationException` with the same issues; `validate` returns them, `resolvePartial` checks one configuration layer, and `Compatibility.checkVersions(old, new)` applies the release rules.

## Jackson

```kotlin
val nova = NovaMapper(JsonMapper.builder().addModule(KotlinModule.Builder().build()).build())

val text = nova.writeValueAsString(infra)                  // NOVA text
val back = nova.readValue<Infra>(text)                     // Kotlin; Java: readValue(text, Infra.class)
val frame = nova.writeValueAsFrame(infra)                  // binary frame
val value = nova.toValue(infra)                            // dev.novafile.nova.Value
```

Mapping (spec §11.3):

| Java / Kotlin | NOVA |
| --- | --- |
| `Instant`, `OffsetDateTime`, `ZonedDateTime` | timestamp (the offset is presentation and is dropped) |
| `java.time.Duration` | duration |
| `BigDecimal` | decimal (normalized: `12.50` reads back as `12.5`) |
| `dev.novafile.nova.Rational` | rational |
| `byte[]` | bytes |
| `Set` | set |
| enums | unit variant (`!active`) |
| records, data classes, beans, `Map<String, …>` | record |
| `List`, arrays | list |
| `dev.novafile.nova.Value` | itself when writing; when reading, a `Value` target is exact, but a nested `Value` field receives the JSON-mapped form (§11.1): timestamps as text, sets and tuples as lists |

Reading follows the spec's resolution rules (§6.3): a schema-free `deployed_at: 2026-11-17T16:00:00Z` (a string) binds to an `Instant`, `timeout: 1h30m` or `PT1H30M` to a `Duration`, and an enum accepts `!active` or `active`; a variant with a payload reads as `{tag: payload}`, Jackson's wrapper-object form for polymorphic types. Lossy conversions are refused rather than rounded: a decimal or rational into `double`, an integer beyond 2^53 into `double` (2^24 into `float`), a float into an integer, a string into an integer, float or boolean. Errors carry the path of the offending value.

## Core

```kotlin
val v: Value = NovaText.parse(text)                // throws NovaException with line and column
NovaText.write(v, Profile.COMPACT)
v.revision()                                       // sha256:…
NovaBinary.readFrame(NovaBinary.writeFrame(v, schema = "infrastructure@1.0.0"))
```

### Queries and patches

An agent reads only the part it needs, with the revision it was taken from, and writes back a conditional patch that applies atomically or not at all:

```kotlin
val response = NovaQuery.get(doc, "@get services[id=api].{replicas,port}")
response.toText()                                  // @revision sha256:…  @scope services[id=api]  replicas: 5 …

val result = NovaPatch.apply(doc, """
    @patch ${response.revision}
    @scope services[id=api]
    replicas: 5 -> 8
    + tags: canary
""".trimIndent()) { schema.validate(it).map(Issue::toString) }     // optional validation of the result
result.value                                       // the new document; result.revision its revision
```

A stale base, a conflicting old value, a failed test or an invalid result throws `PatchException` with the kind, the failing operation and its line; the input document is never changed.

### Record streams

```kotlin
val text = NovaLines.write(records, StreamHeader(key = "id", mode = StreamMode.Table(Column.parse("{id, req{method, path}, ..}"))))
val read = NovaLines.read(text)                    // recovering: read.records, read.skipped (line numbers), read.segments (count, status)
val bytes = NovaStreams.write(records)             // binary: !header, batched data frames, !end
NovaStreams.read(bytes)                            // skips corrupt frames by byte offset and resyncs
NovaLines.read(text, schema.positional())          // positional mode (§4.12) needs the schema
```

`NovaLines.Reader` reads one line at a time, for input that arrives incrementally.

## Sealed values and references

Classified values can be stored encrypted in the document itself, so `grep`, commits and backups never see them in clear. The schema decides what is sealed: every `@secret` value, and `@personal` ones on request. Each value is padded, encrypted under the document's data key and bound to the schema name and its path; its payload names the key's id, so a value sealed under another key fails as `SealException.OtherKey`. The data key is wrapped for each recipient in `@seal` lines. Documents sealed by `nvf seal` open here, and the reverse; values written by nova 0.8.4 (suite 1) still open.

```kotlin
val doc = Document.parse(text)
val key = doc.key(listOf(AgeIdentity.parse(identityFileText)))        // or PassphraseKey(…), PskKey(id, bytes)
val clear = Seal.unseal(doc.value, schema, key)                        // typed values: a sealed u16 comes back as an int
val app = schema.resolve(clear)

// Seal a new document for a recipient, or change one value and keep every other ciphertext.
val (newKey, stanzas) = doc.keyOrNew(emptyList(), listOf(AgeRecipient.parse("age1pq1…")))
val sealed = Seal.seal(doc.value, schema, newKey, personal = false)
val next = doc.set(schema, key, NovaPath.parse("services[id=web].db_url"), StringValue("postgres://…"))
File("doc.nova").writeText(doc.render(next, doc.stanzas))
```

`Seal.unseal` refuses a document that holds a clear value where it seals values: someone without the key may have written it. `@file("name")` and `@env("NAME")` references are fetched at load time, `@file` only under a directory the loader names (such as a mounted Kubernetes secret) and only for classified fields:

```kotlin
val sources = Sources(listOf(identity), secretsDir = Path.of("/var/run/secrets/app"), environment = System.getenv())
val parsed = NovaText.parseDocument(text)
val app = schema.resolve(sources.open(parsed.directives, parsed.value, schema))
```

`Sources.fromEnvironment()` takes them from `NOVA_IDENTITY`, `NOVA_PASSPHRASE`/`NOVA_PASSPHRASE_FILE` and `NOVA_SECRETS_DIR`, as `nvf` does.

Someone who may replace a secret without reading the others seals it write-only, for age recipients and without the data key; readers open it with their identity, and the next keyed `reseal` turns it into an ordinary sealed value:

```kotlin
val next = doc.setWriteOnly(schema, NovaPath.parse("token"), StringValue("…"), listOf(AgeRecipient.parse("age1pq1…")))
val clear = Seal.unsealWith(next, schema, key, listOf(identity))
```

Sealed values need NOVA 0.2: a document that declares `@nova 0.1` cannot hold them, and `Seal.withSealLines` updates the declaration. Binary frames carry the `@seal` lines (`NovaFrame.seal`).

Error messages never contain a secret or fetched text. `AgeIdentity.generate()` makes a post-quantum identity; `AgeRecipient.parseRecipients` reads a recipients file and refuses secret keys in it.

## Conformance

`novafile-core` passes the `text/`, `binary/`, `query/` and `patch/` directories of the conformance suite, `novafile-schema` the `schema/`, `schema-versions/`, `lines/` and `streams/` directories, `novafile-seal` the `sealed/` and `references/` directories, and every writer profile, the binary encoder and the NOVA Lines and stream writers are cross-checked against the reference CLI: their output is fed to `nvf hash` and must produce the same revision. Tests look for the suite in `$NOVA_CONFORMANCE` or in a `spec/` checkout next to this repository, and for `nvf` on the `PATH` (0.8.1 or newer, which reads quoted variant tags; 0.9.0 or newer to cross-check sealing in both directions, with throwaway keys); both checks are skipped when absent.

```sh
./mvnw verify
```

## Not yet supported

- Templates (§9), positional documents outside streams (§4.12), `---` multi-document text streams (§4.11), schema catalogs (§6.9) and imports other than the bundled `std`, schemas as data (§6.8), diffs (§7.6, optional) and result envelopes (§8.2).
- Record streams: the `tree:` root after `@end` is kept but not verified, and shared dictionaries (`SHARED_DICT`), `!index` and `!locator` frames are not handled.
- Document-preserving editing of structure: `NovaText.rewrite` and `Document.render` keep comments, layout and spellings when only values change (sealing, replacing a value), but a change of structure (a new key, a removed list item, a new block value) writes the body anew; the header is kept either way.
- Maps with non-string keys written from Java come out as records with string keys, as Jackson writes them; NOVA maps read into Java become objects keyed by the key text, or `[key, value]` pairs when keys are not scalars.
- On JDK 17 and 18, `Double.toString` is not always the shortest round-trip spelling, so canonical text of some floats can differ from the reference (the value is the same).

## License

EUPL-1.2 OR MPL-2.0, like the reference implementation. The bundled standard library schemas (`novafile-schema`, `std-*.novs`) are copied from the specification's meta-schemas and are Apache-2.0.
