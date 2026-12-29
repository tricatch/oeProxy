package tricatch.oe.proxy.rewrite;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * One change of a request's query: sets a parameter ({@code value} not null) or removes it. Both
 * texts are plain, not percent-encoded; the proxy encodes what it writes.
 */
public record QueryOp(String name, String value) {

    /** What a parameter keeps readable besides letters and digits; the rest is percent-encoded. */
    private static final String PLAIN = "-._~/:,@!$'()*?";

    public boolean removes() {
        return value == null;
    }

    /** {@code "name=value"} or {@code "--name"}, or null when it is neither. */
    static QueryOp parse(String s) {
        if (s.startsWith("--")) {
            String name = s.substring(2).strip();
            return name.isEmpty() ? null : new QueryOp(name, null);
        }
        int eq = s.indexOf('=');
        if (eq < 0) return null;
        String name = s.substring(0, eq).strip();
        return name.isEmpty() ? null : new QueryOp(name, s.substring(eq + 1).strip());
    }

    /**
     * {@code target} (path and query) with this change made. Setting replaces the first parameter of
     * the name where it stands and drops its repeats, or adds one at the end. The other parameters
     * stay as they were written.
     */
    String apply(String target) {
        int q = target.indexOf('?');
        String path = q < 0 ? target : target.substring(0, q);
        List<String> out = new ArrayList<>();
        boolean found = false;
        if (q >= 0 && q + 1 < target.length()) {
            for (String part : target.substring(q + 1).split("&", -1)) {
                int eq = part.indexOf('=');
                if (!decoded(eq < 0 ? part : part.substring(0, eq)).equals(name)) {
                    out.add(part);
                } else {
                    if (!found && !removes()) out.add(written());
                    found = true;
                }
            }
        }
        if (!found) {
            if (removes()) return target;
            out.add(written());
        }
        return out.isEmpty() ? path : path + "?" + String.join("&", out);
    }

    private String written() {
        return encoded(name) + "=" + encoded(value);
    }

    private static String decoded(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s; // a stray %: taken as it is written
        }
    }

    private static String encoded(String s) {
        StringBuilder b = new StringBuilder();
        for (byte x : s.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (x & 0xff);
            boolean plain = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || PLAIN.indexOf(c) >= 0;
            if (plain) b.append(c);
            else b.append(String.format("%%%02X", (int) c));
        }
        return b.toString();
    }
}
