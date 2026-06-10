package com.example.faceunlockrelayapp

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.*
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import org.tensorflow.lite.Interpreter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var cameraExecutor: ExecutorService

    private var registrationMode = false
    private var faceRegistered = false
    private var livenessPassed = false

    private var lookedLeft = false
    private var lookedRight = false

    private var faceNetInterpreter: Interpreter? = null
    private var registeredEmbedding: FloatArray? = null
    
    // Recognition threshold: Higher = more lenient, Lower = stricter
    // 1.2 is a good balance for L2-normalized FaceNet embeddings
    private val RECOGNITION_THRESHOLD = 1.2f 
    
    private var recognitionEnabled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        statusText = findViewById(R.id.statusText)

        val startButton = findViewById<Button>(R.id.startButton)
        val registerButton = findViewById<Button>(R.id.registerButton)

        cameraExecutor = Executors.newSingleThreadExecutor()

        registerButton.setOnClickListener {
            if (faceNetInterpreter == null) {
                loadFaceNetModel()
            }

            registrationMode = true
            faceRegistered = false
            livenessPassed = false
            lookedLeft = false
            lookedRight = false
            recognitionEnabled = false
            statusText.text = "Registration: look left"
            
            startButton.text = "Start Face Scan"
            startButton.setBackgroundColor(ContextCompat.getColor(this, com.google.android.material.R.color.design_default_color_primary))
        }

        startButton.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                if (!faceRegistered) {
                    statusText.text = "Please register face first"
                } else {
                    recognitionEnabled = true
                    statusText.text = "Scanning face..."
                }
                startCamera()
            } else {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.CAMERA),
                    100
                )
            }
        }
    }

    private fun loadFaceNetModel() {
        try {
            val fileDescriptor = assets.openFd("facenet.tflite")
            val inputStream = fileDescriptor.createInputStream()
            val fileChannel = inputStream.channel

            val modelBuffer: MappedByteBuffer = fileChannel.map(
                FileChannel.MapMode.READ_ONLY,
                fileDescriptor.startOffset,
                fileDescriptor.declaredLength
            )

            faceNetInterpreter = Interpreter(modelBuffer)
        } catch (e: Exception) {
            statusText.text = "FaceNet load failed"
            e.printStackTrace()
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(previewView.surfaceProvider)

            val imageAnalyzer = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            val detectorOptions = FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .enableTracking()
                .build()

            val detector = FaceDetection.getClient(detectorOptions)

            var isProcessing = false

            imageAnalyzer.setAnalyzer(cameraExecutor) { imageProxy ->
                if (isProcessing) {
                    imageProxy.close()
                    return@setAnalyzer
                }

                val mediaImage = imageProxy.image
                if (mediaImage == null) {
                    imageProxy.close()
                    return@setAnalyzer
                }

                isProcessing = true

                val image = InputImage.fromMediaImage(
                    mediaImage,
                    imageProxy.imageInfo.rotationDegrees
                )

                detector.process(image)
                    .addOnSuccessListener { faces ->
                        if (faces.isNotEmpty()) {
                            val face = faces[0]
                            val headY = face.headEulerAngleY

                            if (registrationMode) {
                                handleLivenessRegistration(headY, face, imageProxy)
                            } else if (faceRegistered && recognitionEnabled) {
                                val embedding = getEmbedding(face, imageProxy)
                                if (embedding != null && registeredEmbedding != null) {
                                    val distance = calculateDistance(embedding, registeredEmbedding!!)
                                    
                                    runOnUiThread {
                                        val startButton = findViewById<Button>(R.id.startButton)
                                        if (distance < RECOGNITION_THRESHOLD) {
                                            statusText.text = "Match! (Dist: %.2f) - Unlocked".format(distance)
                                            startButton.text = "Unlocked"
                                            startButton.setBackgroundColor(
                                                ContextCompat.getColor(this, android.R.color.holo_green_dark)
                                            )
                                        } else {
                                            statusText.text = "No Match (Dist: %.2f)".format(distance)
                                            startButton.text = "Access Denied"
                                            startButton.setBackgroundColor(
                                                ContextCompat.getColor(this, android.R.color.holo_red_dark)
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            if (recognitionEnabled) {
                                runOnUiThread { statusText.text = "No face detected" }
                            }
                        }
                    }
                    .addOnCompleteListener {
                        isProcessing = false
                        imageProxy.close()
                    }
            }

            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
            cameraProvider.unbindAll()
            try {
                cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalyzer)
            } catch (e: Exception) {
                statusText.text = "Camera not available"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun handleLivenessRegistration(headY: Float, face: Face, imageProxy: ImageProxy) {
        if (!lookedLeft) {
            runOnUiThread { statusText.text = "Registration: look left" }
            if (headY < -15) {
                lookedLeft = true
                runOnUiThread { statusText.text = "Good. Now look right" }
            }
            return
        }

        if (!lookedRight) {
            if (headY > 15) {
                lookedRight = true
                runOnUiThread { statusText.text = "Liveness OK. Look straight at camera" }
                return
            }
        }
        
        if (lookedLeft && lookedRight) {
            if (Math.abs(headY) < 5.0) { 
                val embedding = getEmbedding(face, imageProxy)
                if (embedding != null) {
                    registeredEmbedding = embedding
                    faceRegistered = true
                    livenessPassed = true
                    registrationMode = false
                    recognitionEnabled = false
                    runOnUiThread {
                        statusText.text = "Face registered! Press Start Scan"
                        val startButton = findViewById<Button>(R.id.startButton)
                        startButton.text = "Start Face Scan"
                        startButton.setBackgroundColor(ContextCompat.getColor(this, com.google.android.material.R.color.design_default_color_primary))
                    }
                }
            }
        }
    }

    private fun getEmbedding(face: Face, imageProxy: ImageProxy): FloatArray? {
        if (faceNetInterpreter == null) return null
        try {
            val bitmap = imageProxyToBitmap(imageProxy) ?: return null
            val rotatedBitmap = rotateBitmap(bitmap, imageProxy.imageInfo.rotationDegrees.toFloat())

            val boundingBox = face.boundingBox
            val left = boundingBox.left.coerceAtLeast(0)
            val top = boundingBox.top.coerceAtLeast(0)
            val width = boundingBox.width().coerceAtMost(rotatedBitmap.width - left)
            val height = boundingBox.height().coerceAtMost(rotatedBitmap.height - top)

            if (width <= 0 || height <= 0) return null
            val faceBitmap = Bitmap.createBitmap(rotatedBitmap, left, top, width, height)
            val scaledBitmap = Bitmap.createScaledBitmap(faceBitmap, 160, 160, true)

            val inputBuffer = ByteBuffer.allocateDirect(1 * 160 * 160 * 3 * 4)
            inputBuffer.order(ByteOrder.nativeOrder())
            val intValues = IntArray(160 * 160)
            scaledBitmap.getPixels(intValues, 0, 160, 0, 0, 160, 160)
            
            for (pixelValue in intValues) {
                inputBuffer.putFloat(((pixelValue shr 16 and 0xFF) - 127.5f) / 128.0f)
                inputBuffer.putFloat(((pixelValue shr 8 and 0xFF) - 127.5f) / 128.0f)
                inputBuffer.putFloat(((pixelValue and 0xFF) - 127.5f) / 128.0f)
            }

            val outputBuffer = Array(1) { FloatArray(128) }
            faceNetInterpreter?.run(inputBuffer, outputBuffer)
            
            // L2 Normalization
            return l2Normalize(outputBuffer[0])
        } catch (e: Exception) {
            return null
        }
    }

    private fun l2Normalize(embedding: FloatArray): FloatArray {
        var sum = 0.0f
        for (v in embedding) sum += v * v
        val norm = sqrt(sum.toDouble()).toFloat()
        for (i in embedding.indices) embedding[i] /= norm
        return embedding
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap? {
        val yBuffer = image.planes[0].buffer
        val uBuffer = image.planes[1].buffer
        val vBuffer = image.planes[2].buffer

        val ySize = yBuffer.remaining()
        val uSize = uBuffer.remaining()
        val vSize = vBuffer.remaining()

        val nv21 = ByteArray(ySize + uSize + vSize)
        yBuffer.get(nv21, 0, ySize)
        vBuffer.get(nv21, ySize, vSize)
        uBuffer.get(nv21, ySize + vSize, uSize)

        val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
        val out = ByteArrayOutputStream()
        yuvImage.compressToJpeg(Rect(0, 0, yuvImage.width, yuvImage.height), 100, out)
        return BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size())
    }

    private fun rotateBitmap(source: Bitmap, angle: Float): Bitmap {
        val matrix = Matrix()
        matrix.postRotate(angle)
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun calculateDistance(e1: FloatArray, e2: FloatArray): Float {
        var sum = 0.0f
        for (i in e1.indices) {
            val diff = e1[i] - e2[i]
            sum += diff * diff
        }
        return sqrt(sum.toDouble()).toFloat()
    }

    override fun onDestroy() {
        super.onDestroy()
        faceNetInterpreter?.close()
        cameraExecutor.shutdown()
    }
}
