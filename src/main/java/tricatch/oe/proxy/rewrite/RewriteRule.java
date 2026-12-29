package tricatch.oe.proxy.rewrite;

import io.github.azagniotov.matcher.AntPathMatcher;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One rule of a rewrite rules document, as {@link RewriteRules#parse} read it.
 *
 * @param label           the rule's {@code name}, or {@code #<n>} (its 1-based position) without one
 * @param line            the 0-based line the rule starts on
 * @param enabled         false when the rule says {@code enabled: false}
 * @param host            the host it matches, lower case: a name, or {@code *.name} for every name below it
 * @param paths           Ant patterns of the path without the query; {@code /**} when the rule names none
 * @param methods         upper-case methods it matches; empty for every method
 * @param urlReplace      find-and-replaces of the request's path and query, in order
 * @param query           query parameter changes, made after them, in order
 * @param requestHeaders  header changes of the request, in order
 * @param requestBody     what the rule does to the request body, or null
 * @param status          the response status to send instead, or null
 * @param delayMs         how long to wait before the response is sent, in milliseconds, or null
 * @param responseHeaders header changes of the response, in order
 * @param responseBody    what the rule does to the response body, or null
 * @param mock            whether the proxy answers itself, without sending the request upstream
 */
public record RewriteRule(String label, int line, boolean enabled, String host, List<String> paths, Set<String> methods,
                          List<Replace> urlReplace, List<QueryOp> query, List<HeaderOp> requestHeaders, Body requestBody,
                          Integer status, Integer delayMs, List<HeaderOp> responseHeaders, Body responseBody, boolean mock) {

    private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher.Builder().build();

    /**
     * A body change: at most one of {@code text} (sent as UTF-8) and {@code file} (an absolute
     * path, read for each message) replaces the body, and {@code replace} then changes the text of
     * that body, or of the original one when neither is set.
     */
    public record Body(String text, String file, List<Replace> replace) {

        public Body {
            replace = replace == null ? List.of() : List.copyOf(replace);
        }

        /** Whether the body is replaced as a whole (text or file). */
        public boolean replacesWhole() {
            return text != null || file != null;
        }
    }

    /**
     * One find-and-replace in a text (a body, or a URL's path and query): every occurrence of {@code find} becomes {@code with}.
     * With {@code regex}, {@code find} is a Java regular expression and {@code with} may refer to
     * its groups ({@code $1}); otherwise both are taken literally.
     */
    public record Replace(String find, String with, boolean regex) {

        /** {@code text} with this replacement made. */
        public String apply(String text) {
            if (regex) return Pattern.compile(find).matcher(text).replaceAll(with);
            return text.replace(find, with);
        }
    }

    /**
     * Whether the rule applies to a request, disabled or not.
     *
     * @param serverName the request's host without the port, lower case
     * @param method     the request method
     * @param path       the request path, without the query
     */
    public boolean matches(String serverName, String method, String path) {
        if (serverName == null || !hostMatches(serverName)) return false;
        if (!methods.isEmpty() && (method == null || !methods.contains(method))) return false;
        for (String p : paths) {
            if (PATH_MATCHER.isMatch(p, path)) return true;
        }
        return false;
    }

    private boolean hostMatches(String serverName) {
        if (host.startsWith("*.")) {
            String parent = host.substring(1); // ".example.com"
            return serverName.length() > parent.length() && serverName.endsWith(parent);
        }
        return serverName.equals(host);
    }
}
