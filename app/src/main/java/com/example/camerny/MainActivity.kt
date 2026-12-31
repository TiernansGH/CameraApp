package com.example.camerny

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import android.hardware.camera2.*
import android.media.ImageReader
import android.media.ExifInterface
import android.media.Image
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView

// Manual mode choices: label to seconds
val SPEEDS = listOf(
    "1/1000" to 0.001, "1/500" to 0.002, "1/250" to 0.004, "1/125" to 0.008,
    "1/60" to 1.0 / 60, "1/30" to 1.0 / 30, "1/15" to 1.0 / 15, "1/8" to 0.125,
    "1/4" to 0.25, "1/2" to 0.5, "1s" to 1.0, "2s" to 2.0, "4s" to 4.0, "8s" to 8.0
)

class MainActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val manager by lazy { getSystemService(CameraManager::class.java) }
    private val id by lazy {
        manager.cameraIdList.first {
            manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] ==
                    CameraCharacteristics.LENS_FACING_BACK
        }
    }
    private val info by lazy { manager.getCameraCharacteristics(id) }

    private var view: TextureView? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var generation = 0
    private var meteredIso = 0
    private var meteredNs = 0L
    private var manual by mutableStateOf(false)
    private var secondsLeft by mutableStateOf(0)
    private var exposing by mutableStateOf(false) // true during a long shot
    private var timer: CountDownTimer? = null
    private var saved by mutableStateOf(false)
    private val hideSaved = Runnable { saved = false }
    private var chosenIso by mutableStateOf(0) // 0 means auto
    private var filter by mutableStateOf(0) // 0 none, 1 IR black and white, 2 IR false colour
    private var shotFilter = 0
    private var processing by mutableStateOf(false)
    private var raw by mutableStateOf(false) // RAW uses the manual controls, saves DNG
    private var rawReader: ImageReader? = null
    private var rawImage: Image? = null
    private var rawResult: TotalCaptureResult? = null

    // Aim drift in degrees: x is right, y is down
    private val trail = mutableStateListOf<Offset>()
    private var drift = Offset.Zero
    private var lastGyroNs = 0L
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val gyro = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (lastGyroNs != 0L) {
                val toDegrees = (e.timestamp - lastGyroNs) / 1e9f * 57.2958f
                drift += Offset(-e.values[1] * toDegrees, -e.values[0] * toDegrees)
                trail.add(drift)
            }
            lastGyroNs = e.timestamp
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }
    private var shutterNs by mutableStateOf(8_000_000L) // 1/125
    private var previewRequest: CaptureRequest.Builder? = null
    private var manualFocus by mutableStateOf(false)
    private var focus by mutableStateOf(0f) // diopters: 0 is far, higher is closer

    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) show() else finish()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) show()
        else ask.launch(Manifest.permission.CAMERA)
    }

    private fun show() {
        val max = info[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]!!.upper
        setContent {
            Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding(),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.weight(1f)) {
                    AndroidView(modifier = Modifier.aspectRatio(3f / 4f, matchHeightConstraintsFirst = true), factory = { context ->
                        TextureView(context).also {
                            view = it
                            it.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) { open(t) }
                                override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean { close(); return true }
                                override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
                                override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
                            }
                        }
                    })
                    if (manual && trail.isNotEmpty()) {
                        Canvas(Modifier.align(Alignment.TopEnd).padding(8.dp).size(96.dp)) {
                            val radius = size.minDimension / 2
                            val scale = radius / 2f // outer ring = 2 degrees
                            fun place(p: Offset): Offset {
                                val far = p.getDistance()
                                return center + (if (far > 2f) p * (2f / far) else p) * scale
                            }
                            drawCircle(Color.Black.copy(alpha = 0.5f), radius)
                            drawCircle(Color.White, radius, style = Stroke(2f))
                            drawCircle(Color.White, radius / 2, style = Stroke(1f)) // 1 degree
                            drawCircle(Color.White, 4f) // where you started
                            trail.zipWithNext { a, b -> drawLine(Color.Yellow, place(a), place(b), 3f) }
                            drawCircle(Color.Red, 8f, place(trail.last())) // where you are now
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !manual, onClick = { manual = false; raw = false; resumePreview() },
                        label = { Text("Auto", color = if (manual) Color.White else Color.Black) })
                    FilterChip(selected = manual && !raw, onClick = { manual = true; raw = false; resumePreview() },
                        label = { Text("Manual", color = if (manual && !raw) Color.Black else Color.White) })
                    FilterChip(selected = raw, onClick = { manual = true; raw = true; resumePreview() },
                        label = { Text("RAW", color = if (raw) Color.Black else Color.White) })
                }
                if (!manual) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("No filter", "IR B&W", "IR Color").forEachIndexed { index, name ->
                            FilterChip(selected = filter == index, onClick = { filter = index },
                                label = { Text(name, color = if (filter == index) Color.Black else Color.White) })
                        }
                    }
                }
                if (manual) {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SPEEDS.filter { it.second * 1e9 <= max }.forEach { (name, seconds) ->
                            val ns = (seconds * 1e9).toLong()
                            FilterChip(selected = shutterNs == ns, onClick = { shutterNs = ns; resumePreview() },
                                label = { Text(name, color = if (shutterNs == ns) Color.Black else Color.White) })
                        }
                    }
                    val isos = info[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]!!
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("ISO", color = Color.White)
                        val choices = listOf(50, 100, 200, 400, 800, 1600, 3200, 6400)
                            .filter { it >= isos.lower && it <= isos.upper }
                        (listOf(0) + choices).forEach { value ->
                            FilterChip(selected = chosenIso == value, onClick = { chosenIso = value; resumePreview() },
                                label = { Text(if (value == 0) "Auto" else "$value",
                                    color = if (chosenIso == value) Color.Black else Color.White) })
                        }
                    }
                    val nearest = info[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
                    if (nearest > 0) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (manualFocus) "Focus: far ← → near" else "Manual focus", color = Color.White, modifier = Modifier.padding(end = 8.dp))
                            Switch(manualFocus, { manualFocus = it; resumePreview() })
                        }
                        if (manualFocus) {
                            Slider(focus, { focus = it; resumePreview() }, valueRange = 0f..nearest,
                                modifier = Modifier.padding(horizontal = 24.dp))
                        }
                    }
                }
                Box(Modifier.height(32.dp), contentAlignment = Alignment.Center) {
                    if (exposing) Text(if (secondsLeft > 0) "Hold still... $secondsLeft s left" else "Hold still... finishing",
                        color = Color.Yellow)
                    else if (processing) Text("Processing...", color = Color.Yellow)
                    else if (saved) Text("Saved", color = Color.Green)
                }
                Button(onClick = { capture() }, modifier = Modifier.padding(bottom = 16.dp)) { Text("Capture") }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun open(texture: SurfaceTexture) {
        close()
        val mine = generation
        texture.setDefaultBufferSize(1440, 1080)
        val preview = Surface(texture)
        val size = info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
            .getOutputSizes(ImageFormat.JPEG)
            .filter { it.width * 3 == it.height * 4 }
            .maxBy { it.width * it.height }
        val photos = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        photos.setOnImageAvailableListener({ save(it) }, main)
        reader = photos
        val rawSize = info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
            .getOutputSizes(ImageFormat.RAW_SENSOR)!!.maxBy { it.width * it.height }
        val raws = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2)
        raws.setOnImageAvailableListener({ rawImage?.close(); rawImage = it.acquireNextImage(); saveRaw() }, main)
        rawReader = raws

        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (mine != generation) return camera.close()
                device = camera
                camera.createCaptureSession(listOf(preview, photos.surface, raws.surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (mine != generation) return
                            session = s
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            request.addTarget(preview)
                            previewRequest = request
                            resumePreview()
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) = toast("Setup failed")
                    }, main)
            }
            override fun onDisconnected(camera: CameraDevice) = close()
            override fun onError(camera: CameraDevice, error: Int) { close(); toast("Camera error $error") }
        }, main)
    }

    // remembers what auto exposure chose, so we can work out the ISO
    private val meter = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            if (result[CaptureResult.CONTROL_AE_MODE] == CaptureResult.CONTROL_AE_MODE_OFF) return
            meteredIso = result[CaptureResult.SENSOR_SENSITIVITY] ?: meteredIso
            meteredNs = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: meteredNs
        }
    }

    private fun capture() {
        val s = session ?: return
        if (exposing || processing) return // ignore taps while busy
        shotFilter = if (manual) 0 else filter
        saved = false
        trail.clear()
        drift = Offset.Zero
        lastGyroNs = 0L
        if (!manual) return captureAuto(s)
        if (meteredIso == 0) return toast("Still metering, try again")
        val isoRange = info[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]!!
        val times = info[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]!!
        val time = shutterNs.coerceIn(times.lower, times.upper)
        val iso = if (chosenIso != 0) chosenIso else
            (meteredIso.toDouble() * meteredNs / time).toInt().coerceIn(isoRange.lower, isoRange.upper)

        val request = device!!.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL)
        request.addTarget(if (raw) rawReader!!.surface else reader!!.surface)
        rawImage?.close(); rawImage = null; rawResult = null
        if (raw) request.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
            CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        request.set(CaptureRequest.CONTROL_ENABLE_ZSL, false) // don't reuse an old preview frame
        request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, time)
        request.set(CaptureRequest.SENSOR_FRAME_DURATION, time.coerceAtLeast(33_333_333L))
        request.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        request.set(CaptureRequest.JPEG_ORIENTATION, info[CameraCharacteristics.SENSOR_ORIENTATION]!!)
        applyFocus(request)
        request.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        s.stopRepeating() // pause the preview so it can't limit the shutter
        if (time >= 1_000_000_000L) startCountdown(time / 1_000_000) // starts on tap
        s.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                stopCountdown()
                if (r.get(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE) ==
                    CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON) { rawResult = result; saveRaw() }
                resumePreview()
            }
            override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                stopCountdown()
                toast("Capture failed")
                resumePreview()
            }
        }, main)
    }

    private fun startCountdown(millis: Long) {
        stopCountdown()
        exposing = true
        sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensors.registerListener(gyro, it, SensorManager.SENSOR_DELAY_GAME, main)
        }
        secondsLeft = ((millis + 999) / 1000).toInt()
        timer = object : CountDownTimer(millis, 100) {
            override fun onTick(remaining: Long) { secondsLeft = ((remaining + 999) / 1000).toInt() }
            override fun onFinish() { secondsLeft = 0 }
        }.start()
    }

    private fun stopCountdown() {
        timer?.cancel()
        timer = null
        secondsLeft = 0
        exposing = false
        sensors.unregisterListener(gyro)
    }

    private fun applyFocus(request: CaptureRequest.Builder) {
        if (manual && manualFocus) {
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            request.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
        } else {
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
    }

    // the picture and its details arrive separately, so wait for both
    private fun saveRaw() {
        val image = rawImage ?: return
        val result = rawResult ?: return
        rawImage = null
        rawResult = null
        val turn = when (info[CameraCharacteristics.SENSOR_ORIENTATION]) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "camerny_${System.currentTimeMillis()}.dng")
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/CamerNy")
        }
        Thread { // DNG files are big, so write off the main thread
            try {
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                contentResolver.openOutputStream(uri)!!.use { out ->
                    DngCreator(info, result).setOrientation(turn).use { it.writeImage(out, image) }
                }
                main.post { showSaved() }
            } catch (e: Exception) {
                main.post { toast("RAW save failed") }
            } finally {
                image.close()
            }
        }.start()
    }

    private fun showSaved() {
        saved = true
        main.removeCallbacks(hideSaved)
        main.postDelayed(hideSaved, 2000)
    }

    // with a fixed ISO, make the preview match the brightness of the photo
    private fun applyPreviewExposure(request: CaptureRequest.Builder) {
        if (!manual || chosenIso == 0) {
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            return
        }
        val isoRange = info[CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE]!!
        val times = info[CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE]!!
        val wanted = shutterNs.coerceIn(times.lower, times.upper)
        // keep the preview moving: cap at 1/15 s and raise preview ISO to make up for it
        val time = wanted.coerceAtMost(66_666_666L)
        val iso = (chosenIso.toDouble() * wanted / time).coerceAtMost(isoRange.upper.toDouble()).toInt()
        request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        request.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceAtLeast(isoRange.lower))
        request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, time)
        request.set(CaptureRequest.SENSOR_FRAME_DURATION, time.coerceAtLeast(33_333_333L))
    }

    private fun captureAuto(s: CameraCaptureSession) {
        val request = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        request.addTarget(reader!!.surface)
        request.set(CaptureRequest.JPEG_ORIENTATION, info[CameraCharacteristics.SENSOR_ORIENTATION]!!)
        s.capture(request.build(), null, main)
    }

    private fun resumePreview() {
        if (exposing) return // don't restart the preview during a long shot
        val request = previewRequest ?: return
        applyFocus(request)
        applyPreviewExposure(request)
        session?.setRepeatingRequest(request.build(), meter, main)
    }

    private fun save(source: ImageReader) {
        val bytes = source.acquireNextImage()?.use { image ->
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } ?: return
        val chosen = shotFilter
        if (chosen == 0) return writeJpeg(bytes)
        processing = true
        Thread {
            try {
                val result = infrared(bytes, chosen == 2)
                main.post { processing = false; writeJpeg(result) }
            } catch (e: Throwable) { // includes running out of memory
                main.post { processing = false; toast("Filter failed") }
            }
        }.start()
    }

    // imitates infrared from the visible colours
    private fun infrared(bytes: ByteArray, colour: Boolean): ByteArray {
        val turn = when (ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val options = BitmapFactory.Options().apply { inMutable = true }
        var image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)!!
        val row = IntArray(image.width)
        val random = java.util.Random()
        for (y in 0 until image.height) {
            image.getPixels(row, 0, image.width, 0, y, image.width, 1)
            for (x in row.indices) {
                val r = row[x] shr 16 and 255
                val g = row[x] shr 8 and 255
                val b = row[x] and 255
                row[x] = if (colour) {
                    val leaf = maxOf(0, g - (r + b) / 2) // how green it is
                    val sky = maxOf(0, b - maxOf(r, g)) // how blue it is
                    android.graphics.Color.rgb(
                        (r + leaf * 5 / 2 - sky * 3 / 10).coerceIn(0, 255),
                        (g - leaf * 4 / 5 - sky / 10).coerceIn(0, 255),
                        (b + leaf / 2).coerceIn(0, 255))
                } else {
                    // greens go bright, blues go dark, plus a little grain
                    val v = ((r * 4 + g * 16 - b * 10) / 10 + random.nextInt(13) - 6).coerceIn(0, 255)
                    android.graphics.Color.rgb(v, v, v)
                }
            }
            image.setPixels(row, 0, image.width, 0, y, image.width, 1)
        }
        if (!colour) { // soft glow: blend a blurred copy over the picture
            val small = Bitmap.createScaledBitmap(image, image.width / 16, image.height / 16, true)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                alpha = 70
            }
            android.graphics.Canvas(image).drawBitmap(small, null,
                android.graphics.Rect(0, 0, image.width, image.height), paint)
        }
        if (turn != 0f) {
            image = Bitmap.createBitmap(image, 0, 0, image.width, image.height,
                Matrix().apply { postRotate(turn) }, true)
        }
        val out = ByteArrayOutputStream()
        image.compress(Bitmap.CompressFormat.JPEG, 95, out)
        return out.toByteArray()
    }

    private fun writeJpeg(bytes: ByteArray) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "camerny_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/CamerNy")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        showSaved()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun close() {
        generation++
        stopCountdown()
        session = null
        device?.close(); device = null
        reader?.close(); reader = null
        rawImage?.close(); rawImage = null; rawResult = null
        rawReader?.close(); rawReader = null
    }

    override fun onResume() {
        super.onResume()
        view?.takeIf { it.isAvailable }?.let { open(it.surfaceTexture!!) }
    }

    override fun onPause() {
        close()
        super.onPause()
    }
}