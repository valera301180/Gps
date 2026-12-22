package ru.taxisharan.driver

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper

class SoundPlayer(private val ctx: Context) {
    private var mp: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var loopRunnable: Runnable? = null
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun play(signal: Int, repeatCount: Int, ttlSec: Int, repeatSec: Int) {
        stopAll()
        when (signal) {
            1 -> startLoop(R.raw.sound1, ttlSec, repeatSec)
            2 -> sequence(R.raw.sound2, 2, 150)
            3 -> sequence(R.raw.sound3, repeatCount.coerceIn(1, 2), 400)
            4 -> sequence(R.raw.sound2, 1, 0)
            5 -> sequence(R.raw.sound2, 2, 600)
            else -> sequence(R.raw.sound1, 1, 0)
        }
    }

    private fun attrs() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

    private fun raiseAlarm() {
        try { am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) }
        catch (e: Exception) { AppLog.e("sound", e.message ?: "") }
    }

    private fun once(res: Int, onDone: Runnable?) {
        try {
            raiseAlarm(); mp?.release()
            mp = MediaPlayer().apply {
                setAudioAttributes(attrs())
                setDataSource(ctx, Uri.parse("android.resource://" + ctx.packageName + "/" + res))
                isLooping = false
                setOnCompletionListener { onDone?.run() }
                prepare(); start()
            }
        } catch (e: Exception) { AppLog.e("sound", e.message ?: "") }
    }

    private fun sequence(res: Int, count: Int, gapMs: Int) {
        var i = 0
        fun next() { if (i >= count) return; i++; once(res) { handler.postDelayed({ next() }, gapMs.toLong()) } }
        next()
    }

    private fun startLoop(res: Int, ttlSec: Int, repeatSec: Int) {
        val end = System.currentTimeMillis() + ttlSec * 1000L
        val r = object : Runnable {
            override fun run() {
                if (System.currentTimeMillis() > end) return
                once(res, null)
                handler.postDelayed(this, repeatSec * 1000L)
            }
        }
        loopRunnable = r; handler.post(r)
    }

    fun stopAll() {
        loopRunnable?.let { handler.removeCallbacks(it) }; loopRunnable = null
        handler.removeCallbacksAndMessages(null)
        try { mp?.stop() } catch (e: Exception) {}
        try { mp?.release() } catch (e: Exception) {}
        mp = null
    }
}
