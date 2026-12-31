package com.ghp2.btinterferencelab

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var scanner: BluetoothLeScanner? = null
    private var scanning = false
    private val permissionRequest = 41

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = try { result.device.name } catch (_: SecurityException) { null }
            val payload = JSONObject().apply {
                put("id", result.device.address)
                put("name", name ?: result.scanRecord?.deviceName ?: "BLE sin nombre")
                put("rssi", result.rssi)
                put("timestamp", System.currentTimeMillis())
                put("connectable", if (Build.VERSION.SDK_INT >= 26) result.isConnectable else JSONObject.NULL)
            }
            runOnUiThread {
                web.evaluateJavascript("window.onNativeBleResult && window.onNativeBleResult($payload)", null)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            runOnUiThread {
                web.evaluateJavascript("window.onNativeBleError && window.onNativeBleError('Error de escaneo BLE: $errorCode')", null)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(NativeBleBridge(), "AndroidBle")
        setContentView(web)
        web.loadUrl("https://bt-interference-lab.onrender.com")
        requestBlePermissions()
    }

    private fun requestBlePermissions() {
        val permissions = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), permissionRequest)
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        if (Build.VERSION.SDK_INT >= 31 &&
            (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED ||
             checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)) {
            requestBlePermissions()
            notifyError("Faltan permisos Bluetooth. Concedelos y volvé a iniciar el escaneo.")
            return
        }
        val manager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        val adapter: BluetoothAdapter? = manager.adapter
        if (adapter == null || !adapter.isEnabled) {
            notifyError("Activá Bluetooth en Android para comenzar.")
            return
        }
        scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            notifyError("El escáner BLE no está disponible en este teléfono.")
            return
        }
        try {
            scanner?.startScan(callback)
            scanning = true
            web.evaluateJavascript("window.onNativeBleStarted && window.onNativeBleStarted()", null)
        } catch (e: Exception) {
            notifyError(e.message ?: "No se pudo iniciar el escaneo.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        try { if (scanning) scanner?.stopScan(callback) } catch (_: Exception) {}
        scanning = false
        web.evaluateJavascript("window.onNativeBleStopped && window.onNativeBleStopped()", null)
    }

    private fun notifyError(message: String) {
        web.evaluateJavascript("window.onNativeBleError && window.onNativeBleError(${JSONObject.quote(message)})", null)
    }

    inner class NativeBleBridge {
        @JavascriptInterface fun startScan() { runOnUiThread { startBleScan() } }
        @JavascriptInterface fun stopScan() { runOnUiThread { stopBleScan() } }
    }

    override fun onDestroy() {
        stopBleScan()
        web.destroy()
        super.onDestroy()
    }
}
