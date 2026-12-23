package com.windoworaisle.api.security;

import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.test.context.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class LoginFlowTest extends DatabaseTest {
    private static HttpServer google;
    private static String nonce;
    private static String subject;
    private static boolean verified;
    private static String lastGoogleIdToken;
    private static final AtomicInteger tokenCalls = new AtomicInteger();
    private static final String origin="http://localhost:5173";

    @DynamicPropertySource
    static void provider(DynamicPropertyRegistry properties) throws Exception {
        var key = new RSAKeyGenerator(2048).keyID("google-test").generate();
        google = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        google.createContext("/", exchange -> {
            String path=exchange.getRequestURI().getPath();
            try {
                Map<String,?> body;
                if (path.equals("/keys")) body=new JWKSet(key.toPublicJWK()).toJSONObject();
                else if (path.equals("/token")) {
                    tokenCalls.incrementAndGet();
                    Instant now=Instant.now();
                    var claims=new JWTClaimsSet.Builder().issuer("https://accounts.google.com").subject(subject)
                        .audience("test-client").issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)))
                        .claim("nonce",nonce).claim("email","mock@example.invalid").claim("email_verified",verified)
                        .claim("name","Mock Traveller").build();
                    var jwt=new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("google-test").build(),claims);
                    jwt.sign(new RSASSASigner(key));
                    lastGoogleIdToken = jwt.serialize();
                    body=Map.of("id_token",lastGoogleIdToken,"access_token","provider-test-token","token_type","Bearer","expires_in",300);
                } else body=Map.of("sub",subject,"name","Mock Traveller");
                byte[] bytes = new ObjectMapper().writeValueAsBytes(body);
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(200,bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch(Exception failure) { exchange.sendResponseHeaders(500,-1); }
            finally { exchange.close(); }
        });
        google.start();
        String base="http://127.0.0.1:"+google.getAddress().getPort();
        String prefix="spring.security.oauth2.client.provider.google.";
        properties.add(prefix+"token-uri",()->base+"/token");
        properties.add(prefix+"jwk-set-uri",()->base+"/keys");
        properties.add(prefix+"user-info-uri",()->base+"/userinfo");
    }
    @AfterAll static void stop() { if(google!=null) google.stop(0); }

    private static Map<String, String> queryParams(String url) {
        Map<String, String> params = new LinkedHashMap<>();
        String rawQuery = URI.create(url).getRawQuery();
        if (rawQuery == null || rawQuery.isBlank()) return params;
        for (String pair : rawQuery.split("&")) {
            String[] parts = pair.split("=", 2);
            String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String value = parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            params.put(key, value);
        }
        return params;
    }

    private org.springframework.mock.web.MockHttpServletResponse callback(boolean verifiedEmail) throws Exception {
        verified=verifiedEmail;
        subject=UUID.randomUUID().toString();
        var start=mvc.perform(get("/oauth2/authorization/google")).andExpect(status().is3xxRedirection()).andReturn();
        var query=queryParams(start.getResponse().getRedirectedUrl());
        nonce=query.get("nonce");
        assertThat(nonce).isNotBlank();
        assertThat(query.get("code_challenge_method")).isEqualTo("S256");
        var session=(MockHttpSession)start.getRequest().getSession(false);
        var result=mvc.perform(get("/login/oauth2/code/google").param("state",query.get("state"))
                .param("code","mock-code").session(session)).andExpect(status().is3xxRedirection()).andReturn();
        assertThat(session.isInvalid()).isTrue();
        return result.getResponse();
    }

    @Test void callbackRefreshAndLogout() throws Exception {
        int callsBefore = tokenCalls.get();
        var login=callback(true);
        assertThat(tokenCalls.get()).isEqualTo(callsBefore + 1);
        assertThat(login.getRedirectedUrl()).isEqualTo(origin+"/login/complete");
        assertThat(login.getHeader("Cache-Control")).contains("no-store");
        Cookie initial=login.getCookie("refresh_token");
        assertThat(initial).isNotNull();
        assertThat(initial.isHttpOnly()).isTrue();
        assertThat(initial.getPath()).isEqualTo("/api/v1/auth");
        assertThat(db.queryForObject("SELECT count(*) FROM user_profiles WHERE subject=? AND email=?",Integer.class,subject,"mock@example.invalid")).isOne();

        var boot=mvc.perform(get("/api/v1/auth/csrf")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse();
        String csrf=json.readTree(boot.getContentAsString()).get("token").asText();
        Cookie csrfCookie=boot.getCookie("XSRF-TOKEN");

        var refresh=mvc.perform(post("/api/v1/auth/refresh").cookie(csrfCookie,initial).header("Origin",origin)
                .header("X-XSRF-TOKEN",csrf))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresIn").value(900))
                .andExpect(jsonPath("$.user.profileCompleted").value(false))
                .andExpect(jsonPath("$.user.email").value("mock@example.invalid"))
                .andExpect(jsonPath("$.user.role").value("USER_FREE"))
                .andExpect(jsonPath("$.user.missingFields").isArray())
                .andExpect(jsonPath("$.refreshToken").doesNotExist())
                .andReturn().getResponse();
        Cookie next=refresh.getCookie("refresh_token");
        assertThat(next.getValue()).isNotEqualTo(initial.getValue());
        var access=json.readTree(refresh.getContentAsString()).get("accessToken").asText();
        assertThat(SignedJWT.parse(access).getJWTClaimsSet().getStringListClaim("roles")).containsExactly("ROLE_USER_FREE");
        assertThat(refresh.getContentAsString()).doesNotContain(next.getValue());
        assertThat(refresh.getContentAsString()).doesNotContain(lastGoogleIdToken);

        // Google-signed ID token must be rejected by business APIs.
        mvc.perform(get("/api/v1/users/me").header("Authorization","Bearer "+lastGoogleIdToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"))
                .andExpect(jsonPath("$.missingFields").doesNotExist());

        // Incomplete profile can read /users/me and complete via PUT /users/me/profile.
        mvc.perform(get("/api/v1/users/me").header("Authorization","Bearer "+access))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.age").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.gender").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.profession").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.interests").isEmpty())
                .andExpect(jsonPath("$.profileCompleted").value(false))
                .andExpect(jsonPath("$.missingFields[0]").value("age"));
        mvc.perform(put("/api/v1/users/me/profile").header("Authorization","Bearer "+access).contentType("application/json")
                .content(json.writeValueAsBytes(new CreateProfileRequest("Mock Traveller",28,"Private","Engineer",List.of("Travel")))))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/users/me").header("Authorization","Bearer "+access))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Mock Traveller"))
                .andExpect(jsonPath("$.age").value(28))
                .andExpect(jsonPath("$.gender").value("Private"))
                .andExpect(jsonPath("$.profession").value("Engineer"))
                .andExpect(jsonPath("$.interests[0]").value("Travel"))
                .andExpect(jsonPath("$.role").value("USER_FREE"))
                .andExpect(jsonPath("$.profileCompleted").value(true))
                .andExpect(jsonPath("$.missingFields").isEmpty());

        // Promoting role in DB is preserved across repeat login and issued in JWT on next refresh.
        UUID userId = UUID.fromString(json.readTree(refresh.getContentAsString()).get("user").get("id").asText());
        assertThatThrownBy(() -> db.update("UPDATE user_profiles SET role='SUPERUSER' WHERE id=?", userId))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        db.update("UPDATE user_profiles SET role='ADMIN' WHERE id=?", userId);
        tokens.login(google(subject, true));
        var adminRefresh = mvc.perform(post("/api/v1/auth/refresh").cookie(csrfCookie, next).header("Origin", origin)
                        .header("X-XSRF-TOKEN", csrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.role").value("ADMIN"))
                .andReturn().getResponse();
        next = adminRefresh.getCookie("refresh_token");
        String adminAccess = json.readTree(adminRefresh.getContentAsString()).get("accessToken").asText();
        assertThat(SignedJWT.parse(adminAccess).getJWTClaimsSet().getStringListClaim("roles")).containsExactly("ROLE_ADMIN");
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + adminAccess))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("ADMIN"));

        // Logout revokes family and clears cookie; existing access JWT stays valid until expiry.
        mvc.perform(post("/api/v1/auth/logout").cookie(csrfCookie,next).header("Origin",origin).header("X-XSRF-TOKEN",csrf))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(cookie().maxAge("refresh_token",0));
        mvc.perform(post("/api/v1/auth/refresh").cookie(csrfCookie,next).header("Origin",origin).header("X-XSRF-TOKEN",csrf))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"))
                .andExpect(jsonPath("$.missingFields").doesNotExist());
        mvc.perform(get("/api/v1/users/me").header("Authorization","Bearer "+access)).andExpect(status().isOk());
    }

    @Test void unverifiedEmailCreatesNoAccountOrCredentials() throws Exception {
        int callsBefore = tokenCalls.get();
        var res=callback(false);
        assertThat(tokenCalls.get()).isEqualTo(callsBefore + 1);
        assertThat(res.getHeader("Cache-Control")).contains("no-store");
        assertThat(res.getRedirectedUrl()).isEqualTo(origin+"/login/error");
        assertThat(res.getCookie("refresh_token")).isNull();
        assertThat(db.queryForObject("SELECT count(*) FROM user_profiles WHERE subject=?",Integer.class,subject)).isZero();
    }

    @Test void invalidIdentityCreatesNoAccount() {
        var wrongIssuerClaims = Map.<String,Object>of("sub",UUID.randomUUID().toString(),"iss","https://evil.example",
                "email","test@example.invalid","email_verified",true);
        var wrongIssuer = new DefaultOidcUser(List.of(), new OidcIdToken("tok", Instant.now(), Instant.now().plusSeconds(300), wrongIssuerClaims));
        var blankSubClaims = Map.<String,Object>of("sub"," ","iss","https://accounts.google.com",
                "email","test@example.invalid","email_verified",true);
        var blankSub = new DefaultOidcUser(List.of(), new OidcIdToken("tok", Instant.now(), Instant.now().plusSeconds(300), blankSubClaims));
        assertThatThrownBy(() -> tokens.login(null)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> tokens.login(wrongIssuer)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> tokens.login(blankSub)).isInstanceOf(ApiFailure.class);
        assertThat(db.queryForObject("SELECT count(*) FROM user_profiles WHERE issuer='https://evil.example'",Integer.class)).isZero();
    }

    @Test void wrongOAuthStateRedirectsToError() throws Exception {
        var start=mvc.perform(get("/oauth2/authorization/google")).andExpect(status().is3xxRedirection()).andReturn();
        var session=(MockHttpSession)start.getRequest().getSession(false);
        var result=mvc.perform(get("/login/oauth2/code/google").param("state","wrong-state")
                .param("code","mock-code").session(session)).andExpect(status().is3xxRedirection()).andReturn();
        assertThat(result.getResponse().getRedirectedUrl()).isEqualTo(origin+"/login/error");
        assertThat(result.getResponse().getCookie("refresh_token")).isNull();
        assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store");
    }

    @Test void concurrentLoginAndRefresh() throws Exception {
        var identity=google(UUID.randomUUID().toString(),true);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->tokens.login(identity));
            var second=pool.submit(()->tokens.login(identity));
            var raw=first.get().raw();
            second.get();
            assertThat(db.queryForObject("SELECT count(*) FROM user_profiles WHERE subject=?",Integer.class,identity.getSubject())).isOne();
            UUID id=db.queryForObject("SELECT id FROM user_profiles WHERE subject=?",UUID.class,identity.getSubject());
            Instant firstLogin=db.queryForObject("SELECT last_login_at FROM user_profiles WHERE id=?",Instant.class,id);
            db.update("UPDATE user_profiles SET name='Edited' WHERE id=?",id);
            tokens.login(identity);
            assertThat(db.queryForObject("SELECT name FROM user_profiles WHERE id=?",String.class,id)).isEqualTo("Edited");
            assertThat(db.queryForObject("SELECT last_login_at FROM user_profiles WHERE id=?",Instant.class,id)).isAfterOrEqualTo(firstLogin);
            var a=pool.submit(()->tokens.rotate(raw));
            var b=pool.submit(()->tokens.rotate(raw));
            var rotated=List.of(a.get(),b.get()).stream().flatMap(Optional::stream).toList();
            assertThat(rotated).hasSize(1);
            assertThat(tokens.rotate(rotated.getFirst().credential().raw())).isEmpty();
            var expired=tokens.login(identity);
            db.update("UPDATE refresh_tokens SET expires_at=now() WHERE user_id=?",id);
            assertThat(tokens.rotate(expired.raw())).isEmpty();
        }
    }

    @Test void swaggerUiIncludesAutoAuthScript() throws Exception {
        mvc.perform(get("/swagger-ui/index.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("./auto-auth.js")));
        mvc.perform(get("/swagger-ui/auto-auth.js"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/javascript"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("woa_csrf_token")));
    }

    @Test void cookieWritesRequireTrustedOriginAndCsrf() throws Exception {
        var boot=mvc.perform(get("/api/v1/auth/csrf")).andReturn().getResponse();
        Cookie csrfCookie=boot.getCookie("XSRF-TOKEN");
        for(String route:List.of("refresh","logout")) {
            mvc.perform(post("/api/v1/auth/"+route).header("Origin",origin))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
            mvc.perform(post("/api/v1/auth/"+route).cookie(csrfCookie).header("Origin",origin).header("X-XSRF-TOKEN","wrong-token"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
            mvc.perform(post("/api/v1/auth/"+route).header("Origin","https://example.invalid"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        }
    }
}
