package io.github.ccch1mneyyy.dsh_app.notify

import io.github.ccch1mneyyy.dsh_app.i18n.AppStrings
import io.github.ccch1mneyyy.dsh_app.R
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry
import java.util.ArrayDeque

/**
 * Flutter bridge for chat notifications: MethodChannel `dsh/notify` (status / show / cancel /
 * openSettings / actionResult, the live activity's live / liveStatus / openLiveSettings, and a
 * live card countdown's scheduleTimer / cancelTimer in [TimerAlarm]),
 * EventChannel `dsh/notify/taps` (a notification was tapped) and `dsh/notify/actions` (an
 * approval button was tapped).
 *
 * Taps reach us as MainActivity's launch intent (cold start) or through onNewIntent (the activity
 * is singleTop). A tap that arrives before Dart listens is held and delivered on listen.
 */
class NotifyPlugin :
    FlutterPlugin,
    ActivityAware,
    MethodChannel.MethodCallHandler,
    EventChannel.StreamHandler,
    PluginRegistry.NewIntentListener {

    private lateinit var appContext: Context
    private val notifier by lazy { ChatNotifier(appContext) }
    private val main = Handler(Looper.getMainLooper())
    private lateinit var methods: MethodChannel
    private lateinit var events: EventChannel
    private lateinit var actions: EventChannel
    private lateinit var liveReplies: EventChannel
    private var actionSink: EventChannel.EventSink? = null
    private var liveReplySink: EventChannel.EventSink? = null
    private val pendingLiveReplies = ArrayDeque<Map<String, Any?>>()
    private var activity: ActivityPluginBinding? = null
    private var sink: EventChannel.EventSink? = null
    private var pendingTap: Map<String, Any?>? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        instance = this
        appContext = binding.applicationContext
        methods = MethodChannel(binding.binaryMessenger, "dsh/notify").also { it.setMethodCallHandler(this) }
        events = EventChannel(binding.binaryMessenger, "dsh/notify/taps").also { it.setStreamHandler(this) }
        actions = EventChannel(binding.binaryMessenger, "dsh/notify/actions").also {
            it.setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink) { actionSink = events }
                override fun onCancel(arguments: Any?) { actionSink = null }
            })
        }
        liveReplies = EventChannel(binding.binaryMessenger, "dsh/notify/live_replies").also {
            it.setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                    liveReplySink = events
                    while (pendingLiveReplies.isNotEmpty()) events.success(pendingLiveReplies.removeFirst())
                }
                override fun onCancel(arguments: Any?) { liveReplySink = null }
            })
        }
        // Defer stale live-activity cleanup past synchronous DshFlutterEngine.getOrCreate().
        main.post { if (instance === this) LiveActivity.refresh(appContext) }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methods.setMethodCallHandler(null)
        events.setStreamHandler(null)
        actions.setStreamHandler(null)
        liveReplies.setStreamHandler(null)
        actionSink = null
        liveReplySink = null
        pendingLiveReplies.clear()
        if (instance === this) instance = null
        sink = null
    }

    // ActivityAware

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding
        binding.addOnNewIntentListener(this)
        if (binding.activity.intent?.action == ChatNotifier.ACTION_OPEN) {
            notifier.takeTap(binding.activity.intent)?.let(::deliver)
        } else if (binding.activity.intent?.action == LiveActivity.ACTION_LIVE_REPLY) {
            takeLiveReply(binding.activity.intent)?.let(::deliverLiveReply)
        }
    }

    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = onAttachedToActivity(binding)

    override fun onDetachedFromActivity() {
        activity?.removeOnNewIntentListener(this)
        activity = null
    }

    override fun onNewIntent(intent: Intent): Boolean {
        if (intent.action == LiveActivity.ACTION_LIVE_REPLY) {
            val reply = takeLiveReply(intent) ?: return false
            deliverLiveReply(reply)
            return true
        }
        if (intent.action != ChatNotifier.ACTION_OPEN) return false
        val tap = notifier.takeTap(intent) ?: return false
        deliver(tap)
        return true
    }

    private fun deliver(tap: Map<String, Any?>) {
        val s = sink
        if (s != null) s.success(tap) else pendingTap = tap
    }

    private fun takeLiveReply(intent: Intent?): Map<String, Any?>? {
        if (intent?.action != LiveActivity.ACTION_LIVE_REPLY) return null
        val host = intent.getStringExtra("host")?.takeIf { it.isNotBlank() } ?: return null
        val sessionId = intent.getStringExtra("sessionId")?.takeIf { it.isNotBlank() && it.length <= 200 } ?: return null
        val text = intent.getStringExtra("text")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 4000 } ?: return null
        val mode = intent.getStringExtra("mode")?.takeIf { it == "steer" || it == "queue" } ?: "queue"
        intent.action = null
        intent.replaceExtras(android.os.Bundle())
        return mapOf("host" to host, "sessionId" to sessionId, "text" to text, "mode" to mode)
    }

    private fun deliverLiveReply(reply: Map<String, Any?>) {
        val deliver = {
            val s = liveReplySink
            if (s != null) s.success(reply) else pendingLiveReplies.addLast(reply)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) deliver() else main.post { deliver() }
    }

    // MethodChannel

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "status" -> result.success(notifier.status())
            "show" -> {
                val group = call.argument<String>("group")
                val key = call.argument<String>("key")
                val sessionId = call.argument<String>("sessionId")
                if (group.isNullOrEmpty() || key.isNullOrEmpty() || sessionId.isNullOrEmpty()) {
                    return result.error("bad_args", "group, key and sessionId are required", null)
                }
                notifier.show(
                    ChatNotifier.Post(
                        group = group,
                        key = key,
                        attention = call.argument<Boolean>("attention") == true,
                        title = call.argument<String>("title") ?: AppStrings.APP_NAME,
                        text = call.argument<String>("text") ?: "",
                        publicText = call.argument<String>("publicText") ?: AppStrings.get(appContext, R.string.notify_new_reminder),
                        sessionId = sessionId,
                        host = call.argument<String>("host") ?: "",
                        kind = call.argument<String>("kind") ?: "",
                        eventId = call.argument<String>("eventId"),
                        canApprove = call.argument<Boolean>("canApprove") == true,
                        fullText = call.argument<String>("fullText"),
                        reAlert = call.argument<Boolean>("reAlert") != false,
                    ),
                )
                result.success(null)
            }
            "actionResult" -> {
                val group = call.argument<String>("group")
                val key = call.argument<String>("key")
                if (group != null && key != null) notifier.finishAction(group, key, call.argument<String>("result") ?: "failed")
                result.success(null)
            }
            "cancel" -> {
                val group = call.argument<String>("group")
                val key = call.argument<String>("key")
                if (!group.isNullOrEmpty() && !key.isNullOrEmpty()) notifier.cancel(group, key)
                result.success(null)
            }
            "cancelGroup" -> {
                call.argument<String>("group")?.takeIf { it.isNotEmpty() }?.let(notifier::cancelGroup)
                result.success(null)
            }
            "cancelAll" -> {
                notifier.cancelAll()
                result.success(null)
            }
            "openSettings" -> result.success(openSettings(call.argument<String>("channel")))
            "live" -> {
                val args = call.arguments as? Map<*, *>
                val forceRefresh = call.argument<Boolean>("forceRefresh") == true
                val locale = AppStrings.supportedLanguage(call.argument<String>("locale"))
                if (locale != null) {
                    LiveActivity.refreshChannelIfExists(appContext, localeOverride = locale)
                }
                LiveActivity.update(
                    appContext,
                    enabled = call.argument<Boolean>("enabled") != false,
                    packId = call.argument<String>("packId"),
                    agent = LiveContent.fromMap(call.argument<Map<*, *>>("activity"), args),
                    forceRefresh = forceRefresh,
                )
                result.success(null)
            }
            "liveStatus" -> {
                val fresh = (call.arguments as? Map<*, *>)?.get("fresh") == true
                // HyperOS answers its focus check over a binder call into SystemUI: not on the main thread.
                Thread {
                    val status = runCatching { LiveActivity.status(appContext, fresh = fresh) }.getOrNull()
                    main.post { result.success(status) }
                }.start()
            }
            "openLiveSettings" -> result.success(openLiveSettings())
            "updateChannels", "refreshLiveChannel" -> {
                val locale = AppStrings.supportedLanguage((call.arguments as? Map<*, *>)?.get("locale") as? String)
                notifier.ensureChannels(localeOverride = locale)
                result.success(null)
            }
            "scheduleTimer" -> {
                runCatching { TimerAlarm.schedule(appContext, call) }
                    .onSuccess { result.success(null) }
                    .onFailure { result.error("timer_alarm", it.message, null) }
            }
            "cancelTimer" -> {
                call.argument<String>("id")?.takeIf { it.isNotEmpty() }?.let { TimerAlarm.cancel(appContext, it) }
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    /** Opens the system notification settings (or the app info page on ROMs without one). */
    private fun openSettings(channel: String?): Boolean = start(listOf(notifier.settingsIntent(channel), notifier.detailsIntent()))

    /** This app's `dsh-live` channel when silenced, else its 「实时活动」 switch, else notification settings. */
    private fun openLiveSettings(): Boolean = start(
        buildList {
            LiveActivity.blockedChannelSettingsIntent(appContext)?.let(::add)
            add(LiveActivity.settingsIntent(appContext))
            add(notifier.settingsIntent(null))
            add(notifier.detailsIntent())
        },
    )

    private fun start(intents: List<Intent>): Boolean {
        val host = activity?.activity
        for (intent in intents) {
            val started = runCatching {
                if (host != null) host.startActivity(intent)
                else appContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            if (started) return true
        }
        return false
    }

    // EventChannel

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        sink = events
        pendingTap?.let {
            pendingTap = null
            events.success(it)
        }
    }

    override fun onCancel(arguments: Any?) {
        sink = null
    }

    companion object {
        @Volatile private var instance: NotifyPlugin? = null

        /** Sends a tapped approval button to Flutter; false when nothing listens (no engine yet). */
        fun dispatchAction(action: Map<String, Any?>): Boolean {
            val plugin = instance ?: return false
            val target = plugin.actionSink ?: return false
            return if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { target.success(action) }.isSuccess
            } else {
                plugin.main.post {
                    if (instance === plugin) runCatching { plugin.actionSink?.success(action) }
                }
                true
            }
        }

        /** Sends a tapped Stop button on the running live activity to Dart's `liveStop` handler on main thread. */
        fun dispatchLiveReply(host: String, sessionId: String, text: String, mode: String): Boolean {
            val plugin = instance ?: return false
            if (host.isBlank() || sessionId.isBlank() || text.isBlank()) return false
            val safeMode = if (mode == "steer") "steer" else "queue"
            plugin.deliverLiveReply(mapOf("host" to host, "sessionId" to sessionId, "text" to text, "mode" to safeMode))
            return true
        }

        /** Sends a tapped Stop button on the running live activity to Dart's `liveStop` handler on main thread. */
        fun emitLiveStop(host: String, sessionId: String): Boolean {
            val plugin = instance ?: return false
            val args = mapOf("host" to host, "sessionId" to sessionId)
            plugin.main.post {
                if (instance === plugin) {
                    runCatching { plugin.methods.invokeMethod("liveStop", args) }
                }
            }
            return true
        }
    }
}
