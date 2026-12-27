package org.fossify.gallery.helpers

import android.os.Handler
import android.os.Looper
import android.widget.SeekBar
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import java.util.Locale

/**
 * 专门用于 Fossify Gallery ExoPlayer 的逐帧查看辅助类
 * 支持：
 * 1. 滑动进度条时启用 EXACT 模式精准寻帧
 * 2. 自动获取视频真实帧率 (FPS)，计算单帧时长
 * 3. 提供上一帧 / 下一帧的毫秒级步进控制
 * 4. 滑动节流 (Throttling)，防止快速拖动时解码器卡死
 */
@UnstableApi
class FrameScrubbingHelper(
    private val player: ExoPlayer,
    private val seekBar: SeekBar,
    private val onExactTimeUpdate: (formattedTime: String, positionMs: Long) -> Unit
) {

    // 默认按 30fps 计算（如果无法获取视频真实帧率）
    private var videoFrameRate: Float = 30f
    private var frameDurationMs: Long = (1000f / videoFrameRate).toLong()

    // 节流控制：防止滑动时每秒触发几百次 EXACT seek 导致黑屏或卡顿
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isScrubbing = false
    private var wasPlayingBeforeScrub = false
    private var lastSeekTimestamp = 0L
    private val SEEK_THROTTLE_MS = 40L // 约 25fps 的刷新频率，兼顾流畅度与不卡顿

    private val pendingSeekRunnable = Runnable {
        val targetPosition = seekBar.progress.toLong()
        performExactSeek(targetPosition)
    }

    init {
        setupPlayerListener()
        setupSeekBarListener()
    }

    /**
     * 监听视频元数据，自动获取当前视频的真实帧率 (FPS)
     */
    private fun setupPlayerListener() {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    detectFrameRate()
                    // 将 SeekBar 最大值设为视频总毫秒数，确保滑动精度最高
                    val duration = player.duration.coerceAtLeast(0L)
                    if (seekBar.max != duration.toInt()) {
                        seekBar.max = duration.toInt()
                    }
                }
            }
        })
    }

    /**
     * 从 ExoPlayer 当前视频轨道中提取真实 FPS
     */
    private fun detectFrameRate() {
        try {
            val format = player.videoFormat
            if (format != null && format.frameRate > 0f) {
                videoFrameRate = format.frameRate
                frameDurationMs = (1000f / videoFrameRate).toLong().coerceAtLeast(1L)
            }
        } catch (e: Exception) {
            // 异常时回退到默认 30fps
            videoFrameRate = 30f
            frameDurationMs = 33L
        }
    }

    /**
     * 接管 SeekBar 的拖动事件
     */
    private fun setupSeekBarListener() {
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(sb: SeekBar) {
                isScrubbing = true
                wasPlayingBeforeScrub = player.isPlaying
                // 拖动时先暂停播放，以便播放器专注于解码静态帧
                if (wasPlayingBeforeScrub) {
                    player.pause()
                }
                // 切换到精确帧模式！这是实现逐帧查看的核心
                player.setSeekParameters(SeekParameters.EXACT)
            }

            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return

                val targetMs = progress.toLong()
                onExactTimeUpdate(formatExactTime(targetMs), targetMs)

                // 节流调度：如果距离上次 seek 超过 40ms，立即执行；否则延迟合并执行
                val now = System.currentTimeMillis()
                mainHandler.removeCallbacks(pendingSeekRunnable)
                if (now - lastSeekTimestamp >= SEEK_THROTTLE_MS) {
                    performExactSeek(targetMs)
                } else {
                    mainHandler.postDelayed(pendingSeekRunnable, SEEK_THROTTLE_MS)
                }
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                isScrubbing = false
                mainHandler.removeCallbacks(pendingSeekRunnable)

                // 松手时，确保精准停留在最后一刻手指所在的位置
                performExactSeek(sb.progress.toLong())

                // 恢复默认 Seek 参数（保证后续正常播放或快进快退时的性能）
                player.setSeekParameters(SeekParameters.DEFAULT)

                // 如果拖动前正在播放，松手后恢复播放
                if (wasPlayingBeforeScrub) {
                    player.play()
                }
            }
        })
    }

    /**
     * 执行精确跳转
     */
    private fun performExactSeek(positionMs: Long) {
        lastSeekTimestamp = System.currentTimeMillis()
        val safePosition = positionMs.coerceIn(0L, player.duration.coerceAtLeast(0L))
        player.seekTo(safePosition)
    }

    /**
     * 供外部“下一帧”按钮调用
     */
    fun stepForwardOneFrame() {
        player.pause()
        player.setSeekParameters(SeekParameters.EXACT)
        val nextPos = (player.currentPosition + frameDurationMs)
            .coerceAtMost(player.duration.coerceAtLeast(0L))
        player.seekTo(nextPos)
        seekBar.progress = nextPos.toInt()
        onExactTimeUpdate(formatExactTime(nextPos), nextPos)
    }

    /**
     * 供外部“上一帧”按钮调用
     */
    fun stepBackwardOneFrame() {
        player.pause()
        player.setSeekParameters(SeekParameters.EXACT)
        val prevPos = (player.currentPosition - frameDurationMs).coerceAtLeast(0L)
        player.seekTo(prevPos)
        seekBar.progress = prevPos.toInt()
        onExactTimeUpdate(formatExactTime(prevPos), prevPos)
    }

    /**
     * 格式化时间为 分:秒.毫秒 (例如 01:23.456)
     */
    private fun formatExactTime(ms: Long): String {
        val totalSeconds = ms / 1000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        val millis = ms % 1000
        return String.format(Locale.getDefault(), "%02d:%02d.%03d", minutes, seconds, millis)
    }

    fun release() {
        mainHandler.removeCallbacks(pendingSeekRunnable)
    }
}
