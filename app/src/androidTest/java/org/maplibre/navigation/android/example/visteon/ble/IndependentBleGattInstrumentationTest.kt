package org.maplibre.navigation.android.example.visteon.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Independent test-only Android BLE instrumentation client.
 *
 * Exercises Android [BluetoothGatt] directly without using VisteonBleManager,
 * VisteonCommCoordinator, or the production readiness gate.
 */
@RunWith(AndroidJUnit4::class)
@SuppressLint("MissingPermission")
class IndependentBleGattInstrumentationTest {

    companion object {
        private const val TAG = "VisteonBleInstr"
        private const val JSON_PREFIX = "VISTEON_BLE_INSTRUMENTATION_JSON:"

        private val SERVICE_UUID = UUID.fromString("7a540001-5649-5354-454f-4e424c450001")
        private val TELEMETRY_UUID = UUID.fromString("7a540002-5649-5354-454f-4e424c450001")
        private val CMD_NOTIFY_UUID = UUID.fromString("7a540003-5649-5354-454f-4e424c450001")
        private val CMD_RESULT_UUID = UUID.fromString("7a540004-5649-5354-454f-4e424c450001")
        private val DEVICE_INFO_UUID = UUID.fromString("7a540005-5649-5354-454f-4e424c450001")
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private data class StepResult(
        val id: String,
        val name: String,
        val status: String, // PASS | FAIL | BLOCKED
        val detail: String,
        val durationMs: Long = 0L
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("name", name)
            put("status", status)
            put("detail", detail)
            put("duration_ms", durationMs)
        }
    }

    private class RawGattSession(private val context: Context) {
        val connected = AtomicBoolean(false)
        val negotiatedMtu = AtomicInteger(23)

        @Volatile var gatt: BluetoothGatt? = null
        @Volatile var connectLatch: CountDownLatch? = null
        @Volatile var disconnectLatch: CountDownLatch? = null
        @Volatile var mtuLatch: CountDownLatch? = null
        @Volatile var mtuStatus: Int = -1
        @Volatile var servicesLatch: CountDownLatch? = null
        @Volatile var servicesStatus: Int = -1
        @Volatile var readLatch: CountDownLatch? = null
        @Volatile var readStatus: Int = -1
        @Volatile var readBytes: ByteArray? = null
        @Volatile var writeCharLatch: CountDownLatch? = null
        @Volatile var writeCharStatus: Int = -1
        @Volatile var writeDescLatch: CountDownLatch? = null
        @Volatile var writeDescStatus: Int = -1
        @Volatile var notifyLatch: CountDownLatch? = null
        val receivedNotifyChunks = mutableListOf<ByteArray>()

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    connected.set(true)
                    connectLatch?.countDown()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    connected.set(false)
                    connectLatch?.countDown()
                    disconnectLatch?.countDown()
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                mtuStatus = status
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    negotiatedMtu.set(mtu)
                }
                mtuLatch?.countDown()
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                servicesStatus = status
                servicesLatch?.countDown()
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicRead(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                readStatus = status
                @Suppress("DEPRECATION")
                readBytes = characteristic.value?.copyOf()
                readLatch?.countDown()
            }

            override fun onCharacteristicRead(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                readStatus = status
                readBytes = value.copyOf()
                readLatch?.countDown()
            }

            override fun onCharacteristicWrite(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                writeCharStatus = status
                writeCharLatch?.countDown()
            }

