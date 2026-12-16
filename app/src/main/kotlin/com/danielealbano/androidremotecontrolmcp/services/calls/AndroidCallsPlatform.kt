package com.danielealbano.androidremotecontrolmcp.services.calls

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.annotation.RequiresPermission
import com.danielealbano.androidremotecontrolmcp.di.IoDispatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import javax.inject.Inject

private const val CURRENT_NUMBER_TIMEOUT_MS = 1_000L

/**
 * [CallsPlatform] over `TelecomManager`, `TelephonyManager`, `SubscriptionManager` and `AudioManager`. It is the only
 * code using the deprecated `acceptRingingCall`, `endCall`, `listen` and `PhoneStateListener`, which a normal app needs
 * without the dialer role: a legacy listener is also the only call state source that carries the number.
 */
class AndroidCallsPlatform
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    ) : CallsPlatform {
        private val telecom: TelecomManager get() = context.getSystemService(TelecomManager::class.java)
        private val telephony: TelephonyManager get() = context.getSystemService(TelephonyManager::class.java)
        private val subscriptions: SubscriptionManager
            get() = context.getSystemService(SubscriptionManager::class.java)

        override suspend fun callingSupported(): Boolean =
            withContext(ioDispatcher) {
                val features = context.packageManager
                features.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING) ||
                    (android.os.Build.VERSION.SDK_INT < 34 && features.hasSystemFeature(PackageManager.FEATURE_TELEPHONY))
            }

        @RequiresPermission(Manifest.permission.READ_PHONE_STATE)
        override suspend fun simData(): SimData =
            withContext(ioDispatcher) {
                val active =
                    subscriptions.activeSubscriptionInfoList.orEmpty().map {
                        SubscriptionData(
                            it.subscriptionId,
                            it.simSlotIndex,
                            it.displayName?.toString(),
                            it.carrierName?.toString(),
                        )
                    }
                val handles =
                    telecom.callCapablePhoneAccounts.map {
                        HandleData(it.id, it.componentName.flattenToString(), handleSubscriptionId(it))
                    }
                SimData(active, handles, defaultVoiceSubscriptionId())
            }

        @Suppress("DEPRECATION")
        @android.annotation.SuppressLint("MissingPermission")
        private fun handleSubscriptionId(handle: PhoneAccountHandle): Int =
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                telephony.getSubscriptionId(handle)
            } else {
                // TelephonyManager.getSubscriptionId(PhoneAccountHandle) needs API 30. Before that the id of a
                // SIM phone account handle is the subscription id as a string.
                handle.id.toIntOrNull() ?: SubscriptionManager.INVALID_SUBSCRIPTION_ID
            }

        @Suppress("DEPRECATION")
        private fun defaultVoiceSubscriptionId(): Int =
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                SubscriptionManager.getDefaultVoiceSubscriptionId()
            } else {
                // getDefaultVoiceSubscriptionId() was added in API 29; getDefaultSubscriptionId() is the public
                // pre-29 equivalent available in the Android 9 SDK.
                SubscriptionManager.getDefaultSubscriptionId()
            }

        @RequiresPermission(Manifest.permission.READ_PHONE_NUMBERS)
        override suspend fun phoneNumber(subscriptionId: Int): String =
            withContext(ioDispatcher) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    subscriptions.getPhoneNumber(subscriptionId)
                } else {
                    // SubscriptionManager.getPhoneNumber(int) was added in API 33.
                    @Suppress("DEPRECATION")
                    telephony.createForSubscriptionId(subscriptionId).line1Number.orEmpty()
                }
            }

        @RequiresPermission(Manifest.permission.READ_PHONE_STATE)
        override suspend fun callState(subscriptionId: Int): Int =
            withContext(ioDispatcher) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    telephony.createForSubscriptionId(subscriptionId).callStateForSubscription
                } else {
                    // TelephonyManager.getCallStateForSubscription() was added in API 31.
                    @Suppress("DEPRECATION")
                    telephony.createForSubscriptionId(subscriptionId).callState
                }
            }

        @Suppress("DEPRECATION")
        override suspend fun currentCallNumber(subscriptionId: Int): String? {
            val manager = telephony.createForSubscriptionId(subscriptionId)
            val first = CompletableDeferred<String?>()
            // PhoneStateListener's public no-arg constructor binds to the caller's Looper, so it is created on main.
            val listener = runOnMainThread { CallStateListener { _, number -> first.complete(number) } }
            manager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            return try {
                withTimeoutOrNull(CURRENT_NUMBER_TIMEOUT_MS) { first.await() }?.takeIf { it.isNotEmpty() }
            } finally {
                manager.listen(listener, PhoneStateListener.LISTEN_NONE)
            }
        }

        override suspend fun inCallAudio(): Boolean =
            withContext(ioDispatcher) {
                context.getSystemService(AudioManager::class.java).mode == AudioManager.MODE_IN_CALL
            }

        @RequiresPermission(Manifest.permission.CALL_PHONE)
        override suspend fun placeCall(
            number: String,
            handleId: String?,
            handleComponent: String?,
            speaker: Boolean,
        ) = withContext(ioDispatcher) {
            val extras = Bundle()
            if (handleId != null && handleComponent != null) {
                val component = requireNotNull(ComponentName.unflattenFromString(handleComponent))
                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, PhoneAccountHandle(component, handleId))
            }
            if (speaker) extras.putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
            telecom.placeCall(Uri.fromParts("tel", number, null), extras)
        }

        @Suppress("DEPRECATION")
        @RequiresPermission(Manifest.permission.ANSWER_PHONE_CALLS)
        override suspend fun acceptRingingCall() = withContext(ioDispatcher) { telecom.acceptRingingCall() }

        @Suppress("DEPRECATION")
        @RequiresPermission(Manifest.permission.ANSWER_PHONE_CALLS)
        override suspend fun endCall(): Boolean = withContext(ioDispatcher) { telecom.endCall() }

        @Suppress("DEPRECATION")
        override fun registerCallStateListener(callback: (state: Int, number: String?) -> Unit): AutoCloseable {
            val manager = telephony
            val listener = runOnMainThread { CallStateListener(callback) }
            manager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            return AutoCloseable { manager.listen(listener, PhoneStateListener.LISTEN_NONE) }
        }

        /** Instantiates [block] on the main thread (which has the Looper the no-arg PhoneStateListener binds to). */
        private fun <T> runOnMainThread(block: () -> T): T {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return block()
            val latch = java.util.concurrent.CountDownLatch(1)
            var result: Any? = null
            var failure: Throwable? = null
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    result = block()
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    latch.countDown()
                }
            }
            latch.await()
            failure?.let { throw it }
            @Suppress("UNCHECKED_CAST")
            return result as T
        }
    }

/** The legacy listener: the only call state callback that carries the number (with READ_CALL_LOG). */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
private class CallStateListener(
    private val onState: (state: Int, number: String?) -> Unit,
) : PhoneStateListener() {
    override fun onCallStateChanged(
        state: Int,
        phoneNumber: String?,
    ) {
        onState(state, phoneNumber)
    }
}
