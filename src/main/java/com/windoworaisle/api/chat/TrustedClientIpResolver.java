package com.windoworaisle.api.chat;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * Resolves the real client IP for rate limiting without trusting arbitrary
 * {@code X-Forwarded-For} headers. Forwarded hops are inspected right-to-left
 * only when the immediate TCP peer belongs to {@code chat.trusted-proxies}.
 */
@Component
public class TrustedClientIpResolver {
    private final List<Cidr> trustedProxies;

    @org.springframework.beans.factory.annotation.Autowired
    public TrustedClientIpResolver(ChatSettings settings) {
        this(settings.trustedProxies());
    }

    TrustedClientIpResolver(String configured) {
        List<Cidr> parsed = new ArrayList<>();
        if (configured != null && !configured.isBlank()) {
            for (String token : configured.split(",")) {
                String trimmed = token.trim();
                if (!trimmed.isEmpty()) {
                    parsed.add(Cidr.parse(trimmed));
                }
            }
        }
        this.trustedProxies = List.copyOf(parsed);
    }

    public String resolve(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        List<String> forwarded = request.getHeaders("X-Forwarded-For") == null
                ? List.of()
                : Collections.list(request.getHeaders("X-Forwarded-For"));
        return resolve(remote, forwarded);
    }

    public String resolve(InetAddress remoteAddress, HttpHeaders headers) {
        if (remoteAddress == null) {
            return "unknown";
        }
        List<String> forwarded = headers == null ? List.of() : headers.getOrEmpty("X-Forwarded-For");
        return resolve(remoteAddress.getHostAddress(), forwarded);
    }

    String resolve(String remoteAddr, List<String> xForwardedForHeaders) {
        InetAddress peer = parseLiteralIp(remoteAddr);
        if (peer == null) {
            return remoteAddr == null || remoteAddr.isBlank() ? "unknown" : remoteAddr;
        }
        if (!isTrusted(peer) || xForwardedForHeaders == null || xForwardedForHeaders.isEmpty()) {
            return peer.getHostAddress();
        }
        List<String> chain = new ArrayList<>();
        for (String header : xForwardedForHeaders) {
            if (header == null || header.isBlank()) {
                continue;
            }
            for (String part : header.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    chain.add(trimmed);
                }
            }
        }
        // Walk from the proxy closest to the app outward, stopping at the first untrusted literal IP.
        String fallback = peer.getHostAddress();
        for (int i = chain.size() - 1; i >= 0; i--) {
            InetAddress hop = parseLiteralIp(chain.get(i));
            if (hop == null) {
                return fallback;
            }
            fallback = hop.getHostAddress();
            if (!isTrusted(hop)) {
                return fallback;
            }
        }
        return fallback;
    }

    private boolean isTrusted(InetAddress address) {
        for (Cidr cidr : trustedProxies) {
            if (cidr.matches(address)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parses only literal IPv4/IPv6 strings so untrusted header input never triggers DNS resolution.
     */
    static InetAddress parseLiteralIp(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String candidate = value.trim();
        if (candidate.startsWith("[") && candidate.endsWith("]")) {
            candidate = candidate.substring(1, candidate.length() - 1);
        }
        int zone = candidate.indexOf('%');
        if (zone > 0) {
            candidate = candidate.substring(0, zone);
        }
        if (candidate.indexOf(':') < 0 && !isIpv4Literal(candidate)) {
            return null;
        }
        if (candidate.indexOf(':') >= 0 && !candidate.matches("[0-9a-fA-F:.]+")) {
            return null;
        }
        try {
            return InetAddress.getByName(candidate);
        } catch (UnknownHostException ignored) {
            return null;
        }
    }

    private static boolean isIpv4Literal(String value) {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) {
                    return false;
                }
            }
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    private record Cidr(byte[] network, int prefixBits) {
        static Cidr parse(String spec) {
            int slash = spec.indexOf('/');
            String ipPart = slash >= 0 ? spec.substring(0, slash) : spec;
            InetAddress address = parseLiteralIp(ipPart);
            if (address == null) {
                throw new IllegalArgumentException("Invalid trusted proxy IP/CIDR: " + spec);
            }
            byte[] bytes = address.getAddress();
            int maxBits = bytes.length * 8;
            int prefix = maxBits;
            if (slash >= 0) {
                try {
                    prefix = Integer.parseInt(spec.substring(slash + 1));
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("Invalid trusted proxy CIDR prefix: " + spec);
                }
                if (prefix < 0 || prefix > maxBits) {
                    throw new IllegalArgumentException("Trusted proxy CIDR prefix out of range: " + spec);
                }
            }
            return new Cidr(bytes, prefix);
        }

        boolean matches(InetAddress address) {
            byte[] other = address.getAddress();
            if (other.length != network.length) {
                return false;
            }
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (other[i] != network[i]) {
                    return false;
                }
            }
            int remainder = prefixBits % 8;
            if (remainder == 0) {
                return true;
            }
            int mask = 0xFF << (8 - remainder);
            return (other[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }
}
