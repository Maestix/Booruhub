package app.booruhub

import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * One player for every video the viewer shows. Building one (with its
 * decoders) on each swipe cost a few hundred milliseconds; the next video
 * now takes the same player over. Let go for half a minute, it is released.
 */
@OptIn(UnstableApi::class)
object Players {
    private var player: ExoPlayer? = null
    private var holder: Any? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val drop = Runnable {
        if (holder == null) {
            player?.release()
            player = null
        }
    }

    /**
     * The file to play: on mobile data (a metered network) or with battery
     * saver on, e621's 480p sample instead of the 720p one, half the size,
     * quicker to start and cheaper to decode.
     */
    fun pick(ctx: android.content.Context, url: String): String {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val metered = runCatching { cm?.isActiveNetworkMetered == true }.getOrDefault(false)
        return if ((metered || saving(ctx)) && url.endsWith("_720p.mp4")) url.removeSuffix("_720p.mp4") + "_480p.mp4" else url
    }

    fun take(ctx: android.content.Context, who: Any, url: String): ExoPlayer {
        main.removeCallbacks(drop)
        val p = player ?: build(ctx).also { player = it }
        holder = who
        p.setMediaItem(MediaItem.fromUri(pick(ctx, url)))
        p.playWhenReady = true
        p.prepare()
        return p
    }

    /** Lets go of the player, unless another video has taken it over already. */
    fun give(who: Any) {
        if (holder !== who) return
        holder = null
        player?.run { stop(); clearMediaItems() }
        main.postDelayed(drop, 30_000)
    }

    private fun build(ctx: android.content.Context): ExoPlayer =
        // When a hardware decoder refuses the stream, try the next one
        // (down to the software decoder) instead of stopping on a black frame.
        ExoPlayer.Builder(
            ctx,
            DefaultRenderersFactory(ctx)
                .setEnableDecoderFallback(true)
                .setMediaCodecSelector { mime, secure, tunneling ->
                    val decoders = androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                        .getDecoderInfos(mime, secure, tunneling)
                    // Goldfish AVC can fail after successful initialization, too late for Media3's fallback.
                    if (mime == "video/avc") decoders.sortedBy { it.name == "c2.goldfish.h264.decoder" }
                    else decoders
                },
        )
            .setMediaSourceFactory(DefaultMediaSourceFactory(VideoCache.factory(ctx)))
            // Playback starts (and resumes after a seek) on a second of video
            // instead of the default 2.5: booru files are often 5–10 Mbit/s.
            .setLoadControl(
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                        androidx.media3.exoplayer.DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                        1_000,
                        2_000,
                    )
                    .build(),
            )
            .build()
            .apply {
                // Audio focus: a call or music pauses the video instead of playing over it.
                setAudioAttributes(AudioAttributes.Builder().setUsage(androidx.media3.common.C.USAGE_MEDIA).setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
                repeatMode = Player.REPEAT_MODE_ONE
            }
}
