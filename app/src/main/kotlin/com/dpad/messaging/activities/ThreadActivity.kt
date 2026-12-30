package com.dpad.messaging.activities

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Telephony
import android.speech.RecognizerIntent
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.text.Editable
import android.text.method.ScrollingMovementMethod
import android.text.TextWatcher
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.dpad.messaging.App
import com.dpad.messaging.BuildConfig
import com.dpad.messaging.R
import com.dpad.messaging.adapters.ThreadAdapter
import com.dpad.messaging.databinding.ActivityThreadBinding
import com.dpad.messaging.events.RefreshConversations
import com.dpad.messaging.events.RefreshMessages
import com.dpad.messaging.extensions.getMessagesForThread
import com.dpad.messaging.extensions.markThreadAsReadInTelephony
import com.dpad.messaging.extensions.resolveThreadInfo
import com.dpad.messaging.helpers.AppCoroutineScopes
import com.dpad.messaging.helpers.AttachmentPolicy
import com.dpad.messaging.helpers.ConversationCache
import com.dpad.messaging.helpers.MessageCache
import com.dpad.messaging.helpers.MmsPartCache
import com.dpad.messaging.helpers.ReactionParser
import com.dpad.messaging.helpers.MessageSenders
import com.dpad.messaging.helpers.searchThreadMessages
import com.dpad.messaging.helpers.MmsAttachmentSaver
import com.dpad.messaging.helpers.MmsDownloadPolicy
import com.dpad.messaging.helpers.MmsHelper
import com.dpad.messaging.helpers.MmsAttachmentShare
import com.dpad.messaging.helpers.NotificationHelper
import com.dpad.messaging.helpers.Prefs
import com.dpad.messaging.helpers.ScheduledMessageScheduler
import com.dpad.messaging.helpers.SendingMode
import com.dpad.messaging.helpers.SendingRouter
import com.dpad.messaging.helpers.ThemeManager
import com.dpad.messaging.helpers.SmsWhitelistManager
import com.dpad.messaging.models.Message
import com.dpad.messaging.models.MmsAttachment
import com.dpad.messaging.models.MmsAttachmentJson
import com.dpad.messaging.models.RecycleBinMessage
import com.dpad.messaging.models.MessageReaction
import com.dpad.messaging.models.ThreadItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.json.JSONArray
import java.io.File
import java.text.DateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

class ThreadActivity : BaseActivity() {

    private enum class PendingPermissionAction {
        AUDIO_PICKER,
        PHOTO_PICKER,
        SPEECH_INPUT,
        VOICE_RECORDING,
        SAVE_MMS_ATTACHMENTS
    }

    private lateinit var binding: ActivityThreadBinding
    private lateinit var threadAdapter: ThreadAdapter

    private var dumberUi: com.dpad.messaging.dumber.DumberConversationUi? = null
    private var threadId: Long = -1L
    private var threadTitle: String = ""
    private var phoneNumber: String = ""
    /** All participant numbers for this thread (size > 1 = group). */
    private var participants: List<String> = emptyList()

    /** Active subscriptionId to use when sending (-1 = system default). */
    private var selectedSubId: Int = -1

    /**
     * Cached list of (subscriptionId, displayName) for the SIM picker.
     * Populated in loadSimInfo(); empty on single-SIM or no READ_PHONE_STATE.
     */
    private var simEntries: List<Pair<Int, String>> = emptyList()

    /** URI of the attachment the user has selected but not yet sent. Null when no pending attachment. */
    private var pendingAttachmentUri: Uri? = null
    private val pendingAttachmentUris = mutableListOf<Uri>()
    private var pendingVoiceAttachmentFile: File? = null
    private var pendingCameraUri: Uri? = null
    private var pendingScheduledAtMillis: Long? = null
    private var pendingMmsSaveAttachments: List<MmsAttachment> = emptyList()
    private var pendingPermissionAction: PendingPermissionAction? = null
    private var isRecordingVoiceMessage = false
    private var recorder: MediaRecorder? = null
    private var recorderOutputFile: File? = null
    private var previewAudioPlayer: MediaPlayer? = null
    private var isPreviewAudioPlaying = false

