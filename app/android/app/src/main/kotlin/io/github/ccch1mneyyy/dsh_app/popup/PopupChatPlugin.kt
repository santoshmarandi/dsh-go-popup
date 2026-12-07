package io.github.ccch1mneyyy.dsh_app.popup

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl

/**
 * MethodChannel `dsh/popup_chat` for the simplified floating Pop-up Chat overlay.
 */
class PopupChatPlugin : FlutterPlugin, ActivityAware {
    private lateinit var context: Context
    private lateinit var channel: MethodChannel
    private var activity: Activity? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        channel = MethodChannel(binding.binaryMessenger, CHANNEL)
        PopupChatOverlay.init(context, object : PopupChatOverlay.Callback {
            override fun onSend(text: String, imagePath: String?, fresh: Boolean) {
                channel.invokeMethod("send", mapOf("text" to text, "imagePath" to imagePath, "fresh" to fresh))
            }

            override fun onStop() {
                channel.invokeMethod("stop", null)
            }

            override fun onNewChat() {
                channel.invokeMethod("newChat", null)
            }

            override fun onOpenApp() {
                bringAppToFront()
                channel.invokeMethod("openApp", null)
            }

            override fun onOpenBackgroundPopup() {
                PhoneControl.peek()?.preview?.setEnabled(true)
                channel.invokeMethod("openBackgroundPopup", null)
            }

            override fun onAnswerApproval(eventId: String, allow: Boolean) {
                channel.invokeMethod("answerApproval", mapOf("eventId" to eventId, "allow" to allow))
            }

            override fun onAnswerQuestion(eventId: String, choice: String) {
                channel.invokeMethod("answerQuestion", mapOf("eventId" to eventId, "choice" to choice))
            }

            override fun onStatusChanged(status: Map<String, Any?>) {
                channel.invokeMethod("statusChanged", status)
            }
        })
        channel.setMethodCallHandler(::onMethodCall)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        PopupChatOverlay.detach()
    }

    private fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "status" -> result.success(PopupChatOverlay.status())
            "setEnabled" -> {
                val want = call.argument<Boolean>("enabled") == true
                val st = PopupChatOverlay.setEnabled(want)
                result.success(st["enabled"] == true && (!want || st["canShow"] == true))
            }
            "setOpen" -> {
                PopupChatOverlay.setOpen(call.argument<Boolean>("open") == true)
                result.success(null)
            }
            "pushState" -> {
                val map = call.arguments as? Map<*, *>
                if (map != null) {
                    PopupChatOverlay.pushState(PopupChatSnapshot.fromMap(map))
                }
                result.success(null)
            }
            "requestOverlayPermission" -> {
                val ok = start(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                result.success(ok)
            }
            else -> result.notImplemented()
        }
    }

    private fun bringAppToFront() {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        } ?: return
        runCatching { context.startActivity(launch) }
    }

    private fun start(intent: Intent): Boolean = try {
        val a = activity
        if (a != null) a.startActivity(intent) else context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
    }

    override fun onDetachedFromActivityForConfigChanges() {
        activity = null
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        activity = binding.activity
    }

    override fun onDetachedFromActivity() {
        activity = null
    }

    companion object {
        const val CHANNEL = "dsh/popup_chat"
    }
}
