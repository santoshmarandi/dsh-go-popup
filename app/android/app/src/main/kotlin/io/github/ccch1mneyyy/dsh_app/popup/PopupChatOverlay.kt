package io.github.ccch1mneyyy.dsh_app.popup

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.ccch1mneyyy.dsh_app.pet.PetScreenshot
import io.github.ccch1mneyyy.dsh_app.phone.a11y.PhoneA11yService
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Simplified, Antigravity-compatible floating Pop-up Chat overlay (bubble + expandable card).
 * Uses accessibility overlay when connected, else SYSTEM_ALERT_WINDOW (`TYPE_APPLICATION_OVERLAY`).
 */
internal object PopupChatOverlay {
    private const val TAG = "DshPopupChat"
    private const val PREFS = "dsh_popup_prefs"
    private const val K_ENABLED = "popup_chat_enabled"
    private const val K_SIDE_RIGHT = "popup_bubble_right"
    private const val K_FRACTION_Y = "popup_bubble_y"

    interface Callback {
        fun onSend(text: String, imagePath: String?, fresh: Boolean)
        fun onStop()
        fun onNewChat()
        fun onOpenApp()
        fun onOpenBackgroundPopup()
        fun onAnswerApproval(eventId: String, allow: Boolean)
        fun onAnswerQuestion(eventId: String, choice: String)
        fun onStatusChanged(status: Map<String, Any?>)
    }

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var callback: Callback? = null
    private var enabled = false
    private var cardOpen = false
    private var snapshot = PopupChatSnapshot.empty(appForeground = true)
    private var attachedScreenPath: String? = null
    private var attachedThumb: Bitmap? = null
    private var previewThumb: Bitmap? = null

    private var wm: WindowManager? = null
    private var usedA11yWm = false
    private var bubbleView: FrameLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleDot: View? = null
    private var bubbleLabel: TextView? = null
    private var cardView: LinearLayout? = null
    private var cardParams: WindowManager.LayoutParams? = null

    // Card widget refs for incremental updates without destroying EditText focus
    private var headerTitle: TextView? = null
    private var modelBadge: TextView? = null
    private var messagesScroll: ScrollView? = null
    private var messagesList: LinearLayout? = null
    private var statusRow: TextView? = null
    private var previewBanner: LinearLayout? = null
    private var previewBannerThumb: ImageView? = null
    private var previewBannerText: TextView? = null
    private var actionBar: LinearLayout? = null
    private var attachChip: LinearLayout? = null
    private var attachChipText: TextView? = null
    private var inputField: EditText? = null
    private var sendButton: TextView? = null

