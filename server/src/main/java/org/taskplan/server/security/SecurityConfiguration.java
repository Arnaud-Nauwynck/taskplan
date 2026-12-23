package org.taskplan.server.security;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.taskplan.server.TaskplanProperties;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.SharedSecrets;
import org.taskplan.server.ratelimit.RateLimitFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * The security filter chain of REST, watch and MCP (PRD-technical.md, "Same authentication filter chain"). The API paths need a
 * bearer token; the health endpoints, the OIDC client settings ({@code GET /api/v1/oidc}) and the UI are public.
 *
 * <p>Dev mode ({@code taskplan.security.no-auth=true}) authenticates every request as {@code user:dev}. It is refused unless
 * {@code server.address} is a loopback address, so it cannot serve the network.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
class SecurityConfiguration {

    /** Name of the dev-mode principal. */
    static final String DEV_USER = "dev";

    /** Where the hash of the bootstrap admin token is kept, under the data directory. */
    static final String BOOTSTRAP_FILE = "security/bootstrap-admin.sha256";

    /** Where the RSA keys that sign scoped tokens are kept, under the data directory. */
    static final String TOKEN_KEYS_FILE = "security/token-signing-keys.jwks";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * Stops Spring Boot from generating a login password: requests authenticate with bearer tokens only, so there are no
     * users to log in as.
     */
    @Bean
    UserDetailsService noLoginUsers() {
        return new InMemoryUserDetailsManager();
    }

    /** The API keys of service accounts, shared with the resource controller that issues them. */
    @Bean
    ApiKeys apiKeys(
            ResourceStore store, Clock clock, TaskplanProperties properties, ObjectProvider<SharedSecrets> shared)
            throws IOException {
        Path file = properties.dataDir().resolve(ApiKeys.PEPPER_FILE);
        SharedSecrets secrets = shared.getIfAvailable();
        return secrets == null ? ApiKeys.open(store, clock, file) : ApiKeys.open(store, clock, file, secrets);
    }

    /**
     * Issues and verifies scoped tokens, signed with the server keys (created on the first start) kept under the data
     * directory, or shared through the database.
     */
    @Bean
    ScopedTokens scopedTokens(
            ResourceStore store,
            Authorizer authorizer,
            Clock clock,
            TaskplanProperties properties,
            ObjectProvider<SharedSecrets> shared)
            throws IOException {
        Path file = properties.dataDir().resolve(TOKEN_KEYS_FILE);
        SharedSecrets secrets = shared.getIfAvailable();
        TokenSigner signer = secrets == null ? TokenSigner.open(file) : TokenSigner.open(file, secrets);
        return new ScopedTokens(signer, store, authorizer, clock);
    }

    /**
     * The roles and bindings decision point. The bootstrap admin is break-glass: it passes every check whatever the bindings
     * say, so a deployment with all bindings deleted can still be repaired. Dev mode's user is break-glass too, since dev
     * mode has no bindings to grant it anything.
     */
    @Bean
    Authorizer authorizer(ResourceStore store, TaskplanProperties properties) {
        Set<Principal> breakGlass = new HashSet<>();
        breakGlass.add(Principal.user(Authorizer.BREAK_GLASS_ADMIN));
        if (properties.security().noAuth()) {
            breakGlass.add(Principal.user(DEV_USER));
        }
        return new Authorizer(store, breakGlass);
    }

    /** Validates OpenID Connect access tokens; defined only when {@code taskplan.oidc.issuer-uri} is set. */
    @Bean
    @ConditionalOnProperty("taskplan.oidc.issuer-uri")
    OidcAuthenticator oidcAuthenticator(TaskplanProperties properties) {
        return OidcAuthenticator.fromSettings(properties.oidc());
    }

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            TaskplanProperties properties,
            ScopedTokens scopedTokens,
            ApiKeys apiKeys,
            ObjectProvider<OidcAuthenticator> oidc,
            Clock clock,
            ObjectProvider<SharedSecrets> shared,
            @Value("${server.address:}") String serverAddress)
            throws Exception {
        boolean noAuth = properties.security().noAuth();
        checkDevMode(noAuth, serverAddress);
        BearerTokenFilter filter = noAuth
                ? new BearerTokenFilter(null, null, null, null, Principal.user(DEV_USER))
                : new BearerTokenFilter(
                        bootstrapToken(properties, shared.getIfAvailable()),
                        scopedTokens,
                        apiKeys,
                        oidc.getIfAvailable(),
                        null);
        // After the bearer filter, so the principal is known, and before authorization, so a refused request is not
        // evaluated further. It is placed after the anonymous filter, which the bearer filter already precedes.
        RateLimitFilter rateLimit = new RateLimitFilter(properties.rateLimit(), clock);
        return http.csrf(csrf -> csrf.disable())
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests.requestMatchers(
                                "/actuator/health",
                                "/actuator/health/**",
                                "/actuator/info",
                                "/api/v1/oidc",
                                "/api/v1/jwks.json")
                        .permitAll()
                        .requestMatchers("/api/**", "/mcp/**", "/actuator/**")
                        .authenticated()
                        .anyRequest()
                        .permitAll())
                .addFilterBefore(filter, AnonymousAuthenticationFilter.class)
                .addFilterAfter(rateLimit, AnonymousAuthenticationFilter.class)
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        (request, response, failure) -> unauthorized(response, request.getRequestURI())))
                .build();
    }

    /**
     * Refuses dev mode unless the server binds a loopback address. An unset address binds every interface, so it is refused too.
     *
     * @throws IllegalStateException when dev mode is on and {@code address} is not a loopback address
     */
    static void checkDevMode(boolean noAuth, String address) {
        if (noAuth && !isLoopback(address)) {
            throw new IllegalStateException("taskplan.security.no-auth requires server.address to be a loopback address"
                    + " such as 127.0.0.1; got '" + address + "'");
        }
    }

    static boolean isLoopback(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(address.strip()).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static BootstrapAdminToken bootstrapToken(TaskplanProperties properties, SharedSecrets secrets) {
        Path file = properties.dataDir().resolve(BOOTSTRAP_FILE);
        String configured = properties.security().bootstrapToken();
        try {
            return secrets == null
                    ? BootstrapAdminToken.initialise(file, configured, System.err)
                    : BootstrapAdminToken.initialise(file, configured, System.err, secrets);
        } catch (IOException e) {
            throw new IllegalStateException("cannot initialise the bootstrap admin token", e);
        }
    }

    /** The RFC 9457 body of a missing or invalid token, with the taskplan {@code code}. */
    private static void unauthorized(HttpServletResponse response, String path) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "urn:taskplan:error:" + ErrorCode.UNAUTHORIZED.code());
        body.put("title", ErrorCode.UNAUTHORIZED.title());
        body.put("status", 401);
        body.put("detail", "authentication required: send a valid bearer token");
        body.put("instance", path);
        body.put("code", ErrorCode.UNAUTHORIZED.code());
        response.setStatus(401);
        response.setContentType("application/problem+json");
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        response.getOutputStream().write(JSON.writeValueAsBytes(body));
    }
}
