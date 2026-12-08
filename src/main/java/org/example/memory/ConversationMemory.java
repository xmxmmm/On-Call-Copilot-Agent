package org.example.memory;

import jakarta.annotation.PreDestroy;
import org.example.service.ChatService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Service
public class ConversationMemory {
    private static final Logger logger = LoggerFactory.getLogger(ConversationMemory.class);
    private static final int WINDOW = 10;
    private static final int BATCH = 4;
    private static final int UPDATE_ATTEMPTS = 16;
    private static final long RETRY_MILLIS = Duration.ofMinutes(1).toMillis();

    private final RedisMemoryStore redis;
    private final MilvusMemoryStore milvus;
    private final ChatService model;
    private final long idleArchiveMillis;
    private final ThreadPoolExecutor recallExecutor = new ThreadPoolExecutor(
            0, 8, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "user-memory-recall");
                thread.setDaemon(true);
                return thread;
            });

    public ConversationMemory(RedisMemoryStore redis, MilvusMemoryStore milvus, ChatService model,
                              @Value("${memory.archive-idle-ms:60000}") long idleArchiveMillis) {
        this.redis = redis;
        this.milvus = milvus;
        this.model = model;
        this.idleArchiveMillis = idleArchiveMillis;
    }

    public Context open(String owner, String sessionId, String question) {
        if (owner == null) {
            return new Context(null, null, null, null, 0, null, List.of(), List.of());
        }
        String id = sessionId == null || sessionId.isBlank() ? UUID.randomUUID().toString() : sessionId;
        String fingerprint = MemoryIdentity.digest(id);
        String key = RedisMemoryStore.sessionKeyByFingerprint(owner, fingerprint);
        Session session;
        long epoch;
        try {
            session = redis.open(key);
            epoch = redis.epoch(owner);
        } catch (RuntimeException exception) {
            logger.warn("短期记忆暂不可用：{}", exception.getClass().getSimpleName());
            return new Context(owner, key, fingerprint, null, 0, null, List.of(), List.of());
        }
        int firstRecent = Math.max(0, session.turns().size() - WINDOW);
        return new Context(owner, key, fingerprint, session.generation(), epoch, session.summary(),
                messages(session.turns().subList(firstRecent, session.turns().size())),
                recall(owner, epoch, fingerprint, question));
    }

    private List<RecalledMemory> recall(String owner, long epoch, String fingerprint, String question) {
        Future<List<RecalledMemory>> task;
        try {
            task = recallExecutor.submit(() -> milvus.recall(owner, epoch, fingerprint, question));
        } catch (RejectedExecutionException exception) {
            return List.of();
        }
        try {
            return task.get(1800, TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            task.cancel(true);
        } catch (Exception exception) {
            task.cancel(true);
            logger.debug("长期记忆召回降级：{}", exception.getClass().getSimpleName());
        }
        return List.of();
    }

    public void remember(Context context, String question, String answer) {
        if (context.generation() == null || answer == null || answer.isBlank()) {
            return;
        }
        long completedAt = System.currentTimeMillis();
        try {
            for (int attempt = 0; attempt < UPDATE_ATTEMPTS; attempt++) {
                Session current = redis.read(context.sessionKey());
                if (current == null || !context.generation().equals(current.generation())) {
                    return;
                }
                long epoch = redis.epoch(context.owner());
                var turn = new Turn(current.lastSequence() + 1, completedAt, question, answer);
                var recent = new ArrayList<>(current.turns());
                recent.add(turn);
                var next = new Session(current.generation(), turn.sequence(), current.createdAt(),
                        current.summary(), recent);
                boolean saved = epoch == context.epoch()
                        ? append(context, next, current, turn)
                        : redis.saveSession(context.sessionKey(), current, next);
                if (saved) {
                    return;
                }
            }
            logger.warn("并发更新过多，本轮记忆未能写入");
        } catch (RuntimeException exception) {
            logger.warn("本轮记忆未能写入：{}", exception.getClass().getSimpleName());
        }
    }

    private boolean append(Context context, Session next, Session current, Turn turn) {
        String key = RedisMemoryStore.archiveKey(context.owner(), context.generation(), context.epoch());
        Pending previous = redis.pending(key);
        List<Turn> turns = new ArrayList<>(previous == null ? List.of() : previous.turns());
        turns.add(turn);
        Pending nextPending = new Pending(context.owner(), context.fingerprint(), context.generation(),
                context.epoch(), turns, turn.completedAt() + idleArchiveMillis,
                previous == null ? null : previous.batch());
        long dueAt = next.turns().size() > WINDOW ? turn.completedAt() : nextPending.idleAt();
        return redis.append(context.sessionKey(), current, next, previous, nextPending, dueAt);
    }

    private void compactSession(Pending pending, String lease) {
        String key = RedisMemoryStore.sessionKeyByFingerprint(pending.owner(), pending.fingerprint());
        Session before = redis.read(key);
        if (before == null || !before.generation().equals(pending.generation()) || before.turns().size() <= WINDOW) {
            return;
        }
        List<Turn> oldest = before.turns().subList(0, BATCH);
        long through = oldest.get(oldest.size() - 1).sequence();
        String summary = model.generateSummary(messages(oldest), before.summary());
        if (summary == null || summary.isBlank()) {
            return;
        }
        redis.renewWorker(lease);
        for (int attempt = 0; attempt < UPDATE_ATTEMPTS; attempt++) {
            Session current = redis.read(key);
            if (current == null || !before.generation().equals(current.generation())
                    || !Objects.equals(before.summary(), current.summary())
                    || current.turns().isEmpty() || current.turns().get(0).sequence() > through) {
                return;
            }
            List<Turn> recent = current.turns().stream().filter(turn -> turn.sequence() > through).toList();
            var compacted = new Session(current.generation(), current.lastSequence(), current.createdAt(), summary,
                    recent);
            if (redis.saveCompactedSession(key, current, compacted)) {
                return;
            }
        }
    }

    public boolean clearSession(String owner, String sessionId) {
        Objects.requireNonNull(owner, "用户身份暂不可用");
        return redis.clear(RedisMemoryStore.sessionKey(owner, sessionId));
    }

    public SessionStatus sessionStatus(String owner, String sessionId) {
        Objects.requireNonNull(owner, "用户身份暂不可用");
        Session session = redis.read(RedisMemoryStore.sessionKey(owner, sessionId));
        return session == null ? null : new SessionStatus(session.createdAt(), session.turns().size());
    }

    public void forget(String owner) {
        Objects.requireNonNull(owner, "用户身份暂不可用");
        redis.forget(owner, System.currentTimeMillis());
    }

    @Scheduled(fixedDelayString = "${memory.archive-poll-ms:5000}")
    public void archiveDue() {
        try {
            long now = System.currentTimeMillis();
            if (redis.due(now, 1).isEmpty() && redis.dueDeletions(now).isEmpty()) {
                return;
            }
            String lease = redis.tryAcquireWorker();
            if (lease == null) {
                return;
            }
            try {
                for (String owner : redis.dueDeletions(now)) {
                    deleteArchivedMemories(owner, lease);
                }
                // Re-read after acquiring the lease in case another instance handled the job.
                for (String key : redis.due(now, 1)) {
                    archive(key, lease);
                }
            } finally {
                redis.releaseWorker(lease);
            }
        } catch (RuntimeException exception) {
            logger.debug("记忆归档暂不可用：{}", exception.getClass().getSimpleName());
        }
    }

    private void deleteArchivedMemories(String owner, String lease) {
        long epoch = redis.epoch(owner);
        try {
            redis.renewWorker(lease);
            milvus.deleteBefore(owner, epoch);
            redis.updateDeletion(owner, epoch, null);
        } catch (RuntimeException exception) {
            logger.warn("长期记忆删除失败，将重试：{}", exception.getClass().getSimpleName());
            redis.updateDeletion(owner, epoch, System.currentTimeMillis() + RETRY_MILLIS);
        }
    }

    private void archive(String key, String lease) {
        Pending pending = redis.pending(key);
        if (pending == null) {
            redis.removeOrphan(key);
            return;
        }
        if (redis.epoch(pending.owner()) != pending.epoch()) {
            redis.advance(key, pending, null, 0);
            return;
        }
        try {
            compactSession(pending, lease);
            if (pending.batch() == null) {
                int lastIndex = Math.min(BATCH, pending.turns().size()) - 1;
                var batch = new ArchiveBatch(pending.turns().get(lastIndex).sequence(), null);
                var pinned = pending.withBatch(batch);
                if (!redis.advance(key, pending, pinned, System.currentTimeMillis())) {
                    return;
                }
                pending = pinned;
            }
            long through = pending.batch().through();
            List<Turn> batch = pending.turns().stream().filter(turn -> turn.sequence() <= through).toList();
            ArchiveContent content = pending.batch().content();
            if (content == null) {
                content = model.generateArchiveMemory(batch);
                verifyArchiveLease(pending, lease);
                if (!saveArchiveContent(key, through, content)) {
                    return;
                }
            }
            Pending job = pending;
            milvus.store(job, batch, content, () -> verifyArchiveLease(job, lease));
            redis.renewWorker(lease);
            finishArchive(key, through);
        } catch (RuntimeException exception) {
            logger.warn("记忆归档失败，将重试：{}", exception.getClass().getSimpleName());
            Pending latest = redis.pending(key);
            if (latest != null) {
                redis.advance(key, latest, latest, System.currentTimeMillis() + RETRY_MILLIS);
            }
        }
    }

    private void verifyArchiveLease(Pending pending, String lease) {
        redis.renewWorker(lease);
        if (redis.epoch(pending.owner()) != pending.epoch()) {
            throw new IllegalStateException("归档中的长期记忆已被请求删除");
        }
    }

    private boolean saveArchiveContent(String key, long through, ArchiveContent content) {
        for (int attempt = 0; attempt < UPDATE_ATTEMPTS; attempt++) {
            Pending pending = redis.pending(key);
            if (pending == null || pending.batch() == null || pending.batch().through() != through) {
                return false;
            }
            if (redis.advance(key, pending, pending.withBatch(new ArchiveBatch(through, content)),
                    System.currentTimeMillis())) {
                return true;
            }
        }
        return false;
    }

    private void finishArchive(String key, long archivedThrough) {
        for (int attempt = 0; attempt < UPDATE_ATTEMPTS; attempt++) {
            Pending pending = redis.pending(key);
            if (pending == null) {
                return;
            }
            List<Turn> remaining = pending.turns().stream()
                    .filter(turn -> turn.sequence() > archivedThrough).toList();
            Pending next = remaining.isEmpty() ? null : new Pending(pending.owner(), pending.fingerprint(),
                    pending.generation(), pending.epoch(), remaining, pending.idleAt(), null);
            long dueAt = remaining.size() >= BATCH ? System.currentTimeMillis() : pending.idleAt();
            if (redis.advance(key, pending, next, dueAt)) {
                return;
            }
        }
    }

    private static List<Map<String, String>> messages(List<Turn> turns) {
        var messages = new ArrayList<Map<String, String>>(turns.size() * 2);
        for (Turn turn : turns) {
            messages.add(Map.of("role", "user", "content", turn.question()));
            messages.add(Map.of("role", "assistant", "content", turn.answer()));
        }
        return messages;
    }

    @PreDestroy
    void shutdown() {
        recallExecutor.shutdownNow();
    }

    public record Context(String owner, String sessionKey, String fingerprint, String generation, long epoch,
                          String summary, List<Map<String, String>> history, List<RecalledMemory> recalled) { }

    public record Turn(long sequence, long completedAt, String question, String answer) { }

    public record SessionStatus(long createdAt, int messagePairCount) { }

    record Session(String generation, long lastSequence, long createdAt, String summary, List<Turn> turns) { }

    record Pending(String owner, String fingerprint, String generation, long epoch, List<Turn> turns, long idleAt,
                   ArchiveBatch batch) {
        Pending withBatch(ArchiveBatch next) {
            return new Pending(owner, fingerprint, generation, epoch, turns, idleAt, next);
        }
    }

    record ArchiveBatch(long through, ArchiveContent content) { }

    public record RecalledMemory(String type, String content) { }

    public record ArchiveContent(String summary, List<Preference> preferences) { }

    public record Preference(String key, String value, long turn, String evidence) { }
}
