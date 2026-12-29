package com.windoworaisle.api.chat;

import com.windoworaisle.api.exception.ApiFailure;
import com.windoworaisle.api.profile.service.UserProfileService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
class ChatAdmission implements WebMvcConfigurer, HandlerInterceptor {
    private final ChatLimits limits;
    private final UserProfileService profiles;
    private final ChatMetrics metrics;
    private final ChatSettings settings;
    private final TrustedClientIpResolver clientIpResolver;
    private final Semaphore requests;

    ChatAdmission(ChatLimits limits, UserProfileService profiles, ChatSettings settings,
            ChatMetrics metrics, TrustedClientIpResolver clientIpResolver) {
        this.metrics = metrics;
        this.settings = settings;
        this.limits = limits;
        this.profiles = profiles;
        this.clientIpResolver = clientIpResolver;
        this.requests = new Semaphore(settings.concurrentRequests());
    }

    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/v1/conversations", "/api/v1/conversations/**",
                "/api/v1/users/*/block", "/api/v1/users/*/unblock", "/api/v1/users/me/blocks");
    }

    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        res.setHeader("Cache-Control", "no-store");
        if (!settings.enabled())
            throw ApiFailure.chatDisabled();
        if (req.getUserPrincipal() == null)
            throw ApiFailure.unauthorized();
        UUID user = UUID.fromString(req.getUserPrincipal().getName());
        req.setAttribute("chat.start", System.nanoTime());
        String path = req.getRequestURI();
        String method = req.getMethod();
        boolean ok = limits.admit("ip/" + clientIpResolver.resolve(req), 600, Duration.ofMinutes(1));
        if ("GET".equals(method) || ("PATCH".equals(method) && path.endsWith("/read")))
            ok &= limits.admit("read/" + user, settings.readsPerMinute(), Duration.ofMinutes(1));
        else if ("POST".equals(method) && path.endsWith("/messages"))
            ok &= limits.admit("msg/" + user, settings.messagesPerMinute(), Duration.ofMinutes(1))
                    && limits.admit("burst/" + user, settings.messagesPerSecond(), Duration.ofSeconds(1));
        else if ("POST".equals(method) && path.endsWith("/conversations"))
            ok &= limits.admit("intro/" + user, settings.introsPerHour(), Duration.ofHours(1))
                    && limits.admit("intro-burst/" + user, settings.introsPerMinute(), Duration.ofMinutes(1));
        else
            ok &= limits.admit("safety/" + user, settings.moderationPerHour(), Duration.ofHours(1));
        if (!ok) {
            metrics.rejected();
            throw ApiFailure.tooManyRequests("Please try again later.");
        }
        if (!requests.tryAcquire()) {
            metrics.rejected();
            throw ApiFailure.processingUnavailable("Chat is busy.");
        }
        try {
            var profile = profiles.current(user);
            if (!profile.profileCompleted())
                throw ApiFailure.incomplete(profile.missingFields());
            return true;
        } catch (RuntimeException e) {
            requests.release();
            throw e;
        }
    }

    public void afterCompletion(HttpServletRequest req, HttpServletResponse res, Object handler, Exception error) {
        requests.release();
        if (req.getAttribute("chat.start") instanceof Long startedAt) {
            metrics.request(System.nanoTime() - startedAt);
        }
    }
}
