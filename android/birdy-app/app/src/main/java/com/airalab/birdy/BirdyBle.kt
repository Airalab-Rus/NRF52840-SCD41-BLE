package com.airalab.birdy

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.util.UUID

/**
 * BLE-клиент «CO2-Birdy».
 *
 * Сервис 0xFFF0:
 *   FFF1 write  — команды (бинарь или текст, прошивка определяет сама)
 *   FFF2 notify — бинарный статус (6 байт)
 *   FFF3 read   — конфиг (14 байт)
 *   FFF4 write  — текстовые команды
 *   FFF5 notify — текстовый ответ
 */
class BirdyBle(private val ctx: Context) {

    companion object {
        private fun uuid16(v: Int): UUID =
            UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", v))

        val SVC: UUID = uuid16(0xFFF0)
        val CMD: UUID = uuid16(0xFFF1)
        val STAT: UUID = uuid16(0xFFF2)
        val INFO: UUID = uuid16(0xFFF3)
        val TCMD: UUID = uuid16(0xFFF4)
        val TSTAT: UUID = uuid16(0xFFF5)
        val LOG: UUID = uuid16(0xFFF6)
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    data class Found(val address: String, val name: String, val rssi: Int) {
        val isBirdy: Boolean get() = name.contains("birdy", ignoreCase = true)
    }

    var onDevices: ((List<Found>) -> Unit)? = null
    var onConnected: (() -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    var onInfo: ((ByteArray) -> Unit)? = null
    var onText: ((String) -> Unit)? = null
    var onLog: ((ByteArray) -> Unit)? = null
    var onDfuTarget: ((String) -> Unit)? = null  /* подключились к бутлоадеру (нет FFF0) */
    var onRssi: ((Int) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    private val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter get() = manager.adapter

    private val found = LinkedHashMap<String, Found>()
    private var scanning = false

    private var gatt: BluetoothGatt? = null
    private var cmdChr: BluetoothGattCharacteristic? = null
    private var txtChr: BluetoothGattCharacteristic? = null
    private var infoChr: BluetoothGattCharacteristic? = null
    private var logChr: BluetoothGattCharacteristic? = null

    /* Android разрешает только одну GATT-операцию за раз:
     * если писать несколько дескрипторов/чтений подряд, стек рвёт соединение. */
    private val queue = ArrayDeque<() -> Unit>()
    private var opBusy = false

    private fun enqueue(op: () -> Unit) {
        queue.addLast(op)
        pump()
    }

    private var lastOpAt = 0L

    private fun pump() {
        /* если коллбэк не пришёл за 3 с — не блокируем очередь навсегда */
        if (opBusy && System.currentTimeMillis() - lastOpAt > 3000) opBusy = false
        if (opBusy) return
        val op = queue.removeFirstOrNull() ?: return
        opBusy = true
        lastOpAt = System.currentTimeMillis()
        op()
    }

    private fun opDone() {
        opBusy = false
        pump()
    }

    /* ------------------------------- разрешения ------------------------------- */

    fun permissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun hasPermissions(): Boolean =
        permissions().all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun bluetoothOn(): Boolean = try {
        adapter?.isEnabled == true
    } catch (e: SecurityException) {
        false
    }

    /* ---------------------------------- скан ---------------------------------- */

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val rec = result.scanRecord
            val name = rec?.deviceName ?: ""
            /* бутлоадер может не иметь имени — показываем его по сервису DFU */
            val dfuSvc = UUID.fromString("00001530-1212-efde-1523-785feabcd123")
            val isDfu = rec?.serviceUuids?.any { it.uuid == dfuSvc } == true
            if (name.isBlank() && !isDfu) return
            val label = if (name.isBlank()) "DFU (режим прошивки)" else name
            found[result.device.address] = Found(result.device.address, label, result.rssi)
            publish()
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            onError?.invoke("Скан не запустился (код $errorCode)")
        }
    }

    private fun publish() {
        val list = found.values.sortedWith(
            compareByDescending<Found> { it.isBirdy }.thenByDescending { it.rssi }
        )
        onDevices?.invoke(list)
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        if (!hasPermissions()) return
        val a = adapter ?: run { onError?.invoke("Bluetooth не поддерживается"); return }
        if (!a.isEnabled) {
            onError?.invoke("Включите Bluetooth")
            return
        }
        if (scanning) return
        val scanner = a.bluetoothLeScanner ?: return
        scanning = true
        scanner.startScan(
            null,
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            scanCallback
        )
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: SecurityException) {
            /* игнор */
        }
    }

    fun restartScan() {
        stopScan()
        startScan()
    }

    fun isScanning(): Boolean = scanning

    /* ------------------------------- подключение ------------------------------- */

    @SuppressLint("MissingPermission")
    fun connect(address: String) {
        stopScan()
        val a = adapter ?: return
        val dev: BluetoothDevice = try {
            a.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            onError?.invoke("Неверный адрес устройства")
            return
        }
        gatt?.close()
        gatt = dev.connectGatt(ctx, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: SecurityException) {
            /* игнор */
        }
        gatt = null
        cmdChr = null
        txtChr = null
        infoChr = null
    }

