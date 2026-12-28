# 开放接口接入指南

给对接方看：广告机等终端、后台服务，或任何通过 API 调用平台的外部系统。接口字段的完整说明以控制台「开放与安全 → 接入文档」为准（含在线调试）。

## 1. 接入流程概览

1. 在「开放与安全 → 开放凭证」签发凭证，勾选所需权限（scope）与智能体范围。明文 Key 只在签发时显示一次。
2. （可选）在「接入终端」登记终端，并在「护栏策略」设置终端管控模式。
3. 调用接口：请求头 `Authorization: Bearer <Key>`，基础地址 `https://<平台域名>/open/v1`。
也可在目标智能体调试页「访问 API」点击「重新生成」，直接签发只限该智能体、只有 `chat` 权限的专属 Key。

## 2. 凭证：权限与范围

凭证格式为 `sk-live-…`，平台只保存哈希。一把 Key 能做什么由**权限（scope）**和**智能体范围**决定：
- `chat`：对话
- `agents:read` / `agents:write` / `agents:bind_kb`：查询、增改删/发布暂停智能体、绑定知识库
- `kb:read` / `kb:write`：查询/检索知识库与文档/FAQ、增改删知识库/文档/FAQ
- `conversations:read`：查询会话与消息、删除会话
- `usage:read`：用量统计、审计事件
- `account:read` / `account:write`：账号信息、外部身份绑定

**轮换与失效**：轮换后新 Key 立即生效，旧 Key 有 24 小时宽限期（响应带 `X-Key-Status: ROTATING` 和 `X-Key-Grace-Expires`）。所属账号停用或签发人权限变更后，Key 自动失效。凭证可设过期时间和 IP 白名单。

## 3. 对话接口

请求 `POST /open/v1/chat-messages`，Body 字段：
- `agent_id`：智能体 ID 或业务编码（凭证仅限单个智能体时可省略）
- `message`：用户问题（兼容 `query` 别名）
- `response_mode`：`blocking`（完整 JSON）或 `streaming`（SSE，默认）
- `conversation_id`：续接多轮对话时传上一轮返回的会话 ID
- `user` / `end_user`：终端用户标识，同一会话必须保持一致
- `knowledge_base_ids`（可选）：本次请求使用的知识库 ID 数组。省略或传 `null` 时使用智能体已保存的绑定，传 `["kb-a","kb-b"]` 时只查这两库，传 `[]` 时本轮跳过知识库检索。指定库时，凭证需要 `chat` 和 `kb:read`，凭证所属账号需要对每个库有使用权限。一次最多 10 个；多个库须使用同一种知识源。字段名也兼容驼峰写法 `knowledgeBaseIds`。本次用了哪些库会记入审计日志。错误码：`400 invalid_knowledge_base_ids`（ID 为空）、`400 too_many_knowledge_bases`（超过 10 个）、`400 mixed_knowledge_sources`（混用自建和 Dify 库）、`403 scope_missing`（缺 `kb:read`）、`403 kb_out_of_scope`（库不存在、已停用或无使用权限）。该列表仅用于本轮检索，页面上的绑定仍由智能体配置管理。续接同一会话仍会带入历史问答，需要隔离历史时开启新会话。
- `system_prompt`（可选，兼容 `systemPrompt`）：只为本次请求使用的提示词，最多 8000 字，用于「一个智能体服务多个场景」。需要智能体管理者先在调试页「访问入口 → 后端服务 API」打开「允许接口覆盖提示词」（默认关闭，只能在这里改，普通保存配置和 AI 助手都不会改它），否则返回 `403 prompt_override_disabled`。`prompt_mode`（兼容 `promptMode`）：`replace`（默认）替换智能体提示词，`append` 追加在智能体提示词之后；其他值 `400 invalid_prompt_mode`；超长 `400 system_prompt_too_long`；不传或空白时用智能体提示词。只替换提示词本身，平台附加的时间说明、知识库检索说明、工具规则和技能目录照常加上；`{{变量}}` 照常用 `inputs` 替换，智能体上必填的变量仍要传。提示词要过护栏敏感词检查（拦截时 `422 sensitive_content`），越狱检测不作用在提示词上，输出护栏照常生效。同一会话每轮可传不同提示词。审计 `chat.invoke` 记录方式、长度和前 100 字，不存全文。智能体保存的提示词、调试页和其他调用方都不受影响。
- `inputs`（可选，兼容 `variables`）：自定义提示词变量键值对（如 `{"store_name":"深圳南山店"}`），自动替换系统提示词中的 `{{store_name}}`；不传时自动回退默认值，兼容已有调用方。智能体把工具参数绑定到变量时（调试页工具的「参数绑定变量」），平台用这里的值调用工具，模型看不到该参数，例如 `{"nav_device":"D03"}` 指定导航起点；凭证绑定了导航起点时以凭证为准

