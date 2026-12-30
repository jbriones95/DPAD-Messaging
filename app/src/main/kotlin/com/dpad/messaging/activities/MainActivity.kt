package com.dpad.messaging.activities

import com.dpad.messaging.dumber.*

import android.Manifest
import android.database.ContentObserver
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Telephony
import android.view.KeyEvent
import android.view.View
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import android.app.Activity
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.snackbar.Snackbar
import com.dpad.messaging.App
import com.dpad.messaging.BuildConfig
import com.dpad.messaging.R
import com.dpad.messaging.adapters.ConversationsAdapter
import com.dpad.messaging.databinding.ActivityMainBinding
import com.dpad.messaging.events.RefreshConversations
import com.dpad.messaging.extensions.getConversationsFromTelephony
import com.dpad.messaging.extensions.getUnreadCountsByThread
import com.dpad.messaging.helpers.ConversationCache
import com.dpad.messaging.helpers.ContactColors
import com.dpad.messaging.helpers.ExternalComposeIntentParser
import com.dpad.messaging.extensions.markThreadAsReadInTelephony
import com.dpad.messaging.extensions.markThreadAsUnreadInTelephony
import com.dpad.messaging.helpers.MessageSearchMatch
import com.dpad.messaging.helpers.Prefs
import com.dpad.messaging.helpers.ThemeManager
import com.dpad.messaging.helpers.searchMessages
import com.dpad.messaging.models.Draft
import com.dpad.messaging.models.Conversation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode

