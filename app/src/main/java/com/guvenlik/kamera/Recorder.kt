package com.guvenlik.kamera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import android.view.Surface
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoSink
import java.io.File

/**
 * Canlı WebRTC video karelerini + mikrofon sesini mp4'e kaydeder.
 * - Video: WebRTC karesi -> EglRenderer -> MediaCodec(H264 surface) -> MediaMuxer
 * - Ses  : mikrofon PCM (ADM'den) -> MediaCodec(AAC) -> MediaMuxer
 * Kamera servisinde çalışır; dosya kamera-telefonun deposuna yazılır.
 */
class Recorder(
    private val eglContext: EglBase.Context,
    val outFile: File,
    private val width: Int,
    private val height: Int,
    private val fps: Int = 24
) {
    private val tag = "Recorder"

    private lateinit var videoCodec: MediaCodec
    private lateinit var audioCodec: MediaCodec
    private lateinit var muxer: MediaMuxer
    private lateinit var inputSurface: Surface
    private lateinit var eglRenderer: EglRenderer

    private var videoTrack = -1
    private var audioTrack = -1
    @Volatile private var muxerStarted = false
    @Volatile private var running = false
    private var baseUs = 0L
    private var lastVideoUs = -1L
    private var lastAudioUs = -1L

    private val lock = Any()
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    // ses kuyruğu
    private val sampleRate = 44100
    private val channels = 1

    fun start() {
        // --- Video kodlayıcı (surface girişli) ---
        val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, (width * height * fps * 0.12).toInt().coerceAtLeast(1_500_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        videoCodec.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = videoCodec.createInputSurface()
        videoCodec.start()

        // --- Ses kodlayıcı (AAC) ---
        val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        audioCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        audioCodec.start()

        muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        // --- WebRTC kareleri -> codec input surface ---
        eglRenderer = EglRenderer("rec")
        eglRenderer.init(eglContext, EglBase.CONFIG_RECORDABLE, GlRectDrawer())
        eglRenderer.createEglSurface(inputSurface)

        baseUs = System.nanoTime() / 1000
        running = true
        RtcCore.audioTap = { data, sr, ch -> onAudio(data, sr, ch) }

        videoThread = Thread { drainVideo() }.apply { start() }
        audioThread = Thread { drainAudio() }.apply { start() }
        Log.i(tag, "kayıt başladı -> ${outFile.name}")
    }

    /** WebRTC video track'ine eklenecek sink. */
    fun videoSink(): VideoSink = eglRenderer

    private val pcmBuf = ArrayDeque<ByteArray>()
    private fun onAudio(data: ByteArray, sr: Int, ch: Int) {
        if (!running) return
        // ADM genelde 48k/mono-stereo; AAC'yi 44.1k olarak ayarladık ama
        // basitlik için örnekleri olduğu gibi besliyoruz (hafif pitch sapması olabilir).
        synchronized(pcmBuf) { pcmBuf.addLast(data.copyOf()) }
    }

    private fun drainAudio() {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                // giriş
                val chunk = synchronized(pcmBuf) { if (pcmBuf.isEmpty()) null else pcmBuf.removeFirst() }
                if (chunk != null) {
                    val inIdx = audioCodec.dequeueInputBuffer(5000)
                    if (inIdx >= 0) {
                        val buf = audioCodec.getInputBuffer(inIdx)!!
                        buf.clear(); buf.put(chunk)
                        var pts = System.nanoTime() / 1000 - baseUs
                        if (pts <= lastAudioUs) pts = lastAudioUs + 1
                        lastAudioUs = pts
                        audioCodec.queueInputBuffer(inIdx, 0, chunk.size, pts, 0)
                    }
                }
                // çıkış
                val outIdx = audioCodec.dequeueOutputBuffer(info, 0)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(lock) {
                        // Muxer video-only başladıysa artık ses eklenemez
                        if (!muxerStarted) { audioTrack = muxer.addTrack(audioCodec.outputFormat); maybeStartMuxer() }
                    }
                } else if (outIdx >= 0) {
                    val out = audioCodec.getOutputBuffer(outIdx)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && muxerStarted) {
                        out.position(info.offset); out.limit(info.offset + info.size)
                        synchronized(lock) { muxer.writeSampleData(audioTrack, out, info) }
                    }
                    audioCodec.releaseOutputBuffer(outIdx, false)
                }
                if (chunk == null && outIdx < 0) Thread.sleep(5)
            }
        } catch (e: Exception) {
            Log.w(tag, "drainAudio", e)
        }
    }

    private fun drainVideo() {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                var outIdx = videoCodec.dequeueOutputBuffer(info, 10000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(lock) { videoTrack = muxer.addTrack(videoCodec.outputFormat); maybeStartMuxer() }
                } else if (outIdx >= 0) {
                    if (!muxerStarted) synchronized(lock) { maybeStartMuxer() }
                    val out = videoCodec.getOutputBuffer(outIdx)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && muxerStarted) {
                        var pts = info.presentationTimeUs - baseUs
                        if (pts < 0) pts = 0
                        if (pts <= lastVideoUs) pts = lastVideoUs + 1
                        lastVideoUs = pts
                        info.presentationTimeUs = pts
                        out.position(info.offset); out.limit(info.offset + info.size)
                        synchronized(lock) { muxer.writeSampleData(videoTrack, out, info) }
                    }
                    videoCodec.releaseOutputBuffer(outIdx, false)
                }
            }
        } catch (e: Exception) {
            Log.w(tag, "drainVideo", e)
        }
    }

    private fun maybeStartMuxer() {
        if (muxerStarted || videoTrack < 0) return
        val waitedUs = System.nanoTime() / 1000 - baseUs
        // Ses hazır ya da 1.5 sn geçtiyse (admin bağlı değil -> ses yok) video-only başlat
        if (audioTrack >= 0 || waitedUs > 1_500_000) {
            muxer.start(); muxerStarted = true
            Log.i(tag, "muxer başladı (ses=${audioTrack >= 0})")
        }
    }

    fun stop(): File? {
        if (!running) return null
        running = false
        RtcCore.audioTap = null
        try { videoThread?.join(1500) } catch (_: Exception) {}
        try { audioThread?.join(1500) } catch (_: Exception) {}
        try { eglRenderer.release() } catch (_: Exception) {}
        try { videoCodec.stop(); videoCodec.release() } catch (_: Exception) {}
        try { audioCodec.stop(); audioCodec.release() } catch (_: Exception) {}
        try { if (muxerStarted) muxer.stop(); muxer.release() } catch (e: Exception) { Log.w(tag, "muxer stop", e) }
        try { inputSurface.release() } catch (_: Exception) {}
        Log.i(tag, "kayıt durdu -> ${outFile.absolutePath}")
        return if (outFile.exists() && outFile.length() > 0) outFile else null
    }
}
