import java.util.regex.*;

/** Match this exact AudioTrack session, not another client's Telephony TX route.
 *  Supports both Android 12 (- Output N dump:) and Android 13+ (Port ID: ...; I/O handle: N;) formats. */
final class AudioPolicyRoute {
    static final int INCALL_MUSIC_V12 = 0x10000;
    static final int INCALL_MUSIC_V13 = 0x80000000;
    final int output, flags;
    final boolean active, telephony, incallMusic;

    AudioPolicyRoute(int output, int flags, boolean active, boolean telephony) {
        this(output, flags, active, telephony, (flags & (INCALL_MUSIC_V12 | INCALL_MUSIC_V13)) != 0);
    }

    AudioPolicyRoute(int output, int flags, boolean active, boolean telephony, boolean incallMusic) {
        this.output = output;
        this.flags = flags;
        this.active = active;
        this.telephony = telephony;
        this.incallMusic = incallMusic;
    }

    boolean injectable() {
        return active && telephony && incallMusic;
    }

    /** Check whether the ROM actually routes any INCALL_MUSIC output/MixPort to TELEPHONY_TX. */
    static boolean hasRoutedIncallMusic(String dump) {
        if (dump == null || dump.isEmpty()) return true;
        Matcher legacy = Pattern.compile("(?m)^- Output \\d+ dump:").matcher(dump);
        while (legacy.find()) {
            int start = legacy.end();
            Matcher boundary = Pattern.compile("(?m)^- Output \\d+ dump:|^Inputs dump:").matcher(dump);
            boundary.region(start, dump.length());
            String block = dump.substring(start, boundary.find() ? boundary.start() : dump.length());
            Matcher flags = Pattern.compile("(?m)^ Flags ([0-9a-fA-F]+)").matcher(block);
            if (!flags.find()) continue;
            int bits = (int) Long.parseLong(flags.group(1), 16);
            boolean incall = (bits & (INCALL_MUSIC_V12 | INCALL_MUSIC_V13)) != 0;
            boolean tel = block.contains("type:0x10000,") || block.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX");
            if (incall && tel) return true;
        }
        Matcher modern = Pattern.compile(
            "(?m)^\\s*\\d+\\. Port ID: \\d+; I/O handle: \\d+;[^\\n]*?\\b0x([0-9a-fA-F]+) \\(([^)]*)\\)"
        ).matcher(dump);
        while (modern.find()) {
            int bits = (int) Long.parseLong(modern.group(1), 16);
            String flagNames = modern.group(2);
            int start = modern.end();
            Matcher boundary = Pattern.compile(
                "(?m)^\\s*\\d+\\. Port ID: \\d+; I/O handle: \\d+;|^\\s*Inputs \\(\\d+\\):|^\\s*Audio Patches"
            ).matcher(dump);
            boundary.region(start, dump.length());
            String block = dump.substring(start, boundary.find() ? boundary.start() : dump.length());
            boolean incall = flagNames.contains("AUDIO_OUTPUT_FLAG_INCALL_MUSIC") || (bits & (INCALL_MUSIC_V12 | INCALL_MUSIC_V13)) != 0;
            boolean tel = block.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX") || block.contains("type:0x10000,");
            if (incall && tel) return true;
        }
        Matcher mixLegacy = Pattern.compile("(?m)^\\s*output \\d+:").matcher(dump);
        while (mixLegacy.find()) {
            int start = mixLegacy.end();
            Matcher boundary = Pattern.compile("(?m)^\\s*output \\d+:|^\\s*- inputs:").matcher(dump);
            boundary.region(start, dump.length());
            String block = dump.substring(start, boundary.find() ? boundary.start() : dump.length());
            if (block.contains("AUDIO_OUTPUT_FLAG_INCALL_MUSIC") && block.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX")) return true;
        }
        Matcher mixModern = Pattern.compile("(?m)^\\s*\\d+\\. \"[^\"]+\"; 0x[0-9a-fA-F]+ \\(([^)]*)\\)").matcher(dump);
        while (mixModern.find()) {
            String flagNames = mixModern.group(1);
            if (!flagNames.contains("AUDIO_OUTPUT_FLAG_INCALL_MUSIC")) continue;
            int start = mixModern.end();
            Matcher boundary = Pattern.compile("(?m)^\\s*\\d+\\. \"[^\"]+\"; 0x|^\\s*- Input MixPorts").matcher(dump);
            boundary.region(start, dump.length());
            String block = dump.substring(start, boundary.find() ? boundary.start() : dump.length());
            if (block.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX")) return true;
        }
        return !dump.contains("AUDIO_OUTPUT_FLAG_INCALL_MUSIC");
    }

    /** Check whether a routed INCALL_MUSIC MixPort only supports MONO (0x0001) and not STEREO (0x0003). */
    static boolean prefersMonoIncallMusic(String dump) {
        if (dump == null || dump.isEmpty()) return false;
        Matcher mixModern = Pattern.compile("(?m)^\\s*\\d+\\. \"[^\"]+\"; 0x[0-9a-fA-F]+ \\(([^)]*)\\)").matcher(dump);
        while (mixModern.find()) {
            String flagNames = mixModern.group(1);
            if (!flagNames.contains("AUDIO_OUTPUT_FLAG_INCALL_MUSIC")) continue;
            int start = mixModern.end();
            Matcher boundary = Pattern.compile("(?m)^\\s*\\d+\\. \"[^\"]+\"; 0x|^\\s*- Input MixPorts").matcher(dump);
            boundary.region(start, dump.length());
            String block = dump.substring(start, boundary.find() ? boundary.start() : dump.length());
            if (!block.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX")) continue;
            boolean hasMono = block.contains("0x0001") || block.contains("AUDIO_CHANNEL_OUT_MONO");
            boolean hasStereo = block.contains("0x0003") || block.contains("AUDIO_CHANNEL_OUT_STEREO");
            if (hasMono && !hasStereo) return true;
        }
        Matcher mixLegacy = Pattern.compile("(?m)^\\s*output \\d+:").matcher(dump);
        while (mixLegacy.find()) {
            int start = mixLegacy.end();
            Matcher boundary = Pattern.compile("(?m)^\\s*output \\d+:|^\\s*- inputs:").matcher(dump);
            boundary.region(start, dump.length());
            String block = dump.substring(start, boundary.find() ? boundary.start() : dump.length());
            if (!block.contains("AUDIO_OUTPUT_FLAG_INCALL_MUSIC") || !block.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX")) continue;
            boolean hasMono = block.contains("0x0001") || block.contains("AUDIO_CHANNEL_OUT_MONO");
            boolean hasStereo = block.contains("0x0003") || block.contains("AUDIO_CHANNEL_OUT_STEREO");
            if (hasMono && !hasStereo) return true;
        }
        return false;
    }

    static AudioPolicyRoute find(String dump, int session) {
        if (dump == null || dump.isEmpty()) return new AudioPolicyRoute(-1, 0, false, false, false);
        AudioPolicyRoute v12 = findLegacy(dump, session);
        if (v12.output >= 0) return v12;
        return findModern(dump, session);
    }

    private static AudioPolicyRoute findLegacy(String dump, int session) {
        Matcher outputs = Pattern.compile("(?m)^- Output (\\d+) dump:").matcher(dump);
        while (outputs.find()) {
            int output = Integer.parseInt(outputs.group(1)), start = outputs.end();
            Matcher boundary = Pattern.compile("(?m)^- Output \\d+ dump:|^Inputs dump:").matcher(dump);
            boundary.region(start, dump.length());
            String block = dump.substring(start, boundary.find() ? boundary.start() : dump.length());
            Matcher flags = Pattern.compile("(?m)^ Flags ([0-9a-fA-F]+)").matcher(block);
            if (!flags.find()) continue;
            int bits = (int) Long.parseLong(flags.group(1), 16);
            int clients = block.indexOf(" AudioTrack Clients:");
            if (clients < 0) continue;
            String table = block.substring(clients);
            int end = table.indexOf(" AudioTrack active");
            if (end >= 0) table = table.substring(0, end);
            for (String client : table.split("(?m)^  Client \\d+:")) {
                if (!Pattern.compile("Session Id: " + session + "\\b").matcher(client).find()) continue;
                boolean tel = block.contains("Devices: {type:0x10000,") || block.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX");
                boolean incall = (bits & (INCALL_MUSIC_V12 | INCALL_MUSIC_V13)) != 0;
                return new AudioPolicyRoute(output, bits, client.contains("- State: Active"), tel, incall);
            }
        }
        return new AudioPolicyRoute(-1, 0, false, false, false);
    }

    private static AudioPolicyRoute findModern(String dump, int session) {
        Matcher outputs = Pattern.compile(
            "(?m)^\\s*\\d+\\. Port ID: \\d+; I/O handle: (\\d+);[^\\n]*?\\b0x([0-9a-fA-F]+) \\(([^)]*)\\)"
        ).matcher(dump);
        while (outputs.find()) {
            int output = Integer.parseInt(outputs.group(1));
            int bits = (int) Long.parseLong(outputs.group(2), 16);
            String flagNames = outputs.group(3);
            int start = outputs.end();
            Matcher boundary = Pattern.compile(
                "(?m)^\\s*\\d+\\. Port ID: \\d+; I/O handle: \\d+;|^\\s*Inputs \\(\\d+\\):|^\\s*Audio Patches"
            ).matcher(dump);
            boundary.region(start, dump.length());
            String block = dump.substring(start, boundary.find() ? boundary.start() : dump.length());
            int clients = block.indexOf("AudioTrack clients");
            if (clients < 0) continue;
            String table = block.substring(clients);
            Matcher clientMatcher = Pattern.compile(
                "(?m)^\\s*\\d+\\. Port ID: \\d+; Session ID: " + session + "\\b[^\\n]*"
            ).matcher(table);
            if (!clientMatcher.find()) continue;
            String clientLine = clientMatcher.group(0);
            boolean active = clientLine.contains("State: Active");
            boolean tel = block.contains("AUDIO_DEVICE_OUT_TELEPHONY_TX") || block.contains("Devices: {type:0x10000,");
            boolean incall = flagNames.contains("AUDIO_OUTPUT_FLAG_INCALL_MUSIC") || (bits & (INCALL_MUSIC_V12 | INCALL_MUSIC_V13)) != 0;
            return new AudioPolicyRoute(output, bits, active, tel, incall);
        }
        return new AudioPolicyRoute(-1, 0, false, false, false);
    }
}
