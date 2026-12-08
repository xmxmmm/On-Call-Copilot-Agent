package org.example.memory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.milvus.client.MilvusClient;
import io.milvus.client.MilvusServiceClient;
import io.milvus.common.clientenum.ConsistencyLevelEnum;
import io.milvus.grpc.DataType;
import io.milvus.param.IndexType;
import io.milvus.param.MetricType;
import io.milvus.param.R;
import io.milvus.param.collection.CollectionSchemaParam;
import io.milvus.param.collection.CreateCollectionParam;
import io.milvus.param.collection.FieldType;
import io.milvus.param.collection.HasCollectionParam;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.dml.DeleteParam;
import io.milvus.param.dml.QueryParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.param.dml.UpsertParam;
import io.milvus.param.index.CreateIndexParam;
import io.milvus.response.QueryResultsWrapper;
import io.milvus.response.QueryResultsWrapper.RowRecord;
import io.milvus.response.SearchResultsWrapper;
import org.example.constant.MilvusConstants;
import org.example.memory.ConversationMemory.ArchiveContent;
import org.example.memory.ConversationMemory.Pending;
import org.example.memory.ConversationMemory.Preference;
import org.example.memory.ConversationMemory.RecalledMemory;
import org.example.memory.ConversationMemory.Turn;
import org.example.service.VectorEmbeddingService;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Repository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Repository
public class MilvusMemoryStore {
    private static final String COLLECTION = "user_memory";
    private static final String SUMMARY = "SESSION_SUMMARY";
    private static final String PREFERENCE = "PREFERENCE";
    private static final Set<String> PREFERENCE_KEYS = Set.of(
            "reply_language", "answer_format", "detail_level", "timezone", "units", "preferred_tools", "technology_stack");
    private static final List<String> CONTEXT_FIELDS = List.of("id", "kind", "content");
    private static final int TOP_K = 5;
    private static final float MIN_SIMILARITY = 0.35f;

    private final MilvusServiceClient milvus;
    private final VectorEmbeddingService embeddings;
    private volatile boolean ready;

    public MilvusMemoryStore(@Lazy MilvusServiceClient milvus, VectorEmbeddingService embeddings) {
        this.milvus = milvus;
        this.embeddings = embeddings;
    }

    List<RecalledMemory> recall(String owner, long epoch, String fingerprint, String question) {
        if (!ensureCollection(false)) {
            return List.of();
        }
        String scope = scope(owner, epoch);
        var memories = new LinkedHashMap<String, RecalledMemory>();
        // Presentation preferences apply even when the question is semantically unrelated.
        String preferences = scope + " and kind == \"PREFERENCE\" and preference_key in "
                + "[\"reply_language\", \"answer_format\", \"detail_level\", \"timezone\", \"units\"]";
        for (RowRecord row : query(preferences, CONTEXT_FIELDS, 5)) {
            memories.put(row.get("id").toString(),
                    new RecalledMemory(row.get("kind").toString(), row.get("content").toString()));
        }

        try {
            List<Float> vector = embeddings.generateQueryVector(question);
            String expression = scope + " and (kind == \"PREFERENCE\" or session_key != " + quoted(fingerprint) + ")";
            var response = readClient().search(SearchParam.newBuilder()
                    .withCollectionName(COLLECTION)
                    .withConsistencyLevel(ConsistencyLevelEnum.STRONG)
                    .withMetricType(MetricType.COSINE)
                    .withVectorFieldName("vector")
                    .withTopK(TOP_K)
                    .withVectors(List.of(vector))
                    .withExpr(expression)
                    .withOutFields(CONTEXT_FIELDS)
                    .build());
            var results = new SearchResultsWrapper(checked(response).getResults());
            for (var hit : results.getIDScore(0)) {
                if (hit.getScore() >= MIN_SIMILARITY) {
                    Map<String, Object> fields = hit.getFieldValues();
                    memories.putIfAbsent(hit.getStrID(),
                            new RecalledMemory(fields.get("kind").toString(), fields.get("content").toString()));
                }
            }
        } catch (RuntimeException exception) {
            if (memories.isEmpty()) {
                throw exception;
            }
        }
        return List.copyOf(memories.values());
    }

    void store(Pending pending, List<Turn> batch, ArchiveContent archive, Runnable renewLease) {
        renewLease.run();
        ensureCollection(true);
        Turn first = batch.get(0);
        Turn last = batch.get(batch.size() - 1);
        String id = MemoryIdentity.digest(scope(pending.owner(), pending.epoch()) + ":" + pending.generation()
                + ":" + first.sequence() + ":" + last.sequence());
        upsert(pending, id, SUMMARY, "", archive.summary(), last.completedAt(), renewLease);

        if (archive.preferences() == null) {
            return;
        }
        for (Preference preference : archive.preferences()) {
            if (preference == null || preference.key() == null || !PREFERENCE_KEYS.contains(preference.key())
                    || preference.value() == null || preference.value().isBlank() || preference.value().length() > 240
                    || preference.evidence() == null || preference.evidence().isBlank()) {
                continue;
            }
            batch.stream().filter(turn -> turn.sequence() == preference.turn()
                            && turn.question().contains(preference.evidence()))
                    .findFirst().ifPresent(turn -> storePreference(pending, preference, turn, renewLease));
        }
    }

