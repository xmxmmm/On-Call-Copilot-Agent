# On-Call  Copilot Agent

> 基于 SpringAIAlibaba  Agent 的智能问答与运维系统

## 📖 项目简介

企业级智能业务代理系统，包含两大核心模块：

### 1. RAG 智能问答
集成 Milvus 向量数据库和阿里云 DashScope，支持 PDF/Word/TXT/Markdown 多格式文档自动解析与向量化，提供基于检索增强生成的智能问答能力，支持多轮对话、SSE 流式输出和语义重排序（Rerank）。

### 2. AIOps 智能运维
基于 AI Agent 的自动化运维系统，采用 Planner-Executor-Replanner 多 Agent 协作架构，支持 Skills 技能机制动态加载 SOP 排查流程，实现告警分析、Prometheus 指标查询、腾讯云 CLS 日志检索、智能诊断和报告生成。

## 🚀 核心特性

- ✅ **RAG 问答**: 向量检索 + 多轮对话 + SSE 流式输出
- ✅ **AIOps 运维**: Planner-Executor-Replanner 多 Agent 协作 + 自动诊断报告
- ✅ **Skills 技能机制**: 动态加载 SOP 排查流程，灵活调整策略
- ✅ **多格式文档解析**: 支持 PDF、Word、TXT、Markdown 自动向量化入库
- ✅ **Agent 工具集**: 文档检索、Prometheus 告警、CLS 日志、日期时间
- ✅ **会话管理**: 滑动窗口上下文 + Redis 持久化 + 自动压缩+ Milvus 存长期记忆
- ✅ **Web 界面**: 内置前端测试页面 + RESTful API


## 🛠️ 技术栈

| 技术 | 版本 | 说明 |
|------|------|------|
| Java | 17 | 开发语言 |
| Spring Boot | 3.2.0 | 应用框架 |
| Spring AI Alibaba | 1.1.0.0-RC2 | AI Agent 框架（DashScope + MCP） |
| DashScope SDK | 2.17.0 | 阿里云 AI 服务（Chat / Embedding / Rerank） |
| Milvus SDK | 2.6.10 | 向量数据库客户端 |
| Redis | — | 会话持久化 |
| PDFBox | 3.0.3 | PDF 文档解析 |
| Apache POI | 5.3.0 | Word 文档解析 |
| Docker Compose | — | Milvus + etcd + MinIO + Attu 编排 |

## 📦 核心模块

