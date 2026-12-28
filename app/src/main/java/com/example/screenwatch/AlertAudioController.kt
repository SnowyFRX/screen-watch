package com.example.screenwatch

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import java.io.File

/**
 * 提醒音频与震动控制器。
 * 负责提示音预加载（支持多设备路由与模板专属提示音）、节拍器定时重复提醒与连续提醒时长上限保护。
 */
internal class AlertAudioController(
    private val context: Context,
    private val mainHandler: Handler,
    private val vibrator: Vibrator,
    private val isPausedProvider: () -> Boolean,
    private val isScreenOnProvider: () -> Boolean,
    private val lastHitAtProvider: () -> Long,
    private val lastHitRuleIdProvider: () -> String?,
    private val onScreenOffStop: () -> Unit
) {
    companion object {
        const val ALERT_RUN_LIMIT_MS = 90_000L
        const val DEFAULT_ALERT_REPEAT_MS = 600L
        const val MIN_ALERT_REPEAT_MS = 300L
        const val MAX_ALERT_REPEAT_MS = 5000L
        const val ALERT_KEEP_MS = 2500L
    }

    private val alertPlayers = mutableListOf<MediaPlayer>()
    private val rulePlayers = mutableMapOf<String, MediaPlayer>()

    private var alertUsageIsAlarm = true
    private var alertOutputMode = 0 // 0跟随系统 1仅手机扬声器 2仅耳机 3手机+耳机同响
    private var alertVolume = 100
    private var playAlertWhenReady = false

    var alertRepeatMs: Long = DEFAULT_ALERT_REPEAT_MS
    var alertRunStart: Long = 0L
        private set
    var isTickerRunning: Boolean = false
        private set

    @Volatile
    var hitQueueMs: Long = 0L
        private set

    @Volatile
    var alertPlayMs: Long = 0L
        private set

    fun resetRunTimer() {
        alertRunStart = 0L
    }

    fun release() {
        alertPlayers.forEach { try { it.release() } catch (_: Exception) {} }
        alertPlayers.clear()
        rulePlayers.values.forEach { try { it.release() } catch (_: Exception) {} }
        rulePlayers.clear()
    }

    fun preload() {
        release()
        val prefs = context.getSharedPreferences("alert_settings", Context.MODE_PRIVATE)
        alertUsageIsAlarm = prefs.getBoolean("usage_is_alarm", true)
        alertOutputMode = prefs.getInt("output_mode", 0)
        alertVolume = prefs.getInt("volume", 100)

        val mp3 = File(context.filesDir, "custom_alert.mp3")
        val usage = if (alertUsageIsAlarm) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA
        val contentType = AudioAttributes.CONTENT_TYPE_MUSIC
        val audioMgr = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        fun findHeadset(): AudioDeviceInfo? {
            val devs = audioMgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            return devs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
            } ?: devs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        }

        fun newPlayer(deviceType: Int?, source: File?): MediaPlayer {
            val p = MediaPlayer()
            p.setAudioAttributes(
                AudioAttributes.Builder().setContentType(contentType).setUsage(usage).build()
            )
            when {
                source != null && source.exists() -> p.setDataSource(source.absolutePath)
                mp3.exists() -> p.setDataSource(mp3.absolutePath)
                else -> p.setDataSource(context, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
            }
            p.setOnCompletionListener { it.pause(); it.seekTo(0) }
            p.setOnPreparedListener { mp ->
                if (playAlertWhenReady) {
                    playAlertWhenReady = false
                    try {
                        mp.seekTo(0)
                        mp.start()
                    } catch (e: Exception) {
                        Log.e("ScreenWatch", "提示音起播失败", e)
                    }
                }
            }
            p.setVolume(alertVolume / 100f, alertVolume / 100f)
            if (deviceType != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                audioMgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type == deviceType }
                    ?.let { p.setPreferredDevice(it) }
            }
            p.prepareAsync()
            return p
        }

        when {
            alertOutputMode == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.P -> {
                alertPlayers.add(newPlayer(null, null))
            }
            alertOutputMode == 1 -> {
                alertPlayers.add(newPlayer(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, null))
            }
            alertOutputMode == 2 -> {
                alertPlayers.add(newPlayer(findHeadset()?.type, null))
            }
            else -> {
                alertPlayers.add(newPlayer(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, null))
                findHeadset()?.let { alertPlayers.add(newPlayer(it.type, null)) }
            }
        }

        try {
            TemplateStore.load(context).forEach { rule ->
                val f = rule.soundPath?.let { File(it) }
                if (f != null && f.exists()) {
                    val dev = if (alertOutputMode == 1) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else null
                    rulePlayers[rule.id] = newPlayer(dev, f)
                }
            }
        } catch (e: Exception) {
            Log.e("ScreenWatch", "加载模板专属提示音失败", e)
        }
    }

    /** 提醒的节拍器：目标确认在屏幕上后稳定重复提醒，不依赖帧到达时机 */
    private val alertTicker = object : Runnable {
        override fun run() {
            isTickerRunning = false
            val fresh = SystemClock.elapsedRealtime() - lastHitAtProvider() <= ALERT_KEEP_MS
            if (!fresh || isPausedProvider() || !isScreenOnProvider()) {
                if (!isScreenOnProvider()) {
                    onScreenOffStop()
                    stopSound()
                }
                return
            }
            trigger()
            if (SystemClock.elapsedRealtime() - lastHitAtProvider() <= ALERT_KEEP_MS &&
                !isPausedProvider() && isScreenOnProvider()
            ) {
                isTickerRunning = true
                mainHandler.postDelayed(this, alertRepeatMs)
            }
        }
    }

    fun startTicker() {
        if (isTickerRunning) return
        isTickerRunning = true
        mainHandler.post(alertTicker)
    }

    fun stopTicker() {
        isTickerRunning = false
        mainHandler.removeCallbacks(alertTicker)
    }

    fun stopSound() {
        mainHandler.post {
            alertPlayers.forEach {
                try {
                    if (it.isPlaying) {
                        it.pause()
                        it.seekTo(0)
                    }
                } catch (_: Exception) {}
            }
            rulePlayers.values.forEach {
                try {
                    if (it.isPlaying) {
                        it.pause()
                        it.seekTo(0)
                    }
                } catch (_: Exception) {}
            }
        }
    }

    fun trigger() {
        val requestedAt = SystemClock.elapsedRealtime()
        mainHandler.post {
            if (isPausedProvider()) return@post
            hitQueueMs = SystemClock.elapsedRealtime() - requestedAt
            val now = SystemClock.elapsedRealtime()
            if (alertRunStart == 0L) alertRunStart = now
            if (now - alertRunStart >= ALERT_RUN_LIMIT_MS) return@post

            val playAt = SystemClock.elapsedRealtime()
            var restarted = false
            val hitRule = lastHitRuleIdProvider()
            if (hitRule != null) {
                rulePlayers.forEach { (id, p) ->
                    if (id != hitRule) {
                        try {
                            if (p.isPlaying) {
                                p.pause()
                                p.seekTo(0)
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
            val players = rulePlayers[hitRule]?.let { listOf(it) } ?: alertPlayers
            for (p in players) {
                try {
                    if (!p.isPlaying) {
                        p.seekTo(0)
                        p.start()
                        restarted = true
                    }
                } catch (_: Exception) {
                    playAlertWhenReady = true
                }
            }
            alertPlayMs = SystemClock.elapsedRealtime() - playAt
            if (restarted) {
                val pattern = longArrayOf(0, 400, 200, 400)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(pattern, -1)
                }
            }
        }
    }

    fun statusDescription(nowMs: Long): String = when {
        alertRunStart == 0L ->
            "待触发（提醒间隔 ${alertRepeatMs}ms，上限 ${ALERT_RUN_LIMIT_MS / 1000} 秒）"
        nowMs - alertRunStart >= ALERT_RUN_LIMIT_MS ->
            "已连续提醒 ${ALERT_RUN_LIMIT_MS / 1000} 秒并静音，目标消失后自动恢复"
        else ->
            "已连续提醒 ${(nowMs - alertRunStart) / 1000} 秒"
    }
}
