package org.grakovne.lissen.playback.service

import android.content.Intent
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.grakovne.lissen.channel.audiobookshelf.common.api.RequestHeadersProvider
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.lib.domain.BookFile
import org.grakovne.lissen.lib.domain.DetailedItem
import org.grakovne.lissen.lib.domain.MediaProgress
import org.grakovne.lissen.lib.domain.SkipTimeConfig
import org.grakovne.lissen.lib.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.LissenSharedPreferences
import org.grakovne.lissen.playback.MediaSessionProvider
import timber.log.Timber
import java.util.logging.Handler
import javax.inject.Inject

@UnstableApi
@AndroidEntryPoint
class PlaybackService : MediaSessionService() {
  @Inject
  lateinit var exoPlayer: ExoPlayer

  @Inject
  lateinit var mediaSessionProvider: MediaSessionProvider

  @Inject
  lateinit var mediaProvider: LissenMediaProvider

  @Inject
  lateinit var playbackSynchronizationService: PlaybackSynchronizationService

  @Inject
  lateinit var sharedPreferences: LissenSharedPreferences

  @Inject
  lateinit var channelProvider: LissenMediaProvider

  @Inject
  lateinit var requestHeadersProvider: RequestHeadersProvider

  @Inject
  lateinit var playbackTimer: PlaybackTimer

  @Inject
  lateinit var mediaCache: Cache

  private var session: MediaSession? = null
  private var currentBookId: String = ""

  private val handler = android.os.Handler(Looper.getMainLooper())
  private var skipCheckRunnable: Runnable? = null

  private val playerServiceScope = MainScope()

  private val playbackListener =
    object : Player.Listener {
      override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_READY) {
          checkAndHandleSkipIntro()
          startSkipChecking()
        }

