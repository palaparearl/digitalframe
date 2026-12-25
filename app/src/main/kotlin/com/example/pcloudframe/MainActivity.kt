package com.example.pcloudframe

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.MediaItem as PlayerMediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64

private data class MediaItem(
    val fileId: Long,
    val name: String,
    val isVideo: Boolean,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int
)

private data class PrefetchedPhoto(
    val index: Int,
    val bitmap: Bitmap,
    val isPortrait: Boolean
)

private data class DecodedPhoto(
    val bitmap: Bitmap,
    val isPortrait: Boolean
)

private const val PHOTO_DURATION_MS = 12_000L
private const val ERROR_SKIP_DURATION_MS = 5_000L
private const val TIMELINE_UPDATE_INTERVAL_MS = 100L

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val preferences by lazy { getSharedPreferences("frame", MODE_PRIVATE) }
    private var accessToken: String? = null
    private var apiHost = "api.pcloud.com"
    private var startupError: String? = null
    private var items = emptyList<MediaItem>()
    private var currentIndex = 0
    private var slideGeneration = 0
    private var playlistGeneration = 0
    private var slideTimer: Runnable? = null
    private var slideDeadlineMs: Long? = null
    private var pausedPhotoRemainingMs: Long? = null
    private var timelineTimer: Runnable? = null
    private var loadingTimer: Runnable? = null
    private var holdPauseRunnable: Runnable? = null
    private var touchPausedSlideshow = false
    private var slideshowPaused = false
    private var videoPlayer: ExoPlayer? = null
    private var slideshowBackCallback: OnBackInvokedCallback? = null
    private var slideshowActive = false
    private var screenOffReceiverRegistered = false
    private var prefetchedPhoto: PrefetchedPhoto? = null
    private var prefetchingPhotoIndex: Int? = null
    private var displayedPhoto: Bitmap? = null

    private lateinit var screen: FrameLayout
    private lateinit var status: TextView
    private lateinit var timelineBar: View
    private lateinit var pauseIndicator: TextView
    private lateinit var loadingOverlay: LinearLayout
    private lateinit var loadingProgress: ProgressBar
    private lateinit var loadingText: TextView
    private lateinit var folderInput: EditText
    private lateinit var clientIdInput: EditText
    private lateinit var photoView: ImageView
    private lateinit var playerView: PlayerView
    private lateinit var nextButton: Button

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                wakeScreenAndStartSlideshow()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        accessToken = try {
            TokenVault.read(this)
        } catch (error: Exception) {
            startupError = "Could not read the saved pCloud session: ${error.message}"
            null
        }
        apiHost = preferences.getString("apiHost", apiHost) ?: apiHost
        showSettings()
        handleOAuthReturn(intent?.data)
        registerScreenOffReceiver()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showSettings()
        handleOAuthReturn(intent.data)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPendingHoldPause()
                if (slideshowActive && !isTouchingNextButton(event)) {
                    val generation = slideGeneration
                    val pauseRunnable = Runnable {
                        if (generation == slideGeneration && pauseCurrentSlide()) {
                            touchPausedSlideshow = true
                        }
                    }
                    holdPauseRunnable = pauseRunnable
                    screen.postDelayed(
                        pauseRunnable,
                        ViewConfiguration.getLongPressTimeout().toLong()
                    )
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelPendingHoldPause()
                if (touchPausedSlideshow) {
                    touchPausedSlideshow = false
                    resumeCurrentSlide()
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    @Deprecated("Deprecated in Android 13; handled by OnBackInvokedCallback on newer versions.")
    override fun onBackPressed() {
        if (slideshowActive) {
            exitSlideshow()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        unregisterScreenOffReceiver()
        deactivateSlideshowBack()
        cancelPendingHoldPause()
        slideTimer?.let { screen.removeCallbacks(it) }
        stopTimeline()
        loadingTimer?.let { screen.removeCallbacks(it) }
        releaseVideoPlayer()
        clearPrefetchedPhoto()
        displayedPhoto?.recycle()
        displayedPhoto = null
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun registerScreenOffReceiver() {
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOffReceiver, filter)
        }
        screenOffReceiverRegistered = true
    }

    private fun unregisterScreenOffReceiver() {
        if (screenOffReceiverRegistered) {
            unregisterReceiver(screenOffReceiver)
            screenOffReceiverRegistered = false
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreenAndStartSlideshow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "pCloudPhotoFrame:screenOffSlideshow"
        )
        wakeLock.acquire(5_000L)

        if (!slideshowActive &&
            accessToken != null &&
            folderInput.text.toString().trim().isNotEmpty()
        ) {
            loadPlaylist()
        }
    }

    private fun showSettings() {
        deactivateSlideshowBack()
        cancelPendingHoldPause()
        touchPausedSlideshow = false
        slideshowPaused = false
        pausedPhotoRemainingMs = null
        slideDeadlineMs = null
        if (::screen.isInitialized) {
            slideTimer?.let { screen.removeCallbacks(it) }
            slideTimer = null
            stopTimeline()
            loadingTimer?.let { screen.removeCallbacks(it) }
            loadingTimer = null
            releaseVideoPlayer()
            if (::photoView.isInitialized) photoView.setImageDrawable(null)
            clearPrefetchedPhoto()
            prefetchingPhotoIndex = null
            displayedPhoto?.recycle()
            displayedPhoto = null
        }
        slideGeneration++
        playlistGeneration++
        items = emptyList()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        screen = FrameLayout(this)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }
        val scroll = ScrollView(this).apply { addView(form) }
        screen.addView(scroll)

        form.addView(TextView(this).apply {
            text = "pCloud Photo Frame"
            textSize = 26f
        })
        form.addView(TextView(this).apply {
            text = "Connect pCloud, enter the folder path, then start the shuffled slideshow."
            textSize = 16f
            setPadding(0, 12, 0, 12)
        })

        clientIdInput = EditText(this).apply {
            hint = "pCloud app client ID"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(preferences.getString("clientId", ""))
        }
        form.addView(clientIdInput)

        folderInput = EditText(this).apply {
            hint = "pCloud folder path, e.g. /Family Photos"
            setSingleLine(true)
            setText(preferences.getString("folderPath", ""))
        }
        form.addView(folderInput)

        form.addView(Button(this).apply {
            text = "Connect pCloud"
            setOnClickListener { connectToPCloud() }
        })
        form.addView(Button(this).apply {
            text = "Start slideshow"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(Color.rgb(21, 101, 192))
            val density = resources.displayMetrics.density
            minimumHeight = (56 * density).toInt()
            setPadding((24 * density).toInt(), (12 * density).toInt(),
                (24 * density).toInt(), (12 * density).toInt())
            setOnClickListener { loadPlaylist() }
        })
        form.addView(Button(this).apply {
            text = "Disconnect pCloud"
            setOnClickListener {
                TokenVault.clear(this@MainActivity)
                accessToken = null
                status.text = "Disconnected."
            }
        })
        status = TextView(this).apply {
            text = startupError ?: if (accessToken == null) "Not connected." else "Connected to pCloud."
            textSize = 15f
            setPadding(0, 16, 0, 0)
        }
        startupError = null
        form.addView(status)
        setContentView(screen)
    }

    private fun connectToPCloud() {
        val clientId = clientIdInput.text.toString().trim()
        if (clientId.isEmpty()) {
            status.text = "Enter the client ID from your registered pCloud app."
            return
        }
        preferences.edit().putString("clientId", clientId).apply()
        preferences.edit().putString("folderPath", folderInput.text.toString().trim()).apply()
        val state = UUID.randomUUID().toString()
        preferences.edit().putString("oauthState", state).apply()
        val redirect = "pcloudframe://oauth"
        val authorization = Uri.parse("https://my.pcloud.com/oauth2/authorize")
            .buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("response_type", "token")
            .appendQueryParameter("redirect_uri", redirect)
            .appendQueryParameter("state", state)
            .build()
        try {
            startActivity(Intent(Intent.ACTION_VIEW, authorization))
        } catch (error: Exception) {
            status.text = "Could not open pCloud sign-in: ${error.message}"
        }
    }

    private fun handleOAuthReturn(uri: Uri?) {
        if (uri?.scheme != "pcloudframe" || uri.host != "oauth") return
        val values = uri.fragment.orEmpty().split("&")
            .mapNotNull { component ->
                val parts = component.split("=", limit = 2)
                if (parts.size == 2) parts[0] to Uri.decode(parts[1]) else null
            }.toMap()
        val expectedState = preferences.getString("oauthState", null)
        if (expectedState == null || values["state"] != expectedState) {
            showError("pCloud sign-in did not pass state validation. Please connect again.")
            return
        }
        val token = values["access_token"]
        if (token.isNullOrBlank()) {
            showError("pCloud did not return an access token.")
            return
        }
        val hostname = values["hostname"]
        if (hostname == null || hostname !in setOf("api.pcloud.com", "eapi.pcloud.com")) {
            showError("pCloud returned an unexpected API host.")
            return
        }
        try {
            TokenVault.write(this, token)
            accessToken = token
            apiHost = hostname
            preferences.edit()
                .putString("apiHost", hostname)
                .remove("oauthState")
                .apply()
            showError("Connected to pCloud.")
        } catch (error: Exception) {
            showError("Could not securely save the pCloud session: ${error.message}")
        }
    }

    private fun loadPlaylist() {
        val token = accessToken
        val path = folderInput.text.toString().trim()
        if (token.isNullOrBlank()) {
            status.text = "Connect to pCloud first."
            return
        }
        if (!path.startsWith("/")) {
            status.text = "Enter a full pCloud folder path beginning with /."
            return
        }
        preferences.edit().putString("folderPath", path).apply()
        status.text = "Loading folder contents…"
        worker.execute {
            try {
                val response = apiRequest(
                    "listfolder",
                    mapOf("path" to path, "recursive" to "1", "access_token" to token)
                )
                val found = mutableListOf<MediaItem>()
                collectMedia(response.optJSONObject("metadata"), found)
                if (found.isEmpty()) {
                    runOnUiThread { status.text = "No supported photos or videos found in that folder." }
                    return@execute
                }
                found.shuffle()
                runOnUiThread {
                    playlistGeneration++
                    clearPrefetchedPhoto()
                    prefetchingPhotoIndex = null
                    items = found
                    currentIndex = 0
                    activateSlideshowBack()
                    showSlide()
                }
            } catch (error: Exception) {
                runOnUiThread { status.text = "Could not load pCloud folder: ${error.message}" }
            }
        }
    }

    private fun collectMedia(folder: JSONObject?, output: MutableList<MediaItem>) {
        val children = folder?.optJSONArray("contents") ?: return
        for (index in 0 until children.length()) {
            val item = children.optJSONObject(index) ?: continue
            if (item.optBoolean("isfolder")) {
                collectMedia(item, output)
                continue
            }
            val contentType = item.optString("contenttype").lowercase()
            val extension = item.optString("name").substringAfterLast('.', "").lowercase()
            val category = item.optInt("category")
            val isImage = category == 1 || contentType.startsWith("image/") ||
                extension in setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "bmp")
            val isVideo = category == 2 || contentType.startsWith("video/") ||
                extension in setOf(
                    "mp4", "m4v", "mov", "mkv", "webm", "3gp", "mpg", "mpeg", "mpe"
                )
            val fileId = if (item.has("fileid")) {
                item.optLong("fileid")
            } else {
                item.optString("id").removePrefix("f").toLongOrNull() ?: 0L
            }
            if ((isImage || isVideo) && fileId > 0L) {
                output += MediaItem(
                    fileId = fileId,
                    name = item.optString("name"),
                    isVideo = isVideo,
                    width = item.optInt("width"),
                    height = item.optInt("height"),
                    rotationDegrees = item.optInt("rotate")
                )
            }
        }
    }

    private fun showSlide() {
        if (items.isEmpty()) return
        cancelPendingHoldPause()
        touchPausedSlideshow = false
        slideshowPaused = false
        slideDeadlineMs = null
        pausedPhotoRemainingMs = null
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        slideTimer?.let { screen.removeCallbacks(it) }
        slideTimer = null
        stopTimeline()
        loadingTimer?.let { screen.removeCallbacks(it) }
        loadingTimer = null
        releaseVideoPlayer()
        if (::photoView.isInitialized) photoView.setImageDrawable(null)
        displayedPhoto?.recycle()
        displayedPhoto = null
        val generation = ++slideGeneration
        val item = items[currentIndex]
        screen = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        photoView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        playerView = (LayoutInflater.from(this)
            .inflate(R.layout.player_view_texture, screen, false) as PlayerView).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                setShutterBackgroundColor(android.graphics.Color.BLACK)
                visibility = View.GONE
            }
        screen.addView(photoView, FrameLayout.LayoutParams(-1, -1))
        screen.addView(playerView, FrameLayout.LayoutParams(-1, -1))
        timelineBar = View(this).apply {
            setBackgroundColor(0x66FFFFFF)
            pivotX = 0f
        }
        val timelineHeight = (2 * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        screen.addView(
            timelineBar,
            FrameLayout.LayoutParams(-1, timelineHeight, Gravity.TOP)
        )

        loadingProgress = ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            isIndeterminate = true
        }
        loadingText = TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            maxWidth = (360 * resources.displayMetrics.density).toInt()
        }
        loadingOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24, 16, 24, 16)
            setBackgroundColor(0xCC000000.toInt())
            visibility = View.GONE
            addView(loadingProgress, LinearLayout.LayoutParams(-1, -2))
            addView(loadingText, LinearLayout.LayoutParams(-1, -2))
        }
        loadingOverlay.minimumWidth = (240 * resources.displayMetrics.density).toInt()
        screen.addView(
            loadingOverlay,
            FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)
        )
        pauseIndicator = TextView(this).apply {
            text = "Paused"
            setTextColor(Color.WHITE)
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(24, 16, 24, 16)
            setBackgroundColor(0xCC000000.toInt())
            visibility = View.GONE
        }
        screen.addView(
            pauseIndicator,
            FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)
        )

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 8, 16, 8)
            setBackgroundColor(0x66000000)
        }
        status = TextView(this).apply {
            text = "${currentIndex + 1} / ${items.size} — ${item.name}"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
        }
        overlay.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        nextButton = Button(this).apply {
            text = "Next"
            setOnClickListener { advance() }
        }
        overlay.addView(nextButton)
        screen.addView(overlay, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(screen)

        if (item.isVideo && item.width > 0 && item.height > 0) {
            val rotated = item.rotationDegrees % 180 != 0
            val isPortrait = if (rotated) item.width > item.height else item.height > item.width
            setMediaContentOrientation(playerView, isPortrait, generation)
        }

        showLoading("Loading ${item.name}…")
        if (!item.isVideo) {
            val cached = prefetchedPhoto
            if (cached?.index == currentIndex) {
                prefetchedPhoto = null
                displayPhoto(cached.bitmap, cached.isPortrait, item, generation)
                return
            }
            if (prefetchingPhotoIndex == currentIndex) return
        }
        worker.execute {
            try {
                val link = if (item.isVideo) {
                    getMediaLink("getvideolink", item.fileId)
                } else {
                    getMediaLink("getfilelink", item.fileId)
                }
                runOnUiThread {
                    if (generation == slideGeneration) {
                        if (item.isVideo) playVideo(link, item, generation)
                        else loadPhoto(link, item, generation)
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (generation == slideGeneration) {
                        scheduleSkipAfterError(
                            "Could not open ${item.name}: ${error.message}.",
                            generation
                        )
                    }
                }
            }
        }
    }

    private fun activateSlideshowBack() {
        slideshowActive = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            slideshowBackCallback == null
        ) {
            val callback = OnBackInvokedCallback { exitSlideshow() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback
            )
            slideshowBackCallback = callback
        }
    }

    private fun deactivateSlideshowBack() {
        slideshowActive = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            slideshowBackCallback?.let {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
            slideshowBackCallback = null
        }
    }

    private fun exitSlideshow() {
        showSettings()
    }

    private fun getMediaLink(method: String, fileId: Long): String {
        val token = accessToken ?: error("pCloud session expired; reconnect.")
        val parameters = mutableMapOf(
            "fileid" to fileId.toString(),
            "access_token" to token
        )
        if (method == "getvideolink") {
            parameters["vbitrate"] = "4000"
        }
        val response = apiRequest(
            method,
            parameters
        )
        val host = response.optJSONArray("hosts")?.optString(0)
            ?.takeIf { it.matches(Regex("[a-zA-Z0-9.-]+")) && it.endsWith(".pcloud.com") }
            ?: error("pCloud did not return a valid download host.")
        val path = response.optString("path").takeIf { it.startsWith("/") }
            ?: error("pCloud did not return a valid file path.")
        return "https://$host$path"
    }

    private fun loadPhoto(link: String, item: MediaItem, generation: Int) {
        worker.execute {
            try {
                val decoded = downloadPhotoBitmap(link) { percentage ->
                    runOnUiThread {
                        if (generation == slideGeneration) {
                            showLoading(
                                "Downloading ${item.name} — $percentage%",
                                percentage
                            )
                        }
                    }
                }
                runOnUiThread {
                    if (generation == slideGeneration) {
                        displayPhoto(decoded.bitmap, decoded.isPortrait, item, generation)
                    } else {
                        decoded.bitmap.recycle()
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (generation == slideGeneration) {
                        scheduleSkipAfterError(
                            "Could not display ${item.name}: ${error.message}.",
                            generation
                        )
                    }
                }
            }
        }
    }

    private fun downloadPhotoBitmap(
        link: String,
        onProgress: ((Int) -> Unit)? = null
    ): DecodedPhoto {
        val temporary = File.createTempFile("frame-", ".media", cacheDir)
        try {
            val connection = URL(link).openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = true
            try {
                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    error("pCloud media download returned HTTP $responseCode.")
                }
                val totalBytes = connection.contentLengthLong
                connection.inputStream.use { input ->
                    temporary.outputStream().use { output ->
                        val buffer = ByteArray(8 * 1024)
                        var bytesRead = 0L
                        var lastProgressUpdate = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            bytesRead += count
                            if (totalBytes > 0) {
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastProgressUpdate >= 150L ||
                                    bytesRead >= totalBytes
                                ) {
                                    val percentage =
                                        (bytesRead * 100 / totalBytes).toInt().coerceIn(0, 100)
                                    onProgress?.invoke(percentage)
                                    lastProgressUpdate = now
                                }
                            }
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(temporary.absolutePath, bounds)
            val orientation = readExifOrientation(temporary)
            val matrix = exifTransform(orientation)
            val rotated = orientation in setOf(
                ExifInterface.ORIENTATION_TRANSPOSE,
                ExifInterface.ORIENTATION_ROTATE_90,
                ExifInterface.ORIENTATION_TRANSVERSE,
                ExifInterface.ORIENTATION_ROTATE_270
            )
            val imageWidth = if (rotated) bounds.outHeight else bounds.outWidth
            val imageHeight = if (rotated) bounds.outWidth else bounds.outHeight
            val isPortrait = imageHeight > imageWidth
            val sample = sampleSize(imageWidth, imageHeight, isPortrait)
            val bitmap = BitmapFactory.decodeFile(
                temporary.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: error("Android could not decode this image format.")
            val orientedBitmap = if (orientation == ExifInterface.ORIENTATION_NORMAL ||
                orientation == ExifInterface.ORIENTATION_UNDEFINED
            ) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                    .also { if (it !== bitmap) bitmap.recycle() }
            }
            return DecodedPhoto(orientedBitmap, isPortrait)
        } finally {
            temporary.delete()
        }
    }

    private fun readExifOrientation(file: File): Int =
        try {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (error: IOException) {
            android.util.Log.w("PCloudPhotoFrame", "Could not read image orientation.", error)
            ExifInterface.ORIENTATION_NORMAL
        }

    private fun exifTransform(orientation: Int): Matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                setRotate(180f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                setRotate(90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                setRotate(-90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
        }
    }

    private fun displayPhoto(
        bitmap: Bitmap,
        isPortrait: Boolean,
        item: MediaItem,
        generation: Int
    ) {
        if (generation != slideGeneration) {
            bitmap.recycle()
            return
        }
        hideLoading()
        setMediaContentOrientation(photoView, isPortrait, generation)
        displayedPhoto = bitmap
        photoView.setImageBitmap(bitmap)
        photoView.visibility = View.VISIBLE
        playerView.visibility = View.GONE
        status.text = "${currentIndex + 1} / ${items.size} — ${item.name}"
        scheduleNext()
        prefetchNextPhoto()
    }

    private fun prefetchNextPhoto() {
        if (items.size < 2 || prefetchingPhotoIndex != null) return
        val nextPhotoIndex = (1 until items.size)
            .map { (currentIndex + it) % items.size }
            .firstOrNull { !items[it].isVideo }
        if (nextPhotoIndex == null) {
            clearPrefetchedPhoto()
            return
        }
        if (prefetchedPhoto?.index == nextPhotoIndex) return

        clearPrefetchedPhoto()
        prefetchingPhotoIndex = nextPhotoIndex
        val item = items[nextPhotoIndex]
        val generation = playlistGeneration
        worker.execute {
            try {
                val link = getMediaLink("getfilelink", item.fileId)
                val decoded = downloadPhotoBitmap(link)
                runOnUiThread {
                    if (generation != playlistGeneration) {
                        decoded.bitmap.recycle()
                        return@runOnUiThread
                    }
                    prefetchingPhotoIndex = null
                    if (currentIndex == nextPhotoIndex && !items[currentIndex].isVideo) {
                        displayPhoto(decoded.bitmap, decoded.isPortrait, item, slideGeneration)
                    } else {
                        clearPrefetchedPhoto()
                        prefetchedPhoto = PrefetchedPhoto(
                            nextPhotoIndex,
                            decoded.bitmap,
                            decoded.isPortrait
                        )
                        prefetchNextPhoto()
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (generation == playlistGeneration) {
                        prefetchingPhotoIndex = null
                        if (currentIndex == nextPhotoIndex && !items[currentIndex].isVideo) {
                            scheduleSkipAfterError(
                                "Could not preload ${item.name}: ${error.message}.",
                                slideGeneration
                            )
                        }
                    }
                }
            }
        }
    }

    private fun clearPrefetchedPhoto() {
        prefetchedPhoto?.bitmap?.recycle()
        prefetchedPhoto = null
    }

    private fun sampleSize(width: Int, height: Int, isPortrait: Boolean): Int {
        val displayWidth = resources.displayMetrics.widthPixels
        val displayHeight = resources.displayMetrics.heightPixels
        val displayIsPortrait = displayHeight > displayWidth
        val targetWidth = if (displayIsPortrait == isPortrait) displayWidth else displayHeight
        val targetHeight = if (displayIsPortrait == isPortrait) displayHeight else displayWidth
        var sample = 1
        while (width / sample > targetWidth * 2 || height / sample > targetHeight * 2) {
            sample *= 2
        }
        return sample
    }

    private fun setMediaContentOrientation(view: View, isPortrait: Boolean, generation: Int) {
        screen.post {
            if (generation != slideGeneration) return@post
            val screenWidth = screen.width
            val screenHeight = screen.height
            if (screenWidth <= 0 || screenHeight <= 0) return@post

            val width = if (isPortrait) screenHeight else -1
            val height = if (isPortrait) screenWidth else -1
            view.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
            view.rotation = if (isPortrait) -90f else 0f
        }
    }

    private fun cancelPendingHoldPause() {
        holdPauseRunnable?.let { if (::screen.isInitialized) screen.removeCallbacks(it) }
        holdPauseRunnable = null
    }

    private fun isTouchingNextButton(event: MotionEvent): Boolean {
        if (!::nextButton.isInitialized || !nextButton.isShown) return false
        val location = IntArray(2)
        nextButton.getLocationOnScreen(location)
        return event.rawX >= location[0] &&
            event.rawX < location[0] + nextButton.width &&
            event.rawY >= location[1] &&
            event.rawY < location[1] + nextButton.height
    }

    private fun pauseCurrentSlide(): Boolean {
        if (!slideshowActive || slideshowPaused) return false
        val deadline = slideDeadlineMs
        if (deadline != null) {
            val remaining = (deadline - SystemClock.elapsedRealtime())
                .coerceIn(0L, PHOTO_DURATION_MS)
            slideTimer?.let { screen.removeCallbacks(it) }
            slideTimer = null
            slideDeadlineMs = null
            pausedPhotoRemainingMs = remaining
            stopTimeline()
            timelineBar.scaleX = remaining.toFloat() / PHOTO_DURATION_MS.toFloat()
        } else {
            val player = videoPlayer ?: return false
            if (slideTimer != null ||
                (player.playbackState != Player.STATE_BUFFERING &&
                    player.playbackState != Player.STATE_READY)
            ) {
                return false
            }
            pausedPhotoRemainingMs = null
            player.pause()
            hideLoading()
        }
        slideshowPaused = true
        pauseIndicator.visibility = View.VISIBLE
        return true
    }

    private fun resumeCurrentSlide() {
        if (!slideshowPaused) return
        slideshowPaused = false
        pauseIndicator.visibility = View.GONE
        val remaining = pausedPhotoRemainingMs
        if (remaining != null) {
            pausedPhotoRemainingMs = null
            if (remaining == 0L) {
                advance()
            } else {
                scheduleNext(
                    remaining,
                    remaining.toFloat() / PHOTO_DURATION_MS.toFloat()
                )
            }
            return
        }

        val player = videoPlayer ?: return
        if (slideTimer == null && items.getOrNull(currentIndex)?.isVideo == true) {
            player.play()
            if (player.playbackState == Player.STATE_BUFFERING) {
                updateVideoBufferProgress(player, items[currentIndex], slideGeneration)
            }
        }
    }

    private fun showLoading(message: String, percentage: Int? = null) {
        loadingOverlay.visibility = View.VISIBLE
        val progress = percentage?.coerceIn(0, 100)
        loadingProgress.isIndeterminate = progress == null
        if (progress != null) loadingProgress.progress = progress
        loadingText.text = message
    }

    private fun hideLoading() {
        if (::loadingOverlay.isInitialized) loadingOverlay.visibility = View.GONE
        loadingTimer?.let { screen.removeCallbacks(it) }
        loadingTimer = null
    }

    private fun updateVideoBufferProgress(
        player: ExoPlayer,
        item: MediaItem,
        generation: Int
    ) {
        loadingTimer?.let { screen.removeCallbacks(it) }
        loadingTimer = null
        if (generation != slideGeneration || player !== videoPlayer) return
        if (player.playbackState != Player.STATE_BUFFERING) {
            hideLoading()
            return
        }

        val percentage = player.bufferedPercentage.takeIf { it > 0 }
        val message = if (percentage == null) {
            "Buffering ${item.name}…"
        } else {
            "Buffering ${item.name} — $percentage% buffered"
        }
        showLoading(message, percentage)
        val timer = Runnable { updateVideoBufferProgress(player, item, generation) }
        loadingTimer = timer
        screen.postDelayed(timer, 500L)
    }

    private fun playVideo(link: String, item: MediaItem, generation: Int) {
        photoView.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        status.text = "${currentIndex + 1} / ${items.size} — ${item.name}"
        val player = ExoPlayer.Builder(this).build()
        videoPlayer = player
        playerView.player = player
        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (generation == slideGeneration &&
                    videoSize.width > 0 &&
                    videoSize.height > 0
                ) {
                    setMediaContentOrientation(
                        playerView,
                        videoSize.height > videoSize.width,
                        generation
                    )
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (generation == slideGeneration) {
                    when (playbackState) {
                        Player.STATE_BUFFERING ->
                            updateVideoBufferProgress(player, item, generation)
                        Player.STATE_READY -> hideLoading()
                        Player.STATE_ENDED -> {
                            hideLoading()
                            advance()
                        }
                    }
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (generation == slideGeneration) {
                    scheduleSkipAfterError(
                        "Could not play ${item.name}: ${error.errorCodeName}.",
                        generation
                    )
                }
            }
        })
        player.setMediaItem(
            PlayerMediaItem.Builder()
                .setUri(link)
                .setMimeType("video/x-flv")
                .build()
        )
        player.prepare()
        player.playWhenReady = true
        startVideoTimeline(player, generation)
        prefetchNextPhoto()
    }

    private fun releaseVideoPlayer() {
        if (::playerView.isInitialized) playerView.player = null
        videoPlayer?.release()
        videoPlayer = null
    }

    private fun scheduleNext(
        durationMs: Long = PHOTO_DURATION_MS,
        initialProgress: Float = 1f
    ) {
        slideDeadlineMs = SystemClock.elapsedRealtime() + durationMs
        startFixedTimeline(durationMs, slideGeneration, initialProgress)
        val timer = Runnable {
            slideDeadlineMs = null
            advance()
        }
        slideTimer = timer
        screen.postDelayed(timer, durationMs)
    }

    private fun scheduleSkipAfterError(message: String, generation: Int) {
        slideshowPaused = false
        touchPausedSlideshow = false
        pausedPhotoRemainingMs = null
        slideDeadlineMs = null
        if (::pauseIndicator.isInitialized) pauseIndicator.visibility = View.GONE
        hideLoading()
        startFixedTimeline(ERROR_SKIP_DURATION_MS, generation)
        slideTimer?.let { screen.removeCallbacks(it) }
        var secondsRemaining = (ERROR_SKIP_DURATION_MS / 1_000L).toInt()
        status.text = "$message Skipping in ${secondsRemaining}s..."
        val timer = object : Runnable {
            override fun run() {
                if (generation != slideGeneration) return
                secondsRemaining--
                if (secondsRemaining == 0) {
                    advance()
                } else {
                    status.text = "$message Skipping in ${secondsRemaining}s..."
                    screen.postDelayed(this, 1_000L)
                }
            }
        }
        slideTimer = timer
        screen.postDelayed(timer, 1_000L)
    }

    private fun stopTimeline() {
        timelineTimer?.let { screen.removeCallbacks(it) }
        timelineTimer = null
    }

    private fun startFixedTimeline(
        durationMs: Long,
        generation: Int,
        initialProgress: Float = 1f
    ) {
        stopTimeline()
        timelineBar.scaleX = initialProgress
        if (durationMs <= 0L) return
        val startedAt = SystemClock.elapsedRealtime()
        val timer = object : Runnable {
            override fun run() {
                if (generation != slideGeneration) return
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val progress =
                    (initialProgress * (1f - elapsed.toFloat() / durationMs)).coerceIn(0f, 1f)
                timelineBar.scaleX = progress
                if (elapsed < durationMs) {
                    screen.postDelayed(this, TIMELINE_UPDATE_INTERVAL_MS)
                }
            }
        }
        timelineTimer = timer
        screen.post(timer)
    }

    private fun startVideoTimeline(player: ExoPlayer, generation: Int) {
        stopTimeline()
        timelineBar.scaleX = 1f
        val timer = object : Runnable {
            override fun run() {
                if (generation != slideGeneration || player !== videoPlayer) return
                val duration = player.duration
                if (duration > 0) {
                    val remaining = (duration - player.currentPosition).coerceIn(0L, duration)
                    timelineBar.scaleX = remaining.toFloat() / duration.toFloat()
                }
                screen.postDelayed(this, TIMELINE_UPDATE_INTERVAL_MS)
            }
        }
        timelineTimer = timer
        screen.post(timer)
    }

    private fun advance() {
        if (items.isEmpty()) return
        currentIndex = (currentIndex + 1) % items.size
        showSlide()
    }

    private fun apiRequest(method: String, parameters: Map<String, String>): JSONObject {
        val query = parameters.entries.joinToString("&") { (key, value) ->
            "${encode(key)}=${encode(value)}"
        }
        val connection = URL("https://$apiHost/$method?$query").openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.requestMethod = "GET"
        try {
            val statusCode = connection.responseCode
            val stream = if (statusCode in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }
                ?: error("pCloud returned HTTP $statusCode with no response body.")
            val json = JSONObject(body)
            val result = json.optInt("result", -1)
            if (result != 0) {
                val detail = json.optString("error").takeIf { it.isNotBlank() }
                val message = if (detail == null) {
                    "pCloud API returned error $result."
                } else {
                    "pCloud API returned error $result: $detail"
                }
                error(message)
            }
            return json
        } finally {
            connection.disconnect()
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun showError(message: String) {
        if (::status.isInitialized) status.text = message
    }
}

private object TokenVault {
    private const val KEY_ALIAS = "pcloud_frame_token"
    private const val PREFS = "frame"
    private const val TOKEN_KEY = "encryptedToken"

    fun write(activity: Activity, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val payload = cipher.iv + encrypted
        activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
            .edit()
            .putString(TOKEN_KEY, Base64.encodeToString(payload, Base64.NO_WRAP))
            .apply()
    }

    fun read(activity: Activity): String? {
        val encoded = activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
            .getString(TOKEN_KEY, null) ?: return null
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        val ivLength = 12
        require(payload.size > ivLength) { "Saved token data is incomplete." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey(),
            GCMParameterSpec(128, payload.copyOfRange(0, ivLength))
        )
        return cipher.doFinal(payload.copyOfRange(ivLength, payload.size))
            .toString(Charsets.UTF_8)
    }

    fun clear(activity: Activity) {
        activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
            .edit()
            .remove(TOKEN_KEY)
            .apply()
    }

    private fun secretKey(): SecretKey {
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}
