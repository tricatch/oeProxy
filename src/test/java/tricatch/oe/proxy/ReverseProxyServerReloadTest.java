package tricatch.oe.proxy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

// Virtual hosts loaded on demand (setVirtualHostsLoader) while they change.
class ReverseProxyServerReloadTest {

    private static final Long OWNER = 7L;

    @AfterEach
    void reset() {
        ReverseProxyServer.setVirtualHostsLoader(null);
        ReverseProxyServer.setDefaultOwner(null);
        ReverseProxyServer.clearVirtualHosts(OWNER);
    }

    private static String yaml(String domain) {
        return "virtual:\n  - domain: " + domain + "\n    location:\n      - host: http://127.0.0.1:1\n        path: ['/**']\n";
    }

    /** What two requests get when {@code change} happens while the first one's table is being loaded. */
    private static void changeWhileLoading(AtomicReference<String> saved, Runnable change) throws Exception {
        ReverseProxyServer.setDefaultOwner(OWNER);
        AtomicReference<Runnable> once = new AtomicReference<>(change);
        ReverseProxyServer.setVirtualHostsLoader((owner, ip) -> {
            String read = saved.get();
            Runnable r = once.getAndSet(null);
            if (r != null) r.run();
            return read;
        });
        assertThat(ReverseProxyServer.getVirtualHosts(null, null)).containsOnlyKeys("old.test");
        assertThat(ReverseProxyServer.getVirtualHosts(null, null)).containsOnlyKeys("new.test");
    }

    @Test
    void aSaveWhileLoading_isNotLost() throws Exception {
        AtomicReference<String> saved = new AtomicReference<>(yaml("old.test"));
        changeWhileLoading(saved, () -> {
            saved.set(yaml("new.test"));
            ReverseProxyServer.invalidateVirtualHosts(OWNER);
        });
    }

    @Test
    void aTableSetWhileLoading_isNotReplaced() throws Exception {
        changeWhileLoading(new AtomicReference<>(yaml("old.test")), () -> {
            try {
                ReverseProxyServer.setVirtualHosts(OWNER, yaml("new.test"));
            } catch (java.net.MalformedURLException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void anUnchangedTable_isLoadedOnce() throws Exception {
        ReverseProxyServer.setDefaultOwner(OWNER);
        int[] loads = {0};
        ReverseProxyServer.setVirtualHostsLoader((owner, ip) -> {
            loads[0]++;
            return yaml("a.test");
        });
        ReverseProxyServer.getVirtualHosts(null, null);
        ReverseProxyServer.getVirtualHosts(null, null);
        assertThat(loads[0]).isEqualTo(1);
    }

    @Test
    void anEmptyDocument_clearsTheRoutes() throws Exception {
        ReverseProxyServer.setDefaultOwner(OWNER);
        for (String empty : new String[]{ReverseProxyServer.mergeVhostYaml(java.util.List.of()), "# nothing\n"}) {
            ReverseProxyServer.setVirtualHosts(OWNER, yaml("old.test"));
            ReverseProxyServer.setVirtualHosts(OWNER, empty);
            assertThat(ReverseProxyServer.getVirtualHosts(null, null)).isEmpty();
        }
    }
}
