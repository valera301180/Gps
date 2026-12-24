package ru.taxisharan.driver

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.util.ArrayDeque

/**
 * SoundPlayer — Редакция 2. ОЧЕРЕДЬ ЗВУКОВ.
 *
 * ЧТО ИСПРАВЛЕНО ПРОТИВ РЕД. 1:
 * 1. ОЧЕРЕДЬ: сервер может прислать sounds:[3,4] одним ответом.
 *    Ред. 1 играла только первый, второй пропадал навсегда.
 *    Ред. 2 играет все по очереди.
 * 2. TTL С СЕРВЕРА: ttl>0 — повтор каждые intervalSec до дедлайна;
 *    ttl=0 — один проигрыш (п. 5.3 ТЗ: заявка повторяется, пока жив заказ).
 * 3. СТОП вычищает и плеер, и очередь: после stopAll() телефон
 *    не доигрывает старое.
 * 4. Громкость поверх беззвучного: USAGE_ALARM + STREAM_ALARM +
 *    setVolume(1,1) + фокус-запрос. Обыный MediaPlayer в silent молчит.
 */
class SoundPlayer(private val ctx: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<Int>()
    private var mp: MediaPlayer? = null
    private var current = 0
    private var deadlineMs = 0L
    private var intervalMs = 5000L
    private var ttlActive = false

    private val repeatTick = object : Runnable {
        override fun run() {
            if (!ttlActive) return
            if (System.currentTimeMillis() >= deadlineMs) {
                nextFromQueue()
            } else {
                startOnce(current)
                handler.postDelayed(this, intervalMs)
            }
        }
    }

    /** Положить звук в очередь. ttl=0 — один раз, ttl>0 — повтор до дедлайна. */
    fun enqueue(n: Int, ttl: Int, intervalSec: Int) {
        handler.post {
            queue.addLast(n)
            intervalMs = intervalSec.coerceIn(1, 60) * 1000L
            if (current == 0) {
                nextFromQueue(ttl, intervalSec)
            }
        }
    }

    private fun nextFromQueue(ttl: Int = 0, intervalSec: Int = 5) {
        stopPlayerOnly()
        current = queue.pollFirst() ?: 0
        if (current == 0) {
            ttlActive = false
            return
        }
        startOnce(current)
        if (ttl > 0) {
            ttlActive = true
            deadlineMs = System.currentTimeMillis() + ttl * 1000L
            intervalMs = intervalSec.coerceIn(1, 60) * 1000L
            handler.postDelayed(repeatTick, intervalMs)
        } else {
            ttlActive = false
            // Без ttl: как доиграет — следующий из очереди.
            mp?.setOnCompletionListener { nextFromQueue() }
        }
    }

    private fun startOnce(n: Int) {
        stopPlayerOnly()
        val resId = ctx.resources.getIdentifier("sound$n", "raw", ctx.packageName)
        if (resId == 0) return
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.requestAudioFocus(null, AudioManager.STREAM_ALARM, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            mp = MediaPlayer.create(ctx, resId)
            mp?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            mp?.setVolume(1f, 1f)
            mp?.start()
        } catch (e: Exception) {
            mp = null
        }
    }

    private fun stopPlayerOnly() {
        handler.removeCallbacks(repeatTick)
        try { mp?.stop() } catch (_: Exception) {}
        try { mp?.release() } catch (_: Exception) {}
        mp = null
    }

    /** СТОП: гасим плеер И вычищаем очередь. */
    fun stopAll() {
        handler.post {
            queue.clear()
            ttlActive = false
            current = 0
            stopPlayerOnly()
        }
    }
}
