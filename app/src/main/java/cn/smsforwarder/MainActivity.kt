package cn.smsforwarder

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import cn.smsforwarder.databinding.ActivityMainBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: AppRepository

    private var suppressUiCallbacks = false
    private var receiverRegistered = false
    private var currentNavigationItemId = R.id.navStatusAuth
    private var selectedSimSlot: SimSlot = SimSlot.SIM1
    private var feedbackHideRunnable: Runnable? = null

    private lateinit var history: HistoryController
    private var expandedForm = View.NO_ID
    private val drafts = mutableMapOf<SimSlot, List<String>>()

    private val pageInterpolator = DecelerateInterpolator(1.8f)

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            if (action == ForwarderService.ACTION_TEST_RESULT) {
                val channelLabel = intent.getStringExtra(ForwarderService.EXTRA_TEST_CHANNEL_LABEL).orEmpty()
                val success = intent.getBooleanExtra(ForwarderService.EXTRA_TEST_SUCCESS, false)
                val templateRes = if (success) R.string.test_success else R.string.test_failure
                val message = getString(templateRes, channelLabel)
                val detail = intent.getStringExtra(ForwarderService.EXTRA_TEST_MESSAGE).orEmpty()
                showMessage("$message\n$detail")
            }
            repository.invalidateCache()
            renderRuntimeState()
        }
    }

    // region Lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.addOnLayoutChangeListener { root, left, _, right, _, _, _, _, _ ->
            val inset = ((right - left - dp(640).toInt()) / 2).coerceAtLeast(0)
            if (root.paddingLeft != inset) root.setPadding(inset, 0, inset, 0)
        }

        repository = AppRepository.getInstance(this)

        currentNavigationItemId = savedInstanceState?.getInt(STATE_NAV_ITEM_ID)
            ?: R.id.navStatusAuth
        selectedSimSlot = SimSlot.fromKey(savedInstanceState?.getString(STATE_SIM_SLOT)) ?: SimSlot.SIM1

        history = HistoryController(this, binding.pageStats, repository, savedInstanceState)
        expandedForm = savedInstanceState?.getInt("form", expandedForm) ?: expandedForm
        setupListeners()
        setupPanels()
        populateChannelFields()
        setupMicroInteractions()
        setupTemplateListeners()
        renderAll()

        if (repository.isServiceEnabled()) {
            ForwarderService.start(this)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        history.save(outState)
        outState.putInt("form", expandedForm)
        outState.putInt(STATE_NAV_ITEM_ID, currentNavigationItemId)
        outState.putString(STATE_SIM_SLOT, selectedSimSlot.key)
    }

    override fun onStart() {
        super.onStart()
        registerStateReceiver()
        repository.invalidateCache()
        renderRuntimeState()
    }

    override fun onResume() {
        super.onResume()
        suppressUiCallbacks = false
    }

    override fun onStop() {
        super.onStop()
        unregisterStateReceiver()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        renderRuntimeState()
    }

    // endregion

    // region Setup

    private fun setupListeners() {
        // Service toggle
        binding.switchService.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiCallbacks) return@setOnCheckedChangeListener
            repository.setServiceEnabled(isChecked)
            if (isChecked) {
                ForwarderService.start(this)
            } else {
                ForwarderService.stop(this)
            }
            renderRuntimeState()
        }

        // Permission buttons
        binding.buttonGrantSmsPermission.setOnClickListener {
            if (!MiuiSupport.hasSmsPermission(this)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECEIVE_SMS), REQUEST_SMS_PERMISSION)
            }
        }
        binding.buttonGrantPhoneState.setOnClickListener {
            if (!MiuiSupport.hasPhoneStatePermission(this)) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.READ_PHONE_STATE), REQUEST_PHONE_STATE_PERMISSION)
            }
        }
        binding.buttonGrantNotificationAccess.setOnClickListener {
            if (!MiuiSupport.hasNotificationAccess(this)) {
                MiuiSupport.openNotificationListenerSettings(this)
            }
        }
        binding.buttonGrantNotifications.setOnClickListener {
            if (!MiuiSupport.hasNotificationPermission(this)) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_NOTIFICATION_PERMISSION,
                )
            }
        }
        binding.buttonOpenBatterySettings.setOnClickListener {
            MiuiSupport.openIgnoreBatteryOptimization(this)
        }
        binding.buttonOpenAutostartSettings.setOnClickListener {
            MiuiSupport.openAutostartSettings(this)
        }
        binding.buttonOpenAppSettings.setOnClickListener {
            MiuiSupport.openAppDetails(this)
        }

        // Navigation
        binding.navStatusAuth.setOnClickListener { showPage(R.id.navStatusAuth) }
        binding.navChannelConfig.setOnClickListener { showPage(R.id.navChannelConfig) }
        binding.navDataStats.setOnClickListener { showPage(R.id.navDataStats) }

        binding.buttonSim1.setOnClickListener { selectSimSlot(SimSlot.SIM1) }
        binding.buttonSim2.setOnClickListener { selectSimSlot(SimSlot.SIM2) }

        // Channel actions - using the consolidated wireChannelActions helper
        wireChannelActions(
            configProvider = {
                ChannelConfig(
                    type = ChannelType.DINGTALK,
                    simSlot = selectedSimSlot,
                    enabled = binding.switchDingTalk.isChecked,
                    webhookUrl = binding.editDingTalkWebhook.text.toString().orEmpty(),
                    secret = binding.editDingTalkSecret.text.toString().orEmpty(),
                    note = binding.editDingTalkNote.text.toString().orEmpty(),
                )
            },
            saveButton = binding.buttonSaveDingTalk,
            testButton = binding.buttonTestDingTalk,
            enableSwitch = binding.switchDingTalk,
        )

        wireChannelActions(
            configProvider = {
                ChannelConfig(
                    type = ChannelType.FEISHU,
                    simSlot = selectedSimSlot,
                    enabled = binding.switchFeishu.isChecked,
                    webhookUrl = binding.editFeishuWebhook.text.toString().orEmpty(),
                    note = binding.editFeishuNote.text.toString().orEmpty(),
                )
            },
            saveButton = binding.buttonSaveFeishu,
            testButton = binding.buttonTestFeishu,
            enableSwitch = binding.switchFeishu,
        )

        wireChannelActions(
            configProvider = {
                ChannelConfig(
                    type = ChannelType.EMAIL,
                    simSlot = selectedSimSlot,
                    enabled = binding.switchEmail.isChecked,
                    smtpHost = binding.editEmailSmtpHost.text.toString().orEmpty(),
                    smtpPort = binding.editEmailSmtpPort.text.toString().orEmpty(),
                    smtpUsername = binding.editEmailSmtpUsername.text.toString().orEmpty(),
                    smtpPassword = binding.editEmailSmtpPassword.text.toString().orEmpty(),
                    senderEmail = binding.editEmailSender.text.toString().orEmpty(),
                    senderDisplayName = binding.editEmailSenderName.text.toString().orEmpty(),
                    recipientEmail = binding.editEmailRecipient.text.toString().orEmpty(),
                    useTls = binding.switchEmailTls.isChecked,
                )
            },
            saveButton = binding.buttonSaveEmail,
            testButton = binding.buttonTestEmail,
            enableSwitch = binding.switchEmail,
        )
    }

    private fun setupTemplateListeners() {
        binding.buttonSaveTemplate.setOnClickListener {
            val template = binding.editForwardTemplate.text.toString().trim()
            repository.saveForwardTemplate(selectedSimSlot, template)
            if (template.isBlank()) binding.editForwardTemplate.setText(ChannelConfigs.DEFAULT_FORWARD_TEMPLATE)
            showMessage(getString(R.string.template_saved, selectedSimSlot.displayName))
        }

        binding.buttonResetTemplate.setOnClickListener {
            repository.saveForwardTemplate(selectedSimSlot, "")
            binding.editForwardTemplate.setText(ChannelConfigs.DEFAULT_FORWARD_TEMPLATE)
            showMessage(getString(R.string.template_reset_done, selectedSimSlot.displayName))
        }

        binding.editForwardTemplate.doAfterTextChanged { updateTemplatePreview() }
        updateTemplatePreview()
    }

    private fun setupPanels() = with(binding) {
        val panels = listOf(
            Triple(openDingTalk, formDingTalk, arrowDingTalk),
            Triple(openFeishu, formFeishu, arrowFeishu),
            Triple(openEmail, formEmail, arrowEmail),
            Triple(openTemplate, formTemplate, arrowTemplate),
        )
        fun refreshPanels() {
            panels.forEach { (header, form, arrow) ->
                form.isVisible = form.id == expandedForm
                arrow.rotation = if (form.isVisible) 90f else 0f
                header.isSelected = form.isVisible
            }
        }
        refreshPanels()
        panels.forEach { (header, form, _) ->
            header.setOnClickListener {
                dismissKeyboard()
                expandedForm = if (form.isVisible) View.NO_ID else form.id
                refreshPanels()
                if (form.isVisible) header.post {
                    val bounds = android.graphics.Rect()
                    header.getDrawingRect(bounds)
                    pageChannelConfig.offsetDescendantRectToMyCoords(header, bounds)
                    pageChannelConfig.smoothScrollTo(0, bounds.top - dp(12).toInt())
                }
            }
        }
        route1.setOnClickListener { selectSimSlot(SimSlot.SIM1); showPage(R.id.navChannelConfig) }
        route2.setOnClickListener { selectSimSlot(SimSlot.SIM2); showPage(R.id.navChannelConfig) }
    }

    private fun dismissKeyboard() {
        currentFocus?.clearFocus()
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            .hideSoftInputFromWindow(binding.root.windowToken, 0)
    }

    private fun channelInputs() = with(binding) {
        listOf(editDingTalkWebhook, editDingTalkSecret, editDingTalkNote, editFeishuWebhook,
            editFeishuNote, editEmailSmtpHost, editEmailSmtpPort, editEmailSmtpUsername,
            editEmailSmtpPassword, editEmailSender, editEmailSenderName, editEmailRecipient,
            editForwardTemplate)
    }

    private fun selectSimSlot(slot: SimSlot) {
        if (selectedSimSlot == slot) return
        dismissKeyboard()
        drafts[selectedSimSlot] = channelInputs().map { it.text.toString() } + binding.switchEmailTls.isChecked.toString()
        selectedSimSlot = slot
        populateChannelFields()
        drafts[slot]?.let { draft ->
            channelInputs().forEachIndexed { index, input -> input.setText(draft[index]) }
            binding.switchEmailTls.isChecked = draft.last().toBoolean()
        }
        binding.pageChannelConfig.smoothScrollTo(0, 0)
    }

    private fun wireChannelActions(
        configProvider: () -> ChannelConfig,
        saveButton: View,
        testButton: View,
        enableSwitch: SwitchMaterial,
    ) {
        enableSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUiCallbacks) return@setOnCheckedChangeListener
            val config = configProvider().copy(enabled = isChecked)
            if (!saveChannel(config, showToast = isChecked)) {
                suppressUiCallbacks = true
                enableSwitch.isChecked = repository.getChannelConfigs(config.simSlot)
                    .firstOrNull { it.type == config.type }?.enabled == true
                suppressUiCallbacks = false
            }
        }

        saveButton.setOnClickListener {
            val config = configProvider()
            saveChannel(config, showToast = true)
        }

        testButton.setOnClickListener {
            val config = configProvider()
            val validationError = validateChannelConfig(config)
            if (validationError != null) {
                showMessage(validationError)
                return@setOnClickListener
            }
            repository.saveChannelConfig(config)
            updateSimSelector()
            ForwarderService.enqueueTest(this, config)
            showMessage(getString(R.string.test_started, config.displayLabel()))
        }
    }

    // endregion

    // region Channel persistence

    private fun saveChannel(config: ChannelConfig, showToast: Boolean): Boolean {
        val validationError = validateChannelConfig(config)
        if (validationError != null) {
            if (showToast) showMessage(validationError)
            return false
        }
        repository.saveChannelConfig(config)
        updateSimSelector()
        if (showToast) {
            showMessage(getString(R.string.save_success, config.displayLabel()))
        }
        return true
    }

    private fun validateChannelConfig(config: ChannelConfig): String? {
        return when (config.type) {
            ChannelType.DINGTALK, ChannelType.FEISHU -> {
                if (config.webhookUrl.isBlank()) {
                    getString(R.string.save_failed_empty_url, config.displayLabel())
                } else null
            }
            ChannelType.EMAIL -> {
                when {
                    config.smtpHost.isBlank() -> getString(R.string.email_host_required)
                    config.smtpPort.toIntOrNull()?.let { it > 0 } != true -> getString(R.string.email_port_invalid)
                    config.smtpUsername.isBlank() -> getString(R.string.email_username_required)
                    config.smtpPassword.isBlank() -> getString(R.string.email_password_required)
                    config.senderEmail.isBlank() -> getString(R.string.email_sender_required)
                    config.recipientEmail.isBlank() -> getString(R.string.email_recipient_required)
                    EmailAddressParser.parseSender(config.senderEmail).isFailure -> getString(R.string.email_sender_invalid)
                    EmailAddressParser.parseRecipients(config.recipientEmail).isFailure -> getString(R.string.email_recipient_invalid)
                    else -> null
                }
            }
        }
    }

    // endregion

    // region Rendering

    private fun renderAll() {
        showPage(currentNavigationItemId, animate = false)
    }

    private fun showPage(navItemId: Int, animate: Boolean = true) {
        if (animate) dismissKeyboard()
        currentNavigationItemId = navItemId

        val pages = mapOf(
            R.id.navStatusAuth to binding.pageStatusAuth,
            R.id.navChannelConfig to binding.pageChannelConfig,
            R.id.navDataStats to binding.pageStats.root,
        )

        pages.forEach { (id, page) ->
            val isTarget = id == navItemId
            if (isTarget) {
                page.isVisible = true
                if (animate) {
                    page.alpha = 0f
                    page.animate()
                        .alpha(1f)
                        .setDuration(220)
                        .setInterpolator(pageInterpolator)
                        .start()
                }
            } else {
                page.isVisible = false
            }
        }

        updateNavigationSelection(navItemId)

        renderRuntimeState()
    }

    private fun updateNavigationSelection(navItemId: Int) {
        applyNavigationState(binding.navStatusAuth, binding.iconNavStatus, binding.labelNavStatus, navItemId == R.id.navStatusAuth)
        applyNavigationState(binding.navChannelConfig, binding.iconNavChannels, binding.labelNavChannels, navItemId == R.id.navChannelConfig)
        applyNavigationState(binding.navDataStats, binding.iconNavStats, binding.labelNavStats, navItemId == R.id.navDataStats)
    }

    private fun applyNavigationState(tab: LinearLayout, icon: ImageView, label: TextView, selected: Boolean) {
        val tintColor = if (selected) ContextCompat.getColor(this, R.color.brand_primary) else ContextCompat.getColor(this, R.color.nav_unselected)
        tab.isSelected = selected
        icon.setBackgroundResource(if (selected) R.drawable.bg_nav_tab_selected else 0)
        icon.setColorFilter(tintColor)
        label.setTextColor(tintColor)
    }

    private fun renderRuntimeState() {
        val snapshot = repository.loadSnapshot()

        // Service status
        val isRunning = ForwarderService.isRunning
        val isEnabled = snapshot.serviceEnabled

        val ready = snapshot.channelConfigs.filter { it.enabled && it.isReadyForDispatch() }
        fun destinations(slot: SimSlot) = ready.filter { it.simSlot == slot }
            .joinToString("、") { it.type.displayName }.ifEmpty { getString(R.string.route_empty) }
        binding.routeLabel1.text = destinations(SimSlot.SIM1)
        binding.routeLabel2.text = destinations(SimSlot.SIM2)
        binding.textServiceStatus.text = when {
            !isEnabled -> getString(R.string.state_off)
            isRunning -> getString(R.string.state_running)
            else -> getString(R.string.state_inactive)
        }
        binding.textStatusCompanion.text = when {
            ready.isEmpty() -> getString(R.string.configure_first)
            !MiuiSupport.hasSmsPermission(this) -> getString(R.string.grant_first)
            else -> getString(R.string.active_routes, ready.size)
        }
        binding.textMiuiChecklist.isVisible = MiuiSupport.isXiaomiDevice()

        // Service switch
        suppressUiCallbacks = true
        binding.switchService.isChecked = isEnabled
        suppressUiCallbacks = false

        applyPermissionButtonStyle(binding.buttonGrantSmsPermission, MiuiSupport.hasSmsPermission(this))
        applyPermissionButtonStyle(binding.buttonGrantPhoneState, MiuiSupport.hasPhoneStatePermission(this))
        applyPermissionButtonStyle(binding.buttonGrantNotifications, MiuiSupport.hasNotificationPermission(this))
        applyPermissionButtonStyle(binding.buttonGrantNotificationAccess, MiuiSupport.hasNotificationAccess(this))
        binding.buttonOpenBatterySettings.isVisible = !MiuiSupport.isIgnoringBatteryOptimizations(this)
        binding.buttonOpenAutostartSettings.isVisible = MiuiSupport.isXiaomiDevice()

        if (binding.pageStats.root.isVisible) history.render(snapshot)
    }

    private fun populateChannelFields() {
        val configs = repository.getChannelConfigs(selectedSimSlot)
        suppressUiCallbacks = true

        configs.forEach { config ->
            when (config.type) {
                ChannelType.DINGTALK -> {
                    binding.switchDingTalk.isChecked = config.enabled
                    binding.editDingTalkWebhook.setText(config.webhookUrl)
                    binding.editDingTalkSecret.setText(config.secret)
                    binding.editDingTalkNote.setText(config.note)
                }
                ChannelType.FEISHU -> {
                    binding.switchFeishu.isChecked = config.enabled
                    binding.editFeishuWebhook.setText(config.webhookUrl)
                    binding.editFeishuNote.setText(config.note)
                }
                ChannelType.EMAIL -> {
                    binding.switchEmail.isChecked = config.enabled
                    binding.editEmailSmtpHost.setText(config.smtpHost)
                    binding.editEmailSmtpPort.setText(config.smtpPort)
                    binding.editEmailSmtpUsername.setText(config.smtpUsername)
                    binding.editEmailSmtpPassword.setText(config.smtpPassword)
                    binding.editEmailSender.setText(config.senderEmail)
                    binding.editEmailSenderName.setText(config.senderDisplayName)
                    binding.editEmailRecipient.setText(config.recipientEmail)
                    binding.switchEmailTls.isChecked = config.useTls
                }
            }
        }

        binding.summaryTemplate.text = getString(R.string.sim_template_summary, selectedSimSlot.displayName)
        binding.editForwardTemplate.setText(configs.first().forwardTemplate.ifBlank {
            ChannelConfigs.DEFAULT_FORWARD_TEMPLATE
        })

        suppressUiCallbacks = false
        updateSimSelector()
    }

    private fun updateSimSelector() {
        applySimSelectorStyle(binding.buttonSim1, selectedSimSlot == SimSlot.SIM1)
        applySimSelectorStyle(binding.buttonSim2, selectedSimSlot == SimSlot.SIM2)

        val configs = repository.getChannelConfigs(selectedSimSlot)
        configs.forEach { config ->
            val label = when (config.type) {
                ChannelType.DINGTALK -> binding.summaryDingTalk
                ChannelType.FEISHU -> binding.summaryFeishu
                ChannelType.EMAIL -> binding.summaryEmail
            }
            val active = config.enabled && config.isReadyForDispatch()
            label.text = when {
                active -> getString(R.string.channel_active)
                config.isReadyForDispatch() -> getString(R.string.state_off)
                else -> getString(R.string.channel_empty)
            }
            label.setTextColor(ContextCompat.getColor(this, if (active) R.color.brand_primary else R.color.text_secondary))
        }
        val names = configs
            .filter { it.enabled && it.isReadyForDispatch() }
            .map { it.type.displayName }
        binding.textSimSlotSummary.text = if (names.isEmpty()) {
            getString(R.string.sim_slot_summary_none, selectedSimSlot.displayName)
        } else {
            getString(
                R.string.sim_slot_summary_template,
                selectedSimSlot.displayName,
                names.joinToString("、"),
            )
        }
    }

    private fun applySimSelectorStyle(button: MaterialButton, selected: Boolean) {
        button.isSelected = selected
        if (selected) {
            button.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.button_selected_fill),
            )
            button.setTextColor(ContextCompat.getColor(this, R.color.brand_primary_dark))
            button.strokeWidth = 0
            button.strokeColor = null
        } else {
            button.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.button_secondary_fill),
            )
            button.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            button.strokeWidth = dp(1).toInt()
            button.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.border_soft),
            )
        }
    }

    // endregion

    // region Micro-interactions

    private fun setupMicroInteractions() {
        applyPressEffect(binding.buttonGrantSmsPermission)
        applyPressEffect(binding.buttonGrantPhoneState)
        applyPressEffect(binding.buttonGrantNotificationAccess)
        applyPressEffect(binding.buttonGrantNotifications)
        applyPressEffect(binding.buttonOpenBatterySettings)
        applyPressEffect(binding.buttonOpenAutostartSettings)
        applyPressEffect(binding.buttonOpenAppSettings)
        applyPressEffect(binding.buttonSaveDingTalk)
        applyPressEffect(binding.buttonTestDingTalk)
        applyPressEffect(binding.buttonSaveFeishu)
        applyPressEffect(binding.buttonTestFeishu)
        applyPressEffect(binding.buttonSaveEmail)
        applyPressEffect(binding.buttonTestEmail)
        applyPressEffect(binding.buttonSaveTemplate)
        applyPressEffect(binding.buttonResetTemplate)
    }

    private fun applyPressEffect(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(120).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(180).start()
                }
            }
            false
        }
    }

    // endregion

    // region Feedback bubble

    private fun showMessage(text: String) {
        feedbackHideRunnable?.let { binding.textFeedbackBubble.removeCallbacks(it) }

        binding.textFeedbackBubble.text = text
        binding.textFeedbackBubble.isVisible = true
        binding.textFeedbackBubble.alpha = 1f
        binding.textFeedbackBubble.translationY = 0f

        val hideRunnable = Runnable {
            binding.textFeedbackBubble.animate()
                .alpha(0f)
                .translationY(-dp(18))
                .setDuration(180)
                .withEndAction { binding.textFeedbackBubble.isVisible = false }
                .start()
        }
        feedbackHideRunnable = hideRunnable
        binding.textFeedbackBubble.postDelayed(hideRunnable, 3000)
    }

    // endregion

    // region State receiver

    private fun registerStateReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ForwarderService.ACTION_APP_STATE_CHANGED)
            addAction(ForwarderService.ACTION_TEST_RESULT)
        }
        ContextCompat.registerReceiver(this, stateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    private fun unregisterStateReceiver() {
        if (!receiverRegistered) return
        unregisterReceiver(stateReceiver)
        receiverRegistered = false
    }

    // endregion

    private fun dp(value: Int): Float {
        return value * resources.displayMetrics.density
    }

    private fun updateTemplatePreview() {
        val template = binding.editForwardTemplate.text.toString().trim()
        if (template.isBlank()) {
            binding.textTemplatePreview.isVisible = false
            return
        }
        val samplePayload = ForwardPayload(
            type = ForwardRecordType.SMS,
            sender = "10086",
            body = "验证码是123456",
            receivedAt = System.currentTimeMillis(),
            simSlot = selectedSimSlot,
        )
        val rendered = samplePayload.renderTemplate(template, MiuiSupport.deviceLabel())
        binding.textTemplatePreview.text = rendered
        binding.textTemplatePreview.isVisible = true
    }

    private fun applyPermissionButtonStyle(button: com.google.android.material.button.MaterialButton, granted: Boolean) {
        button.text = if (granted) getString(R.string.granted) else getString(R.string.request_access)
        button.isEnabled = !granted
        button.backgroundTintList = ContextCompat.getColorStateList(this,
            if (granted) R.color.chip_green_fill else R.color.button_secondary_fill)
        button.setTextColor(ContextCompat.getColor(this, if (granted) R.color.success_green else R.color.brand_primary))
    }

    companion object {
        private const val REQUEST_SMS_PERMISSION = 1001
        private const val REQUEST_NOTIFICATION_PERMISSION = 1002
        private const val REQUEST_PHONE_STATE_PERMISSION = 1003
        private const val STATE_NAV_ITEM_ID = "state_nav_item_id"
        private const val STATE_SIM_SLOT = "state_sim_slot"
    }
}
