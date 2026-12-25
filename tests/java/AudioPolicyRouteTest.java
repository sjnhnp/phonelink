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

        AudioPolicyRoute r14Mi = AudioPolicyRoute.find(mi14, 513);
        if (r14Mi.output != 73 || !r14Mi.injectable()) {
            throw new AssertionError("Android 14 IOProfile name INCALL_MUSIC route failed: out=" + r14Mi.output + " flags=" + Integer.toHexString(r14Mi.flags));
        }

        if (!AudioPolicyRoute.hasRoutedIncallMusic(mi14)) {
            throw new AssertionError("Expected routed INCALL_MUSIC for mi14 fixture");
        }

        // Android 11 M2102K1AC: incall_music_uplink IS routed to TELEPHONY_TX
        String android11Routed = ""
            + "    output 13:\n"
            + "    - name: incall_music_uplink\n"
            + "    - flags: 0x80000000 (AUDIO_OUTPUT_FLAG_INCALL_MUSIC)\n"
            + "    - Supported devices:\n"
            + "      Device 1:\n"
            + "      - type: AUDIO_DEVICE_OUT_TELEPHONY_TX\n"
            + "  - inputs:\n";
        if (!AudioPolicyRoute.hasRoutedIncallMusic(android11Routed)) {
            throw new AssertionError("Expected routed INCALL_MUSIC for Android 11 fixture");
        }

        // Android 14 ROM where incall_music is orphaned (no Supported devices) and only voice_tx routes to TELEPHONY_TX
        String android14Orphaned = ""
            + "   - Output MixPorts (11):\n"
            + "      10. \"voice_tx\"; 0x0000 (AUDIO_OUTPUT_FLAG_NONE)\n"
            + "       - Supported devices (1):\n"
            + "        1. Port ID: 11; \"Telephony Tx\"; {AUDIO_DEVICE_OUT_TELEPHONY_TX, @:}\n"
            + "      11. \"incall_music\"; 0x10001 (AUDIO_OUTPUT_FLAG_DIRECT|AUDIO_OUTPUT_FLAG_INCALL_MUSIC)\n"
            + "        - maxOpenCount: 1; curOpenCount: 0\n"
            + "   - Input MixPorts (6):\n"
            + "  4. Port ID: 10; I/O handle: 61; IOProfile name:voice_tx; Latency: 112; 0x0000 (AUDIO_OUTPUT_FLAG_NONE)\n"
            + "     Devices: {AUDIO_DEVICE_OUT_TELEPHONY_TX, @:}\n"
            + "   - AudioTrack clients (1):\n"
            + "      1. Port ID: 43; Session ID: 513; uid 10529; State: Active\n"
            + " Inputs (0):\n";
        if (AudioPolicyRoute.hasRoutedIncallMusic(android14Orphaned)) {
            throw new AssertionError("Orphaned Android 14 incall_music must report false");
        }
        AudioPolicyRoute vtx = AudioPolicyRoute.find(android14Orphaned, 513);
        if (vtx.output != 61 || !vtx.active || !vtx.telephony || vtx.injectable()) {
            throw new AssertionError("Unexpected voice_tx route parse: out=" + vtx.output + " active=" + vtx.active + " tel=" + vtx.telephony);
        }

        // Sony Xperia SOG09 (Android 14) inserts IOProfile name:<name>; between I/O handle and Latency
        String xperia14 = ""
            + "  3. Port ID: 12; I/O handle: 13; IOProfile name:primary output; Latency: 20; 0x2 (AUDIO_OUTPUT_FLAG_PRIMARY)\n"
            + "     AUDIO_FORMAT_PCM_16_BIT; 48000; Channel mask: 0x3\n"
            + "     Devices: {AUDIO_DEVICE_OUT_SPEAKER, @:}\n"
            + "   - AudioTrack clients (1):\n"
            + "      1. Port ID: 40; Session ID: 91; uid 10123; State: Active\n"
            + "  4. Port ID: 38; I/O handle: 77; IOProfile name:incall_music_uplink; Latency: 40; 0x80000000 (AUDIO_OUTPUT_FLAG_INCALL_MUSIC)\n"
            + "     AUDIO_FORMAT_PCM_16_BIT; 48000; Channel mask: 0x3\n"
            + "     Devices: {AUDIO_DEVICE_OUT_TELEPHONY_TX, @:}\n"
            + "     Global active count: 1\n"
            + "   - AudioTrack clients (1):\n"
            + "      1. Port ID: 55; Session ID: 89; uid 10123; State: Active\n"
            + "         AUDIO_FORMAT_PCM_16_BIT; 16000; Channel mask: 0x3\n"
            + " Inputs (0):\n";

        AudioPolicyRoute r14 = AudioPolicyRoute.find(xperia14, 89);
        if (r14.output != 77 || r14.flags != AudioPolicyRoute.INCALL_MUSIC_V13 || !r14.injectable()) {
            throw new AssertionError("Sony Xperia SOG09 Android 14 INCALL_MUSIC route failed: out=" + r14.output + " flags=" + Integer.toHexString(r14.flags));
        }

        AudioPolicyRoute r14Primary = AudioPolicyRoute.find(xperia14, 91);
        if (r14Primary.output != 13 || r14Primary.flags != 0x2 || r14Primary.injectable()) {
            throw new AssertionError("Android 14 non-INCALL_MUSIC route should parse output/flags but not be injectable: out=" + r14Primary.output + " flags=" + Integer.toHexString(r14Primary.flags));
        }

        // Multiple extra semicolon-separated fields between I/O handle and Latency
        String multiField14 = xperia14.replace(
            "IOProfile name:incall_music_uplink;",
            "IOProfile name:incall_music_uplink; HalVersion: 7.1;"
        );
        AudioPolicyRoute r14Multi = AudioPolicyRoute.find(multiField14, 89);
        if (r14Multi.output != 77 || !r14Multi.injectable()) {
            throw new AssertionError("Android 14 multi-field header route failed: out=" + r14Multi.output);
        }

        // MIX 2S Android 14 routed mono-only incall_music MixPort
        String mix2sMonoRouted = ""
            + "   - Output MixPorts (11):\n"
            + "      11. \"incall_music\"; 0x10001 (AUDIO_OUTPUT_FLAG_DIRECT|AUDIO_OUTPUT_FLAG_INCALL_MUSIC)\n"
            + "        - Profiles (1):\n"
            + "           1. \"\"; AUDIO_FORMAT_PCM_16_BIT (0x1)\n"
            + "              sampling rates: 8000, 16000, 48000\n"
            + "              channel masks: 0x0001\n"
            + "        - Supported devices (1):\n"
            + "         1. Port ID: 11; \"Telephony Tx\"; {AUDIO_DEVICE_OUT_TELEPHONY_TX, @:}\n"
            + "   - Input MixPorts (6):\n";
        if (!AudioPolicyRoute.hasRoutedIncallMusic(mix2sMonoRouted) || !AudioPolicyRoute.prefersMonoIncallMusic(mix2sMonoRouted)) {
            throw new AssertionError("Expected MIX 2S routed mono-only incall_music to prefer mono");
        }
        if (AudioPolicyRoute.prefersMonoIncallMusic(android14Orphaned)) {
            throw new AssertionError("Orphaned incall_music must not report prefersMonoIncallMusic");
        }

        System.out.println("AudioPolicyRouteTest PASSED (Android 11/12/13/14 + orphaned/mono incall_music + Xperia SOG09)");
    }
}
