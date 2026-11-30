package dev.novafile.nova

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

/**
 * Feeds this implementation's output to the reference CLI (`nvf hash`), so the writers and the
 * compact binary encoder are checked by an independent reader. Skipped when `nvf` is not on the PATH.
 */
class ReferenceCrossCheckTest {
    @TempDir
    lateinit var tmp: Path

    private val suite = (System.getenv("NOVA_CONFORMANCE")?.let(::File) ?: File("../../spec/conformance")).takeIf { it.isDirectory }

    private fun nvfHash(f: File): String {
        val p = ProcessBuilder("nvf", "hash", "--agent", "off", f.path).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        assertEquals(0, p.waitFor(), out)
        return out
    }

    private fun nvfAvailable() = runCatching { ProcessBuilder("nvf", "--version").start().waitFor() == 0 }.getOrDefault(false)

    @TestFactory
    fun referenceReadsOurOutput(): List<DynamicTest> {
        assumeTrue(suite != null && nvfAvailable(), "needs the conformance suite and `nvf` on the PATH")
        return File(suite, "text/valid").listFiles { f -> f.name.endsWith(".nova") }!!.sortedBy { it.name }.map { f ->
            DynamicTest.dynamicTest(f.name) {
                val v = NovaText.parse(f.readText())
                for (p in Profile.entries) {
                    val out = tmp.resolve("${f.nameWithoutExtension}.${p.name.lowercase()}.nova").toFile().apply { writeText(NovaText.write(v, p)) }
                    assertEquals(v.revision(), nvfHash(out), "$p text")
                }
                val bin = tmp.resolve("${f.nameWithoutExtension}.novb").toFile().apply { writeBytes(NovaBinary.writeFrame(v)) }
                assertEquals(v.revision(), nvfHash(bin), "binary frame")
            }
        }
    }
}
