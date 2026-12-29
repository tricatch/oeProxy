package tricatch.oe.proxy.rewrite;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.StringReader;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Rewrite rules: changes the reverse proxy makes to the requests and responses it relays.
 *
 * <p>A document is a YAML list of rules:
 * <pre>
 * - name: users mock                 # optional, shown where the rule applied
 *   enabled: true                    # optional, true by default
 *   match:
 *     host: api.example.com          # required: a name, or *.example.com for the names below it
 *     path: /v1/users/**             # optional: Ant pattern(s) of the path without the query, /** by default
 *     method: [GET, POST]            # optional: every method by default
 *   request:
 *     url:                           # optional: find-and-replace in the path and query, as they are sent
 *       replace: [ { find: "/v1/", with: "/v2/" } ]
 *     query:                         # optional: after url.replace
 *       - "debug=1"                  # sets the parameter (plain text, the proxy encodes it)
 *       - "--token"                  # removes it
 *     header:
 *       - "X-Debug: 1"               # sets the header
 *       - "--Cookie"                 # removes it
 *     body:                          # optional: as response.body
 *       replace: [ { find: "a", with: "b" } ]
 *   response:
 *     mock: true                     # optional: answer here, without sending the request upstream
 *     status: 200                    # optional: the status to send instead
 *     delay: 3000                    # optional: milliseconds to wait before the response is sent
 *     header:
 *       - "--Content-Security-Policy"
 *     body:                          # optional
 *       text: |                      # the whole body (or file: /abs/path), at most one of them
 *         {"users": []}
 *       replace:                     # find-and-replace in the body's text, in order
 *         - { find: '"admin":false', with: '"admin":true' }
 *         - { find: 'id=(\d+)', with: 'id=$1-test', regex: true }
 * </pre>
 * {@code replace} edits the whole body when the rule sets one, else the original body: the proxy
 * reads it (up to {@link #MAX_BODY}), undoes a gzip or deflate {@code Content-Encoding}, decodes it
 * with the {@code Content-Type} charset (UTF-8 by default) and sends the result uncompressed. A
 * body it cannot edit (larger, another encoding, not text) is sent as it was, with a note. A rule that cannot work at all
 * (a file that cannot be read, a regex group that does not exist) makes the answer a 502.
 * Every enabled rule that matches a request applies, in document order (see {@link RewritePlan}).
 * Rules match the URL as received; a changed one then picks the vhost location. The host stays.
 * The framing headers ({@link #PROTECTED_HEADERS}) cannot be changed: the proxy sets them itself.
 *
 * <p>{@link #problems} checks a document without applying it (for an editor); {@link #parse}
 * reads one that has none. An instance is immutable.
 */
public final class RewriteRules {

    /** No rules: nothing is changed. */
    public static final RewriteRules NONE = new RewriteRules(List.of());

    /** Headers no rule may set or remove: they decide how a message is framed on the connection. */
    public static final Set<String> PROTECTED_HEADERS = Set.of("content-length", "transfer-encoding", "connection", "upgrade");

