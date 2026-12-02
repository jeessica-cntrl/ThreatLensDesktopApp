package threatlens.backend;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the links inside a message. It only finds and cleans them; judging them is left to the normal URL rules
 * (DetectionService.scoreUrl / evaluateLocal), so a link gets the same score whether it is typed, imported or found in a message.
 * Recognised: http://..., https://... and www.... Plain words such as "e.g." or "file.txt" are NOT links.
 */
public final class UrlExtractor {
    private UrlExtractor() {}

    /** Links per message that are analysed; more are ignored so one message cannot cause hundreds of checks. */
    public static final int MAX_URLS = 10;

    private static final Pattern CANDIDATE = Pattern.compile("(?i)(?<![\\w@.-])(?:https?://|www\\.)[^\\s<>\"`]+");
    private static final String TRAILING = ".,;:!?'’”»…*";

    /** Distinct, cleaned and normalised links in order of appearance (at most MAX_URLS). Empty when the text has none. */
    public static List<String> extract(String text) {
        if (text == null || text.isBlank()) return List.of();
        Set<String> found = new LinkedHashSet<>();
        Set<String> seen = new LinkedHashSet<>();
        Matcher m = CANDIDATE.matcher(text);
        while (m.find() && found.size() < MAX_URLS) {
            String url = normalize(trim(m.group()));
            if (url == null || DetectionService.validateInput(AnalysisItem.Type.URL, url) != null) continue; // not a usable link
            if (seen.add(url.toLowerCase(Locale.ROOT))) found.add(url);
        }
        return new ArrayList<>(found);
    }

    /** Removes punctuation that belongs to the sentence, not to the link: "…/login." "(…)" "…?" etc. */
    static String trim(String s) {
        boolean changed = true;
        while (changed && !s.isEmpty()) {
            changed = false;
            char last = s.charAt(s.length() - 1);
            if (TRAILING.indexOf(last) >= 0) { s = s.substring(0, s.length() - 1); changed = true; }
            else if (last == ')' && count(s, ')') > count(s, '(')) { s = s.substring(0, s.length() - 1); changed = true; }
            else if (last == ']' && count(s, ']') > count(s, '[')) { s = s.substring(0, s.length() - 1); changed = true; }
            else if (last == '}' && count(s, '}') > count(s, '{')) { s = s.substring(0, s.length() - 1); changed = true; }
        }
        return s;
    }

    /** "www.x.com" becomes "https://www.x.com" (the scheme is unknown, HTTPS is assumed); characters java.net.URI rejects are %-encoded. */
    private static String normalize(String s) {
        if (s.regionMatches(true, 0, "www.", 0, 4)) s = "https://" + s;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean strayPercent = c == '%' && !(i + 2 < s.length() && isHex(s.charAt(i + 1)) && isHex(s.charAt(i + 2)));
            if (strayPercent) sb.append("%25");   // "50%off": a bare % would make java.net.URI reject (and so skip) a real link
            else if ("[]{}|^\\".indexOf(c) >= 0) sb.append(String.format("%%%02X", (int) c)); else sb.append(c);
        }
        return sb.toString();
    }

    private static boolean isHex(char c) { return Character.digit(c, 16) >= 0 && c < 128; }

    private static int count(String s, char c) { int n = 0; for (int i = 0; i < s.length(); i++) if (s.charAt(i) == c) n++; return n; }
}
