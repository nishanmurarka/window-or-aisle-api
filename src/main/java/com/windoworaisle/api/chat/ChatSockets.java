package com.windoworaisle.api.chat;

import com.windoworaisle.api.profile.service.UserProfileService;
import com.windoworaisle.api.security.SecurityConfig;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageHandler;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.ExecutorChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.messaging.StompSubProtocolErrorHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

@Configuration
@EnableWebSocketMessageBroker
class ChatSockets implements WebSocketMessageBrokerConfigurer, SchedulingConfigurer {
    private static final String DEST = "/user/queue/chat-events";
    private static final String SLOT = ChatSockets.class.getName();
    private static final int MAX_NATIVE_HEADERS = 16;
    private static final int MAX_NATIVE_HEADER_CHARS = 4096;

    private final Map<UUID, Slot> slots = new HashMap<>();
    private final Map<String, Slot> sessions = new ConcurrentHashMap<>();
    private final Semaphore connectChecks;
    private final JwtDecoder decoder;
    private final JwtAuthenticationConverter authentication = SecurityConfig.jwtAuthenticationConverter();
    private final UserProfileService profiles;
    private final ChatLimits limits;
    private final Clock clock;
    private final ChatMetrics metrics;
    private final ChatSettings settings;
    private final TrustedClientIpResolver clientIpResolver;
    private final String origin;
    private final ThreadPoolTaskExecutor inboundExecutor;
    private final ThreadPoolTaskExecutor outboundExecutor;
    private final ThreadPoolTaskScheduler taskScheduler;

    private static final class Slot {
        final AtomicBoolean closed = new AtomicBoolean(false);
        volatile Instant expires;
        volatile UUID user;
        volatile WebSocketSession session;
        volatile String subscription;

        Slot(Instant deadline) {
            expires = deadline;
        }
    }

    ChatSockets(JwtDecoder decoder, UserProfileService profiles, ChatLimits limits, Clock clock,
            @Value("${FRONTEND_ORIGIN}") String origin, ChatSettings settings, ChatMetrics metrics,
            TrustedClientIpResolver clientIpResolver) {
        this.origin = validateOrigin(origin);
        this.metrics = metrics;
        this.settings = settings;
        this.clientIpResolver = clientIpResolver;
        this.decoder = decoder;
        this.profiles = profiles;
        this.limits = limits;
        this.clock = clock;
        this.connectChecks = new Semaphore(settings.connectChecks());
        this.inboundExecutor = boundedExecutor("chat-ws-in-", settings.queueCapacity(), true);
        this.outboundExecutor = boundedExecutor("chat-ws-out-", settings.queueCapacity(), false);
        this.taskScheduler = new ThreadPoolTaskScheduler();
        this.taskScheduler.setPoolSize(1);
        this.taskScheduler.setThreadNamePrefix("chat-sched-");
        this.taskScheduler.setRemoveOnCancelPolicy(true);
        this.taskScheduler.initialize();

        metrics.bindGauge("chat.ws.sessions.raw", this, ChatSockets::getRawSessions);
        metrics.bindGauge("chat.ws.sessions.authenticated", this, ChatSockets::getAuthenticatedSessions);
        metrics.bindGauge("chat.ws.subscriptions.active", this, ChatSockets::getSubscriptions);
        metrics.bindGauge("chat.ws.executor.inbound.queue", inboundExecutor,
                e -> e.getThreadPoolExecutor().getQueue().size());
        metrics.bindGauge("chat.ws.executor.outbound.queue", outboundExecutor,
                e -> e.getThreadPoolExecutor().getQueue().size());
    }

    static String validateOrigin(String candidate) {
        if (candidate == null || candidate.isBlank() || candidate.contains("*") || candidate.endsWith("/")) {
            throw new IllegalArgumentException("Invalid FRONTEND_ORIGIN for chat WebSocket endpoint");
        }
        URI uri = URI.create(candidate);
        String scheme = uri.getScheme();
        if ((!"http".equals(scheme) && !"https".equals(scheme))
                || uri.getHost() == null || uri.getHost().isBlank()
                || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Invalid FRONTEND_ORIGIN for chat WebSocket endpoint");
        }
        return candidate;
    }

    private ThreadPoolTaskExecutor boundedExecutor(String prefix, int queueCapacity, boolean inbound) {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix(prefix);
        executor.setRejectedExecutionHandler((task, pool) -> {
            metrics.executorRejected(inbound);
            throw new RejectedExecutionException("Chat WebSocket executor queue full");
        });
        executor.initialize();
        return executor;
    }

    @PreDestroy
    void shutdownExecutors() {
        inboundExecutor.shutdown();
        outboundExecutor.shutdown();
        taskScheduler.shutdown();
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.setTaskScheduler(taskScheduler);
    }

