package com.nurvpn.app.util

import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object UpdateManager {
    private const val GITHUB_API = "https://api.github.com/repos/javoxir5543/NurVPN/releases/latest"
    private const val UPDATE_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L   // NV-BATT-03

    /**
     * @param force true bo'lsa 6 soatlik cheklov chetlab o'tiladi (Sozlamalardagi qo'lda tekshirish).
     * @param onResult ok=true (tarmoq ishladi), found=true (yangi versiya topildi va dialog ko'rsatildi).
     */
    fun checkForUpdates(
        activity: Activity,
        force: Boolean = false,
        onResult: ((ok: Boolean, found: Boolean) -> Unit)? = null
    ) {
        // NV-BATT-03: har ochilishda GitHub API'ga so'rov yubormaymiz - 6 soatda bir marta.
        // NV-UPD-05: qo'lda tekshirish (force) bu cheklovni chetlab o'tadi.
        if (!force) {
            try {
                val last = activity.getSharedPreferences("main", Context.MODE_PRIVATE)
                    .getLong("upd_last_check_ms", 0L)
                val age = System.currentTimeMillis() - last
                if (age in 0L until UPDATE_CHECK_INTERVAL_MS) return
            } catch (_: Throwable) { }
        }
        Thread {
            var ok = false
            var found = false
            try {
                val conn = URL(GITHUB_API).openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/vnd.github.v3+json")
                conn.connectTimeout = 10000
                conn.readTimeout = 10000

                if (conn.responseCode == 200) {
                    ok = true
                    try {   // NV-BATT-03: vaqt FAQAT muvaffaqiyatli javobdan keyin yoziladi
                        activity.getSharedPreferences("main", Context.MODE_PRIVATE).edit()
                            .putLong("upd_last_check_ms", System.currentTimeMillis()).apply()
                    } catch (_: Throwable) { }
                    val response = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(response)
                    val latestVersion = json.getString("tag_name").replace("v", "").trim()
                    val currentVersion = getCurrentVersion(activity)

                    if (isNewerVersion(latestVersion, currentVersion)) {
                        val assets = json.getJSONArray("assets")
                        var apkUrl: String? = null
                        for (i in 0 until assets.length()) {
                            val asset = assets.getJSONObject(i)
                            if (asset.getString("name").endsWith(".apk")) {
                                apkUrl = asset.getString("browser_download_url")
                                break
                            }
                        }

                        val finalApkUrl = apkUrl
                        if (finalApkUrl != null) {
                            found = true
                            activity.runOnUiThread {
                                showUpdateDialog(activity, latestVersion, finalApkUrl)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                // Xatolik bo'lsa jimgina o'tkazib yuboramiz
            }
            if (onResult != null) {
                val fOk = ok
                val fFound = found
                activity.runOnUiThread { onResult(fOk, fFound) }
            }
        }.start()
    }

    private fun getCurrentVersion(context: Context): String {
        return try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0"
        } catch (e: Exception) { "1.0" }
    }

    /**
     * ★ FIX159: versiya qismlarini RAQAM bo'yicha ajratib olamiz.
     *
     * Avval `split(".").map { it.toIntOrNull() ?: 0 }` edi — harf
     * aralash qismni jimgina `0` ga aylantirardi:
     *
     *     "1.12.1-beta" → [1, 12, 0]   (oxirgi raqam yo'qoladi)
     *     "v1.12.2"     → [0, 12, 2]   (birinchi raqam 0)
     *
     * Endi: `"v1.12.2"` → `[1, 12, 2]`, `"1.12.1-beta"` → `[1, 12, 1]`.
     */
    private fun versionParts(v: String): List<Int> =
        Regex("\\d+").findAll(v).map { it.value.toIntOrNull() ?: 0 }.toList()

    private fun isNewerVersion(latest: String, current: String): Boolean {
        return try {
            val l = versionParts(latest)
            val c = versionParts(current)
            for (i in 0 until maxOf(l.size, c.size)) {
                val lPart = l.getOrElse(i) { 0 }
                val cPart = c.getOrElse(i) { 0 }
                if (lPart > cPart) return true
                if (lPart < cPart) return false
            }
            false
        } catch (e: Exception) { false }
    }

    private fun showUpdateDialog(activity: Activity, version: String, apkUrl: String) {
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(com.nurvpn.app.R.string.update_title))
            .setMessage(activity.getString(com.nurvpn.app.R.string.update_message, version))
            .setPositiveButton(activity.getString(com.nurvpn.app.R.string.update_btn_now)) { _, _ ->
                downloadAndInstall(activity, apkUrl)
            }
            .setNegativeButton(activity.getString(com.nurvpn.app.R.string.update_btn_later)) { _, _ ->
                // ★ FIX_V1122_AUDIT: "Keyinroq" — kutayotgan o'rnatishni tozalaymiz
                //   (aks holda `resumePendingInstall` 2 daqiqa ichida
                //   foydalanuvchi istamagan o'rnatishni boshlab yuborardi).
                cleanupInstall()
            }
            .show()
    }

    private fun downloadAndInstall(activity: Activity, apkUrl: String) {
        val progressDialog = ProgressDialog(activity).apply {
            setTitle(activity.getString(com.nurvpn.app.R.string.update_downloading))
            setMessage(activity.getString(com.nurvpn.app.R.string.update_wait))
            isIndeterminate = false
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            setCancelable(false)
            show()
        }

        Thread {
            try {
                val url = URL(apkUrl)
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.connect()

                val fileLength = conn.contentLength
                val downloadDir = activity.cacheDir
                if (!downloadDir.exists()) downloadDir.mkdirs()
                val apkFile = File(downloadDir, "update.apk")
                // ★ FIX159: eski/qoldiq APK larni tozalaymiz (joy tejaladi
                //   va buzilgan yuklab olish qayta ishlatilmasin).
                if (apkFile.exists()) apkFile.delete()
                try {
                    downloadDir.listFiles { f -> f.name.startsWith("update") }
                        ?.forEach { f -> if (f.name != apkFile.name) f.delete() }
                } catch (t: Throwable) {
                    android.util.Log.w("NurVPN-UPDATE",
                        "eski APK tozalash xatosi: ${t.message}")
                }

                // NV-LEAK-09: oqimlar xato bo'lsa ham YOPILADI (use) - fayl deskriptori / socket oqib ketmasin
                conn.inputStream.use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val data = ByteArray(4096)
                        var total: Long = 0
                        var count: Int
                        while (input.read(data).also { count = it } != -1) {
                            total += count
                            if (fileLength > 0) {
                                val progress = (total * 100 / fileLength).toInt()
                                activity.runOnUiThread {
                                    if (!activity.isFinishing && !activity.isDestroyed) {
                                        progressDialog.progress = progress
                                    }
                                }
                            }
                            output.write(data, 0, count)
                        }
                        output.flush()
                    }
                }
                try { conn.disconnect() } catch (_: Throwable) { }

                activity.runOnUiThread {
                    // ★ FIX_V1122_AUDIT: Activity yaroqli bo'lsa ishlaymiz.
                    //   Yuklab olish paytida foydalanuvchi Back bosib
                    //   chiqsa, `dismiss()` WindowLeaked beradi va
                    //   FileProvider/startActivity yiqiladi.
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    progressDialog.dismiss()
                    installApk(activity, apkFile)
                }

            } catch (e: Exception) {
                activity.runOnUiThread {
                    // ★ FIX_V1122_AUDIT: xato yo'lida ham lifecycle himoyasi.
                    try {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            progressDialog.dismiss()
                        }
                    } catch (t: Throwable) {
                        // dialog allaqachon yopilgan — e'tiborsiz
                    }
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    Toast.makeText(activity, activity.getString(com.nurvpn.app.R.string.update_error, e.message ?: ""), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // ═══════════════════════════════════════════════════════════════════
    //  ★ FIX159: «Unknown sources» ruxsatidan keyin DAVOM ETISH
    //
    //  NUQSON: `installApk()` ruxsat yo'q bo'lsa Settings'ga o'tib
    //  `return` qilardi — APK yuklangan bo'lsa ham o'rnatish
    //  boshlanmasdi. Foydalanuvchi tugmani qaytadan bosishi kerak edi.
    //
    //  YECHIM: so'rovni vaqtincha eslab qolamiz, `MainActivity.onResume`
    //  da ruxsat berilganini tekshirib AVTOMATIK davom ettiramiz.
    // ═══════════════════════════════════════════════════════════════════

    /** Rezyume oynasi: 2 daqiqa (foydalanuvchi Settings'da uzoq qolsa). */
    private const val RESUME_WINDOW_MS = 2 * 60 * 1000L

    private var pendingApk: File? = null
    private var pendingAt: Long = 0L

    /** Ruxsat so'ralayotganda APK ni eslab qolamiz. */
    private fun rememberPending(apkFile: File) {
        pendingApk = apkFile
        pendingAt = System.currentTimeMillis()
    }

    /**
     * `MainActivity.onResume()` dan chaqiriladi.
     *
     * Ruxsat berilgan bo'lsa — o'rnatishni avtomatik boshlaydi.
     * Rezyume oynasi o'tgan yoki fayl yo'q bo'lsa — tozalaydi.
     */
    fun resumePendingInstall(activity: Activity) {
        // ★ FIX_V1122_AUDIT: onResume chaqirilayotganda Activity yaroqli bo'lishi kerak.
        if (activity.isFinishing || activity.isDestroyed) return
        val apk = pendingApk ?: return
        val fresh = System.currentTimeMillis() - pendingAt <= RESUME_WINDOW_MS
        if (!fresh || !apk.exists()) {
            pendingApk = null
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.packageManager.canRequestPackageInstalls()) {
            return                      // ruxsat hali berilmagan — kutamiz
        }
        pendingApk = null               // ikki marta ishga tushmasin
        installApk(activity, apk)
    }

    /** O'rnatish dialogi ochilgach APK ni o'chirish (joy tejaladi). */
    fun cleanupInstall() {
        pendingApk = null
    }

    private fun installApk(activity: Activity, apkFile: File) {
        // ★ FIX_V1122_AUDIT: Activity tirik emas — o'rnatishni boshlash xavfli.
        if (activity.isFinishing || activity.isDestroyed) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                Toast.makeText(activity, activity.getString(com.nurvpn.app.R.string.update_unknown_sources), Toast.LENGTH_LONG).show()
                // ★ FIX159: so'rovni eslab qolamiz — foydalanuvchi ruxsat
                //   berib qaytganda `onResume` o'rnatishni DAVOM ettiradi.
                rememberPending(apkFile)
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:" + activity.packageName))
                try {
                    activity.startActivity(intent)
                } catch (e: Exception) {
                    Toast.makeText(activity,
                        activity.getString(
                            com.nurvpn.app.R.string.toast_install_error_fmt,
                            e.message),
                        Toast.LENGTH_LONG).show()
                }
                return
            }
        }

        val uri: Uri = FileProvider.getUriForFile(
            activity,
            activity.packageName + ".fileprovider",
            apkFile
        )

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        try {
            activity.startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(activity,
                activity.getString(
                    com.nurvpn.app.R.string.toast_install_error_fmt, e.message),
                Toast.LENGTH_LONG).show()
        }
    }
}
