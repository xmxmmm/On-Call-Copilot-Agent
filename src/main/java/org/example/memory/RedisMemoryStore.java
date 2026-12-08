package org.example.memory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.memory.ConversationMemory.Pending;
import org.example.memory.ConversationMemory.Session;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Repository
public class RedisMemoryStore {
    private static final String PREFIX = "memory:{chat}:";
    private static final String DUE = PREFIX + "due";
    private static final String DELETIONS = PREFIX + "deletions";
    private static final String LEASE = PREFIX + "worker";
    private static final Duration SESSION_TTL = Duration.ofHours(24);
    private static final Duration WORKER_TTL = Duration.ofMinutes(5);

    private static final DefaultRedisScript<Long> APPEND = script("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            if (redis.call('GET', KEYS[2]) or '') ~= ARGV[2] then return 0 end
            if (redis.call('GET', KEYS[4]) or '0') ~= ARGV[7] then return 0 end
            redis.call('SET', KEYS[1], ARGV[3], 'EX', ARGV[4])
            redis.call('SET', KEYS[2], ARGV[5])
            redis.call('ZADD', KEYS[3], ARGV[6], KEYS[2])
            return 1
            """);
    private static final DefaultRedisScript<Long> ADVANCE = script("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            if ARGV[2] == '' then
                redis.call('DEL', KEYS[1])
                redis.call('ZREM', KEYS[2], KEYS[1])
            else
                redis.call('SET', KEYS[1], ARGV[2])
                redis.call('ZADD', KEYS[2], ARGV[3], KEYS[1])
            end
            return 1
            """);
    private static final DefaultRedisScript<Long> SAVE_SESSION = script("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            if ARGV[3] == '' then
                redis.call('SET', KEYS[1], ARGV[2], 'KEEPTTL')
            else
                redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
            end
            return 1
            """);
    private static final DefaultRedisScript<Long> RENEW = script("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """);
    private static final DefaultRedisScript<Long> RELEASE = script("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """);
    private static final DefaultRedisScript<Long> REMOVE_ORPHAN = script("""
            if redis.call('EXISTS', KEYS[1]) == 0 then return redis.call('ZREM', KEYS[2], KEYS[1]) end
            return 0
            """);
    private static final DefaultRedisScript<Long> FORGET = script("""
            local epoch = redis.call('INCR', KEYS[1])
            redis.call('ZADD', KEYS[2], ARGV[2], ARGV[1])
            return epoch
            """);
    private static final DefaultRedisScript<Long> UPDATE_DELETION = script("""
            if redis.call('GET', KEYS[1]) ~= ARGV[2] then return 0 end
            if ARGV[3] == '' then return redis.call('ZREM', KEYS[2], ARGV[1]) end
            return redis.call('ZADD', KEYS[2], ARGV[3], ARGV[1])
            """);

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public RedisMemoryStore(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper;
    }

    Session open(String key) {
        for (int attempt = 0; attempt < 3; attempt++) {
            Session existing = decode(redis.opsForValue().getAndExpire(key, SESSION_TTL), Session.class);
            if (existing != null) {
                return existing;
            }
            var empty = new Session(UUID.randomUUID().toString(), 0, System.currentTimeMillis(), null, List.of());
            if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, encode(empty), SESSION_TTL))) {
                return empty;
            }
        }
        throw new IllegalStateException("会话正在更新");
    }

    Session read(String key) {
        return decode(redis.opsForValue().get(key), Session.class);
    }

    boolean clear(String key) {
        return Boolean.TRUE.equals(redis.delete(key));
    }

    boolean saveSession(String key, Session previous, Session next) {
        return succeeded(redis.execute(SAVE_SESSION, List.of(key), encode(previous), encode(next),
                String.valueOf(SESSION_TTL.toSeconds())));
    }

    boolean saveCompactedSession(String key, Session previous, Session next) {
        return succeeded(redis.execute(SAVE_SESSION, List.of(key), encode(previous), encode(next), ""));
    }

    boolean append(String key, Session previous, Session next, Pending previousPending, Pending nextPending,
                   long dueAt) {
        String pendingKey = archiveKey(nextPending.owner(), nextPending.generation(), nextPending.epoch());
        return succeeded(redis.execute(APPEND, List.of(key, pendingKey, DUE, epochKey(nextPending.owner())),
                encode(previous), encodeNullable(previousPending), encode(next), String.valueOf(SESSION_TTL.toSeconds()),
                encode(nextPending), String.valueOf(dueAt), String.valueOf(nextPending.epoch())));
    }

    Pending pending(String key) {
        return decode(redis.opsForValue().get(key), Pending.class);
    }

    Set<String> due(long now, long limit) {
        Set<String> keys = redis.opsForZSet().rangeByScore(DUE, 0, now, 0, limit);
        return keys == null ? Set.of() : keys;
    }

    boolean advance(String key, Pending previous, Pending next, long dueAt) {
        return succeeded(redis.execute(ADVANCE, List.of(key, DUE), encode(previous), encodeNullable(next),
                String.valueOf(dueAt)));
    }

    void removeOrphan(String key) {
        redis.execute(REMOVE_ORPHAN, List.of(key, DUE));
    }

    long epoch(String owner) {
        String version = redis.opsForValue().get(epochKey(owner));
        return version == null ? 0 : Long.parseLong(version);
    }

    void forget(String owner, long now) {
        if (redis.execute(FORGET, List.of(epochKey(owner), DELETIONS), owner, String.valueOf(now)) == null) {
            throw new IllegalStateException("无法更新长期记忆版本");
        }
    }

    Set<String> dueDeletions(long now) {
        Set<String> owners = redis.opsForZSet().rangeByScore(DELETIONS, 0, now, 0, 1);
        return owners == null ? Set.of() : owners;
    }

    void updateDeletion(String owner, long epoch, Long retryAt) {
        redis.execute(UPDATE_DELETION, List.of(epochKey(owner), DELETIONS), owner, String.valueOf(epoch),
                retryAt == null ? "" : retryAt.toString());
    }

    String tryAcquireWorker() {
        String token = UUID.randomUUID().toString();
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LEASE, token, WORKER_TTL)) ? token : null;
    }

    void renewWorker(String token) {
        if (!succeeded(redis.execute(RENEW, List.of(LEASE), token, String.valueOf(WORKER_TTL.toMillis())))) {
            throw new IllegalStateException("记忆归档租约已过期");
        }
    }

    void releaseWorker(String token) {
        redis.execute(RELEASE, List.of(LEASE), token);
    }

    static String sessionKey(String owner, String sessionId) {
        return sessionKeyByFingerprint(owner, MemoryIdentity.digest(sessionId));
    }

    static String sessionKeyByFingerprint(String owner, String fingerprint) {
        return PREFIX + "session:" + owner + ":" + fingerprint;
    }

    static String archiveKey(String owner, String generation, long epoch) {
        return PREFIX + "archive:" + owner + ":" + generation + ":" + epoch;
    }

    private static String epochKey(String owner) {
        return PREFIX + "epoch:" + owner;
    }

    private String encodeNullable(Object value) {
        return value == null ? "" : encode(value);
    }

    private String encode(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法序列化会话记忆", exception);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return value == null ? null : mapper.readValue(value, type);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("无法读取会话记忆", exception);
        }
    }

    private static DefaultRedisScript<Long> script(String content) {
        return new DefaultRedisScript<>(content, Long.class);
    }

    private static boolean succeeded(Long result) {
        return Long.valueOf(1).equals(result);
    }
}
