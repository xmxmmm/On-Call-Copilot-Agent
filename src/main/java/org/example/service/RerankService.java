package org.example.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 文档重排服务：对向量召回结果按语义相关性重新打分排序。
 *
 * 调用 DashScope Text Rerank HTTP API（SDK 2.17.0 尚未内置该接口）。
 * 失败时静默降级，返回原始召回顺序，不影响 RAG 主流程。
 */
@Service
public class RerankService {

    private static final Logger logger = LoggerFactory.getLogger(RerankService.class);
    private static final String RERANK_URL = "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank";

    @Value("${dashscope.api.key}")
    private String apiKey;

    @Value("${rag.rerank.enabled:true}")
    private boolean enabled;

    @Value("${rag.rerank.model:gte-rerank}")
    private String rerankModel;

    @Value("${rag.rerank.top-n:3}")
    private int topN;

    private HttpClient httpClient;
    private ObjectMapper objectMapper;

    @PostConstruct
    public void init() {
        httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        objectMapper = new ObjectMapper();
        logger.info("RerankService 初始化完成，enabled={}, model={}, top-n={}", enabled, rerankModel, topN);
    }

    /**
     * 对召回文档按与 query 的语义相关性重排。
     *
     * @param docs  向量召回的原始结果列表
     * @param query 用户查询文本
     * @return 重排后的文档列表；若 rerank 未启用或调用失败，返回原列表
     */
    public List<VectorSearchService.SearchResult> rerank(
            List<VectorSearchService.SearchResult> docs, String query) {

        if (!enabled) {
            logger.debug("[Rerank] 已禁用，跳过重排");
            return docs;
        }
        if (docs == null || docs.size() <= 1) {
            return docs;
        }

        try {
            return callRerankApi(docs, query);
        } catch (Exception e) {
            // 静默降级：任何异常都不影响主流程
            logger.warn("[Rerank] 调用失败，降级使用原始召回顺序: {}", e.getMessage());
            return docs;
        }
    }

    private List<VectorSearchService.SearchResult> callRerankApi(
            List<VectorSearchService.SearchResult> docs, String query) throws Exception {

        // 构建请求体
        ObjectNode input = objectMapper.createObjectNode();
        input.put("query", query);
        ArrayNode documents = input.putArray("documents");
        for (VectorSearchService.SearchResult doc : docs) {
            documents.add(doc.getContent());
        }

        ObjectNode parameters = objectMapper.createObjectNode();
        parameters.put("top_n", Math.min(topN, docs.size()));
        parameters.put("return_documents", false);

        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", rerankModel);
        body.set("input", input);
        body.set("parameters", parameters);

        String requestBody = objectMapper.writeValueAsString(body);
        logger.debug("[Rerank] 请求体: {}", requestBody);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(RERANK_URL))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            logger.warn("[Rerank] API 返回非 200 状态码: {}, body: {}", response.statusCode(), response.body());
            return docs;
        }

        return parseRerankResponse(response.body(), docs);
    }

    private List<VectorSearchService.SearchResult> parseRerankResponse(
            String responseBody, List<VectorSearchService.SearchResult> originalDocs) throws Exception {

        JsonNode root = objectMapper.readTree(responseBody);
        JsonNode results = root.path("output").path("results");

        if (results.isMissingNode() || !results.isArray() || results.isEmpty()) {
            logger.warn("[Rerank] 响应中未找到 results 字段，降级使用原始顺序");
            return originalDocs;
        }

        // 按 relevance_score 降序收集重排结果
        List<ScoredDoc> scored = new ArrayList<>();
        for (JsonNode item : results) {
            int index = item.path("index").asInt(-1);
            double score = item.path("relevance_score").asDouble(0.0);
            if (index >= 0 && index < originalDocs.size()) {
                scored.add(new ScoredDoc(originalDocs.get(index), score));
            }
        }
        scored.sort(Comparator.comparingDouble(ScoredDoc::score).reversed());

        List<VectorSearchService.SearchResult> reranked = new ArrayList<>(scored.size());
        for (ScoredDoc sd : scored) {
            reranked.add(sd.doc());
        }

        logger.info("[Rerank] 重排完成，原始 {} 篇 → 重排后 {} 篇", originalDocs.size(), reranked.size());
        if (logger.isDebugEnabled()) {
            for (int i = 0; i < scored.size(); i++) {
                logger.debug("[Rerank] 第 {} 篇，score={:.4f}，内容前50字: {}",
                        i + 1, scored.get(i).score(),
                        scored.get(i).doc().getContent().substring(0, Math.min(50, scored.get(i).doc().getContent().length())));
            }
        }

        return reranked;
    }

    private record ScoredDoc(VectorSearchService.SearchResult doc, double score) {}
}
