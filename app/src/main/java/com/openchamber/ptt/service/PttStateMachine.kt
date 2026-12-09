package com.openchamber.ptt.service

import com.openchamber.ptt.audio.CueEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PttState {
    DISARMED,
    ARMED_IDLE,
    RECORDING,
    TRANSCRIBING_SEND,
    TRANSCRIBING_STAGE,
    SEND_GRACE,
    STAGED_DRAFT,
    STAGED_DRAFT_SPEAKING,
    WAITING_AGENT,
    SPEAKING_TTS,
    PAUSED_TTS,
    PERMISSION_BLOCKED,
    ERROR,
    ;

    val isTranscribing: Boolean
        get() = this == TRANSCRIBING_SEND || this == TRANSCRIBING_STAGE

    val isTtsActiveOrPaused: Boolean
        get() = this == SPEAKING_TTS || this == STAGED_DRAFT_SPEAKING || this == PAUSED_TTS

    val isBusyWithTurn: Boolean
        get() = this == RECORDING ||
            this == TRANSCRIBING_SEND ||
            this == TRANSCRIBING_STAGE ||
            this == SEND_GRACE ||
            this == WAITING_AGENT ||
            this == SPEAKING_TTS ||
            this == STAGED_DRAFT_SPEAKING ||
            this == PERMISSION_BLOCKED
}

sealed interface PttEvent {
    data class Arm(val hasPersistedDraft: Boolean = false) : PttEvent
    data object Disarm : PttEvent
    data object SingleTap : PttEvent
    data object DoubleTap : PttEvent
    data object TripleTap : PttEvent
    data object StageCapture : PttEvent
    data object SendCaptureImmediately : PttEvent
    data object DiscardCapture : PttEvent
    data object CommitDraft : PttEvent
    data object PullBackToDraft : PttEvent
    data object GraceTimerExpired : PttEvent
    data class SyncDraftPresence(val hasPersistedDraft: Boolean) : PttEvent
    data class TranscriptReady(val text: String? = null) : PttEvent
    data object DraftPreviewReady : PttEvent
    data class AgentCompleted(val hasTts: Boolean = true) : PttEvent
    data object AgentInterrupted : PttEvent
    data class PermissionAsked(val reason: String? = null) : PttEvent
    data object PermissionResolved : PttEvent
    data object PlayLastReply : PttEvent
    data object PlayQueuedReply : PttEvent
    data class PausePlayback(val byTransientFocusLoss: Boolean = false) : PttEvent
    data object ResumePlayback : PttEvent
    data object StopPlayback : PttEvent
    data object TtsFinished : PttEvent
    data object PlaybackInterruptedByTransport : PttEvent
    data class Error(val message: String? = null, val isAuthExpired: Boolean = false) : PttEvent
}

sealed interface PttEffect {
    data class PlayCue(val cue: CueEvent) : PttEffect
    data object AcquireWakeAndWifiLocks : PttEffect
    data object ReleaseWakeAndWifiLocks : PttEffect
    data object AcquireCaptureAudio : PttEffect
    data object ReleaseCaptureAudio : PttEffect
    data object AcquirePlaybackFocus : PttEffect
    data object ReleasePlaybackFocus : PttEffect
    data object StartRecording : PttEffect
    data object StopRecording : PttEffect
    data object DiscardRecording : PttEffect
    data object StopTts : PttEffect
    data class PauseTts(val keepFocusForTransientLoss: Boolean = false) : PttEffect
    data object ResumeTts : PttEffect
    data object ClearPausedTts : PttEffect
    data object StopStandaloneForeground : PttEffect
    data object StartSendGraceTimer : PttEffect
    data object CancelSendGraceTimer : PttEffect
    data class OrganizeAndSpeakDraft(val burst: String) : PttEffect
    data class DispatchPrompt(val fromStagedDraft: Boolean) : PttEffect
    data object ReadLastReply : PttEffect
    data object SpeakPendingReplies : PttEffect
    data object ClearDraft : PttEffect
}

