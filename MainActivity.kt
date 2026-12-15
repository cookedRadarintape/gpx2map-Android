package cooked.maalarintake.gpx2map

import android.content.ActivityNotFoundException
import android.content.Intent
import android.hardware.GeomagneticField
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPng: ByteArray? = null

    // picks a file for the page
    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        fileCallback?.onReceiveValue(uri?.let { arrayOf(it) })
        fileCallback = null
    }

    // saves the map and opens it
    private val saveMap = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val png = pendingPng
        if (uri != null && png != null) {
            contentResolver.openOutputStream(uri)?.use { it.write(png) }
            val view = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "image/png")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(view)
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, "Saved, but no app can open it", Toast.LENGTH_LONG).show()
            }
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun savePng(base64: String) = runOnUiThread {
            pendingPng = Base64.decode(base64, Base64.DEFAULT)
            saveMap.launch("map.png")
        }

        // magnetic correction in degrees at the given coordinates
        @JavascriptInterface
        fun declination(lat: Double, lon: Double): Float =
            GeomagneticField(lat.toFloat(), lon.toFloat(), 0f, System.currentTimeMillis()).declination
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val web = WebView(this)
        web.settings.javaScriptEnabled = true
        setContentView(web)
        web.addJavascriptInterface(Bridge(), "Android")
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                fileCallback = callback
                openFile.launch(arrayOf("*/*"))
                return true
            }
        }
        web.loadUrl("file:///android_asset/index.html")
    }
}