以下请求在本轮使用指定知识库。

```json
{
  "agent_id": "agent-2e839a1c",
  "message": "哪些商户不计积分？",
  "response_mode": "blocking",
  "knowledge_base_ids": ["kb-7f3a91c2"]
}
```

阻塞模式返回 `conversation_id`、`message_id`、`reply`、`images`、`videos`、`attachments`（图文知识库的参考图片，最多 3 张，每项有 `figure_id`、`document_name`、`page_number`、`section_title`、`caption`、`relation_type`、`url`、`thumbnail_url`，地址带签名、和凭证绑定、默认 12 小时有效；流式在 `message_end` 顶层）、`model`、`tool_called`、`answer_source`（`faq` 表示智能体开启了「FAQ 优先直答」且本次命中 FAQ，直接返回了 FAQ 标准答案、未调用模型，此时还带 `faq_id`，`model` 为 `faq-direct`、`tokens_used` 为 0；智能体设置了「没命中时固定回答」且本次没命中 FAQ 时为 `faq_miss`，返回的是固定回答、同样未调用模型，`model` 为 `faq-miss`；其余为 `model`；流式在 `message_end.metadata`）、`tokens_used`、`latency_ms`、`request_id`，以及 `web_searched`（这次回答是否成功调用了博查 / DeepSeek 联网搜索工具）和 `web_search_count`（成功的联网搜索次数，流式在 `message_end.metadata`；不含模型通道原生联网）；终端联网次数用完时还有 `web_search_limited`；流式模式事件为 `message`、`message_end`（含 `images`、`videos` 与 `metadata`）、`guardrail`、`error`。自定义 HTTP 协议通道不支持流式，会一次性推送。中途停止直接断开连接即可（`POST /open/v1/chat-messages/{taskId}/stop` 返回 `not_supported`）。

**FAQ 回答附图（`images`）与视频（`videos`）**：命中带图片或视频的 FAQ 且相似度达到阈值时，`images`（最多 9 张）和 `videos`（最多 3 个）分别返回最高分 FAQ 的完整媒体 URL 数组（站内文件自动补全根地址，外部 `http(s)://` 链接原样保留）；域名经反向代理对外时需配置 `app.public-base-url`（环境变量 `APP_PUBLIC_BASE_URL`）。

**后台调用链路排查**：平台管理员在「工作台 → 工具」临时开启「记录开放接口调用链路」后，服务端会静默记录客户端调用的各阶段耗时到智能体「日志」中，**不改动客户端请求参数与返回体结构**（也不会向客户端或 `/open/v1/conversations/{id}/messages` 暴露内部链路细节），默认关闭以保持零额外开销。

## 4. 接入终端（`X-Client-Id`）

终端管控模式在「护栏策略」设置：关闭（默认）、只记录、强制（未带或未登记拒绝 `client_required` / `client_not_allowed`）、强制 + 自动登记（自动登记待审批）。请求头支持 `X-Client-Type`（`SN` / `MAC` / `IMEI` / `APP_ID` / `CUSTOM_KEY`）、`X-Client-Id`、`X-End-User`。已启用的终端可在「设备管控」里单独设置 RPM、每日 Token 配额、单次最大输入字符、允许调用时段，以及对话的每日次数和总次数上限，与护栏策略同时生效：
- 不在终端允许时段内：`403 outside_allowed_hours`。
- 输入超过终端最大字符：`422 input_too_long`。
- 当天次数用完：`429 daily_call_limit_exceeded`（带 `Retry-After`，到次日 00:00 自动恢复）。
- 总次数用完：`429 call_limit_exceeded`（累计计算，需管理员清零或调高上限）。两个都设置时先达到哪个就按哪个拦截，两个都用完时报总次数；调用失败不计次。
- 联网搜索次数（每日 / 总数，规则同上）：只在智能体启用了博查或 DeepSeek 联网搜索工具、且模型真正联网时，按对话计次：一次对话只要有一次搜索成功就计 1 次，同一次对话里搜索多次也只算 1 次；没装、关闭、停用联网工具，或这次对话的搜索全部失败都不计。用完后对话不会被拒绝，只是不再联网，响应里带 `web_search_limited`（`daily` 或 `total`，流式在 `message_end.metadata`）。模型通道自带的原生联网搜索不计入。

