# OpenChamber PTT Voice Cockpit

Push-to-talk voice orchestration between a mobile operator wearing Bluetooth audio gear or a smartwatch and remote OpenChamber coding sessions.

## Session & Turn Lifecycle

**Arm Epoch**:
A continuous period during which the operator has armed push-to-talk for hands-free listening and capture on a bound session.
_Avoid_: Connection session, service binding

**Auto-Speak Watermark**:
The ephemeral per-**Arm Epoch** boundary separating pre-existing session history from newly completed replies eligible for automatic readback while armed.
_Avoid_: Sync flag, unread cursor, durable bookmark

**Reply Cursor**:
The durable per-session bookmark of the latest assistant reply the operator has heard or marked read across **Arm Epoch** boundaries.
_Avoid_: Scroll position, desktop read state, session watermark

**Prompt Turn Settlement**:
The outcome of reconciling an operator-submitted voice prompt against session history to distinguish a still-running turn, transient persistence lag, a silent completion, or a reply ready to speak.
_Avoid_: Idle event, turn completion flag

**Staged Draft**:
A durable, editable per-session prompt assembled from one or more voice bursts or an undone **Quick Turn** before submission to the session.
_Avoid_: Pending transcript, scratch buffer

**Quick Turn**:
A single-utterance voice prompt that enters a brief send grace window before being routed or sent to the bound session.
_Avoid_: Instant send, raw dictation

## Speech & Interruption

**Speech Turn**:
A serialized spoken-output operation—such as automatic reply draining, manual readback, **Staged Draft** preview, **Operator** confirmation, or a permission alert—that holds **Playback Focus** until finished or preempted.
_Avoid_: Raw audio clip, background thread

**Vocal Cue**:
A short bundled studio tone or pre-cached spoken status phrase played for operational feedback, latency bridging, or error notice without altering the turn lifecycle.
_Avoid_: Assistant reply, speech turn

**Standalone Playback**:
A temporary, playback-only **Speech Turn** triggered while push-to-talk is disarmed to read the latest reply aloud without engaging microphone capture.
_Avoid_: Armed listening, background service leak

**Audible Commitment**:
The point at which an assistant reply has played aloud long enough that an intentional **User Barge-In** advances its **Reply Cursor**.
_Avoid_: Playback started, synthesis complete

**User Barge-In**:
An explicit operator gesture stopping an active **Speech Turn** and pausing automatic readback until a newer reply arrives or manual readback is requested.
_Avoid_: SCO drop, audio focus loss, cancellation

**Transport Interruption**:
An involuntary loss of the playback audio route or system audio focus that halts an active **Speech Turn** and pauses automatic readback without advancing the **Reply Cursor**.
_Avoid_: Barge-in, user stop

**Voice Role**:
The persona category assigned to spoken output—distinguishing the remote **Main Agent** (session replies and read aloud), the local **Operator** (local answers, tuning confirmations, permission alerts, and **Staged Draft** previews), and **Vocal Cues** (short status and latency phrases).
_Avoid_: Speaker channel, voice slot

## Capture & Hardware Surfaces

**Capture Transport**:
The bidirectional microphone routing regime active strictly while recording an utterance—either the default device input, a pinned Bluetooth voice link, or a per-utterance local Telecom call.
_Avoid_: Persistent Bluetooth pin, playback route

**Playback Focus**:
Transient media audio ownership acquired strictly while speaking a **Speech Turn** so output stays on stereo media routing without opening a microphone link.
_Avoid_: SCO pin, call mode

**Recording Stop Surface**:
An ephemeral hardware or wearable control—such as headset multifunction or hangup buttons, a smartwatch companion notification action, or screen-off phone volume keys—active strictly while recording a voice burst.
_Avoid_: Global hotkey, persistent ongoing notification

**Draft Volume Surface**:
An ephemeral screen-off phone volume-key control active strictly while a **Staged Draft** is open or previewing aloud, mapping volume presses to send or discard the draft.
_Avoid_: Screen-on volume override, persistent media remote
