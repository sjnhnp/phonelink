public class AudioPolicyRouteTest {
    public static void main(String[] args) {
        String android12 = ""
            + "- Output 69 dump:\n"
            + " Flags 00010000\n"
            + " Devices: {type:0x10000,address:}\n"
            + " AudioTrack Clients:\n"
            + "  Client 1:\n"
            + "   Session Id: 42\n"
            + "   - State: Active\n"
            + " AudioTrack active\n";

        AudioPolicyRoute r12 = AudioPolicyRoute.find(android12, 42);
        if (r12.output != 69 || !r12.injectable()) {
            throw new AssertionError("Android 12 INCALL_MUSIC route failed: out=" + r12.output + " flags=" + Integer.toHexString(r12.flags));
        }

        String hyperos13 = ""
            + "  4. Port ID: 14; I/O handle: 69; Latency: 50; 0x80000000 (AUDIO_OUTPUT_FLAG_INCALL_MUSIC)\n"
            + "     AUDIO_FORMAT_PCM_16_BIT; 48000; Channel mask: 0x3\n"
            + "     Devices: {AUDIO_DEVICE_OUT_TELEPHONY_TX, @:}\n"
            + "     Global active count: 1\n"
            + "   - AudioTrack clients (1):\n"
            + "      1. Port ID: 31; Session ID: 73; uid 10112; State: Active\n"
            + "         AUDIO_FORMAT_PCM_16_BIT; 16000; Channel mask: 0x3\n"
            + " Inputs (0):\n";

        AudioPolicyRoute r13 = AudioPolicyRoute.find(hyperos13, 73);
        if (r13.output != 69 || !r13.injectable()) {
            throw new AssertionError("HyperOS Android 13 INCALL_MUSIC route failed: out=" + r13.output + " flags=" + Integer.toHexString(r13.flags));
        }

        String inactive13 = hyperos13.replace("State: Active", "State: Inactive");
        AudioPolicyRoute r13Inactive = AudioPolicyRoute.find(inactive13, 73);
        if (r13Inactive.injectable()) {
            throw new AssertionError("Inactive client must not be injectable");
        }

        String mi14 = ""
            + "  5. Port ID: 12; I/O handle: 73; IOProfile name:incall_music; Latency: 40; 0x10001 (AUDIO_OUTPUT_FLAG_DIRECT|AUDIO_OUTPUT_FLAG_INCALL_MUSIC)\n"
            + "     AUDIO_FORMAT_PCM_16_BIT; 16000; Channel mask: 0x3\n"
            + "     Devices: {AUDIO_DEVICE_OUT_TELEPHONY_TX, @:}\n"
            + "     Global active count: 1\n"
            + "   - AudioTrack clients (1):\n"
            + "      1. Port ID: 43; Session ID: 513; uid 10529; State: Active\n"
            + "         AUDIO_FORMAT_PCM_16_BIT; 16000; Channel mask: 0x3\n"
            + " Inputs (0):\n";

        AudioPolicyRoute r14 = AudioPolicyRoute.find(mi14, 513);
        if (r14.output != 73 || !r14.injectable()) {
            throw new AssertionError("Android 14 IOProfile name INCALL_MUSIC route failed: out=" + r14.output + " flags=" + Integer.toHexString(r14.flags));
        }

        System.out.println("AudioPolicyRouteTest PASSED (Android 12 + Android 13 HyperOS + Android 14 IOProfile)");
    }
}
