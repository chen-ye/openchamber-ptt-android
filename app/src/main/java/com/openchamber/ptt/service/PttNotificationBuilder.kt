package com.openchamber.ptt.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.support.v4.media.session.MediaSessionCompat
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.openchamber.ptt.MainActivity
import com.openchamber.ptt.R

internal data class MediaPlaybackNotificationConfig(
    val sessionToken: MediaSessionCompat.Token,
    val title: String,
    val subtitle: String,
    val subText: String? = null,
    val isPlaying: Boolean,
    val isStandalonePlayback: Boolean,
)

internal data class PttNotificationActionSpec(
    @StringRes val labelRes: Int?,
    val labelText: String?,
    val action: String,
    val requestCode: Int,
)

internal data class RecordingMirrorNotificationSpec(
    val channelId: String = PttNotificationBuilder.RECORDING_MIRROR_CHANNEL_ID,
    val notificationId: Int = PttNotificationBuilder.RECORDING_MIRROR_NOTIFICATION_ID,
    val channelImportance: Int = NotificationManager.IMPORTANCE_DEFAULT,
    val ongoing: Boolean = false,
    val localOnly: Boolean = false,
    val visibility: Int = NotificationCompat.VISIBILITY_PUBLIC,
    val groupKey: String = PttNotificationBuilder.RECORDING_MIRROR_GROUP,
    val soundNull: Boolean = true,
    val vibrationEnabled: Boolean = false,
    @DrawableRes val actionIconRes: Int = R.drawable.ic_stop,
    @StringRes val actionTitleRes: Int = R.string.ptt_action_stop_recording,
    val actionIntentAction: String = RecordingNotificationActionReceiver.ACTION_STOP_RECORDING_MIRROR,
    val requestCode: Int = PttNotificationBuilder.REQUEST_CODE_STOP_RECORDING_MIRROR,
)

