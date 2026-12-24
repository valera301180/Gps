package ru.taxisharan.driver

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.util.ArrayDeque

class SoundPlayer(private val ctx: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<SoundTask>()
    private var mp: MediaPlayer? = null
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var currentTask: SoundTask? = null
    private var loopRunnable: Runnable? = null

    private data class SoundTask(val signal: Int, val repeatCount: Int, val ttlSec: Int, val repeatSec: Int)

    /**
     * ГЛАВНЫЙ МЕТОД. Очередь звуков.
     * Если сервер прислал [3,4], они встанут в очередь и проиграются по порядку.
     * Не глушит текущий звук, а ставит в конец очереди.
     */
    fun play(signal: Int, repeatCount: Int, ttlSec: Int, repeatSec: Int) {
        handler.post {
            queue.addLast(SoundTask(signal, repeatCount, ttlSec, repeatSec))
            if (currentTask == null) {
                playNext()
            }
        }
    }

    // Алиас для совместимости с GpsTrackingService ред. 5 (если она используется)
    fun enqueue(n: Int, ttl: Int, intervalSec: Int) {
        play(n, 1, ttl, intervalSec)
    }

    private fun playNext() {
        if (queue.isEmpty()) {
            currentTask = null
            return
        }
        val task = queue.pollFirst() ?: return
        currentTask = task

        try { mp?.stop() } catch (_: Exception) {}
        try { mp?.release() } catch (_: Exception) {}
        mp = null
        loopRunnable?.let { handler.removeCallbacks(it) }
        loopRunnable = null

        when (task.signal) {
            1 -> startLoop(R.raw.sound1, task.ttlSec, task.repeatSec)
            2 -> sequence(R.raw.sound2, 2, 150)
            3 -> sequence(R.raw.sound3, task.repeatCount.coerceIn(1, 2), 400)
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
        fun next() {
            if (i >= count) {
                playNext() // Переход к следующему звуку в очереди
                return
            }
            i++
            once(res) { handler.postDelayed({ next() }, gapMs.toLong()) }
        }
        next()
    }

    private fun startLoop(res: Int, ttlSec: Int, repeatSec: Int) {
        val end = System.currentTimeMillis() + ttlSec * 1000L
        val r = object : Runnable {
            override fun run() {
                if (System.currentTimeMillis() > end) {
                    playNext() // TTL истёк, переходим к следующему
                    return
                }
                once(res, null)
                handler.postDelayed(this, repeatSec * 1000L)
            }
        }
        loopRunnable = r
        handler.post(r)
    }

    fun stopAll() {
        handler.post {
            loopRunnable?.let { handler.removeCallbacks(it) }
            loopRunnable = null
            handler.removeCallbacksAndMessages(null)
            queue.clear()
            currentTask = null
            try { mp?.stop() } catch (_: Exception) {}
            try { mp?.release() } catch (_: Exception) {}
            mp = null
        }
    }
}
