package tricatch.oe.proxy.exception;

import java.io.IOException;
import java.util.List;

/**
 * Thrown when a rewrite rule itself is at fault for a change that cannot be made (its body file cannot
 * be read, its regex names a group that does not exist): the client gets a 502 instead of a message
 * that looks as if the rule had been applied.
 */
public class RewriteFailedException extends IOException {

    private final String code;
    private final List<String> rules;

    public RewriteFailedException(String code, List<String> rules) {
        super("Rewrite rule failed (" + code + "): " + String.join(", ", rules));
        this.code = code;
        this.rules = List.copyOf(rules);
    }

    /** Why: one of {@code RewriteRules.N_*}. */
    public String getCode() {
        return code;
    }

    /** The names of the rules that matched the request, in document order. */
    public List<String> getRules() {
        return rules;
    }
}
