package org.maplibre.navigation.android.example.visteon.calls

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

enum class PhoneCallStatus(val label: String) {
    IDLE("No Active Call"),
    INCOMING("Incoming Call"),
    ONGOING("Ongoing Call"),
    MISSED("Missed Call"),
    ENDED("Call Ended")
}

data class PhoneCallRecord(
    val status: PhoneCallStatus,
    val callerName: String?,
    val phoneNumber: String?,
    val timestampMs: Long,
    val durationSeconds: Long? = null
)

data class PhoneCallsUiState(
    val hasPhoneStatePermission: Boolean = false,
    val hasCallLogPermission: Boolean = false,
    val hasContactsPermission: Boolean = false,
    val currentStatus: PhoneCallStatus = PhoneCallStatus.IDLE,
    val activeCallerName: String? = null,
    val activePhoneNumber: String? = null,
    val activeCallStartedAtMs: Long? = null,
    val recentCalls: List<PhoneCallRecord> = emptyList(),
    val lastUpdatedMs: Long = System.currentTimeMillis()
)

/**
 * Pure, deterministic call-state transition reducer for incoming, ongoing, missed, and ended calls.
 */
class CallStateReducer {
    var previousTelephonyState: Int = TelephonyManager.CALL_STATE_IDLE
        private set
    var wasRingingBeforeIdle: Boolean = false
        private set
    var callConnectedAtMs: Long? = null
        private set
    var currentNumber: String? = null
        private set
    var currentCallerName: String? = null
        private set

    data class TransitionResult(
        val status: PhoneCallStatus,
        val callerName: String?,
        val phoneNumber: String?,
        val startedAtMs: Long?,
        val completedRecord: PhoneCallRecord?
    )

    fun onTelephonyStateChanged(
        newState: Int,
        phoneNumber: String?,
        callerName: String?,
        nowMs: Long = System.currentTimeMillis()
    ): TransitionResult {
        if (!phoneNumber.isNullOrBlank()) {
            currentNumber = phoneNumber
        }
        if (!callerName.isNullOrBlank()) {
            currentCallerName = callerName
        }

        val result = when (newState) {
            TelephonyManager.CALL_STATE_RINGING -> {
                wasRingingBeforeIdle = true
                callConnectedAtMs = null
                TransitionResult(
                    status = PhoneCallStatus.INCOMING,
                    callerName = currentCallerName,
                    phoneNumber = currentNumber,
                    startedAtMs = nowMs,
                    completedRecord = null
                )
            }

            TelephonyManager.CALL_STATE_OFFHOOK -> {
                wasRingingBeforeIdle = false
                if (callConnectedAtMs == null) {
                    callConnectedAtMs = nowMs
                }
                TransitionResult(
                    status = PhoneCallStatus.ONGOING,
                    callerName = currentCallerName,
                    phoneNumber = currentNumber,
                    startedAtMs = callConnectedAtMs,
                    completedRecord = null
                )
            }

            else -> { // CALL_STATE_IDLE
                val completed = when {
                    previousTelephonyState == TelephonyManager.CALL_STATE_RINGING && wasRingingBeforeIdle -> {
                        PhoneCallRecord(
                            status = PhoneCallStatus.MISSED,
                            callerName = currentCallerName,
                            phoneNumber = currentNumber,
                            timestampMs = nowMs,
                            durationSeconds = 0L
                        )
                    }

                    previousTelephonyState == TelephonyManager.CALL_STATE_OFFHOOK -> {
                        val durSec = callConnectedAtMs?.let { ((nowMs - it) / 1000L).coerceAtLeast(0L) }
                        PhoneCallRecord(
                            status = PhoneCallStatus.ENDED,
                            callerName = currentCallerName,
                            phoneNumber = currentNumber,
                            timestampMs = nowMs,
                            durationSeconds = durSec
                        )
                    }

                    else -> null
                }

                wasRingingBeforeIdle = false
                callConnectedAtMs = null
                val finalStatus = if (completed?.status == PhoneCallStatus.MISSED) {
                    PhoneCallStatus.MISSED
                } else {
                    PhoneCallStatus.IDLE
                }
                val snapName = currentCallerName
                val snapNum = currentNumber
                currentNumber = null
                currentCallerName = null

                TransitionResult(
                    status = finalStatus,
                    callerName = if (finalStatus == PhoneCallStatus.MISSED) snapName else null,
                    phoneNumber = if (finalStatus == PhoneCallStatus.MISSED) snapNum else null,
                    startedAtMs = null,
                    completedRecord = completed
                )
            }
        }

        previousTelephonyState = newState
        return result
    }
}

