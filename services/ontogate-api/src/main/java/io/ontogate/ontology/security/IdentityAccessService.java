// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.ontogate.ontology.persistence.VersionedJsonCodec;

@Service
public class IdentityAccessService {
    public static final String SESSION_COOKIE = "ontogate_session";
    private static final Pattern COOKIE_NAME = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final Pattern SLUG = Pattern.compile("^[a-z][a-z0-9-]{1,62}$");
    private static final Set<String> BLOCKED_PASSWORDS = Set.of(
        "password", "password123", "123456789", "qwerty123", "admin123", "letmein", "changeme"
    );
    private static final Duration SESSION_LIFETIME = Duration.ofHours(12);
    private static final Duration SESSION_IDLE = Duration.ofMinutes(30);
    private static final Duration INVITATION_LIFETIME = Duration.ofDays(7);
    private static final String INVITATION_ROLES_SCHEMA = "identity-invitation-roles/v1";
    private static final TypeReference<List<String>> ROLE_LIST = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final VersionedJsonCodec persistedJson;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);
    private final SecureRandom random = new SecureRandom();
    private final String identityMode;
    private final boolean bootstrapEnabled;
    private final String sessionCookieName;

    public IdentityAccessService(JdbcTemplate jdbc, VersionedJsonCodec persistedJson,
        @Value("${ontology.platform.security.identity-mode:LOCAL}") String identityMode,
        @Value("${ontology.platform.security.bootstrap-enabled:true}") boolean bootstrapEnabled,
        @Value("${ontology.platform.security.session-cookie-name:ontogate_session}") String sessionCookieName) {
        this.jdbc = jdbc;
        this.persistedJson = persistedJson;
        this.identityMode = identityMode.trim().toUpperCase(Locale.ROOT);
        this.bootstrapEnabled = bootstrapEnabled;
        this.sessionCookieName = sessionCookieName == null ? "" : sessionCookieName.trim();
        if (!COOKIE_NAME.matcher(this.sessionCookieName).matches())
            throw new IllegalStateException("Session cookie name must contain 1-64 letters, digits, underscores or hyphens");
    }

    public String sessionCookieName() { return sessionCookieName; }

    public AuthStatus status() {
        Boolean bootstrapped = jdbc.queryForObject("SELECT bootstrapped FROM identity_platform_state WHERE singleton_id=1", Boolean.class);
        return new AuthStatus(identityMode, "SESSION".equals(identityMode) && bootstrapEnabled && !Boolean.TRUE.equals(bootstrapped),
            "SESSION".equals(identityMode), "OIDC".equals(identityMode));
    }

    /** Ensures trusted infrastructure cannot assert a scope unknown to this deployment. */
    public boolean isRegisteredScope(String tenantId, String organizationId) {
        if (tenantId == null || organizationId == null) return false;
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM identity_organizations o JOIN identity_tenants t ON t.id=o.tenant_id " +
            "WHERE t.id=? AND o.id=? AND t.status='ACTIVE' AND o.status='ACTIVE'",
            Integer.class, tenantId, organizationId);
        return count != null && count == 1;
    }

    /** Returns true if a local user or organization membership record exists for this actor and is inactive (e.g. SUSPENDED). */
    public boolean isSuspendedOrInactive(String userId, String organizationId) {
        if (userId == null || userId.isBlank()) return false;
        Boolean inactiveUser = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM identity_users WHERE id = ? AND status <> 'ACTIVE')",
            Boolean.class, userId
        );
        if (Boolean.TRUE.equals(inactiveUser)) return true;
        if (organizationId != null && !organizationId.isBlank()) {
            Boolean inactiveMembership = jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM identity_organization_memberships WHERE organization_id = ? AND user_id = ? AND status <> 'ACTIVE')",
                Boolean.class, organizationId, userId
            );
            if (Boolean.TRUE.equals(inactiveMembership)) return true;
        }
        return false;
    }

    @Transactional
    public LoginResult bootstrap(String organizationName, String organizationSlug, String displayName,
        String email, String password, String ipAddress, String userAgent) {
        if (!bootstrapEnabled || !"SESSION".equals(identityMode)) throw new AccessDeniedException(409, "Platform bootstrap is not available");
        Instant now = Instant.now();
        if (jdbc.update("UPDATE identity_platform_state SET bootstrapped=TRUE,bootstrapped_at=? WHERE singleton_id=1 AND bootstrapped=FALSE", offset(now)) != 1)
            throw new AccessDeniedException(409, "Platform bootstrap is not available");
        String name = required(organizationName, "Organization name", 255);
        String slug = required(organizationSlug, "Organization slug", 63).toLowerCase(Locale.ROOT);
        if (!SLUG.matcher(slug).matches()) throw invalid("Organization slug must start with a letter and use lowercase letters, digits or hyphens");
        String normalizedEmail = email(email);
        validatePassword(password);
        String tenantId = "urn:tenant:" + UUID.randomUUID();
        String organizationId = "urn:organization:" + UUID.randomUUID();
        String userId = "mailto:" + normalizedEmail;
        jdbc.update("INSERT INTO identity_tenants (id,name,slug,status,created_at) VALUES (?,?,?,'ACTIVE',?)",
            tenantId, name, slug, offset(now));
        jdbc.update("INSERT INTO identity_organizations (id,tenant_id,name,slug,status,created_at) VALUES (?,?,?,?,'ACTIVE',?)",
            organizationId, tenantId, name, slug, offset(now));
        insertUser(userId, normalizedEmail, required(displayName, "Display name", 255), password, "LOCAL", now);
        insertMembership(organizationId, userId, Set.of(OrganizationRole.ORGANIZATION_ADMIN, OrganizationRole.SECURITY_AUDITOR), now);
        audit(tenantId, organizationId, "identity.platform.bootstrapped", userId, organizationId, "SUCCESS", "Initial organization and administrator created");
        return issueSession(user(userId), organization(organizationId), ipAddress, userAgent);
    }

    public LoginResult login(String email, String password, String ipAddress, String userAgent) {
        if (!"SESSION".equals(identityMode)) throw new AccessDeniedException(409, "Password login is not enabled for this deployment");
        String normalized = email(email);
        String emailThrottleKey = sha256("email|" + normalized);
        String throttleKey = sha256(normalized + "|" + String.valueOf(trim(ipAddress,128)));
        requireNotThrottled(emailThrottleKey);
        requireNotThrottled(throttleKey);
        UserRecord user = jdbc.query(userSelect() + " WHERE LOWER(email)=LOWER(?)", this::mapUser, normalized)
            .stream().findFirst().orElse(null);
        if (user == null || !"ACTIVE".equals(user.status()) || user.passwordHash() == null || !passwords.matches(password == null ? "" : password, user.passwordHash())) {
            recordLoginFailure(emailThrottleKey, 8);
            recordLoginFailure(throttleKey, 5);
            audit(null, null, "identity.login.failed", null, normalized, "DENIED", "Invalid credentials or inactive account");
            throw new AccessDeniedException(401, "Email or password is incorrect");
        }
        OrganizationRecord organization = jdbc.query(
            "SELECT o.id,o.tenant_id,o.name,o.slug,o.status FROM identity_organizations o " +
            "JOIN identity_organization_memberships m ON m.organization_id=o.id " +
            "WHERE m.user_id=? AND m.status='ACTIVE' AND o.status='ACTIVE' ORDER BY m.joined_at LIMIT 1",
            this::mapOrganization, user.id()).stream().findFirst()
            .orElseThrow(() -> new AccessDeniedException(403, "Account has no active organization membership"));
        jdbc.update("UPDATE identity_users SET last_login_at=?,updated_at=? WHERE id=?", offset(Instant.now()), offset(Instant.now()), user.id());
        jdbc.update("DELETE FROM identity_login_throttles WHERE key_sha256 IN (?, ?)", throttleKey, emailThrottleKey);
        audit(organization.tenantId(), organization.id(), "identity.login.succeeded", user.id(), user.id(), "SUCCESS", "Password authentication succeeded");
        return issueSession(user, organization, ipAddress, userAgent);
    }

    @Transactional
    public VerifiedIdentity authenticateSession(String rawToken) {
        AuthenticatedSession session = authenticateSessionRecord(rawToken);
        return session == null ? null : session.identity();
    }

    /** Package-owned receipt from the real SESSION cookie path, never from Actor or asserted headers. */
    @Transactional
    AuthenticatedSession authenticateSessionRequest(String rawToken) {
        if (!"SESSION".equals(identityMode)) return null;
        return authenticateSessionRecord(rawToken);
    }

    private AuthenticatedSession authenticateSessionRecord(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) return null;
        Instant now = authenticationNow();
        String sessionSelect = "SELECT s.id,s.user_id,s.organization_id,s.tenant_id,s.last_seen_at,s.expires_at,s.idle_expires_at,s.revoked_at," +
            "s.created_at,u.auth_source,o.tenant_id AS organization_tenant_id," +
            "u.display_name,u.status user_status,m.status membership_status,o.status organization_status,t.status tenant_status " +
            "FROM identity_sessions s JOIN identity_users u ON u.id=s.user_id " +
            "JOIN identity_organization_memberships m ON m.organization_id=s.organization_id AND m.user_id=s.user_id " +
            "JOIN identity_organizations o ON o.id=s.organization_id JOIN identity_tenants t ON t.id=s.tenant_id ";
        SessionRecord session = jdbc.query(sessionSelect + "WHERE s.token_sha256=?",
            this::mapSession, sha256(rawToken)).stream().findFirst().orElse(null);
        Instant validationNow = authenticationNow();
        if (session == null || validationNow.isBefore(now) || validationNow.isBefore(session.lastSeenAt())
            || session.revokedAt() != null || !validationNow.isBefore(session.expiresAt()) || !validationNow.isBefore(session.idleExpiresAt())
            || !"ACTIVE".equals(session.userStatus()) || !"ACTIVE".equals(session.membershipStatus())
            || !"ACTIVE".equals(session.organizationStatus()) || !"ACTIVE".equals(session.tenantStatus())
            || !session.tenantId().equals(session.organizationTenantId())) return null;
        if (Duration.between(session.lastSeenAt(), validationNow).toMinutes() >= 1) {
            // Valid only with the caller's Spring-managed READ COMMITTED transaction.
            LockedSession locked = jdbc.query(
                "SELECT last_seen_at,expires_at,idle_expires_at,revoked_at FROM identity_sessions " +
                    "WHERE id=? AND token_sha256=? AND user_id=? AND organization_id=? AND tenant_id=? AND created_at=? FOR UPDATE",
                (rs, row) -> new LockedSession(instant(rs, "last_seen_at"), instant(rs, "expires_at"),
                    instant(rs, "idle_expires_at"), instant(rs, "revoked_at")), session.id(), sha256(rawToken),
                session.userId(), session.organizationId(), session.tenantId(), offset(session.createdAt()))
                .stream().findFirst().orElse(null);
            if (locked == null) return null;
            SessionRecord current = jdbc.query(sessionSelect +
                    "WHERE s.id=? AND s.token_sha256=? AND s.user_id=? AND s.organization_id=? AND s.tenant_id=? AND s.created_at=?",
                this::mapSession, session.id(), sha256(rawToken), session.userId(), session.organizationId(),
                session.tenantId(), offset(session.createdAt())).stream().findFirst().orElse(null);
            if (current == null || !"ACTIVE".equals(current.userStatus()) || !"ACTIVE".equals(current.membershipStatus())
                || !"ACTIVE".equals(current.organizationStatus()) || !"ACTIVE".equals(current.tenantStatus())
                || !current.tenantId().equals(current.organizationTenantId())) return null;
            session = current;
            Instant touchNow = authenticationNow();
            if (locked.revokedAt() != null || !touchNow.isBefore(locked.expiresAt())
                || !touchNow.isBefore(locked.idleExpiresAt())) return null;
            // A backward application clock cannot safely renew this session.
            if (touchNow.isBefore(validationNow) || touchNow.isBefore(locked.lastSeenAt())) return null;
            Instant nextIdle = touchNow.plus(SESSION_IDLE);
            int updated = jdbc.update("UPDATE identity_sessions SET last_seen_at=?,idle_expires_at=? WHERE id=? " +
                "AND revoked_at IS NULL AND expires_at>? AND idle_expires_at>?",
                offset(touchNow), offset(nextIdle), session.id(), offset(touchNow), offset(touchNow));
            if (updated != 1) return null;
        }
        return new AuthenticatedSession(session, now, identityMode);
    }

    // Package-visible so a focused unit test can control only authentication samples.
    Instant authenticationNow() { return Instant.now(); }

    @Transactional
    public void logout(String rawToken, Actor actor) {
        if (rawToken == null || rawToken.isBlank()) return;
        jdbc.update("UPDATE identity_sessions SET revoked_at=? WHERE token_sha256=? AND revoked_at IS NULL", offset(Instant.now()), sha256(rawToken));
        audit(actor.tenantId(), actor.organizationId(), "identity.logout", actor.id(), actor.id(), "SUCCESS", "Current session revoked");
    }

    public IdentityProfile profile(Actor actor) {
        UserRecord user = jdbc.query(userSelect() + " WHERE id=?", this::mapUser, actor.id()).stream().findFirst().orElse(null);
        OrganizationRecord organization = jdbc.query(
            "SELECT id,tenant_id,name,slug,status FROM identity_organizations WHERE id=?", this::mapOrganization,
            actor.organizationId()).stream().findFirst().orElse(null);
        if (user == null) {
            String extracted = actor.id().startsWith("mailto:") ? actor.id().substring("mailto:".length()).trim() : "";
            String email = extracted.isEmpty() ? null : extracted;
            return new IdentityProfile(actor.id(), email, actor.displayName(), "ACTIVE", identityMode,
                actor.organizationId(), organization == null ? actor.organizationId() : organization.name(),
                actor.tenantId(), organizationRoles(actor));
        }
        String email = user.email() == null || user.email().isBlank() ? null : user.email().trim();
        return new IdentityProfile(user.id(), email, user.displayName(), user.status(), user.authSource(),
            actor.organizationId(), organization == null ? actor.organizationId() : organization.name(),
            actor.tenantId(), organizationRoles(actor));
    }

    public List<OrganizationMember> members(Actor actor) {
        requireOrganizationRole(actor, OrganizationRole.ORGANIZATION_ADMIN, OrganizationRole.SECURITY_AUDITOR);
        return jdbc.query(
            "SELECT u.id,u.email,u.display_name,m.status membership_status,u.auth_source,u.last_login_at,m.joined_at " +
            "FROM identity_organization_memberships m JOIN identity_users u ON u.id=m.user_id " +
            "WHERE m.organization_id=? ORDER BY u.display_name,u.email", (rs, row) -> new OrganizationMember(
                rs.getString("id"), rs.getString("email"), rs.getString("display_name"), rs.getString("membership_status"),
                rs.getString("auth_source"), roles(actor.organizationId(), rs.getString("id")),
                instant(rs, "last_login_at"), instant(rs, "joined_at")), actor.organizationId());
    }

    @Transactional
    public InvitationResult invite(Actor actor, String email, String displayName, Set<OrganizationRole> roles) {
        requireOrganizationRole(actor, OrganizationRole.ORGANIZATION_ADMIN);
        String normalizedEmail = email(email);
        Set<OrganizationRole> normalizedRoles = normalizeRoles(roles);
        String rawToken = token();
        String id = "urn:identity-invitation:" + UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.update("INSERT INTO identity_invitations (id,organization_id,email,display_name,token_sha256,roles_json,invited_by,created_at,expires_at) VALUES (?,?,?,?,?,?,?,?,?)",
            id, actor.organizationId(), normalizedEmail, required(displayName, "Display name", 255), sha256(rawToken), writeRoles(normalizedRoles), actor.id(), offset(now), offset(now.plus(INVITATION_LIFETIME)));
        audit(actor.tenantId(), actor.organizationId(), "identity.invitation.created", actor.id(), id, "SUCCESS", "Invitation created for " + normalizedEmail);
        return new InvitationResult(id, rawToken, now.plus(INVITATION_LIFETIME));
    }

    public List<InvitationView> invitations(Actor actor) {
        requireOrganizationRole(actor, OrganizationRole.ORGANIZATION_ADMIN, OrganizationRole.SECURITY_AUDITOR);
        Instant now = Instant.now();
        return jdbc.query(
            "SELECT id,email,display_name,roles_json,invited_by,created_at,expires_at,accepted_at,revoked_at " +
            "FROM identity_invitations WHERE organization_id=? ORDER BY created_at DESC,id DESC",
            (rs, row) -> {
                Instant acceptedAt = instant(rs, "accepted_at");
                Instant revokedAt = instant(rs, "revoked_at");
                Instant expiresAt = instant(rs, "expires_at");
                String status = revokedAt != null ? "REVOKED" : acceptedAt != null ? "ACCEPTED"
                    : !now.isBefore(expiresAt) ? "EXPIRED" : "ACTIVE";
                return new InvitationView(rs.getString("id"), rs.getString("email"), rs.getString("display_name"),
                    parseRoles(rs.getString("roles_json")), status, rs.getString("invited_by"), instant(rs, "created_at"),
                    expiresAt, acceptedAt, revokedAt);
            }, actor.organizationId());
    }

    @Transactional
    public void revokeInvitation(Actor actor, String invitationId) {
        requireOrganizationRole(actor, OrganizationRole.ORGANIZATION_ADMIN);
        Instant now = Instant.now();
        int updated = jdbc.update(
            "UPDATE identity_invitations SET revoked_at=? WHERE id=? AND organization_id=? " +
            "AND accepted_at IS NULL AND revoked_at IS NULL AND expires_at>?",
            offset(now), invitationId, actor.organizationId(), offset(now));
        if (updated == 0) throw new AccessDeniedException(404, "Active invitation not found");
        audit(actor.tenantId(), actor.organizationId(), "identity.invitation.revoked", actor.id(), invitationId, "SUCCESS", "Organization invitation revoked");
    }

    @Transactional(noRollbackFor = AccessDeniedException.class)
    public LoginResult acceptInvitation(String rawToken, String displayName, String password, String ipAddress, String userAgent) {
        if (!"SESSION".equals(identityMode)) throw new AccessDeniedException(409, "Local invitations are not enabled for this deployment");
        String ipThrottleKey = sha256("invitation-ip|" + String.valueOf(trim(ipAddress, 128)));
        requireNotThrottled(ipThrottleKey);
        validatePassword(password);
        Invitation invitation = jdbc.query(
            "SELECT id,organization_id,email,display_name,roles_json,expires_at,accepted_at,revoked_at FROM identity_invitations WHERE token_sha256=?",
            this::mapInvitation, sha256(rawToken == null ? "" : rawToken)).stream().findFirst()
            .orElse(null);
        if (invitation == null) {
            recordLoginFailure(ipThrottleKey, 5);
            throw new AccessDeniedException(404, "Invitation is invalid");
        }
        if (invitation.acceptedAt() != null || invitation.revokedAt() != null || !Instant.now().isBefore(invitation.expiresAt()))
            throw new AccessDeniedException(410, "Invitation has expired or is no longer available");
        OrganizationRecord organization = organization(invitation.organizationId());
        String userId = "mailto:" + invitation.email();
        String emailThrottleKey = sha256("email|" + invitation.email().toLowerCase(Locale.ROOT));
        String throttleKey = sha256(invitation.email().toLowerCase(Locale.ROOT) + "|" + String.valueOf(trim(ipAddress, 128)));
        requireNotThrottled(emailThrottleKey);
        requireNotThrottled(throttleKey);
        UserRecord existing = jdbc.query(userSelect() + " WHERE id=?", this::mapUser, userId).stream().findFirst().orElse(null);
        Instant now = Instant.now();
        if (existing != null) {
            if (!"ACTIVE".equals(existing.status()) || existing.passwordHash() == null || !passwords.matches(password, existing.passwordHash())) {
                recordLoginFailure(emailThrottleKey, 8);
                recordLoginFailure(throttleKey, 5);
                audit(organization.tenantId(), organization.id(), "identity.invitation.accept-failed", null, invitation.id(), "DENIED", "Invitation account verification failed");
                throw new AccessDeniedException(401, "Invitation credentials could not be verified");
            }
            jdbc.update("DELETE FROM identity_login_throttles WHERE key_sha256 IN (?, ?, ?)", throttleKey, emailThrottleKey, ipThrottleKey);
        } else {
            jdbc.update("DELETE FROM identity_login_throttles WHERE key_sha256=?", ipThrottleKey);
        }
        String normalizedDisplayName = existing == null ? required(displayName, "Display name", 255) : null;
        int claimed = jdbc.update(
            "UPDATE identity_invitations SET accepted_at=? WHERE id=? AND accepted_at IS NULL AND revoked_at IS NULL AND expires_at>?",
            offset(now), invitation.id(), offset(now));
        if (claimed == 0) throw new AccessDeniedException(410, "Invitation has expired or is no longer available");
        if (existing == null) insertUser(userId, invitation.email(), normalizedDisplayName, password, "LOCAL", now);
        Integer membership = jdbc.queryForObject("SELECT COUNT(*) FROM identity_organization_memberships WHERE organization_id=? AND user_id=?", Integer.class, organization.id(), userId);
        if (membership == null || membership == 0) insertMembership(organization.id(), userId, parseRoles(invitation.rolesJson()), now);
        audit(organization.tenantId(), organization.id(), "identity.invitation.accepted", userId, invitation.id(), "SUCCESS", "Invitation accepted");
        return issueSession(user(userId), organization, ipAddress, userAgent);
    }

    @Transactional
    public OrganizationMember updateMember(Actor actor, String userId, String status, Set<OrganizationRole> roles) {
        requireOrganizationRole(actor, OrganizationRole.ORGANIZATION_ADMIN);
        jdbc.queryForList("SELECT id FROM identity_organizations WHERE id = ? FOR UPDATE", String.class, actor.organizationId());
        requireOrganizationRole(actor, OrganizationRole.ORGANIZATION_ADMIN);
        String normalizedStatus = required(status, "Member status", 24).toUpperCase(Locale.ROOT);
        if (!Set.of("ACTIVE", "SUSPENDED").contains(normalizedStatus)) throw invalid("Member status must be ACTIVE or SUSPENDED");
        Set<OrganizationRole> normalizedRoles = normalizeRoles(roles);
        if (actor.id().equals(userId) && (!"ACTIVE".equals(normalizedStatus) || !normalizedRoles.contains(OrganizationRole.ORGANIZATION_ADMIN)))
            throw invalid("Current administrator cannot suspend themselves or remove their administrator role");
        String previousStatus = jdbc.query(
            "SELECT status FROM identity_organization_memberships WHERE organization_id=? AND user_id=?",
            (rs, row) -> rs.getString("status"), actor.organizationId(), userId
        ).stream().findFirst().orElseThrow(() -> new AccessDeniedException(404, "Organization member not found"));
        Set<OrganizationRole> previousRoles = roles(actor.organizationId(), userId);
        boolean wasActiveAdmin = "ACTIVE".equals(previousStatus) && previousRoles.contains(OrganizationRole.ORGANIZATION_ADMIN);
        boolean remainsActiveAdmin = "ACTIVE".equals(normalizedStatus) && normalizedRoles.contains(OrganizationRole.ORGANIZATION_ADMIN);
        if (wasActiveAdmin && !remainsActiveAdmin) {
            Integer otherActiveAdmins = jdbc.queryForObject(
                "SELECT COUNT(*) FROM identity_organization_roles r " +
                "JOIN identity_organization_memberships m ON m.organization_id = r.organization_id AND m.user_id = r.user_id " +
                "JOIN identity_users u ON u.id = r.user_id " +
                "WHERE r.organization_id = ? AND r.role = 'ORGANIZATION_ADMIN' " +
                "AND m.status = 'ACTIVE' AND u.status = 'ACTIVE' AND r.user_id <> ?",
                Integer.class, actor.organizationId(), userId
            );
            if (otherActiveAdmins == null || otherActiveAdmins < 1) {
                throw invalid("Organization must retain at least one active ORGANIZATION_ADMIN");
            }
        }
        int updated = jdbc.update("UPDATE identity_organization_memberships SET status=? WHERE organization_id=? AND user_id=?",
            normalizedStatus, actor.organizationId(), userId);
        if (updated == 0) throw new AccessDeniedException(404, "Organization member not found");
        jdbc.update("DELETE FROM identity_organization_roles WHERE organization_id=? AND user_id=?", actor.organizationId(), userId);
        for (OrganizationRole role : normalizedRoles) jdbc.update("INSERT INTO identity_organization_roles (organization_id,user_id,role) VALUES (?,?,?)", actor.organizationId(), userId, role.name());
        if ("SUSPENDED".equals(normalizedStatus)) jdbc.update("UPDATE identity_sessions SET revoked_at=? WHERE organization_id=? AND user_id=? AND revoked_at IS NULL", offset(Instant.now()), actor.organizationId(), userId);
        audit(actor.tenantId(), actor.organizationId(), "identity.member.updated", actor.id(), userId, "SUCCESS", "Membership status and roles updated");
        return members(actor).stream().filter(item -> item.id().equals(userId)).findFirst().orElseThrow();
    }

    public Set<OrganizationRole> organizationRoles(Actor actor) {
        return roles(actor.organizationId(), actor.id());
    }

    public List<SessionView> sessions(Actor actor) {
        return jdbc.query("SELECT id,created_at,last_seen_at,expires_at,revoked_at,ip_address,user_agent FROM identity_sessions " +
            "WHERE user_id=? AND organization_id=? ORDER BY created_at DESC", (rs,row)->new SessionView(
                rs.getString("id"),instant(rs,"created_at"),instant(rs,"last_seen_at"),instant(rs,"expires_at"),
                instant(rs,"revoked_at"),rs.getString("ip_address"),rs.getString("user_agent")),actor.id(),actor.organizationId());
    }

    @Transactional
    public void revokeSession(Actor actor, String sessionId) {
        int updated=jdbc.update("UPDATE identity_sessions SET revoked_at=? WHERE id=? AND user_id=? AND organization_id=? AND revoked_at IS NULL",
            offset(Instant.now()),sessionId,actor.id(),actor.organizationId());
        if(updated==0)throw new AccessDeniedException(404,"Active session not found");
        audit(actor.tenantId(),actor.organizationId(),"identity.session.revoked",actor.id(),sessionId,"SUCCESS","User revoked a session");
    }

    public List<IdentityAuditEvent> auditEvents(Actor actor, int limit) {
        requireOrganizationRole(actor,OrganizationRole.ORGANIZATION_ADMIN,OrganizationRole.SECURITY_AUDITOR);
        int size=Math.max(1,Math.min(limit,200));
        return jdbc.query("SELECT id,event_type,actor_id,subject_id,outcome,detail,occurred_at FROM identity_audit_events " +
            "WHERE tenant_id=? AND organization_id=? ORDER BY occurred_at DESC,id DESC LIMIT ?",(rs,row)->new IdentityAuditEvent(
                rs.getString("id"),rs.getString("event_type"),rs.getString("actor_id"),rs.getString("subject_id"),
                rs.getString("outcome"),rs.getString("detail"),instant(rs,"occurred_at")),actor.tenantId(),actor.organizationId(),size);
    }

    public void requireOrganizationRole(Actor actor, OrganizationRole... accepted) {
        Boolean activeScope = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM identity_organizations o JOIN identity_tenants t ON t.id=o.tenant_id " +
            "WHERE o.id=? AND o.tenant_id=? AND o.status='ACTIVE' AND t.status='ACTIVE')",
            Boolean.class, actor.organizationId(), actor.tenantId());
        if (!Boolean.TRUE.equals(activeScope)) throw new AccessDeniedException(403, "Organization scope is not active");
        Set<OrganizationRole> current = organizationRoles(actor);
        for (OrganizationRole role : accepted) if (current.contains(role)) return;
        throw new AccessDeniedException(403, "Organization role required: " + List.of(accepted));
    }

    private LoginResult issueSession(UserRecord user, OrganizationRecord organization, String ipAddress, String userAgent) {
        String rawToken = token();
        String id = "urn:identity-session:" + UUID.randomUUID();
        Instant now = Instant.now();
        jdbc.update("INSERT INTO identity_sessions (id,user_id,organization_id,tenant_id,token_sha256,created_at,last_seen_at,expires_at,idle_expires_at,ip_address,user_agent) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            id, user.id(), organization.id(), organization.tenantId(), sha256(rawToken), offset(now), offset(now),
            offset(now.plus(SESSION_LIFETIME)), offset(now.plus(SESSION_IDLE)), trim(ipAddress, 128), trim(userAgent, 512));
        return new LoginResult(rawToken, now.plus(SESSION_LIFETIME), new VerifiedIdentity(user.id(), user.displayName(), organization.id(), organization.tenantId()));
    }

    private void insertUser(String id, String email, String displayName, String password, String source, Instant now) {
        jdbc.update("INSERT INTO identity_users (id,email,display_name,password_hash,auth_source,status,created_at,updated_at) VALUES (?,?,?,?,?,'ACTIVE',?,?)",
            id, email, displayName, passwords.encode(password), source, offset(now), offset(now));
    }

    private void insertMembership(String organizationId, String userId, Set<OrganizationRole> roles, Instant now) {
        jdbc.update("INSERT INTO identity_organization_memberships (organization_id,user_id,status,joined_at) VALUES (?,?,'ACTIVE',?)", organizationId, userId, offset(now));
        for (OrganizationRole role : roles) jdbc.update("INSERT INTO identity_organization_roles (organization_id,user_id,role) VALUES (?,?,?)", organizationId, userId, role.name());
    }

    private Set<OrganizationRole> roles(String organizationId, String userId) {
        EnumSet<OrganizationRole> roles = EnumSet.noneOf(OrganizationRole.class);
        jdbc.queryForList(
            "SELECT r.role FROM identity_organization_roles r " +
            "JOIN identity_organization_memberships m ON m.organization_id = r.organization_id AND m.user_id = r.user_id " +
            "JOIN identity_users u ON u.id = r.user_id " +
            "WHERE r.organization_id = ? AND r.user_id = ? AND m.status = 'ACTIVE' AND u.status = 'ACTIVE' ORDER BY r.role",
            String.class, organizationId, userId
        ).forEach(value -> roles.add(OrganizationRole.valueOf(value)));
        return Set.copyOf(roles);
    }

    private UserRecord user(String id) {
        return jdbc.query(userSelect() + " WHERE id=?", this::mapUser, id).stream().findFirst()
            .orElseThrow(() -> new AccessDeniedException(404, "Identity user not found"));
    }

    private OrganizationRecord organization(String id) {
        return jdbc.query("SELECT id,tenant_id,name,slug,status FROM identity_organizations WHERE id=?", this::mapOrganization, id).stream().findFirst()
            .orElseThrow(() -> new AccessDeniedException(404, "Identity organization not found"));
    }

    private void audit(String tenantId, String organizationId, String type, String actorId, String subjectId, String outcome, String detail) {
        jdbc.update("INSERT INTO identity_audit_events (id,tenant_id,organization_id,event_type,actor_id,subject_id,outcome,detail,occurred_at) VALUES (?,?,?,?,?,?,?,?,?)",
            "urn:identity-audit:" + UUID.randomUUID(), tenantId, organizationId, type, actorId, subjectId, outcome, detail, offset(Instant.now()));
    }

    private void requireNotThrottled(String key) {
        Instant blocked=jdbc.query("SELECT blocked_until FROM identity_login_throttles WHERE key_sha256=? AND blocked_until IS NOT NULL",(rs,row)->instant(rs,"blocked_until"),key)
            .stream().findFirst().orElse(null);
        if(blocked!=null&&Instant.now().isBefore(blocked))throw new AccessDeniedException(429,"Too many login attempts; try again later");
    }

    private void recordLoginFailure(String key, int maxFailures) {
        Instant now = Instant.now();
        OffsetDateTime nowOffset = offset(now);
        OffsetDateTime windowCutoff = offset(now.minus(Duration.ofMinutes(15)));
        OffsetDateTime blockedOffset = offset(now.plus(Duration.ofMinutes(15)));
        if (io.ontogate.ontology.persistence.SqlDialect.isPostgres(jdbc)) {
            jdbc.update(
                "INSERT INTO identity_login_throttles (key_sha256,failed_count,window_started_at,blocked_until,updated_at) " +
                "VALUES (?,1,?,?,?) " +
                "ON CONFLICT (key_sha256) DO UPDATE SET " +
                "blocked_until = CASE WHEN (CASE WHEN identity_login_throttles.window_started_at <= ? THEN 1 ELSE identity_login_throttles.failed_count + 1 END) >= ? THEN ? ELSE NULL END, " +
                "failed_count = CASE WHEN identity_login_throttles.window_started_at <= ? THEN 1 ELSE identity_login_throttles.failed_count + 1 END, " +
                "window_started_at = CASE WHEN identity_login_throttles.window_started_at <= ? THEN ? ELSE identity_login_throttles.window_started_at END, " +
                "updated_at = ?",
                key, nowOffset, maxFailures <= 1 ? blockedOffset : null, nowOffset,
                windowCutoff, maxFailures, blockedOffset,
                windowCutoff,
                windowCutoff, nowOffset,
                nowOffset
            );
            return;
        }
        try {
            jdbc.update(
                "INSERT INTO identity_login_throttles (key_sha256,failed_count,window_started_at,updated_at) " +
                "SELECT ?,0,?,? WHERE NOT EXISTS (SELECT 1 FROM identity_login_throttles WHERE key_sha256=?)",
                key, nowOffset, nowOffset, key
            );
        } catch (DuplicateKeyException ignored) {
            // Concurrent attempt inserted the throttle row first; proceed with the atomic increment.
        }
        jdbc.update(
            "UPDATE identity_login_throttles SET " +
            "blocked_until = CASE WHEN (CASE WHEN window_started_at <= ? THEN 1 ELSE failed_count + 1 END) >= ? THEN ? ELSE NULL END, " +
            "failed_count = CASE WHEN window_started_at <= ? THEN 1 ELSE failed_count + 1 END, " +
            "window_started_at = CASE WHEN window_started_at <= ? THEN ? ELSE window_started_at END, " +
            "updated_at = ? WHERE key_sha256 = ?",
            windowCutoff, maxFailures, blockedOffset,
            windowCutoff,
            windowCutoff, nowOffset,
            nowOffset, key
        );
    }

    private static String userSelect() { return "SELECT id,email,display_name,password_hash,auth_source,status,last_login_at,created_at,updated_at FROM identity_users"; }
    private UserRecord mapUser(ResultSet rs, int row) throws SQLException { return new UserRecord(rs.getString("id"),rs.getString("email"),rs.getString("display_name"),rs.getString("password_hash"),rs.getString("auth_source"),rs.getString("status"),instant(rs,"last_login_at"),instant(rs,"created_at"),instant(rs,"updated_at")); }
    private OrganizationRecord mapOrganization(ResultSet rs, int row) throws SQLException { return new OrganizationRecord(rs.getString("id"),rs.getString("tenant_id"),rs.getString("name"),rs.getString("slug"),rs.getString("status")); }
    private SessionRecord mapSession(ResultSet rs, int row) throws SQLException { return new SessionRecord(rs.getString("id"),rs.getString("user_id"),rs.getString("organization_id"),rs.getString("tenant_id"),rs.getString("display_name"),instant(rs,"last_seen_at"),instant(rs,"expires_at"),instant(rs,"idle_expires_at"),instant(rs,"revoked_at"),rs.getString("user_status"),rs.getString("membership_status"),rs.getString("organization_status"),rs.getString("tenant_status"),instant(rs,"created_at"),rs.getString("auth_source"),rs.getString("organization_tenant_id")); }
    private Invitation mapInvitation(ResultSet rs, int row) throws SQLException { return new Invitation(rs.getString("id"),rs.getString("organization_id"),rs.getString("email"),rs.getString("display_name"),rs.getString("roles_json"),instant(rs,"expires_at"),instant(rs,"accepted_at"),instant(rs,"revoked_at")); }
    private static Instant instant(ResultSet rs, String column) throws SQLException { var value=rs.getObject(column,java.time.OffsetDateTime.class);return value==null?null:value.toInstant(); }
    private static java.time.OffsetDateTime offset(Instant value) { return value.atOffset(ZoneOffset.UTC); }
    private static String required(String value, String label, int max) { String normalized=value==null?"":value.trim();if(normalized.isEmpty())throw invalid(label+" is required");if(normalized.length()>max)throw invalid(label+" is too long");return normalized; }
    private static String email(String value) { String normalized=required(value,"Email",320).toLowerCase(Locale.ROOT);if(!EMAIL.matcher(normalized).matches())throw invalid("Email address is invalid");return normalized; }
    private static void validatePassword(String value) { if(value==null||value.length()<15)throw invalid("Password must contain at least 15 characters");if(value.length()>128)throw invalid("Password must not exceed 128 characters");if(BLOCKED_PASSWORDS.contains(value.toLowerCase(Locale.ROOT)))throw invalid("Password is too common"); }
    private static Set<OrganizationRole> normalizeRoles(Set<OrganizationRole> roles) { return roles==null||roles.isEmpty()?Set.of(OrganizationRole.MEMBER):Set.copyOf(roles); }
    private String writeRoles(Set<OrganizationRole> roles) {
        return persistedJson.write(INVITATION_ROLES_SCHEMA, roles.stream().map(Enum::name).sorted().toList());
    }
    private Set<OrganizationRole> parseRoles(String value) {
        EnumSet<OrganizationRole> result=EnumSet.noneOf(OrganizationRole.class);
        persistedJson.read(value, INVITATION_ROLES_SCHEMA, ROLE_LIST).payload()
            .forEach(item->result.add(OrganizationRole.valueOf(item)));
        return Set.copyOf(result);
    }
    private String token() { byte[] bytes=new byte[32];random.nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private static String sha256(String value) { try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception error){throw new IllegalStateException(error);} }
    private static String trim(String value,int max){if(value==null)return null;String normalized=value.trim();return normalized.substring(0,Math.min(max,normalized.length()));}
    private static AccessDeniedException invalid(String detail){return new AccessDeniedException(422,detail);}

    public record AuthStatus(String identityMode, boolean bootstrapAvailable, boolean passwordLoginAvailable, boolean oidcAvailable) {}
    public record LoginResult(String token, Instant expiresAt, VerifiedIdentity identity) {}
    public record IdentityProfile(String id,String email,String displayName,String status,String authSource,String organizationId,String organizationName,String tenantId,Set<OrganizationRole> organizationRoles) {}
    public record OrganizationMember(String id,String email,String displayName,String status,String authSource,Set<OrganizationRole> roles,Instant lastLoginAt,Instant joinedAt) {}
    public record InvitationResult(String id,String token,Instant expiresAt) {}
    public record InvitationView(String id,String email,String displayName,Set<OrganizationRole> roles,String status,String invitedBy,Instant createdAt,Instant expiresAt,Instant acceptedAt,Instant revokedAt) {}
    public record SessionView(String id,Instant createdAt,Instant lastSeenAt,Instant expiresAt,Instant revokedAt,String ipAddress,String userAgent) {}
    public record IdentityAuditEvent(String id,String eventType,String actorId,String subjectId,String outcome,String detail,Instant occurredAt) {}
    private record UserRecord(String id,String email,String displayName,String passwordHash,String authSource,String status,Instant lastLoginAt,Instant createdAt,Instant updatedAt) {}
    private record OrganizationRecord(String id,String tenantId,String name,String slug,String status) {}
    private record LockedSession(Instant lastSeenAt,Instant expiresAt,Instant idleExpiresAt,Instant revokedAt) {}
    private record SessionRecord(String id,String userId,String organizationId,String tenantId,String displayName,Instant lastSeenAt,Instant expiresAt,Instant idleExpiresAt,Instant revokedAt,String userStatus,String membershipStatus,String organizationStatus,String tenantStatus,Instant createdAt,String authSource,String organizationTenantId) {}
    /** Constructor is confined to this service after its existing SQL session validation. No token/hash retained. */
    @com.fasterxml.jackson.annotation.JsonIgnoreType
    static final class AuthenticatedSession {
        private final SessionRecord session;
        private final Instant authenticationSampledAt;
        private final String mode;
        private AuthenticatedSession(SessionRecord session, Instant authenticationSampledAt, String mode) {
            this.session=session;this.authenticationSampledAt=authenticationSampledAt;this.mode=mode;
        }
        VerifiedIdentity identity(){return new VerifiedIdentity(session.userId(),session.displayName(),session.organizationId(),session.tenantId());}
        String sessionId(){return session.id();}
        Instant createdAt(){return session.createdAt();}
        String organizationTenantId(){return session.organizationTenantId();}
        String accountSource(){return session.authSource();}
        Instant absoluteExpiryObserved(){return session.expiresAt();}
        Instant idleExpiryObserved(){return session.idleExpiresAt();}
        Instant authenticationSampledAt(){return authenticationSampledAt;}
        String mode(){return mode;}
        @Override public String toString(){return "AuthenticatedSession[private locator receipt]";}
    }
    private record Invitation(String id,String organizationId,String email,String displayName,String rolesJson,Instant expiresAt,Instant acceptedAt,Instant revokedAt) {}
}