internal class PttNotificationBuilder(
    private val context: Context,
    private val notificationManager: NotificationManager,
) {
    fun createNotificationChannels() {
        val serviceChannel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            context.getString(R.string.ptt_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.ptt_notification_channel_description)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(serviceChannel)

        val alertChannel = NotificationChannel(
            ALERT_NOTIFICATION_CHANNEL_ID,
            context.getString(R.string.ptt_alert_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.ptt_alert_channel_description)
            setShowBadge(true)
        }
        notificationManager.createNotificationChannel(alertChannel)

        val mirrorSpec = recordingMirrorSpec()
        val recordingMirrorChannel = NotificationChannel(
            mirrorSpec.channelId,
            context.getString(R.string.ptt_recording_mirror_channel_name),
            mirrorSpec.channelImportance,
        ).apply {
            description = context.getString(R.string.ptt_recording_mirror_channel_desc)
            if (mirrorSpec.soundNull) {
                setSound(null, null)
            }
            enableVibration(mirrorSpec.vibrationEnabled)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = mirrorSpec.visibility
        }
        notificationManager.createNotificationChannel(recordingMirrorChannel)
    }

    fun statusTextForState(pttState: PttState): String =
        context.getString(statusTextResForState(pttState))

    fun buildNotification(
        pttState: PttState,
        isStandalonePlayback: Boolean,
        statusTextOverride: String? = null,
        mediaPlayback: MediaPlaybackNotificationConfig? = null,
    ): Notification {
        if (mediaPlayback != null && (pttState == PttState.SPEAKING_TTS || pttState == PttState.PAUSED_TTS)) {
            return buildMediaPlaybackNotification(mediaPlayback)
        }
        val status = statusTextOverride?.takeIf { it.isNotBlank() } ?: statusTextForState(pttState)
        val builder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ptt_mic)
            .setContentTitle(context.getString(R.string.ptt_notification_title))
            .setContentText(status)
            .setContentIntent(mainActivityPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        for (spec in actionsForState(pttState, isStandalonePlayback)) {
            val label = spec.labelText ?: spec.labelRes?.let { context.getString(it) }.orEmpty()
            builder.addAction(
                0,
                label,
                serviceActionPendingIntent(spec.action, spec.requestCode),
            )
        }

        return builder.build()
    }

    private fun buildMediaPlaybackNotification(config: MediaPlaybackNotificationConfig): Notification {
        val playPauseAction = if (config.isPlaying) {
            NotificationCompat.Action.Builder(
                R.drawable.ic_pause,
                context.getString(R.string.ptt_action_pause),
                serviceActionPendingIntent(PttForegroundService.ACTION_MEDIA_PAUSE, REQUEST_CODE_MEDIA_PAUSE),
            ).build()
        } else {
            NotificationCompat.Action.Builder(
                R.drawable.ic_play,
                context.getString(R.string.ptt_action_resume),
                serviceActionPendingIntent(PttForegroundService.ACTION_MEDIA_PLAY, REQUEST_CODE_MEDIA_PLAY),
            ).build()
        }
        val builder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ptt_mic)
            .setContentTitle(config.title)
            .setContentText(config.subtitle)
            .setSubText(config.subText)
            .setContentIntent(mainActivityPendingIntent())
            .setOngoing(config.isPlaying)
            .setDeleteIntent(
                serviceActionPendingIntent(
                    PttForegroundService.ACTION_STOP_PLAYBACK,
                    REQUEST_CODE_STOP_PLAYBACK,
                ),
            )
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                R.drawable.ic_replay_15,
                "-15s",
                serviceActionPendingIntent(PttForegroundService.ACTION_MEDIA_REWIND_15S, REQUEST_CODE_MEDIA_REWIND),
            )
            .addAction(
                R.drawable.ic_skip_previous,
                "Previous",
                serviceActionPendingIntent(PttForegroundService.ACTION_MEDIA_PREV, REQUEST_CODE_MEDIA_PREV),
            )
            .addAction(playPauseAction)
            .addAction(
                R.drawable.ic_skip_next,
                "Next",
                serviceActionPendingIntent(PttForegroundService.ACTION_MEDIA_NEXT, REQUEST_CODE_MEDIA_NEXT),
            )
            .addAction(
                R.drawable.ic_forward_15,
                "+15s",
                serviceActionPendingIntent(PttForegroundService.ACTION_MEDIA_FORWARD_15S, REQUEST_CODE_MEDIA_FORWARD),
            )
            .setStyle(
                MediaStyle()
                    .setMediaSession(config.sessionToken)
                    .setShowActionsInCompactView(1, 2, 3),
            )
        return builder.build()
    }

    fun notifyServiceState(
        pttState: PttState,
        isStandalonePlayback: Boolean,
        statusTextOverride: String? = null,
        mediaPlayback: MediaPlaybackNotificationConfig? = null,
    ) {
        notificationManager.notify(
            NOTIFICATION_ID,
            buildNotification(pttState, isStandalonePlayback, statusTextOverride, mediaPlayback),
        )
    }

    fun postPermissionAlertNotification(tool: String) {
        val notification = NotificationCompat.Builder(context, ALERT_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ptt_mic)
            .setContentTitle(context.getString(R.string.ptt_alert_permission_title))
            .setContentText(PttForegroundService.formatPermissionAlertSpeech(tool))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(mainActivityPendingIntent())
            .build()

        runCatching {
            notificationManager.notify(ALERT_NOTIFICATION_ID, notification)
        }
    }

    fun cancelPermissionAlertNotification() {
        runCatching { notificationManager.cancel(ALERT_NOTIFICATION_ID) }
    }

    fun buildRecordingMirrorNotification(sessionTitle: String?): Notification {
        val spec = recordingMirrorSpec()
        val body = sessionTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: context.getString(R.string.ptt_recording_mirror_body_fallback)
        val stopIntent = Intent(context, RecordingNotificationActionReceiver::class.java)
            .setAction(spec.actionIntentAction)
        val stopPendingIntent = PendingIntent.getBroadcast(
            context,
            spec.requestCode,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // Intentionally omit setCategory(CATEGORY_SERVICE) and setSilent(true) so smartwatch
        // companions (e.g. Garmin Connect) mirror the notification and its Stop action.
        return NotificationCompat.Builder(context, spec.channelId)
            .setSmallIcon(R.drawable.ic_ptt_mic)
            .setContentTitle(context.getString(R.string.ptt_recording_mirror_title))
            .setContentText(body)
            .setContentIntent(mainActivityPendingIntent())
            .setOngoing(spec.ongoing)
            .setLocalOnly(spec.localOnly)
            .setVisibility(spec.visibility)
            .setGroup(spec.groupKey)
            .setAutoCancel(false)
            .addAction(
                spec.actionIconRes,
                context.getString(spec.actionTitleRes),
                stopPendingIntent,
            )
            .build()
    }

    fun postRecordingMirrorNotification(sessionTitle: String?) {
        val spec = recordingMirrorSpec()
        runCatching {
            notificationManager.notify(
                spec.notificationId,
                buildRecordingMirrorNotification(sessionTitle),
            )
        }
    }

    fun cancelRecordingMirrorNotification() {
        val spec = recordingMirrorSpec()
        runCatching { notificationManager.cancel(spec.notificationId) }
    }

    private fun mainActivityPendingIntent(): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun serviceActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, PttForegroundService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "openchamber_ptt_channel"
        const val ALERT_NOTIFICATION_CHANNEL_ID = "openchamber_ptt_alerts_channel"
        const val RECORDING_MIRROR_CHANNEL_ID = "openchamber_ptt_recording_mirror_v1"
        const val NOTIFICATION_ID = 1001
        const val ALERT_NOTIFICATION_ID = 1002
        const val RECORDING_MIRROR_NOTIFICATION_ID = 1004
        const val RECORDING_MIRROR_GROUP = "openchamber_ptt_recording_mirror"

        const val REQUEST_CODE_ARM = 2001
        const val REQUEST_CODE_DISARM = 2002
        const val REQUEST_CODE_TOGGLE = 2003
        const val REQUEST_CODE_STAGE = 2004
        const val REQUEST_CODE_DISCARD = 2005
        const val REQUEST_CODE_COMMIT_DRAFT = 2006
        const val REQUEST_CODE_PULL_BACK = 2007
        const val REQUEST_CODE_STOP_RECORDING_MIRROR = 2008
        const val REQUEST_CODE_RESUME_PLAYBACK = 2009
        const val REQUEST_CODE_STOP_PLAYBACK = 2010
        const val REQUEST_CODE_MEDIA_PLAY = 2011
        const val REQUEST_CODE_MEDIA_PAUSE = 2012
        const val REQUEST_CODE_MEDIA_REWIND = 2013
        const val REQUEST_CODE_MEDIA_FORWARD = 2014
        const val REQUEST_CODE_MEDIA_PREV = 2015
        const val REQUEST_CODE_MEDIA_NEXT = 2016

        internal fun recordingMirrorSpec(): RecordingMirrorNotificationSpec =
            RecordingMirrorNotificationSpec()

        @StringRes
        internal fun statusTextResForState(pttState: PttState): Int = when (pttState) {
            PttState.DISARMED -> R.string.ptt_status_disarmed
            PttState.ARMED_IDLE -> R.string.ptt_status_armed_idle
            PttState.RECORDING -> R.string.ptt_status_recording
            PttState.TRANSCRIBING_SEND -> R.string.ptt_status_transcribing
            PttState.TRANSCRIBING_STAGE -> R.string.ptt_status_organizing_draft
            PttState.SEND_GRACE -> R.string.ptt_status_send_grace
            PttState.STAGED_DRAFT -> R.string.ptt_status_staged_draft
            PttState.STAGED_DRAFT_SPEAKING -> R.string.ptt_status_staged_draft_speaking
            PttState.WAITING_AGENT -> R.string.ptt_status_waiting_agent
            PttState.SPEAKING_TTS -> R.string.ptt_status_speaking_tts
            PttState.PAUSED_TTS -> R.string.ptt_status_paused_tts
            PttState.PERMISSION_BLOCKED -> R.string.ptt_status_permission_blocked
            PttState.ERROR -> R.string.ptt_status_error
        }

        internal fun actionsForState(
            pttState: PttState,
            isStandalonePlayback: Boolean,
        ): List<PttNotificationActionSpec> = when (pttState) {
            PttState.DISARMED -> listOf(
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_arm,
                    labelText = null,
                    action = PttForegroundService.ACTION_ARM,
                    requestCode = REQUEST_CODE_ARM,
                ),
            )

            PttState.ARMED_IDLE -> listOf(
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_talk,
                    labelText = null,
                    action = PttForegroundService.ACTION_TOGGLE_PTT,
                    requestCode = REQUEST_CODE_TOGGLE,
                ),
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_disarm,
                    labelText = null,
                    action = PttForegroundService.ACTION_DISARM,
                    requestCode = REQUEST_CODE_DISARM,
                ),
            )

            PttState.RECORDING -> listOf(
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_send,
                    labelText = null,
                    action = PttForegroundService.ACTION_TOGGLE_PTT,
                    requestCode = REQUEST_CODE_TOGGLE,
                ),
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_stage,
                    labelText = null,
                    action = PttForegroundService.ACTION_STAGE_CAPTURE,
                    requestCode = REQUEST_CODE_STAGE,
                ),
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_discard,
                    labelText = null,
                    action = PttForegroundService.ACTION_DISCARD_CAPTURE,
                    requestCode = REQUEST_CODE_DISCARD,
                ),
            )

            PttState.TRANSCRIBING_SEND,
            PttState.TRANSCRIBING_STAGE,
            PttState.WAITING_AGENT,
            -> listOf(
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_disarm,
                    labelText = null,
                    action = PttForegroundService.ACTION_DISARM,
                    requestCode = REQUEST_CODE_DISARM,
                ),
            )

            PttState.SEND_GRACE -> listOf(
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_undo,
                    labelText = null,
                    action = PttForegroundService.ACTION_PULL_BACK_DRAFT,
                    requestCode = REQUEST_CODE_PULL_BACK,
                ),
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_discard,
                    labelText = null,
                    action = PttForegroundService.ACTION_DISCARD_CAPTURE,
                    requestCode = REQUEST_CODE_DISCARD,
                ),
            )

            PttState.STAGED_DRAFT,
            PttState.STAGED_DRAFT_SPEAKING,
            -> listOf(
                PttNotificationActionSpec(
                    labelRes = if (pttState == PttState.STAGED_DRAFT_SPEAKING) null else R.string.ptt_action_append,
                    labelText = if (pttState == PttState.STAGED_DRAFT_SPEAKING) "Stop" else null,
                    action = PttForegroundService.ACTION_TOGGLE_PTT,
                    requestCode = REQUEST_CODE_TOGGLE,
                ),
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_send,
                    labelText = null,
                    action = PttForegroundService.ACTION_COMMIT_DRAFT,
                    requestCode = REQUEST_CODE_COMMIT_DRAFT,
                ),
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_discard,
                    labelText = null,
                    action = PttForegroundService.ACTION_DISCARD_CAPTURE,
                    requestCode = REQUEST_CODE_DISCARD,
                ),
            )

            PttState.SPEAKING_TTS -> buildList {
                add(
                    PttNotificationActionSpec(
                        labelRes = null,
                        labelText = "Stop",
                        action = PttForegroundService.ACTION_TOGGLE_PTT,
                        requestCode = REQUEST_CODE_TOGGLE,
                    ),
                )
                if (!isStandalonePlayback) {
                    add(
                        PttNotificationActionSpec(
                            labelRes = R.string.ptt_action_disarm,
                            labelText = null,
                            action = PttForegroundService.ACTION_DISARM,
                            requestCode = REQUEST_CODE_DISARM,
                        ),
                    )
                }
            }

            PttState.PAUSED_TTS -> buildList {
                add(
                    PttNotificationActionSpec(
                        labelRes = R.string.ptt_action_resume,
                        labelText = null,
                        action = PttForegroundService.ACTION_RESUME_PLAYBACK,
                        requestCode = REQUEST_CODE_RESUME_PLAYBACK,
                    ),
                )
                add(
                    PttNotificationActionSpec(
                        labelRes = R.string.ptt_action_stop_playback,
                        labelText = null,
                        action = PttForegroundService.ACTION_STOP_PLAYBACK,
                        requestCode = REQUEST_CODE_STOP_PLAYBACK,
                    ),
                )
                if (!isStandalonePlayback) {
                    add(
                        PttNotificationActionSpec(
                            labelRes = R.string.ptt_action_disarm,
                            labelText = null,
                            action = PttForegroundService.ACTION_DISARM,
                            requestCode = REQUEST_CODE_DISARM,
                        ),
                    )
                }
            }

            PttState.PERMISSION_BLOCKED,
            PttState.ERROR,
            -> listOf(
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_arm,
                    labelText = null,
                    action = PttForegroundService.ACTION_ARM,
                    requestCode = REQUEST_CODE_ARM,
                ),
                PttNotificationActionSpec(
                    labelRes = R.string.ptt_action_disarm,
                    labelText = null,
                    action = PttForegroundService.ACTION_DISARM,
                    requestCode = REQUEST_CODE_DISARM,
                ),
            )
        }
    }
}
