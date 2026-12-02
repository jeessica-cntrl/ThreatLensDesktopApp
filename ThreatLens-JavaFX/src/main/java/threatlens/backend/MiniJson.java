package threatlens.backend;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Just enough JSON handling for the two optional services, so the project needs no extra library. */
final class MiniJson {
    private MiniJson() {}

    static String escape(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> { if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c); }
            }
        }
        return sb.append('"').toString();
    }

    /** Value of the first string field with this name, or null. */
    static String string(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? unescape(m.group(1)) : null;
    }

    /** Integer field {@code key} inside the first object named {@code objectKey}, or -1. */
    static int intIn(String json, String objectKey, String key) {
        Matcher o = Pattern.compile("\"" + Pattern.quote(objectKey) + "\"\\s*:\\s*\\{([^}]*)\\}").matcher(json);
        if (!o.find()) return -1;
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(o.group(1));
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) { sb.append(c); continue; }
            char n = s.charAt(++i);
            switch (n) {
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> { if (i + 4 < s.length()) { sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; } }
                default -> sb.append(n);
            }
        }
        return sb.toString();
    }
}
