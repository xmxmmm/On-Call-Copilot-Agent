package org.example.service.parser;

import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Word 文件处理器，使用 Apache POI 5.x 提取文本。
 * 支持 .docx（OOXML 格式）和 .doc（旧版二进制格式）。
 *
 * 分片策略：
 *   逐段落提取文本，段落之间插入 \n\n。
 *   DocumentChunkService 的 splitByParagraphs() 会按段落累积，
 *   超过 800 字时切割，相邻分片保留 100 字重叠。
 *   空段落（仅含空白字符）自动跳过，避免产生无意义分片。
 */
@Component
public class WordParser implements DocumentParser {

    private static final Logger logger = LoggerFactory.getLogger(WordParser.class);

    @Override
    public String extractText(Path filePath) throws Exception {
        String fileName = filePath.getFileName().toString().toLowerCase();
        if (fileName.endsWith(".docx")) {
            return extractDocx(filePath);
        } else {
            return extractDoc(filePath);
        }
    }

    /** 提取 .docx 文件文本（OOXML 格式，XWPFDocument） */
    private String extractDocx(Path filePath) throws Exception {
        try (InputStream is = Files.newInputStream(filePath);
             XWPFDocument document = new XWPFDocument(is)) {

            List<XWPFParagraph> paragraphs = document.getParagraphs();
            logger.info("[WordParser] 开始解析 .docx: {}, 共 {} 段落", filePath.getFileName(), paragraphs.size());

            StringBuilder sb = new StringBuilder();
            for (XWPFParagraph paragraph : paragraphs) {
                String text = paragraph.getText().trim();
                if (!text.isEmpty()) {
                    sb.append(text).append("\n\n");
                }
            }

            String result = sb.toString().trim();
            logger.info("[WordParser] .docx 解析完成: {}, 提取字符数: {}", filePath.getFileName(), result.length());
            return result;
        }
    }

    /** 提取 .doc 文件文本（旧版二进制格式，HWPFDocument） */
    private String extractDoc(Path filePath) throws Exception {
        try (InputStream is = Files.newInputStream(filePath);
             HWPFDocument document = new HWPFDocument(is);
             WordExtractor extractor = new WordExtractor(document)) {

            logger.info("[WordParser] 开始解析 .doc: {}", filePath.getFileName());

            // WordExtractor.getText() 返回全文，段落间已有 \n
            // 将单个 \n 替换为 \n\n，使 splitByParagraphs() 能正确识别段落边界
            String raw = extractor.getText();
            String result = raw.replaceAll("(?<!\n)\n(?!\n)", "\n\n").trim();

            logger.info("[WordParser] .doc 解析完成: {}, 提取字符数: {}", filePath.getFileName(), result.length());
            return result;
        }
    }

    @Override
    public List<String> supportedExtensions() {
        return List.of("doc", "docx");
    }
}
