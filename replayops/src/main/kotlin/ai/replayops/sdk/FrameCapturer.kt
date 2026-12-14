package ai.replayops.sdk

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.PixelCopy
import android.view.View
import java.io.ByteArrayOutputStream

/**
 * Turns the app's current screen into a frame the player can draw.
 *
 * Only this app's own window is captured — no MediaProjection, so no system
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

  fun invalidate() { lastSignature = null }

  /**
   * Captures [activity]'s window. `onFrame` receives null when nothing changed,
   * so an idle screen costs one render and no upload.
   *
   * PixelCopy is asynchronous, which is why this is a callback rather than a
   * return value: it reads the actual composited surface (including anything
   * drawn by the GPU), while the canvas fallback only re-draws the view tree.
   */
  fun capture(activity: Activity, force: Boolean, onFrame: (Frame?) -> Unit) {
    val root = activity.window?.decorView ?: return onFrame(null)
    val width = root.width
    val height = root.height
    if (width <= 0 || height <= 0) return onFrame(null)
    // A stopped activity's decor view is made invisible, but PixelCopy still
    // returns the window's last buffer. The mask walk skips invisible views, so
    // a frame taken then would carry every value unmasked. No visible window,
    // no frame.
    if (!root.isShown) return onFrame(null)

    val scale = scaleFor(activity)
    val targetW = (width * scale).toInt().coerceAtLeast(1)
    val targetH = (height * scale).toInt().coerceAtLeast(1)
    // Masks are measured now, against the layout the pixels are about to be
    // copied from. Measuring them when the asynchronous copy returns would let
    // a scrolled field slip out from under its mask.
    val masks = privacy.maskedRects(root, policy.maskInputs(config.maskInputs), config.maskAllText, config.maskWebViews)

    val finish = { full: Bitmap ->
      val scaled = Bitmap.createScaledBitmap(full, targetW, targetH, true)
      if (scaled !== full) full.recycle()
      paintMasks(masks, scaled, scale)
      // The frame reports the size it actually is, so the player's canvas
      // matches it 1:1 — reporting the raw pixel size while sending a smaller
      // image is what made every replay look stretched.
      onFrame(encode(scaled, targetW, targetH, force))
      scaled.recycle()
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
      try {
        PixelCopy.request(activity.window, bitmap, { result ->
          // Hidden while the copy was in flight: the same stale-buffer case as above.
          if (result == PixelCopy.SUCCESS && root.isShown) finish(bitmap) else {
            Log.debug("PixelCopy failed ($result), frame skipped")
            bitmap.recycle(); onFrame(null)
          }
        }, Handler(Looper.getMainLooper()))
        return
      } catch (e: IllegalArgumentException) {
        // Window not ready yet (mid-transition) — fall through to the canvas.
        Log.debug("PixelCopy unavailable (${e.message}), drawing the view tree instead")
        bitmap.recycle()
      }
    }
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    root.draw(Canvas(bitmap))
    finish(bitmap)
  }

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
  private fun paintMasks(rects: List<android.graphics.Rect>, bitmap: Bitmap, scale: Float) {
    if (rects.isEmpty()) return
    val canvas = Canvas(bitmap)
    val paint = Paint().apply { color = Color.rgb(38, 38, 38) }
    for (r in rects) {
      canvas.drawRect(r.left * scale - 1, r.top * scale - 1, r.right * scale + 1, r.bottom * scale + 1, paint)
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

