package `is`.xyz.mpv

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class BundledNativeLibraryTest {
    @get:Rule val folder = TemporaryFolder()
    private val checksum = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    @Test fun replacesSameSizeCorruptionAndDoesNotPublishInvalidAssets() {
        val target = folder.newFile("lib.so").apply { writeText("xyz"); setReadOnly() }
        BundledNativeLibrary.prepare(target, checksum) { "abc".byteInputStream() }
        assertEquals("abc", target.readText())
        assertThrows(IOException::class.java) {
            BundledNativeLibrary.prepare(target, "0".repeat(64)) { "xyz".byteInputStream() }
        }
        assertEquals("abc", target.readText())
        assertEquals(listOf("lib.so"), folder.root.list()?.toList())
    }

    @Test fun incompleteOrDuplicateDigestsCannotBeLoaded() {
        val target = folder.newFile("lib.so")
        assertThrows(IOException::class.java) {
            BundledNativeLibrary.prepare(target, null) { error("unexpected extraction") }
        }
        val line = "$checksum  mpv/lib.so\n"
        assertEquals(checksum, BundledNativeLibrary.checksums(line.byteInputStream())["mpv/lib.so"])
        assertThrows(IOException::class.java) {
            BundledNativeLibrary.checksums((line + line).byteInputStream())
        }
    }

    @Test fun featureMatchingHandlesChunkBoundariesAndStopsAtNull() {
        val text = "x".repeat(65532) + "List of enabled features: vulkan opengl\u0000 extra"
        assertTrue(MPVLib.hasFeature(text.byteInputStream(), "vulkan"))
        assertFalse(MPVLib.hasFeature(text.byteInputStream(), "vulk"))
        assertFalse(MPVLib.hasFeature(text.byteInputStream(), "extra"))
    }
}
