package com.windoworaisle.api;

import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.windoworaisle.api.security.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.*;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(useMainMethod=SpringBootTest.UseMainMethod.ALWAYS,properties={
    "spring.datasource.url=${TEST_DB_URL}", "spring.datasource.username=${TEST_DB_USERNAME}",
    "spring.datasource.password=${TEST_DB_PASSWORD}", "FRONTEND_ORIGIN=http://localhost:5173",
    "API_ORIGIN=http://localhost:8080", "AUTH_COOKIE_SECURE=false","JWT_KEY_ID=test",
    "spring.security.oauth2.client.registration.google.client-id=test-client",
    "spring.security.oauth2.client.registration.google.client-secret=test-secret","SWAGGER_ENABLED=true"
})
@AutoConfigureMockMvc
public abstract class DatabaseTest {
    @Autowired protected MockMvc mvc;
    @Autowired protected JdbcTemplate db;
    @Autowired protected ObjectMapper json;
    @Autowired protected RefreshTokenService tokens;
    @Autowired protected TokenService signer;

    @DynamicPropertySource
    static void keys(DynamicPropertyRegistry properties) throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var pair = generator.generateKeyPair();
        String priv = pem("PRIVATE KEY",pair.getPrivate().getEncoded());
        String pub = pem("PUBLIC KEY",pair.getPublic().getEncoded());
        properties.add("JWT_PRIVATE_KEY", () -> priv);
        properties.add("JWT_PUBLIC_KEY", () -> pub);
    }

    private static String pem(String type,byte[] bytes) throws Exception {
        Path file = Files.createTempFile("woa-test-", ".pem");
        file.toFile().deleteOnExit();
        Files.writeString(file,"-----BEGIN "+type+"-----\n"+Base64.getMimeEncoder().encodeToString(bytes)+"\n-----END "+type+"-----\n");
        return file.toUri().toString();
    }

    protected OidcUser google(String subject,boolean verified) {
        var claims = Map.<String,Object>of("sub",subject,"iss","https://accounts.google.com","email","test@example.invalid",
                "email_verified",verified,"name","Example");
        return new DefaultOidcUser(List.of(),new OidcIdToken("verified-test-id", Instant.now(),Instant.now().plusSeconds(300),claims));
    }

    protected UUID account() {
        String sub = UUID.randomUUID().toString();
        tokens.login(google(sub,true));
        return db.queryForObject("SELECT id FROM user_profiles WHERE subject=?",UUID.class,sub);
    }
}
