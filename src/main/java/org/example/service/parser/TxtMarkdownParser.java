package org.example.service.parser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * txt / md 文件处理器。
 *
 * 分片策略：
 *   - txt：按段落（\n\n）累积，超 800 字切割，100 字重叠
 *   - md ：先按 # 标题分章节，章节内再按段落 + 字数切割
 * 两种格式均为纯文本，直接读取后交给 DocumentChunkService 处理。
 */
@Component
public class TxtMarkdownParser implements DocumentParser {

    private static final Logger logger = LoggerFactory.getLogger(TxtMarkdownParser.class);

    @Override
    public String extractText(Path filePath) throws Exception {
        String content = Files.readString(filePath);
        logger.info("[TxtMarkdownParser] 读取文件: {}, 字符数: {}", filePath.getFileName(), content.length());
        return content;
    }

    @Override
    public List<String> supportedExtensions() {
        return List.of("txt", "md");
    }
}
