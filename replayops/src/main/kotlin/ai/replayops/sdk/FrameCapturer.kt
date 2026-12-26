package ai.replayops.sdk

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.PixelCopy
import android.view.View
import android.view.Window
import java.io.ByteArrayOutputStream
import java.util.WeakHashMap

/**
 * Turns the app's current screen into a frame the player can draw.
 *
 * Only this app's own windows are captured — no MediaProjection, so no system
 * screen-record permission and nothing outside the app is ever visible. Masked
 * views are painted over *before* the image is encoded, so a masked value never
 * exists in the bytes that leave the device.
 */
internal class FrameCapturer(
  private val config: ReplayOpsConfig,
  private val privacy: PrivacyRegistry,
  /** The panel's input-masking choice, which wins over `config.maskInputs`. */
  val policy: RemotePolicy = RemotePolicy(),
) {
  class Frame(val dataUri: String, val width: Int, val height: Int)

  /** Fingerprint of the last encoded frame — an unchanged screen isn't resent. */
  private var lastSignature: Int? = null

  /** Since when frames have been held back because a private view is on its way out. */
  private var heldSince = 0L
  /** Since when they have been held back because one has just left. */
  private var settlingSince = 0L

  fun invalidate() { lastSignature = null }

  private val handler = Handler(Looper.getMainLooper())
  /** One per window on screen; goes with the window. */
  private val watches = WeakHashMap<View, WindowMasks>()

  /** Starts following a window's private views, before the first frame of it is taken. */
  fun watch(root: View): WindowMasks = watches.getOrPut(root) {
    WindowMasks(root, privacy) {
      MaskRules(policy.maskInputs(config.maskInputs), config.maskAllText, config.maskWebViews)
    }
  }

  private var released = false

  /** Recording ends: no listener stays in the app's windows. */
  fun release() {
    released = true
    watches.values.forEach { it.detach() }
    watches.clear()
  }

  /**
   * Captures what [activity] shows: its window and the dialogs, modals and
   * popups over it. `onFrame` receives null when nothing changed, so an idle
   * screen costs one render and no upload.
   *
   * Every window is copied and masked on its own and only then laid over the
   * ones below: a mask never covers a dialog that lies on top of it, and a
   * dialog's fields are covered whatever is under them.
   *
   * PixelCopy is asynchronous, which is why this is a callback rather than a
   * return value: it reads the actual composited surface (including anything
   * drawn by the GPU), while the canvas fallback only re-draws the view tree.
   */
  fun capture(activity: Activity, force: Boolean, onFrame: (Frame?) -> Unit) {
    val root = activity.window?.decorView ?: return onFrame(null)
    if (released) return onFrame(null)
    if (root.width <= 0 || root.height <= 0) return onFrame(null)
    // A stopped activity's decor view is made invisible, but PixelCopy still
    // returns the window's last buffer. The mask walk skips invisible views, so
    // a frame taken then would carry every value unmasked. No visible window,
    // no frame.
    if (!root.isShown) return onFrame(null)

    // Views are followed through every frame they are drawn in; Compose fields
    // only from here on, so look a moment before the copy as well.
    val early = AppWindows.of(activity).map { watch(it.root) }
    early.forEach { it.pin(); it.refresh() }
    handler.postDelayed({
      try {
        copy(activity, root, force, onFrame)
      } finally {
        early.forEach { it.unpin() }
      }
    }, LEAD_MS)
  }

  /** What came back for one window. */
  private sealed class Pixels {
    class Taken(val bitmap: Bitmap) : Pixels()
    /** The window has not drawn anything yet: the user doesn't see it either. */
    object Blank : Pixels()
    /** It is on screen and could not be read: it is covered, never guessed at. */
    object Unreadable : Pixels()
  }

  private class Layer(val window: AppWindow, val masks: WindowMasks, var covered: Boolean = false, var pixels: Pixels = Pixels.Unreadable) {
    private val blindBefore = masks.blindDraws
    /** A private view may be in the picture where nobody can tell. */
    val lost: Boolean get() = !covered && (masks.untraceable || masks.blindDraws != blindBefore)
  }

  private fun copy(activity: Activity, root: View, force: Boolean, onFrame: (Frame?) -> Unit) {
    if (released || root.width <= 0 || root.height <= 0 || !root.isShown) return onFrame(null)
    val layers = AppWindows.of(activity).map { Layer(it, watch(it.root)) }
    layers.forEach { it.masks.pin(); it.masks.refresh() }
    val done = { frame: Frame? ->
      layers.forEach { it.masks.unpin() }
      onFrame(frame)
    }

    if (held(layers)) return done(null)

    val scale = scaleFor(activity)
    var waiting = layers.size
    for ((i, layer) in layers.withIndex()) {
      grab(layer.window, activity.window.takeIf { i == 0 }) { pixels ->
        layer.pixels = pixels
        if (--waiting > 0) return@grab
        val frame = runCatching {
          // The copy took a moment: note what was drawn since, and look again
          // whether something began to leave or to move meanwhile.
          layers.forEach { it.masks.refresh() }
          if (held(layers)) null else compose(layers, root, scale, force)
        }
          .onFailure { Log.debug("frame skipped: $it") }.getOrNull()
        layers.forEach { l -> (l.pixels as? Pixels.Taken)?.bitmap?.takeIf { !it.isRecycled }?.recycle() }
        done(frame)
      }
    }
  }

  /**
   * Whether to leave this frame out: the next tick shows the screen a
   * transition ends on. An animation that never ends must not end the
   * recording, so after a while its window goes out covered whole.
   */
  private fun held(layers: List<Layer>): Boolean {
    val now = SystemClock.uptimeMillis()
    val lost = layers.filter { it.lost }
    if (lost.isEmpty()) {
      if (layers.none { it.covered }) heldSince = 0L
    } else {
      if (heldSince == 0L) heldSince = now
      if (now - heldSince < LONGEST_HOLD_MS) return true
      lost.forEach { it.covered = true }
      // The next one waits as long again: one covered frame says it, not a row.
      heldSince = now
    }
    // A field that just left is remembered where it was, so after a short wait
    // the frame can go out as it is.
    if (lost.isEmpty() && layers.any { it.masks.settling }) {
      if (settlingSince == 0L) settlingSince = now
      if (now - settlingSince < SETTLE_MS) return true
    } else {
      settlingSince = 0L
    }
    return false
  }

  /** Reads one window's pixels; always answers, on the main thread. */
  private fun grab(over: AppWindow, own: Window?, answer: (Pixels) -> Unit) {
    val root = over.root
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val window = own ?: AppWindows.windowOf(root).takeIf { Build.VERSION.SDK_INT < 34 }
      if (window != null || Build.VERSION.SDK_INT >= 34) {
        val bitmap = blank(root) ?: return answer(Pixels.Unreadable)
        val onResult = { result: Int ->
          if (result == PixelCopy.SUCCESS) answer(Pixels.Taken(bitmap)) else {
            Log.debug("PixelCopy failed ($result)")
            bitmap.recycle()
            answer(if (result == PixelCopy.ERROR_SOURCE_NO_DATA) Pixels.Blank else Pixels.Unreadable)
          }
        }
        try {
          if (window != null) PixelCopy.request(window, bitmap, { onResult(it) }, handler)
          else WindowCopy.request(root, bitmap, handler, onResult)
          return
        } catch (e: IllegalArgumentException) {
          // Window not ready yet (mid-transition): fall through to the canvas.
          Log.debug("PixelCopy unavailable (${e.message}), drawing the view tree instead")
          bitmap.recycle()
        }
      }
    }
    // A popup has no Window to copy from before Android 14.
    val bitmap = blank(root) ?: return answer(Pixels.Unreadable)
    val drawn = runCatching { root.draw(Canvas(bitmap)) }.onFailure { Log.debug("window not drawable: $it") }.isSuccess
    if (!drawn) bitmap.recycle()
    answer(if (drawn) Pixels.Taken(bitmap) else Pixels.Unreadable)
  }

  /** Null when there is no memory for it, or the window just lost its size. */
  private fun blank(root: View): Bitmap? =
    runCatching { Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888) }.getOrNull()

  /** Android 14's copy from any view's window; apart, so older versions never load the classes. */
  @android.annotation.TargetApi(34)
  private object WindowCopy {
    fun request(root: View, bitmap: Bitmap, handler: Handler, onResult: (Int) -> Unit) {
      val request = PixelCopy.Request.Builder.ofWindow(root).setDestinationBitmap(bitmap).build()
      PixelCopy.request(request, { handler.post(it) }) { onResult(it.status) }
    }
  }

  private fun compose(layers: List<Layer>, root: View, scale: Float, force: Boolean): Frame? {
    val base = layers.first()
    val full = (base.pixels as? Pixels.Taken)?.bitmap ?: return null
    // Hidden while the copy was in flight: the same stale-buffer case as in capture().
    if (!root.isShown) return null
    val targetW = (full.width * scale).toInt().coerceAtLeast(1)
    val targetH = (full.height * scale).toInt().coerceAtLeast(1)
    val out = masked(base, full, targetW, targetH, scale)
    val canvas = Canvas(out)
    val origin = IntArray(2).also { root.getLocationOnScreen(it) }
    for (layer in layers.drop(1)) {
      val over = layer.window.root
      // Closed meanwhile, or not drawn yet.
      if (!over.isShown || layer.pixels === Pixels.Blank) continue
      if (layer.window.dim > 0f) canvas.drawColor(Color.argb((layer.window.dim * 255).toInt(), 0, 0, 0))
      val at = IntArray(2).also { over.getLocationOnScreen(it) }
      val x = (at[0] - origin[0]) * scale
      val y = (at[1] - origin[1]) * scale
      val pixels = (layer.pixels as? Pixels.Taken)?.bitmap
      if (pixels == null) {
        canvas.drawRect(x - 1, y - 1, x + over.width * scale + 1, y + over.height * scale + 1, maskPaint)
        continue
      }
      val w = (pixels.width * scale).toInt().coerceAtLeast(1)
      val h = (pixels.height * scale).toInt().coerceAtLeast(1)
      val picture = masked(layer, pixels, w, h, scale)
      canvas.drawBitmap(picture, x, y, Paint().apply { alpha = (layer.window.alpha * 255).toInt() })
      picture.recycle()
    }
    // The frame reports the size it actually is, so the player's canvas
    // matches it 1:1: reporting the raw pixel size while sending a smaller
    // image is what made every replay look stretched.
    return encode(out, targetW, targetH, force).also { out.recycle() }
  }

  /** One window at frame size, its own private views covered. */
  private fun masked(layer: Layer, full: Bitmap, w: Int, h: Int, scale: Float): Bitmap {
    val scaled = Bitmap.createScaledBitmap(full, w, h, true)
    if (scaled !== full) full.recycle()
    if (layer.covered) Canvas(scaled).drawColor(MASK_COLOR) else paintMasks(layer.masks.masks(), scaled, scale)
    return scaled
  }

  private companion object {
    /** Longer than any screen transition. */
    const val LONGEST_HOLD_MS = 1_500L
    const val SETTLE_MS = 500L
    const val LEAD_MS = 50L
    val MASK_COLOR = Color.rgb(38, 38, 38)
  }

  private val maskPaint = Paint().apply { color = MASK_COLOR }

  /**
   * Encodes a frame an engine rendered and masked itself (Flutter). Raw RGBA,
   * 8 bits per channel, [width]×[height] density-independent pixels, which is
   * the same space window frames are reported in.
   */
  fun encodeExternal(rgba: ByteArray, width: Int, height: Int, force: Boolean): Frame? {
    if (width <= 0 || height <= 0 || rgba.size < width * height * 4) return null
    val full = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    full.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(rgba, 0, width * height * 4))
    // dp already; only the configured scale and the size cap apply.
    val scale = FrameScale.effective(config.frameScale, width, height, 1f, config.maxFrameDimension)
    val targetW = (width * scale).toInt().coerceAtLeast(1)
    val targetH = (height * scale).toInt().coerceAtLeast(1)
    val scaled = Bitmap.createScaledBitmap(full, targetW, targetH, true)
    if (scaled !== full) full.recycle()
    val frame = encode(scaled, targetW, targetH, force)
    scaled.recycle()
    return frame
  }

  /**
   * The pixel factor this screen is captured at. Everything that shares the
   * frame's coordinate space — mask rectangles, touch positions — must use the
   * same number, or it lands somewhere else in the replay.
   */
  fun scaleFor(activity: Activity): Float {
    val root = activity.window?.decorView
    val metrics = activity.resources.displayMetrics
    return FrameScale.effective(
      configured = config.frameScale,
      widthPx = root?.width ?: metrics.widthPixels,
      heightPx = root?.height ?: metrics.heightPixels,
      density = metrics.density,
      cap = config.maxFrameDimension,
    )
  }

  /**
   * Fills masked regions with an opaque block, in the scaled bitmap's space.
   * Each is grown by a pixel on every side: scaling blends edge pixels, and a
   * mask must not leave a readable fringe.
   */
  private fun paintMasks(boxes: List<Box>, bitmap: Bitmap, scale: Float) {
    if (boxes.isEmpty()) return
    val canvas = Canvas(bitmap)
    for (b in boxes) {
      canvas.drawRect(b.left * scale - 1, b.top * scale - 1, b.right * scale + 1, b.bottom * scale + 1, maskPaint)
    }
  }

  private fun encode(bitmap: Bitmap, width: Int, height: Int, force: Boolean): Frame? {
    val out = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.JPEG, config.frameQuality, out)
    val bytes = out.toByteArray()
    val signature = bytes.contentHashCode()
    if (!force && signature == lastSignature) return null
    lastSignature = signature
    val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
    return Frame("data:image/jpeg;base64,$base64", width, height)
  }
}

