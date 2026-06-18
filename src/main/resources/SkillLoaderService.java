package org.example.service;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Skill 加载服务
 * 负责加载 .qoder/skills/ 目录下的技能文件（SKILL.md），
 * 解析 YAML frontmatter 和 Markdown 内容，供 Agent 调用时动态注入提示词。
 *
 * 技能文件格式：
 * ---
 * name: skill-name
 * description: skill description
 * ---
 * # Skill Content (Markdown)
 */
@Service
public class SkillLoaderService {

    private static final Logger logger = LoggerFactory.getLogger(SkillLoaderService.class);

    /** 技能文件存储目录（相对于项目根目录） */
    @Value("${skill.base-dir:.qoder/skills}")
    private String skillBaseDir;

    /** 技能文件名 */
    private static final String SKILL_FILE_NAME = "SKILL.md";

    /** 已加载的技能缓存: skillName -> skillContent */
    private final Map<String, SkillInfo> skillCache = new ConcurrentHashMap<>();

    @PostConstruct
    public void init() {
        try {
            loadAllSkills();
        } catch (Exception e) {
            logger.warn("Skill 加载初始化失败，将使用默认提示词: {}", e.getMessage());
        }
    }

    /**
     * 加载所有技能文件
     */
    public void loadAllSkills() {
        try {
            Path skillsDir = Paths.get(skillBaseDir);
            if (!Files.exists(skillsDir) || !Files.isDirectory(skillsDir)) {
                logger.warn("Skill 目录不存在: {}", skillsDir.toAbsolutePath());
                return;
            }

            Files.list(skillsDir)
                    .filter(Files::isDirectory)
                    .forEach(skillDir -> {
                        Path skillFile = skillDir.resolve(SKILL_FILE_NAME);
                        if (Files.exists(skillFile) && Files.isRegularFile(skillFile)) {
                            try {
                                SkillInfo skillInfo = parseSkillFile(skillFile);
                                skillCache.put(skillInfo.getName(), skillInfo);
                                logger.info("✅ 已加载 Skill: {} (来自 {})", skillInfo.getName(), skillDir.getFileName());
                            } catch (Exception e) {
                                logger.warn("解析 Skill 文件失败: {} - {}", skillFile, e.getMessage());
                            }
                        }
                    });

            logger.info("Skill 加载完成，共加载 {} 个技能", skillCache.size());
        } catch (IOException e) {
            logger.error("遍历 Skill 目录失败", e);
        }
    }

    /**
     * 解析单个技能文件
     */
    private SkillInfo parseSkillFile(Path skillFile) throws IOException {
        String content = Files.readString(skillFile);
        SkillInfo skillInfo = new SkillInfo();

        // 解析 YAML frontmatter（--- 包裹的部分）
        if (content.startsWith("---")) {
            int endIndex = content.indexOf("---", 3);
            if (endIndex > 0) {
                String frontmatter = content.substring(3, endIndex).trim();
                // 简单解析 YAML key-value
                for (String line : frontmatter.split("\n")) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    int colonIndex = line.indexOf(':');
                    if (colonIndex > 0) {
                        String key = line.substring(0, colonIndex).trim();
                        String value = line.substring(colonIndex + 1).trim();
                        switch (key) {
                            case "name" -> skillInfo.setName(value);
                            case "description" -> skillInfo.setDescription(value);
                        }
                    }
                }
                skillInfo.setBodyContent(content.substring(endIndex + 3).trim());
            }
        } else {
            // 没有 frontmatter，整个文件作为内容
            String dirName = skillFile.getParent().getFileName().toString();
            skillInfo.setName(dirName);
            skillInfo.setBodyContent(content);
        }

        return skillInfo;
    }

    /**
     * 获取指定技能的完整内容（作为 Agent 提示词的一部分）
     *
     * @param skillName 技能名称
     * @return 技能内容，如果未找到返回 null
     */
    public String getSkillContent(String skillName) {
        SkillInfo skillInfo = skillCache.get(skillName);
        if (skillInfo != null) {
            return skillInfo.getBodyContent();
        }
        logger.warn("Skill 未找到: {}", skillName);
        return null;
    }

    /**
     * 获取所有已加载技能的汇总内容
     *
     * @return 所有技能内容的汇总字符串
     */
    public String getAllSkillsContent() {
        if (skillCache.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("## 已加载的 Skills\n\n");
        for (SkillInfo skill : skillCache.values()) {
            sb.append("### Skill: ").append(skill.getName()).append("\n");
            if (skill.getDescription() != null) {
                sb.append("描述: ").append(skill.getDescription()).append("\n\n");
            }
            sb.append(skill.getBodyContent()).append("\n\n---\n\n");
        }
        return sb.toString();
    }

    /**
     * 检查某个技能是否已加载
     */
    public boolean isSkillLoaded(String skillName) {
        return skillCache.containsKey(skillName);
    }

    // ==================== 内部类 ====================

    /**
     * 技能信息
     */
    public static class SkillInfo {
        private String name;
        private String description;
        private String bodyContent;   // Markdown 正文内容

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public String getDescription() {
            return description;
        }

        public void setDescription(String description) {
            this.description = description;
        }

        public String getBodyContent() {
            return bodyContent;
        }

        public void setBodyContent(String bodyContent) {
            this.bodyContent = bodyContent;
        }
    }
}
