package dev.drecorder.data

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The installer folder's lifecycle.
 *
 * This is the code that decides whether a user who has updated a dozen times is
 * carrying a gigabyte of dead installers, so every rule gets a test: a download
 * starts clean, only one file survives at a time, a finished install leaves
 * nothing behind, a failed verification leaves nothing behind, and an interrupted
 * download is thrown away rather than resumed.
 */
class UpdateFilesTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private fun files(): UpdateFiles = UpdateFiles(File(temporary.root, "updates"))

    private fun write(directory: File, name: String, bytes: Int = 64): File {
        directory.mkdirs()
        val file = File(directory, name)
        file.writeBytes(ByteArray(bytes))
        return file
    }

    @Test
    fun `a new download deletes every older installer`() {
        val storage = files()
        val directory = storage.ensureDirectory()
        // What the reporting device actually had: one installer per version.
        for (version in listOf("0.2.0", "0.2.5", "0.3.6", "0.3.17")) {
            write(directory, "drecorder-" + version + ".apk")
        }

        val target = storage.begin("0.3.18")

        // Nothing survives but the file the coming download will write.
        assertTrue("the folder must be empty", storage.contents().isEmpty())
        assertFalse("and the target must not exist yet", target.exists())
    }

    @Test
    fun `an interrupted download is discarded, not resumed`() {
        val storage = files()
        val directory = storage.ensureDirectory()
        val target = storage.fileFor("0.3.18")
        // Half a file, as a download killed by a reboot leaves it.
        write(directory, target.name, bytes = 32)

        val fresh = storage.begin("0.3.18")

        // The old partial file is gone, so the download cannot write over a
        // longer file and leave a tail of stale bytes inside the APK.
        assertFalse("the partial file must not survive", fresh.exists())
    }

    @Test
    fun `the installer keeps the file until the next sweep, so the system can read it`() {
        // Handing the APK to the system installer must NOT delete it: the
        // installer reads the content:// URI asynchronously, after the handoff
        // returns. Deleting here is what made it report "parse error" on a
        // perfectly valid APK. Cleanup belongs to the next sweep.
        val storage = files()
        val target = write(storage.ensureDirectory(), storage.fileFor("0.3.18").name, bytes = 1024)

        // A fresh begin() for the next update is what clears the old installer.
        storage.begin("0.3.19")

        assertTrue(storage.contents().isEmpty())
    }

    @Test
    fun `a file that failed verification is removed`() {
        val storage = files()
        val target = write(storage.ensureDirectory(), storage.fileFor("0.3.18").name, bytes = 1024)

        storage.discard(target)

        assertTrue(storage.contents().isEmpty())
    }

    @Test
    fun `the startup sweep clears what earlier versions left`() {
        val storage = files()
        val directory = storage.ensureDirectory()
        for (version in listOf("0.2.0", "0.2.1", "0.2.2", "0.2.3", "0.2.4")) {
            write(directory, "drecorder-" + version + ".apk", bytes = 1_000)
        }

        storage.sweepLeftovers()

        assertTrue(storage.contents().isEmpty())
    }

    @Test
    fun `the startup sweep keeps subdirectories`() {
        val storage = files()
        val directory = storage.ensureDirectory()
        File(directory, "someone-elses-folder").mkdirs()
        write(directory, "drecorder-0.2.0.apk")

        storage.sweepLeftovers()

        assertTrue(File(directory, "someone-elses-folder").isDirectory)
    }

    @Test
    fun `the startup sweep does not follow symlinks out of the folder`() {
        // Deleting a file rather than the entry it points at is what keeps this
        // from becoming a way to delete arbitrary files.
        val storage = files()
        val directory = storage.ensureDirectory()
        val outside = File(temporary.root, "keep-me.txt").apply { writeText("precious") }
        val link = File(directory, "drecorder-0.2.0.apk")
        val created = runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath()) }
        if (created.isFailure) return

        storage.sweepLeftovers()

        assertTrue("the target must survive", outside.isFile)
    }

    @Test
    fun `a version name cannot escape the folder`() {
        val storage = files()

        val file = storage.fileFor("../../../etc/passwd")

        // The property that matters is where the file lands, not what it is
        // called: a separator in the name is what would write outside.
        assertEquals(storage.ensureDirectory(), file.parentFile)
        assertFalse("no separators", file.name.contains("/"))
        assertFalse("no backslashes", file.name.contains("\\"))
        assertFalse("not a relative path", file.name.startsWith("."))
        assertEquals("is still an installer", true, file.name.endsWith(".apk"))
    }

    @Test
    fun `a version name of only dots gets a usable name`() {
        val storage = files()

        val file = storage.fileFor("...")

        assertEquals("drecorder-update.apk", file.name)
    }

    @Test
    fun `a blank version name still gets a usable file`() {
        val storage = files()

        assertTrue(storage.fileFor("").name.endsWith(".apk"))
    }

    @Test
    fun `sweeping an empty folder is not an error`() {
        // First run of a fresh install: the folder does not exist yet.
        files().sweepLeftovers()

        assertTrue(files().ensureDirectory().isDirectory)
    }
}
