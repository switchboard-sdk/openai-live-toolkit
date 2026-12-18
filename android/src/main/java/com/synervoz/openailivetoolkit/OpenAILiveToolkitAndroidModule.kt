package com.synervoz.openailivetoolkit

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.WritableMap
import com.synervoz.switchboard.sdk.Switchboard
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Android platform glue for the C++ TurboModule, called from OpenAILiveToolkit.ts.
 *
 * While the engine runs it holds the audio session: a microphone foreground service so
 * the conversation survives the screen locking, audio focus, and one of two routes. The media
 * route plays on a Bluetooth A2DP device in MODE_NORMAL while the phone's microphone listens.
 * The communication route uses MODE_IN_COMMUNICATION (engages the hardware AEC — Samsung keeps it
 * off otherwise) to a connected headset, else the built-in loudspeaker (never the earpiece).
 */
class OpenAILiveToolkitAndroidModule(private val reactContext: ReactApplicationContext) :
  ReactContextBaseJavaModule(reactContext) {

  override fun getName() = NAME

  override fun getConstants(): Map<String, Any> =
    mapOf(
      "documentsPath" to reactContext.filesDir.absolutePath,
      "cachePath" to reactContext.cacheDir.absolutePath,
      "device" to describeDevice(),
    )

  private val audioManager: AudioManager
    get() = reactContext.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

  private val mainHandler = Handler(Looper.getMainLooper())
  // On the main looper.
  private val timers = mutableMapOf<Int, Pair<Runnable, Promise>>()

  private val speech = OpenAILiveToolkitSpeech(reactContext.applicationContext)
  private val network = OpenAILiveToolkitNetwork(reactContext.applicationContext) { available ->
    reactContext.emitDeviceEvent(NETWORK_CHANGED_EVENT, available)
  }

  // The engine plays on regardless; JS logs the change.
  private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
    val name = when (change) {
      AudioManager.AUDIOFOCUS_GAIN -> "gained"
      AudioManager.AUDIOFOCUS_LOSS -> "lost"
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "lost for now"
      AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "lost, lowered"
      else -> "changed ($change)"
    }
    reactContext.emitDeviceEvent(AUDIO_FOCUS_CHANGED_EVENT, name)
  }
  private var focusRequest: AudioFocusRequest? = null

  // The route the session holds, null without one.
  @Volatile private var route: Route? = null

  // Emits BLUETOOTH_CHANGED_EVENT once Bluetooth devices settle, on the main looper.
  private var bluetoothCallback: AudioDeviceCallback? = null
  private val emitBluetoothChanged = Runnable {
    reactContext.emitDeviceEvent(BLUETOOTH_CHANGED_EVENT, null)
  }

  override fun invalidate() {
    network.stop()
    speech.shutdown()
    mainHandler.post {
      timers.keys.toList().forEach(::cancelPendingTimer)
      bluetoothCallback?.let { audioManager.unregisterAudioDeviceCallback(it) }
      bluetoothCallback = null
      mainHandler.removeCallbacks(emitBluetoothChanged)
    }
    super.invalidate()
  }

  /**
   * Start the foreground service, audio focus and the route for [microphone] ("phone" or
   * "bluetooth"). Resolves to the route, as [Route.toMap] has it. Call with the mic granted.
   */
  @ReactMethod
  fun startAudioSession(mixWithOthers: Boolean, microphone: String, promise: Promise) {
    try {
      val context = reactContext.applicationContext
      val intent = Intent(context, OpenAILiveToolkitService::class.java)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
      // The SDK, initialized from C++, needs it to find the input device the route asks for.
      Switchboard.setApplicationContext(context)
      val next = pickRoute(microphone)
      // A later re-route keeps this focus: changing its usage means giving it up, which lets
      // other apps play for a moment.
      requestAudioFocus(mixWithOthers, next.media)
      applyRoute(next, promise)
    } catch (e: Exception) {
      promise.reject("audio_session_error", e)
    }
  }

  /** Whether the session holds the route [startAudioSession] would pick for [microphone] now. */
  @ReactMethod(isBlockingSynchronousMethod = true)
  fun isAudioRouteCurrent(microphone: String): Boolean {
    val current = route ?: return true
    return pickRoute(microphone) == current
  }

  /**
   * Move the session to the route for [microphone]. Resolves to the route, or null without a
   * session. Suspend the engine's streams first.
   */
  @ReactMethod
  fun setAudioRoute(microphone: String, promise: Promise) {
    if (route == null) {
      promise.resolve(null)
      return
    }
    try {
      applyRoute(pickRoute(microphone), promise)
    } catch (e: Exception) {
      promise.reject("audio_session_error", e)
    }
  }

  /** Restore the normal audio mode and route, give up audio focus, and stop the foreground service. */
  @ReactMethod
  fun stopAudioSession(promise: Promise) {
    try {
      route = null
      disableCommunicationRoute()
      abandonAudioFocus()
      val context = reactContext.applicationContext
      context.stopService(Intent(context, OpenAILiveToolkitService::class.java))
      promise.resolve(null)
    } catch (e: Exception) {
      promise.reject("audio_session_error", e)
    }
  }

  /**
   * Other apps' audio pauses while the engine runs, or with [mixWithOthers] keeps playing, lowered
   * by the system.
   */
  private fun requestAudioFocus(mixWithOthers: Boolean, media: Boolean) {
    val gain = if (mixWithOthers) {
      AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
    } else {
      AudioManager.AUDIOFOCUS_GAIN
    }
    abandonAudioFocus()
    val am = audioManager
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
      val stream = if (media) AudioManager.STREAM_MUSIC else AudioManager.STREAM_VOICE_CALL
      @Suppress("DEPRECATION")
      am.requestAudioFocus(focusListener, stream, gain)
      return
    }
    val usage = if (media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION
    val attributes = AudioAttributes.Builder()
      .setUsage(usage)
      .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
      .build()
    val request = AudioFocusRequest.Builder(gain)
      .setAudioAttributes(attributes)
      .setOnAudioFocusChangeListener(focusListener, mainHandler)
      .build()
    am.requestAudioFocus(request)
    focusRequest = request
  }

  private fun abandonAudioFocus() {
    val am = audioManager
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
      @Suppress("DEPRECATION")
      am.abandonAudioFocus(focusListener)
      return
    }
    focusRequest?.let { am.abandonAudioFocusRequest(it) }
    focusRequest = null
  }

  /**
   * The media route when [microphone] is "phone" and an A2DP device is connected, else the
   * communication route to a connected headset, else the loudspeaker. LE Audio headsets take the
   * communication route.
   */
  private fun pickRoute(microphone: String): Route {
    val am = audioManager
    val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
    val a2dp = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
    if (microphone == "phone" && a2dp != null) {
      return Route(media = true, device = a2dp)
    }
    val devices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      am.availableCommunicationDevices
    } else {
      outputs.toList()
    }
    val device = (PREFERRED_HEADSET_TYPES + AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
      .firstNotNullOfOrNull { type -> devices.firstOrNull { it.type == type } }
    return Route(media = false, device = device)
  }

  /** Take [next] and resolve [promise] with it once it's active. */
  private fun applyRoute(next: Route, promise: Promise) {
    route = next
    if (next.media) {
      disableCommunicationRoute()
      promise.resolve(next.toMap())
      return
    }
    enableCommunicationRoute(next.device) { promise.resolve(next.toMap()) }
  }

  /** Enter communication mode, routed to [device], and call [done] once the route is active. */
  private fun enableCommunicationRoute(device: AudioDeviceInfo?, done: () -> Unit) {
    val am = audioManager
    am.mode = AudioManager.MODE_IN_COMMUNICATION
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
      routeLegacy(am, device)
      done()
      return
    }
    if (device == null) {
      done()
      return
    }
    selectDeviceAndWait(am, device, done)
  }

  /**
   * Select [device] and call [done] only once the route is active (or times out).
   * Bluetooth SCO connects asynchronously — resolving early would let the engine
   * open its mic stream before capture is ready and silence it.
   */
  @RequiresApi(Build.VERSION_CODES.S)
  private fun selectDeviceAndWait(am: AudioManager, device: AudioDeviceInfo, done: () -> Unit) {
    if (am.communicationDevice?.id == device.id) {
      done()
      return
    }
    val finished = AtomicBoolean(false)
    val holder = arrayOfNulls<AudioManager.OnCommunicationDeviceChangedListener>(1)
    fun finish() {
      if (finished.compareAndSet(false, true)) {
        holder[0]?.let { am.removeOnCommunicationDeviceChangedListener(it) }
        done()
      }
    }
    val listener = AudioManager.OnCommunicationDeviceChangedListener { active ->
      if (active?.id == device.id) finish()
    }
    holder[0] = listener
    am.addOnCommunicationDeviceChangedListener(Executor { it.run() }, listener)
    if (!am.setCommunicationDevice(device)) {
      finish()
      return
    }
    // SCO can take a couple of seconds; don't block start forever.
    Handler(Looper.getMainLooper()).postDelayed({ finish() }, ROUTE_TIMEOUT_MS)
  }

  /**
   * Resolves true after [ms], or false once cancelled. The toolkit's timers count down here
   * because React Native stops JS timers while the app is in the background.
   */
  @ReactMethod
  fun setTimer(id: Double, ms: Double, promise: Promise) {
    mainHandler.post {
      val key = id.toInt()
      val runnable = Runnable {
        timers.remove(key)
        promise.resolve(true)
      }
      timers[key] = runnable to promise
      mainHandler.postDelayed(runnable, ms.toLong())
    }
  }

  @ReactMethod
  fun cancelTimer(id: Double) {
    mainHandler.post { cancelPendingTimer(id.toInt()) }
  }

  // On the main looper, like everything that touches timers.
  private fun cancelPendingTimer(key: Int) {
    val (runnable, promise) = timers.remove(key) ?: return
    mainHandler.removeCallbacks(runnable)
    promise.resolve(false)
  }

  @ReactMethod(isBlockingSynchronousMethod = true)
  fun isNetworkAvailable(): Boolean = network.isAvailable()

  /** Whether audio plays on the loudspeaker. */
  @ReactMethod(isBlockingSynchronousMethod = true)
  fun isOnSpeaker(): Boolean {
    if (route?.media == true) {
      return false
    }
    val am = audioManager
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
      @Suppress("DEPRECATION")
      return am.isSpeakerphoneOn
    }
    return am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
  }

  /** Emit [NETWORK_CHANGED_EVENT] whenever [isNetworkAvailable] changes. */
  @ReactMethod
  fun watchNetwork() {
    network.watch()
  }

  /**
   * Whether a Bluetooth device is connected that the route for [microphone] would use: any, or
   * with "bluetooth" one with a microphone.
   */
  @ReactMethod(isBlockingSynchronousMethod = true)
  fun isBluetoothConnected(microphone: String): Boolean {
    val types = if (microphone == "bluetooth") BLUETOOTH_MIC_TYPES else BLUETOOTH_TYPES
    return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in types }
  }

  /** Emit [BLUETOOTH_CHANGED_EVENT] whenever a Bluetooth device connects or disconnects. */
  @ReactMethod
  fun watchBluetooth() {
    mainHandler.post {
      if (bluetoothCallback != null) {
        return@post
      }
      val callback = object : AudioDeviceCallback() {
        // A device connects one profile at a time; wait for them to settle. One that's gone
        // has taken the audio with it, so that can't wait.
        override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) =
          changed(added, BLUETOOTH_SETTLE_MS)

        override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) = changed(removed, 0)

        private fun changed(devices: Array<AudioDeviceInfo>, delayMs: Long) {
          if (devices.none { it.type in BLUETOOTH_TYPES }) {
            return
          }
          mainHandler.removeCallbacks(emitBluetoothChanged)
          mainHandler.postDelayed(emitBluetoothChanged, delayMs)
        }
      }
      // Also called right away with the devices connected now: one extra event.
      audioManager.registerAudioDeviceCallback(callback, mainHandler)
      bluetoothCallback = callback
    }
  }

  /** Resolves to a WAV file of [text] said in [language], such as "en-US", or "". */
  @ReactMethod
  fun synthesizeSpeech(text: String, language: String, promise: Promise) {
    speech.synthesize(text, language) { path -> promise.resolve(path) }
  }

  /**
   * Pack the newline-separated [paths] into a zip at [zipPath], in a folder named after it.
   * Resolves to "" when done, or why not.
   */
  @ReactMethod
  fun zipFiles(paths: String, zipPath: String, promise: Promise) {
    Thread {
      val zip = File(zipPath)
      try {
        zip.delete()
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
          paths.split('\n').filter { it.isNotEmpty() }.map(::File).forEach { file ->
            out.putNextEntry(ZipEntry("${zip.nameWithoutExtension}/${file.name}"))
            file.inputStream().use { it.copyTo(out) }
            out.closeEntry()
          }
        }
        promise.resolve("")
      } catch (e: Exception) {
        zip.delete()
        promise.resolve(e.message ?: e.toString())
      }
    }.start()
  }

  /** Open the share sheet with [path], a file in the app's cache directory. */
  @ReactMethod
  fun shareFile(path: String, promise: Promise) {
    try {
      val context = reactContext.applicationContext
      val uri = FileProvider.getUriForFile(context, "${context.packageName}.openailivetoolkit.files", File(path))
      val send = Intent(Intent.ACTION_SEND).apply {
        type = if (path.endsWith(".zip")) "application/zip" else "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        // On the intent's clip data, the read grant carries over to the app picked in the chooser.
        clipData = ClipData.newRawUri(null, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
      val chooser = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      (reactContext.currentActivity ?: context).startActivity(chooser)
      promise.resolve(null)
    } catch (e: Exception) {
      promise.reject("share_error", e)
    }
  }

  private fun disableCommunicationRoute() {
    val am = audioManager
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      am.clearCommunicationDevice()
    } else {
      @Suppress("DEPRECATION")
      run {
        am.stopBluetoothSco()
        am.isBluetoothScoOn = false
        am.isSpeakerphoneOn = false
      }
    }
    am.mode = AudioManager.MODE_NORMAL
  }

  /** Pre-API-31 routing to [device]: Bluetooth SCO, a wired/USB headset, else the loudspeaker. */
  @Suppress("DEPRECATION")
  private fun routeLegacy(am: AudioManager, device: AudioDeviceInfo?) {
    if (device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
      // SCO connects asynchronously; best-effort on legacy devices.
      am.startBluetoothSco()
      am.isBluetoothScoOn = true
      am.isSpeakerphoneOn = false
      return
    }
    if (am.isBluetoothScoOn) {
      am.stopBluetoothSco()
      am.isBluetoothScoOn = false
    }
    // Wired/USB routes automatically in comm mode; just don't force speaker.
    am.isSpeakerphoneOn = device == null || device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
  }

  /** The app, its version and build, the Android version and the device model, as the iOS log has them. */
  private fun describeDevice(): String {
    val context = reactContext.applicationContext
    val packageManager = context.packageManager
    @Suppress("DEPRECATION")
    val info = packageManager.getPackageInfo(context.packageName, 0)
    val build = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      info.longVersionCode
    } else {
      @Suppress("DEPRECATION")
      info.versionCode.toLong()
    }
    val name = packageManager.getApplicationLabel(context.applicationInfo)
    return "app $name ${info.versionName ?: "?"} ($build), ${context.packageName}, " +
      "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}"
  }

  companion object {
    const val NAME = "OpenAILiveToolkitAndroid"

    /** Device event with whether the network is available, after [watchNetwork]. */
    const val NETWORK_CHANGED_EVENT = "OpenAILiveToolkitNetworkChanged"

    /** Device event with how the audio focus [startAudioSession] took changed, such as "lost". */
    const val AUDIO_FOCUS_CHANGED_EVENT = "OpenAILiveToolkitAudioFocusChanged"

    /** Device event once a Bluetooth device connected or disconnected, after [watchBluetooth]. */
    const val BLUETOOTH_CHANGED_EVENT = "OpenAILiveToolkitBluetoothChanged"

    private const val ROUTE_TIMEOUT_MS = 3000L
    private const val BLUETOOTH_SETTLE_MS = 1000L

    // Bluetooth output types of devices with a microphone, and of any device.
    private val BLUETOOTH_MIC_TYPES = setOf(
      AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
      AudioDeviceInfo.TYPE_BLE_HEADSET,
    )
    private val BLUETOOTH_TYPES = BLUETOOTH_MIC_TYPES + setOf(
      AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
      AudioDeviceInfo.TYPE_BLE_SPEAKER,
      AudioDeviceInfo.TYPE_HEARING_AID,
    )

    // Headset output types, most-preferred first.
    private val PREFERRED_HEADSET_TYPES = listOf(
      AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
      AudioDeviceInfo.TYPE_BLE_HEADSET,
      AudioDeviceInfo.TYPE_WIRED_HEADSET,
      AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
      AudioDeviceInfo.TYPE_USB_HEADSET,
    )
  }
}

