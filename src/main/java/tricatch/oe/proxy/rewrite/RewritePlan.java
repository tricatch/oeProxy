package tricatch.oe.proxy.rewrite;

import tricatch.oe.proxy.http.io.HeaderLines;

import java.util.ArrayList;
import java.util.List;

/**
 * What the enabled rules that match one request change, combined in document order: every
 * matching rule's header changes and find-and-replaces apply one after another, and for the status,
 * the delay and a whole body (text or file) the last rule that sets one wins. The find-and-replaces of a
 * message apply to its whole body when one is set, else to the original body.
 */
public final class RewritePlan {

    private final List<String> rules = new ArrayList<>();
    private final List<HeaderOp> requestHeaders = new ArrayList<>();
    private final List<HeaderOp> responseHeaders = new ArrayList<>();
    private final List<RewriteRule.Replace> requestReplace = new ArrayList<>();
    private final List<RewriteRule.Replace> responseReplace = new ArrayList<>();
    private RewriteRule.Body requestWhole;
    private RewriteRule.Body responseWhole;
    private Integer status;
    private Integer delayMs;
    private boolean mock;

    RewritePlan() {}

    void add(RewriteRule rule) {
        rules.add(rule.label());
        if (rule.mock()) mock = true;
        requestHeaders.addAll(rule.requestHeaders());
        responseHeaders.addAll(rule.responseHeaders());
        if (rule.status() != null) status = rule.status();
        if (rule.delayMs() != null) delayMs = rule.delayMs();
        if (rule.requestBody() != null) {
            if (rule.requestBody().replacesWhole()) requestWhole = rule.requestBody();
            requestReplace.addAll(rule.requestBody().replace());
        }
        if (rule.responseBody() != null) {
            if (rule.responseBody().replacesWhole()) responseWhole = rule.responseBody();
            responseReplace.addAll(rule.responseBody().replace());
        }
    }

    /**
     * Whether the proxy answers the request itself (a matching rule says {@code mock: true}): the
     * request is not sent upstream, and the response is this plan's status (200 by default),
     * response headers and whole body (empty without one), with the find-and-replaces applied.
     */
    public boolean mocks() {
        return mock;
    }

    /** The labels of the rules that matched, in document order. */
    public List<String> rules() {
        return List.copyOf(rules);
    }

    /** Whether the request changes: its headers, its body, or its Accept-Encoding for a response body to edit. */
    public boolean changesRequest() {
        return !requestHeaders.isEmpty() || changesRequestBody() || editsResponseBody();
    }

    public boolean changesRequestBody() {
        return requestWhole != null || !requestReplace.isEmpty();
    }

    public boolean changesResponse() {
        return status != null || delayMs != null || !responseHeaders.isEmpty() || changesResponseBody();
    }

    public boolean changesResponseBody() {
        return responseWhole != null || !responseReplace.isEmpty();
    }

    /** Whether the response's own body is needed: it is changed, not replaced as a whole. */
    public boolean editsResponseBody() {
        return responseWhole == null && !responseReplace.isEmpty();
    }

    public List<HeaderOp> requestHeaders() {
        return List.copyOf(requestHeaders);
    }

    public List<HeaderOp> responseHeaders() {
        return List.copyOf(responseHeaders);
    }

    /** The status to send instead, or null. */
    public Integer status() {
        return status;
    }

    /** How long to wait before the response (the upstream's or a mock's) is sent, in milliseconds; 0 for not at all. */
    public int delayMs() {
        return delayMs == null ? 0 : delayMs;
    }

    /** The whole request body to send instead (text or file), or null. */
    public RewriteRule.Body requestWhole() {
        return requestWhole;
    }

    /** The whole response body to send instead (text or file), or null. */
    public RewriteRule.Body responseWhole() {
        return responseWhole;
    }

    public List<RewriteRule.Replace> requestReplace() {
        return List.copyOf(requestReplace);
    }

    public List<RewriteRule.Replace> responseReplace() {
        return List.copyOf(responseReplace);
    }

    /** Applies the request header changes to {@code headers}, in order. */
    public void applyRequestHeaders(HeaderLines headers) {
        for (HeaderOp op : requestHeaders) op.apply(headers);
    }

    /** Applies the response header changes to {@code headers}, in order. */
    public void applyResponseHeaders(HeaderLines headers) {
        for (HeaderOp op : responseHeaders) op.apply(headers);
    }
}
