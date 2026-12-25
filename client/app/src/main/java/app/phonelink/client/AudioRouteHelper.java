package app.phonelink.client;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;

import java.util.List;

final class AudioRouteHelper {
    private static volatile boolean callAudioActive = false;
    private static volatile boolean desiredSpeakerOn = false;
    private static AudioFocusRequest ringtoneFocusRequest = null;

    static boolean isCallAudioActive() {
        return callAudioActive;
    }

    static boolean isSpeakerOn(Context ctx) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) return desiredSpeakerOn;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AudioDeviceInfo dev = am.getCommunicationDevice();
            if (dev != null) {
                return dev.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
            }
        }
        return am.isSpeakerphoneOn() || desiredSpeakerOn;
    }

    /** Ensure incoming call ringtone always routes through the main loudspeaker, never stuck in earpiece. */
    static void routeForRingtone(Context ctx) {
        if (callAudioActive) return;
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice();
            }
            am.setSpeakerphoneOn(true);
            am.setMode(AudioManager.MODE_RINGTONE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
                ringtoneFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs)
                    .build();
                am.requestAudioFocus(ringtoneFocusRequest);
            }
        } catch (Exception ignored) {
        }
    }

    /** Abandon transient ringtone audio focus without disrupting an active call route. */
    static void abandonRingtoneFocus(Context ctx) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && ringtoneFocusRequest != null) {
                am.abandonAudioFocusRequest(ringtoneFocusRequest);
                ringtoneFocusRequest = null;
            }
        } catch (Exception ignored) {
        }
    }

    /** Ensure normal audio mode when no active call so SMS / notification sounds play via loudspeaker. */
    static void ensureNormalIfIdle(Context ctx) {
        if (!callAudioActive) {
            restoreNormal(ctx);
        }
    }

    /** Restore system audio routing back to normal after ringing or call ends. */
    static void restoreNormal(Context ctx) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && ringtoneFocusRequest != null) {
                am.abandonAudioFocusRequest(ringtoneFocusRequest);
                ringtoneFocusRequest = null;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice();
            }
            am.setSpeakerphoneOn(false);
            am.setMode(AudioManager.MODE_NORMAL);
        } catch (Exception ignored) {
        }
    }

    /** Track WebRTC call audio lifecycle and enforce speaker/earpiece routing. */
    static void setCallAudioActive(Context ctx, boolean active) {
        callAudioActive = active;
        if (!active) {
            desiredSpeakerOn = false;
            restoreNormal(ctx);
            return;
        }
        applyCallRoute(ctx, desiredSpeakerOn);
    }

    /** Toggle speakerphone (免提) vs earpiece/headset during an active call. */
    static boolean setCallSpeaker(Context ctx, boolean speakerOn) {
        desiredSpeakerOn = speakerOn;
        if (callAudioActive) {
            return applyCallRoute(ctx, speakerOn);
        }
        return speakerOn;
    }

    private static boolean applyCallRoute(Context ctx, boolean speakerOn) {
        AudioManager am = ctx.getSystemService(AudioManager.class);
        if (am == null) return false;
        try {
            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
                AudioDeviceInfo target = null;
                if (speakerOn) {
                    target = findDevice(devices, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
                } else {
                    // Prefer connected Bluetooth / wired headset over earpiece when turning speaker off
                    target = findDevice(devices, AudioDeviceInfo.TYPE_BLE_HEADSET);
                    if (target == null) target = findDevice(devices, AudioDeviceInfo.TYPE_BLUETOOTH_SCO);
                    if (target == null) target = findDevice(devices, AudioDeviceInfo.TYPE_WIRED_HEADSET);
                    if (target == null) target = findDevice(devices, AudioDeviceInfo.TYPE_USB_HEADSET);
                    if (target == null) target = findDevice(devices, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
                }
                if (target != null) {
                    am.setCommunicationDevice(target);
                }
            }
            am.setSpeakerphoneOn(speakerOn);
            return speakerOn;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static AudioDeviceInfo findDevice(List<AudioDeviceInfo> devices, int type) {
        if (devices == null) return null;
        for (AudioDeviceInfo d : devices) {
            if (d.getType() == type) return d;
        }
        return null;
    }
}
