package org.taskplan.server.security;

import java.time.Instant;

/**
 * A presented credential that resolved to a principal.
 *
 * @param principal who the credential authenticates
 * @param expires when the credential itself ends (a scoped token's {@code exp}, an API key's expiry, an OIDC token's expiry);
 *     null when it has no end. A token issued with this credential may not outlive it.
 */
public record Credential(Principal principal, Instant expires) {}
