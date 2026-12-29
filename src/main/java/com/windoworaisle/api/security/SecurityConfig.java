package com.windoworaisle.api.security;

import java.util.List;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.*;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.*;
import org.springframework.web.cors.*;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
@EnableScheduling
public class SecurityConfig {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SecurityConfig.class);
    private final String frontend;
    private final String apiOrigin;
    public SecurityConfig(@Value("${FRONTEND_ORIGIN}") String frontend, @Value("${API_ORIGIN}") String apiOrigin) {
        this.frontend = frontend;
        this.apiOrigin = apiOrigin;
    }

    private static void reject(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setHeader("Cache-Control","no-store");
        String message = status == 401 ? "Authentication required."
                : "FORBIDDEN".equals(code) ? "Access denied." : "Request verification failed.";
        response.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }

    @Bean @Order(1)
    SecurityFilterChain oauth(HttpSecurity http, ClientRegistrationRepository registrations,
                              RefreshTokenService tokens, AuthController cookies) throws Exception {
        var resolver = new DefaultOAuth2AuthorizationRequestResolver(registrations, "/oauth2/authorization");
        resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        return http.securityMatcher("/oauth2/**","/login/**").authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .requestCache(c -> c.disable()).logout(l -> l.disable())
                .oauth2Login(login -> login.authorizationEndpoint(a -> a.authorizationRequestResolver(resolver))
                        .authorizedClientRepository(new HttpSessionOAuth2AuthorizedClientRepository())
                        .successHandler((req,res,auth) -> {
                            String redirect = frontend + "/login/error";
                            try {
                                var credential = tokens.login((OidcUser) auth.getPrincipal());
                                res.addHeader("Set-Cookie", cookies.cookie(credential.raw(), credential.expiry()));
                                redirect = frontend + "/login/complete";
                            } catch (RuntimeException failure) {
                                log.warn("Local login provisioning failed ({})", failure.getClass().getSimpleName());
                            } finally { invalidate(req); }
                            res.setHeader("Cache-Control","no-store");
                            res.sendRedirect(redirect);
                        }).failureHandler((req,res,ex) -> {
                            if (ex instanceof org.springframework.security.oauth2.core.OAuth2AuthenticationException oauth)
                                log.warn("OIDC login failed ({})", oauth.getError().getErrorCode());
                            invalidate(req);
                            res.setHeader("Cache-Control","no-store");
                            res.sendRedirect(frontend + "/login/error");
                        })).build();
    }

    private static void invalidate(HttpServletRequest req) {
        var session = req.getSession(false);
        if (session != null) session.invalidate();
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }

    @Bean @Order(2)
    SecurityFilterChain businessApi(HttpSecurity http, @Value("${AUTH_COOKIE_SECURE:true}") boolean secure) throws Exception {
        var csrf = new CookieCsrfTokenRepository();
        csrf.setCookieCustomizer(b -> b.path("/api/v1/auth").secure(secure).sameSite("Lax").httpOnly(true));
        var trusted = List.of(frontend, apiOrigin);
        var cors = new CorsConfiguration();
        cors.setAllowedOrigins(trusted);
        cors.setAllowedHeaders(List.of("Authorization","Content-Type","X-XSRF-TOKEN","If-None-Match"));
        cors.setExposedHeaders(List.of("ETag","Retry-After"));
        cors.setAllowedMethods(List.of("GET","POST","PUT","PATCH","OPTIONS"));
        cors.setAllowCredentials(true);
        var sources = new UrlBasedCorsConfigurationSource();
        sources.registerCorsConfiguration("/api/**",cors);
        return http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable()).logout(c -> c.disable())
                .cors(c -> c.configurationSource(sources))
                .csrf(c -> c.csrfTokenRepository(csrf).requireCsrfProtectionMatcher(SecurityConfig::cookiePost))
                .addFilterBefore(new OncePerRequestFilter() {
                    protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)
                            throws IOException, ServletException {
                        if (cookiePost(req) && (req.getHeader("Origin") == null || !trusted.contains(req.getHeader("Origin"))))
                            reject(res,403,"CSRF_INVALID");
                        else chain.doFilter(req,res);
                    }
                }, org.springframework.web.filter.CorsFilter.class)
                .authorizeHttpRequests(a -> a.requestMatchers("/api/v1/auth/**","/v3/api-docs/**","/swagger-ui/**","/swagger-ui.html").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.GET, "/api/v1/flights/search", "/api/v1/airports", "/api/v1/ws").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.GET, "/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.GET, "/actuator/metrics", "/actuator/metrics/**").hasRole("ADMIN")
                        .requestMatchers("/actuator/**").denyAll()
                        .requestMatchers("/api/**").authenticated().anyRequest().denyAll())
                .exceptionHandling(e -> e.authenticationEntryPoint((q,r,x) -> reject(r,401,"AUTHENTICATION_REQUIRED"))
                        .accessDeniedHandler((q,r,x) -> reject(r,403,
                                x instanceof CsrfException ? "CSRF_INVALID" : "FORBIDDEN")))
                .oauth2ResourceServer(o -> o.jwt(j -> j.jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        .authenticationEntryPoint((q,r,x) -> reject(r,401,"AUTHENTICATION_REQUIRED")))
                .build();
    }

    public static org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter jwtAuthenticationConverter() {
        var authorities = new org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName("roles");
        authorities.setAuthorityPrefix("");
        var converter = new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authorities);
        return converter;
    }

    private static boolean cookiePost(HttpServletRequest req) {
        String path = req.getRequestURI().substring(req.getContextPath().length());
        return "POST".equals(req.getMethod()) && path.startsWith("/api/v1/auth/");
    }
}