    private lateinit var attachmentPickerLauncher: ActivityResultLauncher<Intent>
    private lateinit var photoPickerLauncher: ActivityResultLauncher<Intent>
    private lateinit var permissionRequestLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var speechInputLauncher: ActivityResultLauncher<Intent>
    private lateinit var contactPickerLauncher: ActivityResultLauncher<Void?>
    private lateinit var cameraCaptureLauncher: ActivityResultLauncher<Uri>
    private var hasInitializedList = false
    private var scrollToBottomAfterSend = false
    private var loadMessagesJob: Job? = null
    private var displayMessagesJob: Job? = null
    private var messageLoadGeneration = 0L
    private var markThreadReadJob: Job? = null
    private var focusedMessageKey: MessageFocusKey? = null
    private var pendingJumpMessage: MessageJump? = null
    private var historyJumpJob: Job? = null
    private var jumpLoading = false
    private var jumpGeneration = 0
    private var threadSearchJob: Job? = null
    private var composeTouched = false
    private var applyingDraft = false
    private var simTouched = false
    private var providerLoadedCount = 0
    private var messageDataDirty = false
    private var providerObserverRegistered = false
    private var providerRefreshPending = false
    private val providerHandler = Handler(Looper.getMainLooper())
    private val providerRefreshRunnable = Runnable {
        providerRefreshPending = false
        // Keep the pages already loaded; loadMessages() refreshes the newest page
        // and merges it, so marking a thread read does not reset long history.
        loadMessages()
    }
    private val providerObserver = object : ContentObserver(providerHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            scheduleProviderRefresh()
        }
    }

    private data class MessageFocusKey(
        val id: Long,
        val isMms: Boolean,
        val isIncoming: Boolean
    )

    private data class MessageJump(
        val id: Long,
        val isMms: Boolean
    )

    // ─── Lifecycle ─────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyAccentColor(this)
        binding = ActivityThreadBinding.inflate(layoutInflater)
        setContentView(binding.root)

        extractThreadExtras(intent)

        if (threadId == -1L) { finish(); return }
        dumberUi = com.dpad.messaging.dumber.DumberConversationUi(
            this, binding.dumberStatus, binding.dumberPending,
            { phoneNumber }, { threadId }, { selectedSubId },
            { participants.size > 1 || pendingAttachmentUri != null || pendingAttachmentUris.isNotEmpty() }
        )

        // Permission requester: request READ_MEDIA_* (Android 13+) or READ_EXTERNAL_STORAGE (older)
        permissionRequestLauncher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            if (pendingPermissionAction == PendingPermissionAction.PHOTO_PICKER) {
                if (hasPhotoPermission()) {
                    startPhotoPicker()
                } else {
                    android.widget.Toast.makeText(
                        this,
                        R.string.photo_picker_permission,
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
                pendingPermissionAction = null
                return@registerForActivityResult
            }
            val granted = result.values.all { it }
            if (granted) {
                when (pendingPermissionAction) {
                    PendingPermissionAction.AUDIO_PICKER -> launchAudioPicker()
                    PendingPermissionAction.PHOTO_PICKER -> startPhotoPicker()
                    PendingPermissionAction.SPEECH_INPUT -> launchSpeechInput()
                    PendingPermissionAction.VOICE_RECORDING -> toggleVoiceRecording()
                    PendingPermissionAction.SAVE_MMS_ATTACHMENTS -> saveMmsAttachmentsNow(pendingMmsSaveAttachments)
                    null -> Unit
                }
            } else {
                val messageRes = when (pendingPermissionAction) {
                    PendingPermissionAction.AUDIO_PICKER -> R.string.attachment_permission_needed
                    PendingPermissionAction.PHOTO_PICKER -> R.string.photo_picker_permission
                    PendingPermissionAction.SPEECH_INPUT,
                    PendingPermissionAction.VOICE_RECORDING,
                    PendingPermissionAction.SAVE_MMS_ATTACHMENTS,
                    null -> R.string.permission_denied
                }
                android.widget.Toast.makeText(this, messageRes, android.widget.Toast.LENGTH_SHORT).show()
            }
            pendingPermissionAction = null
        }

        speechInputLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS).orEmpty()
            val spoken = matches.firstOrNull()?.trim().orEmpty()
            if (spoken.isBlank()) {
                android.widget.Toast.makeText(this, R.string.voice_input_empty_result, android.widget.Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val editable = binding.etMessage.text ?: return@registerForActivityResult
            val needsSpace = editable.isNotEmpty() && !editable.last().isWhitespace()
            val prefix = if (needsSpace) " " else ""
            val insertionPoint = binding.etMessage.selectionEnd.coerceIn(0, editable.length)
            editable.insert(insertionPoint, "$prefix$spoken")
            binding.etMessage.requestFocus()
            binding.etMessage.setSelection(editable.length)
        }

        // Register before setupComposeBar() (must be called before onStart)
        attachmentPickerLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                    // Not all providers offer persistable permissions.
                }
                setPendingAttachment(uri, append = true)
            }
        }

        photoPickerLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                setPendingAttachment(uri, append = true)
            }
        }

        // Dedicated contact picker — contacts are not files so OpenDocument can't reach them.
        contactPickerLauncher = registerForActivityResult(
            ActivityResultContracts.PickContact()
        ) { contactUri ->
            if (contactUri != null) {
                lifecycleScope.launch {
                    // Build a vCard URI from the lookup key so openInputStream() works.
                    val vCardUri = withContext(Dispatchers.IO) {
                        contentResolver.query(
                            contactUri,
                            arrayOf(ContactsContract.Contacts.LOOKUP_KEY),
                            null, null, null
                        )?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val lookupKey = cursor.getString(0)
                                Uri.withAppendedPath(
                                    ContactsContract.Contacts.CONTENT_VCARD_URI,
                                    Uri.encode(lookupKey)
                                )
                            } else null
                        }
                    }
                    if (vCardUri != null) {
                        setPendingAttachment(vCardUri)
                    }
                }
            }
        }

        cameraCaptureLauncher = registerForActivityResult(
            ActivityResultContracts.TakePicture()
        ) { success ->
            val uri = pendingCameraUri
            if (success && uri != null) {
                lifecycleScope.launch {
                    // Some camera apps ignore EXTRA_OUTPUT and write the photo to
                    // their own gallery. Keep both checks off the main thread.
                    val target = withContext(Dispatchers.IO) {
                        if (isAttachmentReadable(uri)) uri else findLatestCameraImage()
                    }
                    if (target != null) {
                        setPendingAttachment(target)
                    } else {
                        withContext(Dispatchers.IO) {
                            runCatching { contentResolver.delete(uri, null, null) }
                        }
                    }
                }
            } else if (uri != null) {
                lifecycleScope.launch(Dispatchers.IO) {
                    runCatching { contentResolver.delete(uri, null, null) }
                }
            }
            pendingCameraUri = null
        }

        setupToolbar()
        setupMessageList()
        setupComposeBar()
        resolveThreadRecipientsIfNeeded()
        applyPrefillAttachmentFromIntent(intent)
        loadSimInfo()
        loadMessages()
        markThreadRead()
        handleRetryIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextThreadId = intent?.getLongExtra(EXTRA_THREAD_ID, -1L) ?: -1L
        if (nextThreadId > 0L && threadId > 0L && nextThreadId != threadId) {
            // A different conversation must get a clean screen: the old
            // thread's draft/attachments must never be sendable to the new one.
            saveDraft()
            finish()
            startActivity(
                Intent(this, ThreadActivity::class.java).apply {
                    intent?.extras?.let { putExtras(it) }
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            )
            return
        }
        extractThreadExtras(intent)
        hasInitializedList = false
        messageDataDirty = false
        applyPrefillAttachmentFromIntent(intent)
        setupToolbar()
        resolveThreadRecipientsIfNeeded()
        loadMessages()
        markThreadRead()
        handleRetryIntent(intent)
        dumberUi?.open()
    }

    override fun onResume() {
        super.onResume()
        EventBus.getDefault().register(this)
        registerProviderObserver()
        applyAccent()
        markThreadRead()
        dumberUi?.open()
        if (messageDataDirty) {
            messageDataDirty = false
            loadMessages()
        }
        // Pick up a change to the reactions setting made while this thread was open.
        if (shownWithConvertReactions != null && shownWithConvertReactions != Prefs.get().convertReactions) {
            loadMessages()
        }
    }

    override fun onPause() {
        messageDataDirty = true
        unregisterProviderObserver()
        if (::threadAdapter.isInitialized) threadAdapter.stopAudioPlayback()
        stopAttachmentReplay()
        if (isRecordingVoiceMessage) {
            stopVoiceRecording(attachResult = false, showFeedback = false)
        }
        markThreadRead()
        saveDraft()
        EventBus.getDefault().unregister(this)
        super.onPause()
    }

    override fun onDestroy() {
        historyLoadJob?.cancel()
        historyJumpJob?.cancel()
        threadSearchJob?.cancel()
        unregisterProviderObserver()
        stopAttachmentReplay()
        runCatching { recorder?.release() }
        recorder = null
        recorderOutputFile = null
        isRecordingVoiceMessage = false
        super.onDestroy()
    }

    private fun registerProviderObserver() {
        if (providerObserverRegistered) return
        runCatching {
            contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, providerObserver)
            contentResolver.registerContentObserver(Uri.parse("content://mms"), true, providerObserver)
            providerObserverRegistered = true
        }.onFailure {
            runCatching { contentResolver.unregisterContentObserver(providerObserver) }
            providerObserverRegistered = false
        }
    }

    private fun unregisterProviderObserver() {
        providerHandler.removeCallbacks(providerRefreshRunnable)
        providerRefreshPending = false
        if (!providerObserverRegistered) return
        runCatching { contentResolver.unregisterContentObserver(providerObserver) }
        providerObserverRegistered = false
    }

    private fun scheduleProviderRefresh() {
        providerRefreshPending = true
        providerHandler.removeCallbacks(providerRefreshRunnable)
        providerHandler.postDelayed(providerRefreshRunnable, PROVIDER_REFRESH_DEBOUNCE_MS)
    }

    // ─── Setup ─────────────────────────────────────────────────────────────

    private fun setupToolbar() {
        val groupParticipants = participants
        binding.tvContactName.text = if (groupParticipants.size > 1) {
            groupParticipants.joinToString(", ")
        } else {
            threadTitle
        }
        if (groupParticipants.size <= 1 && phoneNumber.isNotBlank()) {
            lifecycleScope.launch {
                val contactName = withContext(Dispatchers.IO) {
                    App.get().contactHelper.resolve(phoneNumber)?.displayName
                }
                if (!contactName.isNullOrBlank() && threadTitle == phoneNumber) {
                    binding.tvContactName.text = contactName
                }
            }
        }
        if (groupParticipants.size > 1) {
            lifecycleScope.launch {
                val title = withContext(Dispatchers.IO) {
                    groupParticipants.joinToString(", ") {
                        App.get().contactHelper.getDisplayName(it)
                    }
                }
                if (participants == groupParticipants) {
                    binding.tvContactName.text = title
                }
            }
        }

        binding.btnBack.setOnClickListener { navigateBack() }

        listOf(binding.btnBack, binding.btnSearchMessages, binding.btnCall, binding.btnDetails).forEach { button ->
            button.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) clearFocusedMessage()
            }
        }

        binding.btnSearchMessages.setOnClickListener { showThreadSearchDialog() }

        binding.btnCall.setOnClickListener {
            handleCallAction()
        }

        binding.btnDetails.setOnClickListener {
            val intent = Intent(this, ConversationDetailsActivity::class.java).apply {
                putExtra(EXTRA_THREAD_ID, threadId)
                putExtra(EXTRA_THREAD_TITLE, threadTitle)
                putExtra(EXTRA_PHONE_NUMBER, phoneNumber)
                putExtra(EXTRA_PARTICIPANTS, participants.joinToString(","))
            }
            startActivity(intent)
        }

        // D-Pad DOWN from any toolbar button → focus the first visible message
        // (or the compose bar when the conversation is empty).
        val goToMessages = View.OnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                if (threadAdapter.itemCount > 0) binding.rvMessages.focusFirstItem()
                else binding.etMessage.requestFocus()
                true
            } else false
        }
        binding.btnBack.setOnKeyListener(goToMessages)
        binding.btnSearchMessages.setOnKeyListener(goToMessages)
        binding.btnCall.setOnKeyListener(goToMessages)
        binding.btnDetails.setOnKeyListener(goToMessages)

        applyAccent()
    }

    private fun applyAccent() {
        val accent = ThemeManager.accentColor(this)
        val tint = ThemeManager.focusAwareTint(this)

        binding.btnBack.imageTintList = tint
        binding.btnSearchMessages.imageTintList = tint
        binding.btnCall.imageTintList = tint
        binding.btnDetails.imageTintList = tint
        binding.btnAttach.imageTintList = tint
        binding.btnVoiceInput.imageTintList = tint
        binding.btnVoiceRecord.imageTintList = tint
        binding.btnPlayAttachment.imageTintList = tint
        binding.btnSchedule.imageTintList = tint
        binding.btnSim.setTextColor(accent)
        // btnRemoveAttachment uses its XML fill color — no tinting needed, keeps icon always visible.


        updateVoiceRecordUi()
        updateSendButtonState()
    }

    private fun resolveThreadRecipientsIfNeeded() {
        val needsResolution = phoneNumber.isBlank() ||
            participants.isEmpty() ||
            !intent.hasExtra(EXTRA_PARTICIPANTS)
        if (!needsResolution || threadId <= 0L) return
        val requestedThreadId = threadId
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                resolveThreadInfo(requestedThreadId, App.get().contactHelper)
            } ?: return@launch
            if (threadId != requestedThreadId || info.recipients.isEmpty()) return@launch
            phoneNumber = info.recipients.first()
            participants = info.recipients
            if (info.title.isNotBlank()) threadTitle = info.title
            if (::threadAdapter.isInitialized) {
                threadAdapter.threadNumbers = (participants + phoneNumber).filter { it.isNotBlank() }
            }
            setupToolbar()
        }
    }

    private fun setupMessageList() {
        threadAdapter = ThreadAdapter(
            onMessageLongClick = { message -> showMessageContextMenu(message) },
            onAttachmentAction = { attachment -> showAttachmentContextMenu(attachment) },
            threadNumbers = (participants + phoneNumber).filter { it.isNotBlank() },
            onMessageClick = { message, bodyOverflowed -> handleMessageClick(message, bodyOverflowed) },
            onMessageFocused = { message, number, total ->
                focusedMessageKey = MessageFocusKey(message.id, message.isMms, message.isIncoming)
                binding.tvMessageContext.text = getString(R.string.message_context_position, number, total)
                binding.tvMessageContext.visibility = View.VISIBLE
            }
        )

        binding.rvMessages.apply {
            adapter = threadAdapter
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) clearFocusedMessage()
            }
            layoutManager = LinearLayoutManager(this@ThreadActivity).apply {
                stackFromEnd = true   // newest messages at the bottom
            }
            // D-Pad UP from the first message stays in the list; horizontal navigation exits to the toolbar.
            consumeUpAtTop = true
            onLeftNavigation = { binding.btnBack.requestFocus() }
            onRightNavigation = { binding.btnDetails.requestFocus() }
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                    if (lm.findFirstVisibleItemPosition() <= 10) loadOlderMessages()
                }
            })
            // D-Pad DOWN from last message → preview bar (if shown), then compose
            onBottomEdgeReached = {
                if (binding.attachmentPreviewBar.visibility == View.VISIBLE) {
                    binding.btnRemoveAttachment.requestFocus()
                } else {
                    binding.etMessage.requestFocus()
                }
            }
        }
    }

    private fun setupComposeBar() {
        // UP from the compose area returns to the newest message above it.
        binding.etMessage.onDpadUp = {
            when {
                binding.dumberStatus.visibility == View.VISIBLE -> {
                    binding.dumberStatus.requestFocus(); true
                }
                binding.dumberPending.visibility == View.VISIBLE -> {
                    binding.dumberPending.requestFocus(); true
                }
                binding.attachmentPreviewBar.visibility == View.VISIBLE -> {
                    binding.btnRemoveAttachment.requestFocus(); true
                }
                else -> {
                    if (threadAdapter.itemCount > 0) binding.rvMessages.focusLastItem()
                    else binding.btnBack.requestFocus()
                    true
                }
            }
        }
        val goUpFromCompose = {
            if (binding.attachmentPreviewBar.visibility == View.VISIBLE) {
                binding.btnRemoveAttachment.requestFocus()
            } else if (threadAdapter.itemCount > 0) {
                binding.rvMessages.focusLastItem()
            } else {
                binding.btnBack.requestFocus()
            }
        }
        for (button in listOf(binding.dumberStatus, binding.dumberPending)) {
            button.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) { goUpFromCompose(); true } else false
            }
        }
        binding.etMessage.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            val typingWithIme = binding.etMessage.isTypingWithIme()
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    when {
                        binding.dumberStatus.visibility == View.VISIBLE -> binding.dumberStatus.requestFocus()
                        binding.dumberPending.visibility == View.VISIBLE -> binding.dumberPending.requestFocus()
                        else -> goUpFromCompose()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER -> {
                    if (binding.etMessage.hasActiveComposition()) {
                        // T9/TT9 is selecting or editing a word: the keyboard owns
                        // the center key while a composing region is active.
                        false
                    } else {
                        val hasContent = binding.etMessage.text?.isNotBlank() == true ||
                            pendingAttachmentUri != null ||
                            pendingAttachmentUris.isNotEmpty() ||
                            binding.chipsContainer.childCount > 0
                        if (hasContent) sendMessage() else insertNewLine()
                        true
                    }
                }
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    when {
                        binding.etMessage.hasActiveComposition() -> false
                        Prefs.get().sendOnEnter && !event.isShiftPressed -> {
                            sendMessage(); true
                        }
                        else -> {
                            insertNewLine(); true
                        }
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    // LEFT/RIGHT: let keyboard handle when typing (candidate scrolling)
                    if (typingWithIme) false else true
                }
                else -> false
            }
        }
        // D-Pad UP from the tool icons → the compose field first; another UP
        // from the field → the newest message.
        val goToMessageField = { ->
            binding.etMessage.requestFocus(); true
        }
        binding.btnAttach.setOnKeyListener { _, keyCode, event ->
            when {
                keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN -> {
                    goToMessageField()
                }
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT && event.action == KeyEvent.ACTION_DOWN &&
                        binding.btnSim.visibility != View.VISIBLE -> {
                    binding.btnSchedule.requestFocus(); true
                }
                else -> false
            }
        }
        binding.btnVoiceInput.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                goToMessageField()
            } else false
        }
        binding.btnVoiceRecord.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                goToMessageField()
            } else false
        }
        binding.btnSend.setOnKeyListener { _, keyCode, event ->
            when {
                keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN -> {
                    goUpFromCompose(); true
                }
                // Wrap right → SIM button if visible, else wrap to attach
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && event.action == KeyEvent.ACTION_DOWN &&
                        binding.btnSim.visibility != View.VISIBLE -> {
                    binding.btnAttach.requestFocus(); true
                }
                else -> false
            }
        }
        binding.btnSchedule.setOnKeyListener { _, keyCode, event ->
            when {
                keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN -> {
                    goToMessageField()
                }
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && event.action == KeyEvent.ACTION_DOWN &&
                        binding.btnSim.visibility != View.VISIBLE -> {
                    binding.btnAttach.requestFocus(); true
                }
                else -> false
            }
        }
        binding.btnSim.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP && event.action == KeyEvent.ACTION_DOWN) {
                goToMessageField()
            } else false
        }
        binding.btnSim.setOnClickListener { showSimPicker() }
        binding.btnSchedule.setOnClickListener { showScheduleOptions() }
        binding.btnVoiceInput.setOnClickListener { launchSpeechInputWithPermission() }
        binding.btnVoiceRecord.setOnClickListener { toggleVoiceRecordingWithPermission() }

        // Attachment preview strip
        binding.btnRemoveAttachment.setOnClickListener { clearAttachment() }
        binding.btnPlayAttachment.setOnClickListener { toggleAttachmentReplay() }
        binding.btnRemoveAttachment.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                binding.etMessage.requestFocus()
                true
            } else false
        }
        binding.btnPlayAttachment.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                binding.etMessage.requestFocus()
                true
            } else false
        }

        // Enable/disable send button and update character counter based on text
        binding.etMessage.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { updateSendButtonState() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!applyingDraft) composeTouched = true
            }
        })

        // IME_ACTION_SEND always sends; ENTER key only sends when sendOnEnter is enabled
        binding.etMessage.setOnEditorActionListener { _, actionId, event ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                sendMessage()
                true
            } else if (event != null
                && event.keyCode == KeyEvent.KEYCODE_ENTER
                && event.action == KeyEvent.ACTION_DOWN
                && !event.isShiftPressed
                && Prefs.get().sendOnEnter
            ) {
                sendMessage()
                true
            } else false
        }

        binding.btnSend.setOnClickListener { sendMessage() }

        // Attach button — photo, audio, contact, camera or voice message.
        binding.btnAttach.setOnClickListener { anchor ->
            val popup = PopupMenu(ThemeManager.popupMenuContext(this), anchor)
            popup.menu.add(0, 1, 0, getString(R.string.photo_from_gallery))
            popup.menu.add(0, 2, 0, getString(R.string.attach_audio))
            popup.menu.add(0, 3, 0, getString(R.string.attach_contact))
            popup.menu.add(0, 4, 0, getString(R.string.attach_camera))
            popup.menu.add(0, 5, 0, getString(R.string.attach_voice_message))
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> {
                        launchPhotoPickerWithPermission()
                    }
                    2 -> {
                        launchAudioPickerWithPermission()
                    }
                    3 -> contactPickerLauncher.launch(null)
                    4 -> launchCameraAttachment()
                    5 -> toggleVoiceRecordingWithPermission()
                }
                true
            }
            popup.show()
        }

        // Restore any saved draft
        lifecycleScope.launch {
            val draft = withContext(Dispatchers.IO) {
                App.get().database.draftsDao().getDraft(threadId)
            }
            if (draft != null) {
                if (!composeTouched && binding.etMessage.text.isNullOrEmpty()) {
                    applyingDraft = true
                    binding.etMessage.setText(draft.body)
                    binding.etMessage.setSelection(draft.body.length)
                    applyingDraft = false
                }
                if (!simTouched) {
                    selectedSubId = draft.subscriptionId
                }
                val draftUris = parseJsonArray(draft.attachmentUrisJson)
                    .mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
                if (!composeTouched && pendingAttachmentUris.isEmpty() && draftUris.isNotEmpty()) {
                    pendingAttachmentUris.clear()
                    pendingAttachmentUris.addAll(draftUris)
                    pendingAttachmentUri = draftUris.first()
                    showAttachmentPreview(draftUris.first(), requestFocus = false)
                }
            }
        }

        // Two-row compose layout: the tool icons live on their own row below the
        // text field so narrow screens keep the text box wide. Show that row only
        // while the field or one of the icons has focus, freeing screen space for
        // reading once the user leaves the compose area.
        listOf(
            binding.etMessage,
            binding.btnSend,
            binding.btnAttach,
            binding.btnVoiceInput,
            binding.btnVoiceRecord,
            binding.btnSchedule,
            binding.btnSim
        ).forEach { view ->
            view.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) clearFocusedMessage()
                updateComposeToolsVisibility()
            }
        }
        updateComposeToolsVisibility()

        // Compose bar gets initial focus
        binding.etMessage.requestFocus()
        updateScheduledUi()

        ViewCompat.setOnReceiveContentListener(binding.etMessage, arrayOf("image/*")) { _, content ->
            var handled = false
            for (index in 0 until content.clip.itemCount) {
                val uri = content.clip.getItemAt(index).uri ?: continue
                setPendingAttachment(uri, append = true)
                handled = true
            }
            if (handled) null else content
        }
    }

    private fun updateComposeToolsVisibility() {
        val toolsInUse =
            binding.etMessage.hasFocus() ||
                binding.btnSend.hasFocus() ||
                binding.btnAttach.hasFocus() ||
                binding.btnVoiceInput.hasFocus() ||
                binding.btnVoiceRecord.hasFocus() ||
                binding.btnSchedule.hasFocus() ||
                binding.btnSim.hasFocus()
        binding.composeToolsRow.visibility = if (toolsInUse) View.VISIBLE else View.GONE
    }

    private fun clearFocusedMessage() {
        focusedMessageKey = null
        binding.tvMessageContext.visibility = View.GONE
    }

    private fun launchPhotoPickerWithPermission() {
        if (hasPhotoPermission()) {
            startPhotoPicker()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                )
            } else {
                arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
            }
            requestPermissionsForAction(PendingPermissionAction.PHOTO_PICKER, permissions)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            requestPermissionsForAction(
                PendingPermissionAction.PHOTO_PICKER,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            )
            return
        }
        startPhotoPicker()
    }

    private fun hasPhotoPermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        val permission = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                Manifest.permission.READ_MEDIA_IMAGES
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                Manifest.permission.READ_EXTERNAL_STORAGE
            else -> return true
        }
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun startPhotoPicker() {
        photoPickerLauncher.launch(Intent(this, PhotoPickerActivity::class.java))
    }

    private fun launchAudioPickerWithPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissionsForAction(
                PendingPermissionAction.AUDIO_PICKER,
                arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
            )
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            requestPermissionsForAction(
                PendingPermissionAction.AUDIO_PICKER,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            )
            return
        }
        launchAudioPicker()
    }

    private fun launchSpeechInputWithPermission() {
        if (isRecordingVoiceMessage) {
            android.widget.Toast.makeText(this, R.string.voice_record_stop, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        requestPermissionsForAction(
            PendingPermissionAction.SPEECH_INPUT,
            arrayOf(Manifest.permission.RECORD_AUDIO)
        )
    }

    private fun toggleVoiceRecordingWithPermission() {
        if (isRecordingVoiceMessage) {
            toggleVoiceRecording()
            return
        }
        requestPermissionsForAction(
            PendingPermissionAction.VOICE_RECORDING,
            arrayOf(Manifest.permission.RECORD_AUDIO)
        )
    }

    private fun requestPermissionsForAction(
        action: PendingPermissionAction,
        permissions: Array<String>
    ) {
        if (permissions.all {
                ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }) {
            pendingPermissionAction = action
            when (action) {
                PendingPermissionAction.AUDIO_PICKER -> launchAudioPicker()
                PendingPermissionAction.PHOTO_PICKER -> startPhotoPicker()
                PendingPermissionAction.SPEECH_INPUT -> launchSpeechInput()
                PendingPermissionAction.VOICE_RECORDING -> toggleVoiceRecording()
                PendingPermissionAction.SAVE_MMS_ATTACHMENTS -> saveMmsAttachmentsNow(pendingMmsSaveAttachments)
            }
            pendingPermissionAction = null
            return
        }
        pendingPermissionAction = action
        permissionRequestLauncher.launch(permissions)
    }

    private fun launchSpeechInput() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        }
        try {
            speechInputLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, R.string.voice_input_unavailable, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleVoiceRecording() {
        if (isRecordingVoiceMessage) {
            stopVoiceRecording(attachResult = true)
        } else {
            startVoiceRecording()
        }
    }

    private fun startVoiceRecording() {
        if (isRecordingVoiceMessage) return

        val outputFile = File(filesDir, "voice_messages/thread_${threadId}_${System.currentTimeMillis()}.m4a")
        outputFile.parentFile?.mkdirs()

        val mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            mediaRecorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(64_000)
                setAudioSamplingRate(22_050)
                setOutputFile(outputFile.absolutePath)
                prepare()
                start()
            }
            recorder = mediaRecorder
            recorderOutputFile = outputFile
            isRecordingVoiceMessage = true
            updateVoiceRecordUi()
            updateSendButtonState()
            android.widget.Toast.makeText(this, R.string.voice_recording_started, android.widget.Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            runCatching { mediaRecorder.release() }
            runCatching { outputFile.delete() }
            if (BuildConfig.DEBUG) Log.w("DPAD_MSG", "Voice recording start failed", e)
            android.widget.Toast.makeText(this, R.string.voice_recording_error, android.widget.Toast.LENGTH_SHORT).show()
            recorder = null
            recorderOutputFile = null
            isRecordingVoiceMessage = false
            updateVoiceRecordUi()
            updateSendButtonState()
        }
    }

    private fun stopVoiceRecording(attachResult: Boolean, showFeedback: Boolean = true) {
        val mediaRecorder = recorder
        val outputFile = recorderOutputFile
        var stopped = false

        if (mediaRecorder != null) {
            try {
                mediaRecorder.stop()
                stopped = true
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.w("DPAD_MSG", "Voice recording stop failed", e)
            } finally {
                runCatching { mediaRecorder.reset() }
                runCatching { mediaRecorder.release() }
            }
        }

        recorder = null
        recorderOutputFile = null
        isRecordingVoiceMessage = false
        updateVoiceRecordUi()
        updateSendButtonState()

        if (!attachResult) {
            if (outputFile != null) runCatching { outputFile.delete() }
            return
        }
        if (!stopped || outputFile == null || !outputFile.exists()) {
            if (showFeedback) {
                android.widget.Toast.makeText(this, R.string.voice_recording_error, android.widget.Toast.LENGTH_SHORT).show()
            }
            runCatching { outputFile?.delete() }
            return
        }

        val uri = runCatching {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", outputFile)
        }.getOrElse {
            Uri.fromFile(outputFile)
        }

        if (!AttachmentPolicy.isWithinMmsLimit(this, uri)) {
            runCatching { outputFile.delete() }
            android.widget.Toast.makeText(this, R.string.voice_recording_too_large, android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        setPendingAttachment(uri, outputFile)
        if (showFeedback) {
            android.widget.Toast.makeText(this, R.string.voice_recording_stopped, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateVoiceRecordUi() {
        if (isRecordingVoiceMessage) {
            binding.btnVoiceRecord.contentDescription = getString(R.string.voice_record_stop)
            binding.btnVoiceRecord.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.statusFailed)
            )
        } else {
            binding.btnVoiceRecord.contentDescription = getString(R.string.voice_record)
            binding.btnVoiceRecord.imageTintList = ColorStateList.valueOf(ThemeManager.accentColor(this))
        }
    }

    private fun updateAttachmentReplayUi(isAudioAttachment: Boolean) {
        binding.btnPlayAttachment.visibility = if (isAudioAttachment) View.VISIBLE else View.GONE
        binding.btnPlayAttachment.contentDescription = if (isPreviewAudioPlaying) {
            getString(R.string.voice_replay_stop)
        } else {
            getString(R.string.voice_replay)
        }
        binding.btnPlayAttachment.setImageResource(if (isPreviewAudioPlaying) R.drawable.ic_close else R.drawable.ic_play)
        if (isAudioAttachment) {
            binding.btnRemoveAttachment.nextFocusLeftId = R.id.btn_play_attachment
            binding.btnRemoveAttachment.nextFocusRightId = R.id.btn_play_attachment
            binding.btnPlayAttachment.nextFocusLeftId = R.id.btn_remove_attachment
            binding.btnPlayAttachment.nextFocusRightId = R.id.btn_remove_attachment
        } else {
            binding.btnRemoveAttachment.nextFocusLeftId = R.id.btn_remove_attachment
            binding.btnRemoveAttachment.nextFocusRightId = R.id.btn_remove_attachment
        }
    }

    private fun toggleAttachmentReplay() {
        if (isPreviewAudioPlaying) {
            stopAttachmentReplay()
            return
        }

        val uri = pendingAttachmentUri ?: return
        val mimeType = AttachmentPolicy.resolveMimeType(this, uri)
        if (!mimeType.startsWith("audio/")) return

        try {
            stopAttachmentReplay()
            val player = MediaPlayer().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                }
                setDataSource(this@ThreadActivity, uri)
                setOnCompletionListener {
                    stopAttachmentReplay()
                }
                setOnErrorListener { _, _, _ ->
                    stopAttachmentReplay()
                    android.widget.Toast.makeText(
                        this@ThreadActivity,
                        R.string.voice_replay_unavailable,
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    true
                }
                prepare()
                start()
            }
            previewAudioPlayer = player
            isPreviewAudioPlaying = true
            updateAttachmentReplayUi(isAudioAttachment = true)
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) Log.w("DPAD_MSG", "Voice replay failed", e)
            stopAttachmentReplay()
            android.widget.Toast.makeText(this, R.string.voice_replay_unavailable, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopAttachmentReplay() {
        if (previewAudioPlayer != null) {
            runCatching {
                previewAudioPlayer?.stop()
            }
            runCatching {
                previewAudioPlayer?.release()
            }
        }
        previewAudioPlayer = null
        isPreviewAudioPlaying = false

        val hasAudio = pendingAttachmentUri?.let {
            AttachmentPolicy.resolveMimeType(this, it).startsWith("audio/")
        } == true
        updateAttachmentReplayUi(isAudioAttachment = hasAudio)
    }

    // ─── Attachment preview ─────────────────────────────────────────────────

    private fun showAttachmentPreview(uri: Uri, requestFocus: Boolean = true) {
        try {
            binding.attachmentPreviewBar.visibility = View.VISIBLE
            lifecycleScope.launch {
                val mimeType = withContext(Dispatchers.IO) {
                    AttachmentPolicy.resolveMimeType(this@ThreadActivity, uri)
                }
                val label = withContext(Dispatchers.IO) {
                    resolveAttachmentPreviewLabel(uri, mimeType)
                }
                binding.tvAttachmentPreviewLabel.text = if (pendingAttachmentUris.size > 1) {
                    getString(R.string.attachments_selected, pendingAttachmentUris.size)
                } else {
                    label
                }
                updateAttachmentReplayUi(isAudioAttachment = mimeType.startsWith("audio/"))

                when {
                    mimeType.startsWith("image/") -> {
                        try {
                            binding.ivAttachmentPreview.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                            binding.ivAttachmentPreview.contentDescription = getString(R.string.image_attachment_preview)
                            Glide.with(this@ThreadActivity)
                                .load(uri)
                                .centerCrop()
                                .override(800, 800)
                                .into(binding.ivAttachmentPreview)
                        } catch (e: Exception) {
                            if (BuildConfig.DEBUG) Log.w("DPAD_MSG", "showAttachmentPreview: failed to load image preview", e)
                            Glide.with(this@ThreadActivity).clear(binding.ivAttachmentPreview)
                            binding.ivAttachmentPreview.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                            binding.ivAttachmentPreview.setImageResource(R.drawable.ic_attach)
                        }
                    }
                    mimeType.startsWith("audio/") -> {
                        Glide.with(this@ThreadActivity).clear(binding.ivAttachmentPreview)
                        binding.ivAttachmentPreview.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                        binding.ivAttachmentPreview.contentDescription = getString(R.string.audio_attachment_preview)
                        binding.ivAttachmentPreview.setImageResource(R.drawable.ic_mic)
                    }
                    else -> {
                        Glide.with(this@ThreadActivity).clear(binding.ivAttachmentPreview)
                        binding.ivAttachmentPreview.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                        binding.ivAttachmentPreview.contentDescription = getString(R.string.message_attachment_preview)
                        binding.ivAttachmentPreview.setImageResource(R.drawable.ic_attach)
                    }
                }

                if (requestFocus) binding.btnRemoveAttachment.requestFocus()
                updateSendButtonState()
            }
        } catch (e: SecurityException) {
            if (BuildConfig.DEBUG) Log.w("DPAD_MSG", "showAttachmentPreview: security error for uri=$uri", e)
            binding.attachmentPreviewBar.visibility = View.VISIBLE
            binding.tvAttachmentPreviewLabel.text = getString(R.string.attachment_generic_preview)
            updateAttachmentReplayUi(isAudioAttachment = false)
            binding.ivAttachmentPreview.setImageResource(R.drawable.ic_attach)
            android.widget.Toast.makeText(this, R.string.error_picking_contact, android.widget.Toast.LENGTH_SHORT).show()
            updateSendButtonState()
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) Log.w("DPAD_MSG", "showAttachmentPreview: unexpected error for uri=$uri", e)
            binding.attachmentPreviewBar.visibility = View.VISIBLE
            binding.tvAttachmentPreviewLabel.text = getString(R.string.attachment_generic_preview)
            updateAttachmentReplayUi(isAudioAttachment = false)
            binding.ivAttachmentPreview.setImageResource(R.drawable.ic_attach)
            updateSendButtonState()
        }
    }

    private fun launchAudioPicker() {
        val openDocumentIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }

        val audioIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val chooser = Intent.createChooser(
            openDocumentIntent,
            getString(R.string.choose_attachment_app)
        ).apply {
            putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(audioIntent))
        }

        attachmentPickerLauncher.launch(chooser)
    }

    private fun clearAttachment(deleteTempFiles: Boolean = true) {
        val voiceFile = pendingVoiceAttachmentFile
        val clearedUris = pendingAttachmentUris.toList()
        stopAttachmentReplay()
        pendingAttachmentUri = null
        pendingAttachmentUris.clear()
        pendingVoiceAttachmentFile = null
        binding.attachmentPreviewBar.visibility = View.GONE
        binding.tvAttachmentPreviewLabel.text = ""
        binding.btnPlayAttachment.visibility = View.GONE
        Glide.with(this).clear(binding.ivAttachmentPreview)
        if (deleteTempFiles) {
            AppCoroutineScopes.io.launch {
                runCatching { voiceFile?.delete() }
                deleteCameraTempFiles(clearedUris)
            }
        }
        updateSendButtonState()
    }

    private fun setPendingAttachment(
        uri: Uri,
        ownedVoiceFile: File? = null,
        append: Boolean = false
    ) {
        val effectiveUri = copyToPersistentStorage(uri)
        if (!AttachmentPolicy.isWithinMmsLimit(this, effectiveUri)) {
            if (ownedVoiceFile != null) runCatching { ownedVoiceFile.delete() }
            val mimeType = AttachmentPolicy.resolveMimeType(this, effectiveUri)
            val res = if (mimeType.startsWith("audio/")) {
                R.string.voice_recording_too_large
            } else {
                R.string.attachment_too_large_generic
            }
            android.widget.Toast.makeText(this, res, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        if (!append && pendingVoiceAttachmentFile != null && pendingVoiceAttachmentFile != ownedVoiceFile) {
            runCatching { pendingVoiceAttachmentFile?.delete() }
        }
        if (!append || ownedVoiceFile != null) {
            pendingVoiceAttachmentFile = ownedVoiceFile
        }
        if (!append) pendingAttachmentUris.clear()
        if (!pendingAttachmentUris.contains(effectiveUri)) pendingAttachmentUris.add(effectiveUri)
        pendingAttachmentUri = pendingAttachmentUris.firstOrNull() ?: effectiveUri
        showAttachmentPreview(pendingAttachmentUri ?: effectiveUri)
    }

    private fun resolveAttachmentPreviewLabel(uri: Uri, mimeType: String): String {
        val displayName = try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else ""
            }.orEmpty()
        } catch (_: Exception) {
            ""
        }

        if (displayName.isNotBlank()) return displayName
        return when {
            mimeType.startsWith("audio/") -> getString(R.string.attachment_audio_preview)
            mimeType.startsWith("image/") -> getString(R.string.image_attached)
            else -> getString(R.string.attachment_generic_preview)
        }
    }

    /** Deletes only the camera temp files for [uris] being cleared/sent. */
    private fun deleteCameraTempFiles(uris: Collection<Uri>) {
        val cameraDir = File(filesDir, "camera_capture").canonicalFile
        uris.forEach { uri ->
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: return@forEach
            if (!name.contains("camera_capture") && uri.path?.contains("camera_capture") != true) return@forEach
            runCatching {
                val file = File(cameraDir, name).canonicalFile
                if (file.path.startsWith(cameraDir.path + File.separator)) file.delete()
            }
        }
    }

    /** Copies cache/external content into persistent app storage so drafts and sends survive grant/cache loss. */
    private fun copyToPersistentStorage(uri: Uri): Uri {
        if (uri.scheme == "file") return uri
        if (uri.scheme != "content") return uri
        if (uri.authority == "$packageName.fileprovider") {
            val path = uri.path.orEmpty()
            if (!path.contains("camera_capture")) return uri
        }
        val mimeType = AttachmentPolicy.resolveMimeType(this, uri)
        val extension = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(mimeType)?.takeIf { it.isNotBlank() } ?: "dat"
        val dir = File(filesDir, "attachments").apply { mkdirs() }
        val target = File(dir, "attachment_${java.util.UUID.randomUUID()}.$extension")
        contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        } ?: return uri
        return Uri.fromFile(target)
    }

    private fun applyPrefillAttachmentFromIntent(intent: Intent?) {
        val uriList = intent
            ?.getStringArrayListExtra(EXTRA_PREFILL_ATTACHMENT_URIS)
            ?.mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
            ?.map { copyToPersistentStorage(it) }
            .orEmpty()
        if (pendingVoiceAttachmentFile != null) {
            runCatching { pendingVoiceAttachmentFile?.delete() }
            pendingVoiceAttachmentFile = null
        }
        if (uriList.isNotEmpty()) {
            pendingAttachmentUris.clear()
            pendingAttachmentUris.addAll(uriList)
            pendingAttachmentUri = uriList.first()
            showAttachmentPreview(uriList.first())
            return
        }

        val uriString = intent?.getStringExtra(EXTRA_PREFILL_ATTACHMENT_URI)
        if (uriString.isNullOrBlank()) return
        val uri = Uri.parse(uriString)
        setPendingAttachment(uri)
    }

    private fun launchCameraAttachment() {
        val imageFile = File(filesDir, "camera_capture/thread_${threadId}_${System.currentTimeMillis()}.jpg")
        imageFile.parentFile?.mkdirs()
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", imageFile)
        pendingCameraUri = uri
        cameraCaptureLauncher.launch(uri)
    }

    /**
     * Returns true if the given URI can actually be opened and read.
     * Used to detect camera apps that ignore EXTRA_OUTPUT and never write the
     * requested FileProvider target.
     */
    private fun isAttachmentReadable(uri: Uri): Boolean = try {
        contentResolver.openInputStream(uri)?.use { it.read() != -1 } ?: false
    } catch (e: Exception) {
        if (BuildConfig.DEBUG) Log.w("DPAD_MSG", "ThreadActivity: attachment unreadable: $uri", e)
        false
    }

    /**
     * Fallback for camera apps that ignore EXTRA_OUTPUT: returns the most recent
     * photo in the media store, restricted to the last few minutes so we don't
     * pick up an unrelated older image.
     */
    private fun findLatestCameraImage(): Uri? {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val cutoffSeconds = System.currentTimeMillis() / 1000L - 5 * 60
        val selection = "${MediaStore.Images.Media.DATE_ADDED} >= ?"
        val selectionArgs = arrayOf(cutoffSeconds.toString())
        return runCatching {
            contentResolver.query(
                collection,
                arrayOf(MediaStore.Images.Media._ID),
                selection,
                selectionArgs,
                "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                    ContentUris.withAppendedId(collection, id)
                } else null
            }
        }.getOrNull()
    }

    // ─── Compose input helpers ──────────────────────────────────────────────

    /**
     * Inserts a newline at the cursor position. Used for the DPAD center key on
     * keypad devices, where the center key adds a line break in a text field.
     */
    private fun insertNewLine() {
        val editable = binding.etMessage.text ?: return
        val selStart = binding.etMessage.selectionStart
        val selEnd   = binding.etMessage.selectionEnd
        if (selStart in 0..editable.length && selEnd in 0..editable.length) {
            if (selStart == selEnd) editable.insert(selStart, "\n")
            else editable.replace(selStart, selEnd, "\n")
        } else {
            editable.append("\n")
        }
    }

    // ─── Send button state ──────────────────────────────────────────────────

    /**
     * Enables the send button when there is text OR a pending attachment OR chips.
     * Also updates the character counter for SMS segment tracking.
     */
    private fun updateSendButtonState() {
        dumberUi?.render()
        val hasText       = binding.etMessage.text?.isNotBlank() == true
        val hasAttachment = pendingAttachmentUri != null || pendingAttachmentUris.isNotEmpty()
        val hasChips      = binding.chipsContainer.childCount > 0
        val enabled       = (hasText || hasAttachment || hasChips) && !isRecordingVoiceMessage
        val accentColor   = ThemeManager.accentColor(this)

        binding.btnSend.isEnabled = enabled
        binding.btnSend.setColorFilter(
            if (enabled) accentColor
            else         getColor(R.color.sendButtonDisabled)
        )

        // Character counter (only meaningful for plain SMS, no attachment)
        if (Prefs.get().characterCounter && hasText && !hasAttachment) {
            val text = binding.etMessage.text?.toString() ?: ""
            @Suppress("DEPRECATION")
            val result = android.telephony.SmsMessage.calculateLength(text, false)
            // result[0] = segments, result[2] = remaining chars in last segment
            binding.tvCharCount.text = getString(R.string.sms_char_counter_format, result[2], result[0])
            binding.tvCharCount.visibility = View.VISIBLE
        } else {
            binding.tvCharCount.visibility = View.GONE
        }

        updateScheduledUi()
    }

    private fun updateScheduledUi() {
        val millis = pendingScheduledAtMillis
        if (millis == null) {
            binding.tvScheduledTime.visibility = View.GONE
            binding.btnSchedule.alpha = 0.85f
            return
        }
        val formatted = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(millis)
        binding.tvScheduledTime.text = getString(R.string.scheduled_for, formatted)
        binding.tvScheduledTime.visibility = View.VISIBLE
        binding.btnSchedule.alpha = 1f
    }

    private fun showScheduleOptions() {
        val popup = PopupMenu(ThemeManager.popupMenuContext(this), binding.btnSchedule)
        if (pendingScheduledAtMillis == null) {
            popup.menu.add(0, 1, 0, getString(R.string.schedule_set))
        } else {
            popup.menu.add(0, 2, 0, getString(R.string.schedule_change))
            popup.menu.add(0, 3, 1, getString(R.string.schedule_cancel))
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1, 2 -> openSchedulePicker()
                3 -> {
                    pendingScheduledAtMillis = null
                    updateScheduledUi()
                }
            }
            true
        }
        popup.show()
    }

    private fun openSchedulePicker() {
        val seed = Calendar.getInstance().apply {
            timeInMillis = pendingScheduledAtMillis ?: System.currentTimeMillis()
            add(Calendar.MINUTE, if (pendingScheduledAtMillis == null) 5 else 0)
        }

        val pickerView = layoutInflater.inflate(R.layout.dialog_schedule_picker, null)
        val calendar = (seed.clone() as Calendar).apply {
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        val tvYear = pickerView.findViewById<android.widget.TextView>(R.id.tv_year)
        val tvMonth = pickerView.findViewById<android.widget.TextView>(R.id.tv_month)
        val tvDay = pickerView.findViewById<android.widget.TextView>(R.id.tv_day)
        val tvHour = pickerView.findViewById<android.widget.TextView>(R.id.tv_hour)
        val tvMinute = pickerView.findViewById<android.widget.TextView>(R.id.tv_minute)
        val tvPreview = pickerView.findViewById<android.widget.TextView>(R.id.tv_schedule_preview)

        fun maxDayForCurrentMonth(): Int {
            return calendar.getActualMaximum(Calendar.DAY_OF_MONTH)
        }

        fun refreshFields() {
            val use24h = Prefs.get().timeFormat == Prefs.TIME_FORMAT_24H
            val monthName = java.text.DateFormatSymbols.getInstance().months[calendar.get(Calendar.MONTH)]
            tvYear.text = calendar.get(Calendar.YEAR).toString()
            tvMonth.text = monthName
            tvDay.text = calendar.get(Calendar.DAY_OF_MONTH).toString()
            tvHour.text = if (use24h) {
                String.format(java.util.Locale.getDefault(), "%02d", calendar.get(Calendar.HOUR_OF_DAY))
            } else {
                val h = calendar.get(Calendar.HOUR)
                val hour12 = if (h == 0) 12 else h
                String.format(
                    java.util.Locale.getDefault(),
                    "%02d %s",
                    hour12,
                    if (calendar.get(Calendar.AM_PM) == Calendar.AM) "AM" else "PM"
                )
            }
            tvMinute.text = String.format(java.util.Locale.getDefault(), "%02d", calendar.get(Calendar.MINUTE))
            tvPreview.text = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                .format(calendar.timeInMillis)
        }

        fun adjust(field: Int, delta: Int) {
            when (field) {
                Calendar.YEAR -> {
                    calendar.add(Calendar.YEAR, delta)
                    calendar.set(Calendar.DAY_OF_MONTH, min(calendar.get(Calendar.DAY_OF_MONTH), maxDayForCurrentMonth()))
                }
                Calendar.MONTH -> {
                    calendar.add(Calendar.MONTH, delta)
                    calendar.set(Calendar.DAY_OF_MONTH, min(calendar.get(Calendar.DAY_OF_MONTH), maxDayForCurrentMonth()))
                }
                Calendar.DAY_OF_MONTH -> {
                    calendar.add(Calendar.DAY_OF_MONTH, delta)
                }
                Calendar.HOUR_OF_DAY -> {
                    calendar.add(Calendar.HOUR_OF_DAY, delta)
                }
                Calendar.MINUTE -> {
                    calendar.add(Calendar.MINUTE, delta)
                }
            }
            refreshFields()
        }

        pickerView.findViewById<android.widget.Button>(R.id.btn_year_minus).setOnClickListener { adjust(Calendar.YEAR, -1) }
        pickerView.findViewById<android.widget.Button>(R.id.btn_year_plus).setOnClickListener { adjust(Calendar.YEAR, 1) }
        pickerView.findViewById<android.widget.Button>(R.id.btn_month_minus).setOnClickListener { adjust(Calendar.MONTH, -1) }
        pickerView.findViewById<android.widget.Button>(R.id.btn_month_plus).setOnClickListener { adjust(Calendar.MONTH, 1) }
        pickerView.findViewById<android.widget.Button>(R.id.btn_day_minus).setOnClickListener { adjust(Calendar.DAY_OF_MONTH, -1) }
        pickerView.findViewById<android.widget.Button>(R.id.btn_day_plus).setOnClickListener { adjust(Calendar.DAY_OF_MONTH, 1) }
        pickerView.findViewById<android.widget.Button>(R.id.btn_hour_minus).setOnClickListener { adjust(Calendar.HOUR_OF_DAY, -1) }
        pickerView.findViewById<android.widget.Button>(R.id.btn_hour_plus).setOnClickListener { adjust(Calendar.HOUR_OF_DAY, 1) }
        pickerView.findViewById<android.widget.Button>(R.id.btn_minute_minus).setOnClickListener { adjust(Calendar.MINUTE, -1) }
        pickerView.findViewById<android.widget.Button>(R.id.btn_minute_plus).setOnClickListener { adjust(Calendar.MINUTE, 1) }

        refreshFields()

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.schedule_picker_title)
            .setView(pickerView)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save, null)
            .create()

        dialog.setOnShowListener {
            pickerView.findViewById<android.widget.Button>(R.id.btn_year_minus).requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val minimum = System.currentTimeMillis() + 60_000L
                pendingScheduledAtMillis = max(calendar.timeInMillis, minimum)
                updateScheduledUi()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    // ─── Data ───────────────────────────────────────────────────────────────

    /** Reactions setting the list was last built with; null before the first load. */
    private var shownWithConvertReactions: Boolean? = null
    private val initialMessagePageSize = 100
    private val historyPageSize = 100
    private var hasMoreHistory = false
    private var historyLoadJob: Job? = null
    private var historyLoading = false

    private fun loadMessages() {
        if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.loadMessages() called for threadId=$threadId")

        val generation = ++messageLoadGeneration
        historyLoadJob?.cancel()
        historyJumpJob?.cancel()
        historyJumpJob = null
        jumpGeneration++
        jumpLoading = false
        historyLoading = false
        val pageSize = initialMessagePageSize
        val cachedAll = MessageCache.get(threadId)
        var loadedMessages: List<Message> = cachedAll?.takeLast(pageSize).orEmpty()
        providerLoadedCount = cachedAll?.count { !(it.isScheduled && it.type == Message.TYPE_QUEUED) } ?: 0

        // Show cached data immediately for instant warm loads.
        val cached = MessageCache.get(threadId)
        if (cached != null) {
            // Keep every page already loaded so returning to the thread does not
            // force the user to scroll the history again.
            loadedMessages = cached
            hasMoreHistory = cached.size >= pageSize
            if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.loadMessages() cache hit: ${cached.size} messages")
            displayMessages(loadedMessages, fromCache = true, generation = generation)
        }

        // Load only recent history first. MMS parts and contact names for old
        // messages must not delay opening a long conversation. The fresh page
        // merges over (never truncates) any older history already loaded.
        loadMessagesJob?.cancel()
        loadMessagesJob = lifecycleScope.launch {
            val page = withContext(Dispatchers.IO) {
                getMessagesForThread(
                    threadId,
                    App.get().contactHelper,
                    limit = pageSize,
                    offset = 0
                )
            }
            if (generation != messageLoadGeneration) return@launch
            val hadHistory = loadedMessages.isNotEmpty()
            if (loadedMessages.isEmpty()) {
                loadedMessages = page
                hasMoreHistory = page.size >= pageSize
            } else {
                loadedMessages = mergeMessagePage(loadedMessages, page, dropStaleQueued = true)
                hasMoreHistory = hasMoreHistory || page.size >= pageSize
            }
            if (hadHistory && page.isEmpty()) hasMoreHistory = false
            providerLoadedCount = loadedMessages.count { !(it.isScheduled && it.type == Message.TYPE_QUEUED) }
            if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.loadMessages() got ${loadedMessages.size} recent messages")
            MessageCache.put(threadId, loadedMessages)
            displayMessages(loadedMessages, fromCache = false, generation = generation)
        }
    }

    /** Loads the next older page when the user reaches the top of the thread. */
    private fun loadOlderMessages() {
        if (historyLoading || jumpLoading || !hasMoreHistory || loadMessagesJob?.isActive == true) return
        historyLoading = true
        val generation = messageLoadGeneration
        val offset = providerLoadedCount
        historyLoadJob = lifecycleScope.launch {
            val page = withContext(Dispatchers.IO) {
                getMessagesForThread(
                    threadId,
                    App.get().contactHelper,
                    limit = historyPageSize,
                    offset = offset
                )
            }
            if (generation != messageLoadGeneration) return@launch
            historyLoading = false
            hasMoreHistory = page.size >= historyPageSize
            if (page.isNotEmpty()) {
                val current = MessageCache.get(threadId).orEmpty()
                val merged = mergeMessagePage(current, page)
                providerLoadedCount = merged.count { !(it.isScheduled && it.type == Message.TYPE_QUEUED) }
                MessageCache.put(threadId, merged)
                displayMessages(merged, fromCache = true, generation = generation)
            }
        }.also { job ->
            job.invokeOnCompletion {
                if (generation == messageLoadGeneration) historyLoading = false
            }
        }
    }

    private fun displayMessages(messages: List<Message>, fromCache: Boolean, generation: Long = messageLoadGeneration) {
        displayMessagesJob?.cancel()
        val convertReactions = Prefs.get().convertReactions
        shownWithConvertReactions = convertReactions
        displayMessagesJob = lifecycleScope.launch {
            val items = withContext(Dispatchers.Default) {
                ThreadItem.fromMessages(messages, convertReactions)
            }
            if (generation != messageLoadGeneration) return@launch
            threadAdapter.submitList(items) {
                val jump = pendingJumpMessage
                if (jump != null) {
                    val jumpPosition = messageItemPosition(items, jump)
                    if (jumpPosition >= 0) {
                        pendingJumpMessage = null
                        scrollToBottomAfterSend = false
                        hasInitializedList = true
                        binding.rvMessages.focusItem(jumpPosition, force = true)
                        return@submitList
                    }
                    if (!fromCache && hasMoreHistory && !jumpLoading) {
                        loadOlderUntilJump(jump)
                    }
                    return@submitList
                }
                // Scroll to bottom on initial load so the latest message is visible.
                // After sending, the compose field keeps focus and the just-sent
                // bubble would be appended below the viewport — scroll it into view.
                val shouldScroll = !hasInitializedList || scrollToBottomAfterSend
                if (shouldScroll && threadAdapter.itemCount > 0) {
                    binding.rvMessages.scrollToPosition(threadAdapter.itemCount - 1)
                    binding.rvMessages.post {
                        binding.rvMessages.scrollToPosition(threadAdapter.itemCount - 1)
                    }
                    if (!fromCache) {
                        scrollToBottomAfterSend = false
                    }
                }
                val key = focusedMessageKey
                if (!shouldScroll && key != null && binding.rvMessages.hasFocus()) {
                    val focusedPosition = items.indexOfFirst { item ->
                        val message = when (item) {
                            is ThreadItem.SentMessage -> item.message
                            is ThreadItem.ReceivedMessage -> item.message
                            is ThreadItem.SendingMessage -> item.message
                            else -> null
                        }
                        message?.let {
                            it.id == key.id && it.isMms == key.isMms && it.isIncoming == key.isIncoming
                        } == true
                    }
                    if (focusedPosition >= 0) binding.rvMessages.focusItem(focusedPosition)
                }
                if (!hasInitializedList && !fromCache) {
                    hasInitializedList = true
                }
            }
        }
    }

    private fun messageItemPosition(items: List<ThreadItem>, jump: MessageJump): Int =
        items.indexOfFirst { item ->
            val message = when (item) {
                is ThreadItem.SentMessage -> item.message
                is ThreadItem.ReceivedMessage -> item.message
                is ThreadItem.SendingMessage -> item.message
                else -> null
            }
            message != null && message.id == jump.id && message.isMms == jump.isMms
        }

    /** Loads older history pages until [jump] is available, then focuses it. */
    private fun loadOlderUntilJump(jump: MessageJump) {
        if (jumpLoading || loadMessagesJob?.isActive == true) return
        if (!hasMoreHistory) {
            pendingJumpMessage = null
            android.widget.Toast.makeText(this, R.string.message_not_found, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        historyLoadJob?.cancel()
        historyLoading = false
        jumpLoading = true
        val requestId = ++jumpGeneration
        val generation = messageLoadGeneration
        historyJumpJob = lifecycleScope.launch {
            var loaded = MessageCache.get(threadId).orEmpty()
            var found = loaded.any { it.id == jump.id && it.isMms == jump.isMms }
            try {
                while (!found) {
                    val offset = providerLoadedCount
                    val page = withContext(Dispatchers.IO) {
                        getMessagesForThread(
                            threadId,
                            App.get().contactHelper,
                            limit = historyPageSize,
                            offset = offset
                        )
                    }
                    if (generation != messageLoadGeneration) return@launch
                    if (page.isEmpty()) {
                        hasMoreHistory = false
                        break
                    }
                    loaded = mergeMessagePage(loaded, page)
                    val newCount = loaded.count { !(it.isScheduled && it.type == Message.TYPE_QUEUED) }
                    providerLoadedCount = newCount
                    hasMoreHistory = page.size >= historyPageSize
                    found = loaded.any { it.id == jump.id && it.isMms == jump.isMms }
                    if (found || page.size < historyPageSize) break
                    if (newCount <= offset) break
                }
                if (generation != messageLoadGeneration) return@launch
                if (found) {
                    MessageCache.put(threadId, loaded)
                    displayMessages(loaded, fromCache = true, generation = generation)
                } else {
                    pendingJumpMessage = null
                    android.widget.Toast.makeText(
                        this@ThreadActivity,
                        R.string.message_not_found,
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            } finally {
                if (requestId == jumpGeneration) jumpLoading = false
            }
        }.also { job ->
            job.invokeOnCompletion {
                if (requestId == jumpGeneration) jumpLoading = false
            }
        }
    }

    private fun requestJumpToMessage(messageId: Long, isMms: Boolean) {
        if (messageId <= 0L) return
        val jump = MessageJump(messageId, isMms)
        val position = messageItemPosition(threadAdapter.currentList, jump)
        if (position >= 0) {
            binding.rvMessages.focusItem(position, force = true)
            return
        }
        historyJumpJob?.cancel()
        historyJumpJob = null
        jumpGeneration++
        jumpLoading = false
        pendingJumpMessage = jump
        val cached = MessageCache.get(threadId).orEmpty()
        when {
            cached.any { it.id == messageId && it.isMms == isMms } && threadAdapter.currentList.isNotEmpty() ->
                displayMessages(cached, fromCache = true)
            loadMessagesJob?.isActive == true -> Unit
            hasMoreHistory -> loadOlderUntilJump(jump)
            else -> loadMessages()
        }
    }

    private fun showThreadSearchDialog() {
        val padding = (20 * resources.displayMetrics.density).toInt()
        val input = com.dpad.messaging.views.DpadComposeEditText(this).apply {
            hint = getString(R.string.search_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSingleLine = true
            setTextColor(getColor(R.color.colorOnBackground))
            setHintTextColor(getColor(R.color.composeHint))
            setPadding(padding, padding, padding, padding)
        }
        val container = android.widget.FrameLayout(this).apply {
            setPadding(padding, padding / 2, padding, 0)
            addView(
                input,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.search)
            .setView(container)
            .setPositiveButton(R.string.search, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        fun runSearch() {
            if (!dialog.isShowing) return
            val query = input.text?.toString().orEmpty().trim()
            if (query.length < 2) return
            dialog.dismiss()
            searchThread(query)
        }
        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                runSearch(); true
            } else false
        }
        input.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                runSearch(); true
            } else false
        }
        dialog.setOnShowListener {
            input.requestFocus()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { runSearch() }
        }
        dialog.show()
    }

    private fun searchThread(query: String) {
        threadSearchJob?.cancel()
        threadSearchJob = lifecycleScope.launch {
            val matches = withContext(Dispatchers.IO) {
                runCatching { searchThreadMessages(threadId, query) }.getOrDefault(emptyList())
            }
            if (!isActive) return@launch
            if (matches.isEmpty()) {
                AlertDialog.Builder(this@ThreadActivity)
                    .setTitle(R.string.search)
                    .setMessage(R.string.no_matching_messages)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                return@launch
            }
            val labels = matches.map { match ->
                val date = if (match.date > 0L) {
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                        .format(java.util.Date(match.date))
                } else ""
                val snippet = match.snippet.replace(Regex("\\s+"), " ").trim().take(80)
                if (date.isBlank()) snippet else "$snippet — $date"
            }.toTypedArray()
            AlertDialog.Builder(this@ThreadActivity)
                .setTitle(R.string.search)
                .setItems(labels) { _, which ->
                    matches.getOrNull(which)?.let { requestJumpToMessage(it.messageId, it.isMms) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun extractThreadExtras(intent: Intent?) {
        threadId = intent?.getLongExtra(EXTRA_THREAD_ID, -1L) ?: -1L
        threadTitle = intent?.getStringExtra(EXTRA_THREAD_TITLE) ?: ""
        phoneNumber = intent?.getStringExtra(EXTRA_PHONE_NUMBER) ?: ""
        participants = intent?.getStringExtra(EXTRA_PARTICIPANTS)
            ?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }
            ?: listOf(phoneNumber).filter { it.isNotBlank() }
        val focusId = intent?.getLongExtra(EXTRA_FOCUS_MESSAGE_ID, -1L) ?: -1L
        if (focusId > 0L) {
            pendingJumpMessage = MessageJump(
                focusId,
                intent?.getBooleanExtra(EXTRA_FOCUS_MESSAGE_IS_MMS, false) ?: false
            )
            intent?.removeExtra(EXTRA_FOCUS_MESSAGE_ID)
            intent?.removeExtra(EXTRA_FOCUS_MESSAGE_IS_MMS)
        }
    }

    private fun handleRetryIntent(intent: Intent?) {
        val messageId = intent?.getLongExtra(EXTRA_RETRY_MESSAGE_ID, -1L) ?: -1L
        if (messageId <= 0L) return

        AppCoroutineScopes.io.launch {
            val message = App.get().database.messagesDao().getMessage(messageId) ?: return@launch
            withContext(Dispatchers.Main) {
                retryMessage(message)
                intent?.removeExtra(EXTRA_RETRY_MESSAGE_ID)
                NotificationHelper.cancelFailureNotification(this@ThreadActivity, messageId)
            }
        }
    }

    private fun handleCallAction() {
        val candidates = (participants + phoneNumber)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        when {
            candidates.isEmpty() -> return
            candidates.size == 1 -> startDialIntent(candidates.first())
            else -> showCallContactChooser(candidates)
        }
    }

    private fun showCallContactChooser(numbers: List<String>) {
        val labels = numbers.map { number ->
            val display = App.get().contactHelper.getDisplayName(number)
            if (display.equals(number, ignoreCase = true)) number else "$display ($number)"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(R.string.call)
            .setItems(labels) { _, which ->
                numbers.getOrNull(which)?.let { startDialIntent(it) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startDialIntent(number: String) {
        startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")))
    }

    private fun markThreadRead() {
        if (threadId <= 0L || markThreadReadJob?.isActive == true) return

        // Preserve resolved contact names in the inbox cache. Provider observers
        // still refresh snippets and ordering when messages change.
        ConversationCache.markThreadRead(threadId)
        markThreadReadJob = lifecycleScope.launch(Dispatchers.IO) {
            App.get().database.messagesDao().markThreadRead(threadId)
            App.get().database.conversationsDao().markAsRead(threadId)
            markThreadAsReadInTelephony(threadId)
            NotificationHelper.cancelNotification(
                this@ThreadActivity,
                NotificationHelper.threadNotificationId(threadId)
            )
            EventBus.getDefault().post(RefreshConversations())
        }
    }

    private fun saveDraft() {
        val body = binding.etMessage.text?.toString() ?: ""
        val attachments = pendingAttachmentUris.toList()
        val attachmentUrisJson = JSONArray(attachments.map { it.toString() }).toString()
        val targetThreadId = threadId
        val targetSubscriptionId = selectedSubId
        // Application scope: finishing/rotating must not cancel the only save.
        AppCoroutineScopes.io.launch {
            val dao = App.get().database.draftsDao()
            if (body.isBlank() && attachments.isEmpty()) {
                dao.deleteDraft(targetThreadId)
            } else {
                dao.insertDraft(
                    com.dpad.messaging.models.Draft(
                        threadId = targetThreadId,
                        body = body,
                        attachmentUrisJson = attachmentUrisJson,
                        subscriptionId = targetSubscriptionId
                    )
                )
            }
        }
    }

    // ─── Send ────────────────────────────────────────────────────────────────

    private fun sendMessage() {
        if (isRecordingVoiceMessage) {
            android.widget.Toast.makeText(this, R.string.voice_record_stop, android.widget.Toast.LENGTH_SHORT).show()
            updateSendButtonState()
            return
        }

        // Disable send button to prevent double-tap
        binding.btnSend.isEnabled = false

        var body       = binding.etMessage.text?.toString()?.trim() ?: ""
        val attachment = pendingAttachmentUri
        val voiceAttachmentFileForSend = pendingVoiceAttachmentFile
        val scheduledAtMillis = pendingScheduledAtMillis
        val attachments = LinkedHashSet<Uri>().apply {
            addAll(pendingAttachmentUris)
            if (attachment != null) add(attachment)
        }.toList()

        val oversizedAttachment = attachments.firstOrNull {
            !AttachmentPolicy.isWithinMmsLimit(this, it)
        }
        if (oversizedAttachment != null) {
            val mimeType = AttachmentPolicy.resolveMimeType(this, oversizedAttachment)
            val res = if (mimeType.startsWith("audio/")) {
                R.string.voice_recording_too_large
            } else {
                R.string.attachment_too_large_generic
            }
            android.widget.Toast.makeText(this, res, android.widget.Toast.LENGTH_SHORT).show()
            updateSendButtonState()
            return
        }

        // Collect numbers from chips and append to message
        val chipNumbers = mutableListOf<String>()
        for (i in 0 until binding.chipsContainer.childCount) {
            val chipButton = binding.chipsContainer.getChildAt(i) as? android.widget.Button
            chipButton?.text?.toString()?.let { chipNumbers.add(it) }
        }
        if (chipNumbers.isNotEmpty()) {
            body = if (body.isNotBlank()) {
                "$body ${chipNumbers.joinToString(" ")}"
            } else {
                chipNumbers.joinToString(" ")
            }
        }

        if (body.isBlank() && attachments.isEmpty()) {
            updateSendButtonState()
            return
        }
        if (phoneNumber.isBlank() && participants.isEmpty()) {
            updateSendButtonState()
            return
        }

        // ── MDM outgoing filter ───────────────────────────────────────────────
        // Check phoneNumber (1-on-1) AND participants (group), so direct messages
        // aren't bypassed. Run synchronously before clearing the UI.
        val recipientsToCheck = buildList {
            if (phoneNumber.isNotBlank()) add(phoneNumber)
            addAll(participants)
        }.distinct()
        val blockedRecipients = recipientsToCheck.filter { recipient ->
            !SmsWhitelistManager.check(this, recipient).allowed
        }
        if (blockedRecipients.isNotEmpty()) {
            Log.i("DPAD_MSG", "ThreadActivity: outgoing message blocked — recipients not permitted: $blockedRecipients")
            android.widget.Toast.makeText(
                this,
                getString(R.string.message_blocked_by_policy),
                android.widget.Toast.LENGTH_LONG
            ).show()
            updateSendButtonState()
            return
        }
        // ─────────────────────────────────────────────────────────────────────

        if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.sendMessage() body='${body.take(20)}' attachments=${attachments.size} participants=$participants isGroup=${participants.size > 1}")

        // Clear UI only after the filter has passed
        binding.etMessage.text?.clear()
        binding.chipsContainer.removeAllViews()
        binding.chipsContainerScroll.visibility = View.GONE
        clearAttachment(deleteTempFiles = false)
        pendingScheduledAtMillis = null
        updateScheduledUi()
        binding.etMessage.requestFocus()

        // Application scope: leaving the thread must not cancel a send the
        // user already confirmed.
        AppCoroutineScopes.io.launch {
            try {
            val hasAttachment = attachments.isNotEmpty()
            val mode = SendingRouter.decideSendingMode(
                hasAttachment = hasAttachment,
                recipientCount = participants.size,
                sendGroupMessageMms = Prefs.get().sendGroupMessageMms
            )
            
            when (mode) {
                SendingMode.MMS_GROUP -> {
                    if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.sendMessage() routing: MMS_GROUP")
                    if (scheduledAtMillis != null) {
                        MessageSenders.scheduleMms(
                            context = this@ThreadActivity,
                            recipients = participants,
                            body = body,
                            attachmentUris = attachments,
                            threadId = threadId,
                            scheduledDate = scheduledAtMillis,
                            subscriptionId = selectedSubId
                        )
                    } else {
                        val dispatchStarted = MessageSenders.unified.sendMms(
                            context        = this@ThreadActivity,
                            recipients     = participants,
                            body           = body,
                            attachmentUri  = attachment,
                            attachmentUris = attachments,
                            threadId       = threadId,
                            subscriptionId = selectedSubId
                        )
                        if (!dispatchStarted) showSendNotStartedFeedback()
                    }
                }
                SendingMode.MMS_SINGLE -> {
                    if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.sendMessage() routing: MMS_SINGLE")
                    if (scheduledAtMillis != null) {
                        MessageSenders.scheduleMms(
                            context = this@ThreadActivity,
                            recipients = listOf(phoneNumber),
                            body = body,
                            attachmentUris = attachments,
                            threadId = threadId,
                            scheduledDate = scheduledAtMillis,
                            subscriptionId = selectedSubId
                        )
                    } else {
                        val dispatchStarted = MessageSenders.unified.sendMms(
                            context        = this@ThreadActivity,
                            recipients     = listOf(phoneNumber),
                            body           = body,
                            attachmentUri  = attachment,
                            attachmentUris = attachments,
                            threadId       = threadId,
                            subscriptionId = selectedSubId
                        )
                        if (!dispatchStarted) showSendNotStartedFeedback()
                    }
                }
                SendingMode.SMS_FANOUT_GROUP -> {
                    if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.sendMessage() routing: SMS_FANOUT_GROUP to ${participants.size} recipients")
                    if (scheduledAtMillis != null) {
                        participants.forEach { recipient ->
                            val recipientThreadId = runCatching {
                                Telephony.Threads.getOrCreateThreadId(this@ThreadActivity, recipient)
                            }.getOrDefault(threadId)
                            MessageSenders.scheduleSms(
                                context = this@ThreadActivity,
                                phoneNumber = recipient,
                                body = body,
                                threadId = recipientThreadId,
                                scheduledDate = scheduledAtMillis,
                                subscriptionId = selectedSubId
                            )
                        }
                    } else {
                        MessageSenders.unified.sendGroupSmsFanout(
                            context = this@ThreadActivity,
                            recipients = participants,
                            body = body,
                            fallbackThreadId = threadId,
                            subscriptionId = selectedSubId
                        )
                    }
                }
                SendingMode.SMS_SINGLE -> {
                    if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.sendMessage() routing: SMS_SINGLE")
                    if (scheduledAtMillis != null) {
                        MessageSenders.scheduleSms(
                            context = this@ThreadActivity,
                            phoneNumber = phoneNumber,
                            body = body,
                            threadId = threadId,
                            scheduledDate = scheduledAtMillis,
                            subscriptionId = selectedSubId
                        )
                    } else {
                        val dispatchStarted = MessageSenders.unified.sendSms(
                            context        = this@ThreadActivity,
                            phoneNumber    = phoneNumber,
                            body           = body,
                            threadId       = threadId,
                            subscriptionId = selectedSubId
                        )
                        if (!dispatchStarted) showSendNotStartedFeedback()
                    }
                }
            }
            if (scheduledAtMillis == null) {
                deleteCameraTempFiles(attachments)
                runCatching { voiceAttachmentFileForSend?.delete() }
            }
            scrollToBottomAfterSend = true
            withContext(Dispatchers.Main) {
                MessageCache.invalidate(threadId)
                loadMessages()
                dumberUi?.refreshPending(prompt = true)
            }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (binding.etMessage.text.isNullOrEmpty()) binding.etMessage.setText(body)
                    else binding.etMessage.append("\n" + body)
                    if (pendingAttachmentUris.isEmpty() && attachments.isNotEmpty()) {
                        pendingAttachmentUris.addAll(attachments)
                        pendingAttachmentUri = attachments.first()
                        showAttachmentPreview(attachments.first(), requestFocus = false)
                    }
                    if (scheduledAtMillis != null) {
                        pendingScheduledAtMillis = scheduledAtMillis
                        updateScheduledUi()
                    }
                    android.widget.Toast.makeText(this@ThreadActivity, e.message ?: "Unable to send", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * Incoming MMS rows can exist before their parts have downloaded. A plain tap
     * on such a bubble starts the deferred download instead of doing nothing.
     */
    private fun handleMessageClick(message: Message, bodyOverflowed: Boolean) {
        if (message.type == Message.TYPE_FAILED && !message.isIncoming) {
            retryMessage(message)
            return
        }
        val attachments = if (message.isMms) {
            runCatching { MmsAttachmentJson.decode(message.attachmentsJson) }
                .getOrDefault(emptyList())
        } else {
            emptyList()
        }
        if (message.isMms) {
            val image = attachments.firstOrNull {
                it.mimeType.startsWith("image/") || it.mimeType.isBlank()
            }
            if (image != null) {
                openImageAttachment(image)
                return
            }
        }
        val hasReadableBody = message.body.isNotBlank() && message.body != "MMS"
        if (!message.isMms || !message.isIncoming) {
            if (bodyOverflowed && message.body.isNotBlank()) showFullMessage(message.body)
            return
        }
        if (attachments.isNotEmpty() || hasReadableBody) {
            if (bodyOverflowed && message.body.isNotBlank()) showFullMessage(message.body)
            return
        }

        // The row may have been queried before its parts were persisted. Recheck
        // once before treating it as empty.
        MmsPartCache.remove(message.id)
        val providerHasContent =
            runCatching { MmsHelper.getMmsAttachments(this, message.id).isNotEmpty() }.getOrDefault(false) ||
                runCatching { MmsHelper.getMmsTextBody(this, message.id).isNotBlank() }.getOrDefault(false)
        if (providerHasContent) {
            MessageCache.invalidate(threadId)
            loadMessages()
            return
        }

        if (MmsDownloadPolicy.downloadPending(this, message.id, selectedSubId)) {
            android.widget.Toast.makeText(
                this, R.string.mms_download_started, android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }

        // Only delete when the parts query succeeded and found nothing. A failed
        // query must not remove a real MMS.
        if (MmsHelper.hasMmsParts(this, message.id) != false) {
            android.widget.Toast.makeText(
                this, R.string.mms_download_unavailable, android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }
        runCatching { contentResolver.delete(Uri.parse("content://mms/${message.id}"), null, null) }
        MessageCache.invalidate(threadId)
        loadMessages()
        android.widget.Toast.makeText(
            this, R.string.mms_empty_hidden, android.widget.Toast.LENGTH_SHORT
        ).show()
    }

    private fun openImageAttachment(attachment: MmsAttachment) {
        startActivity(
            Intent(this, ImageViewerActivity::class.java)
                .putExtra(ImageViewerActivity.EXTRA_IMAGE_URI, attachment.uri)
                .putExtra(ImageViewerActivity.EXTRA_MIME_TYPE, attachment.mimeType)
                .putExtra(ImageViewerActivity.EXTRA_FILE_NAME, attachment.fileName)
        )
    }

    private suspend fun showSendNotStartedFeedback() {
        withContext(Dispatchers.Main) {
            android.widget.Toast.makeText(
                this@ThreadActivity,
                R.string.error_sending_message,
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    // ─── Context menus ──────────────────────────────────────────────────────

    private fun showMessageContextMenu(message: Message) {
        val attachments = if (message.isMms) {
            MmsAttachmentJson.decode(message.attachmentsJson)
        } else {
            emptyList()
        }
        val deleteLabel = getString(
            if (Prefs.get().recycleBinEnabled) R.string.move_to_recycle_bin else R.string.delete
        )
        val reactions = reactionsFor(message)
        val myReaction = reactions.firstOrNull { it.isMine }
        val canReact = message.isIncoming && (message.body.isNotBlank() || attachments.isNotEmpty())
        val options = buildList {
            if (canReact) {
                add(getString(R.string.react))
                if (myReaction != null) add(getString(R.string.remove_reaction))
            }
            if (reactions.isNotEmpty()) add(getString(R.string.view_reactions))
            if (message.body.isNotBlank()) add(getString(R.string.view_full_message))
            add(getString(R.string.copy_text))
            if (attachments.isNotEmpty()) {
                add(getString(R.string.save_attachments))
                add(getString(R.string.share_attachment))
                add(getString(R.string.open_attachment))
            }
            if (!message.isIncoming) {
                if (message.isScheduled && message.type == Message.TYPE_QUEUED) {
                    add(getString(R.string.cancel_scheduled_message))
                }
                if (message.type == Message.TYPE_FAILED) add(getString(R.string.retry_send))
            }
            add(getString(R.string.forward))
            add(deleteLabel)
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setItems(options) { _, which ->
                when (options[which]) {
                    getString(R.string.react) -> showReactionPicker(message, attachments)
                    getString(R.string.remove_reaction) -> myReaction?.let {
                        sendReaction(message, attachments, it.emoji, remove = true)
                    }
                    getString(R.string.view_reactions) -> showReactions(reactions)
                    getString(R.string.view_full_message) -> showFullMessage(message.body)
                    getString(R.string.copy_text) -> copyMessageText(message.body)
                    getString(R.string.save_attachments) -> saveMmsAttachments(attachments)
                    getString(R.string.share_attachment) -> chooseAttachment(attachments, ::shareAttachment)
                    getString(R.string.open_attachment) -> chooseAttachment(attachments, ::openAttachment)
                    getString(R.string.cancel_scheduled_message) -> cancelScheduledMessage(message)
                    getString(R.string.retry_send) -> retryMessage(message)
                    getString(R.string.forward) -> forwardMessage(message)
                    deleteLabel -> deleteMessage(message)
                }
            }
            .create()
            .show()
    }

    /** Emoji list for reacting to [message]; a plain list so it works with the D-pad. */
    private fun showReactionPicker(message: Message, attachments: List<MmsAttachment>) {
        val emoji = ReactionParser.PICKER_EMOJI.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.react)
            .setItems(emoji) { _, which -> sendReaction(message, attachments, emoji[which], remove = false) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Sends a reaction as a normal text ("👍 to “…”"), the same fallback Google
     * Messages uses over SMS/MMS, through the thread's usual sending route.
     */
    private fun sendReaction(
        message: Message,
        attachments: List<MmsAttachment>,
        emoji: String,
        remove: Boolean
    ) {
        val body = ReactionParser.compose(
            emoji = emoji,
            targetBody = message.body,
            mimeType = attachments.firstOrNull()?.mimeType.orEmpty(),
            remove = remove
        )
        if (phoneNumber.isBlank() && participants.isEmpty()) return
        val recipients = buildList {
            if (phoneNumber.isNotBlank()) add(phoneNumber)
            addAll(participants)
        }.distinct()
        if (recipients.any { !SmsWhitelistManager.check(this, it).allowed }) {
            android.widget.Toast.makeText(
                this, getString(R.string.message_blocked_by_policy), android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val mode = SendingRouter.decideSendingMode(
                    hasAttachment = false,
                    recipientCount = participants.size,
                    sendGroupMessageMms = Prefs.get().sendGroupMessageMms
                )
                val started = when (mode) {
                    SendingMode.MMS_GROUP -> MessageSenders.unified.sendMms(
                        context = this@ThreadActivity,
                        recipients = participants,
                        body = body,
                        attachmentUri = null,
                        attachmentUris = emptyList(),
                        threadId = threadId,
                        subscriptionId = selectedSubId
                    )
                    SendingMode.MMS_SINGLE -> MessageSenders.unified.sendMms(
                        context = this@ThreadActivity,
                        recipients = listOf(phoneNumber),
                        body = body,
                        attachmentUri = null,
                        attachmentUris = emptyList(),
                        threadId = threadId,
                        subscriptionId = selectedSubId
                    )
                    SendingMode.SMS_FANOUT_GROUP -> {
                        MessageSenders.unified.sendGroupSmsFanout(
                            context = this@ThreadActivity,
                            recipients = participants,
                            body = body,
                            fallbackThreadId = threadId,
                            subscriptionId = selectedSubId
                        )
                        true
                    }
                    SendingMode.SMS_SINGLE -> MessageSenders.unified.sendSms(
                        context = this@ThreadActivity,
                        phoneNumber = phoneNumber,
                        body = body,
                        threadId = threadId,
                        subscriptionId = selectedSubId
                    )
                }
                if (!started) showSendNotStartedFeedback()
                withContext(Dispatchers.Main) { loadMessages() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("DPAD_MSG", "ThreadActivity: could not send reaction", e)
                showSendNotStartedFeedback()
            }
        }
    }

    /** Shows the complete text of a message that is taller than its bubble. */
    private fun showFullMessage(body: String) {
        val padding = (16 * resources.displayMetrics.density).toInt()
        val text = TextView(this).apply {
            text = body
            setTextColor(getColor(R.color.text_primary))
            setTextSize(
                android.util.TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.text_size_normal)
            )
            setPadding(padding, padding, padding, padding)
            movementMethod = ScrollingMovementMethod.getInstance()
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val scroll = ScrollView(this).apply { addView(text) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.view_full_message)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnShowListener { text.requestFocus() }
        dialog.show()
    }

    /** Reactions currently shown on [message]'s bubble. */
    private fun reactionsFor(message: Message): List<MessageReaction> {
        for (item in threadAdapter.currentList) {
            val (candidate, reactions) = when (item) {
                is ThreadItem.SentMessage -> item.message to item.reactions
                is ThreadItem.ReceivedMessage -> item.message to item.reactions
                else -> continue
            }
            if (candidate.id == message.id && candidate.isMms == message.isMms) return reactions
        }
        return emptyList()
    }

    /** Lists who reacted with what; the list is navigable with the D-pad. */
    private fun showReactions(reactions: List<MessageReaction>) {
        val labels = reactions.map { ThreadAdapter.reactionLabel(this, it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.reactions_title)
            .setItems(labels, null)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showAttachmentContextMenu(attachment: MmsAttachment) {
        val options = arrayOf(
            getString(R.string.save_attachments),
            getString(R.string.share_attachment),
            getString(R.string.open_attachment)
        )
        AlertDialog.Builder(this)
            .setTitle(attachment.fileName.ifBlank { attachment.mimeType.ifBlank { getString(R.string.attach) } })
            .setItems(options) { _, which ->
                when (options[which]) {
                    getString(R.string.save_attachments) -> saveMmsAttachments(listOf(attachment))
                    getString(R.string.share_attachment) -> shareAttachment(attachment)
                    getString(R.string.open_attachment) -> openAttachment(attachment)
                }
            }
            .show()
    }

    private fun chooseAttachment(
        attachments: List<MmsAttachment>,
        action: (MmsAttachment) -> Unit
    ) {
        if (attachments.isEmpty()) return
        if (attachments.size == 1) {
            action(attachments.single())
            return
        }
        val labels = attachments.mapIndexed { index, attachment ->
            attachment.fileName.ifBlank { "${attachment.mimeType} #${index + 1}" }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_attachment_app)
            .setItems(labels) { _, which -> action(attachments[which]) }
            .show()
    }

    private fun saveMmsAttachments(attachments: List<MmsAttachment>) {
        if (attachments.isEmpty()) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingMmsSaveAttachments = attachments
            requestPermissionsForAction(
                PendingPermissionAction.SAVE_MMS_ATTACHMENTS,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            )
            return
        }
        saveMmsAttachmentsNow(attachments)
    }

    private fun saveMmsAttachmentsNow(attachments: List<MmsAttachment>) {
        pendingMmsSaveAttachments = emptyList()
        lifecycleScope.launch(Dispatchers.IO) {
            val saved = attachments.count { MmsAttachmentSaver.save(this@ThreadActivity, it) }
            withContext(Dispatchers.Main) {
                if (saved > 0) {
                    android.widget.Toast.makeText(
                        this@ThreadActivity,
                        getString(R.string.attachments_saved_count, saved),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                } else {
                    android.widget.Toast.makeText(
                        this@ThreadActivity,
                        R.string.attachments_save_failed,
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun shareAttachment(attachment: MmsAttachment) {
        val uri = MmsAttachmentShare.createUri(this, attachment)
        if (uri == null) {
            android.widget.Toast.makeText(this, R.string.attachment_share_unavailable, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = attachment.mimeType.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(attachment.fileName, uri)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.choose_attachment_app)))
    }

    private fun openAttachment(attachment: MmsAttachment) {
        val uri = MmsAttachmentShare.createUri(this, attachment)
        if (uri == null) {
            android.widget.Toast.makeText(this, R.string.attachment_open_unavailable, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, attachment.mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            android.widget.Toast.makeText(this, R.string.attachment_open_unavailable, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyMessageText(body: String) {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("message", body))
        android.widget.Toast.makeText(this, R.string.message_copied, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun forwardMessage(message: Message) {
        val intent = Intent(this, NewConversationActivity::class.java).apply {
            putExtra(NewConversationActivity.EXTRA_PREFILL_BODY, message.body)
        }
        startActivity(intent)
    }

    private fun deleteMessage(message: Message) {
        lifecycleScope.launch(Dispatchers.IO) {
            if (message.isScheduled && message.type == Message.TYPE_QUEUED) {
                ScheduledMessageScheduler.cancelMessage(this@ThreadActivity, message.id)
                App.get().database.messagesDao().deleteMessage(message.id)
                EventBus.getDefault().post(RefreshMessages(threadId))
                EventBus.getDefault().post(com.dpad.messaging.events.RefreshConversations())
                withContext(Dispatchers.Main) { loadMessages() }
                return@launch
            }

            if (Prefs.get().recycleBinEnabled) {
                val entryId = if (message.isMms) {
                    RecycleBinMessage.mmsEntryId(message.id)
                } else {
                    RecycleBinMessage.smsEntryId(message.id)
                }
                App.get().database.messagesDao().insertRecycleBinMessage(
                    RecycleBinMessage(
                        id = entryId,
                        providerId = message.id,
                        threadId = threadId,
                        isMms = message.isMms,
                        messageType = message.type,
                        wasRead = message.read,
                        participantsJson = JSONArray(participants).toString(),
                        address = message.address,
                        senderName = message.senderName,
                        body = message.body,
                        date = message.date,
                        subscriptionId = message.subscriptionId,
                        status = message.status,
                        isEncrypted = message.isEncrypted
                    )
                )
                val uri = if (message.isMms) Uri.parse("content://mms/${message.id}")
                    else ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, message.id)
                if (message.isMms) {
                    // Retain MMS rows and their provider-owned parts so restore
                    // can bring back the original attachments without copying.
                    runCatching {
                        contentResolver.update(
                            uri,
                            android.content.ContentValues().apply {
                                put("read", 1)
                                put("seen", 1)
                            },
                            null,
                            null
                        )
                    }
                } else {
                    // SMS content is fully snapshotted in Room, so removing the
                    // provider row also updates the conversation preview/date.
                    runCatching { contentResolver.delete(uri, null, null) }
                }
            } else {
                val uri = if (message.isMms) Uri.parse("content://mms/${message.id}")
                    else ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, message.id)
                runCatching { contentResolver.delete(uri, null, null) }
            }
            MessageCache.invalidate(threadId)
            ConversationCache.invalidate()
            EventBus.getDefault().post(RefreshConversations())
            withContext(Dispatchers.Main) { loadMessages() }
        }
    }

    private fun cancelScheduledMessage(message: Message) {
        lifecycleScope.launch(Dispatchers.IO) {
            ScheduledMessageScheduler.cancelMessage(this@ThreadActivity, message.id)
            revokeAttachmentPermissions(message.attachmentsJson)
            App.get().database.messagesDao().deleteMessage(message.id)
            EventBus.getDefault().post(RefreshMessages(threadId))
            EventBus.getDefault().post(com.dpad.messaging.events.RefreshConversations())
            withContext(Dispatchers.Main) {
                android.widget.Toast.makeText(
                    this@ThreadActivity,
                    R.string.scheduled_message_canceled,
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                loadMessages()
            }
        }
    }

    private fun revokeAttachmentPermissions(raw: String) {
        MmsAttachmentJson.decode(raw).forEach { attachment ->
            runCatching {
                contentResolver.releasePersistableUriPermission(
                    attachment.contentUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
    }

    /**
     * Retry a failed message. Sends the new OUTBOX row first, then deletes the
     * old FAILED row — never leaving the message invisible if re-send fails.
     */
    private fun retryMessage(message: Message) {
        // ── MDM outgoing filter (same check as sendMessage()) ────────────────
        val recipientsToCheck = buildList {
            if (phoneNumber.isNotBlank()) add(phoneNumber)
            addAll(participants)
        }.distinct()
        val blockedRecipients = recipientsToCheck.filter { recipient ->
            !SmsWhitelistManager.check(this, recipient).allowed
        }
        if (blockedRecipients.isNotEmpty()) {
            Log.i("DPAD_MSG", "ThreadActivity.retryMessage: blocked — recipients not permitted: $blockedRecipients")
            android.widget.Toast.makeText(this, R.string.message_blocked_by_policy, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        // ─────────────────────────────────────────────────────────────────────

        AppCoroutineScopes.io.launch {
            if (message.isMms) {
                // ── MMS retry: re-send via MmsSender to all thread recipients ──
                val recipients = parseJsonArray(message.participantsJson)
                    .filter { it.isNotBlank() }
                    .ifEmpty { participants.ifEmpty { listOf(phoneNumber) } }
                if (recipients.isEmpty()) return@launch

                val attachmentUris = MmsAttachmentJson.decode(message.attachmentsJson)
                    .map { it.contentUri }

                val dispatchStarted = MessageSenders.unified.sendMms(
                    context        = this@ThreadActivity,
                    recipients     = recipients,
                    body           = message.body,
                    attachmentUri  = attachmentUris.firstOrNull(),
                    attachmentUris = attachmentUris,
                    threadId       = threadId,
                    subscriptionId = message.subscriptionId
                )
                if (!dispatchStarted) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(
                            this@ThreadActivity,
                            R.string.error_sending_message,
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }
                // Only now delete the stale FAILED MMS row (new one already in provider)
                try {
                    contentResolver.delete(
                        Uri.parse("content://mms/${message.id}"),
                        null, null
                    )
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            } else {
                val recipients = parseJsonArray(message.participantsJson)
                    .filter { it.isNotBlank() }
                    .ifEmpty { participants.ifEmpty { listOf(phoneNumber) } }
                    .distinct()
                if (recipients.isEmpty()) return@launch
                // Re-send first — creates a fresh OUTBOX row in the CP
                val dispatchStarted = if (recipients.size > 1) {
                    MessageSenders.unified.sendGroupSmsFanout(
                        context = this@ThreadActivity,
                        recipients = recipients,
                        body = message.body,
                        fallbackThreadId = threadId,
                        subscriptionId = message.subscriptionId
                    )
                    true
                } else {
                    MessageSenders.unified.sendSms(
                        context        = this@ThreadActivity,
                        phoneNumber    = recipients.first(),
                        body           = message.body,
                        threadId       = threadId,
                        subscriptionId = message.subscriptionId
                    )
                }
                if (!dispatchStarted) {
                    withContext(Dispatchers.Main) {
                        android.widget.Toast.makeText(
                            this@ThreadActivity,
                            R.string.error_sending_message,
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }
                // Only now delete the stale FAILED row (new one already in provider)
                try {
                    contentResolver.delete(
                        ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, message.id),
                        null, null
                    )
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            scrollToBottomAfterSend = true
            withContext(Dispatchers.Main) { loadMessages() }
        }
    }

    private fun parseJsonArray(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        if (!raw.trim().startsWith("[")) return listOf(raw).filter { it.isNotBlank() }
        return runCatching {
            val arr = org.json.JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optString(i)?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        }.getOrDefault(emptyList())
    }

    // ─── SIM picker ──────────────────────────────────────────────────────────

    /**
     * Reads active SIM subscriptions. On single-SIM devices (or when permission is
     * absent) the SIM button stays hidden. On multi-SIM devices the button appears
     * and shows the currently-selected SIM slot label.
     */
    @SuppressLint("MissingPermission")
    private fun loadSimInfo() {
        val hasPermission = ContextCompat.checkSelfPermission(
            this, Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            // No permission — use default SMS subscription ID
            selectedSubId = getDefaultSmsSubscriptionId()
            return
        }

        val sm = getSystemService(SubscriptionManager::class.java) ?: return
        val subs = try { sm.activeSubscriptionInfoList } catch (_: Exception) { null }
        if (subs == null || subs.isEmpty()) {
            // No active subscriptions — use system default
            selectedSubId = getDefaultSmsSubscriptionId()
            return
        }

        if (subs.size < 2) {
            // Single-SIM — use that subscription's ID instead of -1
            selectedSubId = subs[0].subscriptionId
            if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.loadSimInfo() single-SIM, selectedSubId=$selectedSubId")
            return   // single-SIM: hide button
        }

        // Multi-SIM: show picker and default to first SIM
        simEntries = subs.mapIndexed { idx, info ->
            val label = info.displayName?.toString()?.ifBlank { null }
                ?: getString(R.string.sim_label, idx + 1)
            Pair(info.subscriptionId, label)
        }

        // Default to the first (lowest index) SIM
        selectedSubId = simEntries.first().first
        binding.btnSim.text = simEntries.first().second
        binding.btnSim.visibility = View.VISIBLE
        if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.loadSimInfo() multi-SIM count=${subs.size}, selectedSubId=$selectedSubId")
    }

    private fun getDefaultSmsSubscriptionId(): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                SubscriptionManager.getDefaultSmsSubscriptionId()
            } else {
                SmsManager.getDefaultSmsSubscriptionId()
            }
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) Log.w("DPAD_MSG", "Failed to get default SMS subscription ID", e)
            SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }
    }

    private fun showSimPicker() {
        if (simEntries.isEmpty()) return
        val labels = simEntries.map { it.second }.toTypedArray()
        val currentIdx = simEntries.indexOfFirst { it.first == selectedSubId }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.select_sim)
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                simTouched = true
                selectedSubId = simEntries[which].first
                dumberUi?.open()
                binding.btnSim.text = simEntries[which].second
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ─── EventBus ──────────────────────────────────────────────────────────

    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onRefreshMessages(event: RefreshMessages) {
        if (BuildConfig.DEBUG) Log.d("DPAD_MSG", "ThreadActivity.onRefreshMessages() event.threadId=${event.threadId} local threadId=$threadId match=${event.threadId == threadId}")
        if (event.threadId != threadId) return
        // Incoming messages delivered while this conversation is already open
        // are visible to the user, so keep the provider and notification state read.
        markThreadRead()
        dumberUi?.refreshPending(prompt = true)
        dumberUi?.render()
        // If the newest message is already visible (user is at the bottom, e.g.
        // awaiting a reply), scroll so the freshly-received message appears
        // instead of being left below the viewport.
        val layout = binding.rvMessages.layoutManager as? LinearLayoutManager
        if (layout != null && threadAdapter.itemCount > 0) {
            val lastVisible = layout.findLastVisibleItemPosition()
            if (lastVisible >= threadAdapter.itemCount - 1) {
                scrollToBottomAfterSend = true
            }
        }
        loadMessages()
    }

    // ─── Key handling ───────────────────────────────────────────────────────

    /** Notification/external launches can make this the task root; Back must reach the inbox. */
    private fun navigateBack() {
        val fromNotification = intent?.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false) == true
        if (fromNotification || isTaskRoot) {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
            )
        }
        finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isBackKey(keyCode)) {
            navigateBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        const val EXTRA_THREAD_ID    = "extra_thread_id"
        const val EXTRA_THREAD_TITLE = "extra_thread_title"
        const val EXTRA_PHONE_NUMBER = "extra_phone_number"
        const val EXTRA_RETRY_MESSAGE_ID = "extra_retry_message_id"
        const val EXTRA_FOCUS_MESSAGE_ID = "extra_focus_message_id"
        const val EXTRA_FOCUS_MESSAGE_IS_MMS = "extra_focus_message_is_mms"
        const val EXTRA_FROM_NOTIFICATION = "extra_from_notification"
        const val EXTRA_PREFILL_ATTACHMENT_URI = "extra_prefill_attachment_uri"
        const val EXTRA_PREFILL_ATTACHMENT_URIS = "extra_prefill_attachment_uris"
        /** Comma-separated participant numbers; present for group threads. */
        const val EXTRA_PARTICIPANTS = "extra_participants"
        private const val PROVIDER_REFRESH_DEBOUNCE_MS = 300L

        /** Fresh provider rows replace stale cached copies while older pages are retained. */
        internal fun mergeMessagePage(
            cached: List<Message>,
            fresh: List<Message>,
            dropStaleQueued: Boolean = false
        ): List<Message> {
            val merged = LinkedHashMap<Triple<Long, Boolean, Boolean>, Message>()
            cached.forEach { message ->
                // Local queued rows are authoritative only from the fresh
                // latest page; a cancelled scheduled message must not linger.
                if (dropStaleQueued && message.isScheduled && message.type == Message.TYPE_QUEUED) return@forEach
                merged[Triple(message.id, message.isMms, message.isIncoming)] = message
            }
            fresh.forEach { merged[Triple(it.id, it.isMms, it.isIncoming)] = it }
            return merged.values.sortedWith(compareBy<Message> { it.date }.thenBy { it.id })
        }
    }
}