data class PttTransition(
    val previous: PttState,
    val current: PttState,
    val event: PttEvent,
    val effects: List<PttEffect>,
    val isStandalonePlayback: Boolean = false,
) {
    val changed: Boolean get() = previous != current
}

/**
 * Single-writer finite state machine for OpenChamber push-to-talk turns, draft staging,
 * capture/playback audio bracketing, and standalone Read-Aloud playback lifecycle.
 *
 * [isStandalonePlayback] is `true` while in [PttState.SPEAKING_TTS] or [PttState.PAUSED_TTS]
 * entered directly from [PttState.DISARMED] via [PttEvent.PlayLastReply]; every exit from
 * standalone playback back to [PttState.DISARMED] or armed idle clears the flag and emits
 * [PttEffect.StopStandaloneForeground] when tearing down standalone foreground service execution.
 */
class PttStateMachine(
    initialState: PttState = PttState.DISARMED,
) {
    private val lock = Any()
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<PttState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _permissionPrompt = MutableStateFlow<String?>(null)
    val permissionPrompt: StateFlow<String?> = _permissionPrompt.asStateFlow()

    private enum class QuickSendMode {
        WITH_GRACE,
        IMMEDIATE,
    }

    private var _hasDraft: Boolean = false
    private var standalonePlaybackActive: Boolean = false
    private var quickSendMode: QuickSendMode = QuickSendMode.WITH_GRACE

    val currentState: PttState
        get() = _state.value

    val hasDraft: Boolean
        get() = synchronized(lock) { _hasDraft }

    val isStandalonePlayback: Boolean
        get() = synchronized(lock) { standalonePlaybackActive }

    private fun idleState(): PttState = if (_hasDraft) PttState.STAGED_DRAFT else PttState.ARMED_IDLE

    private fun postTtsState(): PttState = if (standalonePlaybackActive) PttState.DISARMED else idleState()

    fun dispatch(event: PttEvent): PttTransition {
        synchronized(lock) {
            val previous = _state.value
            val (next, effects) = computeTransition(previous, event)

            if (event == PttEvent.SendCaptureImmediately &&
                previous == PttState.RECORDING &&
                next == PttState.TRANSCRIBING_SEND
            ) {
                quickSendMode = QuickSendMode.IMMEDIATE
            } else if (next != PttState.TRANSCRIBING_SEND) {
                quickSendMode = QuickSendMode.WITH_GRACE
            }

            when (event) {
                is PttEvent.Error -> {
                    if (next == PttState.ERROR || ((previous == PttState.SPEAKING_TTS || previous == PttState.PAUSED_TTS) && standalonePlaybackActive)) {
                        _lastError.value = event.message
                    }
                    standalonePlaybackActive = false
                }
                is PttEvent.PermissionAsked -> {
                    if (next == PttState.PERMISSION_BLOCKED) {
                        _permissionPrompt.value = event.reason
                    }
                }
                is PttEvent.Arm -> {
                    if (next != previous) {
                        _lastError.value = null
                        _permissionPrompt.value = null
                        _hasDraft = event.hasPersistedDraft
                        standalonePlaybackActive = false
                    }
                }
                PttEvent.Disarm -> {
                    _lastError.value = null
                    _permissionPrompt.value = null
                    _hasDraft = false
                    standalonePlaybackActive = false
                }
                PttEvent.SingleTap -> {
                    if (previous == PttState.SEND_GRACE && next == PttState.STAGED_DRAFT) {
                        _hasDraft = true
                    } else if ((previous == PttState.SPEAKING_TTS || previous == PttState.PAUSED_TTS) &&
                        next != PttState.SPEAKING_TTS &&
                        next != PttState.PAUSED_TTS
                    ) {
                        standalonePlaybackActive = false
                    }
                }
                PttEvent.DoubleTap,
                PttEvent.PullBackToDraft,
                -> {
                    if (previous == PttState.ARMED_IDLE && next == PttState.SPEAKING_TTS) {
                        standalonePlaybackActive = false
                    }
                    if (previous == PttState.SEND_GRACE && next == PttState.STAGED_DRAFT) {
                        _hasDraft = true
                    }
                    if (next == PttState.WAITING_AGENT && (previous == PttState.STAGED_DRAFT || previous == PttState.STAGED_DRAFT_SPEAKING)) {
                        _hasDraft = false
                    }
                }
                PttEvent.CommitDraft -> {
                    if (next == PttState.WAITING_AGENT) {
                        _hasDraft = false
                    }
                }
                PttEvent.DraftPreviewReady -> {
                    if (next == PttState.STAGED_DRAFT_SPEAKING) {
                        _hasDraft = true
                    }
                }
                PttEvent.TripleTap,
                PttEvent.DiscardCapture,
                -> {
                    if (previous == PttState.STAGED_DRAFT || previous == PttState.STAGED_DRAFT_SPEAKING) {
                        if (next == PttState.ARMED_IDLE) {
                            _hasDraft = false
                        }
                    }
                }
                is PttEvent.SyncDraftPresence -> {
                    _hasDraft = event.hasPersistedDraft
                }
                is PttEvent.AgentCompleted -> {
                    if (previous == PttState.PERMISSION_BLOCKED) {
                        _permissionPrompt.value = null
                    }
                    if (next == PttState.SPEAKING_TTS) {
                        standalonePlaybackActive = false
                    }
                }
                PttEvent.AgentInterrupted -> {
                    _permissionPrompt.value = null
                }
                PttEvent.PermissionResolved -> {
                    if (previous == PttState.PERMISSION_BLOCKED) {
                        _permissionPrompt.value = null
                    }
                }
                PttEvent.PlayLastReply -> {
                    if (next == PttState.SPEAKING_TTS && previous != PttState.PAUSED_TTS) {
                        standalonePlaybackActive = previous == PttState.DISARMED
                    }
                }
                PttEvent.PlayQueuedReply -> {
                    if (next == PttState.SPEAKING_TTS) {
                        standalonePlaybackActive = false
                    }
                }
                is PttEvent.PausePlayback,
                PttEvent.ResumePlayback,
                -> Unit
                PttEvent.StopPlayback,
                PttEvent.TtsFinished,
                PttEvent.PlaybackInterruptedByTransport,
                -> {
                    if (previous == PttState.SPEAKING_TTS || previous == PttState.PAUSED_TTS) {
                        standalonePlaybackActive = false
                    }
                }
                else -> Unit
            }

            if (next != PttState.SPEAKING_TTS && next != PttState.PAUSED_TTS) {
                standalonePlaybackActive = false
            }

            if (next != previous) {
                _state.value = next
            }

            return PttTransition(
                previous = previous,
                current = next,
                event = event,
                effects = effects,
                isStandalonePlayback = standalonePlaybackActive,
            )
        }
    }

    private fun computeTransition(
        current: PttState,
        event: PttEvent,
    ): Pair<PttState, List<PttEffect>> = when (event) {
        is PttEvent.Arm -> when (current) {
            PttState.DISARMED,
            PttState.ERROR,
            PttState.PERMISSION_BLOCKED,
            -> {
                val target = if (event.hasPersistedDraft) PttState.STAGED_DRAFT else PttState.ARMED_IDLE
                target to listOf(
                    PttEffect.PlayCue(if (event.hasPersistedDraft) CueEvent.ARMED_WITH_DRAFT else CueEvent.ARMED),
                )
            }

            PttState.PAUSED_TTS -> if (standalonePlaybackActive) {
                val target = if (event.hasPersistedDraft) PttState.STAGED_DRAFT else PttState.ARMED_IDLE
                target to listOf(
                    PttEffect.ClearPausedTts,
                    PttEffect.ReleasePlaybackFocus,
                    PttEffect.ReleaseWakeAndWifiLocks,
                    PttEffect.PlayCue(if (event.hasPersistedDraft) CueEvent.ARMED_WITH_DRAFT else CueEvent.ARMED),
                )
            } else {
                current to emptyList()
            }

            else -> current to emptyList()
        }

        PttEvent.Disarm -> when (current) {
            PttState.DISARMED -> PttState.DISARMED to emptyList()
            else -> PttState.DISARMED to buildList {
                if (current == PttState.RECORDING) {
                    add(PttEffect.StopRecording)
                    add(PttEffect.ReleaseCaptureAudio)
                }
                if (current == PttState.SPEAKING_TTS || current == PttState.STAGED_DRAFT_SPEAKING) {
                    add(PttEffect.StopTts)
                    add(PttEffect.ReleasePlaybackFocus)
                }
                if (current == PttState.PAUSED_TTS) {
                    add(PttEffect.ClearPausedTts)
                    add(PttEffect.ReleasePlaybackFocus)
                }
                if (current == PttState.SEND_GRACE) add(PttEffect.CancelSendGraceTimer)
                add(PttEffect.ReleaseWakeAndWifiLocks)
                add(PttEffect.PlayCue(CueEvent.DISARMED))
                if (standalonePlaybackActive) {
                    add(PttEffect.StopStandaloneForeground)
                }
            }
        }

        PttEvent.SingleTap -> when (current) {
            PttState.ARMED_IDLE,
            PttState.STAGED_DRAFT,
            -> PttState.RECORDING to listOf(
                PttEffect.AcquireCaptureAudio,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.REC_START),
                PttEffect.StartRecording,
            )

            PttState.PAUSED_TTS -> if (standalonePlaybackActive) {
                PttState.SPEAKING_TTS to listOf(
                    PttEffect.AcquirePlaybackFocus,
                    PttEffect.AcquireWakeAndWifiLocks,
                    PttEffect.ResumeTts,
                )
            } else {
                PttState.RECORDING to listOf(
                    PttEffect.ClearPausedTts,
                    PttEffect.ReleasePlaybackFocus,
                    PttEffect.AcquireCaptureAudio,
                    PttEffect.AcquireWakeAndWifiLocks,
                    PttEffect.PlayCue(CueEvent.REC_START),
                    PttEffect.StartRecording,
                )
            }

            PttState.RECORDING -> if (_hasDraft) {
                PttState.TRANSCRIBING_STAGE to listOf(
                    PttEffect.StopRecording,
                    PttEffect.ReleaseCaptureAudio,
                    PttEffect.PlayCue(CueEvent.STAGE_APPENDING),
                )
            } else {
                PttState.TRANSCRIBING_SEND to listOf(
                    PttEffect.StopRecording,
                    PttEffect.ReleaseCaptureAudio,
                    PttEffect.PlayCue(CueEvent.QUICK_STOP_ACK),
                )
            }

            PttState.SEND_GRACE -> PttState.STAGED_DRAFT to listOf(
                PttEffect.CancelSendGraceTimer,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.UNDO_TO_DRAFT),
            )

            PttState.STAGED_DRAFT_SPEAKING -> PttState.STAGED_DRAFT to listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
            )

            PttState.SPEAKING_TTS -> postTtsState() to buildList {
                add(PttEffect.StopTts)
                add(PttEffect.ReleasePlaybackFocus)
                add(PttEffect.ReleaseWakeAndWifiLocks)
                if (standalonePlaybackActive) {
                    add(PttEffect.StopStandaloneForeground)
                }
            }

            PttState.DISARMED,
            PttState.TRANSCRIBING_SEND,
            PttState.TRANSCRIBING_STAGE,
            PttState.WAITING_AGENT,
            PttState.PERMISSION_BLOCKED,
            PttState.ERROR,
            -> current to emptyList()
        }

        PttEvent.DoubleTap -> when (current) {
            PttState.ARMED_IDLE -> PttState.SPEAKING_TTS to listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.ReadLastReply,
            )

            PttState.RECORDING -> PttState.TRANSCRIBING_STAGE to listOf(
                PttEffect.StopRecording,
                PttEffect.ReleaseCaptureAudio,
                PttEffect.PlayCue(if (_hasDraft) CueEvent.STAGE_APPENDING else CueEvent.STAGE_ORGANIZING),
            )

            PttState.SEND_GRACE -> PttState.STAGED_DRAFT to listOf(
                PttEffect.CancelSendGraceTimer,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.UNDO_TO_DRAFT),
            )

            PttState.STAGED_DRAFT -> PttState.WAITING_AGENT to listOf(
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.PROMPT_SENT),
                PttEffect.DispatchPrompt(fromStagedDraft = true),
            )

            PttState.STAGED_DRAFT_SPEAKING -> PttState.WAITING_AGENT to listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.PROMPT_SENT),
                PttEffect.DispatchPrompt(fromStagedDraft = true),
            )

            PttState.PAUSED_TTS -> if (!standalonePlaybackActive) {
                PttState.SPEAKING_TTS to listOf(
                    PttEffect.AcquirePlaybackFocus,
                    PttEffect.AcquireWakeAndWifiLocks,
                    PttEffect.ResumeTts,
                )
            } else {
                current to emptyList()
            }

            else -> current to emptyList()
        }

        PttEvent.TripleTap,
        PttEvent.DiscardCapture,
        -> when (current) {
            PttState.RECORDING -> idleState() to listOf(
                PttEffect.StopRecording,
                PttEffect.DiscardRecording,
                PttEffect.ReleaseCaptureAudio,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.CANCEL_DISCARD),
            )

            PttState.SEND_GRACE -> idleState() to listOf(
                PttEffect.CancelSendGraceTimer,
                PttEffect.DiscardRecording,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.CANCEL_DISCARD),
            )

            PttState.STAGED_DRAFT -> PttState.ARMED_IDLE to listOf(
                PttEffect.ClearDraft,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.CANCEL_DISCARD),
            )

            PttState.STAGED_DRAFT_SPEAKING -> PttState.ARMED_IDLE to listOf(
                PttEffect.StopTts,
                PttEffect.ClearDraft,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.CANCEL_DISCARD),
            )

            else -> current to emptyList()
        }

        PttEvent.StageCapture -> when (current) {
            PttState.RECORDING -> PttState.TRANSCRIBING_STAGE to listOf(
                PttEffect.StopRecording,
                PttEffect.ReleaseCaptureAudio,
                PttEffect.PlayCue(if (_hasDraft) CueEvent.STAGE_APPENDING else CueEvent.STAGE_ORGANIZING),
            )
            else -> current to emptyList()
        }

        PttEvent.SendCaptureImmediately -> when (current) {
            PttState.RECORDING -> if (_hasDraft) {
                PttState.TRANSCRIBING_STAGE to listOf(
                    PttEffect.StopRecording,
                    PttEffect.ReleaseCaptureAudio,
                    PttEffect.PlayCue(CueEvent.STAGE_APPENDING),
                )
            } else {
                PttState.TRANSCRIBING_SEND to listOf(
                    PttEffect.StopRecording,
                    PttEffect.ReleaseCaptureAudio,
                    PttEffect.PlayCue(CueEvent.QUICK_STOP_ACK),
                )
            }
            else -> current to emptyList()
        }

        PttEvent.CommitDraft -> when (current) {
            PttState.STAGED_DRAFT -> PttState.WAITING_AGENT to listOf(
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.PROMPT_SENT),
                PttEffect.DispatchPrompt(fromStagedDraft = true),
            )

            PttState.STAGED_DRAFT_SPEAKING -> PttState.WAITING_AGENT to listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.PROMPT_SENT),
                PttEffect.DispatchPrompt(fromStagedDraft = true),
            )

            else -> current to emptyList()
        }

        PttEvent.PullBackToDraft -> when (current) {
            PttState.SEND_GRACE -> PttState.STAGED_DRAFT to listOf(
                PttEffect.CancelSendGraceTimer,
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.UNDO_TO_DRAFT),
            )
            else -> current to emptyList()
        }

        PttEvent.GraceTimerExpired -> when (current) {
            PttState.SEND_GRACE -> PttState.WAITING_AGENT to listOf(
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.PROMPT_SENT),
                PttEffect.DispatchPrompt(fromStagedDraft = false),
            )
            else -> current to emptyList()
        }

        is PttEvent.SyncDraftPresence -> when (current) {
            PttState.ARMED_IDLE -> if (event.hasPersistedDraft) {
                PttState.STAGED_DRAFT to emptyList()
            } else {
                current to emptyList()
            }
            PttState.STAGED_DRAFT -> if (!event.hasPersistedDraft) {
                PttState.ARMED_IDLE to emptyList()
            } else {
                current to emptyList()
            }
            PttState.STAGED_DRAFT_SPEAKING -> if (!event.hasPersistedDraft) {
                PttState.ARMED_IDLE to listOf(
                    PttEffect.StopTts,
                    PttEffect.ReleasePlaybackFocus,
                    PttEffect.ReleaseWakeAndWifiLocks,
                )
            } else {
                current to emptyList()
            }
            else -> current to emptyList()
        }

        is PttEvent.TranscriptReady -> when (current) {
            PttState.TRANSCRIBING_SEND -> {
                if (event.text.isNullOrBlank()) {
                    idleState() to listOf(
                        PttEffect.ReleaseWakeAndWifiLocks,
                        PttEffect.PlayCue(CueEvent.EMPTY_SPEECH),
                    )
                } else if (quickSendMode == QuickSendMode.IMMEDIATE) {
                    PttState.WAITING_AGENT to listOf(
                        PttEffect.AcquireWakeAndWifiLocks,
                        PttEffect.PlayCue(CueEvent.PROMPT_SENT),
                        PttEffect.DispatchPrompt(fromStagedDraft = false),
                    )
                } else {
                    PttState.SEND_GRACE to listOf(
                        PttEffect.PlayCue(CueEvent.SEND_GRACE),
                        PttEffect.StartSendGraceTimer,
                    )
                }
            }

            PttState.TRANSCRIBING_STAGE -> {
                val burst = event.text?.trim().orEmpty()
                if (burst.isEmpty()) {
                    idleState() to listOf(
                        PttEffect.ReleaseWakeAndWifiLocks,
                        PttEffect.PlayCue(CueEvent.EMPTY_SPEECH),
                    )
                } else {
                    PttState.TRANSCRIBING_STAGE to listOf(
                        PttEffect.OrganizeAndSpeakDraft(burst),
                    )
                }
            }

            else -> current to emptyList()
        }

        PttEvent.DraftPreviewReady -> when (current) {
            PttState.TRANSCRIBING_STAGE -> PttState.STAGED_DRAFT_SPEAKING to listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
            )
            else -> current to emptyList()
        }

        is PttEvent.AgentCompleted -> when (current) {
            PttState.WAITING_AGENT,
            PttState.PERMISSION_BLOCKED,
            -> {
                if (event.hasTts) {
                    PttState.SPEAKING_TTS to listOf(
                        PttEffect.AcquirePlaybackFocus,
                        PttEffect.AcquireWakeAndWifiLocks,
                        PttEffect.PlayCue(CueEvent.TURN_COMPLETE),
                    )
                } else {
                    idleState() to listOf(
                        PttEffect.ReleaseWakeAndWifiLocks,
                        PttEffect.PlayCue(CueEvent.TURN_COMPLETE_NO_TTS),
                    )
                }
            }
            else -> current to emptyList()
        }

        PttEvent.AgentInterrupted -> when (current) {
            PttState.WAITING_AGENT,
            PttState.PERMISSION_BLOCKED,
            -> idleState() to listOf(
                PttEffect.ReleaseWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.TURN_INTERRUPTED),
            )
            else -> current to emptyList()
        }

        is PttEvent.PermissionAsked -> when (current) {
            PttState.SPEAKING_TTS -> if (standalonePlaybackActive) {
                current to emptyList()
            } else {
                PttState.PERMISSION_BLOCKED to listOf(
                    PttEffect.StopTts,
                    PttEffect.ReleasePlaybackFocus,
                    PttEffect.ReleaseWakeAndWifiLocks,
                    PttEffect.PlayCue(CueEvent.PERMISSION_NEEDED),
                )
            }

            PttState.PAUSED_TTS -> if (standalonePlaybackActive) {
                current to emptyList()
            } else {
                PttState.PERMISSION_BLOCKED to listOf(
                    PttEffect.ClearPausedTts,
                    PttEffect.ReleasePlaybackFocus,
                    PttEffect.ReleaseWakeAndWifiLocks,
                    PttEffect.PlayCue(CueEvent.PERMISSION_NEEDED),
                )
            }

            PttState.ARMED_IDLE,
            PttState.STAGED_DRAFT,
            PttState.RECORDING,
            PttState.TRANSCRIBING_SEND,
            PttState.TRANSCRIBING_STAGE,
            PttState.SEND_GRACE,
            PttState.WAITING_AGENT,
            PttState.STAGED_DRAFT_SPEAKING,
            -> PttState.PERMISSION_BLOCKED to buildList {
                if (current == PttState.RECORDING) {
                    add(PttEffect.StopRecording)
                    add(PttEffect.ReleaseCaptureAudio)
                }
                if (current == PttState.SEND_GRACE) add(PttEffect.CancelSendGraceTimer)
                if (current == PttState.STAGED_DRAFT_SPEAKING) {
                    add(PttEffect.StopTts)
                    add(PttEffect.ReleasePlaybackFocus)
                }
                add(PttEffect.ReleaseWakeAndWifiLocks)
                add(PttEffect.PlayCue(CueEvent.PERMISSION_NEEDED))
            }

            PttState.DISARMED,
            PttState.PERMISSION_BLOCKED,
            PttState.ERROR,
            -> current to emptyList()
        }

        PttEvent.PermissionResolved -> when (current) {
            PttState.PERMISSION_BLOCKED -> PttState.WAITING_AGENT to listOf(
                PttEffect.AcquireWakeAndWifiLocks,
            )
            else -> current to emptyList()
        }

        PttEvent.PlayLastReply -> when (current) {
            PttState.DISARMED,
            PttState.ARMED_IDLE,
            PttState.STAGED_DRAFT,
            -> PttState.SPEAKING_TTS to listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.ReadLastReply,
            )
            PttState.PAUSED_TTS -> PttState.SPEAKING_TTS to listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.ResumeTts,
            )
            else -> current to emptyList()
        }

        PttEvent.PlayQueuedReply -> when (current) {
            PttState.ARMED_IDLE,
            PttState.STAGED_DRAFT,
            -> PttState.SPEAKING_TTS to listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.PlayCue(CueEvent.TURN_COMPLETE),
                PttEffect.SpeakPendingReplies,
            )
            else -> current to emptyList()
        }

        is PttEvent.PausePlayback -> when (current) {
            PttState.SPEAKING_TTS -> PttState.PAUSED_TTS to buildList {
                add(PttEffect.PauseTts(keepFocusForTransientLoss = event.byTransientFocusLoss))
                if (!event.byTransientFocusLoss) {
                    add(PttEffect.ReleasePlaybackFocus)
                }
                add(PttEffect.ReleaseWakeAndWifiLocks)
            }
            else -> current to emptyList()
        }

        PttEvent.ResumePlayback -> when (current) {
            PttState.PAUSED_TTS -> PttState.SPEAKING_TTS to listOf(
                PttEffect.AcquirePlaybackFocus,
                PttEffect.AcquireWakeAndWifiLocks,
                PttEffect.ResumeTts,
            )
            else -> current to emptyList()
        }

        PttEvent.StopPlayback -> when (current) {
            PttState.SPEAKING_TTS -> postTtsState() to buildList {
                add(PttEffect.StopTts)
                add(PttEffect.ReleasePlaybackFocus)
                add(PttEffect.ReleaseWakeAndWifiLocks)
                if (standalonePlaybackActive) {
                    add(PttEffect.StopStandaloneForeground)
                }
            }
            PttState.PAUSED_TTS -> postTtsState() to buildList {
                add(PttEffect.ClearPausedTts)
                add(PttEffect.ReleasePlaybackFocus)
                add(PttEffect.ReleaseWakeAndWifiLocks)
                if (standalonePlaybackActive) {
                    add(PttEffect.StopStandaloneForeground)
                }
            }
            else -> current to emptyList()
        }

        PttEvent.TtsFinished -> when (current) {
            PttState.SPEAKING_TTS -> postTtsState() to buildList {
                add(PttEffect.ReleasePlaybackFocus)
                add(PttEffect.ReleaseWakeAndWifiLocks)
                if (standalonePlaybackActive) {
                    add(PttEffect.StopStandaloneForeground)
                }
            }
            PttState.STAGED_DRAFT_SPEAKING -> PttState.STAGED_DRAFT to listOf(
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
            )
            else -> current to emptyList()
        }

        PttEvent.PlaybackInterruptedByTransport -> when (current) {
            PttState.SPEAKING_TTS -> postTtsState() to buildList {
                add(PttEffect.StopTts)
                add(PttEffect.ReleasePlaybackFocus)
                add(PttEffect.ReleaseWakeAndWifiLocks)
                if (standalonePlaybackActive) {
                    add(PttEffect.StopStandaloneForeground)
                }
            }
            PttState.PAUSED_TTS -> postTtsState() to buildList {
                add(PttEffect.ClearPausedTts)
                add(PttEffect.ReleasePlaybackFocus)
                add(PttEffect.ReleaseWakeAndWifiLocks)
                if (standalonePlaybackActive) {
                    add(PttEffect.StopStandaloneForeground)
                }
            }
            PttState.STAGED_DRAFT_SPEAKING -> PttState.STAGED_DRAFT to listOf(
                PttEffect.StopTts,
                PttEffect.ReleasePlaybackFocus,
                PttEffect.ReleaseWakeAndWifiLocks,
            )
            else -> current to emptyList()
        }

        is PttEvent.Error -> when (current) {
            PttState.DISARMED -> PttState.DISARMED to emptyList()
            PttState.SPEAKING_TTS,
            PttState.PAUSED_TTS,
            -> {
                val targetState = if (standalonePlaybackActive) PttState.DISARMED else PttState.ERROR
                targetState to buildList {
                    add(if (current == PttState.SPEAKING_TTS) PttEffect.StopTts else PttEffect.ClearPausedTts)
                    add(PttEffect.ReleasePlaybackFocus)
                    add(PttEffect.ReleaseWakeAndWifiLocks)
                    add(PttEffect.PlayCue(if (event.isAuthExpired) CueEvent.AUTH_EXPIRED else CueEvent.ERROR))
                    if (standalonePlaybackActive) {
                        add(PttEffect.StopStandaloneForeground)
                    }
                }
            }
            else -> PttState.ERROR to buildList {
                if (current == PttState.RECORDING) {
                    add(PttEffect.StopRecording)
                    add(PttEffect.ReleaseCaptureAudio)
                }
                if (current == PttState.SEND_GRACE) add(PttEffect.CancelSendGraceTimer)
                if (current == PttState.STAGED_DRAFT_SPEAKING) {
                    add(PttEffect.StopTts)
                    add(PttEffect.ReleasePlaybackFocus)
                }
                add(PttEffect.ReleaseWakeAndWifiLocks)
                add(PttEffect.PlayCue(if (event.isAuthExpired) CueEvent.AUTH_EXPIRED else CueEvent.ERROR))
            }
        }
    }
}
