package tricatch.oe.proxy.util;

/**
 * Matches a path with an Ant pattern: {@code ?} is any one character, {@code *} any text and
 * {@code **} any text over any number of directories. A {@code *} at the end stops at a {@code /};
 * one before other text does not.
 *
 * <p>The same answers as io.github.azagniotov:ant-style-path-matcher 1.0.0, which was used before:
 * that one calls itself for every character, so a path of some thousand characters overflowed the
 * stack, and one of many directories could take minutes. This one takes the product of both lengths
 * at most.
 */
public final class PathMatcher {

    private PathMatcher() {}

    public static boolean matches(String pattern, String path) {
        int patternEnd = pattern.length(), pathEnd = path.length();

        // Up to the first '*' there is only one way to match.
        int from = 0;
        for (; from < patternEnd && from < pathEnd && pattern.charAt(from) != '*'; from++) {
            char c = pattern.charAt(from);
            if (c != '?' && c != path.charAt(from)) return false;
        }
        if (from == patternEnd) return from == pathEnd;
        if (from == patternEnd - 2 && pattern.endsWith("**")) return true;

        // rows[i % 4][j]: whether the pattern from i on matches the path from (from + j) on. A row
        // needs those of i + 1 and i + 3 only.
        int length = pathEnd - from;
        boolean[][] rows = new boolean[4][length + 1];
        rows[patternEnd % 4][length] = true;
        for (int i = patternEnd - 1; i >= from; i--) {
            boolean[] row = rows[i % 4];
            boolean[] next = rows[(i + 1) % 4];
            char c = pattern.charAt(i);
            boolean last = i == patternEnd - 1;
            if (c == '*' && last) {
                row[length] = true;
                for (int j = length - 1; j >= 0; j--) row[j] = path.charAt(from + j) != '/' && row[j + 1];
            } else if (c == '*') {
                // "**" may also stand for no directory at all, together with the character after it.
                boolean[] afterNone = pattern.charAt(i + 1) == '*' && patternEnd - i > 2 ? rows[(i + 3) % 4] : null;
                boolean any = false;
                for (int j = length; j >= 0; j--) {
                    any |= next[j];
                    row[j] = any || afterNone != null && afterNone[j];
                }
            } else {
                // The path may lack a '/' that the pattern has at its end, but not before a single '*'.
                row[length] = c == '/' && !(i == patternEnd - 2 && pattern.charAt(i + 1) == '*') && next[length];
                for (int j = length - 1; j >= 0; j--) row[j] = (c == '?' || c == path.charAt(from + j)) && next[j + 1];
            }
        }
        return rows[from % 4][0];
    }
}
