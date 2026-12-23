package org.taskplan.server.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.regex.Pattern;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.web.firewall.FirewalledRequest;
import org.springframework.security.web.firewall.HttpFirewall;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.security.web.firewall.StrictHttpFirewall;

/**
 * Lets clients address name ids that contain {@code /} (e.g. {@code host/repo/slot-1}) as one path segment, URL-encoded as
 * {@code host%2Frepo%2Fslot-1}, as PRD-technical.md "HTTP conventions" requires.
 *
 * <p>Two layers reject an encoded slash by default. Tomcat answers 400 before the request reaches Spring, and Spring Security's
 * {@link StrictHttpFirewall} refuses the {@code %} left in the servlet path. Tomcat's pass-through mode keeps {@code %2F} in the
 * path, Spring MVC's path patterns match the encoded segment, and {@code {id}} is decoded by the controller
 * ({@code ResourceController.pathId}). The firewall keeps all its checks, run on a view where {@code %2F} reads as {@code /}.
 */
@Configuration(proxyBeanMethods = false)
class EncodedSlashConfiguration {

    /** Keeps {@code %2F} in the request path instead of rejecting it. */
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> encodedSlashTomcat() {
        // Tomcat's spelling of the pass-through mode; "pass_through" and "PASS_THROUGH" are rejected by this Tomcat.
        return factory ->
                factory.addConnectorCustomizers(connector -> connector.setEncodedSolidusHandling("passthrough"));
    }

    /** The strict firewall, applied to requests whose encoded slashes are read as slashes. */
    @Bean
    HttpFirewall httpFirewall() {
        return new EncodedSlashFirewall();
    }

    /**
     * Runs {@link StrictHttpFirewall}'s checks on the request with {@code %2F} read as {@code /}, so a {@code %} left by the encoded
     * slash does not trip them, and returns the real request, so routing still sees one encoded segment.
     */
    static final class EncodedSlashFirewall extends StrictHttpFirewall {

        private static final Pattern ENCODED_SLASH = Pattern.compile("%2F", Pattern.CASE_INSENSITIVE);

        @Override
        public FirewalledRequest getFirewalledRequest(HttpServletRequest request) throws RequestRejectedException {
            super.getFirewalledRequest(new SlashView(request));
            return new FirewalledRequest(request) {
                @Override
                public void reset() {}
            };
        }

        private static String readAsSlash(String value) {
            return value == null ? null : ENCODED_SLASH.matcher(value).replaceAll("/");
        }

        /** The request as the strict checks should see it: encoded slashes read as slashes. */
        private static final class SlashView extends HttpServletRequestWrapper {

            SlashView(HttpServletRequest request) {
                super(request);
            }

            @Override
            public String getRequestURI() {
                return readAsSlash(super.getRequestURI());
            }

            @Override
            public String getServletPath() {
                return readAsSlash(super.getServletPath());
            }

            @Override
            public String getPathInfo() {
                return readAsSlash(super.getPathInfo());
            }
        }
    }
}