    private void storePreference(Pending pending, Preference preference, Turn turn, Runnable renewLease) {
        String id = MemoryIdentity.digest(scope(pending.owner(), pending.epoch()) + ":" + preference.key());
        renewLease.run();
        var current = query("id == " + quoted(id), List.of("observed_at"), 1);
        if (!current.isEmpty() && ((Number) current.get(0).get("observed_at")).longValue() >= turn.completedAt()) {
            return;
        }
        upsert(pending, id, PREFERENCE, preference.key(), preference.key() + " = " + preference.value(),
                turn.completedAt(), renewLease);
    }

    private void upsert(Pending pending, String id, String kind, String preferenceKey, String text, long observedAt,
                        Runnable renewLease) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("长期记忆内容为空");
        }
        String content = text.length() > 1800 ? text.substring(0, 1800) : text;
        var vector = new JsonArray();
        embeddings.generateEmbedding(content).forEach(vector::add);
        if (vector.size() != MilvusConstants.VECTOR_DIM) {
            throw new IllegalStateException("长期记忆向量维度与 Milvus 集合不一致");
        }
        var row = new JsonObject();
        row.addProperty("id", id);
        row.addProperty("owner_id", pending.owner());
        row.addProperty("epoch", pending.epoch());
        row.addProperty("session_key", pending.fingerprint());
        row.addProperty("kind", kind);
        row.addProperty("preference_key", preferenceKey);
        row.addProperty("content", content);
        row.addProperty("observed_at", observedAt);
        row.add("vector", vector);
        renewLease.run();
        checked(writeClient().upsert(UpsertParam.newBuilder().withCollectionName(COLLECTION)
                .withRows(List.of(row)).build()));
    }

    void deleteBefore(String owner, long epoch) {
        if (!ensureCollection(false)) {
            return;
        }
        checked(writeClient().delete(DeleteParam.newBuilder()
                .withCollectionName(COLLECTION)
                .withExpr("owner_id == " + quoted(owner) + " and epoch < " + epoch).build()));
    }

    private List<RowRecord> query(String expression, List<String> fields, int limit) {
        var response = readClient().query(QueryParam.newBuilder()
                .withCollectionName(COLLECTION)
                .withConsistencyLevel(ConsistencyLevelEnum.STRONG)
                .withExpr(expression)
                .withOutFields(fields)
                .withLimit((long) limit)
                .build());
        return new QueryResultsWrapper(checked(response)).getRowRecords();
    }

    private boolean ensureCollection(boolean create) {
        return ready || initializeCollection(create);
    }

    private synchronized boolean initializeCollection(boolean create) {
        if (ready) {
            return true;
        }
        if (!checked(readClient().hasCollection(HasCollectionParam.newBuilder()
                .withCollectionName(COLLECTION).build()))) {
            if (!create) {
                return false;
            }
            var schema = CollectionSchemaParam.newBuilder()
                    .addFieldType(FieldType.newBuilder().withName("id").withDataType(DataType.VarChar)
                            .withMaxLength(64).withPrimaryKey(true).build())
                    .addFieldType(textField("owner_id", 64))
                    .addFieldType(numberField("epoch"))
                    .addFieldType(textField("session_key", 64))
                    .addFieldType(textField("kind", 24))
                    .addFieldType(textField("preference_key", 32))
                    .addFieldType(textField("content", MilvusConstants.CONTENT_MAX_LENGTH))
                    .addFieldType(numberField("observed_at"))
                    .addFieldType(FieldType.newBuilder().withName("vector").withDataType(DataType.FloatVector)
                            .withDimension(MilvusConstants.VECTOR_DIM).build())
                    .build();
            checked(writeClient().createCollection(CreateCollectionParam.newBuilder()
                    .withCollectionName(COLLECTION).withSchema(schema).build()));
        }
        if (create) {
            checked(writeClient().createIndex(CreateIndexParam.newBuilder().withCollectionName(COLLECTION)
                    .withFieldName("vector").withIndexName("memory_vector_index")
                    .withIndexType(IndexType.FLAT).withMetricType(MetricType.COSINE).withSyncMode(true).build()));
        }
        MilvusClient client = create ? writeClient() : readClient();
        checked(client.loadCollection(LoadCollectionParam.newBuilder()
                .withCollectionName(COLLECTION).withSyncLoad(true).build()));
        ready = true;
        return true;
    }

    private MilvusClient readClient() {
        return milvus.withTimeout(1200, TimeUnit.MILLISECONDS);
    }

    private MilvusClient writeClient() {
        return milvus.withTimeout(15, TimeUnit.SECONDS);
    }

    private static FieldType textField(String name, int length) {
        return FieldType.newBuilder().withName(name).withDataType(DataType.VarChar).withMaxLength(length).build();
    }

    private static FieldType numberField(String name) {
        return FieldType.newBuilder().withName(name).withDataType(DataType.Int64).build();
    }

    static String scope(String owner, long epoch) {
        return "owner_id == " + quoted(owner) + " and epoch == " + epoch;
    }

    static String quoted(String value) {
        if (!value.matches("[a-zA-Z0-9_-]+")) {
            throw new IllegalArgumentException("记忆查询标识无效");
        }
        return "\"" + value + "\"";
    }

    private static <T> T checked(R<T> result) {
        if (result.getStatus() != 0) {
            throw new IllegalStateException("Milvus 长期记忆操作失败：" + result.getMessage());
        }
        return result.getData();
    }
}
