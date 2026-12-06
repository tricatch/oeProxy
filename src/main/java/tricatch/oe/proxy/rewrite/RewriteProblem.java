package tricatch.oe.proxy.rewrite;

/**
 * One problem of a rewrite rules document.
 *
 * <p>The library knows no UI language, so a problem is a stable {@link #code} (see the constants
 * of {@link RewriteRules}) plus an optional {@link #detail} (the key, header name or YAML message
 * it is about); the embedding application turns them into its own message.
 *
 * @param line   the 0-based line of the document the problem is on (0 when unknown)
 * @param code   what is wrong, one of the {@code RewriteRules.P_*} constants
 * @param detail what it is about, or null
 */
public record RewriteProblem(int line, String code, String detail) {

    @Override
    public String toString() {
        return "line " + (line + 1) + ": " + code + (detail == null ? "" : " (" + detail + ")");
    }
}
