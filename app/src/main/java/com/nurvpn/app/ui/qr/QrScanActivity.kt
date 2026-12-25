package com.nurvpn.app.ui.qr

import com.nurvpn.app.R

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.journeyapps.barcodescanner.CaptureManager
import com.journeyapps.barcodescanner.DecoratedBarcodeView

class QrScanActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_RESULT = "qr_result"
    }

    private lateinit var barcodeView: DecoratedBarcodeView
    private lateinit var capture: CaptureManager

    // NV-QR-12: galereyadagi rasm / skrinshotdan QR o'qish - TO'LIQ piksel aniqligida (kamera ko'rinishi 720p
    // bo'lgani uchun zich, uzun QR kamerada o'qilmasligi mumkin).
    private val pickImage = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri -> if (uri != null) decodeFromImage(uri) }

    private fun decodeFromImage(uri: android.net.Uri) {
        Thread {
            var text: String? = null
            try {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2500) sample *= 2
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = contentResolver.openInputStream(uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(it, null, opts)
                }
                if (bmp != null) {
                    val w = bmp.width
                    val h = bmp.height
                    val px = IntArray(w * h)
                    bmp.getPixels(px, 0, w, 0, 0, w, h)
                    bmp.recycle()
                    val src = com.google.zxing.RGBLuminanceSource(w, h, px)
                    val reader = com.google.zxing.MultiFormatReader()
                    reader.setHints(mapOf(
                        com.google.zxing.DecodeHintType.TRY_HARDER to true,
                        com.google.zxing.DecodeHintType.POSSIBLE_FORMATS to listOf(com.google.zxing.BarcodeFormat.QR_CODE),
                        com.google.zxing.DecodeHintType.CHARACTER_SET to "UTF-8"))
                    text = try {
                        reader.decodeWithState(com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(src))).text
                    } catch (_: com.google.zxing.NotFoundException) {
                        reader.reset()
                        reader.decodeWithState(com.google.zxing.BinaryBitmap(
                            com.google.zxing.common.HybridBinarizer(src.invert()))).text
                    }
                }
            } catch (_: Throwable) { }
            runOnUiThread {
                val t = text
                if (t.isNullOrEmpty()) {
                    Toast.makeText(this, R.string.nv_qr_image_fail, Toast.LENGTH_LONG).show()
                } else {
                    setResult(RESULT_OK, Intent().apply { putExtra(EXTRA_RESULT, t) })
                    finish()
                }
            }
        }.apply { name = "NurVPN-qrimg"; isDaemon = true }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_qr_scan)

        barcodeView = findViewById(R.id.barcode_scanner)
        findViewById<android.view.View>(R.id.btn_pick_image).setOnClickListener { pickImage.launch("image/*") }
        capture = CaptureManager(this, barcodeView)
        // NV-QR-12: zich (uzun) QR uchun: faqat QR_CODE, TRY_HARDER, UTF-8 va uzluksiz fokus
        val scanIntent = Intent(intent)
        scanIntent.putExtra("SCAN_FORMATS", "QR_CODE")
        scanIntent.putExtra("CHARACTER_SET", "UTF-8")
        scanIntent.putExtra("TRY_HARDER", true)
        capture.initializeFromIntent(scanIntent, savedInstanceState)
        try {
            val cs = barcodeView.barcodeView.cameraSettings
            cs.isContinuousFocusEnabled = true
            cs.isBarcodeSceneModeEnabled = true
            barcodeView.barcodeView.cameraSettings = cs
        } catch (_: Throwable) { }
        capture.decode()

        barcodeView.decodeSingle { result ->
            val text = result.text
            if (text.isNullOrEmpty()) {
                Toast.makeText(this, R.string.toast_qr_empty, Toast.LENGTH_SHORT).show()
                return@decodeSingle
            }
            val i = Intent().apply { putExtra(EXTRA_RESULT, text) }
            setResult(RESULT_OK, i)
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        capture.onResume()
    }

    override fun onPause() {
        super.onPause()
        capture.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        capture.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        capture.onSaveInstanceState(outState)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        capture.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }
}