## 5. 多轮对话、记忆与思考模式

智能体 `memoryTurns`（0～10 轮，默认 0 关闭）控制是否带历史问答，实际轮数不超过护栏策略「最大历史轮数」；若同时在智能体模型设置里开启了 **「记忆压缩」**（`memoryCompression`，默认关闭），同一 `conversation_id` 超出记忆轮数的早期对话会在后台异步浓缩为摘要并自动带入后续问答，客户端无需改动任何请求或响应字段。`thinkingMode` 默认 `OFF`，可选 `AUTO` / `ON`。

## 6. 限流、配额与幂等

- **限流**：每分钟请求数（RPM），优先用凭证设置，其次护栏策略默认 RPM，兜底 120。超出返回 `429 rate_limited`（带 `Retry-After` 和 `X-RateLimit-*` 头）。
- **配额**：开发者、凭证、终端任一超出每日 Token 上限返回 `429 quota_exceeded`。
- **幂等**：写操作带 `Idempotency-Key`，24 小时内重复请求直接回放首次结果（`X-Idempotent-Replay: true`）。

## 7. 接口清单

基础地址 `/open/v1`：
- 对话与状态：`POST /chat-messages`、`GET /status`
- 智能体：`GET/POST /agents`、`GET/PUT/DELETE /agents/{id}`、`POST /agents/{id}/publish|pause`、`GET/PUT /agents/{id}/knowledge-bases`
- 知识库：`GET/POST /knowledge-bases`、`GET/PUT/DELETE /knowledge-bases/{id}`、`GET/POST /knowledge-bases/{id}/documents`、`DELETE …/documents/{docId}`、`GET/POST/PUT/DELETE …/faqs`、`POST …/faqs/batch`（批量录入）、`POST …/faqs/{faqId}/media`（上传附件并关联到该 FAQ）、`POST /knowledge-bases/{id}/retrieve`（body 加 `"with_figures": true` 时 data 变成对象：`chunks` 切片、`attachments` 整次会带的图、`chunk_attachments` 每个切片关联的图；不传时和以前一样返回切片数组）、图片库 `GET/POST …/image-items`（POST 为 multipart，`files` 一次最多 20 张，`captions` 按顺序对应说明）、`PUT/DELETE …/image-items/{figureId}`、`POST …/image-items/batch`（批量启停或改说明，`caption_mode` 为 REPLACE/PREFIX/APPEND/CLEAR）、`POST …/image-items/delete`（批量删除）
- 会话：`GET /conversations`、`GET /conversations/{id}/messages`、`DELETE /conversations/{id}`
- 用量与审计：`GET /usage/summary`、`GET /usage/daily`、`GET /audit/events`
- 账号对接：`GET /account`、`GET/POST/DELETE /account/identities`、`POST /webhooks/identity/{providerCode}`

### FAQ 附图、视频与批量录入（开放接口）