    // Problem codes (RewriteProblem.code). Stable: applications map them to their own messages.
    /** The text is not valid YAML; the detail is the parser's message. */
    public static final String P_YAML = "yaml";
    /** The document is not a list of rules. */
    public static final String P_ROOT_LIST = "root.list";
    /** A rule is not a mapping. */
    public static final String P_RULE_MAP = "rule.map";
    /** A rule neither changes the request nor the response. */
    public static final String P_RULE_NO_ACTION = "rule.noAction";
    /** A key that is not allowed there; the detail is the key. */
    public static final String P_KEY_UNKNOWN = "key.unknown";
    /** A key given twice; the detail is the key. */
    public static final String P_KEY_DUPLICATE = "key.duplicate";
    /** {@code name} is not a non-empty text. */
    public static final String P_NAME_TEXT = "name.text";
    /** {@code enabled} is not true or false. */
    public static final String P_ENABLED_BOOL = "enabled.bool";
    /** {@code response.mock} is not true or false. */
    public static final String P_MOCK_BOOL = "mock.bool";
    /** {@code match} is missing or not a mapping. */
    public static final String P_MATCH_REQUIRED = "match.required";
    /** {@code match.host} is missing. */
    public static final String P_HOST_REQUIRED = "host.required";
    /** {@code match.host} is not a host name or {@code *.}host name. */
    public static final String P_HOST_INVALID = "host.invalid";
    /** A path pattern does not start with {@code /}. */
    public static final String P_PATH_INVALID = "path.invalid";
    /** A method is not a token of letters. */
    public static final String P_METHOD_INVALID = "method.invalid";
    /** {@code request}, {@code response} or {@code body} is not a mapping. */
    public static final String P_SECTION_MAP = "section.map";
    /** {@code request.url} has no {@code replace}. */
    public static final String P_URL_REPLACE = "url.replace";
    /** {@code request.query} is not a list. */
    public static final String P_QUERY_LIST = "query.list";
    /** A query change is neither {@code "name=value"} nor {@code "--name"}. */
    public static final String P_QUERY_INVALID = "query.invalid";
    /** {@code header} is not a list. */
    public static final String P_HEADER_LIST = "header.list";
    /** A header change is neither {@code "Name: value"} nor {@code "--Name"}. */
    public static final String P_HEADER_INVALID = "header.invalid";
    /** A header change names a protected header; the detail is the name. */
    public static final String P_HEADER_PROTECTED = "header.protected";
    /** {@code status} is not a number from 200 to 599. */
    public static final String P_STATUS_INVALID = "status.invalid";
    /** {@code delay} is not a number of milliseconds from 1 to {@link #MAX_DELAY_MS}. */
    public static final String P_DELAY_INVALID = "delay.invalid";
    /** {@code body} has none of {@code text}, {@code file} and {@code replace}, or both text and file. */
    public static final String P_BODY_SOURCE = "body.source";
    /** {@code body.file} is not an absolute path. */
    public static final String P_FILE_ABSOLUTE = "file.absolute";
    /** {@code body.replace} is not a list. */
    public static final String P_REPLACE_LIST = "replace.list";
    /** A {@code replace} entry is not {@code { find: text, with: text, regex: true|false }} with a non-empty find. */
    public static final String P_REPLACE_ITEM = "replace.item";
    /** A {@code replace} entry's regex does not compile; the detail is why. */
    public static final String P_REGEX_INVALID = "regex.invalid";

    /** The largest body read from a {@code body.file}, or read from a message to edit it. */
    public static final long MAX_BODY = 16L * 1024 * 1024;

    /** The longest {@code response.delay}, in milliseconds. */
    public static final int MAX_DELAY_MS = 120_000;

    // Notes of a REQ_REWRITE or RES_REWRITE event (HttpEvent.getNote()): why a change was not made. Stable codes.
    // The rule itself is at fault for the first five: the client gets a 502 (RewriteFailedException). With the
    // others the message cannot be edited, which says nothing about the rule: it was sent as it was.
    /** The changed URL does not start with {@code /}, or a regex replacement of it failed. */
    public static final String N_URL_FAILED = "url.failed";
    /** {@code body.file} is set but file access is off ({@code ReverseProxyServer.setRewriteFileAccess}). */
    public static final String N_FILE_ACCESS = "file.access";
    /** {@code body.file} is larger than {@link #MAX_BODY}. */
    public static final String N_FILE_SIZE = "file.size";
    /** {@code body.file} could not be read. */
    public static final String N_FILE_READ = "file.read";
    /** A regex replacement failed on a body (a group its {@code with} names does not exist, or it recursed too deeply for the body). */
    public static final String N_REPLACE_FAILED = "replace.failed";
    /** The body to edit is larger than {@link #MAX_BODY}: it was sent as it was. */
    public static final String N_BODY_SIZE = "body.size";
    /** The body to edit has a Content-Encoding other than gzip or deflate: it was sent as it was. */
    public static final String N_BODY_ENCODING = "body.encoding";
    /** The body to edit is not text in its charset: it was sent as it was. */
    public static final String N_BODY_BINARY = "body.binary";
    /** A replacement puts in a character the body's charset does not have: it was sent as it was. */
    public static final String N_BODY_CHARSET = "body.charset";
    /** The body to edit ended before its framing (length or chunks) said: what came was sent as it was. */
    public static final String N_BODY_READ = "body.read";
    /** The body to edit is an event stream (SSE), which may never end: it was sent as it was. */
    public static final String N_BODY_STREAM = "body.stream";
    /** The response has a part of the body to edit only (206, for a Range request): it was sent as it was. */
    public static final String N_BODY_PARTIAL = "body.partial";

