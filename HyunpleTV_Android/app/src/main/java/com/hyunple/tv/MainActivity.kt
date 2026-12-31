package com.hyunple.tv

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var browserWebView: WebView
    private val mediaPort = 18765

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runRoot(
            "settings put global policy_control immersive.full=*\n" +
            "settings put secure location_mode 3\n" +
            "pm grant com.hyunple.tv android.permission.ACCESS_FINE_LOCATION 2>/dev/null\n" +
            "pm grant com.hyunple.tv android.permission.ACCESS_COARSE_LOCATION 2>/dev/null"
        )
        startLocalMediaServer()
        startRemoteControlServer()
        applyBootAnimationIfNeeded()

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = true
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            addJavascriptInterface(TvBridge(this@MainActivity), "TvOS")
            loadUrl("file:///android_asset/index.html")
        }
        val rootLayout = android.widget.FrameLayout(this)
        rootLayout.addView(webView, android.widget.FrameLayout.LayoutParams(-1, -1))
        browserWebView = WebView(this).apply {
            visibility = android.view.View.GONE
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.userAgentString = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    val safe = (url ?: "").replace("'", "\\'")
                    webView.evaluateJavascript("if(window.onNativeBrowserUrl) window.onNativeBrowserUrl('$safe');", null)
                }
            }
        }
        val bParams = android.widget.FrameLayout.LayoutParams(-1, -1)
        bParams.topMargin = (58 * resources.displayMetrics.density).toInt()
        rootLayout.addView(browserWebView, bParams)
        setContentView(rootLayout)
        window.decorView.post { hideSystemUI() }
    }

    override fun onResume() {
        super.onResume()
        window.decorView.post { hideSystemUI() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUI()
    }

    private fun hideSystemUI() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.let {
                    it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION)
            }
        } catch (_: Exception) {}
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val keyName = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> "ArrowLeft"
                KeyEvent.KEYCODE_DPAD_RIGHT -> "ArrowRight"
                KeyEvent.KEYCODE_DPAD_UP -> "ArrowUp"
                KeyEvent.KEYCODE_DPAD_DOWN -> "ArrowDown"
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> "Enter"
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> "Escape"
                else -> null
            }
            if (keyName != null) {
                webView.evaluateJavascript("if(window.handleTvKey) window.handleTvKey('$keyName');", null)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun runRoot(script: String): String {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su"))
            p.outputStream.bufferedWriter().use {
                it.write("export PATH=/system/bin:/system/xbin:/sbin:/data/adb/magisk:\$PATH\n")
                it.write(script)
                it.write("\nexit\n")
                it.flush()
            }
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out
        } catch (e: Exception) { "" }
    }

    private fun startLocalMediaServer() {
        Thread {
            try {
                val server = ServerSocket(mediaPort)
                while (true) {
                    val client = server.accept()
                    Thread { handleStreamClient(client) }.start()
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun handleStreamClient(socket: Socket) {
        try {
            val input = socket.getInputStream().bufferedReader()
            val reqLine = input.readLine() ?: return
            var rangeHeader: String? = null
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) rangeHeader = line.substring(6).trim()
            }
            val rawPath = reqLine.split(" ").getOrNull(1)?.substringAfter("path=") ?: return
            val filePath = URLDecoder.decode(rawPath, "UTF-8")
            val totalLen = runRoot("stat -c %s \"$filePath\"").trim().toLongOrNull() ?: 0L
            if (totalLen <= 0L) { socket.close(); return }

            val ext = filePath.substringAfterLast('.', "").lowercase()
            val mime = when (ext) {
                "mp4", "m4v" -> "video/mp4"
                "webm" -> "video/webm"
                "mkv" -> "video/x-matroska"
                "avi" -> "video/x-msvideo"
                "mov" -> "video/quicktime"
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                else -> "application/octet-stream"
            }

            var start = 0L
            var end = totalLen - 1
            var isPartial = false
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                isPartial = true
                val parts = rangeHeader.removePrefix("bytes=").split("-")
                start = parts[0].toLongOrNull() ?: 0L
                if (parts.size > 1 && parts[1].isNotEmpty()) end = parts[1].toLongOrNull() ?: (totalLen - 1)
            }
            val chunkLen = (end - start + 1).coerceAtMost(8 * 1024 * 1024L)
            end = start + chunkLen - 1

            val out = socket.getOutputStream()
            val status = if (isPartial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
            val headers = buildString {
                append("$status\r\nContent-Type: $mime\r\nAccept-Ranges: bytes\r\nContent-Length: $chunkLen\r\n")
                if (isPartial) append("Content-Range: bytes $start-$end/$totalLen\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(headers.toByteArray())

            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "dd if=\"$filePath\" bs=65536 skip=${start / 65536} count=${(chunkLen / 65536) + 2} 2>/dev/null"))
            val procIn = proc.inputStream
            val skipRemain = start % 65536
            if (skipRemain > 0) procIn.skip(skipRemain)

            val buf = ByteArray(32768)
            var sent = 0L
            while (sent < chunkLen) {
                val r = procIn.read(buf, 0, minOf(buf.size.toLong(), chunkLen - sent).toInt())
                if (r <= 0) break
                out.write(buf, 0, r)
                sent += r
            }
            out.flush()
            proc.destroy()
            socket.close()
        } catch (_: Exception) {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    
    private fun startRemoteControlServer() {
        Thread {
            try {
                val server = ServerSocket(8766)
                while (true) {
                    val client = server.accept()
                    Thread { handleRemoteClient(client) }.start()
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun handleRemoteClient(socket: Socket) {
        try {
            val br = socket.getInputStream().bufferedReader()
            val req = br.readLine() ?: return
            while (true) {
                val line = br.readLine() ?: break
                if (line.isEmpty()) break
            }
            val path = req.split(" ").getOrNull(1) ?: "/"
            val out = socket.getOutputStream()
            if (path.startsWith("/key?c=")) {
                val code = path.substringAfter("c=").substringBefore("&").toIntOrNull() ?: 0
                if (code > 0) runRoot("input keyevent $code")
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\nok".toByteArray())
            } else if (path.startsWith("/text?t=")) {
                val txt = URLDecoder.decode(path.substringAfter("t="), "UTF-8").replace("'", "").replace("\"", "")
                if (txt.isNotEmpty()) runRoot("input text \"$txt\"")
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\nok".toByteArray())
            } else {
                val html = assets.open("remote.html").bufferedReader().use { it.readText() }
                val bytes = html.toByteArray(Charsets.UTF_8)
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=UTF-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(bytes)
            }
            out.flush()
            socket.close()
        } catch (_: Exception) { try { socket.close() } catch (_: Exception) {} }
    }

    private fun applyBootAnimationIfNeeded() {
        Thread {
            try {
                val ver = packageManager.getPackageInfo(packageName, 0).versionName ?: return@Thread
                val cur = runRoot("cat /data/adb/hyunple_bootanim.ver 2>/dev/null").trim()
                if (cur == ver) return@Thread
                val tmp = File(cacheDir, "bootanimation.zip")
                assets.open("bootanimation.zip").use { inp -> FileOutputStream(tmp).use { out -> inp.copyTo(out) } }
                val m = "/data/adb/modules/hyunple_bootanim"
                val cmd = "mkdir -p $m/system/product/media $m/system/media && " +
                    "cp \"${tmp.absolutePath}\" $m/system/product/media/bootanimation.zip && " +
                    "cp \"${tmp.absolutePath}\" $m/system/media/bootanimation.zip && " +
                    "chmod 644 $m/system/product/media/bootanimation.zip $m/system/media/bootanimation.zip && " +
                    "printf 'id=hyunple_bootanim\\nname=Hyunple Boot\\nversion=$ver\\nversionCode=1\\nauthor=Hyunple\\ndescription=OTA Boot\\n' > $m/module.prop && " +
                    "printf '$ver' > /data/adb/hyunple_bootanim.ver"
                runRoot(cmd)
            } catch (_: Exception) {}
        }.start()
    }

    inner class TvBridge(private val ctx: Context) {
        private var pendingApkUrl: String = ""
        private var pendingVersion: String = ""

        @JavascriptInterface
        fun execRoot(cmd: String): String = runRoot(cmd)

        @JavascriptInterface
        fun rebootDevice() {
            Thread { runRoot("svc power reboot || reboot") }.start()
        }

        @JavascriptInterface
        fun shutdownDevice() {
            Thread { runRoot("svc power shutdown || reboot -p") }.start()
        }

        @JavascriptInterface
        fun isSetupDone(): Boolean = runRoot("[ -f /data/adb/hyunple_tv_setup.done ] && echo 1 || echo 0").trim() == "1"
        @JavascriptInterface fun setSetupDone(d: Boolean) { runRoot(if (d) "touch /data/adb/hyunple_tv_setup.done" else "rm -f /data/adb/hyunple_tv_setup.done") }
        @JavascriptInterface fun getRemoteUrls(): String {
            val wIp = runRoot("ip -4 addr show wlan0 | awk '/inet /{print $2}' | cut -d/ -f1").trim()
            val tsIp = runRoot("ip -4 addr show tun0 | awk '/inet /{print $2}' | cut -d/ -f1").trim()
            val list = ArrayList<String>()
            if (wIp.isNotEmpty()) list.add("http://$wIp:8766")
            if (tsIp.isNotEmpty()) list.add("http://$tsIp:8766 (Tailscale)")
            return if (list.isEmpty()) "네트워크 연결 필요" else list.joinToString("  /  ")
        }
        @JavascriptInterface fun getVersion(): String = packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.6"
        @JavascriptInterface fun installApkFromUrl(urlStr: String) {
            Thread {
                try {
                    val fileName = urlStr.substringAfterLast("/").ifBlank { "update.apk" }
                    runOnUiThread { webView.evaluateJavascript("if(window.onUpdateProgress) window.onUpdateProgress('$fileName', 10);", null) }
                    val outFile = File(cacheDir, "ota_update.apk")
                    if (outFile.exists()) outFile.delete()

                    val conn = URL(urlStr).openConnection()
                    conn.connectTimeout = 10000
                    conn.readTimeout = 20000
                    val total = conn.contentLength.toLong()

                    conn.getInputStream().use { inp ->
                        FileOutputStream(outFile).use { out ->
                            val buf = ByteArray(16384)
                            var sum = 0L
                            var lastP = 10
                            var n: Int
                            while (inp.read(buf).also { n = it } != -1) {
                                out.write(buf, 0, n)
                                sum += n
                                val p = if (total > 0) (10 + (sum * 85 / total)).toInt().coerceIn(10, 95)
                                        else (10 + (sum / 100000L).toInt()).coerceIn(10, 95)
                                if (p != lastP) {
                                    lastP = p
                                    runOnUiThread { webView.evaluateJavascript("if(window.onUpdateProgress) window.onUpdateProgress('$fileName', $p);", null) }
                                }
                            }
                        }
                    }

                    runOnUiThread { webView.evaluateJavascript("if(window.onUpdateProgress) window.onUpdateProgress('$fileName', 100);", null) }
                    val pi = packageManager.packageInstaller
                    val params = android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                    params.setAppPackageName(packageName)
                    val sessionId = pi.createSession(params)
                    val session = pi.openSession(sessionId)
                    outFile.inputStream().use { inp ->
                        session.openWrite("base.apk", 0, outFile.length()).use { out ->
                            inp.copyTo(out)
                            session.fsync(out)
                        }
                    }
                    val intent = android.content.Intent(this@MainActivity, OtaRestartReceiver::class.java).apply { action = "com.hyunple.tv.OTA_DONE" }
                    val piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
                    val pendingIntent = android.app.PendingIntent.getBroadcast(this@MainActivity, sessionId, intent, piFlags)
                    session.commit(pendingIntent.intentSender)
                    session.close()
                } catch (_: Exception) {}
            }.start()
        }


        @JavascriptInterface
        fun getBrightness(): Int = runRoot("settings get system screen_brightness").trim().toIntOrNull() ?: 128

        @JavascriptInterface
        fun setBrightness(v: Int) {
            val valClamped = v.coerceIn(10, 255)
            runRoot("settings put system screen_brightness_mode 0\nsettings put system screen_brightness $valClamped")
        }

        @JavascriptInterface
        fun scanWifi(): String {
            val arr = JSONArray()
            val seen = HashSet<String>()
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                if (!wm.isWifiEnabled) runRoot("svc wifi enable")
                @Suppress("DEPRECATION")
                wm.startScan()
                @SuppressLint("MissingPermission")
                val results = wm.scanResults
                val curSsid = wm.connectionInfo?.ssid?.replace("\"", "") ?: ""
                for (sr in results) {
                    val ssid = sr.SSID ?: ""
                    if (ssid.isBlank() || seen.contains(ssid)) continue
                    seen.add(ssid)
                    arr.put(JSONObject().apply {
                        put("ssid", ssid)
                        put("level", sr.level)
                        put("secured", sr.capabilities.contains("WPA") || sr.capabilities.contains("WEP"))
                        put("connected", ssid == curSsid)
                    })
                }
            } catch (_: Exception) {}

            if (arr.length() == 0) {
                runRoot("cmd wifi start-scan")
                val out = runRoot("cmd wifi list-scan-results")
                for (line in out.lines().drop(1)) {
                    val cols = line.trim().split(Regex("\\s{2,}"))
                    if (cols.size >= 4) {
                        val ssid = cols[3].trim()
                        if (ssid.isNotBlank() && !seen.contains(ssid)) {
                            seen.add(ssid)
                            arr.put(JSONObject().apply {
                                put("ssid", ssid)
                                put("level", cols[2].toIntOrNull() ?: -60)
                                put("secured", line.contains("WPA") || line.contains("WEP"))
                                put("connected", false)
                            })
                        }
                    }
                }
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun connectWifi(ssid: String, password: String) {
            Thread {
                runRoot("svc wifi enable")
                if (password.isBlank()) {
                    runRoot("cmd wifi connect-network \"$ssid\" open")
                } else {
                    runRoot("cmd wifi connect-network \"$ssid\" wpa2 \"$password\"")
                }
            }.start()
        }

        @JavascriptInterface
        fun getStorageRoots(): String {
            val arr = JSONArray()
            arr.put(JSONObject().apply {
                put("name", "내장 저장공간")
                put("path", "/sdcard")
                put("usb", false)
            })
            val usbDirs = runRoot("ls -1 /mnt/media_rw 2>/dev/null").lines().filter { it.isNotBlank() }
            for (d in usbDirs) {
                arr.put(JSONObject().apply {
                    put("name", "USB 외장 드라이브 ($d)")
                    put("path", "/mnt/media_rw/$d")
                    put("usb", true)
                })
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun listMedia(dirPath: String): String {
            val videoExts = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "ts", "wmv", "flv")
            val imageExts = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
            val arr = JSONArray()
            val lines = runRoot("ls -1Ap \"$dirPath\" 2>/dev/null").lines()
            for (raw in lines) {
                if (raw.isBlank() || raw.startsWith(".")) continue
                val isDir = raw.endsWith("/")
                val name = if (isDir) raw.dropLast(1) else raw
                val fullPath = "$dirPath/$name"
                if (isDir) {
                    arr.put(JSONObject().apply { put("name", name); put("path", fullPath); put("type", "dir") })
                } else {
                    val ext = name.substringAfterLast('.', "").lowercase()
                    val mType = when {
                        videoExts.contains(ext) -> "video"
                        imageExts.contains(ext) -> "image"
                        else -> null
                    }
                    if (mType != null) {
                        arr.put(JSONObject().apply {
                            put("name", name); put("path", fullPath); put("type", mType)
                            put("url", "http://127.0.0.1:$mediaPort/stream?path=" + URLEncoder.encode(fullPath, "UTF-8"))
                        })
                    }
                }
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun getStatus(): String {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val isOnline = cm.activeNetwork != null
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val vol = (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100) / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val usbCount = runRoot("ls -1 /mnt/media_rw 2>/dev/null").lines().count { it.isNotBlank() }
            return JSONObject().apply {
                put("online", isOnline); put("volume", vol); put("usbCount", usbCount)
            }.toString()
        }

        @JavascriptInterface
        fun setVolume(pct: Int) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, (pct.coerceIn(0, 100) * max) / 100, 0)
        }

        @JavascriptInterface
        fun checkGithubUpdate(repo: String) {
            Thread {
                try {
                    if (repo.isBlank() || !repo.contains("/") || repo.startsWith("YOUR_ID")) {
                        runOnUiThread { webView.evaluateJavascript("if(window.onNoUpdate) window.onNoUpdate();", null) }
                        return@Thread
                    }
                    val conn = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
                    conn.setRequestProperty("Accept", "application/vnd.github+json")
                    conn.connectTimeout = 4000
                    conn.readTimeout = 4000
                    if (conn.responseCode != 200) {
                        runOnUiThread { webView.evaluateJavascript("if(window.onNoUpdate) window.onNoUpdate();", null) }
                        return@Thread
                    }
                    val json = JSONObject(conn.inputStream.bufferedReader().readText())
                    val latestTag = json.optString("tag_name").removePrefix("v")
                    val currentVer = getVersion().removePrefix("v")
                    if (latestTag.isBlank() || !isNewerVersion(latestTag, currentVer)) {
                        runOnUiThread { webView.evaluateJavascript("if(window.onNoUpdate) window.onNoUpdate();", null) }
                        return@Thread
                    }
                    val assets = json.optJSONArray("assets") ?: return@Thread
                    var apkUrl = ""
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url")
                            break
                        }
                    }
                    if (apkUrl.isBlank()) {
                        runOnUiThread { webView.evaluateJavascript("if(window.onNoUpdate) window.onNoUpdate();", null) }
                        return@Thread
                    }
                    pendingApkUrl = apkUrl
                    pendingVersion = latestTag
                    runOnUiThread {
                        webView.evaluateJavascript("if(window.onUpdateAvailable) window.onUpdateAvailable('$latestTag');", null)
                    }
                } catch (_: Exception) {
                    runOnUiThread { webView.evaluateJavascript("if(window.onNoUpdate) window.onNoUpdate();", null) }
                }
            }.start()
        }

        @JavascriptInterface
        fun startPendingUpdate() {
            Thread {
                try {
                    if (pendingApkUrl.isBlank()) return@Thread
                    val apkFile = File(cacheDir, "hyunple_update.apk")
                    if (apkFile.exists()) apkFile.delete()
                    val fileName = pendingApkUrl.substringAfterLast("/").ifBlank { "hyunple_update.apk" }
                    val conn = URL(pendingApkUrl).openConnection() as HttpURLConnection
                    conn.connectTimeout = 5000
                    conn.readTimeout = 10000
                    val total = conn.contentLengthLong.coerceAtLeast(1L)
                    var downloaded = 0L

                    conn.inputStream.use { input ->
                        FileOutputStream(apkFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            var lastPct = -1
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    runOnUiThread {
                                        webView.evaluateJavascript(
                                            "if(window.onUpdateProgress)window.onUpdateProgress('$fileName',$pct);",
                                            null
                                        )
                                    }
                                }
                            }
                        }
                    }
                    val res = runRoot("pm install -r \"${apkFile.absolutePath}\"")
                    if (res.contains("Success")) {
                        runRoot("am start -n com.hyunple.tv/.MainActivity")
                    } else {
                        runOnUiThread { webView.evaluateJavascript("if(window.onUpdateFailed)window.onUpdateFailed();", null) }
                    }
                } catch (_: Exception) {
                    runOnUiThread { webView.evaluateJavascript("if(window.onUpdateFailed)window.onUpdateFailed();", null) }
                }
            }.start()
        }
    }

    private fun isNewerVersion(latest: String, current: String): Boolean {
        val l = latest.split(".").map { it.toIntOrNull() ?: 0 }
        val c = current.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(l.size, c.size)) {
            val lv = l.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (lv > cv) return true
            if (lv < cv) return false
        }
        return false
    }

}
