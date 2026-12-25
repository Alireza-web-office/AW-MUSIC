package ir.alirezaweb.awmusic

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.media.audiofx.Equalizer
import android.media.audiofx.BassBoost
import android.media.audiofx.Virtualizer
import android.media.PlaybackParams
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.animation.ValueAnimator
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.widget.*
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

data class Track(
    val id: Long, val title: String, val artist: String,
    val uri: Uri, val albumId: Long, val album: String
)

class MainActivity : Activity() {
    private val tracks = mutableListOf<Track>()
    private val recent = mutableListOf<Long>()
    private val favorites = mutableSetOf<Long>()
    private val playlists = linkedMapOf<String, MutableList<Long>>()
    private val playQueue = mutableListOf<Long>()
    private var sortMode = "title"
    private var sleepRunnable: Runnable? = null
    private var player: MediaPlayer? = null
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private val artworkCache = android.util.LruCache<Long, Bitmap>(24)
    // Keep disk/media work off the UI thread and bound artwork concurrency on low-RAM phones.
    private val mediaExecutor = Executors.newSingleThreadExecutor(namedThreadFactory("aw-media"))
    private val artworkExecutor = Executors.newFixedThreadPool(2, namedThreadFactory("aw-art"))
    private var playbackSpeed = 1.0f
    private var playerPrepared = false
    private val lyricsByTrack = mutableMapOf<Long, String>()
    private var current = -1
    private var shuffle = false
    private var lastShuffleTrackId: Long? = null
    // 0 = off, 1 = repeat all, 2 = repeat one
    private var repeatMode = 0
    private var filterMode = "all"
    private var screen = "library"
    private lateinit var root: FrameLayout
    private lateinit var page: LinearLayout
    private lateinit var list: ListView
    private lateinit var searchBox: EditText
    private lateinit var countText: TextView
    private lateinit var miniTitle: TextView
    private lateinit var miniArtist: TextView
    private lateinit var miniPlay: TextView
    private lateinit var seek: SeekBar
    private lateinit var timeText: TextView
    private lateinit var detailTitle: TextView
    private lateinit var detailArtist: TextView
    private lateinit var detailArt: ImageView
    private lateinit var detailPlay: TextView
    private lateinit var favoriteButton: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val rgbAnimators = mutableSetOf<ValueAnimator>()
    private val prefs by lazy { getSharedPreferences("aw_music_final", Context.MODE_PRIVATE) }
    private val cyan = Color.rgb(0, 225, 255)
    private val pink = Color.rgb(255, 45, 205)
    private val bg = Color.rgb(7, 9, 20)
    private val panel = Color.rgb(17, 23, 40)

    private fun namedThreadFactory(prefix: String) = ThreadFactory { runnable ->
        Thread(runnable, "$prefix-${System.nanoTime()}").apply { isDaemon = true }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        playbackSpeed = prefs.getFloat("playback_speed", 1.0f)
        shuffle = prefs.getBoolean("shuffle", false)
        repeatMode = prefs.getInt("repeat_mode", 0).coerceIn(0, 2)
        sortMode = prefs.getString("sort_mode", "title") ?: "title"
        favorites.addAll(prefs.getStringSet("favorites", emptySet())!!.mapNotNull { it.toLongOrNull() })
        // Lyrics are loaded lazily when a track is opened.
        recent.addAll(prefs.getString("recent", "")!!.split(",").mapNotNull { it.toLongOrNull() })
        prefs.getString("playlists", "")!!.split("\n").filter { it.contains("::") }.forEach { row ->
            val parts = row.split("::", limit = 2)
            if (parts.size == 2) playlists[parts[0]] = parts[1].split(",").mapNotNull { it.toLongOrNull() }.toMutableList()
        }
        playQueue.addAll(prefs.getString("queue", "")!!.split(",").mapNotNull { it.toLongOrNull() })
        buildShell()
        registerReceiver(noisyReceiver, android.content.IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        PlaybackService.onAction = { action ->
            when (action) {
                "play" -> startPlayback()
                "pause" -> pausePlayback()
                "next" -> nextTrack()
                "previous" -> previousTrack()
            }
        }
        showLibrary()
        showSplash()
        startTicker()
        requestAudioPermission()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun shape(color: Int, radius: Int, stroke: Int = Color.TRANSPARENT) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
        }

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun actionButton(value: String, action: () -> Unit, accent: Int = cyan) =
        TextView(this).apply {
            text = value
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            minWidth = dp(48)
            minHeight = dp(46)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = shape(Color.rgb(25, 32, 52), 15, accent)
            isFocusable = true
            setOnClickListener { action() }
        }

    private fun animateRgb(view: TextView) {
        val animator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 4200L
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { value ->
                val hue = (value.animatedValue as Float)
                view.setTextColor(Color.HSVToColor(floatArrayOf(hue, 0.82f, 1f)))
                view.setShadowLayer(dp(13).toFloat(), 0f, 0f, Color.HSVToColor(floatArrayOf(hue, 0.9f, 1f)))
            }
        }
        view.tag = animator
        rgbAnimators.add(animator)
        animator.start()
    }

    private fun glassPanel(radius: Int = 20, accent: Int = cyan) =
        shape(Color.argb(190, 20, 28, 48), radius, accent)

    private fun params(width: Int = -1, height: Int = -2, bottom: Int = 0) =
        LinearLayout.LayoutParams(width, height).apply { if (bottom > 0) bottomMargin = dp(bottom) }