        if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
          stopSkipChecking()
        }
      }

      override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) {
          checkAndHandleSkipIntro()
          startSkipChecking()
        } else {
          stopSkipChecking()
        }
      }

      override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
      ) {
        // 检查是否需要跳过开头（例如用户拖动进度条回到开头附近）
        if (reason == Player.DISCONTINUITY_REASON_SEEK ||
          reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT ||
          reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
        ) {
          checkAndHandleSkipIntro()
        }
      }

      override fun onMediaItemTransition(
        mediaItem: MediaItem?,
        reason: Int,
      ) {
        // 当切换到新的媒体项目时，检查是否需要跳过开头
        checkAndHandleSkipIntro()
      }
    }

  override fun onCreate() {
    super.onCreate()

    exoPlayer.addListener(playbackListener)
    session = getSession()
  }

  @Suppress("DEPRECATION")
  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    super.onStartCommand(intent, flags, startId)

    when (intent?.action) {
      ACTION_SET_TIMER -> {
        val delay = intent.getDoubleExtra(TIMER_VALUE_EXTRA, 0.0)
        val option = intent.getSerializableExtra(TIMER_OPTION_EXTRA) as? TimerOption

        if (delay > 0 && option != null) {
          setTimer(delay, option)
        }

        return START_NOT_STICKY
      }

      ACTION_CANCEL_TIMER -> {
        cancelTimer()
        return START_NOT_STICKY
      }

      ACTION_PLAY -> {
        playerServiceScope
          .launch {
            exoPlayer.prepare()
            exoPlayer.setPlaybackSpeed(sharedPreferences.getPlaybackSpeed())

            // 检查当前播放的项目，如果有跳过配置则应用
            currentBookId.let { bookId ->
              val config = sharedPreferences.getSkipTimeConfig(bookId)
              if (config.skipIntroSeconds > 0 && exoPlayer.currentPosition < (config.skipIntroSeconds * 1000).toLong()) {
                val startPositionMs = (config.skipIntroSeconds * 1000).toLong()
                exoPlayer.seekTo(startPositionMs)
              }
            }

            exoPlayer.playWhenReady = true
          }
        return START_STICKY
      }

      ACTION_PAUSE -> {
        pause()
        return START_NOT_STICKY
      }

      ACTION_SET_PLAYBACK -> {
        val book = sharedPreferences.getPlayingBook()

        book?.let {
          playerServiceScope
            .launch { preparePlayback(it) }
        }
        return START_NOT_STICKY
      }

      ACTION_SEEK_TO -> {
        val book = sharedPreferences.getPlayingBook()

        val position = intent.getDoubleExtra(POSITION, 0.0)
        book?.let { seek(it.files, position) }
        return START_NOT_STICKY
      }

      else -> {
        return START_NOT_STICKY
      }
    }
  }

  override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = getSession()

  private fun getSession(): MediaSession =
    when (val currentSession = session) {
      null -> mediaSessionProvider.provideMediaSession().also { session = it }
      else -> currentSession
    }

  override fun onDestroy() {
    exoPlayer.removeListener(playbackListener)

    playbackSynchronizationService.cancelSynchronization()
    playerServiceScope.cancel()

    exoPlayer.clearMediaItems()
    exoPlayer.release()

    session?.release()
    session = null

    super.onDestroy()
  }

  @OptIn(UnstableApi::class)
  private suspend fun preparePlayback(book: DetailedItem) {
    exoPlayer.playWhenReady = false
    currentBookId = book.id

    withContext(Dispatchers.IO) {
      val prepareQueue =
        async {
          val sourceFactory =
            LissenDataSourceFactory(
              baseContext = baseContext,
              mediaCache = mediaCache,
              requestHeadersProvider = requestHeadersProvider,
              sharedPreferences = sharedPreferences,
              mediaProvider = mediaProvider,
            )

          val playingQueue =
            book
              .files
              .map { file ->
                val mediaData =
                  MediaMetadata
                    .Builder()
                    .setTitle(file.name)
                    .setArtist(book.title)
                    .setArtworkUri(fetchCover(book))

                val mediaItem =
                  MediaItem
                    .Builder()
                    .setMediaId(file.id)
                    .setUri(apply(book.id, file.id))
                    .setTag(book)
                    .setMediaMetadata(mediaData.build())
                    .build()

                ProgressiveMediaSource
                  .Factory(sourceFactory)
                  .createMediaSource(mediaItem)
              }

          withContext(Dispatchers.Main) {
            exoPlayer.setMediaSources(playingQueue)
            exoPlayer.prepare()

            // 设置播放速度
            exoPlayer.setPlaybackSpeed(sharedPreferences.getPlaybackSpeed())

            val skipConfig = sharedPreferences.getSkipTimeConfig(book.id)
            // 如果有跳过开头的配置，则跳到指定位置
            if (skipConfig.skipIntroSeconds > 0) {
              val startPositionMs = (skipConfig.skipIntroSeconds * 1000).toLong()
              exoPlayer.seekTo(startPositionMs)
            }

            setPlaybackProgress(book.files, book.progress)
          }
        }

      val prepareSession =
        async {
          playbackSynchronizationService.startPlaybackSynchronization(book)
        }

      awaitAll(prepareSession, prepareQueue)

      val intent =
        Intent(PLAYBACK_READY)

      LocalBroadcastManager
        .getInstance(baseContext)
        .sendBroadcast(intent)
    }
  }

  private suspend fun fetchCover(book: DetailedItem) =
    mediaProvider
      .fetchBookCover(
        bookId = book.id,
      ).fold(
        onSuccess = { it.toUri() },
        onFailure = { null },
      )

  private fun setTimer(
    delay: Double,
    option: TimerOption,
  ) {
    playbackTimer.startTimer(delay, option)
    Timber.d("Timer started for ${delay * 1000} ms.")
  }

  private fun cancelTimer() {
    playbackTimer.stopTimer()
    Timber.d("Timer canceled.")
  }

  private fun pause() {
    playerServiceScope
      .launch {
        exoPlayer.playWhenReady = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
  }

  private fun seek(
    items: List<BookFile>,
    position: Double?,
  ) {
    if (items.isEmpty()) {
      Timber.w("Tried to seek position $position in the empty book. Skipping")
      return
    }

    when (position) {
      null -> exoPlayer.seekTo(0, 0)
      else -> {
        val positionMs = (position * 1000).toLong()

        val durationsMs = items.map { (it.duration * 1000).toLong() }
        val cumulativeDurationsMs = durationsMs.runningFold(0L) { acc, duration -> acc + duration }

        val targetChapterIndex = cumulativeDurationsMs.indexOfFirst { it > positionMs }

        when (targetChapterIndex - 1 >= 0) {
          true -> {
            val chapterStartTimeMs = cumulativeDurationsMs[targetChapterIndex - 1]
            val chapterProgressMs = positionMs - chapterStartTimeMs
            exoPlayer.seekTo(targetChapterIndex - 1, chapterProgressMs)
          }

          false -> {
            val lastChapterIndex = items.size - 1
            val lastChapterDurationMs = durationsMs.last()
            exoPlayer.seekTo(lastChapterIndex, lastChapterDurationMs)
          }
        }
      }
    }
  }

  private fun setPlaybackProgress(
    chapters: List<BookFile>,
    progress: MediaProgress?,
  ) = seek(chapters, progress?.currentTime)

  private fun startSkipChecking() {
    stopSkipChecking()

    skipCheckRunnable =
      object : Runnable {
        override fun run() {
          checkAndHandleSkipOutro()

          val duration = exoPlayer.duration
          val currentPosition = exoPlayer.currentPosition

          if (duration != androidx.media3.common.C.TIME_UNSET) {
            val remainingTime = duration - currentPosition
            if (remainingTime > 20 * 1000) {
              handler.postDelayed(this, remainingTime / 2)
            }
          } else {
            handler.postDelayed(this, 1000)
          }
        }
      }
    handler.post(skipCheckRunnable!!)
  }

  private fun stopSkipChecking() {
    skipCheckRunnable?.let {
      handler.removeCallbacks(it)
      skipCheckRunnable = null
    }
  }

  private fun checkAndHandleSkipIntro() {
//    Log.i("checkAndHandleSkipIntro", "checkAndHandleSkipIntro: " + currentBookId + " : " + skipConfig.skipIntroSeconds)
    currentBookId.let { bookId ->
      val currentSkipConfig = sharedPreferences.getSkipTimeConfig(bookId)
      if (currentSkipConfig.skipIntroSeconds > 0) {
        val currentPosition = exoPlayer.currentPosition
        val skipThreshold = (currentSkipConfig.skipIntroSeconds * 1000).toLong()

        // 如果当前位置小于跳过开头的时间，则跳到指定位置
        if (currentPosition < skipThreshold) {
          exoPlayer.seekTo(skipThreshold)
        }
      }
    }
  }

  private fun checkAndHandleSkipOutro() {
    val skipConfig = sharedPreferences.getSkipTimeConfig(currentBookId)
    if (skipConfig.skipOutroSeconds > 0) {
      val duration = exoPlayer.duration
      val currentPosition = exoPlayer.currentPosition

      if (duration != androidx.media3.common.C.TIME_UNSET) {
        val remainingTime = duration - currentPosition
        val skipThreshold = (skipConfig.skipOutroSeconds * 1000).toLong()

        if (remainingTime in 1..skipThreshold) {
          // 到达跳过结尾时间，停止播放并跳到末尾
          exoPlayer.seekTo(exoPlayer.duration)
        }
      }
    }
  }

  companion object {
    const val ACTION_PLAY = "org.grakovne.lissen.player.service.PLAY"
    const val ACTION_PAUSE = "org.grakovne.lissen.player.service.PAUSE"
    const val ACTION_SET_PLAYBACK = "org.grakovne.lissen.player.service.SET_PLAYBACK"
    const val ACTION_SEEK_TO = "org.grakovne.lissen.player.service.ACTION_SEEK_TO"
    const val ACTION_SET_TIMER = "org.grakovne.lissen.player.service.ACTION_SET_TIMER"
    const val ACTION_CANCEL_TIMER = "org.grakovne.lissen.player.service.CANCEL_TIMER"

    const val TIMER_VALUE_EXTRA = "org.grakovne.lissen.player.service.TIMER_VALUE"
    const val TIMER_OPTION_EXTRA = "org.grakovne.lissen.player.service.TIMER_OPTION"
    const val TIMER_EXPIRED = "org.grakovne.lissen.player.service.TIMER_EXPIRED"
    const val TIMER_TICK = "org.grakovne.lissen.player.service.TIMER_TICK"

    const val TIMER_REMAINING = "org.grakovne.lissen.player.service.TIMER_REMAINING"
    const val PLAYBACK_READY = "org.grakovne.lissen.player.service.PLAYBACK_READY"
    const val POSITION = "org.grakovne.lissen.player.service.POSITION"
  }
}
