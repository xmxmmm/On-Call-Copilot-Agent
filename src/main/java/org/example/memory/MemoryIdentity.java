package org.example.memory;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;

@Component
public class MemoryIdentity {
    private static final String COOKIE = "copilot_memory";
    private static final String SIGNING_KEY = "memory:{chat}:cookie-signing-key";
    private static final HexFormat HEX = HexFormat.of();
    private final SecureRandom random = new SecureRandom();
    private final StringRedisTemplate redis;
    private volatile byte[] secret;

    public MemoryIdentity(@Value("${memory.cookie-secret:}") String configuredSecret, StringRedisTemplate redis) {
        this.redis = redis;
        secret = configuredSecret.isBlank() ? null : configuredSecret.getBytes(StandardCharsets.UTF_8);
    }

    public String resolve(HttpServletRequest request, HttpServletResponse response) {
        if (request.getUserPrincipal() != null) {
            return digest("account:" + request.getUserPrincipal().getName());
        }
        byte[] signingKey = signingKey();
        if (signingKey == null) {
            // Keep the browser's existing cookie intact during a Redis outage.
            return null;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (COOKIE.equals(cookie.getName()) && valid(cookie.getValue(), signingKey)) {
                    return digest("anonymous:" + cookie.getValue().substring(0, 64));
                }
            }
        }
        String id = randomToken();
        ResponseCookie cookie = ResponseCookie.from(COOKIE, id + "." + HEX.formatHex(sign(id, signingKey)))
                .httpOnly(true)
                .secure(request.isSecure())
                .sameSite("Lax")
                .path("/")
                .maxAge(Duration.ofDays(365))
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return digest("anonymous:" + id);
    }

    private byte[] signingKey() {
        byte[] cached = secret;
        if (cached != null) {
            return cached;
        }
        try {
            var values = redis.opsForValue();
            String saved = values.get(SIGNING_KEY);
            if (saved == null) {
                String candidate = randomToken();
                saved = Boolean.TRUE.equals(values.setIfAbsent(SIGNING_KEY, candidate))
                        ? candidate : values.get(SIGNING_KEY);
            }
            if (saved != null && saved.matches("[0-9a-f]{64}")) {
                secret = HEX.parseHex(saved);
            }
            return secret;
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    private static boolean valid(String token, byte[] signingKey) {
        if (token == null || !token.matches("[0-9a-f]{64}\\.[0-9a-f]{64}")) {
            return false;
        }
        return MessageDigest.isEqual(sign(token.substring(0, 64), signingKey), HEX.parseHex(token.substring(65)));
    }

    private static byte[] sign(String id, byte[] signingKey) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            return mac.doFinal(id.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法签发记忆身份", exception);
        }
    }

    static String digest(String value) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法计算记忆标识", exception);
        }
    }
}