    private static final Pattern DOMAIN = Pattern.compile(
            "^(?=.{1,253}$)(?!(?:.*\\.)?[0-9]+$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$");
    /** An HTTP header name (RFC 9110 token). */
    private static final Pattern HEADER_NAME = Pattern.compile("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$");
    private static final Pattern METHOD = Pattern.compile("^[A-Za-z]{1,32}$");

    private static final Set<String> RULE_KEYS = Set.of("name", "enabled", "match", "request", "response");
    private static final Set<String> MATCH_KEYS = Set.of("host", "path", "method");
    private static final Set<String> REQUEST_KEYS = Set.of("url", "query", "header", "body");
    private static final Set<String> URL_KEYS = Set.of("replace");
    private static final Set<String> RESPONSE_KEYS = Set.of("mock", "status", "delay", "header", "body");
    private static final Set<String> BODY_KEYS = Set.of("text", "file", "replace");
    private static final Set<String> REPLACE_KEYS = Set.of("find", "with", "regex");

    private final List<RewriteRule> rules;

    private RewriteRules(List<RewriteRule> rules) {
        this.rules = List.copyOf(rules);
    }

    /** Every rule, enabled or not, in document order. */
    public List<RewriteRule> rules() {
        return rules;
    }

    /** Whether no rule is enabled. */
    public boolean isEmpty() {
        for (RewriteRule r : rules) {
            if (r.enabled()) return false;
        }
        return true;
    }

    /**
     * What the enabled rules change for one request, or null when none matches.
     *
     * @param serverName the request's host without the port, in any case
     * @param method     the request method
     * @param target     the request target (path and query)
     */
    public RewritePlan plan(String serverName, String method, String target) {
        if (serverName == null || rules.isEmpty()) return null;
        String name = serverName.toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        String path = target == null ? "/" : target;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        RewritePlan plan = null;
        for (RewriteRule r : rules) {
            if (!r.enabled() || !r.matches(name, method, path)) continue;
            if (plan == null) plan = new RewritePlan();
            plan.add(r);
        }
        return plan;
    }

    /** The problems of {@code yaml}, in document order; empty when it is valid or blank. */
    public static List<RewriteProblem> problems(String yaml) {
        return new Reader().read(yaml).problems;
    }

    /**
     * The rules of {@code yaml}; {@link #NONE} when it is blank.
     *
     * @throws IllegalArgumentException when it has problems (the message names the first)
     */
    public static RewriteRules parse(String yaml) {
        Reader r = new Reader().read(yaml);
        if (!r.problems.isEmpty()) throw new IllegalArgumentException("rewrite rules: " + r.problems.get(0));
        return r.rules.isEmpty() ? NONE : new RewriteRules(r.rules);
    }

    /** Reads one document, collecting the rules and the problems. */
    private static final class Reader {

        final List<RewriteProblem> problems = new ArrayList<>();
        final List<RewriteRule> rules = new ArrayList<>();

        Reader read(String yaml) {
            if (yaml == null || yaml.isBlank()) return this;
            Node root;
            try {
                LoaderOptions options = new LoaderOptions();
                options.setTagInspector(tag -> false);
                root = new Yaml(new SafeConstructor(options)).compose(new StringReader(yaml));
            } catch (MarkedYAMLException e) {
                Mark m = e.getProblemMark() != null ? e.getProblemMark() : e.getContextMark();
                problems.add(new RewriteProblem(m == null ? 0 : m.getLine(), P_YAML, e.getProblem() != null ? e.getProblem() : e.getMessage()));
                return this;
            } catch (YAMLException e) {
                problems.add(new RewriteProblem(0, P_YAML, e.getMessage()));
                return this;
            }
            if (root == null) return this; // only comments
            if (!(root instanceof SequenceNode list)) {
                problems.add(new RewriteProblem(line(root), P_ROOT_LIST, null));
                return this;
            }
            List<Node> items = list.getValue();
            for (int i = 0; i < items.size(); i++) {
                RewriteRule r = rule(items.get(i), i);
                if (r != null) rules.add(r);
            }
            return this;
        }

