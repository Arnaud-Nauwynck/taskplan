package org.taskplan.server.api;

import java.io.IOException;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.resource.PathResourceResolver;

/**
 * Serves the built single-page app from {@code classpath:/static/} and falls back to {@code index.html} for client-side
 * routes such as {@code /tasks/x}. Real files are served as usual; API, actuator and MCP paths, and paths that name a
 * file (a dot in the last segment) that does not exist, are never replaced by the index page.
 */
final class SpaFallbackResourceResolver extends PathResourceResolver {

    static final String INDEX_PAGE = "index.html";

    @Override
    protected Resource getResource(String resourcePath, Resource location) throws IOException {
        Resource resource = super.getResource(resourcePath, location);
        if (resource != null) {
            return resource;
        }
        if (!isClientRoute(resourcePath)) {
            return null;
        }
        Resource index = location.createRelative(INDEX_PAGE);
        return index.exists() && index.isReadable() ? index : null;
    }

    /** True for paths that the SPA should handle: not a server-owned prefix and not a missing file. */
    static boolean isClientRoute(String path) {
        String p = path.startsWith("/") ? path.substring(1) : path;
        for (String reserved : new String[] {"api", "actuator", "mcp"}) {
            if (p.equals(reserved) || p.startsWith(reserved + "/")) {
                return false;
            }
        }
        String lastSegment = p.substring(p.lastIndexOf('/') + 1);
        return !lastSegment.contains(".");
    }
}
