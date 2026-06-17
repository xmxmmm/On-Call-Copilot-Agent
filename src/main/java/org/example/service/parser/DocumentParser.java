package org.example.service.parser;

import java.nio.file.Path;
import java.util.List;

/**
 * 文件类型处理器接口。
 * 每种文件格式实现一个处理器，负责从文件中提取纯文本内容。
 * 提取出的文本统一交给 DocumentChunkService 进行分片。
 */
public interface DocumentParser {

    /**
     * 从文件中提取纯文本内容。
     *
     * @param filePath 文件路径
     * @return 提取出的纯文本，段落之间用 \n\n 分隔
     * @throws Exception 文件读取或解析失败时抛出
     */
    String extractText(Path filePath) throws Exception;

    /**
     * 该处理器支持的文件扩展名列表（小写，不含点，如 "pdf"、"docx"）。
     */
    List<String> supportedExtensions();
}