/** A session route: media over Bluetooth A2DP with the phone's mic, or the communication route. */
private class Route(val media: Boolean, val device: AudioDeviceInfo?) {
  // The platform hands out new AudioDeviceInfo objects; the id names the device.
  override fun equals(other: Any?) =
    other is Route && other.media == media && other.device?.id == device?.id

  override fun hashCode() = 31 * media.hashCode() + (device?.id ?: 0)

  /** For JS: `media`, and the `device` it plays on, for the log. */
  fun toMap(): WritableMap = Arguments.createMap().apply {
    putBoolean("media", media)
    putString("device", describe(device))
  }

  private fun describe(device: AudioDeviceInfo?): String {
    if (device == null) {
      return "the platform's pick"
    }
    val type = DEVICE_TYPE_NAMES[device.type] ?: "device type ${device.type}"
    if (device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
      return type
    }
    return "$type ${device.productName}"
  }

  private companion object {
    val DEVICE_TYPE_NAMES = mapOf(
      AudioDeviceInfo.TYPE_BLUETOOTH_A2DP to "Bluetooth A2DP",
      AudioDeviceInfo.TYPE_BLUETOOTH_SCO to "Bluetooth SCO",
      AudioDeviceInfo.TYPE_BLE_HEADSET to "Bluetooth LE headset",
      AudioDeviceInfo.TYPE_WIRED_HEADSET to "wired headset",
      AudioDeviceInfo.TYPE_WIRED_HEADPHONES to "wired headphones",
      AudioDeviceInfo.TYPE_USB_HEADSET to "USB headset",
      AudioDeviceInfo.TYPE_BUILTIN_SPEAKER to "loudspeaker",
    )
  }
}
