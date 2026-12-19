package us.theworkmans.proseplow.core.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream

class MarkdownTarTest {

    @Test
    fun roundTripsFilesNestedDirectoriesUnicodeAndLongPaths() {
        val longFolder = "research/" + "long_segment_name_".repeat(6).trimEnd('_')
        val unicodeFile = "notes/za\u017C\u00F3\u0142\u0107.md"
        val files = listOf(
            MarkdownTar.ArchiveFile("readme.md", "# Root note\nHello world.", updatedAtMillis = 1_700_000_000_000L),
            MarkdownTar.ArchiveFile(unicodeFile, "Polskie znaki: \u0142\u00F3d\u017A", updatedAtMillis = 1_700_000_005_000L),
            MarkdownTar.ArchiveFile("$longFolder/deep_article.md", "Long path content", updatedAtMillis = 1_700_000_010_000L),
        )
        val directories = listOf("empty_dir", "projects/empty_sub")

        val tarBytes = ByteArrayOutputStream().also { out ->
            MarkdownTar.write(files, directories, out)
        }.toByteArray()

        assertTrue("tar archive is a multiple of 512-byte blocks", tarBytes.size % 512 == 0)

        val unpacked = MarkdownTar.read(ByteArrayInputStream(tarBytes))
        assertEquals(0, unpacked.skippedEntries)
        assertEquals(
            files.sortedBy { it.path },
            unpacked.files.sortedBy { it.path },
        )
        assertTrue(unpacked.directories.containsAll(listOf("empty_dir", "projects", "projects/empty_sub")))

        // Transparent .tar.gz gunzip on import.
        val gzBytes = ByteArrayOutputStream().also { raw ->
            GZIPOutputStream(raw).use { gz -> gz.write(tarBytes) }
        }.toByteArray()
        val unpackedGz = MarkdownTar.read(ByteArrayInputStream(gzBytes), baseDirectory = "imported")
        assertEquals(
            listOf(
                "imported/$longFolder/deep_article.md",
                "imported/$unicodeFile",
                "imported/readme.md",
            ).sorted(),
            unpackedGz.files.map { it.path }.sorted(),
        )
        assertTrue(unpackedGz.directories.contains("imported/empty_dir"))
    }

    @Test
    fun skipsNonMarkdownMacMetadataAndSymlinksAndRejectsCorruptInput() {
        val raw = ByteArrayOutputStream()
        writeRawTarEntry(raw, "./valid.md", '0', "# Valid".toByteArray(Charsets.UTF_8))
        writeRawTarEntry(raw, "__MACOSX/._valid.md", '0', byteArrayOf(0, 1, 2))
        writeRawTarEntry(raw, "folder/.DS_Store", '0', byteArrayOf(0, 0, 0, 1))
        writeRawTarEntry(raw, "folder/ignored.txt", '0', "plain text".toByteArray(Charsets.UTF_8))
        writeRawTarEntry(raw, "folder/link.md", '2', ByteArray(0))
        writeRawTarEntry(raw, "../escape.md", '0', "bad".toByteArray(Charsets.UTF_8))
        raw.write(ByteArray(1024))

        val unpacked = MarkdownTar.read(ByteArrayInputStream(raw.toByteArray()))
        assertEquals(listOf("valid.md"), unpacked.files.map { it.path })
        assertEquals("# Valid", unpacked.files.single().content)
        // ignored.txt, symlink link.md, and ../escape.md count as skipped; macOS metadata is silently ignored.
        assertEquals(3, unpacked.skippedEntries)

        assertThrows(IOException::class.java) {
            MarkdownTar.read(ByteArrayInputStream("not a tar file at all".repeat(40).toByteArray(Charsets.UTF_8)))
        }
    }

    @Test
    fun readsUstarPrefixGnuLongLinkGlobalPaxAndBase256SizeHeaders() {
        val raw = ByteArrayOutputStream()

        // 1. Global PAX header ('g') emitted by tools like `git archive`: ignored without affecting next entry.
        val globalPax = "52 comment=0123456789abcdef0123456789abcdef01234567\n".toByteArray(Charsets.UTF_8)
        writeRawTarEntry(raw, "pax_global_header", 'g', globalPax)

        // 2. POSIX ustar `prefix` field (offset 345..500) + uppercase .MD normalised to .md.
        writeRawTarEntry(raw, "NOTES.MD", '0', "From ustar prefix".toByteArray(Charsets.UTF_8), prefix = "archive/2026")

        // 3. GNU @LongLink ('L') header for a long nested path.
        val gnuLongPath = "gnu_folder/" + "very_long_subdirectory_".repeat(5) + "entry.md"
        writeRawTarEntry(raw, "././@LongLink", 'L', (gnuLongPath + "\u0000").toByteArray(Charsets.UTF_8))
        writeRawTarEntry(raw, "truncated_placeholder.md", '0', "From GNU LongLink".toByteArray(Charsets.UTF_8))

        // 4. GNU base-256 binary size encoding (high bit 0x80 set) + signed header checksum.
        writeRawTarEntry(
            raw,
            "binary_size.md",
            '0',
            "Base-256 size body".toByteArray(Charsets.UTF_8),
            base256Size = true,
            signedChecksum = true,
        )
        raw.write(ByteArray(1024))

        val unpacked = MarkdownTar.read(ByteArrayInputStream(raw.toByteArray()))
        assertEquals(0, unpacked.skippedEntries)
        val byPath = unpacked.files.associate { it.path to it.content }
        assertEquals("From ustar prefix", byPath["archive/2026/NOTES.md"])
        assertEquals("From GNU LongLink", byPath[gnuLongPath])
        assertEquals("Base-256 size body", byPath["binary_size.md"])
    }