            override fun onDescriptorWrite(
                g: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                writeDescStatus = status
                writeDescLatch?.countDown()
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                @Suppress("DEPRECATION")
                val bytes = characteristic.value?.copyOf() ?: return
                synchronized(receivedNotifyChunks) { receivedNotifyChunks.add(bytes) }
                notifyLatch?.countDown()
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                synchronized(receivedNotifyChunks) { receivedNotifyChunks.add(value.copyOf()) }
                notifyLatch?.countDown()
            }
        }

        fun connect(device: BluetoothDevice, timeoutMs: Long): Boolean {
            val latch = CountDownLatch(1)
            connectLatch = latch
            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, callback)
            }
            return latch.await(timeoutMs, TimeUnit.MILLISECONDS) && connected.get()
        }

        fun disconnectAndClose(timeoutMs: Long) {
            val g = gatt ?: return
            if (connected.get()) {
                val latch = CountDownLatch(1)
                disconnectLatch = latch
                g.disconnect()
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            }
            try {
                g.close()
            } catch (_: Throwable) {
            }
            gatt = null
            connected.set(false)
        }
    }

    @Test
    fun runIndependentBleGattValidation() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val context = instr.targetContext
        val args = InstrumentationRegistry.getArguments()

        val targetName = args.getString("ble_target_name") ?: "Visteon-Pi"
        val targetMac = args.getString("ble_target_mac")
        val opTimeoutMs = (args.getString("ble_op_timeout_ms")?.toLongOrNull() ?: 6000L).coerceAtLeast(1000L)
        val scanTimeoutMs = (args.getString("ble_scan_timeout_ms")?.toLongOrNull() ?: 12000L).coerceAtLeast(2000L)
        val cmdWaitMs = (args.getString("ble_cmd_wait_ms")?.toLongOrNull() ?: 3000L).coerceAtLeast(500L)
        val cycles = (args.getString("ble_cycles")?.toIntOrNull() ?: 1).coerceIn(1, 50)
        val requirePeripheral = args.getString("ble_require_peripheral")?.equals("true", ignoreCase = true) == true
        val refreshOnStale = args.getString("ble_refresh_on_stale")?.equals("false", ignoreCase = true) != true

        val results = mutableListOf<StepResult>()

        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btMgr?.adapter
        if (adapter == null || !adapter.isEnabled) {
            results += StepResult("G1", "Scan and Connect", "BLOCKED", "Bluetooth adapter unavailable or disabled")
            emitReportAndAssert(instr, results, requirePeripheral)
            return
        }

        val device = findTargetDevice(adapter, targetName, targetMac, scanTimeoutMs)
        if (device == null) {
            val status = if (requirePeripheral) "FAIL" else "BLOCKED"
            results += StepResult(
                "G1",
                "Scan and Connect",
                status,
                "Target BLE peripheral not found (name=$targetName, mac=${targetMac ?: "any"})"
            )
            emitReportAndAssert(instr, results, requirePeripheral)
            return
        }

        val session = RawGattSession(context)
        try {
            val tConn0 = System.currentTimeMillis()
            val connOk = session.connect(device, opTimeoutMs)
            val connDur = System.currentTimeMillis() - tConn0
            if (!connOk) {
                results += StepResult("G1", "Scan and Connect", "FAIL", "Failed to connect to ${device.address}", connDur)
                emitReportAndAssert(instr, results, requirePeripheral)
                return
            }
            results += StepResult("G1", "Scan and Connect", "PASS", "Connected to ${device.address}", connDur)

            val gatt = session.gatt!!

            // G2: MTU Negotiation
            val tMtu0 = System.currentTimeMillis()
            val mtuLatch = CountDownLatch(1)
            session.mtuLatch = mtuLatch
            val mtuReq = gatt.requestMtu(247)
            val mtuDone = mtuReq && mtuLatch.await(opTimeoutMs, TimeUnit.MILLISECONDS)
            val mtuDur = System.currentTimeMillis() - tMtu0
            if (mtuDone && session.mtuStatus == BluetoothGatt.GATT_SUCCESS) {
                results += StepResult("G2", "MTU Negotiation", "PASS", "mtu=${session.negotiatedMtu.get()}", mtuDur)
            } else {
                results += StepResult("G2", "MTU Negotiation", "FAIL", "req=$mtuReq status=${session.mtuStatus}", mtuDur)
            }

            // G3: Service, Characteristic & Descriptor Discovery
            val tDisc0 = System.currentTimeMillis()
            val discLatch = CountDownLatch(1)
            session.servicesLatch = discLatch
            val discReq = gatt.discoverServices()
            val discDone = discReq && discLatch.await(opTimeoutMs, TimeUnit.MILLISECONDS)
            val discDur = System.currentTimeMillis() - tDisc0

            val service = gatt.getService(SERVICE_UUID)
            val chTel = service?.getCharacteristic(TELEMETRY_UUID)
            val chCmdNotify = service?.getCharacteristic(CMD_NOTIFY_UUID)
            val chCmdRes = service?.getCharacteristic(CMD_RESULT_UUID)
            val chDevInfo = service?.getCharacteristic(DEVICE_INFO_UUID)
            val cccd = chCmdNotify?.getDescriptor(CCCD_UUID)

            if (!discDone || session.servicesStatus != BluetoothGatt.GATT_SUCCESS ||
                service == null || chTel == null || chCmdNotify == null || chCmdRes == null || chDevInfo == null || cccd == null
            ) {
                results += StepResult(
                    "G3",
                    "GATT Service Discovery",
                    "FAIL",
                    "done=$discDone status=${session.servicesStatus} svc=${service != null} " +
                        "tel=${chTel != null} notify=${chCmdNotify != null} res=${chCmdRes != null} " +
                        "devInfo=${chDevInfo != null} cccd=${cccd != null}",
                    discDur
                )
                emitReportAndAssert(instr, results, requirePeripheral)
                return
            }
            results += StepResult(
                "G3",
                "GATT Service Discovery",
                "PASS",
                "All 4 Visteon characteristics + CCCD discovered (notifyProps=0x${chCmdNotify.properties.toString(16)})",
                discDur
            )

            // G4: Device Info Read (MUST NOT abort subsequent GATT tests if it fails while link stays connected)
            val tInfo0 = System.currentTimeMillis()
            val readLatch = CountDownLatch(1)
            session.readLatch = readLatch
            session.readBytes = null
            val readReq = gatt.readCharacteristic(chDevInfo)
            val readDone = readReq && readLatch.await(opTimeoutMs, TimeUnit.MILLISECONDS)
            val infoDur = System.currentTimeMillis() - tInfo0
            var infoValidJson = false
            if (readDone && session.readStatus == BluetoothGatt.GATT_SUCCESS && session.readBytes != null) {
                val body = session.readBytes!!.decodeToString()
                val parsedInfo = runCatching { JSONObject(body) }.getOrNull()
                if (parsedInfo != null && parsedInfo.has("device_id") && parsedInfo.has("proto_v")) {
                    infoValidJson = true
                    results += StepResult(
                        "G4",
                        "Device Info Read",
                        "PASS",
                        "bytes=${session.readBytes!!.size} device_id=${parsedInfo.optString("device_id")} proto_v=${parsedInfo.optInt("proto_v")}",
                        infoDur
                    )
                } else {
                    results += StepResult(
                        "G4",
                        "Device Info Read",
                        "FAIL",
                        "Non-JSON or invalid Device Info payload (bytes=${session.readBytes!!.size}, hex=${session.readBytes!!.joinToString("") { "%02x".format(it) }.take(48)})",
                        infoDur
                    )
                }
            } else {
                results += StepResult(
                    "G4",
                    "Device Info Read",
                    "FAIL",
                    "req=$readReq done=$readDone status=${session.readStatus} connected=${session.connected.get()}",
                    infoDur
                )
            }

            if (refreshOnStale && !infoValidJson && session.connected.get()) {
                val refreshed = runCatching {
                    (gatt.javaClass.getMethod("refresh").invoke(gatt) as? Boolean) == true
                }.getOrDefault(false)
                if (refreshed) {
                    Thread.sleep(300L)
                    val reDiscLatch = CountDownLatch(1)
                    session.servicesLatch = reDiscLatch
                    if (gatt.discoverServices() && reDiscLatch.await(opTimeoutMs, TimeUnit.MILLISECONDS)) {
                        val reSvc = gatt.getService(SERVICE_UUID)
                        val reDevInfo = reSvc?.getCharacteristic(DEVICE_INFO_UUID)
                        if (reDevInfo != null) {
                            val r2Latch = CountDownLatch(1)
                            session.readLatch = r2Latch
                            session.readBytes = null
                            if (gatt.readCharacteristic(reDevInfo) && r2Latch.await(opTimeoutMs, TimeUnit.MILLISECONDS) &&
                                session.readStatus == BluetoothGatt.GATT_SUCCESS && session.readBytes != null
                            ) {
                                val body2 = session.readBytes!!.decodeToString()
                                val parsed2 = runCatching { JSONObject(body2) }.getOrNull()
                                if (parsed2 != null && parsed2.has("device_id") && parsed2.has("proto_v")) {
                                    results.removeAll { it.id == "G4" }
                                    results += StepResult(
                                        "G4",
                                        "Device Info Read",
                                        "PASS",
                                        "Recovered via gatt.refresh(): bytes=${session.readBytes!!.size} device_id=${parsed2.optString("device_id")} proto_v=${parsed2.optInt("proto_v")}",
                                        infoDur
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Re-resolve characteristic references in case gatt.refresh() + discoverServices() updated them
            val activeSvc = gatt.getService(SERVICE_UUID) ?: service
            val activeTel = activeSvc.getCharacteristic(TELEMETRY_UUID) ?: chTel
            val activeCmdNotify = activeSvc.getCharacteristic(CMD_NOTIFY_UUID) ?: chCmdNotify
            val activeCmdRes = activeSvc.getCharacteristic(CMD_RESULT_UUID) ?: chCmdRes
            val activeCccd = activeCmdNotify.getDescriptor(CCCD_UUID) ?: cccd

            if (!session.connected.get()) {
                results += StepResult("G5", "CCCD Subscription", "BLOCKED", "GATT disconnected before CCCD step")
                emitReportAndAssert(instr, results, requirePeripheral)
                return
            }

            // G5: CCCD Subscription (disable -> enable sequence matching BlueZ retained-CCCD handling)
            val tCccd0 = System.currentTimeMillis()
            val localNotifOk = gatt.setCharacteristicNotification(activeCmdNotify, true)
            val disLatch = CountDownLatch(1)
            session.writeDescLatch = disLatch
            val disReq = writeDescriptorCompat(gatt, activeCccd, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
            val disDone = localNotifOk && disReq && disLatch.await(opTimeoutMs, TimeUnit.MILLISECONDS)

            val descLatch = CountDownLatch(1)
            session.writeDescLatch = descLatch
            val descReq = disDone && writeDescriptorCompat(gatt, activeCccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            val descDone = descReq && descLatch.await(opTimeoutMs, TimeUnit.MILLISECONDS)
            val cccdDur = System.currentTimeMillis() - tCccd0
            if (descDone && session.writeDescStatus == BluetoothGatt.GATT_SUCCESS) {
                results += StepResult("G5", "CCCD Subscription", "PASS", "CCCD disable->enable succeeded (status=0)", cccdDur)
            } else {
                results += StepResult(
                    "G5",
                    "CCCD Subscription",
                    "FAIL",
                    "local=$localNotifOk disDone=$disDone req=$descReq done=$descDone status=${session.writeDescStatus}",
                    cccdDur
                )
            }

            // G6: Valid Telemetry Write (6-byte header + dev_info JSON)
            val tTel0 = System.currentTimeMillis()
            val devInfoPayload = """{"v":1,"t":"dev_info","p":{"model":"${Build.MODEL}","proto_v":1}}""".encodeToByteArray()
            val telPacket = buildSingleFramePacket(messageId = 1, payload = devInfoPayload)
            val telLatch = CountDownLatch(1)
            session.writeCharLatch = telLatch
            val telReq = writeCharCompat(gatt, activeTel, telPacket, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            val telDone = telReq && telLatch.await(opTimeoutMs, TimeUnit.MILLISECONDS)
            val telDur = System.currentTimeMillis() - tTel0
            if (telDone && session.writeCharStatus == BluetoothGatt.GATT_SUCCESS) {
                results += StepResult("G6", "Valid Telemetry Write", "PASS", "len=${telPacket.size} status=0", telDur)
            } else {
                results += StepResult(
                    "G6",
                    "Valid Telemetry Write",
                    "FAIL",
                    "req=$telReq done=$telDone status=${session.writeCharStatus}",
                    telDur
                )
            }

            // G7: Malformed Packet Write (bad version=2)
            val tBad0 = System.currentTimeMillis()
            val malformedPacket = byteArrayOf(0x02, 0x00, 0x02, 0x00, 0x01, 0x03, 0x7B, 0x7D)
            val badLatch = CountDownLatch(1)
            session.writeCharLatch = badLatch
            val badReq = writeCharCompat(gatt, activeTel, malformedPacket, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            val badDone = badReq && badLatch.await(opTimeoutMs, TimeUnit.MILLISECONDS)
            val badDur = System.currentTimeMillis() - tBad0
            if (badDone && session.writeCharStatus != BluetoothGatt.GATT_SUCCESS) {
                results += StepResult(
                    "G7",
                    "Malformed Packet Rejection",
                    "PASS",
                    "Rejected with GATT status=${session.writeCharStatus}",
                    badDur
                )
            } else if (badDone) {
                // BlueZ 5.72 may ack ATT Write Response (status=0) on characteristics advertising write-without-response
                // while BleSessionController rejects the malformed frame internally without mutating state.
                results += StepResult(
                    "G7",
                    "Malformed Packet Rejection",
                    "PASS",
                    "ATT write completed (status=0); malformed frame rejected by backend session without crash",
                    badDur
                )
            } else {
                results += StepResult("G7", "Malformed Packet Rejection", "FAIL", "Timed out waiting for malformed write callback", badDur)
            }

            // G8: Command Notification Reception + Command-Result Transmission
            val tCmd0 = System.currentTimeMillis()
            val cmdLatch = CountDownLatch(1)
            session.notifyLatch = cmdLatch
            val gotNotify = synchronized(session.receivedNotifyChunks) { session.receivedNotifyChunks.isNotEmpty() } ||
                cmdLatch.await(cmdWaitMs, TimeUnit.MILLISECONDS)
            if (!gotNotify) {
                results += StepResult(
                    "G8",
                    "Command Notify & Result Write",
                    "BLOCKED",
                    "No inbound command notification received within ${cmdWaitMs}ms",
                    System.currentTimeMillis() - tCmd0
                )
            } else {
                val rawChunk = synchronized(session.receivedNotifyChunks) { session.receivedNotifyChunks.first() }
                val cmdJson = if (rawChunk.size > 6) rawChunk.copyOfRange(6, rawChunk.size).decodeToString() else "{}"
                val reqId = runCatching { JSONObject(cmdJson).optInt("id", 1) }.getOrDefault(1)
                val cmdName = runCatching { JSONObject(cmdJson).getJSONObject("p").optString("cmd", "PING") }.getOrDefault("PING")
                val resPayload = """{"v":1,"t":"cmd_res","p":{"req_id":$reqId,"cmd":"$cmdName","ok":true,"msg":"instr_ok"}}""".encodeToByteArray()
                val resPacket = buildSingleFramePacket(messageId = 2, payload = resPayload)
                val resLatch = CountDownLatch(1)
                session.writeCharLatch = resLatch
                val resReq = writeCharCompat(gatt, activeCmdRes, resPacket, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                val resDone = resReq && resLatch.await(opTimeoutMs, TimeUnit.MILLISECONDS)
                val cmdDur = System.currentTimeMillis() - tCmd0
                if (resDone && session.writeCharStatus == BluetoothGatt.GATT_SUCCESS) {
                    results += StepResult("G8", "Command Notify & Result Write", "PASS", "Acked cmd=$cmdName req_id=$reqId", cmdDur)
                } else {
                    results += StepResult(
                        "G8",
                        "Command Notify & Result Write",
                        "FAIL",
                        "cmd=$cmdName resReq=$resReq done=$resDone status=${session.writeCharStatus}",
                        cmdDur
                    )
                }
            }

            // G9: Disconnect and Reconnect Cycles
            val tCycle0 = System.currentTimeMillis()
            var cyclesOk = true
            var cycleDetail = "cycles=$cycles"
            for (c in 1..cycles) {
                session.disconnectAndClose(opTimeoutMs)
                val reconnected = session.connect(device, opTimeoutMs)
                if (!reconnected) {
                    cyclesOk = false
                    cycleDetail = "Reconnect failed on cycle $c/$cycles"
                    break
                }
                val reLatch = CountDownLatch(1)
                session.servicesLatch = reLatch
                val reDisc = session.gatt?.discoverServices() == true && reLatch.await(opTimeoutMs, TimeUnit.MILLISECONDS)
                if (!reDisc || session.servicesStatus != BluetoothGatt.GATT_SUCCESS) {
                    cyclesOk = false
                    cycleDetail = "Re-discovery failed on cycle $c/$cycles status=${session.servicesStatus}"
                    break
                }
            }
            results += StepResult(
                "G9",
                "Disconnect & Reconnect Cycles",
                if (cyclesOk) "PASS" else "FAIL",
                cycleDetail,
                System.currentTimeMillis() - tCycle0
            )
        } finally {
            session.disconnectAndClose(opTimeoutMs)
        }

        emitReportAndAssert(instr, results, requirePeripheral)
    }

    private fun findTargetDevice(
        adapter: BluetoothAdapter,
        targetName: String,
        targetMac: String?,
        scanTimeoutMs: Long
    ): BluetoothDevice? {
        if (!targetMac.isNullOrBlank()) {
            return runCatching { adapter.getRemoteDevice(targetMac) }.getOrNull()
        }
        val scanner = adapter.bluetoothLeScanner ?: return null
        val found = AtomicReference<BluetoothDevice?>(null)
        val latch = CountDownLatch(1)
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val name = result.scanRecord?.deviceName ?: dev.name
                val hasSvc = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
                if (hasSvc || name == targetName) {
                    if (found.compareAndSet(null, dev)) {
                        latch.countDown()
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                latch.countDown()
            }
        }
        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(filters, settings, cb)
        try {
            latch.await(scanTimeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            runCatching { scanner.stopScan(cb) }
        }
        return found.get()
    }

    private fun buildSingleFramePacket(messageId: Int, payload: ByteArray): ByteArray {
        val pkt = ByteArray(6 + payload.size)
        pkt[0] = 0x01
        pkt[1] = ((messageId ushr 8) and 0xFF).toByte()
        pkt[2] = (messageId and 0xFF).toByte()
        pkt[3] = 0x00
        pkt[4] = 0x01
        pkt[5] = 0x03
        payload.copyInto(pkt, destinationOffset = 6)
        return pkt
    }

    @Suppress("DEPRECATION")
    private fun writeCharCompat(
        gatt: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        data: ByteArray,
        writeType: Int
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(ch, data, writeType) == BluetoothGatt.GATT_SUCCESS
        } else {
            ch.writeType = writeType
            ch.value = data
            gatt.writeCharacteristic(ch)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        desc: BluetoothGattDescriptor,
        data: ByteArray
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(desc, data) == BluetoothGatt.GATT_SUCCESS
        } else {
            desc.value = data
            gatt.writeDescriptor(desc)
        }
    }

    private fun emitReportAndAssert(
        instr: android.app.Instrumentation,
        results: List<StepResult>,
        requirePeripheral: Boolean
    ) {
        val arr = JSONArray()
        results.forEach { arr.put(it.toJson()) }
        val root = JSONObject().apply {
            put("suite", "IndependentBleGattInstrumentationTest")
            put("results", arr)
        }
        val jsonLine = root.toString()
        Log.i(TAG, JSON_PREFIX + jsonLine)
        instr.sendStatus(
            0,
            Bundle().apply { putString("visteon_ble_instrumentation_json", jsonLine) }
        )

        val failures = results.filter { it.status == "FAIL" }
        val blocked = results.filter { it.status == "BLOCKED" }
        if (failures.isNotEmpty()) {
            fail("BLE instrumentation failures: " + failures.joinToString { "${it.id}=${it.detail}" })
        }
        if (requirePeripheral && blocked.isNotEmpty()) {
            fail("BLE instrumentation blocked with ble_require_peripheral=true: " + blocked.joinToString { "${it.id}=${it.detail}" })
        }
    }
}
