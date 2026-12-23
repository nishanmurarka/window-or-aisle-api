package com.windoworaisle.api.security;

import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.profile.dto.CurrentUser;
import com.windoworaisle.api.profile.entity.UserProfile;
import com.windoworaisle.api.profile.entity.UserRole;
import com.windoworaisle.api.profile.service.UserProfileService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RefreshTokenServiceUnitTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final TokenService jwt = mock(TokenService.class);
    private final UserProfileService profiles = mock(UserProfileService.class);
    private final RefreshTokenService service = new RefreshTokenService(db, jwt, profiles);

    private static DefaultOidcUser oidc(String issuer, String subject, String email, boolean verified) {
        var claims = Map.<String, Object>of(
                "iss", issuer, "sub", subject, "email", email, "email_verified", verified, "name", "Alex");
        return new DefaultOidcUser(List.of(), new OidcIdToken("id", Instant.now(), Instant.now().plusSeconds(60), claims));
    }

    @Test
    void rejectsInvalidIdentityWithoutDatabaseWrites() {
        assertThatThrownBy(() -> service.login(null)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> service.login(oidc("https://other.example", "sub-1", "a@example.com", true)))
                .isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> service.login(oidc("https://accounts.google.com", " ", "a@example.com", true)))
                .isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> service.login(oidc("https://accounts.google.com", "sub-1", "a@example.com", false)))
                .isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> service.login(oidc("https://accounts.google.com", "sub-1", "", true)))
                .isInstanceOf(ApiFailure.class);
        verifyNoInteractions(db, jwt, profiles);
    }

    @Test
    void propagatesRefreshInsertFailureSoTransactionRollsBack() {
        UUID userId = UUID.randomUUID();
        when(db.queryForObject(anyString(), eq(UUID.class), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(userId);
        when(db.update(startsWith("INSERT INTO refresh_tokens"), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("simulated insert failure"));
        assertThatThrownBy(() -> service.login(oidc("https://accounts.google.com", "sub-1", "a@example.com", true)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void derivesMissingFieldsIncludingBlankValues() {
        var incomplete = new UserProfile(" ", null, "  ", "", List.of());
        var status = CurrentUser.from(incomplete);
        assertThat(status.profileCompleted()).isFalse();
        assertThat(status.role()).isEqualTo(UserRole.USER_FREE);
        assertThat(status.missingFields()).containsExactly("name", "age", "gender", "profession", "interests");

        var complete = new UserProfile("Alex", 28, "Private", "Engineer", List.of("Travel"));
        var done = CurrentUser.from(complete);
        assertThat(done.profileCompleted()).isTrue();
        assertThat(done.age()).isEqualTo(28);
        assertThat(done.gender()).isEqualTo("Private");
        assertThat(done.profession()).isEqualTo("Engineer");
        assertThat(done.interests()).containsExactly("Travel");
        assertThat(done.missingFields()).isEmpty();
    }
}