- **能否通过 API 给 FAQ 加图片和视频**：可以。`POST /open/v1/knowledge-bases/{id}/faqs`（录入）和 `PUT …/faqs/{faqId}`（修改）可带 `image_urls`（最多 9 张）和 `video_urls`（最多 3 个），也兼容驼峰 `imageUrls` / `videoUrls`。地址只能是平台上传返回的 `/uploads/...` 或外部 `http(s)://` 链接，超过数量或格式不对返回 `400 invalid_parameter`。修改时传数组整体替换，传 `[]` 清空，不传保持原样。带媒体时类型自动为 `MIXED`。返回的 FAQ 对象里 `imageUrls` / `videoUrls` 是 JSON 字符串。
- **录入时直接带文件**：`POST /open/v1/knowledge-bases/{id}/faqs` 也接受 multipart：表单字段 `question`、`answer`（必填）、`category`、`image_urls` / `video_urls`（外部链接，可重复）和 `file`（可重复，也接受 `files`，单次最多 12 个），创建 FAQ 的同时保存附件，不需要先拿 `faq_id`。文件和链接合计图片最多 9 张、视频最多 3 个。整条要么成功要么不建：超上限（`media_limit_reached`）、格式不支持（`unsupported_media_type`）、超大小或问题答案为空时返回 400，FAQ 不创建、文件不保存。成功返回与 JSON 录入相同的 FAQ 对象。批量录入只接受 JSON。
- **上传本地图片或视频（直接关联 FAQ）**：`POST /open/v1/knowledge-bases/{id}/faqs/{faqId}/media`（multipart，字段 `file` 可重复，也接受 `files`，单次最多 12 个；需要 `kb:write` 和该库管理权限）。上传后直接追加到这条 FAQ，不需要再调修改接口；没有「只上传不关联」的接口。按扩展名识别：图片 PNG/JPG/JPEG/GIF/WEBP/SVG ≤ 10MB，视频 MP4/WEBM/MOV ≤ 500MB。**每条 FAQ 最多 9 张图片、3 个视频，已有附件（平台上传和外部链接）算在内，图片视频分开算**。按文件顺序处理，名额用完后的文件不保存，标为「关联失败」`media_limit_reached`；格式不支持 `unsupported_media_type`；其余照常关联。至少成功 1 个返回 200，全部失败返回 400（名额已满时 `code=media_limit_reached`，提示「关联失败：该 FAQ 的附件名额已满」）；`data` 含 `attached`、`failed`、`image_count`、`video_count`、`image_remaining`、`video_remaining` 和逐个文件的 `results`。FAQ 不存在或不属于该库返回 `404 faq_not_found`，超过 12 个文件 `400 too_many_files`。同一条 FAQ 的并发上传排队处理，不会超出上限。删除或调整附件用修改接口传完整的 `image_urls` / `video_urls`。批量录入时本地文件的做法：先批量录入，再按返回的 `faq_id` 逐条上传。
- **批量录入**：`POST /open/v1/knowledge-bases/{id}/faqs/batch`，请求体 `{"faqs": [...], "on_duplicate": "SKIP"}`（`faqs` 也兼容 `items`，`on_duplicate` 也兼容 `onDuplicate`），每项字段同单条录入，单次最多 100 条，超出 `400 too_many_faqs`。每条单独保存，某条失败不影响其他条；返回 HTTP 200，`data` 含 `on_duplicate`、`total`、`created`、`updated`、`skipped`、`failed`、`results`（逐条 `index`、`question`、`success`；成功带 `action`（`created` / `updated` / `skipped`）和 `faq_id`，新增或覆盖的带 `index_status`；失败带 `code` 与 `error`）。`index_status` 为 `FAILED` 表示已保存但建索引失败，到页面 FAQ 列表重试即可。每条同步建索引，100 条可能要几十秒。
- **批量录入会按问题查重**：规则同页面导入（去掉首尾空白、连续空白算一个空格、不区分大小写和全角半角）。`on_duplicate` 取 `SKIP`（默认，已有相同问题就跳过，返回已有 `faq_id`，超时或失败后整批重提也不会重复）、`OVERWRITE`（用本条替换已有 FAQ 的答案、分类、图片和视频，没传图片或视频视为清空）或 `ADD`（不查重，照常新增），其他值返回 `400 invalid_parameter`。同一请求里问题重复时，`SKIP` / `OVERWRITE` 只处理第一条，后面的标为失败 `duplicate_in_request`。查重时锁住知识库，并发的批量请求逐条排队，不会因并发产生重复。单条录入 `POST …/faqs` 不查重。
- **查询 / 搜索 FAQ**：`GET /open/v1/knowledge-bases/{id}/faqs` 可带 `keyword`（多个词用空格隔开、需同时包含，不区分大小写和全角半角）、`scope`（`all` 默认，问题和答案都搜，问题命中的排前；`question` 只搜问题；`answer` 只搜答案）、`category`、`page`、`size`（最多 100）。有关键词时按相关度排序，没有时按创建时间倒序。
- **开放接口没有的**：Excel/CSV 导入（预览、查重）、导出、批量启用/停用/改分类/删除只在页面「FAQ」页提供；接口可逐条 `PUT`（`enabled`）或 `DELETE`。

早期 `/api/v1/chat-messages` 仅作兼容保留（带 `Deprecation: true`），新接入请使用 `/open/v1/chat-messages`。
