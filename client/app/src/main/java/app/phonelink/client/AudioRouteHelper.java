package app.phonelink.client;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.util.List;

/**
 * Callers only record the desired state; a single background thread applies the latest state to AudioManager.
 * AudioManager routing calls are synchronous binder calls that may block for seconds inside AudioService,
 * so they must never run on the main thread or the WebView JS bridge thread.
 */
final class AudioRouteHelper {
    private static final String TAG = "PhoneLinkAudio";
    /** WebView/Chromium may re-route when WebRTC opens its AudioTrack, so check the route once more afterwards. */
    private static final long RECHECK_DELAY_MS = 600;
    private static final int[] HEADSET_FIRST = {
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
    };
    private static final int[] SPEAKER_ONLY = {AudioDeviceInfo.TYPE_BUILTIN_SPEAKER};

    private static volatile boolean ringing = false;
    private static volatile boolean callAudioActive = false;
    private static volatile boolean desiredSpeakerOn = false;

    private static Handler handler;
    private static Runnable applyTask;

    // Only touched on the audio route thread.
    private static AudioFocusRequest ringtoneFocusRequest = null;
    private static int requestedDeviceId = -1;

    static boolean isSpeakerOn() {
        return desiredSpeakerOn;
    }

    /** Route the incoming call ringtone through the main loudspeaker unless a call is already using the audio route. */
    static void routeForRingtone(Context ctx) {
        ringing = true;
        schedule(ctx);
    }

    /** Ringing ended: go back to the active call route, or to normal audio when idle. */
    static void stopRingtone(Context ctx) {
        ringing = false;
        schedule(ctx);
    }

    /** Ensure normal audio mode when no active call so SMS / notification sounds play via loudspeaker. */
    static void ensureNormalIfIdle(Context ctx) {
        if (!callAudioActive && !ringing) schedule(ctx);
    }

    /** Track WebRTC call audio lifecycle and enforce speaker/earpiece routing. */
    static void setCallAudioActive(Context ctx, boolean active) {
        if (!active) desiredSpeakerOn = false;
        callAudioActive = active;
        schedule(ctx);
    }

    /** Toggle speakerphone (免提) vs earpiece/headset during an active call. */
    static void setCallSpeaker(Context ctx, boolean speakerOn) {
        desiredSpeakerOn = speakerOn;
        if (callAudioActive) schedule(ctx);
    }

    private static synchronized void schedule(Context ctx) {
        if (handler == null) {
            Context app = ctx.getApplicationContext();
            HandlerThread thread = new HandlerThread("phonelink-audio-route");
            thread.start();
            handler = new Handler(thread.getLooper());
            applyTask = () -> applyLatest(app);
        }
        // Collapse queued work: every run reads the latest desired state.
        handler.removeCallbacks(applyTask);
        handler.post(applyTask);
        if (callAudioActive) handler.postDelayed(applyTask, RECHECK_DELAY_MS);
    }

    private static void applyLatest(Context ctx) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) return;
        try {
            if (callAudioActive) {
                abandonRingtoneFocus(am);
                if (am.getMode() != AudioManager.MODE_IN_COMMUNICATION) {
                    am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                }
                applyDevice(am, desiredSpeakerOn);
            } else if (ringing) {
                applyDevice(am, true);
                am.setMode(AudioManager.MODE_RINGTONE);
                requestRingtoneFocus(am);
            } else {
                abandonRingtoneFocus(am);
                clearDevice(am);
                am.setMode(AudioManager.MODE_NORMAL);
            }
        } catch (Exception e) {
            Log.w(TAG, "apply audio route failed", e);
        }
    }

    private static void applyDevice(AudioManager am, boolean speakerOn) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            if (am.isSpeakerphoneOn() != speakerOn) am.setSpeakerphoneOn(speakerOn);
            return;
        }
        // Prefer connected Bluetooth / wired headset over earpiece when the speaker is off
        AudioDeviceInfo target = findDevice(am.getAvailableCommunicationDevices(), speakerOn ? SPEAKER_ONLY : HEADSET_FIRST);
        if (target == null) {
            clearDevice(am);
            return;
        }
        AudioDeviceInfo current = am.getCommunicationDevice();
        if (requestedDeviceId == target.getId() && current != null && current.getId() == target.getId()) return;
        requestedDeviceId = am.setCommunicationDevice(target) ? target.getId() : -1;
    }

    private static void clearDevice(AudioManager am) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requestedDeviceId = -1;
            am.clearCommunicationDevice();
        } else {
            am.setSpeakerphoneOn(false);
        }
    }

    private static void requestRingtoneFocus(AudioManager am) {
        if (ringtoneFocusRequest != null) return;
        AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build();
        ringtoneFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .build();
        am.requestAudioFocus(ringtoneFocusRequest);
    }

    private static void abandonRingtoneFocus(AudioManager am) {
        if (ringtoneFocusRequest == null) return;
        am.abandonAudioFocusRequest(ringtoneFocusRequest);
        ringtoneFocusRequest = null;
    }

    private static AudioDeviceInfo findDevice(List<AudioDeviceInfo> devices, int[] preferredTypes) {
        for (int type : preferredTypes) {
            for (AudioDeviceInfo d : devices) {
                if (d.getType() == type) return d;
            }
        }
        return null;
    }
}
