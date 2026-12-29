# AgentMatrix 2.3.4 动态工具加载实施记录

> 2026-12-29。需求见根目录《AgentMatrix-动态工具加载开发方案.md》。基线：后端 f9332cb、前端 fc9d1a8。本地开发和验证，未推送、未部署。

## 分批

| 批次 | 内容 | 实现 |
| --- | --- | --- |
| P0-A 后端 | 工具加载设置（ALL 默认 / AUTO）、候选分层（系统必需、始终加载、按问题、依赖）、语义选择、预算让位、画像缓存、故障回退、执行白名单、会话工具状态 | V89 `agents.tool_loading`；`service/tool/ToolLoadingConfig`、`ToolRoutingService`、`ToolLoadPlan`、`ToolSessionStore`；`AiChatService.invokeViaGateway` 在主备能力判定后、拼提示词前出计划；`AgentToolRegistry.setAllowedFunctions` |
| P0-B 前端 | 工具区「工具加载」切换、加载设置弹窗（两栏）、试路由、草稿与发布、调用链「工具加载」 | `ToolLoadingPanel.vue`、`utils/toolLoading.js`、`DebugView.vue`、`CallTracePanel.vue`；`POST /api/agents/{id}/tool-route/preview` |
| P0-C 事实保护 | 推荐只从确认的条目里推荐；一家都确认不了时平台直接说明；跳过检索时提醒不要编造 | `EntityQuery.Intent.RECOMMEND`、`renderRecommend`；`AiChatService.SKIPPED_RETRIEVAL_NOTICE` |
| P1 | 样本反馈、批量评测、阈值校准界面 | 未做 |

## 选择规则

- 分数 = 0.4 × 与工具说明的相似度 + 0.6 × 与最相近语义示例的相似度（没有示例时只用说明）；「不需要工具」分 = 与平台通用说法和智能体补充说法的最高相似度。
- 入选：分数 ≥ 最低相关度，且 ≥「不需要工具」分 + 领先差值；按分数取前「最多加载」个，只有并列才一起带；选中的工具带上它的依赖。
- 「本会话先调用过才加载」的工具：本会话（开放接口按终端 + 会话，调试页按账号 + 会话）15 分钟内调用过所列工具才参与。
- 向量模型没配、超时、出错：保留系统必需和始终加载；可选工具按设置不带（默认）或全带，全带时上下文不够先让给知识库。
- 只用真实向量（激活的文本向量模型），不用哈希投影。画像向量按「模型配置 + 文本」缓存（最多 5000 条），一次请求最多一次向量请求。

## 校准（208 板卡 Qwen3-Embedding-0.6B，真实向量，模拟问法）

61 条中文问法（咨询 12、名单推荐 8、闲聊 4、导航 14、错别字 3、否定 2、复合 1、无障碍 3、候选 4、步骤 4、无状态短句 6），奇偶分成校准、验收两半。

| 设置 | 必选工具召回 | 纯咨询误加载 | 禁选工具被加载 |
| --- | --- | --- | --- |
| 全量加载（基线） | 100% | 32/32 = 100% | 全部 |
| 智能加载 0.43 / 0.01（默认） | 30/32 = 93.8% | 1/32 = 3.1% | 2 |
| 智能加载 0.50 / 0.03 | 24/32 = 75.0% | 0 | 0 |

失败样本：「可以带宠物进商场吗」误加载轮椅偏好和导航；「麦当劳怎么过去」与智能体补充的「推荐一家餐厅」太近漏选；「推荐一家火锅店并带我去」被推荐类说法压住漏选。召回没到 95% 的目标。Java 实现在同一批向量上复现结果完全一致。

## 第二批优化

| 项 | 做法 | 位置 |
| --- | --- | --- |
| 向量复用与首字 | 请求级向量复用（FAQ 直答、工具选择、检索、语义缓存同文同模型只请求一次）；画像后台预计算，备好时选择不发向量请求 | `RequestVectorCache`；`LocalEmbeddingService.callDynamicEmbedding`、`FaqDirectAnswerService.activeModelEmbedder` |
| 复合意图、误选漏选 | 拆句分别打分取最好一句，否定开头分句不参与；每个工具可配易混淆说法 | `ToolRoutingService.clauses`，配置 `negatives` |
| 上下文预算保护 | 多轮工具调用按剩余预算扣工具调用和结果；超出时 JSON 删数组后部、截长字符串（保持合法），文字按句截，放不下换说明 | `ToolTurnState.fitResult`，`OpenAiCompatibleClient` 两个循环 |
| 有效状态与依赖完整性 | 依赖不可用时不加载该工具；勾选但不可用、始终加载但不可用都写进调用链；依赖可传递、去环 | `ToolRoutingService.plan`、`closure` |
| 大量工具预计算 | 启动 1 分钟后、每 10 分钟、发布后预计算；一次请求同步最多补 64 条，其余交给后台单线程，换模型不写旧结果 | `ToolProfilePrewarmer`、`ToolRoutingService.warm/warmAsync` |
| 二次补充加载 | 模型要了本轮没下发但已启用、依赖齐全、不受前置限制的工具：不执行，下一轮补发说明（含依赖），最多 2 个，算进预算 | `ToolTurnState.requestSupplement/applySupplement`、`AgentToolRegistry.execute` |

同一批 61 条真实向量重放：必选工具召回 31/32 = 96.9%（原 93.8%），纯咨询误加载 1/32 = 3.1%，禁选被加载 2（都来自「可以带宠物进商场吗」）。

## 回滚

单个智能体切回「全量加载」并发布即可；迁移只加一列，留空即老行为。