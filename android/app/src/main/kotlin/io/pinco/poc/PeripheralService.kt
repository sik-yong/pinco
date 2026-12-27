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
import android.companion.CompanionDeviceManager
import android.service.notification.NotificationListenerService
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
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors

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
    // 등록: 두 화면의 숫자를 사용자가 비교하고 양쪽에서 승인해야 이 Mac의 주소를 저장한다.
    private val owner get() = prefs.getString(OWNER, null)
    private var registerUntil = 0L                       // 등록 가능 시각(elapsedRealtime). 0이면 등록 중 아님
    private var newKey: ByteArray? = null                // 등록 중에 새로 만든 공개키
    private var keyReady = false                         // 서명 키를 준비했는지. 그 전에는 서버를 열지 않는다
    private var nonce: ByteArray? = null                 // Mac이 AUTH로 준 값. 구독마다 새 배열이라 구독의 구분자로도 쓴다
    private var ready = false                            // 이 구독에서 READY를 보내기 시작했는지. 그 뒤에만 알림을 보낸다
    private var signing = false                          // 다음 메시지를 서명하는 중
    private val sending get() = outgoing != null || signing
    private var number = 0L                              // 이 연결에서 서명한 메시지 수
    private var finalizing = false                       // 확정 READY를 보내고 Mac의 수신 확인을 기다리는 중
    private val recheckBond = Runnable {
        val mac = owner ?: return@Runnable
        withPermission {
            val adapter = manager.adapter ?: return@withPermission
            if (adapter.isEnabled && adapter.getRemoteDevice(mac).bondState == BluetoothDevice.BOND_NONE) unregister(UNPAIRED)
        }
    }
    private val expireRegistration = Runnable { fail(REGISTER_FAILED) }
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
    private val queue = ArrayDeque<Outgoing>()
    private var missed = 0                               // 연결이 없거나 밀려서 보내지 못한 알림 수. 내용은 두지 않는다
    private var reported = 0                             // 지금 보내는 READY에 적은 missed. 수신이 확인되면 뺀다
    private var notifying = false                        // 지금 보내는 메시지가 NOTIFY인지
    private var stopReason: String? = null

    private data class SendBatch(val count: Int, val body: String, var remaining: Int = count)

    private val bluetoothState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                val bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                // 다시 암호화·재페어링하는 동안 Android가 BOND_NONE을 잠깐 알리므로(실기기 확인) 등록 삭제만 잠시 뒤 다시 확인한다.
                // 지금 세션과 대기 전송은 바로 끊고, 새 보호 구독과 AUTH를 거친 뒤에만 다시 보낸다.
                if (bond == BluetoothDevice.BOND_NONE && device != null && device.address == owner) {
                    val gatt = server
                    val current = peer
                    if (gatt != null && current?.address == device.address && !closingPeer) {
                        withPermission { disconnect(gatt, current, "Mac 페어링 상태 확인 중") }
                    }
                    main.removeCallbacks(recheckBond)
                    main.postDelayed(recheckBond, 5_000)
                }
                return
            }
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
        when (intent?.action) {
            ACTION_CONFIRM -> {
                // 화면에 보였던 숫자의 연결이 그대로일 때만 승인한다.
                if (PocStatus.code != null && PocStatus.code == intent.getStringExtra(EXTRA_CODE)) {
                    PocStatus.confirmed = true
                    PocStatus.update("Mac에서도 등록을 누르세요.")
                    withPermission { finishRegistration() }
                }
                if (!PocStatus.running) stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UNREGISTER -> {
                unregister("등록을 해제했습니다.")
                return START_NOT_STICKY
            }
        }
        if (PocStatus.running) return START_NOT_STICKY
        if (owner == null && intent?.action != ACTION_REGISTER) {
            fail("먼저 Mac을 등록해 주세요.")
            return START_NOT_STICKY
        }
        if (BLE_PERMISSIONS.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            fail("주변 기기 권한이 필요합니다.")
            return START_NOT_STICKY
        }
        withPermission {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "연결 유지", NotificationManager.IMPORTANCE_LOW),
            )
            val openActivity = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Mac 연결 켜짐")
                .setContentText("선택한 앱의 새 알림을 Mac으로 보냅니다.")
                .setContentIntent(openActivity)
                .setOngoing(true)
                .build()
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            PocStatus.running = true
            active = this
            // 연결이 꺼진 동안 시스템이 리스너를 다시 붙이면 "꺼짐" 표시가 남은 채 붙어 있어 알림을 받지 못한다.
            NotificationRelay.rebind(this)
            PocStatus.update("연결 준비 중")
            if (owner == null) {
                registerUntil = SystemClock.elapsedRealtime() + REGISTER_MS
                main.postDelayed(expireRegistration, REGISTER_MS)
            }
            // Bluetooth broadcasts can come from a privileged process outside the system UID.
            val changes = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            changes.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            registerReceiver(bluetoothState, changes, RECEIVER_EXPORTED)
            observingBluetooth = true
            prepareKey()
        }
        return START_NOT_STICKY
    }

    /** Keystore 작업은 오래 걸릴 수 있어 주 스레드에서 하지 않는다. */
    private fun prepareKey() {
        val registering = owner == null
        worker.execute {
            val result = runCatching { if (registering) SigningKey.create() else ByteArray(0).takeIf { SigningKey.exists } }
            main.post {
                if (active !== this || stopReason != null) return@post
                val key = result.getOrElse {
                    return@post fail("이 휴대폰을 확인할 키를 준비하지 못했습니다. 다시 시도하세요.")
                } ?: return@post unregister("이 휴대폰을 확인할 키가 없습니다. Mac을 다시 등록하세요.")
                if (registering) newKey = key
                keyReady = true
                withPermission { openServer() }
            }
        }
    }

    private fun openServer() {
        if (server != null || !keyReady) return
        val adapter = manager.adapter
        if (adapter == null) return fail("이 기기에서 Bluetooth를 사용할 수 없습니다.")
        if (!adapter.isEnabled) return PocStatus.update("Bluetooth를 켜 주세요.")
        // 앱이 꺼진 동안 페어링이 지워졌으면 등록도 지운다. Bluetooth가 켜진 직후에는 목록이 덜 준비됐을 수
        // 있어 잠시 뒤 확인하며, 그 전에도 페어링되지 않은 기기의 구독은 받지 않는다.
        main.removeCallbacks(recheckBond)
        main.postDelayed(recheckBond, 5_000)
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

    private fun maySubscribe(device: BluetoothDevice): Boolean {
        val mac = owner ?: return SystemClock.elapsedRealtime() < registerUntil
        return device.address == mac && device.bondState == BluetoothDevice.BOND_BONDED
    }

    /**
     * 양쪽 승인이 모두 끝나면 서명한 READY를 보낸다. Mac은 서명을 확인한 뒤 저장한다. 이쪽 저장은 Mac이 받은 것을 확인한 뒤에 한다.
     * 그 사이 끊기면 저장하지 않으므로, Mac만 등록된 경우에도 새 키로 다시 등록할 수 있다.
     */
    private fun finishRegistration() {
        val gatt = server ?: return
        val device = peer ?: return
        if (PocStatus.code == null || !PocStatus.confirmed || nonce == null || finalizing || closingPeer || sending) return
        if (!mayRegister(device)) return fail(REGISTER_FAILED)
        finalizing = true
        sendReady(gatt, device)
    }

    private fun mayRegister(device: BluetoothDevice) =
        SystemClock.elapsedRealtime() < registerUntil && device.bondState == BluetoothDevice.BOND_BONDED

    private fun saveRegistration(device: BluetoothDevice) {
        // 확정 HELLO를 보내는 사이 시간이 지났거나 페어링이 지워졌을 수 있다.
        if (!mayRegister(device)) return fail(REGISTER_FAILED)
        // 저장에 실패하면 다음 실행에서 등록이 사라지므로 결과를 확인한다.
        if (!prefs.edit().putString(OWNER, device.address).putString(OWNER_NAME, device.name ?: "Mac").commit()) {
            return fail("등록 정보를 저장하지 못했습니다.")
        }
        main.removeCallbacks(expireRegistration)
        registerUntil = 0
        finalizing = false
        ready = true
        PocStatus.confirmed = false
        PocStatus.code = null
        showConnected(device)
    }

    private fun showConnected(device: BluetoothDevice) {
        PocStatus.update("Mac과 연결됨")
        PocStatus.note("ATT MTU ${linkMtus[device] ?: 23}")
    }

    /** AUTH를 받았고 앞 메시지(HELLO)의 전송도 끝났을 때 한 번만 서명 세션을 시작한다. 둘 중 늦은 쪽이 부른다. */
    private fun startSession(gatt: BluetoothGattServer, device: BluetoothDevice) {
        if (nonce == null || ready || sending || closingPeer) return
        if (owner == null) return finishRegistration()
        ready = true
        showConnected(device)
        sendReady(gatt, device)
    }

    private fun sendReady(gatt: BluetoothGattServer, device: BluetoothDevice) {
        val ready = message("READY")
        if (missed > 0) ready.put("missed", missed)
        reported = missed
        sendMessage(gatt, device, ready)
    }

    private fun waitingText() =
        if (owner == null) "Mac의 메뉴 막대에서 Pinco를 열고 Galaxy 등록을 선택하세요." else "Mac 연결 대기 중"

    private fun clearCode() {
        nonce = null
        number = 0
        ready = false
        signing = false
        finalizing = false
        PocStatus.confirmed = false
        PocStatus.code = null
    }

    private fun unregister(reason: String) {
        // LAST_MAC은 승인 정보가 아니라 macOS가 기억하는 handle 기록이라 다시 등록할 때 필요하다.
        val removed = prefs.edit().remove(OWNER).remove(OWNER_NAME).commit()
        // 인증번호를 보여 주던 Companion 연결도 함께 끊는다. Pinco는 Mac 한 대만 등록하므로 모두 지운다.
        // 실패해도 아래 연결·리스너 정리는 해야 한다.
        runCatching { getSystemService(CompanionDeviceManager::class.java).run { myAssociations.forEach { disassociate(it.id) } } }
        fail(if (removed) reason else "등록을 해제하지 못했습니다. 다시 시도해 주세요.")
    }

    private fun startAdvertising() {
        val radio = advertiser ?: return
        if (advertising != null || peer != null) return
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                main.post {
                    if (advertising === this && peer == null) {
                        PocStatus.update(waitingText())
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
            if (valid && enable && !maySubscribe(device)) {
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION, 0, null)
                PocStatus.note("등록하지 않은 기기의 연결을 거절함")
                return@dispatch
            }
            if (valid && enable && peer == device && (sending || batch != null)) {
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
                clearCode()
                val hello = message("HELLO").put("app", APP_VERSION)
                // 다시 등록한 링크에서는 macOS가 다음 Service Changed를 버릴 수 있어 새 연결을 요청한다.
                if (refreshedLink == device) hello.put("relink", true)
                else if (owner == null) {
                    val key = newKey ?: return@dispatch fail(REGISTER_FAILED)
                    hello.put("key", Base64.getEncoder().encodeToString(key))
                    PocStatus.code = SigningKey.fingerprint(key)
                }
                PocStatus.update(
                    when {
                        PocStatus.code != null -> "두 화면의 숫자를 확인하세요."
                        owner == null -> waitingText()
                        else -> "Mac 확인 중"
                    },
                )
                sendMessage(gatt, device, hello)
            } else if (disable && peer == device) {
                if (sending || batch != null) {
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
            var auth: ByteArray? = null
            val request = try {
                acceptFrame(value)?.let(::parseMessage)?.let { json ->
                    // AUTH는 구독마다 한 번, SEND는 READY를 보내기 시작한 뒤에만 받는다.
                    if (json.opt("t") == "AUTH") {
                        require(nonce == null && refreshedLink != device && (owner != null || PocStatus.code != null))
                        auth = Base64.getDecoder().decode(json.opt("nonce") as? String ?: "")
                        require(auth?.size == 32)
                        null
                    } else {
                        require(ready || finalizing)
                        parseSend(json)
                    }
                }
            } catch (_: IllegalArgumentException) {
                clearAssembly()
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return@dispatch
            }
            // 다른 메시지를 보내는 중이면 한 건은 기다렸다가 sendNext가 시작한다.
            if (request != null && batch != null) {
                gatt.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return@dispatch
            }
            val acknowledged = gatt.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (auth != null && acknowledged) {
                nonce = auth
                startSession(gatt, device)
            }
            if (request != null && acknowledged) {
                batch = request
                PocStatus.note("더미 전송 시작 · ${request.count}건")
                sendNext(gatt, device)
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
                missed -= reported
                reported = 0
                notifying = false
                if (finalizing) saveRegistration(device) else startSession(gatt, device)
                sendNext(gatt, device)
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

    private fun parseMessage(bytes: ByteArray): JSONObject {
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
        require(json.opt("v") == 1)
        val timestamp = when (val value = json.opt("ts")) {
            is Int -> value.toLong()
            is Long -> value
            else -> throw IllegalArgumentException("ts")
        }
        require(timestamp in 0L..253_402_300_799_999L)
        return json
    }

    private fun parseSend(json: JSONObject): SendBatch {
        require(json.opt("t") == "SEND")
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

    /** 연결되어 있으면 보내고, 아니면 개수만 센다. 끊긴 동안의 알림은 보관하지도 다시 보내지도 않는다. */
    internal fun offer(notification: Outgoing) {
        if (owner == null) return
        val gatt = server
        val device = peer
        if (gatt == null || device == null || closingPeer || !ready || queue.size == MAX_QUEUE) {
            missed++
            return
        }
        queue.addLast(notification)
        withPermission { sendNext(gatt, device) }
    }

    private fun sendNext(gatt: BluetoothGattServer, device: BluetoothDevice) {
        if (sending || closingPeer || !ready) return
        // 기다리는 사이 선택을 해제한 앱의 알림은 보내지 않는다.
        val chosen = if (queue.isEmpty()) emptySet() else NotificationRelay.chosen(this)
        queue.removeAll { it.source !in chosen }
        val next = queue.removeFirstOrNull() ?: return sendNextDummy(gatt, device)
        notifying = true
        sendMessage(gatt, device, notifyMessage(next))
    }

    /** 앱 이름과 제목을 먼저 넣고, 남는 자리에 맞춰 본문 끝을 자른다. */
    private fun notifyMessage(n: Outgoing): JSONObject {
        val json = JSONObject().put("v", 1).put("t", "NOTIFY").put("ts", n.postedAt)
            .put("app", cut(n.app, 60)).put("title", cut(n.title, 120))
        var body = cut(n.body, MAX_MESSAGE_SIZE)
        while (true) {
            val excess = json.put("body", body).toString().toByteArray(Charsets.UTF_8).size - MAX_JSON
            if (excess <= 0) return json
            // 글자당 최대 6바이트(JSON escape)이므로 넘친 만큼을 여러 번에 나눠 줄인다.
            body = cut(body, body.length - excess / 6 - 1)
        }
    }

    private fun cut(text: String, length: Int): String {
        if (text.length <= length) return text
        val end = if (text[length - 1].isHighSurrogate()) length - 1 else length
        return text.substring(0, end - 1).trimEnd { it.isHighSurrogate() } + "…"
    }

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
        val session = nonce
        if (session == null) {
            check(json.opt("t") == "HELLO")  // 서명 없이 나갈 수 있는 메시지는 HELLO뿐이다
            return transmit(gatt, device, json.toString().toByteArray(Charsets.UTF_8))
        }
        val data = json.put("n", ++number).toString().toByteArray(Charsets.UTF_8)
        signing = true
        worker.execute {
            val sealed = runCatching { SigningKey.seal(session, data) }
            main.post {
                // 서명하는 사이 끊기거나 새로 구독했으면 버린다.
                if (server !== gatt || nonce !== session || peer != device || closingPeer) return@post
                signing = false
                withPermission {
                    sealed.onSuccess { transmit(gatt, device, it) }
                        .onFailure { disconnect(gatt, device, "메시지 서명 실패") }
                }
            }
        }
    }

    private fun transmit(gatt: BluetoothGattServer, device: BluetoothDevice, data: ByteArray) {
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
        clearCode()
        clearAssembly()
        dropQueue()
        outgoing = null
        batch = null
        PocStatus.note(reason)
        PocStatus.update("Mac 연결을 다시 기다리는 중")
        gatt.cancelConnection(device)
    }

    private fun resetConnection() {
        peer = null
        closingPeer = false
        clearCode()
        clearAssembly()
        dropQueue()
        outgoing = null
        batch = null
    }

    private fun dropQueue() {
        missed += queue.size + if (notifying) 1 else 0
        notifying = false
        reported = 0
        queue.clear()
    }

    private fun releaseSubscription() {
        resetConnection()
        PocStatus.update(waitingText())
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
        registerUntil = 0
        closeServer()  // 종료를 기다리는 동안 늦은 콜백이 등록이나 전송을 이어 가지 못하게 한다
        stopSelf()
    }

    override fun onDestroy() {
        main.removeCallbacks(expireRegistration)
        main.removeCallbacks(recheckBond)
        if (observingBluetooth) unregisterReceiver(bluetoothState)
        closeServer()
        // 끝내지 못한 등록이나 해제한 등록의 키는 남기지 않는다. 작업 줄이 하나라 다음 등록의 키 생성보다 먼저 끝난다.
        if (owner == null) worker.execute { runCatching { SigningKey.delete() } }
        stopForeground(STOP_FOREGROUND_REMOVE)
        PocStatus.running = false
        active = null
        NotificationListenerService.requestUnbind(NotificationRelay.component(this))
        PocStatus.update(stopReason ?: "꺼짐")
        super.onDestroy()
    }

    companion object {
        const val ACTION_REGISTER = "register"
        const val ACTION_CONFIRM = "confirm"
        const val ACTION_UNREGISTER = "unregister"
        const val EXTRA_CODE = "code"
        const val OWNER = "owner"
        const val OWNER_NAME = "owner_name"
        private const val REGISTER_FAILED = "Mac을 등록하지 못했습니다. Mac과 휴대폰에서 등록을 다시 시작하세요."
        private const val UNPAIRED = "Mac과의 페어링이 지워져 등록을 해제했습니다."
        private const val REGISTER_MS = 120_000L
        /** 실행 중인 서비스. 알림 리스너와 같은 프로세스의 주 스레드에서만 쓴다. */
        internal var active: PeripheralService? = null
            private set
        private val worker = Executors.newSingleThreadExecutor()  // Keystore 전용. 일이 없으면 깨어나지 않는다
        private const val MAX_QUEUE = 20
        private const val MAX_JSON = MAX_MESSAGE_SIZE - 120  // 서명(2+72바이트)과 번호 필드 자리
        private const val BOOST_MS = 30_000
        private const val LAST_MAC = "last_mac"
        private var nextId = 0
        private var sequence = 0L
    }
}
