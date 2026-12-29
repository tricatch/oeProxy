package tricatch.oe.proxy.rewrite;

import org.junit.jupiter.api.Test;
import tricatch.oe.proxy.http.io.ByteBuffer;
import tricatch.oe.proxy.http.io.HeaderLines;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RewriteRulesTest {

    private static List<String> codes(String yaml) {
        return RewriteRules.problems(yaml).stream().map(RewriteProblem::code).toList();
    }

    @Test
    void aBlankOrCommentOnlyDocument_hasNoRules() {
        assertThat(RewriteRules.problems("")).isEmpty();
        assertThat(RewriteRules.problems("# nothing yet\n")).isEmpty();
        assertThat(RewriteRules.parse("  ")).isSameAs(RewriteRules.NONE);
        assertThat(RewriteRules.parse("# x\n").isEmpty()).isTrue();
    }

    @Test
    void aFullRule_isRead() {
        RewriteRules rules = RewriteRules.parse("""
                - name: users mock
                  match:
                    host: API.Example.com
                    path: [ /v1/users/**, /v2/users ]
                    method: [ get, POST ]
                  request:
                    header:
                      - "X-Debug: 1"
                      - "--Cookie"
                  response:
                    status: 201
                    delay: 1500
                    header: [ "--Content-Security-Policy" ]
                    body:
                      text: |
                        {"users": []}
                """);
        RewriteRule r = rules.rules().get(0);
        assertThat(r.label()).isEqualTo("users mock");
        assertThat(r.enabled()).isTrue();
        assertThat(r.host()).isEqualTo("api.example.com");
        assertThat(r.paths()).containsExactly("/v1/users/**", "/v2/users");
        assertThat(r.methods()).containsExactly("GET", "POST");
        assertThat(r.requestHeaders()).containsExactly(new HeaderOp("X-Debug", "1"), new HeaderOp("Cookie", null));
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.delayMs()).isEqualTo(1500);
        assertThat(r.responseHeaders()).containsExactly(new HeaderOp("Content-Security-Policy", null));
        assertThat(r.responseBody()).isEqualTo(new RewriteRule.Body("{\"users\": []}\n", null, null));
    }

    @Test
    void theProblemsAreReportedOnTheirLines() {
        List<RewriteProblem> p = RewriteRules.problems("""
                - match:
                    host: a.com
                  response:
                    status: 99
                    colour: red
                """);
        assertThat(p).containsExactly(
                new RewriteProblem(4, RewriteRules.P_KEY_UNKNOWN, "colour"),
                new RewriteProblem(3, RewriteRules.P_STATUS_INVALID, null));
    }

    private static String url(String request, String target) {
        return RewriteRules.parse("- { match: { host: a.com }, request: " + request + " }").plan("a.com", "GET", target).applyUrl(target);
    }

    @Test
    void theQuery_isSetAndRemoved_leavingTheRestAsWritten() {
        assertThat(url("{ query: [ 'debug=1' ] }", "/a")).isEqualTo("/a?debug=1");
        assertThat(url("{ query: [ 'debug=1' ] }", "/a?")).isEqualTo("/a?debug=1");
        assertThat(url("{ query: [ 'b=2' ] }", "/a?a=%7e&b=1&c&b=3&d=x+y")).isEqualTo("/a?a=%7e&b=2&c&d=x+y");
        assertThat(url("{ query: [ '--b' ] }", "/a?b=1&c=2&b")).isEqualTo("/a?c=2");
        assertThat(url("{ query: [ '--b' ] }", "/a?b=1")).isEqualTo("/a");
        assertThat(url("{ query: [ '--b' ] }", "/a?c=100%")).isEqualTo("/a?c=100%");
        assertThat(url("{ query: [ 'q=' ] }", "/a?q=1")).isEqualTo("/a?q=");
        assertThat(url("{ query: [ '검색=가 &+%=#' ] }", "/a?%EA%B2%80%EC%83%89=1"))
                .isEqualTo("/a?%EA%B2%80%EC%83%89=%EA%B0%80%20%26%2B%25%3D%23");
    }

    @Test
    void theUrl_isReplaced_beforeTheQuery_ruleByRule() {
        assertThat(url("{ url: { replace: [ { find: /v1/, with: /v2/ } ] }, query: [ 'a=2' ] }", "/v1/x?a=1")).isEqualTo("/v2/x?a=2");
        assertThat(url("{ url: { replace: [ { find: '^/u/([0-9]+)', with: '/users?id=$1', regex: true } ] } }", "/u/7")).isEqualTo("/users?id=7");
        // Nothing a replacement writes can end the request line.
        assertThat(url("{ url: { replace: [ { find: x, with: \"가 \\r\\n#\" } ] } }", "/x")).isEqualTo("/%EA%B0%80%20%0D%0A%23");
        RewriteRules two = RewriteRules.parse("""
                - { match: { host: a.com }, request: { query: [ 'v=1' ] } }
                - { match: { host: a.com }, request: { url: { replace: [ { find: 'v=1', with: 'v=2' } ] } } }
                """);
        assertThat(two.plan("a.com", "GET", "/").applyUrl("/")).isEqualTo("/?v=2");
        assertThat(two.plan("a.com", "GET", "/").changesRequest()).isTrue();
    }

    @Test
    void urlAndQueryMistakes_haveTheirCodes() {
        assertThat(codes("- { match: { host: a.com }, request: { url: /v2 } }")).containsExactly(RewriteRules.P_SECTION_MAP);
        assertThat(codes("- { match: { host: a.com }, request: { url: {} } }")).containsExactly(RewriteRules.P_URL_REPLACE);
        assertThat(codes("- { match: { host: a.com }, request: { url: { replace: [ { find: '(', with: a, regex: true } ] } } }")).containsExactly(RewriteRules.P_REGEX_INVALID);
        assertThat(codes("- { match: { host: a.com }, request: { query: 'a=1' } }")).containsExactly(RewriteRules.P_QUERY_LIST);
        for (String bad : List.of("a", "'=1'", "'--'", "{ a: 1 }", "1")) {
            assertThat(codes("- { match: { host: a.com }, request: { query: [ " + bad + " ] } }")).as(bad).containsExactly(RewriteRules.P_QUERY_INVALID);
        }
        assertThat(codes("- { match: { host: a.com }, request: { query: [] } }")).containsExactly(RewriteRules.P_RULE_NO_ACTION);
    }

    @Test
    void aDelay_isANumberOfMilliseconds_andAnActionOfItsOwn() {
        for (String ok : List.of("1", "3000", "120000")) {
            assertThat(codes("- { match: { host: a.com }, response: { delay: " + ok + " } }")).as(ok).isEmpty();
        }
        for (String bad : List.of("0", "-5", "120001", "'3000'", "1.5", "3s", "true", "99999999999")) {
            assertThat(codes("- { match: { host: a.com }, response: { delay: " + bad + " } }")).as(bad)
                    .containsExactly(RewriteRules.P_DELAY_INVALID);
        }
    }

    @Test
    void theLastDelay_wins() {
        RewriteRules rules = RewriteRules.parse("""
                - { match: { host: a.com }, response: { delay: 500 } }
                - { match: { host: a.com }, response: { status: 503 } }
                - { match: { host: a.com, path: /slow }, response: { delay: 100 } }
                """);
        assertThat(rules.plan("a.com", "GET", "/").delayMs()).isEqualTo(500);
        assertThat(rules.plan("a.com", "GET", "/").changesResponse()).isTrue();
        assertThat(rules.plan("a.com", "GET", "/slow").delayMs()).isEqualTo(100);
        assertThat(RewriteRules.parse("- { match: { host: a.com }, response: { status: 200 } }").plan("a.com", "GET", "/").delayMs()).isZero();
    }

    @Test
    void eachMistake_hasItsCode() {
        assertThat(codes("a: [")).containsExactly(RewriteRules.P_YAML);
        assertThat(codes("rules: []")).containsExactly(RewriteRules.P_ROOT_LIST);
        assertThat(codes("- just text")).containsExactly(RewriteRules.P_RULE_MAP);
        assertThat(codes("- response: { status: 200 }")).containsExactly(RewriteRules.P_MATCH_REQUIRED);
        assertThat(codes("- { match: { path: /a }, response: { status: 200 } }")).containsExactly(RewriteRules.P_HOST_REQUIRED);
        assertThat(codes("- { match: { host: 'http://a.com' }, response: { status: 200 } }")).containsExactly(RewriteRules.P_HOST_INVALID);
        assertThat(codes("- { match: { host: 10.0.0.1 }, response: { status: 200 } }")).containsExactly(RewriteRules.P_HOST_INVALID);
        assertThat(codes("- { match: { host: a.com, path: v1 }, response: { status: 200 } }")).containsExactly(RewriteRules.P_PATH_INVALID);
        assertThat(codes("- { match: { host: a.com, method: 'G T' }, response: { status: 200 } }")).containsExactly(RewriteRules.P_METHOD_INVALID);
        assertThat(codes("- { name: '', match: { host: a.com }, response: { status: 200 } }")).containsExactly(RewriteRules.P_NAME_TEXT);
        assertThat(codes("- { enabled: maybe, match: { host: a.com }, response: { status: 200 } }")).containsExactly(RewriteRules.P_ENABLED_BOOL);
        assertThat(codes("- { match: { host: a.com } }")).containsExactly(RewriteRules.P_RULE_NO_ACTION);
        assertThat(codes("- match: { host: a.com }\n  request:\n  response:\n    header:\n"))
                .as("empty sections").containsExactly(RewriteRules.P_RULE_NO_ACTION);
        assertThat(codes("- { match: { host: a.com }, request: [] }")).containsExactly(RewriteRules.P_SECTION_MAP);
        assertThat(codes("- { match: { host: a.com }, request: { header: 'X: 1' } }")).containsExactly(RewriteRules.P_HEADER_LIST);
        assertThat(codes("- { match: { host: a.com }, request: { header: [ 'no colon' ] } }")).containsExactly(RewriteRules.P_HEADER_INVALID);
        assertThat(codes("- { match: { host: a.com }, request: { header: [ \"X: a\\r\\nY: b\" ] } }")).containsExactly(RewriteRules.P_HEADER_INVALID);
        assertThat(codes("- { match: { host: a.com }, response: { header: [ '--Content-Length' ] } }")).containsExactly(RewriteRules.P_HEADER_PROTECTED);
        assertThat(codes("- { match: { host: a.com }, response: { status: '200' } }")).containsExactly(RewriteRules.P_STATUS_INVALID);
        assertThat(codes("- { match: { host: a.com }, response: { body: { } } }")).containsExactly(RewriteRules.P_BODY_SOURCE);
        assertThat(codes("- { match: { host: a.com }, response: { body: { text: a, file: /b } } }")).containsExactly(RewriteRules.P_BODY_SOURCE);
        assertThat(codes("- { match: { host: a.com }, response: { body: { file: relative/x.json } } }")).containsExactly(RewriteRules.P_FILE_ABSOLUTE);
        assertThat(codes("- { match: { host: a.com, host: b.com }, response: { status: 200 } }")).containsExactly(RewriteRules.P_KEY_DUPLICATE);
    }

    @Test
    void parse_refusesADocumentWithProblems() {
        assertThatThrownBy(() -> RewriteRules.parse("- { match: { host: a.com } }"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(RewriteRules.P_RULE_NO_ACTION);
    }

    @Test
    void matching_byHostPathAndMethod() {
        RewriteRules rules = RewriteRules.parse("""
                - match: { host: '*.example.com', path: /api/**, method: GET }
                  response: { status: 418 }
                """);
        assertThat(rules.plan("x.example.com", "GET", "/api/users?id=1")).isNotNull();
        assertThat(rules.plan("a.b.EXAMPLE.com.", "GET", "/api/")).isNotNull();
        assertThat(rules.plan("example.com", "GET", "/api/users")).as("not below itself").isNull();
        assertThat(rules.plan("x.example.com", "POST", "/api/users")).isNull();
        assertThat(rules.plan("x.example.com", "GET", "/web")).isNull();
    }

    @Test
    void aRuleWithoutPath_matchesEveryPath_andADisabledRuleNothing() {
        RewriteRules rules = RewriteRules.parse("""
                - match: { host: a.com }
                  response: { status: 418 }
                - enabled: false
                  match: { host: b.com }
                  response: { status: 418 }
                """);
        assertThat(rules.plan("a.com", "DELETE", "/any/thing?q")).isNotNull();
        assertThat(rules.plan("b.com", "GET", "/")).isNull();
        assertThat(RewriteRules.parse("- { enabled: false, match: { host: a.com }, response: { status: 418 } }").isEmpty()).isTrue();
    }

    @Test
    void everyMatchingRuleApplies_inOrder_andTheLastStatusAndBodyWin() {
        RewriteRules rules = RewriteRules.parse("""
                - name: first
                  match: { host: a.com }
                  request: { header: [ "X-A: 1", "X-B: 1" ] }
                  response: { status: 201, body: { text: one } }
                - name: second
                  match: { host: a.com, path: /x }
                  request: { header: [ "--X-B", "X-A: 2" ] }
                  response: { status: 202 }
                - name: third
                  match: { host: a.com, path: /x }
                  response: { body: { text: three } }
                """);
        RewritePlan plan = rules.plan("a.com", "GET", "/x");
        assertThat(plan.rules()).containsExactly("first", "second", "third");
        assertThat(plan.status()).isEqualTo(202);
        assertThat(plan.responseWhole().text()).isEqualTo("three");

        HeaderLines headers = new HeaderLines(4);
        headers.add(new ByteBuffer("GET /x HTTP/1.1".getBytes(StandardCharsets.US_ASCII)));
        headers.add(new ByteBuffer("Host: a.com".getBytes(StandardCharsets.US_ASCII)));
        plan.applyRequestHeaders(headers);
        assertThat(headers).extracting(Object::toString).containsExactly("GET /x HTTP/1.1", "Host: a.com", "X-A: 2");
        assertThat(rules.plan("a.com", "GET", "/y").rules()).containsExactly("first");
    }

    @Test
    void bodyReplace_isReadInOrder_andRegexesAreChecked() {
        RewriteRules rules = RewriteRules.parse("""
                - name: r
                  match: { host: a.com }
                  request:
                    body: { replace: [ { find: "a", with: "b" } ] }
                  response:
                    body:
                      replace:
                        - { find: '"admin":false', with: '"admin":true' }
                        - { find: 'id=([0-9]+)', with: 'id=$1-x', regex: true }
                        - { find: 'gone', with: }
                """);
        RewriteRule r = rules.rules().get(0);
        assertThat(r.requestBody().replace()).containsExactly(new RewriteRule.Replace("a", "b", false));
        assertThat(r.responseBody().replacesWhole()).isFalse();
        assertThat(r.responseBody().replace()).hasSize(3);
        String text = "{\"admin\":false} id=42 gone";
        for (RewriteRule.Replace x : r.responseBody().replace()) text = x.apply(text);
        assertThat(text).isEqualTo("{\"admin\":true} id=42-x ");

        RewritePlan plan = rules.plan("a.com", "GET", "/");
        assertThat(plan.editsResponseBody()).isTrue();
        assertThat(plan.changesRequestBody()).isTrue();

        assertThat(RewriteRules.problems("""
                - match: { host: a.com }
                  response:
                    body:
                      replace:
                        - { find: "(", with: x, regex: true }
                        - { find: "", with: x }
                        - { with: x }
                        - plain
                        - { find: a, with: b, regex: maybe }
                """).stream().map(p -> p.line() + " " + p.code()).toList()).containsExactly("4 regex.invalid", "5 replace.item", "6 replace.item", "7 replace.item", "8 replace.item");
        assertThat(codes("- { match: { host: a.com }, response: { body: { replace: x } } }")).containsExactly("replace.list");
    }

    @Test
    void aWholeBodyAndReplace_combine_andTheLastWholeBodyWins() {
        RewritePlan plan = RewriteRules.parse("""
                - match: { host: a.com }
                  response: { body: { text: "hello world" } }
                - match: { host: a.com }
                  response: { body: { replace: [ { find: world, with: there } ] } }
                """).plan("a.com", "GET", "/");
        assertThat(plan.responseWhole().text()).isEqualTo("hello world");
        assertThat(plan.responseReplace()).hasSize(1);
        assertThat(plan.editsResponseBody()).isFalse();
    }

    @Test
    void mock_isAnActionOnItsOwn_andMustBeABoolean() {
        RewritePlan plan = RewriteRules.parse("- { match: { host: a.com }, response: { mock: true } }").plan("a.com", "GET", "/");
        assertThat(plan.mocks()).isTrue();
        assertThat(plan.status()).isNull();
        assertThat(RewriteRules.parse("- { match: { host: a.com }, response: { mock: false, status: 201 } }")
                .plan("a.com", "GET", "/").mocks()).isFalse();
        assertThat(codes("- { match: { host: a.com }, response: { mock: false } }")).containsExactly(RewriteRules.P_RULE_NO_ACTION);
        assertThat(codes("- { match: { host: a.com }, response: { mock: please } }")).containsExactly(RewriteRules.P_MOCK_BOOL);
        assertThat(RewriteRules.parse("- { enabled: yes, match: { host: a.com }, response: { status: 201 } }").isEmpty()).isFalse();
    }
}