        private RewriteRule rule(Node node, int index) {
            if (!(node instanceof MappingNode m)) {
                problem(node, P_RULE_MAP, null);
                return null;
            }
            int before = problems.size();
            Map<String, Node> k = keys(m, RULE_KEYS);

            String label = "#" + (index + 1);
            Node name = k.get("name");
            if (name != null) {
                String s = text(name);
                if (s == null || s.isBlank()) problem(name, P_NAME_TEXT, null);
                else label = s.strip();
            }
            boolean enabled = true;
            Node en = k.get("enabled");
            if (en != null) {
                if (en instanceof ScalarNode s && Tag.BOOL.equals(s.getTag())) enabled = bool(s);
                else problem(en, P_ENABLED_BOOL, null);
            }

            String host = null;
            List<String> paths = List.of("/**");
            Set<String> methods = Set.of();
            Node match = k.get("match");
            if (!(match instanceof MappingNode mm)) {
                problem(match != null ? match : m, P_MATCH_REQUIRED, null);
            } else {
                Map<String, Node> mk = keys(mm, MATCH_KEYS);
                host = host(mk.get("host"), mm);
                Node path = mk.get("path");
                if (path != null) paths = paths(path);
                Node method = mk.get("method");
                if (method != null) methods = methods(method);
            }

            List<RewriteRule.Replace> urlReplace = List.of();
            List<QueryOp> query = List.of();
            List<HeaderOp> reqHeaders = List.of();
            RewriteRule.Body reqBody = null;
            // An empty section ("response:" with every line under it commented out) changes nothing.
            Node request = empty(k.get("request"));
            if (request != null) {
                if (request instanceof MappingNode rm) {
                    Map<String, Node> rk = keys(rm, REQUEST_KEYS);
                    urlReplace = url(rk.get("url"));
                    query = query(rk.get("query"));
                    reqHeaders = headers(rk.get("header"));
                    reqBody = body(rk.get("body"));
                } else {
                    problem(request, P_SECTION_MAP, "request");
                }
            }

            Integer status = null;
            Integer delay = null;
            List<HeaderOp> resHeaders = List.of();
            RewriteRule.Body body = null;
            boolean mock = false;
            Node response = empty(k.get("response"));
            if (response != null) {
                if (response instanceof MappingNode rm) {
                    Map<String, Node> rk = keys(rm, RESPONSE_KEYS);
                    Node mk = rk.get("mock");
                    if (mk != null) {
                        if (mk instanceof ScalarNode s && Tag.BOOL.equals(s.getTag())) mock = bool(s);
                        else problem(mk, P_MOCK_BOOL, null);
                    }
                    status = number(rk.get("status"), 200, 599, P_STATUS_INVALID);
                    delay = number(rk.get("delay"), 1, MAX_DELAY_MS, P_DELAY_INVALID);
                    resHeaders = headers(rk.get("header"));
                    body = body(rk.get("body"));
                } else {
                    problem(response, P_SECTION_MAP, "response");
                }
            }

            if (problems.size() > before) return null;
            if (!mock && urlReplace.isEmpty() && query.isEmpty() && reqHeaders.isEmpty() && reqBody == null && resHeaders.isEmpty() && status == null && delay == null && body == null) {
                problem(m, P_RULE_NO_ACTION, null);
                return null;
            }
            return new RewriteRule(label, line(m), enabled, host, paths, methods, urlReplace, query, reqHeaders, reqBody, status, delay, resHeaders, body, mock);
        }

        /** A YAML 1.1 boolean: true, yes and on (any case) are true. */
        private static boolean bool(ScalarNode s) {
            String v = s.getValue().toLowerCase(Locale.ROOT);
            return v.equals("true") || v.equals("yes") || v.equals("on") || v.equals("y");
        }

        private String host(Node node, Node parent) {
            if (node == null) {
                problem(parent, P_HOST_REQUIRED, null);
                return null;
            }
            String s = text(node);
            if (s == null) {
                problem(node, P_HOST_INVALID, null);
                return null;
            }
            String h = s.strip().toLowerCase(Locale.ROOT);
            if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
            String name = h.startsWith("*.") ? h.substring(2) : h;
            if (!DOMAIN.matcher(name).matches()) {
                problem(node, P_HOST_INVALID, null);
                return null;
            }
            return h;
        }

