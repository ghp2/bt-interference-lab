package com.ghp2.btinterferencelab

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.provider.Settings
import android.location.LocationManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.concurrent.thread

class MainActivity : Activity() {

    companion object {
        private const val TAG = "BTInterferenceLab"
        private const val PERMISSION_REQUEST = 41
        private const val SPP_UUID_STRING = "00001101-0000-1000-8000-00805F9B34FB"
        private const val UPDATE_REPOSITORY =
            "https://api.github.com/repos/ghp2/bt-interference-lab/releases/latest"
        private const val UPDATE_APK_NAME = "app-release.apk"
    }

    private lateinit var web: WebView
    private val bluetoothManager by lazy {
        getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
    }

    @Volatile private var scanner: BluetoothLeScanner? = null
    @Volatile private var scanning = false
    @Volatile private var advertiser: android.bluetooth.le.BluetoothLeAdvertiser? = null
    @Volatile private var advertising = false
    @Volatile private var classicSocket: BluetoothSocket? = null
    @Volatile private var classicConnecting = false
    @Volatile private var classicDiscoveryRunning = false
    private var classicReceiverRegistered = false
    @Volatile private var pendingUpdateFile: File? = null
    @Volatile private var updateCheckInProgress = false

    private val advertiseUuid = ParcelUuid(
        UUID.fromString("7a1e0001-6d5b-4f3a-9a7c-1e2d3c4b5a60")
    )

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(NativeBleBridge(), "AndroidBle")
        }
        setContentView(web)
        web.loadUrl("https://bt-interference-lab.onrender.com")
        requestBluetoothPermissions()
    }

    override fun onResume() {
        super.onResume()
        val file = pendingUpdateFile
        if (file != null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.canRequestPackageInstalls()
        ) installUpdate(file)
    }

    override fun onDestroy() {
        stopBleScan()
        stopBleAdvertise()
        stopClassicDiscovery()
        disconnectClassic()
        web.removeJavascriptInterface("AndroidBle")
        web.destroy()
        super.onDestroy()
    }

    private fun requiredBluetoothPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasBluetoothPermissions(): Boolean =
        requiredBluetoothPermissions().all { permission ->
            checkSelfPermission(permission) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    private fun requestBluetoothPermissions(): Unit {
        val missing = requiredBluetoothPermissions().filter { permission ->
            checkSelfPermission(permission) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), PERMISSION_REQUEST)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST) {
            val granted = grantResults.isNotEmpty() &&
                grantResults.all {
                    it == android.content.pm.PackageManager.PERMISSION_GRANTED
                }
            if (!granted) {
                notifyError("Faltan permisos Bluetooth. Concedelos desde los permisos de la aplicación.")
            } else {
                notifyClassicStatus("Permisos Bluetooth concedidos.")
            }
        }
    }

    private fun evaluateJs(script: String): Unit {
        if (!::web.isInitialized || isFinishing || isDestroyed) return
        runOnUiThread {
            if (!isFinishing && !isDestroyed) web.evaluateJavascript(script, null)
        }
    }

    private fun notifyError(message: String): Unit {
        evaluateJs(
            "window.onNativeBleError && window.onNativeBleError(" +
                JSONObject.quote(message) + ")"
        )
    }

    private fun notifyAdvertiseError(message: String): Unit {
        evaluateJs(
            "window.onNativeAdvertiseError && window.onNativeAdvertiseError(" +
                JSONObject.quote(message) + ")"
        )
    }

    private fun notifyClassicDevices(json: String): Unit {
        evaluateJs("window.onClassicDevices && window.onClassicDevices($json)")
    }

    private fun notifyClassicStatus(message: String): Unit {
        evaluateJs(
            "window.onClassicStatus && window.onClassicStatus(" +
                JSONObject.quote(message) + ")"
        )
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val deviceName = try {
                result.device.name
            } catch (_: SecurityException) {
                null
            }
            val payload = JSONObject().apply {
                put("id", result.device.address)
                put("name", deviceName ?: result.scanRecord?.deviceName ?: "BLE sin nombre")
                put("rssi", result.rssi)
                put("timestamp", System.currentTimeMillis())
                put(
                    "connectable",
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        result.isConnectable
                    } else JSONObject.NULL
                )
            }
            runOnUiThread {
                web.evaluateJavascript(
                    "window.onNativeBleResult && window.onNativeBleResult($payload)",
                    null
                )
            }
        }

        override fun onScanFailed(errorCode: Int) {
            notifyError("Error de escaneo BLE: $errorCode")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan(): Unit {
        if (!hasBluetoothPermissions()) {
            requestBluetoothPermissions()
            notifyError("Concedé los permisos Bluetooth y volvé a iniciar el escaneo.")
            return
        }
        val adapter = bluetoothManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            notifyError("Activá Bluetooth para comenzar.")
            return
        }
        if (scanning) {
            notifyError("El escaneo BLE ya está iniciado.")
            return
        }
        val bleScanner = adapter.bluetoothLeScanner
        if (bleScanner == null) {
            notifyError("El escáner BLE no está disponible en este teléfono.")
            return
        }
        try {
            scanner = bleScanner
            bleScanner.startScan(scanCallback)
            scanning = true
            evaluateJs("window.onNativeBleStarted && window.onNativeBleStarted()")
        } catch (e: Exception) {
            scanning = false
            notifyError(e.message ?: "No se pudo iniciar el escaneo BLE.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan(): Unit {
        try {
            if (scanning) scanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "No se pudo detener el escaneo BLE", e)
        } finally {
            scanning = false
            scanner = null
            evaluateJs("window.onNativeBleStopped && window.onNativeBleStopped()")
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertising = true
            evaluateJs("window.onNativeAdvertiseStarted && window.onNativeAdvertiseStarted()")
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            notifyAdvertiseError("No se pudo iniciar el anuncio BLE (código $errorCode).")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleAdvertise(): Unit {
        if (!hasBluetoothPermissions()) {
            requestBluetoothPermissions()
            notifyAdvertiseError("Concedé los permisos Bluetooth y volvé a intentar.")
            return
        }
        if (advertising) {
            notifyAdvertiseError("El anuncio BLE ya está iniciado.")
            return
        }
        val adapter = bluetoothManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            notifyAdvertiseError("Activá Bluetooth en Android.")
            return
        }
        if (!adapter.isMultipleAdvertisementSupported) {
            notifyAdvertiseError("Este teléfono no admite anuncios BLE.")
            return
        }
        val bleAdvertiser = adapter.bluetoothLeAdvertiser
        if (bleAdvertiser == null) {
            notifyAdvertiseError("El anunciante BLE no está disponible.")
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(false)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(advertiseUuid)
            .setIncludeDeviceName(false)
            .build()
        try {
            advertiser = bleAdvertiser
            bleAdvertiser.startAdvertising(settings, data, advertiseCallback)
        } catch (e: Exception) {
            advertising = false
            notifyAdvertiseError(e.message ?: "No se pudo iniciar el anuncio BLE.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleAdvertise(): Unit {
        try {
            if (advertising) advertiser?.stopAdvertising(advertiseCallback)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "No se pudo detener el anuncio BLE", e)
        } finally {
            advertising = false
            advertiser = null
            evaluateJs("window.onNativeAdvertiseStopped && window.onNativeAdvertiseStopped()")
        }
    }

    private val classicDiscoveryReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device: BluetoothDevice? =
                        if (Build.VERSION.SDK_INT >= 33) {
                            intent.getParcelableExtra(
                                BluetoothDevice.EXTRA_DEVICE,
                                BluetoothDevice::class.java
                            )
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }

                    if (device != null) {
                        val name = try {
                            device.name ?: "Dispositivo sin nombre"
                        } catch (_: SecurityException) {
                            "Dispositivo sin nombre"
                        }
                        val rssi = intent.getShortExtra(
                            BluetoothDevice.EXTRA_RSSI,
                            Short.MIN_VALUE
                        )
                        val payload = JSONObject().apply {
                            put("name", name)
                            put("address", device.address)
                            put("rssi", if (rssi == Short.MIN_VALUE) JSONObject.NULL else rssi.toInt())
                            put("paired", device.bondState == BluetoothDevice.BOND_BONDED)
                        }
                        evaluateJs(
                            "window.onClassicFound && window.onClassicFound($payload)"
                        )
                    }
                }

                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    classicDiscoveryRunning = false
                    unregisterClassicReceiver()
                    evaluateJs(
                        "window.onClassicDiscoveryFinished && window.onClassicDiscoveryFinished()"
                    )
                }
            }
        }
    }

    private fun registerClassicReceiver(): Unit {
        if (classicReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(classicDiscoveryReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(classicDiscoveryReceiver, filter)
        }
        classicReceiverRegistered = true
    }

    private fun unregisterClassicReceiver(): Unit {
        if (!classicReceiverRegistered) return
        try {
            unregisterReceiver(classicDiscoveryReceiver)
        } catch (e: IllegalArgumentException) {
            android.util.Log.w(TAG, "El receptor de búsqueda clásica ya estaba cerrado", e)
        } finally {
            classicReceiverRegistered = false
        }
    }

    private fun hasPermission(permission: String): Boolean =
        checkSelfPermission(permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun hasClassicDiscoveryPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            hasPermission(Manifest.permission.BLUETOOTH_SCAN) &&
                hasPermission(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun requestClassicDiscoveryPermissions(): Unit {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = required.filter { permission ->
            !hasPermission(permission)
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), PERMISSION_REQUEST)
        }
    }

    private fun isLegacyLocationEnabled(): Boolean {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.R) return true
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        return try {
            manager.isLocationEnabled
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun startClassicDiscovery(): Unit {
        notifyClassicStatus("Iniciando búsqueda clásica en Android API ${Build.VERSION.SDK_INT}…")
        android.util.Log.i(TAG, "startClassicDiscovery invoked; sdk=${Build.VERSION.SDK_INT}")
        if (!hasClassicDiscoveryPermissions()) {
            requestClassicDiscoveryPermissions()
            notifyClassicStatus(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    "Permití Dispositivos cercanos para buscar Bluetooth clásico."
                } else {
                    "Permití Ubicación para buscar dispositivos Bluetooth clásicos."
                }
            )
            return
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R && !isLegacyLocationEnabled()) {
            notifyClassicStatus(
                "Activá la Ubicación del teléfono (GPS) y volvé a buscar. Android 8–11 la exige para descubrir Bluetooth."
            )
            return
        }
        val adapter = bluetoothManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            notifyClassicStatus("Activá Bluetooth para buscar dispositivos cercanos.")
            return
        }
        if (classicDiscoveryRunning) {
            notifyClassicStatus("La búsqueda de dispositivos cercanos ya está activa.")
            return
        }
        try {
            registerClassicReceiver()
            adapter.cancelDiscovery()
            val started = adapter.startDiscovery()
            android.util.Log.i(TAG, "BluetoothAdapter.startDiscovery returned $started")
            if (!started) {
                unregisterClassicReceiver()
                notifyClassicStatus(
                    "Android rechazó startDiscovery(). Revisá que no haya otra búsqueda Bluetooth activa y que los permisos estén concedidos."
                )
                return
            }
            classicDiscoveryRunning = true
            evaluateJs(
                "window.onClassicDiscoveryStarted && window.onClassicDiscoveryStarted()"
            )
        } catch (e: SecurityException) {
            classicDiscoveryRunning = false
            unregisterClassicReceiver()
            android.util.Log.e(TAG, "Classic discovery permission error", e)
            notifyClassicStatus("Permiso Bluetooth denegado: ${e.message ?: "revisá Dispositivos cercanos en Ajustes"}.")
        } catch (e: Exception) {
            classicDiscoveryRunning = false
            unregisterClassicReceiver()
            android.util.Log.e(TAG, "Classic discovery failed", e)
            notifyClassicStatus(
                "Error al buscar dispositivos clásicos: " +
                    (e.message ?: e.javaClass.simpleName)
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopClassicDiscovery(): Unit {
        try {
            if (classicDiscoveryRunning) bluetoothManager.adapter?.cancelDiscovery()
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Error deteniendo búsqueda clásica", e)
        } finally {
            classicDiscoveryRunning = false
            unregisterClassicReceiver()
            evaluateJs(
                "window.onClassicDiscoveryFinished && window.onClassicDiscoveryFinished()"
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun listPairedClassicDevices(): Unit {
        if (!hasBluetoothPermissions()) {
            requestBluetoothPermissions()
            notifyClassicStatus("Concedé el permiso Bluetooth y volvé a cargar la lista.")
            return
        }
        try {
            val adapter = bluetoothManager.adapter
            if (adapter == null || !adapter.isEnabled) {
                notifyClassicDevices("[]")
                notifyClassicStatus("Activá Bluetooth para ver dispositivos emparejados.")
                return
            }
            val devices = JSONArray()
            adapter.bondedDevices.forEach { device ->
                devices.put(JSONObject().apply {
                    put("name", device.name ?: "Dispositivo sin nombre")
                    put("address", device.address)
                })
            }
            notifyClassicDevices(devices.toString())
            notifyClassicStatus(
                if (devices.length() == 0) {
                    "No hay dispositivos emparejados. Emparejá uno desde Ajustes de Android."
                } else "Elegí un dispositivo emparejado."
            )
        } catch (e: Exception) {
            notifyClassicStatus(e.message ?: "No se pudieron listar los dispositivos.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectClassic(address: String): Unit {
        if (!hasBluetoothPermissions()) {
            requestBluetoothPermissions()
            notifyClassicStatus("Falta el permiso para conectar por Bluetooth.")
            return
        }
        if (classicConnecting || classicSocket?.isConnected == true) {
            notifyClassicStatus("Ya hay una conexión activa o en curso. Desconectá primero.")
            return
        }
        classicConnecting = true
        notifyClassicStatus("Conectando a $address…")
        thread(name = "BluetoothSPP") {
            var candidate: BluetoothSocket? = null
            try {
                val adapter = bluetoothManager.adapter
                    ?: throw IllegalStateException("Bluetooth no está disponible.")
                if (!adapter.isEnabled) throw IllegalStateException("Activá Bluetooth.")
                adapter.cancelDiscovery()
                val device = adapter.getRemoteDevice(address)
                candidate = device.createRfcommSocketToServiceRecord(
                    UUID.fromString(SPP_UUID_STRING)
                )
                candidate.connect()
                classicSocket = candidate
                val name = try {
                    device.name ?: address
                } catch (_: SecurityException) {
                    address
                }
                notifyClassicStatus("Conectado a $name ($address).")
                evaluateJs(
                    "window.onClassicConnected && window.onClassicConnected(" +
                        JSONObject.quote(name) + "," + JSONObject.quote(address) + ")"
                )
            } catch (e: Exception) {
                try { candidate?.close() } catch (_: Exception) {}
                notifyClassicStatus(
                    "No se pudo conectar: " +
                        (e.message ?: "el equipo no acepta SPP/RFCOMM")
                )
                evaluateJs("window.onClassicDisconnected && window.onClassicDisconnected()")
            } finally {
                classicConnecting = false
            }
        }
    }

    private fun disconnectClassic(): Unit {
        try {
            classicSocket?.close()
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Error al cerrar conexión SPP", e)
        } finally {
            classicSocket = null
            classicConnecting = false
            notifyClassicStatus("Desconectado.")
            evaluateJs("window.onClassicDisconnected && window.onClassicDisconnected()")
        }
    }

    private fun sendClassicText(value: String): Unit {
        val socket = classicSocket
        if (socket == null || !socket.isConnected) {
            notifyClassicStatus("Primero conectá un dispositivo.")
            return
        }
        thread(name = "BluetoothSPPSend") {
            try {
                socket.outputStream.write(value.toByteArray(Charsets.UTF_8))
                socket.outputStream.flush()
                notifyClassicStatus("Datos enviados.")
            } catch (e: Exception) {
                notifyClassicStatus("Error al enviar: " + (e.message ?: "conexión cerrada"))
                disconnectClassic()
            }
        }
    }

    private fun checkForUpdate(): Unit {
        if (updateCheckInProgress) return
        updateCheckInProgress = true
        evaluateJs("window.onUpdateStatus && window.onUpdateStatus('Buscando actualizaciones…')")
        thread(name = "GitHubUpdateCheck") {
            var connection: HttpURLConnection? = null
            var download: HttpURLConnection? = null
            try {
                connection = URL(UPDATE_REPOSITORY).openConnection() as HttpURLConnection
                connection.connectTimeout = 15000
                connection.readTimeout = 15000
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.setRequestProperty("User-Agent", "BT-Interference-Lab-Android")
                if (connection.responseCode !in 200..299) {
                    throw IllegalStateException("GitHub respondió HTTP ${connection.responseCode}.")
                }
                val release = JSONObject(
                    connection.inputStream.bufferedReader().use { it.readText() }
                )
                val latest = release.optString("tag_name").removePrefix("v")
                if (latest.isBlank()) {
                    throw IllegalStateException("GitHub no informó una versión válida.")
                }
                val current = packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
                if (compareVersions(latest, current) <= 0) {
                    evaluateJs(
                        "window.onUpdateStatus && window.onUpdateStatus(" +
                            JSONObject.quote("Ya tenés la última versión ($current).") + ")"
                    )
                    return@thread
                }
                val assets = release.optJSONArray("assets")
                    ?: throw IllegalStateException("La publicación no contiene APK.")
                var apkUrl: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name") == UPDATE_APK_NAME) {
                        apkUrl = asset.optString("browser_download_url")
                    }
                }
                val url = apkUrl
                    ?: throw IllegalStateException("No se encontró el archivo APK.")
                evaluateJs(
                    "window.onUpdateStatus && window.onUpdateStatus(" +
                        JSONObject.quote("Nueva versión $latest. Descargando APK…") + ")"
                )
                download = URL(url).openConnection() as HttpURLConnection
                download.connectTimeout = 20000
                download.readTimeout = 60000
                download.instanceFollowRedirects = true
                if (download.responseCode !in 200..299) {
                    throw IllegalStateException(
                        "No se pudo descargar el APK (HTTP ${download.responseCode})."
                    )
                }
                val file = File(cacheDir, "bt-interference-lab-update.apk")
                download.inputStream.use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                if (file.length() < 100000) {
                    file.delete()
                    throw IllegalStateException("La descarga del APK parece incompleta.")
                }
                pendingUpdateFile = file
                runOnUiThread {
                    evaluateJs(
                        "window.onUpdateStatus && window.onUpdateStatus(" +
                            JSONObject.quote("Descarga completa. Preparando instalación…") + ")"
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                        !packageManager.canRequestPackageInstalls()
                    ) {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } else installUpdate(file)
                }
            } catch (e: Exception) {
                evaluateJs(
                    "window.onUpdateStatus && window.onUpdateStatus(" +
                        JSONObject.quote(
                            "Error: " + (e.message ?: "No se pudo comprobar la actualización.")
                        ) + ")"
                )
            } finally {
                connection?.disconnect()
                download?.disconnect()
                updateCheckInProgress = false
            }
        }
    }

    private fun compareVersions(a: String, b: String): Int {
        val av = a.split(".").map { it.toIntOrNull() ?: 0 }
        val bv = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(av.size, bv.size)) {
            val diff = av.getOrElse(i) { 0 }.compareTo(bv.getOrElse(i) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }

    private fun installUpdate(file: File): Unit {
        try {
            val uri = FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
            pendingUpdateFile = null
        } catch (e: Exception) {
            evaluateJs(
                "window.onUpdateStatus && window.onUpdateStatus(" +
                    JSONObject.quote("Error: " + (e.message ?: "No se pudo abrir el instalador.")) +
                    ")"
            )
        }
    }

    inner class NativeBleBridge {
        @JavascriptInterface
        fun startScan(): Unit {
            runOnUiThread { this@MainActivity.startBleScan() }
        }

        @JavascriptInterface
        fun stopScan(): Unit {
            runOnUiThread { this@MainActivity.stopBleScan() }
        }

        @JavascriptInterface
        fun startAdvertise(): Unit {
            runOnUiThread { this@MainActivity.startBleAdvertise() }
        }

        @JavascriptInterface
        fun stopAdvertise(): Unit {
            runOnUiThread { this@MainActivity.stopBleAdvertise() }
        }

        @JavascriptInterface
        fun checkForUpdate(): Unit {
            runOnUiThread { this@MainActivity.checkForUpdate() }
        }

        @JavascriptInterface
        fun listPairedDevices(): Unit {
            runOnUiThread { this@MainActivity.listPairedClassicDevices() }
        }

        @JavascriptInterface
        fun startClassicDiscovery(): Unit {
            runOnUiThread { this@MainActivity.startClassicDiscovery() }
        }

        @JavascriptInterface
        fun stopClassicDiscovery(): Unit {
            runOnUiThread { this@MainActivity.stopClassicDiscovery() }
        }

        @JavascriptInterface
        fun connectClassic(address: String): Unit {
            runOnUiThread { this@MainActivity.connectClassic(address) }
        }

        @JavascriptInterface
        fun disconnectClassic(): Unit {
            runOnUiThread { this@MainActivity.disconnectClassic() }
        }

        @JavascriptInterface
        fun sendClassicText(value: String): Unit {
            this@MainActivity.sendClassicText(value)
        }
    }
}
