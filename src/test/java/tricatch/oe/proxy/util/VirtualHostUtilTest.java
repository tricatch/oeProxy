package tricatch.oe.proxy.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tricatch.oe.proxy.cfg.attr.VirtualDomain;
import tricatch.oe.proxy.cfg.attr.VirtualLocation;
import tricatch.oe.proxy.server.VirtualPath;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VirtualHostUtilTest {

    private static VirtualLocation location(String host, String... paths) {
        VirtualLocation l = new VirtualLocation();
        l.setHost(host);
        l.setPath(paths == null ? null : Arrays.asList(paths));
        return l;
    }

    private static List<VirtualDomain> domain(String name, VirtualLocation... locations) {
        VirtualDomain d = new VirtualDomain();
        d.setDomain(name);
        d.setLocation(Arrays.asList(locations));
        return List.of(d);
    }

    // The first of the two is the more specific one, whichever is written first.
    @ParameterizedTest
    @CsvSource({
            "/api/*, /api/**", "/*, /**", "/api/v1, /api/v?", "/api/v?, /api/v*", "/api/*.js, /api/*", "/api/*.js, /api/**",
            "/api/v1/**, /api/**", "/api/*/edit, /api/**", "/static/**, /**/*.js", "/**/*.js, /**", "/a, /a*", "/api, /api/", "/api/, /api?", "/api/v1, /api",
            "/api/*, /api/*/", "/api/**/, /api/**", "/api/v1/*, /api/*",
    })
    void theMoreSpecificPathComesFirst(String specific, String wide) throws Exception {
        for (String[] paths : new String[][]{{specific, wide}, {wide, specific}}) {
            assertThat(VirtualHostUtil.convert(domain("a.test", location("http://127.0.0.1", paths))).get("a.test"))
                    .extracting(VirtualPath::getPath).containsExactly(specific, wide);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://127.0.0.1", "http:///x", "http://127.0.0.1:99999", "http://127.0.0.1:0"})
    void aBackendThatCannotBeConnectedTo_isRefused(String host) {
        assertThatThrownBy(() -> VirtualHostUtil.convert(domain("a.test", location(host, "/**"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("a.test").hasMessageContaining(host);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1", "https://[::1]:8443", "http://my_dev:8080", "HTTP://a.test:65535"})
    void aUsableBackend_isAccepted(String host) throws Exception {
        assertThat(VirtualHostUtil.convert(domain("a.test", location(host, "/**")))).containsKey("a.test");
    }

    @Test
    void whatIsMissing_isNamed() {
        assertThatThrownBy(() -> VirtualHostUtil.convert(null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("'virtual'");
        assertThatThrownBy(() -> VirtualHostUtil.convert(Collections.singletonList(null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("virtual[0].domain");
        assertThatThrownBy(() -> VirtualHostUtil.convert(domain(null, location("http://127.0.0.1", "/**"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("virtual[0].domain");
        assertThatThrownBy(() -> VirtualHostUtil.convert(domain("a.test", (VirtualLocation) null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("location[0].host");
        assertThatThrownBy(() -> VirtualHostUtil.convert(domain("a.test", location("http://127.0.0.1", "/", null))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("path[1]");
    }
}
