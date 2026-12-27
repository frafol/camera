package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

class MotionPhotoTest {

    private fun fakeJpeg(extra: ByteArray = ByteArray(0)): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte()) +
            byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2) +
            ByteArray(100) { 0x11 } +
            byteArrayOf(0xFF.toByte(), 0xD9.toByte()) + extra

    @Test
    fun composePlainJpegAppendsMp4WithContainer() {
        val jpeg = fakeJpeg()
        val mp4 = ByteArray(500) { 0x22 }
        val out = MotionPhotoContainer.compose(jpeg, mp4, 1_500_000L)
        assertTrue(out.size > jpeg.size + mp4.size)
        assertTrue(out.copyOfRange(out.size - mp4.size, out.size).contentEquals(mp4))
        val (stripped, xmp) = MotionPhotoContainer.stripXmp(out)
        assertTrue(xmp!!.contains("Camera:MotionPhoto=\"1\""))
        assertTrue(xmp.contains("Camera:MotionPhotoVersion=\"1\""))
        assertTrue(xmp.contains("Camera:MotionPhotoPresentationTimestampUs=\"1500000\""))
        val items = MotionPhotoContainer.parseExistingItems(xmp)
        assertEquals(listOf("Primary", "MotionPhoto"), items.map { it.semantic })
        assertEquals((out.size - mp4.size).toLong(), items[0].length)
        assertEquals(mp4.size.toLong(), items[1].length)
        assertEquals(out.size.toLong(), items.sumOf { it.length })
    }

    @Test
    fun composeUltraHdrKeepsGainMapBetweenPrimaryAndVideo() {
        // Build an Ultra HDR-like file: primary JPEG with XMP directory
        // (Primary + GainMap, hdrgm attrs), gain map appended after EOI.
        val gainMap = fakeJpeg()
        val primaryBare = fakeJpeg()
        val xmpText = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">" +
            "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
            "<rdf:Description rdf:about=\"\" xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\" " +
            "hdrgm:Version=\"1.0\" xmlns:Container=\"http://ns.google.com/photos/1.0/container/\" " +
            "xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\">" +
            "<Container:Directory><rdf:Seq>" +
            "<rdf:li rdf:parseType=\"Resource\"><Item:Mime>image/jpeg</Item:Mime>" +
            "<Item:Semantic>Primary</Item:Semantic><Item:Length>0</Item:Length></rdf:li>" +
            "<rdf:li rdf:parseType=\"Resource\"><Item:Mime>image/jpeg</Item:Mime>" +
            "<Item:Semantic>GainMap</Item:Semantic><Item:Length>${gainMap.size}</Item:Length></rdf:li>" +
            "</rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>"
        val header = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.UTF_8)
        val xmpBytes = xmpText.toByteArray(Charsets.UTF_8)
        val segLen = 2 + header.size + xmpBytes.size
        val primary = primaryBare.copyOfRange(0, 2) +
            byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (segLen shr 8).toByte(), segLen.toByte()) +
            header + xmpBytes + primaryBare.copyOfRange(2, primaryBare.size)
        val ultraHdr = primary + gainMap
        val mp4 = ByteArray(300) { 0x33 }
        val out = MotionPhotoContainer.compose(ultraHdr, mp4, 1_400_000L)
        val (_, xmp) = MotionPhotoContainer.stripXmp(out)
        assertTrue(xmp!!.contains("hdrgm:Version=\"1.0\""))
        assertTrue(xmp.contains("Camera:MotionPhoto=\"1\""))
        val items = MotionPhotoContainer.parseExistingItems(xmp)
        assertEquals(listOf("Primary", "GainMap", "MotionPhoto"), items.map { it.semantic })
        assertEquals(gainMap.size.toLong(), items[1].length)
        assertEquals(mp4.size.toLong(), items[2].length)
        assertEquals(out.size.toLong(), items.sumOf { it.length })
        // Gain map bytes sit right before the MP4.
        val gainStart = out.size - mp4.size - gainMap.size
        assertTrue(out.copyOfRange(gainStart, gainStart + gainMap.size).contentEquals(gainMap))
    }

    private fun assertValidXml(xmp: String) {
        // Real XML parsing, not contains(): duplicate namespace declarations
        // on rdf:Description (Ultra HDR already declares Container/Item)
        // must fail here.
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        factory.newDocumentBuilder().parse(InputSource(StringReader(xmp)))
    }

    @Test
    fun composedXmpIsValidXmlPlainAndUltraHdr() {
        val plain = MotionPhotoContainer.compose(fakeJpeg(), ByteArray(64) { 0x22 }, 1_000L)
        assertValidXml(MotionPhotoContainer.stripXmp(plain).second!!)
        // Ultra HDR fixture from the gain-map test declares Container/Item.
        val gainMap = fakeJpeg()
        val xmpText = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">" +
            "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
            "<rdf:Description rdf:about=\"\" xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\" " +
            "hdrgm:Version=\"1.0\" xmlns:Container=\"http://ns.google.com/photos/1.0/container/\" " +
            "xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\">" +
            "<Container:Directory><rdf:Seq>" +
            "<rdf:li rdf:parseType=\"Resource\"><Item:Mime>image/jpeg</Item:Mime>" +
            "<Item:Semantic>Primary</Item:Semantic><Item:Length>0</Item:Length></rdf:li>" +
            "<rdf:li rdf:parseType=\"Resource\"><Item:Mime>image/jpeg</Item:Mime>" +
            "<Item:Semantic>GainMap</Item:Semantic><Item:Length>${gainMap.size}</Item:Length></rdf:li>" +
            "</rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>"
        val header = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.UTF_8)
        val xmpBytes = xmpText.toByteArray(Charsets.UTF_8)
        val segLen = 2 + header.size + xmpBytes.size
        val bare = fakeJpeg()
        val primary = bare.copyOfRange(0, 2) +
            byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (segLen shr 8).toByte(), segLen.toByte()) +
            header + xmpBytes + bare.copyOfRange(2, bare.size)
        val out = MotionPhotoContainer.compose(primary + gainMap, ByteArray(64) { 0x33 }, 1_000L)
        val xmp = MotionPhotoContainer.stripXmp(out).second!!
        assertValidXml(xmp)
        assertEquals(1, xmp.split("xmlns:Container=").size - 1)
        assertEquals(1, xmp.split("xmlns:Item=").size - 1)
    }

    @Test
    fun bufferExtractionStartsAtKeyframeBeforeWindow() {
        val buffer = MotionSampleBuffer()
        var pts = 0L
        var index = 0
        while (pts <= 6_000_000L) {
            buffer.add(MotionSample(pts, keyFrame = index % 15 == 0, data = byteArrayOf(1)))
            pts += 33_333L
            index++
        }
        val shutter = 4_000_000L
        val samples = buffer.extract(shutter)
        assertTrue(samples.first().keyFrame)
        assertTrue(samples.first().ptsUs <= shutter - 1_500_000L)
        assertTrue(samples.first().ptsUs > shutter - 2_000_000L)
        assertTrue(samples.last().ptsUs <= shutter + 1_500_000L)
        assertTrue(samples.last().ptsUs > shutter + 1_400_000L)
    }

    @Test
    fun bufferDropsOldSamples() {
        val buffer = MotionSampleBuffer(keepUs = 4_500_000L)
        var pts = 0L
        var index = 0
        while (pts <= 20_000_000L) {
            buffer.add(MotionSample(pts, keyFrame = index % 15 == 0, data = byteArrayOf(1)))
            pts += 33_333L
            index++
        }
        // ~4.5 s at 30 fps plus one keyframe of slack.
        assertTrue(buffer.size() in 130..170)
    }

    @Test
    fun rawGatingRule() {
        assertTrue(DeviceCapabilities.rawRule(true, 3))
        assertTrue(!DeviceCapabilities.rawRule(false, 3))
        assertTrue(!DeviceCapabilities.rawRule(true, 0))
    }
}
