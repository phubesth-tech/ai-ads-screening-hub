package com.cockpit.remote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.hardware.ConsumerIrManager
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var irEngine: IrProtocolEngine
    private lateinit var lgClient: LgWebOsClient
    private var vibrator: Vibrator? = null

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#04060B")
        window.navigationBarColor = Color.parseColor("#04060B")

        val irManager = getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        irEngine = IrProtocolEngine(irManager)
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

        lgClient = LgWebOsClient(
            onStatusChange = { connected, status, key ->
                runOnUiThread {
                    val s = JSONObject.quote(status)
                    val k = JSONObject.quote(key)
                    webView.evaluateJavascript("window.onLgWifiStatus && window.onLgWifiStatus($connected, $s, $k);", null)
                }
            },
            onDiscovered = { tvJson ->
                runOnUiThread {
                    val q = JSONObject.quote(tvJson)
                    webView.evaluateJavascript("window.onLgTvDiscovered && window.onLgTvDiscovered($q);", null)
                }
            }
        )

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#04060B"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.mediaPlaybackRequiresUserGesture = false

            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()

            addJavascriptInterface(IrBridge(irEngine, vibrator), "AndroidIR")
            addJavascriptInterface(LgBridge(lgClient), "AndroidLG")
            loadUrl("file:///android_asset/index.html")
        }

        setContentView(webView)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ if(window.handleAndroidBack) return window.handleAndroidBack(); return false; })()"
                ) { handled ->
                    if (handled != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    override fun onDestroy() {
        super.onDestroy()
        lgClient.disconnect()
    }

    class IrBridge(private val engine: IrProtocolEngine, private val vibrator: Vibrator?) {
        @JavascriptInterface fun hasIrEmitter(): Boolean = engine.hasEmitter()
        @JavascriptInterface fun getFrequencies(): String = engine.getFrequencies()

        @JavascriptInterface
        fun vibrateTick(ms: Int) {
            try {
                vibrator?.vibrate(VibrationEffect.createOneShot(ms.coerceIn(5, 70).toLong(), VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (_: Exception) {}
        }

        @JavascriptInterface fun transmitRaw(freqHz: Int, rawData: String): String = engine.transmitRaw(freqHz, rawData)
        @JavascriptInterface fun transmitProntoHex(prontoHex: String): String = engine.transmitProntoHex(prontoHex)
        @JavascriptInterface fun transmitBroadlinkBase64(b64: String): String = engine.transmitBroadlinkBase64(b64)
        @JavascriptInterface fun transmit32Bit(protocol: String, hexCode: String): String = engine.transmit32BitMsb(protocol, hexCode)
        @JavascriptInterface fun transmitFlipperParsed(protocol: String, addressHex: String, commandHex: String): String =
            engine.transmitFlipperParsed(protocol, addressHex, commandHex)
        @JavascriptInterface fun transmitSonySirc(address: Int, command: Int, bits: Int): String =
            engine.sendSonySirc(address, command, bits)
        @JavascriptInterface fun sendAcState(brand: String, power: Boolean, tempC: Int, mode: String, fan: Int, swing: Boolean): String =
            engine.sendAcState(brand, power, tempC, mode, fan, swing)
    }

    class LgBridge(private val lg: LgWebOsClient) {
        @JavascriptInterface fun connect(ip: String, useSsl: Boolean, key: String) = lg.connect(ip, useSsl, key)
        @JavascriptInterface fun disconnect() = lg.disconnect()
        @JavascriptInterface fun isConnected(): Boolean = lg.isConnected()
        @JavascriptInterface fun discoverTvs() = lg.discoverTvs()
        @JavascriptInterface fun sendCommand(uri: String, payloadJson: String): Boolean = lg.sendCommand(uri, payloadJson)
        @JavascriptInterface fun sendButton(name: String): Boolean = lg.sendButton(name)
        @JavascriptInterface fun insertText(text: String, replace: Boolean): Boolean = lg.insertText(text, replace)
        @JavascriptInterface fun clearAndInsertText(text: String, hitEnter: Boolean): Boolean = lg.clearAndInsertText(text, hitEnter)
        @JavascriptInterface fun sendEnter(): Boolean = lg.sendEnter()
        @JavascriptInterface fun deleteChars(count: Int): Boolean = lg.deleteChars(count)
        @JavascriptInterface fun launchYouTubeSearch(query: String): Boolean = lg.launchYouTubeSearch(query)
    }
}