        private List<String> paths(Node node) {
            List<String> out = new ArrayList<>();
            for (Node e : textList(node)) {
                String s = text(e);
                if (s == null || !s.startsWith("/")) problem(e, P_PATH_INVALID, null);
                else out.add(s);
            }
            return out.isEmpty() ? List.of("/**") : out;
        }

        private Set<String> methods(Node node) {
            Set<String> out = new LinkedHashSet<>();
            for (Node e : textList(node)) {
                String s = text(e);
                if (s == null || !METHOD.matcher(s.strip()).matches()) problem(e, P_METHOD_INVALID, null);
                else out.add(s.strip().toUpperCase(Locale.ROOT));
            }
            return out;
        }

        private List<RewriteRule.Replace> url(Node node) {
            node = empty(node);
            if (node == null) return List.of();
            if (!(node instanceof MappingNode um)) {
                problem(node, P_SECTION_MAP, "url");
                return List.of();
            }
            int before = problems.size();
            Node replace = keys(um, URL_KEYS).get("replace");
            if (replace != null) return replaces(replace);
            if (problems.size() == before) problem(um, P_URL_REPLACE, null);
            return List.of();
        }

        private List<QueryOp> query(Node node) {
            node = empty(node);
            if (node == null) return List.of();
            if (!(node instanceof SequenceNode list)) {
                problem(node, P_QUERY_LIST, null);
                return List.of();
            }
            List<QueryOp> out = new ArrayList<>();
            for (Node e : list.getValue()) {
                String s = text(e);
                QueryOp op = s == null ? null : QueryOp.parse(s);
                if (op == null) problem(e, P_QUERY_INVALID, null);
                else out.add(op);
            }
            return out;
        }

        private List<HeaderOp> headers(Node node) {
            node = empty(node);
            if (node == null) return List.of();
            if (!(node instanceof SequenceNode list)) {
                problem(node, P_HEADER_LIST, null);
                return List.of();
            }
            List<HeaderOp> out = new ArrayList<>();
            for (Node e : list.getValue()) {
                String s = text(e);
                HeaderOp op = s == null ? null : headerOp(s);
                if (op == null) {
                    problem(e, P_HEADER_INVALID, null);
                } else if (PROTECTED_HEADERS.contains(op.name().toLowerCase(Locale.ROOT))) {
                    problem(e, P_HEADER_PROTECTED, op.name());
                } else {
                    out.add(op);
                }
            }
            return out;
        }

        /** The whole number {@code node} holds; null without a node, or with {@code code} reported when it is not one from min to max. */
        private Integer number(Node node, int min, int max, String code) {
            if (node == null) return null;
            if (node instanceof ScalarNode s && Tag.INT.equals(s.getTag())) {
                try {
                    int v = Integer.parseInt(s.getValue());
                    if (v >= min && v <= max) return v;
                } catch (NumberFormatException ignored) {
                    // reported below
                }
            }
            problem(node, code, null);
            return null;
        }

        private RewriteRule.Body body(Node node) {
            node = empty(node);
            if (node == null) return null;
            if (!(node instanceof MappingNode bm)) {
                problem(node, P_SECTION_MAP, "body");
                return null;
            }
            Map<String, Node> bk = keys(bm, BODY_KEYS);
            Node text = bk.get("text");
            Node file = bk.get("file");
            Node replace = bk.get("replace");
            if ((text != null && file != null) || (text == null && file == null && replace == null)) {
                problem(bm, P_BODY_SOURCE, null);
                return null;
            }
            String t = null, f = null;
            if (text != null) {
                // An empty text is an empty body; anything but a string is a mistake.
                if (!(text instanceof ScalarNode s) || !Tag.STR.equals(s.getTag())) {
                    problem(text, P_BODY_SOURCE, null);
                    return null;
                }
                t = s.getValue();
            }
            if (file != null) {
                f = text(file);
                boolean absolute;
                try {
                    absolute = f != null && Path.of(f.strip()).isAbsolute();
                } catch (InvalidPathException e) {
                    absolute = false;
                }
                if (!absolute) {
                    problem(file, P_FILE_ABSOLUTE, null);
                    return null;
                }
                f = f.strip();
            }
            List<RewriteRule.Replace> replaces = replace == null ? List.of() : replaces(replace);
            return new RewriteRule.Body(t, f, replaces);
        }

