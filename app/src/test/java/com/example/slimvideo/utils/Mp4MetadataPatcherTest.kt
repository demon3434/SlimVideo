package com.example.slimvideo.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.time.Instant

class Mp4MetadataPatcherTest {

    @Test
    fun parseIso6709Location_parsesPositiveNegativeAndAltitude() {
        val hangzhou = Mp4MetadataPatcher.parseIso6709Location("+30.2592+120.1302/")
        assertNotNull(hangzhou)
        assertEquals(30.2592, hangzhou!!.latitude, 1e-4)
        assertEquals(120.1302, hangzhou.longitude, 1e-4)

        val sydney = Mp4MetadataPatcher.parseIso6709Location("-33.8688+151.2093+019.0/")
        assertNotNull(sydney)
        assertEquals(-33.8688, sydney!!.latitude, 1e-4)
        assertEquals(151.2093, sydney.longitude, 1e-4)

        val sf = Mp4MetadataPatcher.parseIso6709Location("+37.7749-122.4194")
        assertNotNull(sf)
        assertEquals(37.7749, sf!!.latitude, 1e-4)
        assertEquals(-122.4194, sf.longitude, 1e-4)
    }

    @Test
    fun parseIso6709Location_rejectsNullIslandAndInvalidStrings() {
        assertNull(Mp4MetadataPatcher.parseIso6709Location("+00.0000+000.0000/"))
        assertNull(Mp4MetadataPatcher.parseIso6709Location(null))
        assertNull(Mp4MetadataPatcher.parseIso6709Location("   "))
        assertNull(Mp4MetadataPatcher.parseIso6709Location("invalid"))
        assertNull(Mp4MetadataPatcher.parseIso6709Location("+95.0000+120.0000/"))
    }

    @Test
    fun formatCoordinatesForDisplay_formatsHemispheres() {
        assertEquals(
            "30.26°N, 120.13°E",
            Mp4MetadataPatcher.formatCoordinatesForDisplay(30.2592, 120.1302)
        )
        assertEquals(
            "33.87°S, 122.42°W",
            Mp4MetadataPatcher.formatCoordinatesForDisplay(-33.8688, -122.4194)
        )
    }

    @Test
    fun parseMp4MetadataDate_parsesValidDatesAndRejectsSentinels() {
        val expectedMs = Instant.parse("2026-10-15T10:30:22Z").toEpochMilli()
        assertEquals(expectedMs, Mp4MetadataPatcher.parseMp4MetadataDate("20261015T103022.000Z"))
        assertEquals(expectedMs, Mp4MetadataPatcher.parseMp4MetadataDate("20261015T103022Z"))
        assertEquals(expectedMs, Mp4MetadataPatcher.parseMp4MetadataDate("2026-10-15T18:30:22+08:00"))
        assertEquals(expectedMs, Mp4MetadataPatcher.parseMp4MetadataDate("2026-10-15 10:30:22"))

        assertNull(Mp4MetadataPatcher.parseMp4MetadataDate("19040101T000000.000Z"))
        assertNull(Mp4MetadataPatcher.parseMp4MetadataDate("19700101T000000.000Z"))
        assertNull(Mp4MetadataPatcher.parseMp4MetadataDate(""))
        assertNull(Mp4MetadataPatcher.parseMp4MetadataDate(null))
    }

    @Test
    fun patchCreationTime_updatesV0AndV1BoxesWithoutAlteringMdatOrSize() {
        val targetMs = Instant.parse("2026-10-15T10:30:22Z").toEpochMilli()
        val expectedMp4Sec = (targetMs / 1000L) + Mp4MetadataPatcher.MP4_EPOCH_OFFSET_SEC

        val ftypPayload = "isom\u0000\u0000\u0002\u0000isommp41".toByteArray(Charsets.US_ASCII)
        val ftypBox = buildBox("ftyp", ftypPayload)

        val mdatPayload = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x7F)
        val largeMdatBox = buildLargeBox("mdat", mdatPayload)

        val mvhdV0 = buildTimestampFullBox("mvhd", version = 0, creation = 111L, modification = 222L, trailingBytes = 88)
        val tkhdV0 = buildTimestampFullBox("tkhd", version = 0, creation = 333L, modification = 444L, trailingBytes = 72)
        val mdhdV0 = buildTimestampFullBox("mdhd", version = 0, creation = 555L, modification = 666L, trailingBytes = 12)
        val mdiaV0 = buildBox("mdia", mdhdV0)
        val trakV0 = buildBox("trak", tkhdV0 + mdiaV0)

        val tkhdV1 = buildTimestampFullBox("tkhd", version = 1, creation = 777L, modification = 888L, trailingBytes = 72)
        val mdhdV1 = buildTimestampFullBox("mdhd", version = 1, creation = 999L, modification = 1000L, trailingBytes = 12)
        val mdiaV1 = buildBox("mdia", mdhdV1)
        val trakV1 = buildBox("trak", tkhdV1 + mdiaV1)

        val moovBox = buildBox("moov", mvhdV0 + trakV0 + trakV1)

