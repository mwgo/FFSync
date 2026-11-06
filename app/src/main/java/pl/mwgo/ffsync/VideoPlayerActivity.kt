package pl.mwgo.ffsync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import pl.mwgo.ffsync.databinding.ActivityVideoPlayerBinding

/** A film on the phone, played full screen as soon as it opens, from where it was left after a turn. */
class VideoPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVideoPlayerBinding
    private var player: ExoPlayer? = null
    private var position = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVideoPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        position = savedInstanceState?.getLong(STATE_POSITION) ?: 0L
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onStart() {
        super.onStart()
        val uri = intent.data ?: return finish()
        player = ExoPlayer.Builder(this).build().also { player ->
            binding.player.player = player
            player.setMediaItem(MediaItem.fromUri(uri))
            player.seekTo(position)
            player.playWhenReady = true
            player.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    android.util.Log.w(Prefs.TAG, "Playing $uri failed", error)
                    Toast.makeText(this@VideoPlayerActivity, R.string.photos_play_failed, Toast.LENGTH_LONG).show()
                }
            })
            player.prepare()
        }
    }

    override fun onStop() {
        player?.let { position = it.currentPosition }
        player?.release()
        player = null
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_POSITION, player?.currentPosition ?: position)
    }

    companion object {
        private const val STATE_POSITION = "position"

        fun intent(context: Context, uri: Uri): Intent = Intent(context, VideoPlayerActivity::class.java).setData(uri)
    }
}