/**
 * Dedicated Android Telephony call monitor strictly separate from mobile Notifications.
 * Detects incoming, ongoing, and missed calls via TelephonyManager + optional CallLog/Contacts lookup.
 */
object VisteonCallMonitorManager {

    private const val MAX_RECENT_CALLS = 15

    private val _state = MutableStateFlow(PhoneCallsUiState())
    val state: StateFlow<PhoneCallsUiState> = _state.asStateFlow()

    private val initialized = AtomicBoolean(false)
    private val reducer = CallStateReducer()

    @Volatile
    private var appContext: Context? = null

    private var telephonyCallbackRegistered = false
    private var receiverRegistered = false
    private var api31Callback: Any? = null

    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null

    private val phoneStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
            val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            @Suppress("DEPRECATION")
            val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            val mappedState = when (stateStr) {
                TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                else -> TelephonyManager.CALL_STATE_IDLE
            }
            handleCallStateEvent(mappedState, incomingNumber)
        }
    }

    fun requiredCallPermissions(): Array<String> = arrayOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        initialized.set(true)
        refreshPermissionsAndRegister()
    }

    fun refreshPermissionsAndRegister() {
        val ctx = appContext ?: return
        val hasPhone = hasPermission(ctx, Manifest.permission.READ_PHONE_STATE)
        val hasCallLog = hasPermission(ctx, Manifest.permission.READ_CALL_LOG)
        val hasContacts = hasPermission(ctx, Manifest.permission.READ_CONTACTS)

        _state.value = _state.value.copy(
            hasPhoneStatePermission = hasPhone,
            hasCallLogPermission = hasCallLog,
            hasContactsPermission = hasContacts,
            lastUpdatedMs = System.currentTimeMillis()
        )

        if (hasPhone) {
            registerPhoneListeners(ctx)
        }
        if (hasCallLog && _state.value.recentCalls.isEmpty()) {
            loadRecentCallsFromCallLog(ctx)
        }
    }

    fun clearRecentCallsDisplay() {
        _state.value = _state.value.copy(
            recentCalls = emptyList(),
            currentStatus = if (_state.value.currentStatus == PhoneCallStatus.MISSED) {
                PhoneCallStatus.IDLE
            } else {
                _state.value.currentStatus
            },
            lastUpdatedMs = System.currentTimeMillis()
        )
    }

    @SuppressLint("MissingPermission")
    private fun registerPhoneListeners(context: Context) {
        if (!receiverRegistered) {
            try {
                ContextCompat.registerReceiver(
                    context,
                    phoneStateReceiver,
                    IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
                    ContextCompat.RECEIVER_EXPORTED
                )
                receiverRegistered = true
            } catch (e: Exception) {
                Timber.w(e, "Failed registering phone state receiver")
            }
        }

        if (telephonyCallbackRegistered) return
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handleCallStateEvent(state, phoneNumber = null)
                    }
                }
                tm.registerTelephonyCallback(context.mainExecutor, cb)
                api31Callback = cb
                telephonyCallbackRegistered = true
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handleCallStateEvent(state, phoneNumber)
                    }
                }
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyListener = listener
                telephonyCallbackRegistered = true
            }
        } catch (se: SecurityException) {
            Timber.w(se, "Telephony callback denied (missing READ_PHONE_STATE)")
        } catch (e: Exception) {
            Timber.w(e, "Unable to register telephony callback")
        }
    }

    private fun handleCallStateEvent(telephonyState: Int, phoneNumber: String?) {
        val ctx = appContext ?: return
        val cleanNumber = phoneNumber?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedName = cleanNumber?.let { lookupContactName(ctx, it) }

        synchronized(this) {
            val transition = reducer.onTelephonyStateChanged(
                newState = telephonyState,
                phoneNumber = cleanNumber,
                callerName = resolvedName,
                nowMs = System.currentTimeMillis()
            )
            val updatedRecent = if (transition.completedRecord != null) {
                (listOf(transition.completedRecord) + _state.value.recentCalls).take(MAX_RECENT_CALLS)
            } else {
                _state.value.recentCalls
            }

            _state.value = _state.value.copy(
                currentStatus = transition.status,
                activeCallerName = transition.callerName,
                activePhoneNumber = transition.phoneNumber,
                activeCallStartedAtMs = transition.startedAtMs,
                recentCalls = updatedRecent,
                lastUpdatedMs = System.currentTimeMillis()
            )
        }

        if (telephonyState == TelephonyManager.CALL_STATE_IDLE && hasPermission(ctx, Manifest.permission.READ_CALL_LOG)) {
            loadRecentCallsFromCallLog(ctx)
        }
    }

    @SuppressLint("MissingPermission")
    private fun loadRecentCallsFromCallLog(context: Context) {
        if (!hasPermission(context, Manifest.permission.READ_CALL_LOG)) return
        try {
            val projection = arrayOf(
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION
            )
            val records = mutableListOf<PhoneCallRecord>()
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                val idxNum = cursor.getColumnIndex(CallLog.Calls.NUMBER)
                val idxName = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val idxType = cursor.getColumnIndex(CallLog.Calls.TYPE)
                val idxDate = cursor.getColumnIndex(CallLog.Calls.DATE)
                val idxDur = cursor.getColumnIndex(CallLog.Calls.DURATION)
                while (cursor.moveToNext() && records.size < MAX_RECENT_CALLS) {
                    val number = if (idxNum >= 0) cursor.getString(idxNum)?.trim()?.takeIf { it.isNotEmpty() } else null
                    val cachedName = if (idxName >= 0) cursor.getString(idxName)?.trim()?.takeIf { it.isNotEmpty() } else null
                    val type = if (idxType >= 0) cursor.getInt(idxType) else CallLog.Calls.INCOMING_TYPE
                    val dateMs = if (idxDate >= 0) cursor.getLong(idxDate) else System.currentTimeMillis()
                    val durSec = if (idxDur >= 0) cursor.getLong(idxDur) else null

                    val mappedStatus = when (type) {
                        CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> PhoneCallStatus.MISSED
                        CallLog.Calls.INCOMING_TYPE -> PhoneCallStatus.INCOMING
                        else -> PhoneCallStatus.ENDED
                    }
                    val resolvedName = cachedName ?: number?.let { lookupContactName(context, it) }
                    records.add(
                        PhoneCallRecord(
                            status = mappedStatus,
                            callerName = resolvedName,
                            phoneNumber = number,
                            timestampMs = dateMs,
                            durationSeconds = durSec
                        )
                    )
                }
            }
            if (records.isNotEmpty()) {
                _state.value = _state.value.copy(
                    recentCalls = records,
                    lastUpdatedMs = System.currentTimeMillis()
                )
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed querying CallLog")
        }
    }

    private fun lookupContactName(context: Context, phoneNumber: String): String? {
        if (!hasPermission(context, Manifest.permission.READ_CONTACTS)) return null
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber)
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun hasPermission(context: Context, permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
}
