package com.ghp2.btinterferencelab

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.os.ParcelUuid
import java.util.UUID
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
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertising = false
    private var advertiseStartPending = false
    private var advertiseStopRequested = false
    private val advertiseUuid = ParcelUuid(UUID.fromString("7a1e0001-6d5b-4f3a-9a7c-1e2d3c4b5a60"))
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

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            runOnUiThread {
                if (advertiseStopRequested) {
                    try { advertiser?.stopAdvertising(this) } catch (_: Exception) {}
                    advertising = false
                    advertiseStartPending = false
                    advertiseStopRequested = false
                    web.evaluateJavascript("window.onNativeAdvertiseStopped && window.onNativeAdvertiseStopped()", null)
                } else {
                    advertising = true
                    advertiseStartPending = false
                    web.evaluateJavascript("window.onNativeAdvertiseStarted && window.onNativeAdvertiseStarted()", null)
                }
            }
        }
        override fun onStartFailure(errorCode: Int) {
            advertising = false
            advertiseStartPending = false
            advertiseStopRequested = false
            val msg = JSONObject.quote("No se pudo iniciar el anuncio BLE (código $errorCode). Verificá que Bluetooth esté activo y que ninguna otra app esté usando el anunciante.")
            runOnUiThread { web.evaluateJavascript("window.onNativeAdvertiseError && window.onNativeAdvertiseError($msg)", null) }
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
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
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

    @SuppressLint("MissingPermission")
    private fun startBleAdvertise() {
        if (advertising || advertiseStartPending) {
            notifyAdvertiseError("El anuncio BLE ya está iniciado o se está iniciando.")
            return
        }
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
            requestBlePermissions()
            notifyAdvertiseError("Falta el permiso para anunciar BLE. Concedelo y volvé a intentar.")
            return
        }
        val manager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter
        if (adapter == null || !adapter.isEnabled) { notifyAdvertiseError("Activá Bluetooth en Android."); return }
        if (!adapter.isMultipleAdvertisementSupported) { notifyAdvertiseError("Este teléfono no admite anuncios BLE."); return }
        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) { notifyAdvertiseError("El anunciante BLE no está disponible."); return }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
            .setConnectable(false)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder().addServiceUuid(advertiseUuid).setIncludeDeviceName(false).build()
        try {
            advertiseStopRequested = false
            advertiseStartPending = true
            advertiser?.startAdvertising(settings, data, advertiseCallback)
            if (advertiser == null) {
                advertiseStartPending = false
                notifyAdvertiseError("El anunciante BLE no está disponible.")
            }
        } catch (e: Exception) {
            advertiseStartPending = false
            advertising = false
            notifyAdvertiseError(e.message ?: "No se pudo iniciar la transmisión BLE.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleAdvertise() {
        if (advertising || advertiseStartPending) {
            advertiseStopRequested = advertiseStartPending
            try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Exception) {}
        }
        advertising = false
        advertiseStartPending = false
        if (!advertiseStopRequested) {
            web.evaluateJavascript("window.onNativeAdvertiseStopped && window.onNativeAdvertiseStopped()", null)
        }
        web.evaluateJavascript("window.onNativeAdvertiseStopped && window.onNativeAdvertiseStopped()", null)
    }

    private fun notifyAdvertiseError(message: String) {
        val msg = JSONObject.quote(message)
        web.evaluateJavascript("window.onNativeAdvertiseError && window.onNativeAdvertiseError($msg)", null)
    }

    private fun notifyError(message: String) {
        web.evaluateJavascript("window.onNativeBleError && window.onNativeBleError(${JSONObject.quote(message)})", null)
    }

    inner class NativeBleBridge {
        @JavascriptInterface fun startScan() { runOnUiThread { startBleScan() } }
        @JavascriptInterface fun stopScan() { runOnUiThread { stopBleScan() } }
        @JavascriptInterface fun startAdvertise() { runOnUiThread { startBleAdvertise() } }
        @JavascriptInterface fun stopAdvertise() { runOnUiThread { stopBleAdvertise() } }
        @JavascriptInterface fun openUpdate() { runOnUiThread { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/ghp2/bt-interference-lab/releases/latest"))) } }
    }

    override fun onDestroy() {
        stopBleScan()
        stopBleAdvertise()
        web.destroy()
        super.onDestroy()
    }
}