    private fun buildShell() {
        root = FrameLayout(this).apply { setBackgroundColor(bg); fitsSystemWindows = true }
        page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        root.addView(page, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        window.statusBarColor = bg
        window.navigationBarColor = bg
    }

    private fun showSplash() {
        val splash = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(bg)
            alpha = 1f
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.aw_music_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "AW MUSIC V6"
        }
        splash.addView(logo, params(dp(280), dp(280)))
        splash.addView(label("ALIREZA WEB  •  NEON AUDIO", 10f, pink).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
            letterSpacing = .12f
        })
        root.addView(splash, FrameLayout.LayoutParams(-1, -1))
        splash.scaleX = .94f
        splash.scaleY = .94f
        splash.animate().scaleX(1f).scaleY(1f).setDuration(650).setInterpolator(DecelerateInterpolator()).start()
        splash.animate().alpha(0f).setStartDelay(1450).setDuration(450).withEndAction {
            root.removeView(splash)
        }.start()
    }

    private fun requestAudioPermission() {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission), 10)
        } else loadTracks()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 10 && results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED) loadTracks()
        else toast("برای نمایش موسیقی‌ها، اجازه دسترسی به فایل‌های صوتی لازم است.")
    }

    private fun loadTracks() {
        if (!::countText.isInitialized) return
        countText.text = "در حال اسکن موسیقی‌ها…"
        mediaExecutor.execute {
            val loaded = mutableListOf<Track>()
            var failed = false
            val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(
                MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM_ID,
                MediaStore.Audio.Media.ALBUM
            )
            try {
                contentResolver.query(
                    collection, projection, "${MediaStore.Audio.Media.IS_MUSIC} != 0",
                    null, "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
                )?.use { c ->
                    val id = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                    val title = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                    val artist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                    val albumId = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                    val album = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                    while (c.moveToNext()) {
                        loaded.add(
                            Track(
                                c.getLong(id), c.getString(title) ?: "بدون عنوان",
                                c.getString(artist)?.takeUnless { it == "<unknown>" } ?: "خواننده ناشناس",
                                ContentUris.withAppendedId(collection, c.getLong(id)),
                                c.getLong(albumId), c.getString(album) ?: ""
                            )
                        )
                    }
                }
            } catch (_: Exception) {
                failed = true
            }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                tracks.clear()
                tracks.addAll(loaded)
                if (failed) toast("خواندن بخشی از کتابخانه موسیقی ممکن نشد.")
                renderTracks(if (::searchBox.isInitialized) searchBox.text.toString() else "")
            }
        }
    }

    private fun clearPage() {
        rgbAnimators.forEach { it.cancel() }
        rgbAnimators.clear()
        page.removeAllViews()
    }

    private fun header(title: String, back: Boolean = false) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (back) row.addView(actionButton("‹", { showLibrary() }, pink), params(dp(48), dp(46)))
        val titleView = label(title, 22f, Color.WHITE, true)
        row.addView(titleView, LinearLayout.LayoutParams(0, dp(54), 1f))
        row.addView(label("AW", 23f, cyan, true).apply {
            gravity = Gravity.CENTER
            animateRgb(this)
        }, params(dp(58), dp(48)))
        page.addView(row, params(bottom = 8))
    }

    private fun showLibrary() {
        screen = "library"
        clearPage()
        header("کتابخانه موسیقی")
        page.addView(actionButton("✦  درباره من  •  ALIREZA WEB", { showAbout() }, pink).apply {
            textSize = 14f
            background = glassPanel(16, pink)
        }, params(-1, dp(46), 10))
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(17), dp(16), dp(17), dp(16))
            background = glassPanel(20, cyan)
            elevation = dp(5).toFloat()
        }
        brand.addView(label("موسیقی خودت؛ با امضای AW", 17f, Color.WHITE, true))
        brand.addView(label("یک تجربه نئونی برای مجموعه موسیقی گوشی تو", 11f, Color.LTGRAY).apply {
            setPadding(0, dp(7), 0, 0)
        })
        page.addView(brand, params(bottom = 14))

        searchBox = EditText(this).apply {
            hint = "جست‌وجوی آهنگ، خواننده یا آلبوم"
            setSingleLine(true)
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            background = shape(Color.rgb(18, 24, 40), 14, Color.rgb(115, 65, 175))
            setPadding(dp(14), 0, dp(14), 0)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { renderTracks(s?.toString().orEmpty()) }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        page.addView(searchBox, params(-1, dp(48), 10))

        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        listOf("all" to "همه آهنگ‌ها", "favorites" to "علاقه‌مندی‌ها", "recent" to "اخیر").forEach { (key, title) ->
            val tab = actionButton(title, {
                filterMode = key
                renderTracks(searchBox.text.toString())
            }, if (filterMode == key) cyan else Color.DKGRAY).apply { textSize = 12f }
            tabs.addView(tab, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                marginEnd = dp(5)
            })
        }
        page.addView(tabs, params(bottom = 8))
        val toolsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        toolsRow.addView(actionButton("▶ صف پخش", { showQueue() }), LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(5) })
        toolsRow.addView(actionButton("♫ پلی‌لیست‌ها", { showPlaylists() }, pink), LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(5) })
        toolsRow.addView(actionButton("مرتب‌سازی", { chooseSort() }, Color.rgb(120, 90, 190)), LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(5) })
        page.addView(toolsRow, params(bottom = 8))
        val listHeading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        listHeading.addView(label("آهنگ‌ها", 16f, Color.WHITE, true), LinearLayout.LayoutParams(0, dp(42), 1f))
        countText = label("۰", 11f, cyan)
        listHeading.addView(countText)
        page.addView(listHeading)
        list = ListView(this).apply {
            divider = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            dividerHeight = dp(10)
        }
        page.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        buildMiniPlayer()
        renderTracks()
    }

    private fun renderTracks(query: String = "") {
        if (!::list.isInitialized || screen != "library") return
        val scrollState = list.onSaveInstanceState()
        val filtered = tracks.filter { track ->
            val match = track.title.contains(query, true) ||
                track.artist.contains(query, true) || track.album.contains(query, true)
            match && when (filterMode) {
                "favorites" -> favorites.contains(track.id)
                "recent" -> recent.contains(track.id)
                else -> true
            }
        }.let { items ->
            when (filterMode) {
                "recent" -> items.sortedBy { recent.indexOf(it.id) }
                else -> when (sortMode) {
                    "artist" -> items.sortedBy { it.artist.lowercase(Locale.ROOT) }
                    "album" -> items.sortedBy { it.album.lowercase(Locale.ROOT) }
                    "newest" -> items.sortedByDescending { it.id }
                    else -> items.sortedBy { it.title.lowercase(Locale.ROOT) }
                }
            }
        }
        countText.text = "${filtered.size} آهنگ"
        list.adapter = object : BaseAdapter() {
            override fun getCount() = maxOf(filtered.size, 1)
            override fun getItem(position: Int): Any = position
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                if (filtered.isEmpty()) label(
                    if (tracks.isEmpty()) "هنوز آهنگی پیدا نشده؛ فایل صوتی روی گوشی داشته باش."
                    else "در این بخش آهنگی وجود ندارد.", 12f, Color.LTGRAY
                ).apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(28), dp(8), dp(28)) }
                else trackCard(filtered[position])
        }
        list.onRestoreInstanceState(scrollState)
    }

    private fun trackCard(track: Track): View {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(9), dp(10), dp(9))
                background = glassPanel(18, if (track.id == currentId()) pink else Color.rgb(0, 190, 220))
                elevation = dp(5).toFloat()
            }
            val art = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = shape(Color.rgb(27, 35, 55), 14)
                setImageResource(android.R.drawable.ic_media_play)
                tag = track.id
                loadArtworkAsync(this, track)
                setOnClickListener { playTrack(track, true) }
            }
            card.addView(art, params(dp(58), dp(58)))
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), 0, dp(5), 0)
                setOnClickListener { playTrack(track, true) }
            }
            info.addView(label(track.title, 13f, Color.WHITE, true).apply { maxLines = 1 })
            info.addView(label(track.artist, 10f, Color.LTGRAY).apply { maxLines = 1; setPadding(0, dp(3), 0, 0) })
            if (track.album.isNotBlank()) info.addView(label(track.album, 9f, cyan).apply { maxLines = 1 })
            card.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            card.addView(actionButton(if (favorites.contains(track.id)) "♥" else "♡", {
                toggleFavorite(track)
            }, pink).apply { textSize = 20f; minWidth = dp(44); minHeight = dp(44) }, params(dp(46), dp(46)))
            card.addView(actionButton("⋮", { showTrackActions(track) }, cyan).apply { minWidth = dp(40) }, params(dp(42), dp(46)))
            card.setOnClickListener { playTrack(track, true) }
            return card
    }

    private fun currentId(): Long? = if (current in tracks.indices) tracks[current].id else null

    private fun loadArtworkAsync(target: ImageView, track: Track) {
        artworkCache.get(track.id)?.let {
            target.setImageBitmap(it)
            return
        }
        artworkExecutor.execute {
            val bitmap = loadArtwork(track)
            handler.post {
                if (!isFinishing && !isDestroyed && target.tag == track.id && bitmap != null) {
                    target.setImageBitmap(bitmap)
                }
            }
        }
    }

    private fun loadArtwork(track: Track): Bitmap? {
        artworkCache.get(track.id)?.let { return it }
        return try {
            val albumUri = Uri.parse("content://media/external/audio/albumart/${track.albumId}")
            contentResolver.openInputStream(albumUri)?.use {
                val options = BitmapFactory.Options().apply { inSampleSize = 2 }
                BitmapFactory.decodeStream(it, null, options)
            }?.also { artworkCache.put(track.id, it) }
        } catch (_: Exception) { null }
    }

    private fun buildMiniPlayer() {
        val mini = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = shape(panel, 18, pink)
        }
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setOnClickListener { if (current in tracks.indices) showPlayer() }
        }
        miniTitle = label("آهنگی انتخاب نشده", 12f, Color.WHITE, true)
        miniArtist = label("ALIREZA WEB", 10f, Color.LTGRAY)
        info.addView(miniTitle)
        info.addView(miniArtist)
        mini.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
        mini.addView(actionButton("⏮", { previousTrack() }), params(dp(46), dp(44)))
        mini.addView(actionButton("▶", { togglePlay() }).also { miniPlay = it }, params(dp(48), dp(44)))
        mini.addView(actionButton("⏭", { nextTrack() }), params(dp(46), dp(44)))
        page.addView(mini, params(-1, -2, 5))
    }

    private fun showPlayer() {
        if (current !in tracks.indices) {
            toast("اول یک آهنگ انتخاب کن.")
            return
        }
        screen = "player"
        clearPage()
        header("در حال پخش", true)
        val track = tracks[current]
        page.addView(label("AW", 30f, cyan, true).apply {
            gravity = Gravity.CENTER
            animateRgb(this)
        }, params(-1, dp(42), 4))
        page.addView(label("در حال پخش  •  NEON PULSE", 11f, Color.LTGRAY, true).apply {
            gravity = Gravity.CENTER
            letterSpacing = .08f
        }, params(-1, dp(25), 5))
        detailArt = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = glassPanel(24, cyan)
            setImageResource(android.R.drawable.ic_media_play)
            tag = track.id
            loadArtworkAsync(this, track)
            elevation = dp(8).toFloat()
        }
        page.addView(detailArt, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            setMargins(dp(22), dp(8), dp(22), dp(12))
        })
        detailTitle = label(track.title, 20f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            maxLines = 2
        }
        detailArtist = label(track.artist, 13f, Color.LTGRAY).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(7), 0, dp(14))
        }
        page.addView(detailTitle)
        page.addView(detailArtist)
        seek = SeekBar(this).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(cyan)
            thumbTintList = android.content.res.ColorStateList.valueOf(pink)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, from: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {
                    player?.let { p -> if (playerPrepared && p.duration > 0) p.seekTo(p.duration * seek.progress / 1000) }
                }
            })
        }
        page.addView(seek, params(-1, dp(42)))
        timeText = label("00:00  /  00:00", 11f, Color.LTGRAY).apply { gravity = Gravity.CENTER }
        page.addView(timeText, params(bottom = 12))
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        controls.addView(actionButton("⤨", { toggleShuffle() }, if (shuffle) cyan else Color.DKGRAY), params(dp(52), dp(50)))
        controls.addView(actionButton("⏮", { previousTrack() }, pink), LinearLayout.LayoutParams(dp(58), dp(54)).apply { marginStart = dp(8) })
        detailPlay = actionButton(if (player?.isPlaying == true) "Ⅱ" else "▶", { togglePlay() }).apply { textSize = 22f }
        controls.addView(detailPlay, LinearLayout.LayoutParams(dp(68), dp(62)).apply { marginStart = dp(8) })
        controls.addView(actionButton("⏭", { nextTrack() }, pink), LinearLayout.LayoutParams(dp(58), dp(54)).apply { marginStart = dp(8) })
        controls.addView(actionButton(repeatIcon(), { cycleRepeat() }, if (repeatMode == 0) Color.DKGRAY else cyan), LinearLayout.LayoutParams(dp(52), dp(50)).apply { marginStart = dp(8) })
        page.addView(controls, params(bottom = 14))
        favoriteButton = actionButton(favoriteText(track), { toggleFavorite(track) }, pink).apply { textSize = 14f }
        page.addView(favoriteButton, params(-1, dp(48), 8))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(actionButton("افزودن به پلی‌لیست", { addTrackToPlaylist(track) }, pink), LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(4) })
        actions.addView(actionButton("افزودن به صف", { enqueue(track) }), LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(4) })
        page.addView(actions, params(-1, -2, 6))
        val actions2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions2.addView(actionButton("اشتراک‌گذاری", { shareTrack(track) }, Color.rgb(110, 70, 180)), LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        actions2.addView(actionButton("تایمر خواب", { chooseSleepTimer() }, Color.rgb(110, 70, 180)), LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(4) })
        page.addView(actions2, params(-1, -2, 6))
        val audioTools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        audioTools.addView(actionButton("اکولایزر و باس", { showAudioEffects() }, cyan), LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        audioTools.addView(actionButton("سرعت پخش", { choosePlaybackSpeed() }, pink), LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(4) })
        page.addView(audioTools, params(-1, -2, 6))
        page.addView(actionButton("صف پخش را مدیریت کن", { showQueue() }), params(-1, dp(44), 6))
        val metaActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        metaActions.addView(actionButton("اطلاعات آهنگ", { showTrackInfo(track) }, Color.rgb(110, 70, 180)), LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
        metaActions.addView(actionButton("متن آهنگ / LRC", { chooseLyrics(track) }, pink), LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(4) })
        page.addView(metaActions, params(-1, -2, 6))
        page.addView(actionButton("درباره سازنده  •  ALIREZA WEB", { showAbout() }, Color.rgb(110, 70, 180)), params(-1, dp(46), 4))
        updatePlayerLabels()
    }

    private fun favoriteText(track: Track) =
        if (favorites.contains(track.id)) "♥  حذف از علاقه‌مندی‌ها" else "♡  افزودن به علاقه‌مندی‌ها"

    private fun toggleFavorite(track: Track) {
        if (!favorites.add(track.id)) favorites.remove(track.id)
        saveLibrary()
        if (screen == "player" && currentId() == track.id && ::favoriteButton.isInitialized) {
            favoriteButton.text = favoriteText(track)
        }
        if (screen == "library") renderTracks(searchBox.text.toString())
        toast(if (favorites.contains(track.id)) "به علاقه‌مندی‌ها اضافه شد." else "از علاقه‌مندی‌ها حذف شد.")
    }

    private fun toggleShuffle() {
        shuffle = !shuffle
        prefs.edit().putBoolean("shuffle", shuffle).apply()
        toast(if (shuffle) "پخش تصادفی روشن شد" else "پخش تصادفی خاموش شد")
        if (screen == "player") showPlayer()
    }

    private fun repeatIcon() = when (repeatMode) { 1 -> "🔁"; 2 -> "🔂"; else -> "↻" }

    private fun cycleRepeat() {
        repeatMode = (repeatMode + 1) % 3
        prefs.edit().putInt("repeat_mode", repeatMode).apply()
        toast(when (repeatMode) {
            1 -> "تکرار همه آهنگ‌ها"
            2 -> "تکرار همین آهنگ"
            else -> "تکرار خاموش"
        })
        if (screen == "player") showPlayer()
    }

    private fun releaseAudioEffects() {
        try { equalizer?.release() } catch (_: Exception) {}
        try { bassBoost?.release() } catch (_: Exception) {}
        try { virtualizer?.release() } catch (_: Exception) {}
        equalizer = null; bassBoost = null; virtualizer = null
    }

    private fun attachAudioEffects(sessionId: Int) {
        releaseAudioEffects()
        try { equalizer = Equalizer(0, sessionId).apply {
            for (i in 0 until numberOfBands) {
                if (prefs.contains("eq_band_$i")) setBandLevel(i.toShort(), prefs.getInt("eq_band_$i", 0).toShort())
            }
            enabled = prefs.getBoolean("eq_on", false)
        } } catch (_: Exception) {}
        try { bassBoost = BassBoost(0, sessionId).apply { setStrength(500.toShort()); enabled = prefs.getBoolean("bass_on", false) } } catch (_: Exception) {}
        try { virtualizer = Virtualizer(0, sessionId).apply { setStrength(350.toShort()); enabled = prefs.getBoolean("virtual_on", false) } } catch (_: Exception) {}
    }

    private fun playTrack(track: Track, openDetails: Boolean = false) {
        try {
            player?.setOnPreparedListener(null)
            player?.release()
            playerPrepared = false
            current = tracks.indexOf(track)
            if (shuffle) lastShuffleTrackId = track.id
            val newPlayer = MediaPlayer()
            player = newPlayer
            newPlayer.setWakeMode(applicationContext, android.os.PowerManager.PARTIAL_WAKE_LOCK)
            newPlayer.setDataSource(this, track.uri)
            newPlayer.setOnPreparedListener { mp ->
                if (player !== mp || isFinishing || isDestroyed) {
                    try { mp.release() } catch (_: Exception) {}
                    return@setOnPreparedListener
                }
                try {
                    playerPrepared = true
                    attachAudioEffects(mp.audioSessionId)
                    startPlayback()
                    updatePlayerLabels()
                    if (openDetails) showPlayer()
                } catch (_: Exception) { toast("شروع پخش ممکن نشد.") }
            }
            newPlayer.setOnCompletionListener { completed ->
                if (player !== completed) return@setOnCompletionListener
                playerPrepared = false
                when (repeatMode) {
                    2 -> playTrack(track, screen == "player")
                    else -> nextTrack()
                }
            }
            newPlayer.setOnErrorListener { failedPlayer, _, _ ->
                if (player === failedPlayer) {
                    playerPrepared = false
                    try { failedPlayer.reset(); failedPlayer.release() } catch (_: Exception) {}
                    player = null
                    handler.post { if (!isFinishing && !isDestroyed) toast("خطا در خواندن فایل صوتی.") }
                }
                true
            }
            newPlayer.prepareAsync()
            recent.remove(track.id)
            recent.add(0, track.id)
            if (recent.size > 100) recent.removeAt(recent.lastIndex)
            saveLibrary()
            updatePlayerLabels()
            if (!openDetails && screen == "library") renderTracks(searchBox.text.toString())
        } catch (_: Exception) {
            playerPrepared = false
            try { player?.release() } catch (_: Exception) {}
            player = null
            toast("پخش این فایل ممکن نیست.")
        }
    }

    private fun updatePlayerLabels() {
        if (current !in tracks.indices) return
        val track = tracks[current]
        if (playerPrepared) updateNotification(track)
        if (::miniTitle.isInitialized) {
            miniTitle.text = track.title
            miniArtist.text = track.artist
            miniPlay.text = if (isPlayerPlaying()) "Ⅱ" else "▶"
        }
        if (screen == "player" && ::detailTitle.isInitialized) {
            detailTitle.text = track.title
            detailArtist.text = track.artist
            detailPlay.text = if (isPlayerPlaying()) "Ⅱ" else "▶"
        }
    }

    private fun isPlayerPlaying(): Boolean = try { playerPrepared && player?.isPlaying == true } catch (_: Exception) { false }

    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager }
    private var resumeOnFocus = false
    private var lastNotice = ""
    private val focusListener = android.media.AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            android.media.AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocus) startPlayback()
            android.media.AudioManager.AUDIOFOCUS_LOSS -> pausePlayback()
            else -> { val was = isPlayerPlaying() || resumeOnFocus; pausePlayback(); resumeOnFocus = was }
        }
    }
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: android.content.Intent?) { pausePlayback() }
    }

    @Suppress("DEPRECATION")
    private fun startPlayback() {
        val p = player ?: return
        if (!playerPrepared) return
        if (audioManager.requestAudioFocus(focusListener, android.media.AudioManager.STREAM_MUSIC,
                android.media.AudioManager.AUDIOFOCUS_GAIN) != android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        resumeOnFocus = false
        try {
            if (Build.VERSION.SDK_INT >= 23) p.playbackParams = PlaybackParams().setSpeed(playbackSpeed)
            p.start()
        } catch (_: Exception) { toast("پخش‌کننده آماده نیست.") }
        updatePlayerLabels()
    }

    private fun pausePlayback() {
        resumeOnFocus = false
        if (isPlayerPlaying()) player?.pause()
        updatePlayerLabels()
    }

    private fun updateNotification(track: Track) {
        val playing = isPlayerPlaying()
        val notice = "${track.id}:$playing"
        if (notice == lastNotice) return
        val intent = android.content.Intent(this, PlaybackService::class.java)
            .putExtra("title", track.title).putExtra("artist", track.artist).putExtra("playing", playing)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
            lastNotice = notice
        } catch (_: Exception) {}
    }

    private fun togglePlay() {
        val p = player
        if (p == null) {
            if (tracks.isNotEmpty()) playTrack(tracks.first(), screen == "player")
            else toast("موسیقی‌ای برای پخش پیدا نشد.")
            return
        }
        if (!playerPrepared) { toast("آهنگ در حال آماده‌سازی است."); return }
        try {
            if (p.isPlaying) pausePlayback() else startPlayback()
            updatePlayerLabels()
        } catch (_: Exception) { toast("پخش‌کننده آماده نیست.") }
    }

    private fun playbackOrder(): List<Track> {
        return when (sortMode) {
            "artist" -> tracks.sortedBy { it.artist.lowercase(Locale.ROOT) }
            "album" -> tracks.sortedBy { it.album.lowercase(Locale.ROOT) }
            "newest" -> tracks.sortedByDescending { it.id }
            else -> tracks.sortedBy { it.title.lowercase(Locale.ROOT) }
        }
    }

    private fun nextTrack() {
        if (tracks.isEmpty()) return
        val queued = playQueue.mapNotNull { id -> tracks.find { it.id == id } }
        val currentTrackId = currentId()
        val queueIndex = queued.indexOfFirst { it.id == currentTrackId }
        if (queued.isNotEmpty() && queueIndex >= 0 && queueIndex + 1 < queued.size) {
            playTrack(queued[queueIndex + 1], screen == "player"); return
        }
        if (queued.isNotEmpty() && queueIndex < 0) {
            playTrack(queued.first(), screen == "player"); return
        }
        val ordered = playbackOrder()
        val index = ordered.indexOfFirst { it.id == currentTrackId }
        val next = when {
            shuffle && ordered.size > 1 -> ordered.filter { it.id != currentTrackId && it.id != lastShuffleTrackId }.ifEmpty { ordered.filter { it.id != currentTrackId } }.random().also { lastShuffleTrackId = it.id }
            index >= 0 && index + 1 < ordered.size -> ordered[index + 1]
            repeatMode == 1 -> ordered.firstOrNull()
            else -> null
        }
        if (next != null) playTrack(next, screen == "player")
        else { pausePlayback() }
    }

    private fun previousTrack() {
        if (tracks.isEmpty()) return
        val p = player
        if (p != null && playerPrepared && p.currentPosition > 3000) { p.seekTo(0); return }
        val queued = playQueue.mapNotNull { id -> tracks.find { it.id == id } }
        val queueIndex = queued.indexOfFirst { it.id == currentId() }
        if (queueIndex > 0) { playTrack(queued[queueIndex - 1], screen == "player"); return }
        val ordered = playbackOrder()
        val index = ordered.indexOfFirst { it.id == currentId() }
        val previous = when {
            index > 0 -> ordered[index - 1]
            repeatMode == 1 -> ordered.lastOrNull()
            else -> ordered.firstOrNull()
        }
        previous?.let { playTrack(it, screen == "player") }
    }

    private fun saveLibrary() {
        val playlistData = playlists.entries.joinToString("\n") { (name, ids) -> "$name::${ids.joinToString(",")}" }
        prefs.edit()
            .putStringSet("favorites", favorites.map { it.toString() }.toSet())
            .putString("recent", recent.joinToString(","))
            .putString("playlists", playlistData)
            .putString("queue", playQueue.joinToString(","))
            .apply()
    }

    private fun chooseSort() {
        val options = arrayOf("نام آهنگ", "خواننده", "آلبوم", "جدیدترین")
        android.app.AlertDialog.Builder(this).setTitle("مرتب‌سازی آهنگ‌ها").setItems(options) { _, which ->
            sortMode = listOf("title", "artist", "album", "newest")[which]
            prefs.edit().putString("sort_mode", sortMode).apply()
            if (screen == "library") renderTracks(searchBox.text.toString())
            toast("ترتیب نمایش و پخش به‌روزرسانی شد.")
        }.show()
    }

    private fun showTrackActions(track: Track) {
        val options = arrayOf("پخش", "افزودن به صف پخش", "افزودن به پلی‌لیست", "اشتراک‌گذاری", "اطلاعات آهنگ")
        android.app.AlertDialog.Builder(this).setTitle(track.title).setItems(options) { _, which ->
            when (which) {
                0 -> playTrack(track, true)
                1 -> enqueue(track)
                2 -> addTrackToPlaylist(track)
                3 -> shareTrack(track)
                4 -> showTrackInfo(track)
            }
        }.show()
    }

    private val lyricsPickerCode = 71
    private var lyricsTargetTrackId: Long = -1L

    private fun chooseLyrics(track: Track) {
        (lyricsByTrack[track.id] ?: prefs.getString("lyrics_${track.id}", null))?.let {
            lyricsByTrack[track.id] = it
            showLyrics(track, it)
            return
        }
        lyricsTargetTrackId = track.id
        val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(android.content.Intent.CATEGORY_OPENABLE)
            type = "text/*"
        }
        try { startActivityForResult(intent, lyricsPickerCode) }
        catch (_: Exception) { toast("انتخاب فایل متن آهنگ ممکن نیست.") }
    }

    @Deprecated("Deprecated by Android, retained for compatibility with minSdk 23")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == lyricsPickerCode && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            try {
                try { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (text.isBlank()) toast("فایل متن خالی است.") else {
                    lyricsByTrack[lyricsTargetTrackId] = text
                    prefs.edit().putString("lyrics_$lyricsTargetTrackId", text).apply()
                    tracks.find { it.id == lyricsTargetTrackId }?.let { showLyrics(it, text) }
                }
            } catch (_: Exception) { toast("خواندن فایل متن آهنگ ممکن نشد.") }
        }
    }

    private fun showLyrics(track: Track, lyrics: String) {
        val body = TextView(this).apply {
            text = lyrics
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            setLineSpacing(dp(7).toFloat(), 1f)
            gravity = Gravity.CENTER
        }
        val scroll = ScrollView(this).apply { addView(body) }
        android.app.AlertDialog.Builder(this).setTitle("متن آهنگ • ${track.title}")
            .setView(scroll).setPositiveButton("بستن", null)
            .setNeutralButton("انتخاب فایل دیگر") { _, _ -> chooseLyrics(track) }.show()
    }

    private fun showTrackInfo(track: Track) {
        toast("در حال خواندن مشخصات آهنگ…")
        mediaExecutor.execute {
            val details = try {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(this, track.uri)
                    val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.toInt() ?: 0
                    val mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE) ?: "نامشخص"
                    val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()?.let { "${it / 1000} kbps" } ?: "نامشخص"
                    val year = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR) ?: "نامشخص"
                    "مدت: ${if (duration > 0) fmt(duration) else "نامشخص"}\nفرمت: $mime\nبیت‌ریت: $bitrate\nسال: $year"
                } finally { retriever.release() }
            } catch (_: Exception) { "مشخصات فنی در دسترس نیست." }
            handler.post {
                if (isFinishing || isDestroyed) return@post
                android.app.AlertDialog.Builder(this).setTitle("اطلاعات آهنگ").setMessage(
                    "نام: ${track.title}\nخواننده: ${track.artist}\nآلبوم: ${track.album.ifBlank { "نامشخص" }}\n$details\nشناسه فایل: ${track.id}"
                ).setPositiveButton("باشه", null).show()
            }
        }
    }

    private fun choosePlaybackSpeed() {
        val values = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        val labels = values.map { "${it}×" }.toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("سرعت پخش").setSingleChoiceItems(labels, (values.indices.firstOrNull { values[it] == playbackSpeed } ?: 2)) { dialog, which ->
            playbackSpeed = values[which]
            try {
                if (Build.VERSION.SDK_INT >= 23 && isPlayerPlaying()) player?.playbackParams = PlaybackParams().setSpeed(playbackSpeed)
                prefs.edit().putFloat("playback_speed", playbackSpeed).apply()
                toast("سرعت روی ${playbackSpeed}× تنظیم شد.")
            } catch (_: Exception) { toast("تغییر سرعت در این فایل پشتیبانی نمی‌شود.") }
            dialog.dismiss()
        }.setNegativeButton("بستن", null).show()
    }

    private fun showAudioEffects() {
        val eq = equalizer
        if (eq == null) { toast("ابتدا یک آهنگ پخش کن تا افکت‌های صوتی فعال شوند."); return }
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val enabled = CheckBox(this).apply { text = "فعال‌سازی اکولایزر"; setTextColor(Color.WHITE); isChecked = eq.enabled; setOnCheckedChangeListener { _, checked -> eq.enabled = checked; prefs.edit().putBoolean("eq_on", checked).apply() } }
        panel.addView(enabled)
        val bands = try { eq.numberOfBands.toInt() } catch (_: Exception) { 0 }
        for (band in 0 until bands) {
            val range = eq.bandLevelRange
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val freq = eq.getCenterFreq(band.toShort()) / 1000
            row.addView(label("${freq} kHz", 11f, Color.LTGRAY))
            val bar = SeekBar(this).apply {
                max = (range[1] - range[0]).toInt()
                progress = (eq.getBandLevel(band.toShort()) - range[0]).toInt()
                progressTintList = android.content.res.ColorStateList.valueOf(cyan)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { if (fromUser) try { eq.setBandLevel(band.toShort(), (progress + range[0]).toShort()); prefs.edit().putInt("eq_band_$band", progress + range[0]).apply() } catch (_: Exception) {} }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            row.addView(bar); panel.addView(row)
        }
        val bass = CheckBox(this).apply { text = "Bass Booster"; setTextColor(Color.WHITE); isChecked = bassBoost?.enabled == true; setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("bass_on", checked).apply(); try { bassBoost?.enabled = checked } catch (_: Exception) {} } }
        val virtual = CheckBox(this).apply { text = "Virtualizer"; setTextColor(Color.WHITE); isChecked = virtualizer?.enabled == true; setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("virtual_on", checked).apply(); try { virtualizer?.enabled = checked } catch (_: Exception) {} } }
        panel.addView(bass); panel.addView(virtual)
        panel.background = glassPanel(22, cyan)
        val dialog = android.app.AlertDialog.Builder(this).setTitle("تنظیمات صدا").setView(panel).setPositiveButton("تمام", null).create()
        dialog.setOnShowListener { dialog.window?.setBackgroundDrawableResource(android.R.color.transparent) }
        dialog.show()
    }

    private fun shareTrack(track: Track) {
        try {
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "audio/*"; putExtra(android.content.Intent.EXTRA_STREAM, track.uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(android.content.Intent.createChooser(intent, "اشتراک‌گذاری آهنگ"))
        } catch (_: Exception) { toast("اشتراک‌گذاری این آهنگ ممکن نیست.") }
    }

    private fun enqueue(track: Track) {
        playQueue.add(track.id); saveLibrary(); toast("به صف پخش اضافه شد.")
    }

    private fun showQueue() {
        screen = "queue"; clearPage(); header("صف پخش", true)
        if (tracks.isNotEmpty() && playQueue.retainAll(tracks.map { it.id }.toSet())) saveLibrary()
        val scroll = ScrollView(this); val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val valid = playQueue.mapNotNull { id -> tracks.find { it.id == id } }
        if (valid.isEmpty()) box.addView(label("صف پخش خالی است.", 13f, Color.LTGRAY).apply { gravity = Gravity.CENTER; setPadding(0, dp(30), 0, dp(30)) })
        valid.forEachIndexed { index, track ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = shape(panel, 14, cyan); setPadding(dp(8), dp(6), dp(8), dp(6)) }
            row.addView(label("${index + 1}. ${track.title}\n${track.artist}", 12f, Color.WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(actionButton("↑", { if (index > 0) { val item = playQueue.removeAt(index); playQueue.add(index - 1, item); saveLibrary(); showQueue() } }), params(dp(40), dp(42)))
            row.addView(actionButton("↓", { if (index < playQueue.lastIndex) { val item = playQueue.removeAt(index); playQueue.add(index + 1, item); saveLibrary(); showQueue() } }, pink), params(dp(40), dp(42)))
            row.addView(actionButton("▶", { playTrack(track, true) }), params(dp(42), dp(42)))
            row.addView(actionButton("×", { playQueue.removeAt(index); saveLibrary(); showQueue() }, pink), params(dp(40), dp(42)))
            box.addView(row, params(-1, -2, 7))
        }
        box.addView(actionButton("پاک کردن کل صف", { playQueue.clear(); saveLibrary(); showQueue() }, pink), params(-1, dp(46), 12))
        scroll.addView(box); page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun showPlaylists() {
        screen = "playlists"; clearPage(); header("پلی‌لیست‌های من", true)
        page.addView(actionButton("＋ ساخت پلی‌لیست جدید", { createPlaylist() }, pink), params(-1, dp(48), 10))
        val scroll = ScrollView(this); val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (playlists.isEmpty()) box.addView(label("هنوز پلی‌لیستی نساختی.", 13f, Color.LTGRAY).apply { gravity = Gravity.CENTER; setPadding(0, dp(28), 0, dp(28)) })
        playlists.forEach { (name, ids) ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = shape(panel, 15, cyan); setPadding(dp(10), dp(8), dp(10), dp(8)) }
            row.addView(label("$name\n${ids.size} آهنگ", 13f, Color.WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(actionButton("▶", { playPlaylist(name) }), params(dp(44), dp(42)))
            row.addView(actionButton("⋮", { playlistMenu(name) }, pink), params(dp(44), dp(42)))
            row.setOnClickListener { showPlaylist(name) }; box.addView(row, params(-1, -2, 8))
        }
        scroll.addView(box); page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun createPlaylist() {
        val input = EditText(this).apply { hint = "نام پلی‌لیست"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        android.app.AlertDialog.Builder(this).setTitle("ساخت پلی‌لیست").setView(input)
            .setPositiveButton("ساخت") { _, _ ->
                val name = input.text.toString().replace("::", "-").replace("\n", " ").trim()
                if (name.isNotBlank() && !playlists.containsKey(name)) { playlists[name] = mutableListOf(); saveLibrary(); showPlaylists() }
                else toast("نام خالی یا تکراری است.")
            }.setNegativeButton("لغو", null).show()
    }

    private fun addTrackToPlaylist(track: Track) {
        if (playlists.isEmpty()) { createPlaylist(); toast("ابتدا پلی‌لیست بساز؛ سپس دوباره آهنگ را اضافه کن."); return }
        val names = playlists.keys.toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("افزودن به کدام پلی‌لیست؟").setItems(names) { _, which ->
            val ids = playlists[names[which]]!!; if (!ids.contains(track.id)) ids.add(track.id)
            saveLibrary(); toast("به ${names[which]} اضافه شد.")
        }.show()
    }

    private fun showPlaylist(name: String) {
        screen = "playlist"; clearPage(); header(name, true)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val ids = playlists[name] ?: mutableListOf()
        ids.toList().forEach { id -> tracks.find { it.id == id }?.let { track ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = shape(panel, 14, cyan); setPadding(dp(8), dp(6), dp(8), dp(6)) }
            row.addView(label("${track.title}\n${track.artist}", 12f, Color.WHITE), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(actionButton("▶", { playTrack(track, true) }), params(dp(44), dp(42)))
            row.addView(actionButton("×", { ids.remove(id); saveLibrary(); showPlaylist(name) }, pink), params(dp(42), dp(42)))
            box.addView(row, params(-1, -2, 7))
        } }
        page.addView(actionButton("پخش تصادفی این پلی‌لیست", { playPlaylist(name, true) }), params(-1, dp(46), 8))
        val scroll = ScrollView(this); scroll.addView(box); page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun playPlaylist(name: String, random: Boolean = false) {
        val items = (playlists[name] ?: mutableListOf()).mapNotNull { id -> tracks.find { it.id == id } }
        if (items.isEmpty()) { toast("این پلی‌لیست آهنگی ندارد."); return }
        playQueue.clear(); playQueue.addAll(items.map { it.id }); if (random) playQueue.shuffle(); saveLibrary()
        playTrack(items.firstOrNull { it.id == playQueue.first() } ?: items.first(), true)
    }

    private fun playlistMenu(name: String) {
        val opts = arrayOf("تغییر نام", "حذف پلی‌لیست")
        android.app.AlertDialog.Builder(this).setTitle(name).setItems(opts) { _, which ->
            if (which == 0) {
                val input = EditText(this).apply { setText(name); setTextColor(Color.WHITE) }
                android.app.AlertDialog.Builder(this).setTitle("تغییر نام").setView(input).setPositiveButton("ذخیره") { _, _ ->
                    val newName = input.text.toString().replace("::", "-").replace("\n", " ").trim(); if (newName.isNotBlank() && (newName == name || !playlists.containsKey(newName))) { playlists[newName] = playlists.remove(name) ?: mutableListOf(); saveLibrary(); showPlaylists() }
                }.setNegativeButton("لغو", null).show()
            } else android.app.AlertDialog.Builder(this).setMessage("این پلی‌لیست حذف شود؟").setPositiveButton("حذف") { _, _ -> playlists.remove(name); saveLibrary(); showPlaylists() }.setNegativeButton("لغو", null).show()
        }.show()
    }

    private fun chooseSleepTimer() {
        val options = arrayOf("۵ دقیقه", "۱۰ دقیقه", "۱۵ دقیقه", "۳۰ دقیقه", "۶۰ دقیقه", "لغو تایمر")
        android.app.AlertDialog.Builder(this).setTitle("توقف خودکار پخش").setItems(options) { _, which ->
            sleepRunnable?.let { handler.removeCallbacks(it) }; sleepRunnable = null
            if (which == 5) toast("تایمر لغو شد.") else {
                val minutes = listOf(5, 10, 15, 30, 60)[which]
                sleepRunnable = Runnable { pausePlayback(); toast("تایمر پایان یافت.") }
                handler.postDelayed(sleepRunnable!!, minutes * 60_000L); toast("پخش پس از $minutes دقیقه متوقف می‌شود.")
            }
        }.show()
    }

    private fun showAbout() {
        screen = "about"
        clearPage()
        header("درباره سازنده", true)
        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(18), dp(8), dp(18))
        }
        body.addView(label("AW", 58f, cyan, true).apply {
            gravity = Gravity.CENTER
            animateRgb(this)
        }, params(-1, dp(90)))
        body.addView(label("ALIREZA WEB", 18f, pink, true).apply {
            gravity = Gravity.CENTER
            letterSpacing = .15f
        }, params(bottom = 18))
        val aboutCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = glassPanel(22, cyan)
            elevation = dp(6).toFloat()
        }
        aboutCard.addView(label("درباره سازنده", 17f, Color.WHITE, true))
        aboutCard.addView(label(
            "AW MUSIC محصولی از مجموعه ALIREZA WEB است؛ پروژه‌ای مستقل با تمرکز بر تجربه ساده، مدرن و چشم‌نواز برای شنیدن موسیقی‌های ذخیره‌شده روی دستگاه.",
            13f, Color.LTGRAY
        ).apply { setPadding(0, dp(10), 0, dp(16)); setLineSpacing(dp(4).toFloat(), 1f) })
        aboutCard.addView(label("طراحی و توسعه", 12f, cyan, true))
        aboutCard.addView(label("علیرضا مزارعی", 16f, Color.WHITE, true).apply { setPadding(0, dp(4), 0, dp(14)) })
        aboutCard.addView(label("نسخه برنامه", 11f, cyan, true))
        aboutCard.addView(label("AW MUSIC 6.1 • NEON PULSE", 13f, Color.WHITE).apply { setPadding(0, dp(4), 0, dp(14)) })
        aboutCard.addView(actionButton("وب‌سایت رسمی  •  alireza-mazarei.ir", {
            openExternal("https://alireza-mazarei.ir/")
        }), params(-1, dp(48), 9))
        aboutCard.addView(actionButton("اینستاگرام  •  @alireza_web_office", {
            openExternal("https://www.instagram.com/alireza_web_office/")
        }, pink), params(-1, dp(48)))
        body.addView(aboutCard, params(-1, -2, 18))
        body.addView(label("MADE WITH PASSION  •  ALIREZA WEB", 10f, Color.GRAY).apply { gravity = Gravity.CENTER })
        scroll.addView(body)
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    private fun openExternal(url: String) {
        try {
            startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) { toast("امکان باز کردن پیوند وجود ندارد.") }
    }

    private fun startTicker() {
        handler.post(object : Runnable {
            override fun run() {
                val p = player
                if (p != null) {
                    try {
                        if (screen == "player" && p.duration > 0 && ::seek.isInitialized && ::timeText.isInitialized) {
                            seek.progress = (p.currentPosition * 1000L / p.duration).toInt()
                            timeText.text = "${fmt(p.currentPosition)}  /  ${fmt(p.duration)}"
                        }
                        updatePlayerLabels()
                    } catch (_: Exception) {}
                }
                handler.postDelayed(this, 700)
            }
        })
    }

    private fun fmt(ms: Int) = String.format(Locale.US, "%02d:%02d", ms / 60000, (ms / 1000) % 60)
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    override fun onBackPressed() {
        when (screen) {
            "player", "about", "queue", "playlists" -> showLibrary()
            "playlist" -> showPlaylists()
            else -> moveTaskToBack(true)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        unregisterReceiver(noisyReceiver)
        @Suppress("DEPRECATION") audioManager.abandonAudioFocus(focusListener)
        PlaybackService.onAction = null
        stopService(android.content.Intent(this, PlaybackService::class.java))
        rgbAnimators.forEach { it.cancel() }
        rgbAnimators.clear()
        mediaExecutor.shutdownNow()
        artworkExecutor.shutdownNow()
        player?.release()
        player = null
        playerPrepared = false
        releaseAudioEffects()
        sleepRunnable?.let { handler.removeCallbacks(it) }
        super.onDestroy()
    }
}
