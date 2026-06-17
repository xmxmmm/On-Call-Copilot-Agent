package org.example.service.parser;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 文件类型处理器工厂。
 * Spring 启动时自动收集所有 DocumentParser 实现，按扩展名建立路由表。
 * VectorIndexService 通过 getParser(extension) 获取对应处理器，无需 if-else 判断。
 */
@Component
public class DocumentParserFactory {

    private static final Logger logger = LoggerFactory.getLogger(DocumentParserFactory.class);

    @Autowired
    private List<DocumentParser> parsers;

    /** 扩展名 → 处理器 的路由表，启动时构建 */
    private final Map<String, DocumentParser> parserMap = new HashMap<>();

    @PostConstruct
    public void init() {
        for (DocumentParser parser : parsers) {
            for (String ext : parser.supportedExtensions()) {
                parserMap.put(ext.toLowerCase(), parser);
                logger.info("[ParserFactory] 注册处理器: {} -> {}", ext, parser.getClass().getSimpleName());
            }
        }
    }

    /**
     * 根据文件扩展名获取对应的处理器。
     *
     * @param extension 文件扩展名（小写，不含点，如 "pdf"）
     * @return 对应的 DocumentParser
     * @throws UnsupportedOperationException 不支持的文件类型
     */
    public DocumentParser getParser(String extension) {
        DocumentParser parser = parserMap.get(extension.toLowerCase());
        if (parser == null) {
            throw new UnsupportedOperationException("不支持的文件类型: " + extension);
        }
        return parser;
    }

    /**
     * 返回所有已注册的支持扩展名集合，供 VectorIndexService 过滤目录文件使用。
     */
    public Set<String> getSupportedExtensions() {
        return parserMap.keySet();
    }
}
