/*
 * Copyright (c) 2010-2023 Belledonne Communications SARL.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.telecom

import android.content.Context
import androidx.annotation.WorkerThread
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallException
import androidx.core.telecom.CallsManager
import android.os.Build
import androidx.annotation.UiThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.linphone.LinphoneApplication.Companion.coreContext
import org.linphone.core.Call
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.tools.Log
import org.linphone.utils.LinphoneUtils
import androidx.core.net.toUri
import androidx.core.text.isDigitsOnly
import org.linphone.LinphoneApplication.Companion.corePreferences
import org.linphone.compatibility.Compatibility

class TelecomManager
    @UiThread
    constructor(context: Context) {
    companion object {
        private const val TAG = "[Telecom Manager]"
    }

    private val callsManager = CallsManager(context)

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val map = HashMap<String, TelecomCallControlCallback>()

    private val coreListener = object : CoreListenerStub() {
        @WorkerThread
        override fun onCallStateChanged(
            core: Core,
            call: Call,
            state: Call.State?,
            message: String
        ) {
            if (state == Call.State.IncomingReceived || state == Call.State.OutgoingProgress) {
                if (isEnabled) {
                    onCallCreated(call)
                }
            }
        }

        @WorkerThread
        override fun onLastCallEnded(core: Core) {
            currentlyFollowedCalls = 0
        }
    }

    private val hasTelecomFeature = Compatibility.hasTelecomManagerFeature(context)

    private var isEnabled = true

    private var currentlyFollowedCalls: Int = 0

    init {
        Log.i(
            "$TAG Feature is [${if (hasTelecomFeature) "available" else "not available"}]"
        )
        if (hasTelecomFeature) {
            isEnabled = corePreferences.useTelecomManager
            if (isEnabled) {
                try {
                    callsManager.registerAppWithTelecom(CallsManager.CAPABILITY_SUPPORTS_VIDEO_CALLING)
                    Log.i("$TAG App has been registered")
                } catch (e: Exception) {
                    Log.e("$TAG Can't init TelecomManager: $e")
                    isEnabled = false
                }
            } else {
                Log.w("$TAG TelecomManager has been disabled by user")
            }
        } else {
            isEnabled = false
        }
    }

    @WorkerThread
    fun onCallCreated(call: Call) {
        Log.i("$TAG Call to [${call.remoteAddress.asStringUriOnly()}] created in state [${call.state}]")

        val address = call.callLog.remoteAddress
        var uri = address.asStringUriOnly().toUri()

        val direction = if (call.dir == Call.Dir.Outgoing) {
            CallAttributesCompat.DIRECTION_OUTGOING
        } else {
            CallAttributesCompat.DIRECTION_INCOMING
        }

        val capabilities = CallAttributesCompat.SUPPORTS_SET_INACTIVE or CallAttributesCompat.SUPPORTS_TRANSFER

        val conferenceInfo = LinphoneUtils.getConferenceInfoIfAny(call)
        val displayName = if (call.conference != null || conferenceInfo != null) {
            conferenceInfo?.subject ?: call.conference?.subject ?: LinphoneUtils.getDisplayName(address)
        } else {
            val friend = coreContext.contactsManager.findContactByAddress(address)
            if (friend != null) {
                // Try to use phone number as tel: URI instead of using full sip: URI
                // to improve display & contact matching on connected devices such as watches
                val username = address.username
                if (!username.isNullOrEmpty() && (username.startsWith("+") || username.isDigitsOnly())) {
                    Log.i("$TAG Using [tel:$username] URI instead of [$uri] in CallAttributes")
                    uri = "tel:$username".toUri()
                } else {
                    val phoneNumber = LinphoneUtils.getPhoneNumberLinkedToSipAddressByPresence(friend, address)
                    if (!phoneNumber.isNullOrEmpty()) {
                        val normalized = LinphoneUtils.getDefaultAccount()?.normalizePhoneNumber(phoneNumber) ?: phoneNumber
                        Log.i("$TAG Using [tel:$normalized] (from presence) URI instead of [$uri] in CallAttributes")
                        uri = "tel:$normalized".toUri()
                    }
                }

                friend.name.orEmpty().ifEmpty { LinphoneUtils.getDisplayName(address) }
            } else {
                LinphoneUtils.getDisplayName(address)
            }
        }

        val type = if (!call.core.isVideoEnabled) {
            Log.i("$TAG Video has been disabled completely at the Core level, using CALL_TYPE_AUDIO_CALL")
            CallAttributesCompat.CALL_TYPE_AUDIO_CALL
        } else if (Build.MANUFACTURER == "samsung") {
            // Contrary to what is written below about CALL_TYPE_VIDEO_CALL, on Samsung devices it creates various issues:
            // - For S23 series, it will prevent hearing sound on the earpiece when device is near the head ;
            // - On at least S26 and Z Fold 8 devices, it will make notifications received during a call using the earpiece switch to loudspeaker for a second or two.
            // It seems Samsung firmware behaves as if the call was actually in video mode and thus using the speaker.
            Log.w("$TAG Samsung device detected using Build.MANUFACTURER [${Build.MANUFACTURER}], applying workaround to prevent various issues")
            CallAttributesCompat.CALL_TYPE_AUDIO_CALL
        } else {
            // Always set type to video (if enabled in Core) as it indicates that video is supported, not that it's being used at the time
            // https://developer.android.com/reference/kotlin/androidx/core/telecom/CallAttributesCompat#CALL_TYPE_VIDEO_CALL()
            CallAttributesCompat.CALL_TYPE_VIDEO_CALL
        }

        scope.launch {
            try {
                val callAttributes = CallAttributesCompat(
                    displayName,
                    uri,
                    direction,
                    type,
                    capabilities,
                    isLogExcluded = true
                )
                Log.i("$TAG Adding call to Telecom's CallsManager with attributes [$callAttributes]")

                callsManager.addCall(
                    callAttributes,
                    { callType -> // onAnswer
                        Log.i("$TAG We're asked to answer the call with type [$callType]")
                        coreContext.postOnCoreThread {
                            if (LinphoneUtils.isCallIncoming(call.state)) {
                                Log.i("$TAG Answering call")
                                coreContext.answerCall(call)
                            }
                        }
                    },
                    { disconnectCause -> // onDisconnect
                        Log.i(
                            "$TAG We're asked to terminate the call with reason [$disconnectCause]"
                        )
                        coreContext.postOnCoreThread {
                            coreContext.terminateCall(call)
                        }
                        currentlyFollowedCalls -= 1
                    },
                    { // onSetActive
                        Log.i("$TAG We're asked to resume the call")
                        coreContext.postOnCoreThread {
                            Log.i("$TAG Resuming call")
                            call.resume()
                        }
                    },
                    { // onSetInactive
                        Log.i("$TAG We're asked to pause the call")
                        coreContext.postOnCoreThread {
                            Log.i("$TAG Pausing call")
                            call.pause()
                        }
                    }
                ) {
                    val callbacks = TelecomCallControlCallback(call, this, scope)

                    // We must first call setCallback on callControlScope before using it
                    callbacks.onCallControlCallbackSet()
                    currentlyFollowedCalls += 1
                    Log.i("$TAG Call added to Telecom's CallsManager")

                    coreContext.postOnCoreThread {
                        val callId = call.callLog.callId.orEmpty()
                        if (callId.isNotEmpty()) {
                            Log.i("$TAG Storing our callbacks for call ID [$callId]")
                            map[callId] = callbacks
                        }
                    }
                }
            } catch (ce: CallException) {
                Log.e("$TAG Failed to add call to Telecom's CallsManager: $ce")
            } catch (se: SecurityException) {
                Log.e("$TAG Security exception trying to add call to Telecom's CallsManager: $se")
            } catch (ise: IllegalArgumentException) {
                Log.e("$TAG Illegal argument exception trying to add call to Telecom's CallsManager: $ise")
            } catch (e: Exception) {
                Log.e("$TAG Exception trying to add call to Telecom's CallsManager: $e")
            }
        }
    }

    @WorkerThread
    fun onCoreStarted(core: Core) {
        Log.i("$TAG Core has been started")
        if (hasTelecomFeature && isEnabled) {
            core.addListener(coreListener)
        } else {
            Log.w(
                "$TAG android.software.telecom feature is not available, enable audio focus requests in Linphone SDK"
            )
            coreContext.core.config.setBool("audio", "android_disable_audio_focus_requests", false)
        }
    }

    @WorkerThread
    fun onCoreStopped(core: Core) {
        Log.i("$TAG Core is being stopped")
        if (isEnabled && hasTelecomFeature) {
            coreContext.core.removeListener(coreListener)
        }
    }

    @WorkerThread
    fun enable() {
        if (!isEnabled && hasTelecomFeature) {
            Log.i("$TAG Feature is available but wasn't enabled yet, doing it now")
            isEnabled = true
            coreContext.core.addListener(coreListener)
        }
    }

    @WorkerThread
    fun disable() {
        if (isEnabled && hasTelecomFeature) {
            Log.w("$TAG Feature is available but is being disabled by user")
            isEnabled = false
            coreContext.core.removeListener(coreListener)
        }
    }
}
