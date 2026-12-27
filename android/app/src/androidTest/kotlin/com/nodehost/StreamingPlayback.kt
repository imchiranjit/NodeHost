package com.nodehost

import android.app.Instrumentation
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.BandwidthMeter
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Playback acceptance with the same independent HLS and DASH readers used by Media3 apps. */
internal class StreamingPlayback(private val instrument: Instrumentation) {
    fun verify(url: String, dash: Boolean, expectedAudio: Int, subtitles: Boolean = false): Map<String, Any> {
        lateinit var player: ExoPlayer
        lateinit var texture: SurfaceTexture
        lateinit var surface: Surface
        val rendered = AtomicInteger()
        val error = AtomicReference<Throwable?>()
        val started = SystemClock.elapsedRealtime()
        instrument.runOnMainSync {
            texture = SurfaceTexture(0)
            surface = Surface(texture)
            player = ExoPlayer.Builder(instrument.targetContext).build()
            player.setVideoSurface(surface)
            player.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() { rendered.incrementAndGet() }
                override fun onPlayerError(value: androidx.media3.common.PlaybackException) { error.set(value) }
            })
            val item = MediaItem.Builder().setUri(url)
                .setMimeType(if (dash) MimeTypes.APPLICATION_MPD else MimeTypes.APPLICATION_M3U8).build()
            player.setMediaItem(item)
            player.prepare()
            player.play()
        }
        try {
            await("first frame", error) { rendered.get() > 0 && player.currentPosition in 50..7000 }
            val firstFrameMs = SystemClock.elapsedRealtime() - started
            var initialHeight = 0
            var overrideHeight = 0
            var audioCount = 0
            var textCount = 0
            instrument.runOnMainSync {
                initialHeight = player.videoSize.height
                val group = player.currentTracks.groups.first { it.type == C.TRACK_TYPE_VIDEO && it.length >= 2 }
                val alternate = (0 until group.length).first { group.getTrackFormat(it).height != initialHeight }
                overrideHeight = group.getTrackFormat(alternate).height
                val audioGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                val textGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                audioCount = audioGroups.sumOf { it.length }
                textCount = textGroups.sumOf { it.length }
                val params = player.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, alternate))
                if (audioCount >= 2) {
                    val alternateAudio = audioGroups.firstOrNull { !it.isSelected } ?: audioGroups.first()
                    val track = (0 until alternateAudio.length).firstOrNull { !alternateAudio.isTrackSelected(it) } ?: 0
                    params.setOverrideForType(TrackSelectionOverride(alternateAudio.mediaTrackGroup, track))
                }
                if (subtitles && textGroups.isNotEmpty())
                    params.setOverrideForType(TrackSelectionOverride(textGroups.first().mediaTrackGroup, 0))
                player.trackSelectionParameters = params.build()
                player.seekTo(4_000)
            }
            check(audioCount >= expectedAudio) { "Expected $expectedAudio audio tracks, observed $audioCount" }
            check(!subtitles || textCount > 0) { "No subtitle track was exposed by the client" }
            await("seek and track switch to ${overrideHeight}p", error) {
                player.currentPosition >= 4_050 && player.videoSize.height == overrideHeight && player.playbackState == Player.STATE_READY
            }
            return mapOf("firstFrameMs" to firstFrameMs, "initialHeight" to initialHeight,
                "manualSwitchHeight" to overrideHeight, "audioTracks" to audioCount, "textTracks" to textCount,
                "seekMs" to 4000)
        } finally {
            instrument.runOnMainSync {
                player.release()
                surface.release()
                texture.release()
            }
        }
    }

    fun verifyAutomatic(url: String, dash: Boolean): Map<String, Any> {
        val bandwidth = object : BandwidthMeter {
            @Volatile var estimate = 160_000L
            override fun getBitrateEstimate() = estimate
            override fun getTransferListener(): androidx.media3.datasource.TransferListener? = null
            override fun addEventListener(handler: Handler, eventListener: BandwidthMeter.EventListener) = Unit
            override fun removeEventListener(eventListener: BandwidthMeter.EventListener) = Unit
        }
        lateinit var player: ExoPlayer
        lateinit var texture: SurfaceTexture
        lateinit var surface: Surface
        val failure = AtomicReference<Throwable?>()
        instrument.runOnMainSync {
            texture = SurfaceTexture(0)
            surface = Surface(texture)
            val selector = DefaultTrackSelector(instrument.targetContext, AdaptiveTrackSelection.Factory(0, 2400, 2400, 1f))
            val control = DefaultLoadControl.Builder().setBufferDurationsMs(350, 2000, 150, 200).build()
            player = ExoPlayer.Builder(instrument.targetContext).setBandwidthMeter(bandwidth)
                .setTrackSelector(selector).setLoadControl(control).build()
            player.setVideoSurface(surface)
            player.addListener(object : Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) { failure.set(error) }
            })
            player.setMediaItem(MediaItem.Builder().setUri(url)
                .setMimeType(if (dash) MimeTypes.APPLICATION_MPD else MimeTypes.APPLICATION_M3U8).build())
            player.prepare()
            player.play()
        }
        try {
            await("automatic 96p start", failure) { player.videoSize.height == 96 && player.currentPosition > 20 }
            bandwidth.estimate = 8_000_000
            await("automatic switch to 180p", failure) {
                player.videoSize.height == 180 && player.isPlaying && player.currentPosition < 8000
            }
            return mapOf("initialHeight" to 96, "automaticSwitchHeight" to 180,
                "controlledBandwidthEstimate" to true)
        } finally {
            instrument.runOnMainSync {
                player.release()
                surface.release()
                texture.release()
            }
        }
    }

    private fun await(label: String, failure: AtomicReference<Throwable?>, ready: () -> Boolean) {
        val expires = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < expires) {
            failure.get()?.let { throw IllegalStateException("Media3 $label failed", it) }
            var completed = false
            instrument.runOnMainSync { completed = ready() }
            if (completed) return
            Thread.sleep(60)
        }
        error("Timed out waiting for Media3 $label")
    }
}