    @Bean
    ThreadPoolTaskScheduler chatHeartbeats() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("chat-heartbeat-");
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    public void configureMessageBroker(MessageBrokerRegistry broker) {
        broker.enableSimpleBroker("/queue")
                .setHeartbeatValue(new long[] { settings.heartbeatMillis(), settings.heartbeatMillis() })
                .setTaskScheduler(chatHeartbeats());
    }

    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.setErrorHandler(new StompSubProtocolErrorHandler() {
            @Override
            public Message<byte[]> handleClientMessageProcessingError(Message<byte[]> message, Throwable error) {
                var headers = StompHeaderAccessor.create(StompCommand.ERROR);
                headers.setMessage("Session rejected");
                return MessageBuilder.createMessage(new byte[0], headers.getMessageHeaders());
            }
        });
        registry.addEndpoint("/api/v1/ws").setAllowedOrigins(origin).addInterceptors(new HandshakeInterceptor() {
            public boolean beforeHandshake(ServerHttpRequest req, ServerHttpResponse res, WebSocketHandler h,
                    Map<String, Object> attrs) {
                if (!settings.enabled() || !origin.equals(req.getHeaders().getOrigin())
                        || req.getURI().getRawQuery() != null) {
                    metrics.handshakeRejected();
                    res.setStatusCode(settings.enabled() ? HttpStatus.FORBIDDEN : HttpStatus.SERVICE_UNAVAILABLE);
                    return false;
                }
                var remote = req.getRemoteAddress();
                String clientIp = remote == null ? null
                        : clientIpResolver.resolve(remote.getAddress(), req.getHeaders());
                synchronized (slots) {
                    if (clientIp == null || slots.size() >= settings.maxSockets()
                            || !limits.admit("ws/" + clientIp, settings.upgradesPerMinute(), Duration.ofMinutes(1))) {
                        metrics.handshakeRejected();
                        res.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
                        return false;
                    }
                    UUID key = UUID.randomUUID();
                    slots.put(key, new Slot(clock.instant().plusSeconds(8)));
                    attrs.put(SLOT, key);
                    if (req instanceof ServletServerHttpRequest servlet)
                        servlet.getServletRequest().setAttribute(SLOT, key);
                }
                return true;
            }

            public void afterHandshake(ServerHttpRequest req, ServerHttpResponse res, WebSocketHandler h,
                    Exception error) {
                if (req instanceof ServletServerHttpRequest servlet && (error != null
                        || res instanceof ServletServerHttpResponse response
                                && response.getServletResponse().getStatus() >= 400)) {
                    synchronized (slots) {
                        Slot removed = slots.remove(servlet.getServletRequest().getAttribute(SLOT));
                        if (removed != null) {
                            removed.closed.set(true);
                        }
                    }
                }
            }
        });
    }

    public void configureWebSocketTransport(WebSocketTransportRegistration t) {
        t.setMessageSizeLimit(8192).setSendBufferSizeLimit(32768).setSendTimeLimit(5000).setTimeToFirstMessage(8000);
        t.addDecoratorFactory(delegate -> new WebSocketHandlerDecorator(delegate) {
            public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                Slot slot;
                synchronized (slots) {
                    slot = slots.get(session.getAttributes().get(SLOT));
                    if (slot == null || slot.closed.get() || !clock.instant().isBefore(slot.expires)) {
                        if (slot != null) {
                            slot.closed.set(true);
                            slots.remove(session.getAttributes().get(SLOT));
                        }
                        slot = null;
                    } else {
                        slot.session = session;
                        sessions.put(session.getId(), slot);
                    }
                }
                if (slot == null) {
                    session.close(CloseStatus.POLICY_VIOLATION);
                    return;
                }
                super.afterConnectionEstablished(session);
            }

            public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
                try {
                    super.afterConnectionClosed(session, status);
                } finally {
                    Slot removed = sessions.remove(session.getId());
                    if (removed != null) {
                        removed.closed.set(true);
                    }
                    synchronized (slots) {
                        Slot byKey = slots.remove(session.getAttributes().get(SLOT));
                        if (byKey != null) {
                            byKey.closed.set(true);
                        }
                    }
                }
            }
        });
    }

    @Scheduled(fixedDelay = 1000)
    void sweep() {
        List<WebSocketSession> expired = new ArrayList<>();
        Instant now = clock.instant();
        synchronized (slots) {
            slots.values().removeIf(s -> {
                if (now.isBefore(s.expires) && !s.closed.get()) {
                    return false;
                }
                if (!s.closed.compareAndSet(false, true)) {
                    if (s.session != null) {
                        sessions.remove(s.session.getId());
                    }
                    return true;
                }
                if (s.session != null) {
                    sessions.remove(s.session.getId());
                    expired.add(s.session);
                }
                return true;
            });
        }
        for (var session : expired) {
            metrics.expired();
            try {
                session.close(CloseStatus.POLICY_VIOLATION);
            } catch (IOException | IllegalStateException ignored) {
                // Slot and session references are already evicted; ignore broken socket close errors.
            }
        }
    }

    public int getRawSessions() {
        synchronized (slots) {
            return slots.size();
        }
    }

    public long getAuthenticatedSessions() {
        return sessions.values().stream().filter(s -> s.user != null && live(s)).count();
    }

    public long getSubscriptions() {
        return sessions.values().stream().filter(s -> s.subscription != null && live(s)).count();
    }

    private boolean live(Slot slot) {
        return slot != null && !slot.closed.get() && clock.instant().isBefore(slot.expires);
    }

    private static void deny() {
        throw new IllegalArgumentException("Session rejected");
    }

    private static void validateHeaderBounds(StompHeaderAccessor accessor) {
        Map<String, List<String>> nativeHeaders = accessor.toNativeHeaderMap();
        if (nativeHeaders.size() > MAX_NATIVE_HEADERS) {
            deny();
        }
        int totalChars = 0;
        for (var entry : nativeHeaders.entrySet()) {
            totalChars += entry.getKey() == null ? 0 : entry.getKey().length();
            if (entry.getValue() != null) {
                for (String value : entry.getValue()) {
                    totalChars += value == null ? 0 : value.length();
                    if (totalChars > MAX_NATIVE_HEADER_CHARS) {
                        deny();
                    }
                }
            }
        }
    }

    public void configureClientInboundChannel(ChannelRegistration channel) {
        channel.taskExecutor(inboundExecutor);
        channel.interceptors(new ChannelInterceptor() {
            public Message<?> preSend(Message<?> message, MessageChannel ch) {
                var h = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
                if (h == null || h.getSessionId() == null) {
                    deny();
                    return null;
                }
                Slot s = sessions.get(h.getSessionId());
                if (h.getCommand() == StompCommand.DISCONNECT)
                    return message;
                if (!live(s))
                    deny();
                if (h.getCommand() == StompCommand.CONNECT || h.getCommand() == StompCommand.STOMP) {
                    validateHeaderBounds(h);
                    // STOMP 1.2 header names are case-sensitive; clients must send "Authorization: Bearer <jwt>".
                    var values = h.getNativeHeader("Authorization");
                    h.removeNativeHeader("Authorization");
                    if (s.user != null || values == null || values.size() != 1
                            || !values.getFirst().startsWith("Bearer "))
                        deny();
                    if (!connectChecks.tryAcquire())
                        deny();
                    try {
                        var jwt = decoder.decode(values.getFirst().substring(7));
                        UUID id = UUID.fromString(jwt.getSubject());
                        if (jwt.getExpiresAt() == null || !clock.instant().isBefore(jwt.getExpiresAt()))
                            deny();
                        if (!profiles.current(id).profileCompleted())
                            deny();
                        synchronized (slots) {
                            if (!live(s) || s.user != null
                                    || slots.values().stream().filter(x -> id.equals(x.user) && live(x)).count()
                                            >= settings.tabs())
                                deny();
                            s.expires = jwt.getExpiresAt();
                            s.user = id;
                        }
                        h.setUser(authentication.convert(jwt));
                        return message;
                    } finally {
                        connectChecks.release();
                    }
                }
                if (s.user == null || h.getUser() == null || !s.user.toString().equals(h.getUser().getName()))
                    deny();
                synchronized (s) {
                    if (h.getCommand() == StompCommand.SUBSCRIBE && DEST.equals(h.getDestination())
                            && s.subscription == null && h.getSubscriptionId() != null) {
                        validateHeaderBounds(h);
                        s.subscription = h.getSubscriptionId();
                    } else if (h.getCommand() == StompCommand.UNSUBSCRIBE && s.subscription != null
                            && s.subscription.equals(h.getSubscriptionId())) {
                        s.subscription = null;
                    } else if (h.getMessageType() != SimpMessageType.HEARTBEAT) {
                        deny();
                    }
                }
                return message;
            }
        });
    }

    public void configureClientOutboundChannel(ChannelRegistration channel) {
        channel.taskExecutor(outboundExecutor);
        channel.interceptors(new ExecutorChannelInterceptor() {
            public Message<?> beforeHandle(Message<?> m, MessageChannel c, MessageHandler handler) {
                if (SimpMessageHeaderAccessor.getMessageType(m.getHeaders()) != SimpMessageType.MESSAGE)
                    return m;
                String id = SimpMessageHeaderAccessor.getSessionId(m.getHeaders());
                Slot s = id == null ? null : sessions.get(id);
                return live(s) && s.user != null ? m : null;
            }
        });
    }
}