        val fullBytes = ftypBox + largeMdatBox + moovBox
        val tempFile = Files.createTempFile("mp4_patcher_test", ".mp4").toFile()
        try {
            tempFile.writeBytes(fullBytes)
            val originalLen = tempFile.length()

            val patched = Mp4MetadataPatcher.patchCreationTime(tempFile, targetMs)
            assertTrue(patched)
            assertEquals(originalLen, tempFile.length())

            val resultBytes = tempFile.readBytes()
            // Verify ftyp and large mdat payload bytes remain completely intact
            val mdatPayloadStart = ftypBox.size + 16
            assertArrayEquals(
                ftypBox,
                resultBytes.copyOfRange(0, ftypBox.size)
            )
            assertArrayEquals(
                mdatPayload,
                resultBytes.copyOfRange(mdatPayloadStart, mdatPayloadStart + mdatPayload.size)
            )

            // Verify all 5 timestamp boxes inside moov were updated
            val moovStart = (ftypBox.size + largeMdatBox.size).toLong()
            RandomAccessFile(tempFile, "r").use { raf ->
                val boxes = collectTimestampValues(raf, moovStart + 8L, tempFile.length())
                assertEquals(5, boxes.size)
                for ((boxType, times) in boxes) {
                    assertEquals("Creation time mismatch in $boxType", expectedMp4Sec, times.first)
                    assertEquals("Modification time mismatch in $boxType", expectedMp4Sec, times.second)
                }
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun patchCreationTime_updatesV1MvhdAndHandlesMissingFile() {
        val targetMs = Instant.parse("2026-10-15T10:30:22Z").toEpochMilli()
        val expectedMp4Sec = (targetMs / 1000L) + Mp4MetadataPatcher.MP4_EPOCH_OFFSET_SEC

        val mvhdV1 = buildTimestampFullBox("mvhd", version = 1, creation = 10L, modification = 20L, trailingBytes = 88)
        val moovBox = buildBox("moov", mvhdV1)
        val tempFile = Files.createTempFile("mp4_patcher_v1_test", ".mp4").toFile()
        try {
            tempFile.writeBytes(moovBox)
            assertTrue(Mp4MetadataPatcher.patchCreationTime(tempFile, targetMs))
            RandomAccessFile(tempFile, "r").use { raf ->
                val boxes = collectTimestampValues(raf, 8L, tempFile.length())
                assertEquals(1, boxes.size)
                assertEquals("mvhd", boxes[0].first)
                assertEquals(expectedMp4Sec to expectedMp4Sec, boxes[0].second)
            }
        } finally {
            tempFile.delete()
        }

        val nonExistent = tempFile
        assertFalse(Mp4MetadataPatcher.patchCreationTime(nonExistent, targetMs))
    }

    private fun buildBox(type: String, payload: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { dos ->
            dos.writeInt(8 + payload.size)
            dos.writeBytes(type)
            dos.write(payload)
        }
        return baos.toByteArray()
    }

    private fun buildLargeBox(type: String, payload: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { dos ->
            dos.writeInt(1)
            dos.writeBytes(type)
            dos.writeLong(16L + payload.size)
            dos.write(payload)
        }
        return baos.toByteArray()
    }

    private fun buildTimestampFullBox(
        type: String,
        version: Int,
        creation: Long,
        modification: Long,
        trailingBytes: Int
    ): ByteArray {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { dos ->
            dos.writeByte(version)
            dos.writeByte(0)
            dos.writeByte(0)
            dos.writeByte(0)
            if (version == 0) {
                dos.writeInt(creation.toInt())
                dos.writeInt(modification.toInt())
            } else {
                dos.writeLong(creation)
                dos.writeLong(modification)
            }
            dos.write(ByteArray(trailingBytes))
        }
        return buildBox(type, baos.toByteArray())
    }

    private fun collectTimestampValues(
        raf: RandomAccessFile,
        start: Long,
        end: Long
    ): List<Pair<String, Pair<Long, Long>>> {
        val result = mutableListOf<Pair<String, Pair<Long, Long>>>()
        var pos = start
        val typeBuf = ByteArray(4)
        while (pos + 8L <= end) {
            raf.seek(pos)
            val size = raf.readInt().toLong() and 0xFFFFFFFFL
            raf.readFully(typeBuf)
            val type = String(typeBuf, Charsets.US_ASCII)
            val boxEnd = pos + size
            when (type) {
                "moov", "trak", "mdia" -> result.addAll(collectTimestampValues(raf, pos + 8L, boxEnd))
                "mvhd", "tkhd", "mdhd" -> {
                    raf.seek(pos + 8L)
                    val ver = raf.readUnsignedByte()
                    raf.seek(pos + 12L)
                    val times = if (ver == 0) {
                        (raf.readInt().toLong() and 0xFFFFFFFFL) to (raf.readInt().toLong() and 0xFFFFFFFFL)
                    } else {
                        raf.readLong() to raf.readLong()
                    }
                    result.add(type to times)
                }
            }
            pos = boxEnd
        }
        return result
    }
}