class MainActivity : BaseActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var conversationsAdapter: ConversationsAdapter
    private lateinit var requestRoleLauncher: ActivityResultLauncher<Intent>

    /** Debounce job for search filtering — cancels and reschedules on each keystroke */
    private var searchDebounceJob: Job? = null
    private var messageSearchJob: Job? = null
    private var currentMessageMatches: Map<Long, MessageSearchMatch> = emptyMap()
    private var currentSearchQuery = ""

    /** Debounce job for RefreshConversations events — coalesces bursts of SMS into one reload. */
    private var refreshDebounceJob: Job? = null

    /** Coalesce provider updates instead of repeatedly abandoning blocking queries. */
    private var loadConversationsJob: Job? = null
    private var conversationRefreshPending = false
    private var conversationLoadGeneration = 0L

    /** Thread to focus after list refresh (used when returning from a conversation). */
    private var pendingFocusThreadId: Long? = null
    private var hasLoadedConversationsOnce = false
    private var conversationLoadError = false
    private val selectedThreadIds = linkedSetOf<Long>()
    private var isActivityResumed = false
    private var conversationDataDirty = true
    private var conversationChangeGeneration = 0L
    private var providerObserverRegistered = false
    private var defaultSmsPromptShown = false

    private val providerObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            conversationDataDirty = true
            conversationChangeGeneration++
            if (uri?.authority == ContactsContract.AUTHORITY) {
                App.get().contactHelper.clearCache()
            }
            if (isActivityResumed) scheduleProviderRefresh()
        }
    }

    // Only core telephony permissions may block the inbox. Contacts, phone
    // state, and notifications enrich/degrade gracefully, and photo access is
    // requested lazily by the picker (including Android 14 partial access).
    private val corePermissions = listOf(
        Manifest.permission.READ_SMS,
        Manifest.permission.SEND_SMS,
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.RECEIVE_MMS,
        Manifest.permission.RECEIVE_WAP_PUSH
    )

    private val requiredPermissions = buildList {
        addAll(corePermissions)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ─── Lifecycle ─────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager.applyAccentColor(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Contacts may have changed while the app process was not observing them.
        App.get().contactHelper.clearCache()

        // Activity Result API for requesting SMS role (Android Q+)
        requestRoleLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                // Role granted — re-check and refresh UI
                checkDefaultSmsApp()
                loadConversations()
            }
            // A canceled request must not permanently disable the requirement:
            // the prompt may be shown again on a later cold start, and the
            // Closed-phone messaging screen always offers it manually.
        }

        setupConversationList()
        setupToolbar()
        setupSearch()
        registerProviderObserver()
        checkPermissions()
        if (handleLauncherThreadIntent(intent)) return
        handleExternalComposeIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleLauncherThreadIntent(intent)) return
        handleExternalComposeIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        EventBus.getDefault().register(this)
        // Registration can fail before permissions exist; retry every resume.
        registerProviderObserver()
        applyAccent()
        refreshConversationList()
        checkDefaultSmsApp()
    }

    private fun refreshConversationList() {
        if (conversationDataDirty || !hasLoadedConversationsOnce || ConversationCache.get() == null) {
            loadConversations()
        } else {
            ConversationCache.get()?.let { displayConversations(it) }
        }
    }

    override fun onPause() {
        isActivityResumed = false
        pendingFocusThreadId = currentFocusedThreadId() ?: pendingFocusThreadId
        loadConversationsJob?.cancel()
        refreshDebounceJob?.cancel()
        EventBus.getDefault().unregister(this)
        super.onPause()
    }

    override fun onDestroy() {
        if (providerObserverRegistered) {
            contentResolver.unregisterContentObserver(providerObserver)
        }
        super.onDestroy()
    }

    private fun registerProviderObserver() {
        if (providerObserverRegistered) return
        runCatching {
            contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, providerObserver)
            contentResolver.registerContentObserver(Uri.parse("content://mms"), true, providerObserver)
            contentResolver.registerContentObserver(
                android.provider.ContactsContract.Contacts.CONTENT_URI,
                true,
                providerObserver
            )
            providerObserverRegistered = true
        }.onFailure {
            // Permissions may not have been granted on the first launch. Retry
            // from onResume or after the permission callback.
            runCatching { contentResolver.unregisterContentObserver(providerObserver) }
        }
    }

    private fun scheduleProviderRefresh() {
        refreshDebounceJob?.cancel()
        refreshDebounceJob = lifecycleScope.launch {
            delay(REFRESH_DEBOUNCE_MS)
            loadConversations(forceRefresh = true)
        }
    }

    // ─── Setup ─────────────────────────────────────────────────────────────

    private fun setupConversationList() {
        conversationsAdapter = ConversationsAdapter(
            onConversationClick = { conversation ->
                if (conversation.group != null) openThread(conversation)
                else if (selectedThreadIds.isNotEmpty()) toggleSelection(conversation)
                else openThread(
                    conversation,
                    focusMatch = if (isSearchVisible) currentMessageMatches[conversation.threadId] else null
                )
            },
            onConversationLongClick = { conversation -> if (conversation.group != null) openThread(conversation) else toggleSelection(conversation) },
            onConversationMenuClick = { _, conversation -> if (conversation.group != null) openThread(conversation) else showConversationContextMenu(conversation) },
            onAvatarLongClick = { conversation -> if (conversation.group != null) openThread(conversation) else showContactColorPicker(conversation) },
            isConversationSelected = { selectedThreadIds.contains(it) }
        )

        binding.rvConversations.apply {
            adapter = conversationsAdapter
            layoutManager = LinearLayoutManager(this@MainActivity)
            // When D-Pad UP leaves the top of the list, move focus to toolbar
            onTopEdgeReached = {
                binding.btnNewConversation.requestFocus()
            }
            // Sideways exits reach the toolbar without scrolling to the top.
            onLeftNavigation = {
                if (isSearchVisible) binding.etSearch.requestFocus()
                else binding.btnNewConversation.requestFocus()
            }
            onRightNavigation = {
                if (isSearchVisible) binding.btnSearchSubmit.requestFocus()
                else binding.btnSearch.requestFocus()
            }
        }
    }

    private fun setupToolbar() {
        binding.btnNewConversation.setOnClickListener {
            AlertDialog.Builder(this).setItems(if (com.dpad.messaging.BuildConfig.DUMBER_GROUP_CREATION) arrayOf("New message", "New encrypted group") else arrayOf("New message")) { _, which ->
                startActivity(Intent(this, if (which == 0) NewConversationActivity::class.java else DumberGroupActivity::class.java))
            }.show()
        }
        binding.btnSearch.setOnClickListener { showSearch() }
        binding.btnOverflow.setOnClickListener { showOverflowMenu() }
        binding.btnRetryConversations.setOnClickListener { loadConversations(forceRefresh = true) }
        binding.btnSelectionClear.setOnClickListener { clearSelection() }
        binding.btnSelectionArchive.setOnClickListener { archiveSelected() }
        binding.btnSelectionRead.setOnClickListener { markSelectedRead() }

        // D-Pad DOWN from any toolbar button → focus first conversation
        val enterList = View.OnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                binding.rvConversations.focusFirstItem()
                true
            } else false
        }
        binding.btnNewConversation.setOnKeyListener(enterList)
        binding.btnSearch.setOnKeyListener(enterList)
        binding.btnOverflow.setOnKeyListener(enterList)

        applyAccent()
    }

    private fun applyAccent() {
        val tint = ThemeManager.focusAwareTint(this)

        listOf(
            binding.btnNewConversation,
            binding.btnSearch,
            binding.btnOverflow,
            binding.btnSearchClose,
            binding.btnSearchSubmit
        ).forEach { button ->
            button.imageTintList = tint
            button.invalidate()
        }
    }

    private fun setupSearch() {
        binding.btnSearchClose.setOnClickListener { hideSearch() }
        binding.btnSearchSubmit.setOnClickListener { submitSearch() }
        binding.btnSearchSubmit.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                binding.rvConversations.focusFirstItem()
                true
            } else false
        }
        
        // TextWatcher with debounce: waits 500ms after user stops typing before searching
        binding.etSearch.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                // Cancel previous search job
                searchDebounceJob?.cancel()
                
                // Schedule a new search after 500ms of no input
                searchDebounceJob = lifecycleScope.launch {
                    delay(500)  // Wait 500ms after user stops typing
                    filterConversations(s?.toString() ?: "")
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        
        // DPAD CENTER: trigger search immediately without waiting for debounce
        binding.etSearch.setOnKeyListener { _, keyCode, event ->
            when {
                keyCode == KeyEvent.KEYCODE_DPAD_CENTER && event.action == KeyEvent.ACTION_DOWN -> {
                    // Cancel pending debounce and search immediately
                    searchDebounceJob?.cancel()
                    filterConversations(binding.etSearch.text?.toString() ?: "")
                    true
                }
                keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN -> {
                    // ENTER key also triggers search immediately
                    searchDebounceJob?.cancel()
                    filterConversations(binding.etSearch.text?.toString() ?: "")
                    true
                }
                else -> false
            }
        }
        
        binding.etSearch.setOnEditorActionListener { _, _, _ -> true  // consume — don't navigate away
        }
    }

    // ─── Data loading ───────────────────────────────────────────────────────

    private fun loadConversations(forceRefresh: Boolean = false) {
        if (!hasRequiredPermissions()) {
            conversationLoadError = true
            binding.loadingConversations.visibility = View.GONE
            binding.conversationError.visibility = View.VISIBLE
            binding.tvEmpty.visibility = View.GONE
            binding.rvConversations.visibility = View.INVISIBLE
            binding.btnRetryConversations.requestFocus()
            return
        }
        if (loadConversationsJob?.isActive == true) {
            conversationRefreshPending = true
            return
        }
        conversationRefreshPending = false
        val loadGeneration = ++conversationLoadGeneration

        var showedCached = false
        if (!forceRefresh) {
            ConversationCache.get()?.let { cached ->
                displayConversations(cached)
                showedCached = true
            }
        }

        // Only a true cold start shows the blocking indicator. Refreshes keep
        // the cached inbox (including resolved names) visible.
        val showLoading = !hasLoadedConversationsOnce &&
            !showedCached &&
            conversationsAdapter.currentList.isEmpty()
        if (showLoading) {
            conversationLoadError = false
            binding.loadingConversations.visibility = View.VISIBLE
            binding.tvEmpty.visibility = View.GONE
            binding.conversationError.visibility = View.GONE
            binding.rvConversations.visibility = View.INVISIBLE
        }

        loadConversationsJob?.cancel()
        loadConversationsJob = lifecycleScope.launch {
            val generationAtStart = conversationChangeGeneration
            try {
                val pinnedIds = Prefs.get().getPinnedThreadIds()
                val mutedIds = Prefs.get().getMutedThreadIds()
                val groups = withContext(Dispatchers.IO) {
                    DumberGroupStore(this@MainActivity).use { it.conversations() }
                }
                // Query provider metadata once, then enrich the same snapshot so
                // cold loads do not run two full conversation/canonical scans.
                val baseConversations = withContext(Dispatchers.IO) {
                    getConversationsFromTelephony(
                        App.get().contactHelper,
                        pinnedIds,
                        mutedThreadIds = mutedIds,
                        enrichContacts = false
                    )
                }
                if (!isActive) return@launch
                val baseWithGroups = carryOverContactTitles(baseConversations, ConversationCache.get()) + groups
                displayConversations(baseWithGroups)
                ConversationCache.put(baseWithGroups)
                binding.loadingConversations.visibility = View.GONE
                binding.rvConversations.visibility = View.VISIBLE

                val conversations = withContext(Dispatchers.IO) {
                    baseConversations.enrichContacts(App.get().contactHelper, pinnedIds, mutedIds) + groups
                }
                if (!isActive) return@launch
                hasLoadedConversationsOnce = true
                ConversationCache.put(conversations)
                if (generationAtStart == conversationChangeGeneration) {
                    conversationDataDirty = false
                }
                displayConversations(conversations)
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) android.util.Log.w("DPAD_MSG", "loadConversations failed", e)
                if (!isActive) return@launch
                hasLoadedConversationsOnce = true
                if (conversationsAdapter.currentList.isEmpty()) {
                    conversationLoadError = true
                    binding.conversationError.visibility = View.VISIBLE
                    binding.btnRetryConversations.requestFocus()
                    binding.tvEmpty.visibility = View.GONE
                    binding.rvConversations.visibility = View.INVISIBLE
                    binding.btnRetryConversations.requestFocus()
                } else {
                    Snackbar.make(binding.root, R.string.conversations_load_failed, Snackbar.LENGTH_LONG).show()
                }
            } finally {
                if (loadGeneration == conversationLoadGeneration) {
                    binding.loadingConversations.visibility = View.GONE
                    if (!conversationLoadError) binding.rvConversations.visibility = View.VISIBLE
                    loadConversationsJob = null
                    if (isActivityResumed && conversationRefreshPending) {
                        scheduleProviderRefresh()
                    }
                }
            }
        }
    }

    private fun List<Conversation>.enrichContacts(
        contactHelper: com.dpad.messaging.helpers.ContactHelper,
        pinnedIds: Set<Long>,
        mutedIds: Set<Long>
    ): List<Conversation> {
        val unreadCounts = getUnreadCountsByThread()
        return map { conversation ->
            val numbers = conversation.participants.split(",")
                .map { it.trim() }
                .filter { it.isNotBlank() }
            val names = numbers.map { contactHelper.getDisplayName(it) }
            val title = if (conversation.usesCustomTitle && conversation.title.isNotBlank()) {
                conversation.title
            } else if (numbers.size > 1) {
                names.joinToString(", ")
            } else {
                names.firstOrNull() ?: conversation.phoneNumber
            }
            conversation.copy(
                title = title,
                photoUri = conversation.phoneNumber.takeIf(String::isNotBlank)
                    ?.let { contactHelper.resolve(it)?.photoUri }.orEmpty(),
                pinned = conversation.threadId in pinnedIds,
                muted = conversation.threadId in mutedIds,
                unreadCount = unreadCounts[conversation.threadId] ?: if (conversation.read) 0 else 1
            )
        }
    }

    /** Keeps previously resolved names while the fresh provider snapshot is re-enriched. */
    private fun carryOverContactTitles(
        fresh: List<Conversation>,
        previous: List<Conversation>?
    ): List<Conversation> {
        if (previous.isNullOrEmpty()) return fresh
        val byThread = previous.filter { it.group == null }.associateBy { it.threadId }
        return fresh.map { conversation ->
            if (conversation.usesCustomTitle) return@map conversation
            val old = byThread[conversation.threadId] ?: return@map conversation
            if (old.participants == conversation.participants &&
                old.isGroupConversation == conversation.isGroupConversation &&
                old.title.isNotBlank()
            ) {
                conversation.copy(title = old.title, photoUri = old.photoUri)
            } else {
                conversation
            }
        }
    }

    private fun displayConversations(input: List<Conversation>, focusResults: Boolean = false) {
        val conversations = input.sortedWith(compareByDescending<Conversation> { it.pinned }.thenByDescending { it.date })
        conversationLoadError = false
        binding.conversationError.visibility = View.GONE
        val visibleConversations = if (isSearchVisible && currentSearchQuery.length >= 2) {
            val query = currentSearchQuery.lowercase()
            val messageMatches = currentMessageMatches
            conversations.mapNotNull { conversation ->
                val localMatch = conversation.title.lowercase().contains(query) ||
                    conversation.snippet.lowercase().contains(query) ||
                    conversation.phoneNumber.contains(query, ignoreCase = true)
                val messageMatch = messageMatches[conversation.threadId]
                when {
                    messageMatch != null -> conversation.copy(
                        snippet = messageMatch.snippet,
                        date = messageMatch.date
                    )
                    localMatch -> conversation
                    else -> null
                }
            }.sortedWith(
                compareByDescending<Conversation> { it.pinned }.thenByDescending { it.date }
            )
        } else conversations
        selectedThreadIds.retainAll(
            visibleConversations.filter { it.group == null }.mapTo(HashSet()) { it.threadId }
        )
        conversationsAdapter.submitList(visibleConversations) {
            binding.tvEmpty.setText(
                if (isSearchVisible && currentSearchQuery.length >= 2) {
                    R.string.no_search_results
                } else {
                    R.string.no_conversations
                }
            )
            binding.tvEmpty.visibility = if (visibleConversations.isEmpty()) View.VISIBLE else View.GONE

            // While browsing results, a refresh must not steal focus back to the
            // search field or jump the viewport to the last-opened thread.
            if (binding.rvConversations.focusedChild != null &&
                binding.etSearch != binding.rvConversations.focusedChild) {
                pendingFocusThreadId = null
                return@submitList
            }
            if (isSearchVisible && !focusResults) {
                binding.etSearch.requestFocus()
                return@submitList
            }

            if (visibleConversations.isEmpty()) {
                binding.btnNewConversation.requestFocus()
                pendingFocusThreadId = null
                return@submitList
            }

            val targetPosition = pendingFocusThreadId
                ?.let { threadId -> visibleConversations.indexOfFirst { it.threadId == threadId } }
                ?.takeIf { it >= 0 }

            // If RecyclerView already has a focused child, the user navigated during the
            // async load — don't override with focus restoration.
            if (binding.rvConversations.focusedChild != null) {
                pendingFocusThreadId = null
                return@submitList
            }

            when {
                targetPosition != null -> binding.rvConversations.focusItem(targetPosition)
                !binding.btnNewConversation.isFocused &&
                    !binding.btnSearch.isFocused &&
                    !binding.btnOverflow.isFocused -> {
                    binding.rvConversations.focusFirstItem()
                }
            }
            pendingFocusThreadId = null
        }
    }

    private fun submitSearch() {
        val query = binding.etSearch.text?.toString().orEmpty().trim()
        searchDebounceJob?.cancel()
        if (query.length < 2) {
            currentSearchQuery = query
            messageSearchJob?.cancel()
            currentMessageMatches = emptyMap()
            displayConversations(ConversationCache.get().orEmpty())
            return
        }
        runSearch(query, focusResults = true)
    }

    private fun filterConversations(query: String) {
        runSearch(query.trim(), focusResults = false)
    }

    /** Filters by title/latest snippet first, then adds conversations with older message matches. */
    private fun runSearch(query: String, focusResults: Boolean) {
        currentSearchQuery = query
        messageSearchJob?.cancel()
        if (query.length < 2) {
            currentMessageMatches = emptyMap()
            // Show all conversations when search is cleared or too short
            loadConversations()
            return
        }
        currentMessageMatches = emptyMap()
        messageSearchJob = lifecycleScope.launch {
            val pinnedIds = Prefs.get().getPinnedThreadIds()
            val mutedIds = Prefs.get().getMutedThreadIds()
            val all = try {
                ConversationCache.get() ?: withContext(Dispatchers.IO) {
                    getConversationsFromTelephony(
                        App.get().contactHelper,
                        pinnedIds,
                        mutedThreadIds = mutedIds
                    )
                }.also { ConversationCache.put(it) }
            } catch (e: Exception) {
                Snackbar.make(binding.root, R.string.conversations_load_failed, Snackbar.LENGTH_LONG).show()
                return@launch
            }
            if (currentSearchQuery != query) return@launch
            displayConversations(all, focusResults = focusResults)
            // SQLite filters matching messages on-device; no message history is loaded.
            val matches = withContext(Dispatchers.IO) {
                runCatching { searchMessages(query) }.getOrDefault(emptyMap())
            }
            if (currentSearchQuery != query) return@launch
            currentMessageMatches = matches
            displayConversations(all, focusResults = focusResults)
        }
    }

    // ─── Navigation ─────────────────────────────────────────────────────────

    private fun openThread(conversation: Conversation, focusMatch: MessageSearchMatch? = null) {
        conversation.group?.let { group ->
            startActivity(Intent(this, DumberGroupActivity::class.java).putExtra("account", group.account).putExtra("room", group.room)); return
        }
        pendingFocusThreadId = conversation.threadId
        val intent = Intent(this, ThreadActivity::class.java).apply {
            putExtra(ThreadActivity.EXTRA_THREAD_ID, conversation.threadId)
            putExtra(ThreadActivity.EXTRA_THREAD_TITLE, conversation.title)
            putExtra(ThreadActivity.EXTRA_PHONE_NUMBER, conversation.phoneNumber)
            if (conversation.participants.isNotBlank()) {
                putExtra(ThreadActivity.EXTRA_PARTICIPANTS, conversation.participants)
            }
            if (focusMatch != null && focusMatch.messageId > 0L) {
                putExtra(ThreadActivity.EXTRA_FOCUS_MESSAGE_ID, focusMatch.messageId)
                putExtra(ThreadActivity.EXTRA_FOCUS_MESSAGE_IS_MMS, focusMatch.isMms)
            }
        }
        startActivity(intent)
    }

    private fun showContactColorPicker(conversation: Conversation) {
        if (conversation.group != null) { openThread(conversation); return }
        val number = conversation.phoneNumber
        if (number.isBlank()) return
        val current = ContactColors.customColor(number)
        ContactColors.showColorPicker(
            context = this,
            title = conversation.title.ifBlank { number },
            currentColor = current,
            onSelected = { selected ->
            if (selected != current) {
                Prefs.get().setContactColor(ContactColors.normalize(number), selected)
                conversationsAdapter.notifyDataSetChanged()
            }
            }
        )
    }

    private fun openThreadById(threadId: Long) {
        if (threadId <= 0L) return
        pendingFocusThreadId = threadId
        startActivity(Intent(this, ThreadActivity::class.java).apply {
            putExtra(ThreadActivity.EXTRA_THREAD_ID, threadId)
        })
    }

    private fun handleLauncherThreadIntent(incomingIntent: Intent?): Boolean {
        val intent = incomingIntent ?: return false

        val directExtra = intent.getLongExtra(ThreadActivity.EXTRA_THREAD_ID, -1L)
        val threadId = if (directExtra > 0L) {
            directExtra
        } else {
            resolveThreadIdFromLauncherIntent(intent)
        }

        if (threadId <= 0L) return false
        openThreadById(threadId)
        return true
    }

    private fun resolveThreadIdFromLauncherIntent(intent: Intent): Long {
        val extras = listOf("thread_id", "threadId", "conversation_id", "conversationId")
        for (key in extras) {
            val value = intent.getLongExtra(key, -1L)
            if (value > 0L) return value
            val raw = intent.extras?.get(key)?.toString()?.toLongOrNull()
            if (raw != null && raw > 0L) return raw
        }

        val data = intent.data ?: return -1L
        return runCatching {
            if (data.isHierarchical) {
                val queryThread = data.getQueryParameter("thread_id")?.toLongOrNull()
                if (queryThread != null && queryThread > 0L) return queryThread
            }
            val scheme = data.scheme?.lowercase() ?: return -1L
            if (scheme == "sms" || scheme == "mms") {
                val number = data.schemeSpecificPart?.trim()
                if (!number.isNullOrBlank()) {
                    return findThreadIdByPhoneNumber(number)
                }
            }
            if (scheme != "content") return -1L

            val authority = data.authority?.lowercase().orEmpty()
            val segments = data.pathSegments

            if (authority == "mms-sms" && segments.firstOrNull() == "conversations") {
                val parsed = segments.getOrNull(1)?.toLongOrNull()
                if (parsed != null && parsed > 0L) return parsed
            }

            if (authority == "mms" || authority == "sms") {
                return queryThreadIdForContentMessageUri(data)
            }

            -1L
        }.getOrDefault(-1L)
    }

    private fun queryThreadIdForContentMessageUri(uri: Uri): Long {
        return runCatching {
            contentResolver.query(uri, arrayOf("thread_id"), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getLong(0)
                } else {
                    -1L
                }
            } ?: -1L
        }.getOrDefault(-1L)
    }

    private fun findThreadIdByPhoneNumber(number: String): Long {
        return runCatching {
            Telephony.Threads.getOrCreateThreadId(this, number)
        }.getOrDefault(-1L)
    }

    private fun handleExternalComposeIntent(incomingIntent: Intent?): Boolean {
        val intent = incomingIntent ?: return false
        val action = intent.action ?: return false
        if (action != Intent.ACTION_SENDTO && action != Intent.ACTION_VIEW) return false

        val data = intent.data ?: return false
        if (!ExternalComposeIntentParser.supportsScheme(data)) return false

        val prefillBody = ExternalComposeIntentParser.body(
            data = data,
            extraText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
            smsBody = intent.getStringExtra("sms_body"),
            subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)
        )
        val recipients = ExternalComposeIntentParser.recipients(
            data,
            intent.getStringExtra("address")
        )
        if (recipients.isEmpty()) {
            openNewConversation(prefillBody = prefillBody)
            return true
        }

        lifecycleScope.launch {
            val threadId = withContext(Dispatchers.IO) {
                resolveOrCreateThreadId(recipients)
            }

            if (threadId == null) {
                openNewConversation(recipients, prefillBody)
                return@launch
            }

            if (prefillBody.isNotBlank()) {
                withContext(Dispatchers.IO) {
                    App.get().database.draftsDao().insertDraft(
                        Draft(threadId = threadId, body = prefillBody)
                    )
                }
            }

            val title = withContext(Dispatchers.IO) {
                recipients.joinToString(", ") {
                    App.get().contactHelper.getDisplayName(it)
                }
            }

            val threadIntent = Intent(this@MainActivity, ThreadActivity::class.java).apply {
                putExtra(ThreadActivity.EXTRA_THREAD_ID, threadId)
                putExtra(ThreadActivity.EXTRA_THREAD_TITLE, title)
                putExtra(ThreadActivity.EXTRA_PHONE_NUMBER, recipients.first())
                if (recipients.size > 1) {
                    putExtra(ThreadActivity.EXTRA_PARTICIPANTS, recipients.joinToString(","))
                }
            }
            startActivity(threadIntent)
            finish()
        }
        return true
    }

    private fun openNewConversation(
        recipients: List<String> = emptyList(),
        prefillBody: String = ""
    ) {
        val intent = Intent(this, NewConversationActivity::class.java).apply {
            if (prefillBody.isNotBlank()) {
                putExtra(NewConversationActivity.EXTRA_PREFILL_BODY, prefillBody)
            }
            if (recipients.isNotEmpty()) {
                putStringArrayListExtra(
                    NewConversationActivity.EXTRA_PREFILL_RECIPIENTS,
                    ArrayList(recipients)
                )
            }
        }
        startActivity(intent)
        finish()
    }

    private fun resolveOrCreateThreadId(recipients: List<String>): Long? {
        return runCatching {
            if (recipients.size == 1) {
                Telephony.Threads.getOrCreateThreadId(this, recipients.first())
            } else {
                Telephony.Threads.getOrCreateThreadId(this, recipients.toSet())
            }
        }.onFailure { error ->
            android.util.Log.w("DPAD_MSG", "External compose thread resolution failed for $recipients", error)
        }.getOrNull()
    }

    private fun currentFocusedThreadId(): Long? {
        val focusedChild = binding.rvConversations.focusedChild ?: return null
        val holder = binding.rvConversations.findContainingViewHolder(focusedChild) ?: return null
        val pos = holder.bindingAdapterPosition
        if (pos == androidx.recyclerview.widget.RecyclerView.NO_POSITION) return null
        return conversationsAdapter.currentList.getOrNull(pos)?.threadId
    }

    // ─── Search overlay ─────────────────────────────────────────────────────

    private fun showSearch() {
        clearSelection()
        binding.toolbar.visibility = View.GONE
        binding.searchBar.visibility = View.VISIBLE
        binding.etSearch.requestFocus()
    }

    private fun hideSearch() {
        binding.searchBar.visibility = View.GONE
        binding.toolbar.visibility = View.VISIBLE
        binding.etSearch.text?.clear()
        searchDebounceJob?.cancel()
        messageSearchJob?.cancel()
        currentMessageMatches = emptyMap()
        currentSearchQuery = ""
        loadConversations()
        binding.btnSearch.requestFocus()
    }

    private val isSearchVisible get() = binding.searchBar.visibility == View.VISIBLE

    // ─── Context menus ──────────────────────────────────────────────────────

    private fun showConversationContextMenu(conversation: Conversation) {
        // Find the anchor view - use the conversation menu button
        val anchor = binding.rvConversations.findViewWithTag<View>(conversation.referenceKey)

            val popup = PopupMenu(ThemeManager.popupMenuContext(this), anchor ?: binding.rvConversations)
        popup.menu.apply {
            if (conversation.group == null) add(0, 8, 0, getString(R.string.select_conversation))
            add(0, 1, 1, if (conversation.read) getString(R.string.mark_as_unread) else getString(R.string.mark_as_read))
            add(0, 2, 2, if (conversation.pinned) getString(R.string.unpin) else getString(R.string.pin))
            add(0, 3, 3, if (conversation.archived) getString(R.string.unarchive) else getString(R.string.archive))
            add(0, 4, 4, if (if (conversation.group != null) conversation.muted else Prefs.get().isThreadMuted(conversation.threadId)) getString(R.string.unmute_conversation) else getString(R.string.mute_conversation))
            if (conversation.group == null) {
                add(0, 5, 5, getString(R.string.copy_number))
                add(0, 6, 6, getString(if (Prefs.get().recycleBinEnabled) R.string.move_to_recycle_bin else R.string.delete))
            }
            add(0, 7, 7, getString(R.string.conversation_details))
        }

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                8 -> toggleSelection(conversation)
                1 -> toggleReadState(conversation)
                2 -> togglePin(conversation)
                3 -> toggleArchive(conversation)
                4 -> toggleMute(conversation)
                5 -> copyNumber(conversation.phoneNumber)
                6 -> moveToRecycleBin(conversation)
                7 -> openConversationDetails(conversation)
            }
            true
        }

        popup.show()
    }

    private fun toggleSelection(conversation: Conversation) {
        if (conversation.group != null) { openThread(conversation); return }
        if (!selectedThreadIds.add(conversation.threadId)) {
            selectedThreadIds.remove(conversation.threadId)
        }
        updateSelectionUi()
        conversationsAdapter.notifyDataSetChanged()
    }

    private fun clearSelection() {
        if (selectedThreadIds.isEmpty()) return
        selectedThreadIds.clear()
        updateSelectionUi()
        conversationsAdapter.notifyDataSetChanged()
    }

    private fun updateSelectionUi() {
        val selecting = selectedThreadIds.isNotEmpty()
        binding.toolbar.visibility = if (selecting) View.GONE else View.VISIBLE
        binding.selectionToolbar.visibility = if (selecting) View.VISIBLE else View.GONE
        binding.tvSelectionCount.text = getString(R.string.selection_count, selectedThreadIds.size)
        if (selecting) {
            binding.btnSelectionArchive.requestFocus()
        } else {
            binding.root.post {
                if (conversationsAdapter.currentList.isNotEmpty()) {
                    binding.rvConversations.focusItem(0)
                } else {
                    binding.btnNewConversation.requestFocus()
                }
            }
        }
    }

    private fun archiveSelected() {
        selectedThreadIds.forEach { Prefs.get().setThreadArchived(it, true) }
        clearSelection()
        loadConversations()
    }

    private fun markSelectedRead() {
        val ids = selectedThreadIds.toList()
        clearSelection()
        lifecycleScope.launch(Dispatchers.IO) {
            val database = App.get().database
            ids.forEach { threadId ->
                database.conversationsDao().markAsRead(threadId)
                database.messagesDao().markThreadRead(threadId)
                markThreadAsReadInTelephony(threadId)
            }
            withContext(Dispatchers.Main) { loadConversations(forceRefresh = true) }
        }
    }

    private fun showOverflowMenu() {
        val popup = PopupMenu(ThemeManager.popupMenuContext(this), binding.btnOverflow)
        popup.menu.apply {
            add(0, 1, 0, getString(R.string.archived))
            add(0, 2, 1, getString(R.string.recycle_bin))
            add(0, 3, 2, getString(R.string.settings))
        }

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> startActivity(Intent(this, ArchivedConversationsActivity::class.java))
                2 -> startActivity(Intent(this, RecycleBinActivity::class.java))
                3 -> startActivity(Intent(this, SettingsActivity::class.java))
            }
            true
        }

        popup.show()
    }

    // ─── Conversation actions ───────────────────────────────────────────────

    private fun toggleReadState(conversation: Conversation) {
        conversation.group?.let { group ->
            DumberGroupStore(this).use { it.setRead(group, !conversation.read) }
            loadConversations(); return
        }
        val markUnread = conversation.read   // menu shows "mark as unread" when currently read
        lifecycleScope.launch(Dispatchers.IO) {
            val dao = App.get().database.conversationsDao()
            val messagesDao = App.get().database.messagesDao()
            if (markUnread) {
                dao.markAsUnread(conversation.threadId)
                messagesDao.markThreadUnread(conversation.threadId)
                markThreadAsUnreadInTelephony(conversation.threadId)
            } else {
                dao.markAsRead(conversation.threadId)
                messagesDao.markThreadRead(conversation.threadId)
                markThreadAsReadInTelephony(conversation.threadId)
            }
            withContext(Dispatchers.Main) { loadConversations(forceRefresh = true) }
        }
    }

    private fun togglePin(conversation: Conversation) {
        if (conversation.group != null) DumberGroupStore(this).use { it.flag(conversation.group!!, "pinned", !conversation.pinned) }
        else Prefs.get().setThreadPinned(conversation.threadId, !conversation.pinned)
        loadConversations()
    }

    private fun toggleArchive(conversation: Conversation) {
        val archive = !conversation.archived
        fun setArchived(value: Boolean) {
            if (conversation.group != null) DumberGroupStore(this).use { it.flag(conversation.group!!, "archived", value) }
            else Prefs.get().setThreadArchived(conversation.threadId, value)
        }
        setArchived(archive)
        loadConversations()
        if (archive) {
            Snackbar.make(binding.root, R.string.conversation_archived, Snackbar.LENGTH_LONG)
                .setAction(R.string.undo) {
                    setArchived(false)
                    loadConversations()
                }
                .show()
        }
    }

    private fun openConversationDetails(conversation: Conversation) {
        conversation.group?.let { group ->
            startActivity(Intent(this, ConversationDetailsActivity::class.java)
                .putExtra("account", group.account).putExtra("room", group.room)); return
        }
        startActivity(Intent(this, ConversationDetailsActivity::class.java).apply {
            putExtra(ThreadActivity.EXTRA_THREAD_ID, conversation.threadId)
            putExtra(ThreadActivity.EXTRA_THREAD_TITLE, conversation.title)
            putExtra(ThreadActivity.EXTRA_PHONE_NUMBER, conversation.phoneNumber)
            if (conversation.participants.isNotBlank()) {
                putExtra(ThreadActivity.EXTRA_PARTICIPANTS, conversation.participants)
            }
        })
    }

    private fun toggleMute(conversation: Conversation) {
        if (conversation.group != null) DumberGroupStore(this).use { it.flag(conversation.group!!, "muted", !conversation.muted) }
        else Prefs.get().setThreadMuted(conversation.threadId, !conversation.muted)
        loadConversations()
    }

    private fun copyNumber(phoneNumber: String) {
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText("phone", phoneNumber)
        )
    }

    private fun moveToRecycleBin(conversation: Conversation) {
        if (conversation.group != null) { openThread(conversation); return }
        AlertDialog.Builder(this)
            .setTitle(if (Prefs.get().recycleBinEnabled) R.string.move_to_recycle_bin else R.string.delete)
            .setMessage(conversation.title)
            .setPositiveButton(R.string.yes) { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val threadId = conversation.threadId
                    if (Prefs.get().recycleBinEnabled) {
                        // Keep the provider conversation intact (including MMS
                        // parts) and hide it from the main list until restored or
                        // permanently deleted from the recycle bin.
                        App.get().database.messagesDao().insertRecycleBinMessage(
                            com.dpad.messaging.models.RecycleBinMessage(
                                id = com.dpad.messaging.models.RecycleBinMessage.conversationEntryId(threadId),
                                threadId = threadId,
                                isConversation = true,
                                address = conversation.phoneNumber,
                                senderName = conversation.title,
                                body = conversation.snippet,
                                date = conversation.date
                            )
                        )
                        Prefs.get().setThreadArchived(threadId, true)
                    } else {
                        val uri = android.net.Uri.parse("content://mms-sms/conversations/$threadId")
                        val deleted = runCatching { contentResolver.delete(uri, null, null) }
                            .getOrDefault(0)
                        if (deleted > 0) {
                            Prefs.get().setThreadArchived(threadId, false)
                            Prefs.get().setThreadPinned(threadId, false)
                        }
                    }
                    com.dpad.messaging.helpers.ConversationCache.invalidate()
                    withContext(Dispatchers.Main) { loadConversations(forceRefresh = true) }
                }
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    // ─── Permissions ────────────────────────────────────────────────────────

    private fun hasRequiredPermissions(): Boolean {
        return corePermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun checkPermissions() {
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS) {
            registerProviderObserver()
            loadConversations()
        }
    }

    private fun checkDefaultSmsApp() {
        if (Prefs.get().defaultSmsDismissed || defaultSmsPromptShown) return

        val isDefault = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            roleManager.isRoleHeld(RoleManager.ROLE_SMS)
        } else {
            Telephony.Sms.getDefaultSmsPackage(this) == packageName
        }

        if (!isDefault) {
            requestDefaultSmsApp()
        }
    }

    private fun requestDefaultSmsApp() {
        defaultSmsPromptShown = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (!roleManager.isRoleHeld(RoleManager.ROLE_SMS)) {
                val intent = roleManager.createRequestRoleIntent(RoleManager.ROLE_SMS)
                requestRoleLauncher.launch(intent)
            }
        } else {
            val intent = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).apply {
                putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
            }
            try {
                startActivity(intent)
            } catch (_: android.content.ActivityNotFoundException) {
                // Older OEM builds may not expose the change-default activity.
            }
        }
    }

    // ─── EventBus ──────────────────────────────────────────────────────────

    @Subscribe(threadMode = ThreadMode.MAIN)
    @Suppress("UNUSED_PARAMETER")
    fun onRefreshConversations(event: RefreshConversations) {
        // Coalesce bursts of RefreshConversations (one per received message) into a
        // single force-refresh. Otherwise every incoming SMS cancels/restarts the
        // whole provider scan and the "loading" spinner never settles.
        refreshDebounceJob?.cancel()
        refreshDebounceJob = lifecycleScope.launch {
            delay(REFRESH_DEBOUNCE_MS)
            loadConversations(forceRefresh = true)
        }
    }

    // ─── Key handling ───────────────────────────────────────────────────────

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                when {
                    isSearchVisible -> { hideSearch(); true }
                    selectedThreadIds.isNotEmpty() -> { clearSelection(); true }
                    else -> super.onKeyDown(keyCode, event)
                }
            }
            KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_F -> {
                showSearch(); true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
        private const val REQUEST_DEFAULT_SMS = 1002
        private const val REFRESH_DEBOUNCE_MS = 800L
    }
}
