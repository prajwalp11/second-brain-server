package com.secondbrain.second_brain_server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-IP rate limits for the public auth endpoints, with a separate allowance per kind of action so
 * one flow (e.g. retrying a code) never uses up another's (e.g. signing in).
 *
 * <ul>
 *   <li>Sign in ({@code /login}, {@code /google}): 10 per 15 minutes</li>
 *   <li>Register: 5 per hour</li>
 *   <li>Send a code ({@code /forgot-password}, {@code /resend-verification}, {@code /request-account-deletion}): 5 per 15 minutes</li>
 * </ul>
 *
 * Not limited here: {@code /refresh} and {@code /logout} (called automatically, nothing to guess), and
 * code checks ({@code /verify-email}, {@code /reset-password}, {@code /delete-account}), because each
 * code already stops working after a few wrong guesses (auth.otp.max-attempts in AuthService).
 */
@Component
@Slf4j
public class AuthRateLimitFilter extends OncePerRequestFilter {

    private static final String PREFIX = "/api/auth/";
    private static final long MINUTE_MS = 60_000L;

    private enum Bucket {
        SIGN_IN(10, 15 * MINUTE_MS),
        REGISTER(5, 60 * MINUTE_MS),
        SEND_CODE(5, 15 * MINUTE_MS);

        final int max;
        final long windowMs;

        Bucket(int max, long windowMs) {
            this.max = max;
            this.windowMs = windowMs;
        }
    }

    private static final Map<String, Bucket> BUCKET_BY_ENDPOINT = Map.of(
            "login", Bucket.SIGN_IN,
            "google", Bucket.SIGN_IN,
            "register", Bucket.REGISTER,
            "forgot-password", Bucket.SEND_CODE,
            "resend-verification", Bucket.SEND_CODE,
            "request-account-deletion", Bucket.SEND_CODE);

    /** nginx runs on the same host and forwards from loopback; only then is X-Real-IP trustworthy. */
    private static final Set<String> TRUSTED_PROXIES = Set.of("127.0.0.1", "0:0:0:0:0:0:0:1", "::1");

    /** "BUCKET|ip" -> fixed window. */
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        Bucket bucket = bucketFor(request);
        if (bucket == null) {
            filterChain.doFilter(request, response);
            return;
        }

        String ip = clientIp(request);
        long now = System.currentTimeMillis();
        Window window = windows.compute(bucket.name() + "|" + ip, (key, existing) ->
                existing == null || now - existing.start >= bucket.windowMs
                        ? new Window(now, 1)
                        : new Window(existing.start, existing.count + 1));

        if (window.count > bucket.max) {
            long retryAfterSeconds = Math.max(1, (window.start + bucket.windowMs - now) / 1000);
            log.warn("Auth rate limit hit: bucket={} ip={} path={}", bucket, ip, request.getRequestURI());
            response.setStatus(429);
            response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
            response.setContentType("application/json");
            response.getWriter().write(
                    "{\"status\":429,\"message\":\"Too many attempts. Please try again in a few minutes.\"}");
            return;
        }

        filterChain.doFilter(request, response);
    }

    /** The limit for this request, or null when it is not limited (non-POST, refresh, logout, other paths). */
    private Bucket bucketFor(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) return null;
        String path = request.getRequestURI();
        if (!path.startsWith(PREFIX)) return null;
        return BUCKET_BY_ENDPOINT.get(path.substring(PREFIX.length()));
    }

    /**
     * The real client address. Behind nginx, X-Real-IP is set by nginx itself ($remote_addr), so it is
     * used only when the request came from the local proxy. X-Forwarded-For is never trusted: its
     * first entry is whatever the client sent.
     */
    private String clientIp(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        if (TRUSTED_PROXIES.contains(remote)) {
            String realIp = request.getHeader("X-Real-IP");
            if (realIp != null && !realIp.isBlank()) return realIp.trim();
        }
        return remote;
    }

    /** Drop expired windows so the map does not grow with every IP ever seen. */
    @Scheduled(fixedRate = 10 * MINUTE_MS)
    void evictExpired() {
        long now = System.currentTimeMillis();
        windows.entrySet().removeIf(e -> {
            Bucket bucket = Bucket.valueOf(e.getKey().substring(0, e.getKey().indexOf('|')));
            return now - e.getValue().start >= bucket.windowMs;
        });
    }

    /** Immutable so compute() swaps it atomically. */
    private record Window(long start, int count) {}
}
