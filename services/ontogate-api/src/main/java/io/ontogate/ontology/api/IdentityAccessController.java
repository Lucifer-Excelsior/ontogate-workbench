// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.ontogate.ontology.security.Actor;
import io.ontogate.ontology.security.ActorResolver;
import io.ontogate.ontology.security.IdentityAccessService;
import io.ontogate.ontology.security.OrganizationRole;

@RestController
@RequestMapping("/api/v1/auth")
public class IdentityAccessController {
    private final IdentityAccessService identity;
    private final ActorResolver actors;
    private final boolean forceSecureCookie;

    @org.springframework.beans.factory.annotation.Autowired
    public IdentityAccessController(
        IdentityAccessService identity,
        ActorResolver actors,
        @org.springframework.beans.factory.annotation.Value("${ontology.platform.security.deployment-mode:LOCAL}") String deploymentMode
    ) {
        this.identity = identity;
        this.actors = actors;
        this.forceSecureCookie = "PRODUCTION".equalsIgnoreCase(deploymentMode == null ? "" : deploymentMode.trim());
    }

    public IdentityAccessController(IdentityAccessService identity, ActorResolver actors) {
        this(identity, actors, "LOCAL");
    }

    @GetMapping("/status")
    public IdentityAccessService.AuthStatus status() { return identity.status(); }

    @PostMapping("/bootstrap")
    public ResponseEntity<SessionResponse> bootstrap(@Valid @RequestBody BootstrapRequest body, HttpServletRequest request) {
        return session(identity.bootstrap(body.organizationName(), body.organizationSlug(), body.displayName(), body.email(), body.password(), ip(request), request.getHeader("User-Agent")), request);
    }

    @PostMapping("/login")
    public ResponseEntity<SessionResponse> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request) {
        return session(identity.login(body.email(), body.password(), ip(request), request.getHeader("User-Agent")), request);
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName,
        HttpServletRequest request
    ) {
        Actor actor = actors.resolve(actorId, actorName);
        identity.logout(cookie(request), actor);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, expiredCookie(request).toString()).build();
    }

    @GetMapping("/me")
    public IdentityAccessService.IdentityProfile me(
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return identity.profile(actors.resolve(actorId, actorName));
    }

    @GetMapping("/organization/members")
    public List<IdentityAccessService.OrganizationMember> members(
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return identity.members(actors.resolve(actorId, actorName));
    }

    @GetMapping("/sessions")
    public List<IdentityAccessService.SessionView> sessions(
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return identity.sessions(actors.resolve(actorId, actorName));
    }

    @DeleteMapping("/sessions/{sessionId}")
    public ResponseEntity<Void> revokeSession(
        @PathVariable String sessionId,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        identity.revokeSession(actors.resolve(actorId, actorName), sessionId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/organization/audit-events")
    public List<IdentityAccessService.IdentityAuditEvent> auditEvents(
        @RequestParam(defaultValue = "50") int limit,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return identity.auditEvents(actors.resolve(actorId, actorName), limit);
    }

    @PostMapping("/organization/invitations")
    public ResponseEntity<IdentityAccessService.InvitationResult> invite(
        @Valid @RequestBody InvitationRequest body,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return ResponseEntity.status(201).body(identity.invite(actors.resolve(actorId, actorName), body.email(), body.displayName(), body.roles()));
    }

    @GetMapping("/organization/invitations")
    public List<IdentityAccessService.InvitationView> invitations(
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return identity.invitations(actors.resolve(actorId, actorName));
    }

    @DeleteMapping("/organization/invitations/{invitationId}")
    public ResponseEntity<Void> revokeInvitation(
        @PathVariable String invitationId,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        identity.revokeInvitation(actors.resolve(actorId, actorName), invitationId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/invitations/accept")
    public ResponseEntity<SessionResponse> accept(@Valid @RequestBody AcceptInvitationRequest body, HttpServletRequest request) {
        return session(identity.acceptInvitation(body.token(), body.displayName(), body.password(), ip(request), request.getHeader("User-Agent")), request);
    }

    @PatchMapping("/organization/members/{userId}")
    public IdentityAccessService.OrganizationMember updateMember(
        @PathVariable String userId,
        @Valid @RequestBody UpdateMemberRequest body,
        @RequestHeader(value = "X-Actor-Id", required = false) String actorId,
        @RequestHeader(value = "X-Actor-Name", required = false) String actorName
    ) {
        return identity.updateMember(actors.resolve(actorId, actorName), userId, body.status(), body.roles());
    }

    private ResponseEntity<SessionResponse> session(IdentityAccessService.LoginResult result, HttpServletRequest request) {
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, sessionCookie(result.token(), request).toString())
            .body(new SessionResponse(result.expiresAt(), result.identity().actorId(), result.identity().displayName(), result.identity().organizationId(), result.identity().tenantId()));
    }

    private ResponseCookie sessionCookie(String token, HttpServletRequest request) {
        return ResponseCookie.from(identity.sessionCookieName(), token).httpOnly(true).secure(forceSecureCookie || request.isSecure())
            .sameSite("Strict").path("/").maxAge(Duration.ofHours(12)).build();
    }
    private ResponseCookie expiredCookie(HttpServletRequest request) {
        return ResponseCookie.from(identity.sessionCookieName(), "").httpOnly(true).secure(forceSecureCookie || request.isSecure()).sameSite("Strict").path("/").maxAge(Duration.ZERO).build();
    }
    private String cookie(HttpServletRequest request) { if(request.getCookies()==null)return null;for(Cookie cookie:request.getCookies())if(identity.sessionCookieName().equals(cookie.getName()))return cookie.getValue();return null; }
    private static String ip(HttpServletRequest request) { return request.getRemoteAddr(); }

    public record BootstrapRequest(@NotBlank String organizationName,@NotBlank String organizationSlug,@NotBlank String displayName,@Email @NotBlank String email,@NotBlank String password) {}
    public record LoginRequest(@Email @NotBlank String email,@NotBlank String password) {}
    public record InvitationRequest(@Email @NotBlank String email,@NotBlank String displayName,Set<OrganizationRole> roles) {}
    public record AcceptInvitationRequest(@NotBlank String token,@NotBlank String displayName,@NotBlank String password) {}
    public record UpdateMemberRequest(@NotBlank String status,Set<OrganizationRole> roles) {}
    public record SessionResponse(java.time.Instant expiresAt,String actorId,String displayName,String organizationId,String tenantId) {}
}