    /** Найти устройство по имени (для DFU: бутлоадер рекламируется как DfuTarg). */
    @SuppressLint("MissingPermission")
    fun findDevice(name: String, timeoutMs: Long, onResult: (String?) -> Unit) {
        val a = adapter ?: run { onResult(null); return }
        val scanner = a.bluetoothLeScanner ?: run { onResult(null); return }
        val holder = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val n = result.scanRecord?.deviceName ?: ""
                if (n.contains(name, ignoreCase = true) && holder.get() == null) {
                    holder.set(result.device.address)
                }
            }
        }
        scanner.startScan(
            null,
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            cb
        )
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try { scanner.stopScan(cb) } catch (_: Exception) {}
            onResult(holder.get())
        }, timeoutMs)
    }

    /**
     * Поиск DFU-таргета по UUID сервиса 0x1530 (не зависит от имени:
     * у nice!nano бутлоадер может называться иначе, чем DfuTarg).
     */
    @SuppressLint("MissingPermission")
    fun findDfuTarget(timeoutMs: Long, onResult: (address: String?, names: String) -> Unit) {
        val a = adapter ?: run { onResult(null, ""); return }
        val scanner = a.bluetoothLeScanner ?: run { onResult(null, ""); return }
        val holder = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val seen = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        val dfuUuid = ParcelUuid(UUID.fromString("00001530-1212-EFDE-1523-785FEABCD123"))
        val filter = ScanFilter.Builder().setServiceUuid(dfuUuid).build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val n = result.scanRecord?.deviceName ?: "?"
                seen.add("$n/${result.device.address}")
                if (holder.get() == null) holder.set(result.device.address)
            }
        }
        try {
            scanner.startScan(listOf(filter), ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        } catch (e: SecurityException) {
            onResult(null, "нет прав"); return
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try { scanner.stopScan(cb) } catch (_: Exception) {}
            onResult(holder.get(), seen.joinToString("; "))
        }, timeoutMs)
    }

    fun close() {
        stopScan()
        disconnect()
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                gatt = null
                queue.clear()
                opBusy = false
                onDisconnected?.invoke()
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onError?.invoke("Не удалось получить сервисы (код $status)")
                return
            }
            val svc = g.getService(SVC)
            if (svc == null) {
                /* Не наше приложение — возможно это бутлоадер (DFU): отдаём адрес наверх */
                val isDfu = g.getService(UUID.fromString("00001530-1212-efde-1523-785feabcd123")) != null
                if (isDfu) {
                    onDfuTarget?.invoke(g.device.address)
                } else {
                    onError?.invoke("Это не Birdy: сервис FFF0 не найден")
                }
                g.disconnect()
                return
            }
            cmdChr = svc.getCharacteristic(CMD)
            txtChr = svc.getCharacteristic(TCMD)
            infoChr = svc.getCharacteristic(INFO)
            logChr = svc.getCharacteristic(LOG)
            svc.getCharacteristic(STAT)?.let { ch -> enqueue { enableNotify(g, ch) } }
            svc.getCharacteristic(TSTAT)?.let { ch -> enqueue { enableNotify(g, ch) } }
            logChr?.let { ch -> enqueue { enableNotify(g, ch) } }
            onConnected?.invoke()
            readInfo()
            g.readRemoteRssi()
            /* большой MTU — чтобы журнал забирать пачками */
            try { g.requestMtu(247) } catch (_: Exception) {}
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            ch: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleValue(ch, value)
        }

        @Deprecated("API < 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            val v = ch.value
            if (v != null) handleValue(ch, v)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            ch: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) handleValue(ch, value)
            opDone()   /* без этого очередь GATT вставала на 3 с после каждого чтения */
        }

        @Deprecated("API < 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            ch: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val v = ch.value
                if (v != null) handleValue(ch, v)
            }
            opDone()
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) onRssi?.invoke(rssi)
            opDone()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            opDone()
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            opDone()
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int
        ) {
            opDone()
        }
    }

    private fun onDescriptorWritten() = opDone()

    private fun handleValue(ch: BluetoothGattCharacteristic, v: ByteArray) {
        when (ch.uuid) {
            INFO -> onInfo?.invoke(v)
            LOG -> onLog?.invoke(v)
            TSTAT -> onText?.invoke(String(v, Charsets.UTF_8).trim())
            else -> { /* бинарный STAT игнорируем: info перечитывается отдельно */ }
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotify(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        g.setCharacteristicNotification(ch, true)
        val d = ch.getDescriptor(CCCD) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } else {
            @Suppress("DEPRECATION")
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }
    }

    @SuppressLint("MissingPermission")
    fun readInfo() {
        val g = gatt ?: return
        val ch = infoChr ?: return
        enqueue { g.readCharacteristic(ch) }
    }

    @SuppressLint("MissingPermission")
    fun readRssi() {
        val g = gatt ?: return
        enqueue { g.readRemoteRssi() }
    }

    /** Команда в характеристику журнала (0xFFF6). */
    @SuppressLint("MissingPermission")
    fun logRequest(payload: ByteArray): Boolean {
        val g = gatt ?: return false
        val ch = logChr ?: return false
        enqueue {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                run {
                    ch.value = payload
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    g.writeCharacteristic(ch)
                }
            }
        }
        return true
    }

    /** Команда текстом (прошивка принимает текст и в FFF4, и в FFF1). */
    @SuppressLint("MissingPermission")
    fun send(text: String) {
        val g = gatt ?: return
        val ch = txtChr ?: cmdChr ?: run {
            onError?.invoke("Нет характеристики для записи")
            return
        }
        val data = text.toByteArray(Charsets.UTF_8)
        enqueue {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                run {
                    ch.value = data
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    g.writeCharacteristic(ch)
                }
            }
        }
    }
}
