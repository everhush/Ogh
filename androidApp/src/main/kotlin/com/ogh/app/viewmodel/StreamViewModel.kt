package com.ogh.app.viewmodel

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pedro.common.ConnectChecker
import com.ogh.app.ScreenCaptureService
import com.ogh.app.data.AppSettingsStore
import com.ogh.app.data.ProviderChoice
import com.ogh.app.data.ProviderDestinationSettings
import com.ogh.shared.data.DestinationRepository
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.LogLevel
import com.ogh.shared.domain.PlannedEndpoint
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamEndpointPlanner
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.Subsystems
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.validation.RtmpValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

/**
 * ViewModel managing streaming UI state and service coordination.
 *
 * Bridges the Compose UI layer with the [ScreenCaptureService].
 * Owns all mutable state and exposes it as observable [StateFlow]s.
 *
 * Supports multi-destination streaming via [DestinationRepository].
 */
class StreamViewModel(
    private val settingsStore: AppSettingsStore? = null,
    private val providerSettings: ProviderDestinationSettings? = null,
) : ViewModel(), ConnectChecker {

    // --- Destination Management ---
    val destinationRepository = DestinationRepository()
    private val providerPreferenceLock = Mutex()
    private val disconnectingProviders = mutableSetOf<StreamingProvider>()
    private val finishingRemovals = mutableSetOf<StreamingProvider>()
    /** The earlier sign-in whose removal [finishPendingRemoval] is finishing, by provider. */
    private val earlierRemovals = mutableMapOf<StreamingProvider, String>()
    private var destinationsRestored = false
    private var statusBeforeSwitchSaveError: String? = null
    /** Reads the sign-in of each provider's stored account, or null; set by [attachAccounts]. */
    private var storedSignIn: (StreamingProvider) -> String? = { null }
    /** The sign-in each provider destination row belongs to. */
    private val shownSignIns = mutableMapOf<StreamingProvider, String>()
    /**
     * Sign-ins connected during a session, shown once the session no longer locks the list if
     * they are still the stored account. A later sign-in of the same provider replaces the entry.
     */
    private val connectionsAfterSession = mutableMapOf<StreamingProvider, String>()
    private var connectionsAfterSessionJob: Job? = null
    private var dropAfterSessionJob: Job? = null
    /**
     * The current sign-in attempt of each provider, started when Connect is pressed. A newer
     * Connect or a disconnect replaces it, so an earlier attempt that finishes later neither
     * saves nor cleans up.
     */
    private val signInAttempts = ConcurrentHashMap<StreamingProvider, String>()
    /**
     * Registers a change of [signInAttempts] in order with the account store's transitions; set by
     * [orderSignInAttempts].
     */
    private var orderAttempt: (() -> Unit) -> Unit = { synchronized(signInAttempts) { it() } }
    /** The sign-in of each enabled provider destination when Go Live began preparing. */
    @Volatile
    private var preparedSignIns: Map<StreamingProvider, String> = emptyMap()
    /** The sign-in that produced each provider endpoint of this preparation. */
    private var providerEndpointSignIns: Map<StreamingProvider, String> = emptyMap()
    private val destinationNotices = Channel<String>(Channel.BUFFERED)
    val destinationMessages = destinationNotices.receiveAsFlow()

    private fun destinationError(message: String) {
        _statusMessage.value = message
        destinationNotices.trySend(message)
    }

    // --- Stream State ---
    private val _streamState = MutableStateFlow(StreamState.IDLE)
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

    private val _statusMessage = MutableStateFlow(READY_MESSAGE)
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _streamingStats = MutableStateFlow(StreamingStats())
    val streamingStats: StateFlow<StreamingStats> = _streamingStats.asStateFlow()

    private val _isSourceSwitching = MutableStateFlow(false)
    val isSourceSwitching: StateFlow<Boolean> = _isSourceSwitching.asStateFlow()

    /** RTMP state of each destination in the current session, keyed by destination ID. */
    private val _destinationStatuses = MutableStateFlow<Map<String, DestinationConnectionStatus>>(emptyMap())
    val destinationStatuses: StateFlow<Map<String, DestinationConnectionStatus>> =
        _destinationStatuses.asStateFlow()

    // --- Settings ---
    private val _videoSettings = MutableStateFlow(VideoSettings())
    val videoSettings: StateFlow<VideoSettings> = _videoSettings.asStateFlow()

    private val _audioSettings = MutableStateFlow(AudioSettings())
    val audioSettings: StateFlow<AudioSettings> = _audioSettings.asStateFlow()

    private val _streamMetadata = MutableStateFlow(StreamMetadata())
    val streamMetadata: StateFlow<StreamMetadata> = _streamMetadata.asStateFlow()

    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    private var streamStartTimeMs: Long = 0
    private var providerEndpoints: Map<DestinationType, String> = emptyMap()
    private var settingsSnapshot = AppSettings()
    private val settingsSaveRequests = Channel<AppSettings>(Channel.CONFLATED)
    private var stopRequested = false

    init {
        if (settingsStore == null) {
            _settingsLoaded.value = true
        } else {
            viewModelScope.launch {
                applySettingsSnapshot(settingsStore.load())
                _settingsLoaded.value = true
                for (snapshot in settingsSaveRequests) {
                    settingsStore.save(snapshot)
                }
            }
        }
    }

    // --- Destination CRUD ---

    /** Adds a new destination after validation. Returns error message or null on success. */
    fun addDestination(
        name: String,
        url: String,
        key: String,
        colorHex: String = Destination.DEFAULT_COLOR_HEX,
    ): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val error = RtmpValidator.validateDestination(url, key, name)
        if (error != null) return error

        val dest = Destination(
            id = generateId(),
            name = name.trim(),
            rtmpUrl = url.trim(),
            streamKey = key.trim(),
            colorHex = colorHex,
        )
        destinationRepository.addDestination(dest)
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination added: ${dest.name}")
        return null
    }

    /** Updates an existing destination. Returns error message or null on success. */
    fun updateDestination(id: String, name: String, url: String, key: String, colorHex: String): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val error = RtmpValidator.validateDestination(url, key, name)
        if (error != null) return error

        val existing = destinationRepository.getById(id) ?: return "Destination not found"
        destinationRepository.updateDestination(
            existing.copy(
                name = name.trim(),
                rtmpUrl = url.trim(),
                streamKey = key.trim(),
                colorHex = colorHex,
            )
        )
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination updated: ${name.trim()}")
        return null
    }

    /** Removes a destination by ID. */
    fun removeDestination(id: String) {
        if (_streamState.value.locksConfiguration) return
        val dest = destinationRepository.getById(id)
        destinationRepository.removeDestination(id)
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination removed: ${dest?.name ?: id}")
    }

    /** Toggles a destination, saving provider choices before enabling broadcast to it. */
    fun toggleDestination(id: String) {
        if (_streamState.value.locksConfiguration) return
        val destination = destinationRepository.getById(id) ?: return
        val provider = providerOf(destination.type)
        val store = providerSettings
        if (provider == null || store == null) {
            destinationRepository.toggleEnabled(id)
            return
        }

        viewModelScope.launch {
            providerPreferenceLock.withLock {
                if (_streamState.value.locksConfiguration) return@withLock
                // The account is being revoked; its destination is about to be removed.
                if (provider in disconnectingProviders) return@withLock
                val current = destinationRepository.getById(id) ?: return@withLock
                // The switch applies to the account that would go live now, so it is saved for
                // that sign-in and the row belongs to it from here on.
                val signInId = storedSignIn(provider)
                if (signInId == null) {
                    // Its account is gone, so there is no sign-in to save a switch for; switching
                    // the row off still keeps it out of Go Live.
                    if (current.enabled) destinationRepository.updateDestination(current.copy(enabled = false))
                    return@withLock
                }
                val enabled = !current.enabled
                val saveError = switchSaveError(provider)
                try {
                    store.setEnabled(provider, signInId, enabled)
                    shownSignIns[provider] = signInId
                    destinationRepository.updateDestination(current.copy(enabled = enabled))
                    // A saved switch supersedes its own save error and the restore-time read error.
                    if (_statusMessage.value == saveError || _statusMessage.value == PROVIDER_LOAD_ERROR) {
                        _statusMessage.value = statusBeforeSwitchSaveError ?: READY_MESSAGE
                        statusBeforeSwitchSaveError = null
                    }
                } catch (_: IOException) {
                    when (_statusMessage.value) {
                        in switchSaveErrors -> Unit
                        PROVIDER_LOAD_ERROR -> statusBeforeSwitchSaveError = null
                        else -> statusBeforeSwitchSaveError = _statusMessage.value
                    }
                    destinationError(saveError)
                }
            }
        }
    }

    /**
     * Sets where the stored provider accounts are read from. [signInOf] returns the
     * [com.ogh.shared.domain.ProviderAccount.signInId] of the account stored for a provider, or
     * null when none is. Every check of which account is stored reads it at that moment, so call
     * this again whenever the account store is recreated, before using it.
     */
    fun attachAccounts(signInOf: (StreamingProvider) -> String?) {
        storedSignIn = signInOf
    }

    /**
     * Runs each change of the current sign-in attempt through [order], which runs it in order with
     * the account store's transitions ([com.ogh.app.oauth.TokenManager.withTransitionsOrdered]),
     * so a Connect or Disconnect is ordered strictly before or after a save's final attempt check
     * and commit. Call it with [attachAccounts].
     */
    fun orderSignInAttempts(order: (() -> Unit) -> Unit) {
        orderAttempt = order
    }

    /**
     * Restores connected accounts without defaulting to on if preferences cannot be read. Runs
     * once per view model: on Activity recreation the list it already holds stays authoritative.
     *
     * A saved switch applies only to the sign-in it was saved for. A stored account without one,
     * such as a new sign-in that replaced an account whose switch was off, starts on.
     */
    suspend fun restoreDestinations(
        manual: List<Destination>,
        accountsLoadedSuccessfully: Boolean = true,
    ) = providerPreferenceLock.withLock {
        // Activity recreation keeps the list, including any session's list, instead of rereading
        // preferences that a transient read error could turn off.
        if (destinationsRestored) return@withLock
        val choices = loadProviderChoices()
        val connected = StreamingProvider.entries.mapNotNull { provider ->
            storedSignIn(provider)?.let { provider to it }
        }.toMap()
        destinationRepository.restoreDestinations(
            manual,
            connected.mapValues { (provider, signInId) ->
                choices != null && choices[provider]?.takeIf { it.signInId == signInId }?.enabled ?: true
            },
        )
        shownSignIns.clear()
        shownSignIns.putAll(connected)
        destinationsRestored = true
        // A switch saved for a sign-in that is no longer stored never applies again. Remove it
        // only when the account list is authoritative.
        if (accountsLoadedSuccessfully && choices != null) {
            for ((provider, choice) in choices) {
                when (connected[provider]) {
                    choice.signInId -> Unit
                    null -> clearDisconnectedChoice(provider)
                    else -> clearReplacedChoice(provider)
                }
            }
        }
    }

    /**
     * Adds the destination of the sign-in [signInId] of [provider] once its account is stored,
     * switched on like any new sign-in; a switch saved for an earlier sign-in is not inherited.
     * When the row already belongs to this sign-in, it is left as the user set it.
     *
     * During a session the session keeps its destination list, and the connection is shown once
     * the session ends if its sign-in is still stored then. Returns false when another sign-in
     * replaced this one or its account was removed, so nothing was connected.
     */
    suspend fun addProviderDestination(
        provider: StreamingProvider,
        signInId: String,
    ): Boolean = providerPreferenceLock.withLock {
        if (storedSignIn(provider) != signInId) return@withLock false
        if (_streamState.value.locksConfiguration) {
            showWhenSessionEnds(provider, signInId)
        } else {
            showConnectedProvider(provider, signInId)
        }
        true
    }

    /** Called with the preference lock held. */
    private fun showConnectedProvider(provider: StreamingProvider, signInId: String) {
        val existing = destinationRepository.destinations.value.firstOrNull { providerOf(it.type) == provider }
        if (existing != null && shownSignIns[provider] == signInId) return
        shownSignIns[provider] = signInId
        if (existing == null) {
            destinationRepository.addProviderDestination(provider, enabled = true)
        } else if (!existing.enabled) {
            destinationRepository.updateDestination(existing.copy(enabled = true))
        }
    }

    /** Called with the preference lock held. */
    private fun showWhenSessionEnds(provider: StreamingProvider, signInId: String) {
        connectionsAfterSession[provider] = signInId
        if (connectionsAfterSessionJob != null) return
        connectionsAfterSessionJob = viewModelScope.launch {
            do {
                _streamState.first { !it.locksConfiguration }
                val shown = providerPreferenceLock.withLock {
                    if (_streamState.value.locksConfiguration) return@withLock false
                    // A sign-in replaced or removed during the session gets no destination.
                    for ((queued, queuedSignIn) in connectionsAfterSession) {
                        if (storedSignIn(queued) == queuedSignIn) showConnectedProvider(queued, queuedSignIn)
                    }
                    connectionsAfterSession.clear()
                    connectionsAfterSessionJob = null
                    true
                }
            } while (!shown)
        }
    }

    /**
     * Finishes a sign-in of [provider] in the view model's scope, so it completes and reports its
     * result through [destinationMessages] even when the Activity that started it is destroyed.
     * [resolveAccount] waits for the new sign-in's account, such as a YouTube channel lookup or a
     * Twitch approval, and throws with a message for the user when it fails. [saveAccount]
     * stores it only while the check it receives still holds when the write commits, so a
     * Connect pressed during the write supersedes it too; a new Activity reads the stored account
     * from the process-wide store.
     *
     * [attemptId] comes from [beginProviderSignIn] when Connect was pressed, and stays current
     * until a newer Connect or a disconnect of [provider]. [resolveAccount] receives a check of
     * that, to run its failure cleanup only while current; a superseded attempt is not saved and
     * reports nothing.
     */
    fun completeProviderSignIn(
        provider: StreamingProvider,
        attemptId: String,
        resolveAccount: suspend (isCurrent: () -> Boolean) -> ProviderAccount,
        saveAccount: suspend (ProviderAccount, isCurrent: () -> Boolean) -> Boolean,
    ): Job {
        // An attempt started before process death is unknown here; it is current unless a newer
        // Connect or a disconnect started since.
        orderAttempt { signInAttempts.putIfAbsent(provider, attemptId) }
        val isCurrent = { signInAttempts[provider] == attemptId }
        return viewModelScope.launch {
            finishSignIn(provider, isCurrent, resolveAccount, saveAccount)
        }
    }

    /**
     * Starts a sign-in attempt of [provider] when Connect is pressed, superseding any earlier one,
     * and returns its ID for [completeProviderSignIn]. Needed for #37: only the latest attempt is
     * stored, so a stale sign-in never inherits or overwrites a restored switch.
     */
    fun beginProviderSignIn(provider: StreamingProvider): String =
        UUID.randomUUID().toString().also { orderAttempt { signInAttempts[provider] = it } }

    /** Whether [attemptId] is still the current sign-in attempt of [provider]. */
    fun isCurrentSignIn(provider: StreamingProvider, attemptId: String): Boolean =
        signInAttempts[provider] == attemptId

    private suspend fun finishSignIn(
        provider: StreamingProvider,
        isCurrent: () -> Boolean,
        resolveAccount: suspend (isCurrent: () -> Boolean) -> ProviderAccount,
        saveAccount: suspend (ProviderAccount, isCurrent: () -> Boolean) -> Boolean,
    ) {
        val account = try {
            resolveAccount(isCurrent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrent()) destinationNotices.trySend(e.message ?: "${provider.displayName} authentication failed")
            return
        }
        // Held under the lock that starts a disconnect, so none can begin before the save; a newer
        // Connect needs no lock, so the save checks again as it commits.
        val saved = providerPreferenceLock.withLock {
            if (!isCurrent()) return
            saveAccount(account, isCurrent)
        }
        if (!saved) {
            // A sign-in superseded while it was being written is not kept and reports nothing.
            if (!isCurrent()) return
            destinationNotices.trySend("Secure account storage is unavailable")
            // A failed save can drop the earlier account; its row goes with it.
            dropDestinationsWithoutAccount()
            return
        }
        val message = when {
            addProviderDestination(provider, account.signInId) -> "Connected to ${provider.displayName}"
            // A sign-in replaced by a newer one says nothing; the newer one reports its own result.
            storedSignIn(provider) != null -> return
            else -> "${provider.displayName} was disconnected while connecting. Connect again."
        }
        destinationNotices.trySend(message)
    }

    /**
     * Removes the destination of each provider whose account is no longer stored, such as one
     * that storage dropped after a failed write. A session keeps its list, so this does nothing
     * until configuration unlocks; call it again then. The saved switch is kept, because the
     * record may still be on disk.
     */
    suspend fun dropDestinationsWithoutAccount() = providerPreferenceLock.withLock {
        if (!destinationsRestored || _streamState.value.locksConfiguration) return@withLock
        for (provider in StreamingProvider.entries) {
            if (provider in disconnectingProviders || storedSignIn(provider) != null) continue
            if (destinationRepository.destinations.value.none { providerOf(it.type) == provider }) continue
            shownSignIns -= provider
            destinationRepository.removeProviderDestination(provider)
            log(Subsystems.STREAMER, LogLevel.WARNING, "Removed the ${provider.displayName} destination; its account is gone")
        }
    }

    /**
     * Returns [account] for the [provider] destination of this preparation only while it is the
     * sign-in that destination showed when Go Live began, so a sign-in accepted while preparing
     * never supplies credentials before its destination is shown. Throws with a message for the
     * user otherwise.
     */
    fun accountForPreparation(provider: StreamingProvider, account: ProviderAccount?): ProviderAccount {
        if (account == null) error("Reconnect ${provider.displayName} before going live")
        if (account.signInId != preparedSignIns[provider] || earlierRemovals[provider] == account.signInId) {
            error(reconnectedWhilePreparingMessage(provider))
        }
        return account
    }

    /** Reports a sign-in attempt that failed before it produced an account, unless superseded. */
    fun reportSignInFailure(provider: StreamingProvider, attemptId: String, message: String) {
        if (signInAttempts[provider].let { it == null || it == attemptId }) destinationNotices.trySend(message)
    }

    /**
     * Runs [removeProviderDestination] in the view model's scope, so a disconnect is not cut
     * short between revocation and removal when the Activity is destroyed.
     */
    fun disconnectProvider(
        provider: StreamingProvider,
        signInId: String,
        revoke: suspend () -> Boolean,
        forgetAccount: suspend () -> Boolean,
    ): Job = viewModelScope.launch {
        removeProviderDestination(provider, signInId, revoke, forgetAccount)
        // A removal that could not be committed can still drop the account from memory.
        dropDestinationsWithoutAccount()
        // A stored state read again during the attempt can bring an account back.
        restoreRecoveredDestinations()
    }

    /**
     * Adds the destination of each provider whose stored account has none, such as one whose
     * stored state could not be read at startup and was read again since. Its row follows the
     * switch saved for that sign-in, starts on without one like any restored account, and stays
     * off when the switches cannot be read. A session keeps its list; this runs again once
     * configuration unlocks.
     */
    suspend fun restoreRecoveredDestinations() {
        val restored = providerPreferenceLock.withLock {
            if (!destinationsRestored) return
            if (_streamState.value.locksConfiguration) return@withLock false
            val recovered = StreamingProvider.entries.mapNotNull { provider ->
                val signInId = storedSignIn(provider) ?: return@mapNotNull null
                val shown = destinationRepository.destinations.value.any { providerOf(it.type) == provider }
                if (shown || provider in disconnectingProviders) null else provider to signInId
            }
            if (recovered.isEmpty()) return@withLock true
            val choices = loadProviderChoices()
            for ((provider, signInId) in recovered) {
                val enabled = choices != null && choices[provider]?.takeIf { it.signInId == signInId }?.enabled ?: true
                shownSignIns[provider] = signInId
                destinationRepository.addProviderDestination(provider, enabled = enabled)
            }
            true
        }
        if (!restored) {
            _streamState.first { !it.locksConfiguration }
            restoreRecoveredDestinations()
        }
    }

    /**
     * Finishes the unfinished removal of the earlier sign-in [signInId] of [provider] while
     * another account of it is stored: [revoke] revokes what that sign-in left, then [forget]
     * removes its record. The stored account, its destination and its saved switch are left
     * alone, and Go Live is not held up for them. Should [signInId] be the stored account's
     * sign-in, Go Live is held for that provider until this ends, and it is not removed. Returns
     * null while one is already being finished.
     */
    fun finishPendingRemoval(
        provider: StreamingProvider,
        signInId: String,
        revoke: suspend () -> Boolean,
        forget: suspend () -> Boolean,
    ): Job? {
        if (!finishingRemovals.add(provider)) return null
        earlierRemovals[provider] = signInId
        return viewModelScope.launch {
            try {
                val notRemoved = "Could not remove the earlier ${provider.displayName} sign-in. Try again."
                // The stored account is never removed through this.
                val failure = if (storedSignIn(provider) == signInId) notRemoved else revokeFailure(provider, revoke)
                val message = failure ?: when {
                    storedSignIn(provider) == signInId || !forget() -> notRemoved
                    else -> "Finished removing an earlier ${provider.displayName} sign-in"
                }
                destinationNotices.trySend(message)
            } finally {
                earlierRemovals -= provider
                finishingRemovals -= provider
            }
            restoreRecoveredDestinations()
        }
    }

    /** Whether [provider]'s stored sign-in is one whose earlier removal is being finished. */
    private fun storedSignInBeingRemoved(provider: StreamingProvider): Boolean =
        earlierRemovals[provider]?.let { it == storedSignIn(provider) } == true

    /**
     * Runs [revoke] and returns null when it revoked, or the message for the user when it did not
     * (see [RevocationNotFinishedException]).
     */
    private suspend fun revokeFailure(provider: StreamingProvider, revoke: suspend () -> Boolean): String? {
        val notRevoked = "Could not revoke ${provider.displayName} access. Check your connection and try again."
        return try {
            if (revoke()) null else notRevoked
        } catch (e: RevocationNotFinishedException) {
            e.message ?: notRevoked
        }
    }

    /**
     * Revokes the sign-in [signInId] of [provider], then removes its account, destination and
     * saved switch.
     *
     * The preference lock is not held during [revoke], so a slow revocation never blocks Go Live
     * for other destinations or switch changes for other providers. The saved switch is never
     * changed before revocation succeeds, so cancellation or process death keeps it.
     * [forgetAccount] removes the account only while [signInId] is still stored and returns
     * whether it did; when another sign-in replaced the account meanwhile, the replacement keeps
     * its credentials and destination. When Go Live started during revocation, the session keeps
     * its destination list, and the row is removed once the session ends.
     */
    suspend fun removeProviderDestination(
        provider: StreamingProvider,
        signInId: String,
        revoke: suspend () -> Boolean = { true },
        forgetAccount: suspend () -> Boolean = { true },
    ): Boolean {
        val started = providerPreferenceLock.withLock {
            when {
                _streamState.value.locksConfiguration -> {
                    destinationNotices.trySend(CONFIGURATION_LOCKED_MESSAGE)
                    false
                }
                provider in disconnectingProviders -> false
                else -> {
                    disconnectingProviders += provider
                    // A sign-in started before the disconnect must not save, even one restored
                    // after process death, so its attempt is replaced rather than forgotten.
                    orderAttempt { signInAttempts[provider] = "disconnected:${UUID.randomUUID()}" }
                    true
                }
            }
        }
        if (!started) return false
        try {
            revokeFailure(provider, revoke)?.let { message ->
                destinationNotices.trySend(message)
                return false
            }
            return providerPreferenceLock.withLock {
                val stored = storedSignIn(provider)
                if (stored != null && stored != signInId) {
                    destinationNotices.trySend(
                        "${provider.displayName} was connected again during disconnection. The new connection was kept.",
                    )
                    return@withLock false
                }
                // Removal of this sign-in is confirmed before its switch is cleared, also when its
                // account already left memory, since its record may still be on disk.
                if (!forgetAccount()) {
                    destinationNotices.trySend("Could not remove the ${provider.displayName} account. Try again.")
                    return@withLock false
                }
                connectionsAfterSession -= provider
                if (_streamState.value.locksConfiguration) {
                    // Go Live started during revocation, so the session keeps its list; this row
                    // was off, and goes once the session ends.
                    dropWhenSessionEnds()
                } else {
                    shownSignIns -= provider
                    destinationRepository.removeProviderDestination(provider)
                }
                if (clearDisconnectedChoice(provider)) {
                    destinationNotices.trySend("Disconnected from ${provider.displayName}")
                }
                true
            }
        } finally {
            disconnectingProviders -= provider
        }
    }

    /** Runs [dropDestinationsWithoutAccount] once configuration unlocks. */
    private fun dropWhenSessionEnds() {
        if (dropAfterSessionJob?.isActive == true) return
        dropAfterSessionJob = viewModelScope.launch {
            _streamState.first { !it.locksConfiguration }
            dropDestinationsWithoutAccount()
        }
    }

    private suspend fun clearDisconnectedChoice(provider: StreamingProvider): Boolean =
        try {
            providerSettings?.clearEnabled(provider)
            true
        } catch (_: IOException) {
            destinationError("Disconnected from ${provider.displayName} but could not clear its switch. Will retry on startup.")
            false
        }

    /** Removes a switch saved for a replaced sign-in. It never applies, so a failure is only logged. */
    private suspend fun clearReplacedChoice(provider: StreamingProvider) {
        try {
            providerSettings?.clearEnabled(provider)
        } catch (_: IOException) {
            log(Subsystems.STREAMER, LogLevel.WARNING, "Could not clear an earlier ${provider.displayName} switch")
        }
    }

    private suspend fun loadProviderChoices(): Map<StreamingProvider, ProviderChoice>? =
        try {
            providerSettings?.loadEnabled() ?: emptyMap()
        } catch (_: IOException) {
            destinationError(PROVIDER_LOAD_ERROR)
            null
        }

    private fun providerOf(type: DestinationType): StreamingProvider? = when (type) {
        DestinationType.RTMP_MANUAL -> null
        DestinationType.YOUTUBE_OAUTH -> StreamingProvider.YOUTUBE
        DestinationType.TWITCH_OAUTH -> StreamingProvider.TWITCH
    }

    private fun switchSaveError(provider: StreamingProvider) =
        "Could not save the ${provider.displayName} destination setting."

    private val switchSaveErrors = StreamingProvider.entries.map(::switchSaveError).toSet()

    // --- Settings Updates ---

    fun updateVideoSettings(settings: VideoSettings) {
        if (_streamState.value.locksConfiguration) return
        _videoSettings.value = settings
        persistSettings()
    }

    fun updateAudioSettings(settings: AudioSettings) {
        if (_streamState.value.locksConfiguration) return
        _audioSettings.value = settings
        persistSettings()
    }

    fun toggleMicrophone() {
        val current = _audioSettings.value
        updateAudioSettings(
            current.copy(
                enableMicrophone = !current.enableMicrophone,
            ),
        )
    }

    fun toggleSystemAudio() {
        val current = _audioSettings.value
        updateAudioSettings(
            current.copy(
                enableSystemAudio = !current.enableSystemAudio,
            ),
        )
    }

    fun commitLiveAudioSettings(settings: AudioSettings) {
        if (_streamState.value !in setOf(
                StreamState.STREAMING,
                StreamState.PAUSED,
            )
        ) {
            return
        }

        _audioSettings.value = settings
        persistSettings()
    }

    fun reportLiveAudioFailure(message: String) {
        if (_streamState.value in setOf(
                StreamState.STREAMING,
                StreamState.PAUSED,
            )
        ) {
            _statusMessage.value = message
        }
    }

    /** Updates global metadata used for every supported provider broadcast. */
    fun updateStreamMetadata(metadata: StreamMetadata) {
        if (_streamState.value.locksConfiguration) return
        _streamMetadata.value = metadata
        persistSettings()
    }

    private fun applySettingsSnapshot(settings: AppSettings) {
        settingsSnapshot = settings
        _videoSettings.value = settings.videoSettings
        _audioSettings.value = settings.audioSettings
        _streamMetadata.value = settings.streamMetadata
    }

    private fun persistSettings() {
        val snapshot = settingsSnapshot.copy(
            videoSettings = _videoSettings.value,
            audioSettings = _audioSettings.value,
            streamMetadata = _streamMetadata.value,
        )
        settingsSnapshot = snapshot
        if (settingsStore != null) settingsSaveRequests.trySend(snapshot)
    }

    // --- Streaming ---

    /**
     * Validates that streaming can begin.
     *
     * @return null if valid, or an error message.
     */
    fun validateForStreaming(): String? {
        if (!_settingsLoaded.value) return "Settings are still loading. Try again in a moment."
        if (providerPreferenceLock.isLocked) return "Wait for destination settings to finish saving."
        val enabled = destinationRepository.getEnabledDestinations()
        if (enabled.isEmpty()) return "No enabled destinations. Add at least one destination."
        // Only an enabled provider whose stored sign-in is being disconnected holds up Go Live.
        enabled.firstNotNullOfOrNull { destination ->
            providerOf(destination.type)?.takeIf { it in disconnectingProviders || storedSignInBeingRemoved(it) }
        }?.let { return "Wait for ${it.displayName} to finish disconnecting." }
        return null
    }

    /** Enters a deterministic busy state before any provider or permission work begins. */
    fun beginPreparing(): Boolean {
        if (_streamState.value.locksConfiguration) return false
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
        _destinationStatuses.value = emptyMap()
        stopRequested = false
        preparedSignIns = destinationRepository.getEnabledDestinations()
            .mapNotNull { destination -> providerOf(destination.type) }
            .mapNotNull { provider -> shownSignIns[provider]?.let { provider to it } }
            .toMap()
        return true
    }

    /** Returns to an actionable state when preparation is cancelled or fails. */
    fun preparationFailed(message: String, isError: Boolean = true) {
        _streamState.value = if (isError) StreamState.ERROR else StreamState.IDLE
        _statusMessage.value = message
        _isSourceSwitching.value = false
        _destinationStatuses.value = emptyMap()
        providerEndpoints = emptyMap()
        providerEndpointSignIns = emptyMap()
    }

    /**
     * Returns to idle when preparation was cut short without failing, such as when the Activity
     * resolving provider endpoints is destroyed, so Go Live is offered again with no error.
     * Needed for #37: restored provider destinations are used at Go Live, so preparation must not
     * stay stuck when it is cut short while they resolve.
     */
    fun preparationInterrupted() {
        if (_streamState.value != StreamState.PREPARING) return
        preparationFailed(PREPARATION_INTERRUPTED_MESSAGE, isError = false)
    }

    /**
     * Supplies short-lived provider ingest endpoints resolved immediately before capture, with
     * the sign-in that produced the endpoint of each provider.
     */
    fun setProviderEndpoints(
        endpoints: Map<DestinationType, String>,
        signIns: Map<StreamingProvider, String>,
    ) {
        providerEndpoints = endpoints
        providerEndpointSignIns = signIns
    }

    /**
     * The message for the first provider of this preparation whose endpoint came from, or whose
     * stored account now is, another sign-in than the one shown when Go Live began; null when
     * every provider still matches.
     */
    private fun replacedPreparedSignIn(): String? =
        preparedSignIns.entries.firstOrNull { (provider, signInId) ->
            providerEndpointSignIns[provider] != signInId || storedSignIn(provider) != signInId ||
                earlierRemovals[provider] == signInId
        }?.let { (provider, _) -> reconnectedWhilePreparingMessage(provider) }

    /**
     * Called after the user grants screen capture permission.
     * Prepares the service and starts streaming to all enabled destinations.
     *
     * Ignored unless [beginPreparing] accepted a Go Live request, so a stray
     * permission result can never start capture or publishing on its own.
     */
    fun startPreparedStream(resultCode: Int? = null, data: Intent? = null) {
        if (_streamState.value != StreamState.PREPARING) {
            log(Subsystems.STREAMER, LogLevel.WARNING, "Ignored stream start without a Go Live request")
            return
        }
        // Endpoints reach capture only while the sign-ins that produced them are still the ones
        // this preparation showed; the session's destination list is left as it is.
        replacedPreparedSignIn()?.let { message ->
            preparationFailed(message)
            ScreenCaptureService.instance?.abortPreparation()
            return
        }
        val service = ScreenCaptureService.instance ?: run {
            _streamState.value = StreamState.ERROR
            _statusMessage.value = "Service not available"
            log(Subsystems.SERVICE, LogLevel.ERROR, "ScreenCaptureService instance is null")
            return
        }

        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
        log(Subsystems.CAPTURE, LogLevel.INFO, "Capture permissions granted; preparing stream")

        service.connectionCallback = this

        val targets = enabledStreamTargets()
        val endpoints = targets.map(PlannedEndpoint::endpoint)
        if (endpoints.isEmpty()) {
            _streamState.value = StreamState.ERROR
            _statusMessage.value = "No stream endpoints are available"
            service.abortPreparation()
            return
        }

        // RootEncoder's MultiStream creates one RTMP client per enabled destination.
        service.configureDestinations(endpoints.size)
        val prepared = service.prepareStream(
            resultCode,
            data,
            _videoSettings.value,
            _audioSettings.value,
        )
        if (!prepared) {
            _streamState.value = StreamState.ERROR
            _statusMessage.value = "Failed to prepare capture source"
            log(Subsystems.ENCODER, LogLevel.ERROR, "Failed to prepare stream encoders")
            service.abortPreparation()
            return
        }

        log(
            Subsystems.RTMP,
            LogLevel.INFO,
            "Starting stream to ${endpoints.size} enabled destination(s)",
        )
        streamStartTimeMs = System.currentTimeMillis()

        service.bindDestinationStatusListener(
            destinationStatusListenerFor(targets.map(PlannedEndpoint::destinationId)),
        )

        if (!service.startStreams(endpoints)) {
            streamStartTimeMs = 0

            preparationFailed(
                "Failed to start all stream destinations",
            )

            service.abortPreparation()
        }
    }

    /** Keeps RTMP and audio live while replacing only the video. */
    fun pauseVideo() {
        if (_streamState.value != StreamState.STREAMING) return
        if (ScreenCaptureService.instance?.pauseVideo() == true) {
            _streamState.value = StreamState.PAUSED
            _statusMessage.value = "Video hidden — audio remains live"
            log(Subsystems.CAPTURE, LogLevel.INFO, "Video replaced with pause image")
        } else {
            _statusMessage.value = "Could not hide video"
        }
    }

    /** Restores the configured screen or camera source without reconnecting RTMP. */
    fun resumeVideo() {
        if (_streamState.value != StreamState.PAUSED) return
        if (ScreenCaptureService.instance?.resumeVideo() == true) {
            _streamState.value = StreamState.STREAMING
            _statusMessage.value = "Live"
            log(Subsystems.CAPTURE, LogLevel.INFO, "Live video restored")
        } else {
            _statusMessage.value = "Could not restore video"
        }
    }

    /** Switches the active full-frame source without reconnecting RTMP outputs. */
    fun switchLiveVideoSource(
        source: VideoSource,
        resultCode: Int? = null,
        data: Intent? = null,
    ) {
        if (_streamState.value !in setOf(StreamState.STREAMING, StreamState.PAUSED)) return
        if (_isSourceSwitching.value || source == _videoSettings.value.source) return
        val service = ScreenCaptureService.instance ?: run {
            _statusMessage.value = "Streaming service is unavailable"
            return
        }

        _isSourceSwitching.value = true
        _statusMessage.value = "Switching to ${source.displayName}…"
        viewModelScope.launch {
            try {
                val switched = withContext(Dispatchers.IO) {
                    service.switchVideoSource(source, resultCode, data)
                }
                if (_streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED)) {
                    if (switched) {
                        _videoSettings.value = _videoSettings.value.copy(source = source)
                        persistSettings()
                        _statusMessage.value = if (_streamState.value == StreamState.PAUSED) {
                            "Video hidden — ${source.displayName} selected"
                        } else {
                            "Live"
                        }
                        log(Subsystems.CAPTURE, LogLevel.INFO, "Live video source changed")
                    } else {
                        _statusMessage.value = "Could not switch video source"
                    }
                }
            } finally {
                _isSourceSwitching.value = false
            }
        }
    }

    internal fun enabledManualDestinations(): List<Destination> =
        StreamEndpointPlanner.enabledManualDestinations(
            destinationRepository.destinations.value,
        )

    internal fun enabledStreamEndpoints(): List<String> =
        enabledStreamTargets().map(PlannedEndpoint::endpoint)

    private fun enabledStreamTargets(): List<PlannedEndpoint> =
        StreamEndpointPlanner.enabledTargets(
            destinations = destinationRepository.destinations.value,
            providerEndpoints = providerEndpoints,
        )

    /**
     * Starts this session's status map with every destination connecting and returns
     * the listener for its outputs. Output indexes follow endpoint order, so each
     * index maps back to its destination. The service only delivers reports from the
     * pipeline this listener is bound to.
     */
    internal fun destinationStatusListenerFor(
        destinationIds: List<String>,
    ): (index: Int, status: DestinationConnectionStatus) -> Unit {
        _destinationStatuses.value = destinationIds.associateWith { DestinationConnectionStatus.CONNECTING }
        return { index, status ->
            destinationIds.getOrNull(index)?.let { id -> updateDestinationStatus(id, status) }
        }
    }

    /** Called from RTMP threads; ignored once the session's status map has been cleared. */
    internal fun updateDestinationStatus(destinationId: String, status: DestinationConnectionStatus) {
        _destinationStatuses.update { current ->
            if (destinationId in current) current + (destinationId to status) else current
        }
    }

    /** Stops the active stream. */
    fun stopStreaming() {
        stopRequested = true
        ScreenCaptureService.instance?.finishSession()
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = "Stream stopped"
        _isSourceSwitching.value = false
        _streamingStats.value = StreamingStats()
        _destinationStatuses.value = emptyMap()
        providerEndpoints = emptyMap()
        log(Subsystems.STREAMER, LogLevel.INFO, "Stream stopped by user")
    }

    // --- Logging ---

    private fun log(subsystem: String, level: LogLevel, message: String) {
        val taggedMessage = "[$subsystem] $message"
        LOGGER.log(
            when (level) {
                LogLevel.TRACE, LogLevel.DEBUG -> Level.FINE
                LogLevel.INFO -> Level.INFO
                LogLevel.WARNING -> Level.WARNING
                LogLevel.ERROR, LogLevel.FATAL -> Level.SEVERE
            },
            taggedMessage,
        )
    }

    // --- ConnectChecker callbacks ---

    override fun onConnectionStarted(url: String) {
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Connecting…"
        log(Subsystems.RTMP, LogLevel.INFO, "Connection started")
    }

    override fun onConnectionSuccess() {
        if (_streamState.value != StreamState.PAUSED) {
            _streamState.value = StreamState.STREAMING
            _statusMessage.value = "Live"
        }
        log(Subsystems.RTMP, LogLevel.INFO, "Connection successful — stream is live")
    }

    override fun onNewBitrate(bitrate: Long) {
        val elapsed = if (streamStartTimeMs > 0) {
            (System.currentTimeMillis() - streamStartTimeMs) / 1000
        } else 0

        _streamingStats.value = _streamingStats.value.copy(
            currentBitrate = bitrate,
            elapsedSeconds = elapsed,
        )
    }

    override fun onConnectionFailed(reason: String) {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        _statusMessage.value = "Connection failed: $reason"
        log(Subsystems.RTMP, LogLevel.ERROR, "Connection failed: $reason")
    }

    override fun onDisconnect() {
        if (stopRequested) {
            _streamState.value = StreamState.STOPPED
            _statusMessage.value = "Stream stopped"
            return
        }
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = "Disconnected"
        _streamingStats.value = StreamingStats()
        log(Subsystems.RTMP, LogLevel.WARNING, "Disconnected from server")
    }

    override fun onAuthError() {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        _statusMessage.value = "Authentication failed"
        log(Subsystems.RTMP, LogLevel.ERROR, "Authentication error")
    }

    override fun onAuthSuccess() {
        if (_streamState.value == StreamState.PREPARING) {
            _statusMessage.value = "Authenticated"
        }
        log(Subsystems.RTMP, LogLevel.INFO, "Authentication successful")
    }

    // --- Utilities ---

    private var idCounter = 0L

    private fun generateId(): String = "dest-${System.currentTimeMillis()}-${idCounter++}"

    private companion object {
        const val CONFIGURATION_LOCKED_MESSAGE = "Stop streaming to change setup."
        const val READY_MESSAGE = "Ready to stream"
        const val PREPARATION_INTERRUPTED_MESSAGE = "Stream preparation was interrupted. Go Live again."
        const val PROVIDER_LOAD_ERROR =
            "Could not load provider destination settings. Provider destinations are off."
        val LOGGER: Logger = Logger.getLogger(StreamViewModel::class.java.name)
    }
}

/** Shown when the sign-in a preparation started with was replaced before it went live. */
internal fun reconnectedWhilePreparingMessage(provider: StreamingProvider): String =
    "${provider.displayName} was reconnected while preparing. Go Live again."

/**
 * A revocation that did not finish, with a message for the user saying why, such as an unreadable
 * record or a revocation the provider could not confirm.
 */
class RevocationNotFinishedException(message: String) : Exception(message)
