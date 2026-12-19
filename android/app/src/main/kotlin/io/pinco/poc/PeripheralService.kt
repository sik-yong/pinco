package io.pinco.poc

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.UUID

private val SERVICE_UUID = UUID.fromString("2065DDB6-FA24-45AF-BB0C-B9E1332A36A9")
private val TX_UUID = UUID.fromString("11544672-5378-458A-90DC-28820E78CAA1")
private val RX_UUID = UUID.fromString("9A21F2BB-EA39-45A9-BBAE-5DE3BF9E73BA")
private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
private const val CHANNEL_ID = "pinco_ble_poc"
private const val APP_VERSION = "0.1.0"

@SuppressLint("MissingPermission")
class PeripheralService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val manager by lazy { getSystemService(BluetoothManager::class.java) }
    private var server: BluetoothGattServer? = null
    private var generation = 0
    private var tx: BluetoothGattCharacteristic? = null
    private var registered: BluetoothGattService? = null
    private var refreshedLink: BluetoothDevice? = null   // 이 링크에서 서비스를 다시 등록한 Mac
    private val prefs by lazy { getSharedPreferences("ble", MODE_PRIVATE) }
    private var peer: BluetoothDevice? = null
    private var closingPeer = false
    private val linkMtus = mutableMapOf<BluetoothDevice, Int>()
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertising: AdvertiseCallback? = null
    private var boost: AdvertiseCallback? = null
    private var receiving: InboundMessage? = null
    private val expireAssembly = Runnable { receiving = null }
    private var outgoing: OutboundMessage? = null
    private var batch: SendBatch? = null
    private var stopReason: String? = null

    private data class SendBatch(val count: Int, val body: String, var remaining: Int = count)

    private val bluetoothState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            withPermission {
                when (manager.adapter?.state) {
                    BluetoothAdapter.STATE_ON -> openServer()
                    BluetoothAdapter.STATE_TURNING_ON -> Unit
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                        closeServer()
                        PocStatus.update("Bluetooth를 켜 주세요.")
                    }
                }
            }
        }
    }
    private var observingBluetooth = false

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (PocStatus.running) return START_NOT_STICKY
        if (BLE_PERMISSIONS.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            fail("주변 기기 권한이 필요합니다.")
            return START_NOT_STICKY
        }
        withPermission {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Pinco BLE PoC", NotificationManager.IMPORTANCE_LOW),
            )
            val openActivity = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Pinco BLE PoC")
                .setContentText("더미 데이터 연결 시험")
                .setContentIntent(openActivity)
                .setOngoing(true)
                .build()
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            PocStatus.running = true
            PocStatus.update("테스트 준비 중")
            // Bluetooth broadcasts can come from a privileged process outside the system UID.
            registerReceiver(bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), RECEIVER_EXPORTED)
            observingBluetooth = true
            openServer()
        }
        return START_NOT_STICKY
    }

    private fun openServer() {
        if (server != null) return
        val adapter = manager.adapter
        if (adapter == null) return fail("이 기기에서 Bluetooth를 사용할 수 없습니다.")
        if (!adapter.isEnabled) return PocStatus.update("Bluetooth를 켜 주세요.")
        advertiser = adapter.bluetoothLeAdvertiser
            ?: return fail("Mac 연결 준비에 실패했습니다.", "BLE advertiser를 사용할 수 없음")
        val gatt = manager.openGattServer(this, callback(++generation))
            ?: return fail("Mac 연결 준비에 실패했습니다.", "GATT 서버 열기 실패")
        server = gatt
        addPincoService(gatt)
    }

    private fun addPincoService(gatt: BluetoothGattServer) {
        registered = null
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val update = BluetoothGattCharacteristic(TX_UUID, BluetoothGattCharacteristic.PROPERTY_INDICATE, 0)
        val cccd = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED_MITM or
                BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED_MITM,
        )
        val write = BluetoothGattCharacteristic(
            RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED_MITM,
        )
        tx = update
        if (!update.addDescriptor(cccd) || !service.addCharacteristic(update) ||
            !service.addCharacteristic(write) || !gatt.addService(service)
        ) fail("Mac 연결 준비에 실패했습니다.", "GATT 서비스 등록 실패")
    }

    /**
     * Bluetooth를 껐다 켜면 다른 앱과의 등록 순서에 따라 Pinco handle이 바뀌는데, macOS는 페어링한 기기의
     * 옛 handle을 계속 써서 구독이 앱에 오지 않는다. 마지막 구독 때와 handle이 다르면 서비스를 다시 등록해
     * 연결된 Mac에 Service Changed가 가게 한다. 링크는 끊지 않으며, 구독에 성공하면 더는 실행되지 않는다.
     */
    private fun refreshStaleMac(gatt: BluetoothGattServer, device: BluetoothDevice) {
        val service = registered ?: return
        if (peer != null || device.bondState != BluetoothDevice.BOND_BONDED) return
        val last = prefs.getString(LAST_MAC, null) ?: return
        if (last.substringBefore(' ') != device.address || last == subscriptionKey(device, service)) return
        if (!gatt.removeService(service)) return PocStatus.note("서비스 다시 등록 실패")
        PocStatus.note("Mac이 기억한 서비스 위치가 달라 다시 등록")
        refreshedLink = device
        addPincoService(gatt)
    }

    private fun subscriptionKey(device: BluetoothDevice, service: BluetoothGattService) =
        "${device.address} ${service.instanceId}"

    private fun startAdvertising() {
        val radio = advertiser ?: return
        if (advertising != null || peer != null) return
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                main.post {
                    if (advertising === this && peer == null) {
                        PocStatus.update("Mac 연결 대기 중")
                        withPermission { startBoost(radio) }
                    }
                }
            }

            override fun onStartFailure(errorCode: Int) {
                main.post {
                    if (advertising === this) {
                        fail("Mac 연결 준비에 실패했습니다.", "BLE 발견 신호 시작 실패 ($errorCode)")
                    }
                }
            }
        }
        advertising = callback
        if (!advertise(radio, AdvertiseSettings.ADVERTISE_MODE_LOW_POWER, 0, callback)) advertising = null
    }

    /**
     * 끊긴 직후 30초만 자주 보내 Mac이 빨리 찾게 한다. 앱 타이머는 기기가 잠들면 멈추므로
     * 종료는 Bluetooth 스택의 timeout에 맡긴다. 실패해도 저전력 신호는 계속된다.
     */
    private fun startBoost(radio: BluetoothLeAdvertiser) {
        val fast = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                main.post { if (boost === this) PocStatus.note("빠른 발견 신호 시작") }
            }

            override fun onStartFailure(errorCode: Int) {
                main.post {
                    if (boost === this) {
                        boost = null
                        PocStatus.note("빠른 발견 신호 실패 ($errorCode)")
                        // 시작에 실패해도 프레임워크에 콜백이 남으므로 직접 지운다.
                        withPermission { radio.stopAdvertising(this) }
                    }
                }
            }
        }
        boost = fast
        if (!advertise(radio, AdvertiseSettings.ADVERTISE_MODE_BALANCED, BOOST_MS, fast)) boost = null
    }

    /** Bluetooth가 꺼지는 중이면 false. 이어지는 OFF/ON 브로드캐스트가 정리하고 다시 시작한다. */
    private fun advertise(
        radio: BluetoothLeAdvertiser, mode: Int, timeoutMs: Int, callback: AdvertiseCallback,
    ): Boolean = try {
        radio.startAdvertising(
            AdvertiseSettings.Builder()
                .setConnectable(true)
                .setAdvertiseMode(mode)
                .setTimeout(timeoutMs)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
                .build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE_UUID)).build(),
            callback,
        )
        true
    } catch (_: IllegalStateException) {
        PocStatus.note("Bluetooth가 꺼져 발견 신호를 시작하지 못함")
        false
    }

    private fun stopAdvertising() {
        val callback = advertising ?: return
        val fast = boost
        advertising = null
        boost = null
        advertiser?.stopAdvertising(callback)
        if (fast != null) advertiser?.stopAdvertising(fast)
    }

    private fun callback(epoch: Int) = object : BluetoothGattServerCallback() {
        // Binder callbacks are serialized with lifecycle changes on the main thread.
        private fun dispatch(block: (BluetoothGattServer) -> Unit) {
            main.post {
                val active = server
                if (epoch == generation && active != null) withPermission { block(active) }
            }
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) = dispatch {
            if (status == BluetoothGatt.GATT_SUCCESS && service.uuid == SERVICE_UUID) {
                registered = service
                startAdvertising()
            } else fail("Mac 연결 준비에 실패했습니다.", "GATT 서비스 등록 실패 ($status)")
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) = dispatch {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                linkMtus.remove(device)
                if (refreshedLink == device) refreshedLink = null
                if (peer == device) releaseSubscription()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) = dispatch { gatt ->
            val firstOnLink = linkMtus.put(device, mtu) == null
            if (peer == device && !closingPeer) PocStatus.note("ATT MTU $mtu")
            // Mac은 연결마다 암호화 뒤 MTU를 교환한다. Service Changed를 보낼 수 있는 첫 시점이다.
            if (firstOnLink) refreshStaleMac(gatt, device)
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor,
        ) = dispatch { gatt ->
            val enabled = if (peer == device && !closingPeer) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            if (!isCccd(descriptor)) {
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
            } else if (offset !in 0..enabled.size) {
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            } else {
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, enabled.copyOfRange(offset, enabled.size))
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) = dispatch { gatt ->
            val enable = value.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
            val disable = value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
            // 다시 등록하기 전 서비스로 온 요청이 대기열에 남아 있을 수 있으므로 현재 등록된 CCCD만 받는다.
            val current = registered != null && descriptor.characteristic === tx
            val valid = (peer == null || peer == device) && !closingPeer && current && isCccd(descriptor) &&
                !preparedWrite && offset == 0 && (enable || disable)
            if (!responseNeeded) return@dispatch
            if (valid && enable && peer == device && (outgoing != null || batch != null)) {
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                disconnect(gatt, device, "전송 중 새 CCCD 구독 요청")
                return@dispatch
            }
            val acknowledged = gatt.sendResponse(
                device, requestId, if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE,
                offset, null,
            )
            if (!valid || !acknowledged) return@dispatch
            if (enable) {
                peer = device
                registered?.let { prefs.edit().putString(LAST_MAC, subscriptionKey(device, it)).apply() }
                clearAssembly()
                stopAdvertising()
                PocStatus.update("Mac과 연결됨")
                PocStatus.note("ATT MTU ${linkMtus[device] ?: 23}")
                val hello = message("HELLO").put("app", APP_VERSION)
                // 다시 등록한 링크에서는 macOS가 다음 Service Changed를 버릴 수 있어 새 연결을 요청한다.
                if (refreshedLink == device) hello.put("relink", true)
                sendMessage(gatt, device, hello)
            } else if (disable && peer == device) {
                if (outgoing != null || batch != null) {
                    disconnect(gatt, device, "전송 중 구독 해제")
                } else {
                    // The OS can keep the BLE link alive after the Mac app unsubscribes.
                    releaseSubscription()
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) = dispatch { gatt ->
            if (!responseNeeded) return@dispatch
            if (peer != device || closingPeer || characteristic.uuid != RX_UUID) {
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return@dispatch
            }
            if (preparedWrite || offset != 0 || value.size > valueSize(device)) {
                clearAssembly()
                if (preparedWrite) PocStatus.note("ATT prepare write 거절")
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return@dispatch
            }
            val request = try {
                acceptFrame(value)?.let(::parseSend)
            } catch (_: IllegalArgumentException) {
                clearAssembly()
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return@dispatch
            }
            if (request != null && (batch != null || outgoing != null)) {
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return@dispatch
            }
            val acknowledged = gatt.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (request != null && acknowledged) {
                batch = request
                PocStatus.note("더미 전송 시작 · ${request.count}건")
                sendNextDummy(gatt, device)
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) = dispatch { gatt ->
            gatt.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) = dispatch { gatt ->
            if (peer != device || closingPeer) return@dispatch
            val message = outgoing ?: return@dispatch
            if (status != BluetoothGatt.GATT_SUCCESS) {
                disconnect(gatt, device, "Indication 실패 ($status)")
            } else if (!message.finished) {
                sendNextFrame(gatt, device, message)
            } else {
                outgoing = null
                sendNextDummy(gatt, device)
            }
        }
    }

    private fun isCccd(descriptor: BluetoothGattDescriptor): Boolean =
        descriptor.uuid == CCCD_UUID && descriptor.characteristic.uuid == TX_UUID

    private fun valueSize(device: BluetoothDevice): Int =
        minOf((linkMtus[device] ?: 23) - 3, MAX_VALUE_SIZE)

    private fun acceptFrame(frame: ByteArray): ByteArray? {
        require(frame.size in (HEADER_SIZE + 1)..MAX_VALUE_SIZE)
        val now = SystemClock.elapsedRealtime()
        if (frame[4].toInt() == 0 && frame[5].toInt() == 0) {
            clearAssembly()
            receiving = InboundMessage()
        }
        val complete = requireNotNull(receiving).accept(frame, now)
        if (complete != null) {
            clearAssembly()
        } else {
            main.removeCallbacks(expireAssembly)
            main.postDelayed(expireAssembly, ASSEMBLY_TIMEOUT_MS)
        }
        return complete
    }

    private fun clearAssembly() {
        main.removeCallbacks(expireAssembly)
        receiving = null
    }

    private fun parseSend(bytes: ByteArray): SendBatch {
        val json = try {
            val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            val tokens = JSONTokener(text)
            val obj = tokens.nextValue() as? JSONObject
            require(obj != null && tokens.nextClean() == '\u0000')
            obj
        } catch (error: CharacterCodingException) {
            throw IllegalArgumentException("UTF-8", error)
        } catch (error: JSONException) {
            throw IllegalArgumentException("JSON", error)
        }
        require(json.opt("v") == 1 && json.opt("t") == "SEND")
        val timestamp = when (val value = json.opt("ts")) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw IllegalArgumentException("ts")
        }
        require(timestamp in 0L..253_402_300_799_999L)
        val count = json.opt("n") as? Int
        val size = json.opt("size") as? Int
        require(count != null && count in 1..200 && size != null && size in 0..3500)
        val (unit, width) = when (json.opt("text")) {
            "ascii" -> "A" to 1
            "ko" -> "한" to 3
            "emoji" -> "🙂" to 4
            else -> throw IllegalArgumentException("text")
        }
        return SendBatch(count, unit.repeat(size / width))
    }

    private fun message(type: String): JSONObject =
        JSONObject().put("v", 1).put("t", type).put("ts", System.currentTimeMillis())

    private fun sendNextDummy(gatt: BluetoothGattServer, device: BluetoothDevice) {
        val request = batch ?: return
        if (request.remaining == 0) {
            batch = null
            PocStatus.note("더미 전송 완료 · ${request.count}건")
            return
        }
        request.remaining--
        sendMessage(gatt, device, message("DUMMY").put("seq", ++sequence).put("body", request.body))
    }

    private fun sendMessage(gatt: BluetoothGattServer, device: BluetoothDevice, json: JSONObject) {
        val data = json.toString().toByteArray(Charsets.UTF_8)
        val valueSize = valueSize(device)
        if (data.size > MAX_MESSAGE_SIZE || valueSize <= HEADER_SIZE) {
            disconnect(gatt, device, "프레임 길이 초과")
            return
        }
        nextId = (nextId + 1) and 0xffff
        val message = OutboundMessage(data, nextId, valueSize)
        outgoing = message
        sendNextFrame(gatt, device, message)
    }

    private fun sendNextFrame(gatt: BluetoothGattServer, device: BluetoothDevice, message: OutboundMessage) {
        val characteristic = requireNotNull(tx)
        val result = gatt.notifyCharacteristicChanged(device, characteristic, true, message.nextFrame())
        if (result != BluetoothStatusCodes.SUCCESS) disconnect(gatt, device, "Indication 시작 실패 ($result)")
    }

    private fun disconnect(gatt: BluetoothGattServer, device: BluetoothDevice, reason: String) {
        closingPeer = true
        clearAssembly()
        outgoing = null
        batch = null
        PocStatus.note(reason)
        PocStatus.update("Mac 연결을 다시 기다리는 중")
        gatt.cancelConnection(device)
    }

    private fun resetConnection() {
        peer = null
        closingPeer = false
        clearAssembly()
        outgoing = null
        batch = null
    }

    private fun releaseSubscription() {
        resetConnection()
        PocStatus.update("Mac 연결 대기 중")
        startAdvertising()
    }

    private fun closeServer() {
        generation++
        try {
            stopAdvertising()
        } catch (_: SecurityException) {
            // Platform revocation can race service shutdown.
        }
        advertiser = null
        val active = server
        server = null
        tx = null
        registered = null
        refreshedLink = null
        val device = peer
        resetConnection()
        linkMtus.clear()
        try {
            if (device != null) active?.cancelConnection(device)
        } catch (_: SecurityException) {
        } finally {
            try {
                active?.close()
            } catch (_: SecurityException) {
            }
        }
    }

    private inline fun withPermission(block: () -> Unit) {
        try {
            block()
        } catch (_: SecurityException) {
            fail("Bluetooth 권한 또는 서비스 시작 권한이 없습니다.")
        }
    }

    private fun fail(reason: String, detail: String? = null) {
        if (detail != null) PocStatus.note(detail)
        stopReason = reason
        stopSelf()
    }

    override fun onDestroy() {
        if (observingBluetooth) unregisterReceiver(bluetoothState)
        closeServer()
        stopForeground(STOP_FOREGROUND_REMOVE)
        PocStatus.running = false
        PocStatus.update(stopReason ?: "테스트 중지됨")
        super.onDestroy()
    }

    private companion object {
        const val BOOST_MS = 30_000
        const val LAST_MAC = "last_mac"
        var nextId = 0
        var sequence = 0L
    }
}