```
On-Call  Copilot Agent/
├── src/main/java/org/example/
│   ├── Main.java                         # 启动类
│   ├── controller/                       # 接口控制器
│   │   ├── ChatController.java           # 对话 & AIOps 接口 ⭐
│   │   ├── FileUploadController.java     # 文件上传 & 向量化
│   │   └── MilvusCheckController.java    # Milvus 健康检查
│   ├── service/                          # 业务服务层
│   │   ├── ChatService.java              # 对话服务（ReactAgent 编排）⭐
│   │   ├── AiOpsService.java             # AIOps 多 Agent 运维服务 ⭐
│   │   ├── RagService.java               # RAG 检索增强生成
│   │   ├── RerankService.java            # 语义重排序服务
│   │   ├── SkillLoaderService.java       # Skills 技能加载服务
│   │   ├── VectorEmbeddingService.java   # 文本 → 向量（DashScope）
│   │   ├── VectorIndexService.java       # 向量索引（分片 + 入库）
│   │   ├── VectorSearchService.java      # Milvus 相似度搜索
│   │   ├── DocumentChunkService.java     # 文档分片服务
│   │   └── parser/                       # 多格式文档解析器
│   │       ├── DocumentParser.java       # 解析器接口
│   │       ├── DocumentParserFactory.java # 解析器工厂（自动注册）
│   │       ├── PdfParser.java            # PDF 解析（PDFBox）
│   │       ├── TxtMarkdownParser.java     # TXT / Markdown 解析
│   │       └── WordParser.java           # Word 解析（POI）
│   ├── agent/tool/                       # Agent 工具集
│   │   ├── DateTimeTools.java            # 日期时间查询
│   │   ├── InternalDocsTools.java        # 内部知识库 RAG 检索
│   │   ├── QueryMetricsTools.java        # Prometheus 告警查询
│   │   └── QueryLogsTools.java           # 腾讯云 CLS 日志查询
│   ├── config/                           # Spring 配置
│   │   ├── DashScopeConfig.java          # DashScope API 配置
│   │   ├── MilvusConfig.java             # Milvus 客户端配置
│   │   ├── MilvusProperties.java         # Milvus 连接属性
│   │   ├── FileUploadConfig.java         # 文件上传配置
│   │   ├── DocumentChunkConfig.java      # 文档分片参数
│   │   ├── WebConfig.java                # Web 跨域配置
│   │   └── WebMvcConfig.java             # MVC 静态资源配置
│   ├── client/                           # 外部客户端
│   │   └── MilvusClientFactory.java      # Milvus 客户端工厂
│   ├── constant/                         # 常量定义
│   │   └── MilvusConstants.java          # Collection / 索引参数
│   ├── dto/                              # 数据传输对象
│   │   ├── AIOpsRequest.java             # AIOps 请求体
│   │   ├── DocumentChunk.java            # 文档分片结构
│   │   └── FileUploadRes.java            # 文件上传响应
│   └── tool/                             # 运维工具
│       └── DropCollection.java           # 删除 Milvus 集合
├── src/main/resources/
│   ├── static/                           # Web 前端
│   │   ├── index.html                    # 主页面
│   │   ├── app.js                        # 前端交互逻辑
│   │   └── styles.css                    # 样式表
│   └── application.yml                   # 应用配置
├── aiops-docs/                           # 运维知识文档库
├── vector-database.yml                   # Docker Compose（Milvus + etcd + MinIO + Attu）
├── Makefile                              # 一键构建 & 部署
├── pom.xml                               # Maven 依赖管理
└── CLAUDE.md                             # AI 辅助开发指南
```


## 📡 核心接口

### 1. 智能问答接口

**流式对话（推荐）**
```bash
POST /api/chat_stream
Content-Type: application/json

{
  "Id": "session-123",
  "Question": "什么是向量数据库？"
}
```
支持 SSE 流式输出、自动工具调用、多轮对话。

**普通对话**
```bash
POST /api/chat
Content-Type: application/json

{
  "Id": "session-123",
  "Question": "什么是向量数据库？"
}
```
一次性返回完整结果，支持工具调用和多轮对话。

### 2. AIOps 智能运维接口

```bash
POST /api/ai_ops
Content-Type: application/json

{
  "userRequest": "CPU使用率超过90%，请分析原因"
}
```
自动加载 Skills SOP 流程，执行 Planner-Executor-Replanner 多 Agent 协作诊断，生成运维报告（SSE 流式输出）。

### 3. 会话管理

- `POST /api/chat/clear` - 清空会话历史
- `GET /api/chat/session/{sessionId}` - 获取会话信息

### 4. 文件管理

- `POST /api/upload` - 上传文件（支持 txt/md/pdf/doc/docx）并自动向量化入库
- `GET /milvus/health` - Milvus 健康检查


## ⚙️ 核心配置

### application.yml

```yaml
server:
  port: 9900

# RAG 配置
rag:
  top-k: 20                              # 向量召回数量
  model: "qwen3.5-max"                  # LLM 模型
  rerank:
    enabled: true                        # 启用语义重排序
    model: gte-rerank                    # Rerank 模型
    top-n: 5                             # 重排后保留数量

# 文档分片
document:
  chunk:
    max-size: 800
    overlap: 100
```

### 环境变量

```bash
export DASHSCOPE_API_KEY=your-api-key
```


## 🚀 快速开始

### 1. 环境准备

```bash
# 设置 API Key
export DASHSCOPE_API_KEY=your-api-key
```

### 2. 启动应用

方法一： 手动启动
```bash
1.先启动向量数据库
docker compose up -d -f vector-database.yml

2.启动服务
mvn clean install
mvn spring-boot:run
```

**版本**: v1.0.0  
