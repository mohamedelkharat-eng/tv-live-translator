package com.hulk.livetranslator

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class SubtitleOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var subtitleTextView: TextView
    private var isRunning = false
    private val serviceScope = CoroutineScope(Dispatchers.IO + Job())
    private val client = OkHttpClient()
    private var apiKey: String = ""

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences("HulkTranslatorPrefs", Context.MODE_PRIVATE)
        apiKey = prefs.getString("api_key", "") ?: ""

        if (!isRunning && apiKey.isNotEmpty()) {
            isRunning = true
            setupOverlayWindow()
            startAudioCaptureAndTranslate()
        }
        return START_STICKY
    }

    private fun setupOverlayWindow() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        subtitleTextView = TextView(this).apply {
            text = "جاري الاستماع للقناة والترجمة للعربية..."
            textSize = 26f
            setTextColor(Color.YELLOW)
            setBackgroundColor(Color.parseColor("#B3000000"))
            setPadding(32, 16, 32, 16)
            gravity = Gravity.CENTER
        }

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 60
        }

        windowManager.addView(subtitleTextView, params)
    }

    private fun startAudioCaptureAndTranslate() {
        serviceScope.launch {
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val bufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)

            val audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSize
            )

            audioRecord.startRecording()
            val buffer = ByteArray(bufferSize)

            while (isRunning) {
                val outputStream = ByteArrayOutputStream()
                val startTime = System.currentTimeMillis()

                while (System.currentTimeMillis() - startTime < 3000 && isRunning) {
                    val read = audioRecord.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        outputStream.write(buffer, 0, read)
                    }
                }

                val pcmData = outputStream.toByteArray()
                val wavData = addWavHeader(pcmData, sampleRate)
                processAudioChunk(wavData)
            }

            audioRecord.stop()
            audioRecord.release()
        }
    }

    private suspend fun processAudioChunk(wavBytes: ByteArray) {
        try {
            val requestBody = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file", "audio.wav",
                    wavBytes.toRequestBody("audio/wav".toMediaTypeOrNull())
                )
                .addFormDataPart("model", "whisper-1")
                .build()

            val sttRequest = Request.Builder()
                .url("https://openai.com")
                .addHeader("Authorization", "Bearer $apiKey")
                .post(requestBody)
                .build()

            val sttResponse = client.newCall(sttRequest).execute()
            val originalText = JSONObject(sttResponse.body?.string() ?: "{}").optString("text", "")

            if (originalText.isNotBlank() && originalText.length > 3) {
                val translatedText = translateToArabic(originalText)
                withContext(Dispatchers.Main) {
                    subtitleTextView.text = translatedText
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun translateToArabic(text: String): String {
        val jsonBody = JSONObject().apply {
            put("model", "gpt-4o-mini")
            put("messages", listOf(
                mapOf("role" to "system", "content" to "ترجم النص التالي فوراً إلى اللغة العربية الفصحى البسيطة بدون أي مقدمات أو شرح. إذا كان النص غير مفهوم أعد نفس النص."),
                mapOf("role" to "user", "content" to text)
            ))
        }

        val request = Request.Builder()
            .url("https://openai.com")
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(jsonBody.toString().toRequestBody("application/json".toMediaTypeOrNull()))
            .build()

        val response = client.newCall(request).execute()
        val jsonResp = JSONObject(response.body?.string() ?: "{}")
        return jsonResp.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content") ?: text
    }

    private fun addWavHeader(pcmData: ByteArray, sampleRate: Int): ByteArray {
        val totalDataLen = pcmData.size + 36
        val byteRate = sampleRate * 2
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte(); header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte(); header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        header[16] = 16; header[20] = 1; header[22] = 1
        header[24] = (sampleRate and 0xff).toByte(); header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte(); header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[32] = 2; header[34] = 16
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        header[40] = (pcmData.size and 0xff).toByte(); header[41] = ((pcmData.size shr 8) and 0xff).toByte()
        header[42] = ((pcmData.size shr 16) and 0xff).toByte(); header[43] = ((pcmData.size shr 24) and 0xff).toByte()
        return header + pcmData
    }

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        if (::subtitleTextView.isInitialized) {
            windowManager.removeView(subtitleTextView)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