    fun init(context: Context, cb: Callback) {
        val ctx = context.applicationContext
        appContext = ctx
        callback = cb
        enabled = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_ENABLED, false)
        main.post { reconcile() }
    }

    fun detach() {
        main.post {
            callback = null
            tearDownWindows()
        }
    }

    fun isEnabled(): Boolean = enabled

    fun setEnabled(value: Boolean): Map<String, Any?> {
        val ctx = appContext
        enabled = value
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putBoolean(K_ENABLED, value)?.apply()
        if (!value) cardOpen = false
        main.post {
            reconcile()
            notifyStatus()
        }
        return status()
    }

    fun setOpen(open: Boolean) {
        main.post {
            cardOpen = open
            reconcile()
            notifyStatus()
        }
    }

    fun pushState(next: PopupChatSnapshot) {
        main.post {
            val prevWasVisible = shouldShow()
            snapshot = next
            val nextVisible = shouldShow()
            if (prevWasVisible != nextVisible) {
                reconcile()
            } else if (nextVisible) {
                if (cardOpen) updateCard() else updateBubble()
            }
        }
    }

    fun status(): Map<String, Any?> {
        val ctx = appContext
        val a11y = PhoneA11yService.instance != null
        val canDraw = ctx != null && Settings.canDrawOverlays(ctx)
        return mapOf(
            "enabled" to enabled,
            "open" to cardOpen,
            "showing" to (bubbleView?.isAttachedToWindow == true || cardView?.isAttachedToWindow == true),
            "accessibility" to a11y,
            "canDraw" to canDraw,
            "canShow" to (a11y || canDraw),
        )
    }

    private fun notifyStatus() {
        callback?.onStatusChanged(status())
    }

    private fun shouldShow(): Boolean {
        val ctx = appContext ?: return false
        if (!enabled) return false
        if (snapshot.appForeground) return false
        return PhoneA11yService.instance != null || Settings.canDrawOverlays(ctx)
    }

    private fun resolveWindowManager(): Pair<WindowManager, Int>? {
        val ctx = appContext ?: return null
        val a11y = PhoneA11yService.instance
        if (a11y != null) {
            usedA11yWm = true
            return (a11y.getSystemService(Context.WINDOW_SERVICE) as WindowManager) to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        }
        if (Settings.canDrawOverlays(ctx)) {
            usedA11yWm = false
            return (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager) to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        return null
    }

    private fun reconcile() {
        if (!shouldShow()) {
            tearDownWindows()
            return
        }
        val wantA11y = PhoneA11yService.instance != null
        if (wm != null && usedA11yWm != wantA11y) {
            tearDownWindows()
        }
        if (cardOpen) {
            removeBubble()
            ensureCard()
            updateCard()
        } else {
            removeCard()
            ensureBubble()
            updateBubble()
        }
    }

    private fun tearDownWindows() {
        removeCard()
        removeBubble()
        wm = null
    }

    // ---- Bubble ----------------------------------------------------------------------------------

    private fun ensureBubble() {
        if (bubbleView != null) return
        val ctx = appContext ?: return
        val (manager, winType) = resolveWindowManager() ?: return
        wm = manager

        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val onRight = prefs.getBoolean(K_SIDE_RIGHT, true)
        val fracY = prefs.getFloat(K_FRACTION_Y, 0.36f).coerceIn(0.1f, 0.85f)
        val metrics = ctx.resources.displayMetrics

        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 11), dp(ctx, 9), dp(ctx, 12), dp(ctx, 9))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(ctx, 24f)
                setColor(Color.parseColor("#EA0F172A"))
                setStroke(dp(ctx, 1), Color.parseColor("#5538BDF8"))
            }
            elevation = dpF(ctx, 6f)
        }

        val dot = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#38BDF8"))
            }
        }
        bubbleDot = dot
        pill.addView(dot, LinearLayout.LayoutParams(dp(ctx, 9), dp(ctx, 9)).apply { marginEnd = dp(ctx, 7) })

        val lbl = TextView(ctx).apply {
            text = "Chat"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        bubbleLabel = lbl
        pill.addView(lbl, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val container = FrameLayout(ctx).apply {
            addView(pill, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            winType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (onRight) metrics.widthPixels - dp(ctx, 120) else dp(ctx, 10)
            y = (metrics.heightPixels * fracY).roundToInt()
            title = "DSH Pop-up Bubble"
        }

        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false

        container.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!dragged && (abs(dx) > slop || abs(dy) > slop)) dragged = true
                    if (dragged) {
                        val m = ctx.resources.displayMetrics
                        params.x = (startX + dx.roundToInt()).coerceIn(0, (m.widthPixels - container.width).coerceAtLeast(0))
                        params.y = (startY + dy.roundToInt()).coerceIn(dp(ctx, 36), (m.heightPixels - container.height - dp(ctx, 40)).coerceAtLeast(dp(ctx, 36)))
                        runCatching { manager.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        cardOpen = true
                        reconcile()
                        notifyStatus()
                    } else {
                        val m = ctx.resources.displayMetrics
                        val mid = params.x + container.width / 2
                        val right = mid >= m.widthPixels / 2
                        params.x = if (right) (m.widthPixels - container.width - dp(ctx, 10)).coerceAtLeast(0) else dp(ctx, 10)
                        val fy = (params.y.toFloat() / m.heightPixels.coerceAtLeast(1)).coerceIn(0.1f, 0.85f)
                        prefs.edit().putBoolean(K_SIDE_RIGHT, right).putFloat(K_FRACTION_Y, fy).apply()
                        runCatching { manager.updateViewLayout(container, params) }
                    }
                    true
                }
                else -> false
            }
        }

        try {
            manager.addView(container, params)
            bubbleView = container
            bubbleParams = params
        } catch (e: Exception) {
            Log.w(TAG, "Failed to add popup bubble", e)
        }
    }

    private fun updateBubble() {
        val lbl = bubbleLabel ?: return
        val dot = bubbleDot ?: return
        val s = snapshot
        val dotColor = when {
            s.approval != null || s.question != null -> Color.parseColor("#F59E0B")
            s.running -> Color.parseColor("#38BDF8")
            s.error != null -> Color.parseColor("#EF4444")
            else -> Color.parseColor("#22C55E")
        }
        (dot.background as? GradientDrawable)?.setColor(dotColor)
        val text = when {
            s.approval != null -> "Confirm"
            s.question != null -> "Question"
            s.running && s.statusLine.isNotBlank() -> s.statusLine.take(18)
            s.running -> "Running..."
            else -> "Chat"
        }
        lbl.text = text
    }

    private fun removeBubble() {
        val v = bubbleView ?: return
        runCatching { wm?.removeView(v) }
        bubbleView = null
        bubbleParams = null
        bubbleDot = null
        bubbleLabel = null
    }

    // ---- Pop-up Chat Card ------------------------------------------------------------------------

    private fun ensureCard() {
        if (cardView != null) return
        val ctx = appContext ?: return
        val (manager, winType) = resolveWindowManager() ?: return
        wm = manager

        val metrics = ctx.resources.displayMetrics
        val cardW = min(metrics.widthPixels - dp(ctx, 24), dp(ctx, 360))
        val cardH = min((metrics.heightPixels * 0.56f).roundToInt(), dp(ctx, 470))

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(ctx, 20f)
                setColor(Color.parseColor("#F50F172A"))
                setStroke(dp(ctx, 1), Color.parseColor("#4494A3B8"))
            }
            elevation = dpF(ctx, 12f)
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
        }

        // Header (drag handle + title + model badge + actions)
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 2), 0, dp(ctx, 2), dp(ctx, 8))
        }
        val titleCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val hTitle = TextView(ctx).apply {
            text = "DSH Chat"
            textSize = 14f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        headerTitle = hTitle
        val mBadge = TextView(ctx).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#7DD3FC"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        modelBadge = mBadge
        titleCol.addView(hTitle)
        titleCol.addView(mBadge)
        header.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        fun iconBtn(label: String, bg: String = "#1E293B", fg: String = "#E2E8F0", onClick: () -> Unit) =
            TextView(ctx).apply {
                text = label
                textSize = 12f
                setTextColor(Color.parseColor(fg))
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(ctx, 9), dp(ctx, 5), dp(ctx, 9), dp(ctx, 5))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(ctx, 12f)
                    setColor(Color.parseColor(bg))
                }
                setOnClickListener { onClick() }
            }

        header.addView(iconBtn("+ New") {
            clearAttachedScreen()
            callback?.onNewChat()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(ctx, 5) })

        header.addView(iconBtn("↗") {
            cardOpen = false
            reconcile()
            notifyStatus()
            callback?.onOpenApp()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(ctx, 5) })

        header.addView(iconBtn("—") {
            setFocusable(false)
            cardOpen = false
            reconcile()
            notifyStatus()
        })

        root.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Live preview banner (for virtual display / background tasks)
        val pBanner = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(ctx, 8), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(ctx, 12f)
                setColor(Color.parseColor("#1E293B"))
                setStroke(dp(ctx, 1), Color.parseColor("#3338BDF8"))
            }
            setOnClickListener { callback?.onOpenBackgroundPopup() }
        }
        val pThumb = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        previewBannerThumb = pThumb
        pBanner.addView(pThumb, LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 52)).apply { marginEnd = dp(ctx, 8) })
        val pText = TextView(ctx).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#BAE6FD"))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        previewBannerText = pText
        pBanner.addView(pText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        previewBanner = pBanner
        root.addView(pBanner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(ctx, 6) })

        // Messages ScrollView
        val msgList = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(ctx, 2), 0, dp(ctx, 4))
        }
        messagesList = msgList
        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = true
            addView(msgList, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        messagesScroll = scroll
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Live status bar
        val sRow = TextView(ctx).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#93C5FD"))
            visibility = View.GONE
            setPadding(dp(ctx, 2), dp(ctx, 4), dp(ctx, 2), dp(ctx, 4))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        statusRow = sRow
        root.addView(sRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Inline Approval / Question buttons
        val aBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            visibility = View.GONE
            setPadding(0, dp(ctx, 4), 0, dp(ctx, 4))
        }
        actionBar = aBar
        root.addView(aBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Screenshot attachment chip
        val aChip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(ctx, 8), dp(ctx, 4), dp(ctx, 8), dp(ctx, 4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(ctx, 10f)
                setColor(Color.parseColor("#1E3A5F"))
            }
        }
        val aChipTxt = TextView(ctx).apply {
            text = "Screen captured"
            textSize = 11.5f
            setTextColor(Color.WHITE)
        }
        attachChipText = aChipTxt
        aChip.addView(aChipTxt, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        aChip.addView(iconBtn("✕", "#334155") { clearAttachedScreen() })
        attachChip = aChip
        root.addView(aChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(ctx, 6) })

        // Composer row: Attach Screen | Input Box | Send / Stop
        val composer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(ctx, 4), 0, 0)
        }
        composer.addView(iconBtn("Cam", "#1E293B", "#38BDF8") {
            captureCurrentScreenForPopup()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(ctx, 6) })

        val edit = EditText(ctx).apply {
            hint = "Ask Antigravity or DSH..."
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(ctx, 14f)
                setColor(Color.parseColor("#1E293B"))
            }
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    setFocusable(true)
                }
                false
            }
            setOnFocusChangeListener { _, hasFocus ->
                setFocusable(hasFocus)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitInput()
                    true
                } else false
            }
        }
        inputField = edit
        composer.addView(edit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(ctx, 6) })

        val sBtn = TextView(ctx).apply {
            text = "Send"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(ctx, 14f)
                setColor(Color.parseColor("#0284C7"))
            }
            setOnClickListener {
                val txt = edit.text?.toString()?.trim().orEmpty()
                if (snapshot.running && txt.isEmpty() && attachedScreenPath == null) {
                    callback?.onStop()
                } else {
                    submitInput()
                }
            }
        }
        sendButton = sBtn
        composer.addView(sBtn)
        root.addView(composer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val params = WindowManager.LayoutParams(
            cardW,
            cardH,
            winType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((metrics.widthPixels - cardW) / 2).coerceAtLeast(0)
            y = dp(ctx, 72)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            title = "DSH Pop-up Chat"
        }

        // Allow dragging card by its header
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var hDownX = 0f
        var hDownY = 0f
        var hStartX = 0
        var hStartY = 0
        var hDragged = false
        header.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    hDownX = ev.rawX; hDownY = ev.rawY
                    hStartX = params.x; hStartY = params.y
                    hDragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - hDownX; val dy = ev.rawY - hDownY
                    if (!hDragged && (abs(dx) > slop || abs(dy) > slop)) hDragged = true
                    if (hDragged) {
                        val m = ctx.resources.displayMetrics
                        params.x = (hStartX + dx.roundToInt()).coerceIn(0, (m.widthPixels - cardW).coerceAtLeast(0))
                        params.y = (hStartY + dy.roundToInt()).coerceIn(dp(ctx, 24), (m.heightPixels - cardH - dp(ctx, 24)).coerceAtLeast(dp(ctx, 24)))
                        runCatching { manager.updateViewLayout(root, params) }
                    }
                    true
                }
                else -> hDragged
            }
        }

        try {
            manager.addView(root, params)
            cardView = root
            cardParams = params
        } catch (e: Exception) {
            Log.w(TAG, "Failed to add popup chat card", e)
        }
    }

    private fun setFocusable(focus: Boolean) {
        val ctx = appContext ?: return
        val card = cardView ?: return
        val params = cardParams ?: return
        val wantsNotFocusable = !focus
        val hasNotFocusable = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
        if (hasNotFocusable != wantsNotFocusable) {
            params.flags = if (wantsNotFocusable) {
                params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            } else {
                params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            }
            runCatching { wm?.updateViewLayout(card, params) }
        }
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        if (focus) {
            inputField?.requestFocus()
            inputField?.post { imm?.showSoftInput(inputField, InputMethodManager.SHOW_IMPLICIT) }
        } else {
            inputField?.clearFocus()
            imm?.hideSoftInputFromWindow(card.windowToken, 0)
        }
    }

    private fun submitInput() {
        val edit = inputField ?: return
        val text = edit.text?.toString()?.trim().orEmpty()
        val img = attachedScreenPath
        if (text.isEmpty() && img == null) return
        edit.setText("")
        attachedScreenPath = null
        attachedThumb?.recycle()
        attachedThumb = null
        attachChip?.visibility = View.GONE
        setFocusable(false)
        callback?.onSend(text, img, false)
    }

    private fun captureCurrentScreenForPopup() {
        val ctx = appContext ?: return
        if (PhoneA11yService.instance == null) {
            statusRow?.apply {
                text = "Turn on Accessibility to attach current screen"
                visibility = View.VISIBLE
            }
            return
        }
        cardView?.visibility = View.INVISIBLE
        PetScreenshot.capture(ctx) { result ->
            cardView?.visibility = View.VISIBLE
            if (result.path != null) {
                clearAttachedScreen()
                attachedScreenPath = result.path
                attachChipText?.text = "Screen attached"
                attachChip?.visibility = View.VISIBLE
            } else {
                statusRow?.apply {
                    text = "Screen capture failed (${result.error?.name ?: "unknown"})"
                    visibility = View.VISIBLE
                }
            }
        }
    }

    private fun clearAttachedScreen() {
        val ctx = appContext
        val old = attachedScreenPath
        attachedScreenPath = null
        attachedThumb?.recycle()
        attachedThumb = null
        attachChip?.visibility = View.GONE
        if (ctx != null && old != null) PetScreenshot.discard(ctx, old)
    }

    private fun updateCard() {
        val ctx = appContext ?: return
        val s = snapshot
        headerTitle?.text = s.title
        modelBadge?.text = when {
            s.modelLabel.isNotBlank() && s.running -> "${s.modelLabel} · Active"
            s.modelLabel.isNotBlank() -> s.modelLabel
            s.running -> "Running..."
            else -> if (s.connected) "Ready" else "Engine offline"
        }

        // Preview banner
        val banner = previewBanner
        if (banner != null) {
            if (s.hasBackgroundTask || s.previewBytes != null) {
                banner.visibility = View.VISIBLE
                previewBannerText?.text = s.previewTitle ?: "Background task running · Tap to view pop-up"
                val bytes = s.previewBytes
                if (bytes != null && bytes.isNotEmpty()) {
                    val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                    if (bmp != null) {
                        previewThumb?.recycle()
                        previewThumb = bmp
                        previewBannerThumb?.setImageBitmap(bmp)
                        previewBannerThumb?.visibility = View.VISIBLE
                    }
                } else {
                    previewBannerThumb?.visibility = View.GONE
                }
            } else {
                banner.visibility = View.GONE
            }
        }

        // Messages
        val list = messagesList
        if (list != null) {
            list.removeAllViews()
            if (s.messages.isEmpty()) {
                list.addView(TextView(ctx).apply {
                    text = "Type a task or attach screen to ask Antigravity / DSH."
                    textSize = 12f
                    setTextColor(Color.parseColor("#94A3B8"))
                    setPadding(dp(ctx, 4), dp(ctx, 16), dp(ctx, 4), dp(ctx, 16))
                })
            } else {
                for (msg in s.messages.takeLast(14)) {
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = if (msg.isUser) Gravity.END else Gravity.START
                        setPadding(0, dp(ctx, 3), 0, dp(ctx, 3))
                    }
                    val bubble = TextView(ctx).apply {
                        text = if (msg.streaming) "${msg.text} ▍" else msg.text
                        textSize = 12.5f
                        setTextColor(Color.WHITE)
                        setPadding(dp(ctx, 10), dp(ctx, 7), dp(ctx, 10), dp(ctx, 7))
                        maxWidth = dp(ctx, 270)
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dpF(ctx, 13f)
                            setColor(Color.parseColor(if (msg.isUser) "#1D4ED8" else "#1E293B"))
                        }
                    }
                    row.addView(bubble)
                    list.addView(row)
                }
                messagesScroll?.post { messagesScroll?.fullScroll(View.FOCUS_DOWN) }
            }
        }

        // Status line
        val sRow = statusRow
        if (sRow != null) {
            val statusText = when {
                !s.error.isNullOrBlank() -> "Error: ${s.error}"
                s.statusLine.isNotBlank() -> s.statusLine
                else -> ""
            }
            if (statusText.isNotEmpty()) {
                sRow.text = statusText
                sRow.setTextColor(Color.parseColor(if (!s.error.isNullOrBlank()) "#FCA5A5" else "#7DD3FC"))
                sRow.visibility = View.VISIBLE
            } else {
                sRow.visibility = View.GONE
            }
        }

        // Approvals / Questions
        val aBar = actionBar
        if (aBar != null) {
            aBar.removeAllViews()
            val app = s.approval
            val q = s.question
            when {
                app != null -> {
                    aBar.visibility = View.VISIBLE
                    fun actBtn(lbl: String, bg: String, allow: Boolean) = TextView(ctx).apply {
                        text = lbl
                        textSize = 12f
                        setTextColor(Color.WHITE)
                        setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dpF(ctx, 10f)
                            setColor(Color.parseColor(bg))
                        }
                        setOnClickListener { callback?.onAnswerApproval(app.eventId, allow) }
                    }
                    aBar.addView(actBtn("Deny", "#B91C1C", false), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(ctx, 8) })
                    aBar.addView(actBtn("Allow", "#15803D", true))
                }
                q != null && q.choices.isNotEmpty() -> {
                    aBar.visibility = View.VISIBLE
                    for (choice in q.choices.take(3)) {
                        val chip = TextView(ctx).apply {
                            text = choice.take(18)
                            textSize = 11.5f
                            setTextColor(Color.WHITE)
                            setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
                            background = GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = dpF(ctx, 10f)
                                setColor(Color.parseColor("#0369A1"))
                            }
                            setOnClickListener { callback?.onAnswerQuestion(q.eventId, choice) }
                        }
                        aBar.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(ctx, 6) })
                    }
                }
                else -> aBar.visibility = View.GONE
            }
        }

        // Send / Steer / Stop button label
        val btn = sendButton
        if (btn != null) {
            val typed = inputField?.text?.isNotBlank() == true || attachedScreenPath != null
            btn.text = when {
                s.running && !typed -> "Stop"
                s.running && typed -> "Steer"
                else -> "Send"
            }
            (btn.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (s.running && !typed) "#DC2626" else "#0284C7")
            )
        }
    }

    private fun removeCard() {
        val v = cardView ?: return
        setFocusable(false)
        runCatching { wm?.removeView(v) }
        cardView = null
        cardParams = null
        headerTitle = null
        modelBadge = null
        messagesScroll = null
        messagesList = null
        statusRow = null
        previewBanner = null
        previewBannerThumb = null
        previewBannerText = null
        actionBar = null
        attachChip = null
        attachChipText = null
        inputField = null
        sendButton = null
    }

    private fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).roundToInt()

    private fun dpF(ctx: Context, value: Float): Float =
        value * ctx.resources.displayMetrics.density
}
