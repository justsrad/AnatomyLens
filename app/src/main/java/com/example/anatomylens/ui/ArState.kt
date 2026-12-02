package com.example.anatomylens.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.anatomylens.ar.ArCamera
import com.example.anatomylens.ar.configureArSession
import com.example.anatomylens.tracking.BodyTracker
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Session
import java.util.concurrent.ExecutorService

/** Whether the camera runs through ARCore. */
sealed interface ArState {
    /** Still finding out (checking the device, or ARCore is being installed). */
    data object Pending : ArState

    class Ready(val camera: ArCamera) : ArState

    /** ARCore is not available. */
    data class Unavailable(val reason: ArUnavailableReason) : ArState {
        companion object {
            // For backward compatibility
            val DEFAULT = Unavailable(ArUnavailableReason.UNKNOWN)
        }
    }
}

/** Reasons why ARCore might be unavailable. */
enum class ArUnavailableReason {
    /** ARCore is not supported on this device. */
    NOT_SUPPORTED,
    /** ARCore needs to be installed/updated. */
    NEEDS_INSTALL,
    /** User denied ARCore installation. */
    INSTALL_DENIED,
    /** ARCore failed to initialize. */
    INITIALIZATION_FAILED,
    /** Unknown reason. */
    UNKNOWN,
    /** Camera permission was denied. */
    CAMERA_PERMISSION_DENIED
}

/**
 * Creates the ARCore session once the device turns out to support it (asking once to install
 * or update Google Play Services for AR if needed) and closes it when this leaves the
 * composition. Set the state to [ArState.Unavailable] to give up on ARCore.
 */
@Composable
fun rememberArState(tracker: BodyTracker, worker: ExecutorService): MutableState<ArState> {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val state = remember { mutableStateOf<ArState>(ArState.Pending) }

    DisposableEffect(lifecycle) {
        val handler = Handler(Looper.getMainLooper())
        var installRequested = false
        val attempt = object : Runnable {
            override fun run() {
                if (state.value != ArState.Pending || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
                state.value = try {
                    val apk = ArCoreApk.getInstance()
                    val availability = apk.checkAvailability(context)
                    val activity = context.findActivity()
                    when {
                        availability.isTransient -> {
                            handler.postDelayed(this, 200)
                            return
                        }
                        !availability.isSupported -> {
                            ArState.Unavailable(ArUnavailableReason.NOT_SUPPORTED)
                        }
                        activity == null -> ArState.Unavailable(ArUnavailableReason.UNKNOWN)
                        // The install prompt pauses the activity; this runs again when it resumes.
                        apk.requestInstall(activity, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                            installRequested = true
                            return
                        }
                        else -> {
                            val session = Session(context)
                            try {
                                configureArSession(session)
                            } catch (e: Exception) {
                                session.close()
                                throw e
                            }
                            ArState.Ready(ArCamera(session, tracker, worker))
                        }
                    }
                } catch (e: Exception) {
                    Log.w("ArState", "ARCore is not available; using the plain camera", e)
                    val reason = when {
                        e.message?.contains("Camera") == true -> ArUnavailableReason.CAMERA_PERMISSION_DENIED
                        else -> ArUnavailableReason.INITIALIZATION_FAILED
                    }
                    ArState.Unavailable(reason)
                }
            }
        }
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) attempt.run() }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            handler.removeCallbacksAndMessages(null)
            (state.value as? ArState.Ready)?.camera?.close()
        }
    }
    return state
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
