package tricatch.oe.proxy.util;

import tricatch.oe.proxy.cfg.attr.VirtualDomain;
import tricatch.oe.proxy.cfg.attr.VirtualLocation;
import tricatch.oe.proxy.server.VirtualHosts;
import tricatch.oe.proxy.server.VirtualPath;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Collections;
import java.util.Comparator;

public class VirtualHostUtil {

    public static VirtualHosts convert(List<VirtualDomain> virtualDomains) throws MalformedURLException {

        if (virtualDomains == null) throw new IllegalArgumentException("'virtual' is required");

        VirtualHosts virtualHosts = new VirtualHosts();

        for (int v = 0; v < virtualDomains.size(); v++) {

            VirtualDomain virtualDomain = virtualDomains.get(v);

            String domain = virtualDomain == null ? null : virtualDomain.getDomain();
            if (domain == null || domain.isBlank()) {
                throw new IllegalArgumentException("virtual[" + v + "].domain is required");
            }

            List<VirtualPath> virtualPathListExact = new ArrayList<>();
            List<VirtualPath> virtualPathListPattern = new ArrayList<>();

            List<VirtualLocation> virtualLocationList = virtualDomain.getLocation();
            if (virtualLocationList == null) {
                throw new IllegalArgumentException("domain '" + domain + "': 'location' is required");
            }
            for (int p = 0; p < virtualLocationList.size(); p++) {

                VirtualLocation virtualLocation = virtualLocationList.get(p);

                if (virtualLocation == null || virtualLocation.getHost() == null || virtualLocation.getHost().isBlank()) {
                    throw new IllegalArgumentException("domain '" + domain + "': location[" + p + "].host is required");
                }
                URL target = URI.create(virtualLocation.getHost()).toURL();
                requireUsable(target, "domain '" + domain + "': location[" + p + "].host '" + virtualLocation.getHost() + "' ");
                List<String> pathList = virtualLocation.getPath();
                if (pathList == null) {
                    throw new IllegalArgumentException("domain '" + domain + "': location[" + p + "].path is required");
                }

                for (int u = 0; u < pathList.size(); u++) {

                    String path = pathList.get(u);
                    if (path == null || path.isBlank()) {
                        throw new IllegalArgumentException("domain '" + domain + "': location[" + p + "].path[" + u + "] is empty");
                    }

                    VirtualPath virtualPath = new VirtualPath();
                    virtualPath.setPath(path);
                    virtualPath.setTarget(target);

                    if( path.contains("*") ){
                        virtualPathListPattern.add(virtualPath);
                    }else{
                        virtualPathListExact.add(virtualPath);
                    }
                }
            }

            // The most specific first: the first that matches is used.
            Comparator<VirtualPath> virtualPathcomparator = new Comparator<VirtualPath>() {
                @Override
                public int compare(VirtualPath o1, VirtualPath o2) {
                    return sortKey(o2.getPath()).compareTo(sortKey(o1.getPath()));
                }
            };

            Collections.sort(virtualPathListExact, virtualPathcomparator);
            Collections.sort(virtualPathListPattern, virtualPathcomparator);
            putBeforeTheirSlash(virtualPathListExact);
            putBeforeTheirSlash(virtualPathListPattern);

            List<VirtualPath> virtualPathList = new ArrayList<>();
            virtualPathList.addAll(virtualPathListExact);
            virtualPathList.addAll(virtualPathListPattern);

            virtualHosts.put(domain, virtualPathList);
        }

        return virtualHosts;
    }

    // "/api/" also matches "/api" (see PathMatcher), so that one has to come before it. Not "/api/**",
    // which matches all that "/api/**/" does.
    private static void putBeforeTheirSlash(List<VirtualPath> paths) {
        for (int i = 0; i < paths.size(); i++) {
            String path = paths.get(i).getPath();
            if (!path.endsWith("/")) continue;
            for (int j = i + 1; j < paths.size(); j++) {
                if (!path.equals(paths.get(j).getPath() + "/") || path.endsWith("**/")) continue;
                paths.add(i++, paths.remove(j));
                break;
            }
        }
    }

    /** A path to be compared by: a wildcard is below every other character, the wider the lower. */
    private static String sortKey(String path) {
        return path.replace("**", "\u0000").replace('*', '\u0001').replace('?', '\u0002');
    }

    private static void requireUsable(URL target, String what) {
        if (!"http".equals(target.getProtocol()) && !"https".equals(target.getProtocol())) {
            throw new IllegalArgumentException(what + "must begin with http:// or https://");
        }
        if (target.getHost() == null || target.getHost().isEmpty()) {
            throw new IllegalArgumentException(what + "names no host");
        }
        if (target.getPort() == 0 || target.getPort() > 65535) {
            throw new IllegalArgumentException(what + "has a port outside 1-65535");
        }
    }
}
