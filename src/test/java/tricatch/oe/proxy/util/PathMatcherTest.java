package tricatch.oe.proxy.util;

import io.github.azagniotov.matcher.AntPathMatcher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class PathMatcherTest {

    @ParameterizedTest
    @CsvSource({
            "/**, /, true", "/**, /a/b, true", "/*, /a, true", "/*, /a/b, false", "/api/**, /api, true", "/api/**, /api/, true",
            "/api/**, /apix, false", "/api/*, /api, false", "/api/*, /api/, true", "/api/, /api, true", "/api, /api/, false",
            "/**/*.js, /a.js, true", "/**/*.js, /a/b/c.js, true", "/**/*.js, /a/b.css, false", "/v?/x, /v1/x, true", "/v?/x, /v/x, false",
    })
    void patterns(String pattern, String path, boolean matches) {
        assertThat(PathMatcher.matches(pattern, path)).isEqualTo(matches);
    }

    @Test
    void theAnswersAreThoseOfTheLibraryBefore() {
        AntPathMatcher before = new AntPathMatcher.Builder().build();
        Random random = new Random(1);
        int matched = 0;
        for (int n = 0; n < 300_000; n++) {
            String pattern = (n % 2 == 0 ? "/" : "") + text(random, "ab/?**", 8);
            String path = (n % 2 == 0 ? "/" : "") + text(random, "ab//", 9);
            boolean expected = before.isMatch(pattern, path);
            if (expected) matched++;
            assertThat(PathMatcher.matches(pattern, path)).as(pattern + " " + path).isEqualTo(expected);
        }
        assertThat(matched).isGreaterThan(10_000);
    }

    private static String text(Random random, String characters, int max) {
        StringBuilder b = new StringBuilder();
        for (int i = random.nextInt(max + 1); i > 0; i--) b.append(characters.charAt(random.nextInt(characters.length())));
        return b.toString();
    }

    @Test
    void aLongPath_isNoTrouble() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            for (String path : new String[]{"/" + "a".repeat(60_000), "/a".repeat(30_000)}) {
                assertThat(PathMatcher.matches("/**", path)).isTrue();
                assertThat(PathMatcher.matches("/**/*.js", path)).isFalse();
                assertThat(PathMatcher.matches("/**/*.js", path + ".js")).isTrue();
                assertThat(PathMatcher.matches("/**/x/**/y/**/*.js", path)).isFalse();
            }
        });
    }
}
