package org.example.service.parser;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

/**
 * PDF 文件处理器，使用 Apache PDFBox 3.x 逐页提取文本。
 *
 * 分片策略：
 *   每页文本之间插入 \n\n 作为段落分隔符。
 *   后续 DocumentChunkService 的 splitByParagraphs() 会把每页当作一个段落单元，
 *   若单页超过 800 字则继续按字数切割，相邻分片保留 100 字重叠。
 *
 * 注意：PDFBox 对扫描版 PDF（纯图片）无法提取文字，此类文件会返回空字符串。
 */
@Component
public class PdfParser implements DocumentParser {

    private static final Logger logger = LoggerFactory.getLogger(PdfParser.class);

    @Override
    public String extractText(Path filePath) throws Exception {
        try (PDDocument document = Loader.loadPDF(filePath.toFile())) {
            int pageCount = document.getNumberOfPages();
            logger.info("[PdfParser] 开始解析 PDF: {}, 共 {} 页", filePath.getFileName(), pageCount);

            PDFTextStripper stripper = new PDFTextStripper();
            StringBuilder sb = new StringBuilder();

            // 逐页提取，页间插入 \n\n 作为段落边界
            for (int page = 1; page <= pageCount; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String pageText = stripper.getText(document).trim();
                if (!pageText.isEmpty()) {
                    sb.append(pageText).append("\n\n");
                }
            }

            String result = sb.toString().trim();
            logger.info("[PdfParser] PDF 解析完成: {}, 提取字符数: {}", filePath.getFileName(), result.length());
            return result;
        }
    }

    @Override
    public List<String> supportedExtensions() {
        return List.of("pdf");
    }
}