    @Test
    fun enforcesFileLimitsUtf8ValidationBomStrippingAndTruncatedStreamDetection() {
        // Empty 0-byte input stream produces an empty archive cleanly.
        val empty = MarkdownTar.read(ByteArrayInputStream(ByteArray(0)))
        assertTrue(empty.files.isEmpty() && empty.directories.isEmpty() && empty.skippedEntries == 0)

        // Invalid baseDirectory is rejected up front.
        assertThrows(IOException::class.java) {
            MarkdownTar.read(ByteArrayInputStream(ByteArray(0)), baseDirectory = "../escape")
        }

        // UTF-8 BOM (\uFEFF) is stripped in both tar entries and standalone Markdown reads, and duplicate paths keep the latest.
        val bomArchive = ByteArrayOutputStream().apply {
            val bomBody = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "First".toByteArray(Charsets.UTF_8)
            writeRawTarEntry(this, "dup.md", '0', bomBody)
            writeRawTarEntry(this, "./dup.MD", '0', "Updated".toByteArray(Charsets.UTF_8))
            write(ByteArray(1024))
        }.toByteArray()
        val deduped = MarkdownTar.read(ByteArrayInputStream(bomArchive))
        assertEquals(listOf(MarkdownTar.ArchiveFile("dup.md", "Updated")), deduped.files)

        val standaloneBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "# Clean".toByteArray(Charsets.UTF_8)
        assertEquals("# Clean", MarkdownTar.readBoundedMarkdownUtf8(ByteArrayInputStream(standaloneBom)))

        // Invalid UTF-8 bytes are rejected in both tar entries and standalone Markdown reads.
        val badUtf8 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41)
        assertThrows(IOException::class.java) {
            MarkdownTar.readBoundedMarkdownUtf8(ByteArrayInputStream(badUtf8))
        }
        val badUtf8Tar = ByteArrayOutputStream().apply {
            writeRawTarEntry(this, "binary.md", '0', badUtf8)
            write(ByteArray(1024))
        }.toByteArray()
        assertThrows(IOException::class.java) {
            MarkdownTar.read(ByteArrayInputStream(badUtf8Tar))
        }

        // Oversized single file (> 512 KiB) is rejected in both standalone and tar paths.
        val oversized = ByteArray(MarkdownVault.MAX_FILE_BYTES + 1) { 'x'.code.toByte() }
        assertThrows(IOException::class.java) {
            MarkdownTar.readBoundedMarkdownUtf8(ByteArrayInputStream(oversized))
        }
        val oversizedTar = ByteArrayOutputStream().apply {
            writeRawTarEntry(this, "huge.md", '0', oversized)
            write(ByteArray(1024))
        }.toByteArray()
        assertThrows(IOException::class.java) {
            MarkdownTar.read(ByteArrayInputStream(oversizedTar))
        }

        // Truncated header (100 bytes) and truncated payload both throw IOException.
        assertThrows(IOException::class.java) {
            MarkdownTar.read(ByteArrayInputStream(ByteArray(100) { 1 }))
        }
        val validTar = ByteArrayOutputStream().apply {
            writeRawTarEntry(this, "cut.md", '0', "Hello world".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        assertThrows(IOException::class.java) {
            MarkdownTar.read(ByteArrayInputStream(validTar.copyOf(516)))
        }
    }

    private fun writeRawTarEntry(
        out: ByteArrayOutputStream,
        name: String,
        typeFlag: Char,
        payload: ByteArray,
        prefix: String = "",
        base256Size: Boolean = false,
        signedChecksum: Boolean = false,
    ) {
        val block = ByteArray(512)
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        System.arraycopy(nameBytes, 0, block, 0, minOf(nameBytes.size, 100))
        val mode = "0000644".toByteArray(Charsets.US_ASCII)
        System.arraycopy(mode, 0, block, 100, mode.size)
        if (base256Size) {
            block[124] = 0x80.toByte()
            var rem = payload.size.toLong()
            for (i in 135 downTo 125) {
                block[i] = (rem and 0xff).toByte()
                rem = rem ushr 8
            }
        } else {
            val sizeOct = payload.size.toString(8).padStart(11, '0').toByteArray(Charsets.US_ASCII)
            System.arraycopy(sizeOct, 0, block, 124, 11)
        }
        for (i in 148 until 156) block[i] = ' '.code.toByte()
        block[156] = typeFlag.code.toByte()
        val magic = "ustar".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, block, 257, magic.size)
        if (prefix.isNotEmpty()) {
            val prefixBytes = prefix.toByteArray(Charsets.UTF_8)
            System.arraycopy(prefixBytes, 0, block, 345, minOf(prefixBytes.size, 155))
        }
        var sum = 0
        for (b in block) sum += if (signedChecksum) b.toInt() else b.toInt().and(0xff)
        val chk = sum.toString(8).padStart(6, '0').toByteArray(Charsets.US_ASCII)
        System.arraycopy(chk, 0, block, 148, 6)
        block[154] = 0
        block[155] = ' '.code.toByte()
        out.write(block)
        out.write(payload)
        val rem = payload.size % 512
        if (rem != 0) out.write(ByteArray(512 - rem))
    }
}
