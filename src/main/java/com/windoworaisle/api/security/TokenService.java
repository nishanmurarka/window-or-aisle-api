package com.windoworaisle.api.security;

import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.windoworaisle.api.profile.entity.UserRole;
import java.io.IOException;
import java.security.interfaces.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.core.io.Resource;
import org.springframework.security.converter.RsaKeyConverters;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;

@Configuration
public class TokenService {
    public static final String ISSUER = "windoworaisle";
    public static final String AUDIENCE = "windoworaisle-api";
    public static final long LIFETIME_SECONDS = 900;
    private final com.nimbusds.jose.jwk.RSAKey key;

    public TokenService(@Value("${JWT_PRIVATE_KEY}") Resource privateFile,
                        @Value("${JWT_PUBLIC_KEY}") Resource publicFile,
                        @Value("${JWT_KEY_ID}") String keyId) throws IOException {
        try (var priv = privateFile.getInputStream(); var pub = publicFile.getInputStream()) {
            RSAPrivateKey privateKey = RsaKeyConverters.pkcs8().convert(priv);
            RSAPublicKey publicKey = RsaKeyConverters.x509().convert(pub);
            if (privateKey == null || publicKey == null || keyId.isBlank()
                    || !privateKey.getModulus().equals(publicKey.getModulus()) || publicKey.getModulus().bitLength() < 2048)
                throw new IllegalArgumentException("Invalid JWT signing configuration");
            key = new com.nimbusds.jose.jwk.RSAKey.Builder(publicKey).privateKey(privateKey).keyID(keyId).build();
        }
    }

    @Bean
    JwtEncoder encoder() { return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key))); }

    public String issue(UUID userId) {
        return issue(userId, UserRole.USER_FREE);
    }

    public String issue(UUID userId, UserRole role) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer(ISSUER).audience(List.of(AUDIENCE)).subject(userId.toString())
                .claim("roles", List.of("ROLE_" + role.name()))
                .issuedAt(now).expiresAt(now.plusSeconds(LIFETIME_SECONDS)).id(UUID.randomUUID().toString()).build();
        var header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(key.getKeyID()).build();
        return encoder().encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }

    @Bean
    JwtDecoder decoder() throws com.nimbusds.jose.JOSEException {
        var decoder = NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).signatureAlgorithm(SignatureAlgorithm.RS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtIssuerValidator(ISSUER),
                new JwtTimestampValidator(Duration.ZERO), jwt -> {
                    if (jwt.getAudience() != null && jwt.getAudience().contains(AUDIENCE) && jwt.getExpiresAt() != null
                            && jwt.getSubject() != null && jwt.getSubject().matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
                        return OAuth2TokenValidatorResult.success();
                    return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
                }));
        return decoder;
    }
}
