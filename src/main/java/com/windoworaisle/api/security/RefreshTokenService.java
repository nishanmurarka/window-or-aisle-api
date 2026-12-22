package com.windoworaisle.api.security;

import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.profile.dto.CurrentUser;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RefreshTokenService {
    public record Credential(String raw, Instant expiry) {}
    public record Access(String accessToken, String tokenType, long expiresIn, CurrentUser user) {}
    public record Rotation(Credential credential, Access access) {}
    private record Stored(UUID user, UUID family, Instant expiry, boolean spent, boolean revoked) {}
    private final SecureRandom random = new SecureRandom();
    private final JdbcTemplate db;
    private final TokenService jwt;
    private final UserProfileService profiles;

    public RefreshTokenService(JdbcTemplate db, TokenService jwt, UserProfileService profiles) {
        this.db = db;
        this.jwt = jwt;
        this.profiles = profiles;
    }

    @Transactional
    public Credential login(OidcUser principal) {
        if (principal == null || principal.getIdToken() == null)
            throw ApiFailure.unauthorized();
        var identity = principal.getIdToken();
        if (identity.getIssuer() == null || !"https://accounts.google.com".equals(identity.getIssuer().toString())
                || identity.getSubject() == null || identity.getSubject().isBlank()
                || !Boolean.TRUE.equals(identity.getEmailVerified()) || identity.getEmail() == null || identity.getEmail().isBlank())
            throw ApiFailure.unauthorized();
        UUID user = db.queryForObject("""
                INSERT INTO user_profiles(id, issuer, subject, email, provider_name, picture_url, name, role, created_at, last_login_at)
                VALUES (?, ?, ?, ?, ?, ?, nullif(left(trim(?), 100), ''), 'USER_FREE', now(), now())
                ON CONFLICT (issuer, subject) DO UPDATE SET email=excluded.email, provider_name=excluded.provider_name,
                    picture_url=excluded.picture_url, last_login_at=clock_timestamp()
                RETURNING id
                """, UUID.class, UUID.randomUUID(), identity.getIssuer().toString(), identity.getSubject(), identity.getEmail(),
                principal.getFullName(), principal.getPicture(), principal.getFullName());
        UUID family = UUID.randomUUID();
        return insert(user, family, family, Instant.now().plus(Duration.ofDays(7)));
    }

    private Credential insert(UUID user, UUID id, UUID family, Instant expiry) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.update("INSERT INTO refresh_tokens(id,user_id,token_hash,family_id,expires_at) VALUES (?,?,?,?,?)",
                id, user, hash(raw), family, Timestamp.from(expiry));
        return new Credential(raw, expiry);
    }

    private static String hash(String raw) {
        if (raw == null || raw.length() != 43) throw ApiFailure.unauthorized();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private Stored lock(String hash) {
        // Every operation takes the same root row lock before reading mutable family state.
        var roots = db.queryForList("""
                SELECT root.id FROM refresh_tokens root JOIN refresh_tokens presented ON presented.family_id=root.id
                WHERE presented.token_hash=? FOR UPDATE OF root
                """, UUID.class, hash);
        if (roots.isEmpty()) throw ApiFailure.unauthorized();
        return db.queryForObject("SELECT * FROM refresh_tokens WHERE token_hash=?", (r,n) -> new Stored(
                r.getObject("user_id", UUID.class), r.getObject("family_id", UUID.class), r.getTimestamp("expires_at").toInstant(),
                r.getTimestamp("consumed_at") != null, r.getTimestamp("revoked_at") != null), hash);
    }

    @Transactional
    public Optional<Rotation> rotate(String raw) {
        String hash = hash(raw);
        Stored row = lock(hash);
        if (row.revoked() || !row.expiry().isAfter(Instant.now())) return Optional.empty();
        if (row.spent()) {
            revoke(row.family());
            return Optional.empty(); // Commit replay revocation before the controller returns 401.
        }
        db.update("UPDATE refresh_tokens SET consumed_at=now() WHERE token_hash=?", hash);
        var next = insert(row.user(), UUID.randomUUID(), row.family(), row.expiry());
        CurrentUser current = profiles.current(row.user());
        return Optional.of(new Rotation(next, new Access(jwt.issue(row.user(), current.role()), "Bearer", TokenService.LIFETIME_SECONDS,
                current)));
    }

    @Transactional
    public void logout(String raw) {
        revoke(lock(hash(raw)).family());
    }

    private void revoke(UUID family) {
        db.update("UPDATE refresh_tokens SET revoked_at=now() WHERE family_id=? AND revoked_at IS NULL", family);
    }

    @Scheduled(fixedDelayString = "PT1H")
    public void purgeExpired() { db.update("DELETE FROM refresh_tokens WHERE expires_at <= now()"); }
}