        private List<RewriteRule.Replace> replaces(Node node) {
            if (!(node instanceof SequenceNode list)) {
                problem(node, P_REPLACE_LIST, null);
                return List.of();
            }
            List<RewriteRule.Replace> out = new ArrayList<>();
            for (Node e : list.getValue()) {
                if (!(e instanceof MappingNode em)) {
                    problem(e, P_REPLACE_ITEM, null);
                    continue;
                }
                int before = problems.size();
                Map<String, Node> ek = keys(em, REPLACE_KEYS);
                Node find = ek.get("find"), with = ek.get("with"), regex = ek.get("regex");
                String fs = find instanceof ScalarNode fn ? fn.getValue() : null;
                String ws = with instanceof ScalarNode wn ? (Tag.NULL.equals(wn.getTag()) ? "" : wn.getValue()) : null;
                boolean re = false;
                if (regex != null) {
                    if (regex instanceof ScalarNode rs && Tag.BOOL.equals(rs.getTag())) {
                        re = bool(rs);
                    } else {
                        problem(regex, P_REPLACE_ITEM, null);
                    }
                }
                if (fs == null || fs.isEmpty() || ws == null) {
                    if (problems.size() == before) problem(em, P_REPLACE_ITEM, null);
                } else if (re) {
                    try {
                        Pattern.compile(fs);
                    } catch (RuntimeException ex) {
                        String why = ex.getMessage() == null ? null : ex.getMessage().lines().findFirst().orElse(null);
                        problem(find, P_REGEX_INVALID, why);
                    }
                }
                if (problems.size() == before) out.add(new RewriteRule.Replace(fs, ws, re));
            }
            return out;
        }

        /** A scalar, or a list of them, as a list of nodes. */
        private List<Node> textList(Node node) {
            return node instanceof SequenceNode s ? s.getValue() : List.of(node);
        }

        /** The entries of {@code m} by key, reporting unknown and repeated keys. */
        private Map<String, Node> keys(MappingNode m, Set<String> allowed) {
            Map<String, Node> map = new HashMap<>();
            for (NodeTuple t : m.getValue()) {
                String k = t.getKeyNode() instanceof ScalarNode s ? s.getValue() : null;
                if (k == null || !allowed.contains(k)) {
                    problem(t.getKeyNode(), P_KEY_UNKNOWN, k == null ? "?" : k);
                } else if (map.putIfAbsent(k, t.getValueNode()) != null) {
                    problem(t.getKeyNode(), P_KEY_DUPLICATE, k);
                }
            }
            return map;
        }

        private void problem(Node node, String code, String detail) {
            problems.add(new RewriteProblem(line(node), code, detail));
        }
    }

    /** {@code "Name: value"} or {@code "--Name"}, or null when it is neither (or would inject a line). */
    static HeaderOp headerOp(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7f) return null;
        }
        if (s.startsWith("--")) {
            String name = s.substring(2).strip();
            return HEADER_NAME.matcher(name).matches() ? new HeaderOp(name, null) : null;
        }
        int colon = s.indexOf(':');
        if (colon <= 0) return null;
        String name = s.substring(0, colon).strip();
        if (!HEADER_NAME.matcher(name).matches()) return null;
        return new HeaderOp(name, s.substring(colon + 1).strip());
    }

    /** Null for a missing or empty ({@code key:} with no value) node, else the node. */
    private static Node empty(Node n) {
        return n instanceof ScalarNode s && Tag.NULL.equals(s.getTag()) ? null : n;
    }

    /** The node's text when it is a string scalar, else null. */
    private static String text(Node n) {
        return n instanceof ScalarNode s && Tag.STR.equals(s.getTag()) ? s.getValue() : null;
    }

    private static int line(Node n) {
        return n == null || n.getStartMark() == null ? 0 : n.getStartMark().getLine();
    }
}
