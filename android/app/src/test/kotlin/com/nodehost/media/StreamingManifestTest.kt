package com.nodehost.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class StreamingManifestTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun hlsChecksEveryLocalReference() {
        val root = temp.newFolder()
        val manifest = File(root, "index.m3u8")
        manifest.writeText(
            "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MAP:URI=\"init.mp4\"\n" +
                "#EXTINF:2.0,\none.m4s\n#EXTINF:1.0,\ntwo.m4s\n#EXT-X-ENDLIST\n",
        )
        val initialization = File(root, "init.mp4").apply { writeText("init") }
        File(root, "one.m4s").writeText("one")
        val last = File(root, "two.m4s")
        assertEquals("STREAMING_SEGMENT_MISSING", failure { StreamingManifest.inspect(root, manifest.name) })
        last.writeText("two")
        assertEquals(3, StreamingManifest.inspect(root, manifest.name)["referencedSegments"])
        last.delete()
        Files.createSymbolicLink(last.toPath(), initialization.toPath())
        assertEquals("STREAMING_SEGMENT_MISSING", failure { StreamingManifest.inspect(root, manifest.name) })
        manifest.writeText(manifest.readText().replace("two.m4s", "../two.m4s"))
        assertEquals("HLS_MANIFEST_INVALID", failure { StreamingManifest.inspect(root, manifest.name) })
    }

    @Test fun dashExpandsNumberTemplateAndRejectsDtd() {
        val root = temp.newFolder()
        val mpd = File(root, "sample.mpd")
        val document = """
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT4S">
          <Period><AdaptationSet contentType="video">
            <Representation id="video" bandwidth="300000" codecs="avc1.42C01F">
              <SegmentTemplate timescale="1000"
                initialization="init-${'$'}RepresentationID${'$'}.m4s"
                media="chunk-${'$'}RepresentationID${'$'}-${'$'}Number%05d${'$'}.m4s" startNumber="1">
                <SegmentTimeline><S t="0" d="2000" r="1"/></SegmentTimeline>
              </SegmentTemplate>
            </Representation>
          </AdaptationSet></Period>
        </MPD>
        """.trimIndent()
        mpd.writeText(document)
        for (name in listOf("init-video.m4s", "chunk-video-00001.m4s", "chunk-video-00002.m4s"))
            File(root, name).writeText("fixture")
        assertEquals(2, StreamingManifest.inspect(root, mpd.name)["referencedSegments"])
        mpd.writeText("<!DOCTYPE MPD [<!ENTITY x SYSTEM 'file:///tmp/synthetic-private'>]>\n$document")
        assertEquals("DASH_MANIFEST_INVALID", failure { StreamingManifest.inspect(root, mpd.name) })
    }

    @Test fun spriteUsesRowMajorTilesAndCapsLastCue() {
        val sprite = Sprite(5, 3, 2, 2, 160, 90, 12.4, "sprite.jpg")
        val vtt = sprite.vtt()
        assertTrue(vtt.contains("00:00:10.000 --> 00:00:12.400\nsprite.jpg#xywh=0,90,160,90"))
    }

    private fun failure(block: () -> Any) = (runCatching(block).exceptionOrNull() as? MediaFailure)?.code
}
