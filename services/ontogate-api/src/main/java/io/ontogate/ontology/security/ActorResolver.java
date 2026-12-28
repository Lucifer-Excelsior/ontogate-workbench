// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ActorResolver {
    private static final Pattern SAFE_ID = Pattern.compile("[\\p{L}\\p{N}._:@/+\\-]{1,256}");
    private final boolean requireHeader;

    public ActorResolver(@Value("${ontology.platform.security.require-actor-header:true}") boolean requireHeader) {
        this.requireHeader = requireHeader;
    }

    public Actor resolve(String actorId, String displayName) {
        VerifiedIdentity trusted = TrustedIdentityContext.current();
        if (trusted != null) {
            return new Actor(trusted.actorId(), trusted.displayName(), trusted.organizationId(), trusted.tenantId());
        }
        if (actorId == null || actorId.isBlank()) {
            if (requireHeader) throw new AccessDeniedException(401, "Authenticated actor header is required");
            actorId = "urn:user:local-owner";
        }
        String normalizedId = actorId.trim();
        if (!SAFE_ID.matcher(normalizedId).matches()) throw new AccessDeniedException(401, "Authenticated actor id is invalid");
        String normalizedName;
        try {
            normalizedName = displayName == null || displayName.isBlank()
                ? normalizedId
                : URLDecoder.decode(displayName.trim(), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalidEncoding) {
            throw new AccessDeniedException(401, "Authenticated actor name is invalid");
        }
        if (normalizedName.isBlank() || normalizedName.length() > 256 || normalizedName.chars().anyMatch(Character::isISOControl))
            throw new AccessDeniedException(401, "Authenticated actor name is invalid");
        return new Actor(normalizedId, normalizedName);
    }
}
