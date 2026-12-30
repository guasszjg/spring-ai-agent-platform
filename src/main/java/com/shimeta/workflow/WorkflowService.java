package com.shimeta.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.Agent;
import com.shimeta.model.PageResult;
import com.shimeta.repository.AgentRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.AgentService;
import com.shimeta.service.OwnerNameResolver;
import com.shimeta.service.ResourceAuthorizationService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 工作流的资产与版本管理。权限：只有负责人和超级管理员能看、能改；只读账号不能用。
 * 本批（B）只记录智能体绑定了哪个版本，对话仍走原来的逻辑，按图回答在 C 批接入。
 */
@Service
@Transactional
public class WorkflowService {

    static final int MAX_DRAFT_CHARS = 200_000;
    static final int MAX_EDGES = 200;
    /** 页面可选的图标，和前端 utils/workflowIcons.js 一致 */
    static final Set<String> ICONS = Set.of("flow", "chat", "route", "branch", "bot", "book", "shop", "gift",
            "car", "ticket", "headset", "bolt");

    /** 列表行 */
    public record Summary(String id, String name, String description, String icon, String status, String ownerId, String ownerName,
                          long revision, Integer latestVersion, boolean unpublished, int bindingCount,
                          LocalDateTime updatedAt) {
    }

    public record Detail(String id, String name, String description, String icon, String status, long revision,
                         WorkflowDefinition definition, Integer latestVersion, boolean unpublished,
                         LocalDateTime updatedAt) {
    }

    public record VersionInfo(String id, int version, String note, String publishedByName, LocalDateTime publishedAt,
                              int bindingCount) {
    }

    public record LogInfo(Integer fromVersion, int toVersion, String reason, String actorName, LocalDateTime at) {
    }

    public record BindingInfo(String agentId, String agentName, String workflowId, String workflowName,
                              String versionId, int version, long revision, List<LogInfo> history) {
    }

    private final WorkflowRecordRepository workflows;
    private final WorkflowVersionRepository versions;
    private final WorkflowBindingRepository bindings;
    private final WorkflowBindingLogRepository logs;
    private final WorkflowValidator validator;
    private final AgentRepository agents;
    private final AgentService agentService;
    private final ResourceAuthorizationService authorization;
    private final OwnerNameResolver names;
    private final ObjectMapper json = new ObjectMapper();
    private final WorkflowResources resources;

    /** 回滚开关：关掉后不能再新建工作流智能体，已有的照常运行、可切版本 */
    @Value("${app.workflow.new-agents-enabled:true}")
    private boolean newAgentsEnabled = true;

    public WorkflowService(WorkflowRecordRepository workflows, WorkflowVersionRepository versions,
                           WorkflowBindingRepository bindings, WorkflowBindingLogRepository logs,
                           WorkflowValidator validator, AgentRepository agents, AgentService agentService,
                           ResourceAuthorizationService authorization, OwnerNameResolver names,
                           WorkflowResources resources) {
        this.resources = resources;
        this.workflows = workflows;
        this.versions = versions;
        this.bindings = bindings;
        this.logs = logs;
        this.validator = validator;
        this.agents = agents;
        this.agentService = agentService;
        this.authorization = authorization;
        this.names = names;
    }

    // ==================== 资产 ====================

    @Transactional(readOnly = true)
    public PageResult<Summary> list(CurrentActor actor, String keyword, String status, int page, int size) {
        requireEditor(actor);
        String word = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        String wanted = WorkflowRecord.ARCHIVED.equals(status) ? WorkflowRecord.ARCHIVED : WorkflowRecord.ACTIVE;
        List<WorkflowRecord> found = (actor.isSuperAdmin() ? workflows.findAll() : workflows.findByOwnerId(actor.getUserId()))
                .stream()
                .filter(w -> wanted.equals(w.getStatus()))
                .filter(w -> word.isEmpty() || w.getName().toLowerCase(Locale.ROOT).contains(word))
                .sorted(Comparator.comparing(WorkflowRecord::getUpdatedAt).reversed())
                .collect(Collectors.toList());
        int safeSize = Math.max(1, Math.min(50, size));
        int safePage = Math.max(1, page);
        List<WorkflowRecord> slice = found.stream().skip((long) (safePage - 1) * safeSize).limit(safeSize).toList();
        Map<String, String> owners = names.usernames(slice.stream().map(WorkflowRecord::getOwnerId).collect(Collectors.toSet()));
        List<Summary> rows = slice.stream().map(w -> {
            WorkflowVersion latest = versions.findFirstByWorkflowIdOrderByVersionNoDesc(w.getId()).orElse(null);
            return new Summary(w.getId(), w.getName(), w.getDescription(), w.getIcon(), w.getStatus(), w.getOwnerId(),
                    OwnerNameResolver.lookup(owners, w.getOwnerId()), w.getRevision(),
                    latest == null ? null : latest.getVersionNo(), unpublished(w, latest),
                    liveBindings(w.getId()).size(), w.getUpdatedAt());
        }).toList();
        return new PageResult<>(rows, found.size(), safePage, safeSize);
    }

    /** @param template BLANK 只有开始和结束；DEMO 条件分支示例；MEMBER 会员问答 */
    public Detail create(CurrentActor actor, String name, String description, String template) {
        return create(actor, name, description, template, null);
    }

    public Detail create(CurrentActor actor, String name, String description, String template, String icon) {
        requireEditor(actor);
        String chosen = icon != null ? icon(icon) : "MEMBER".equals(template) ? "chat"
                : "NAVIGATION".equals(template) ? "route" : "DEMO".equals(template) ? "branch" : "flow";
        return insert(actor, name(name), text(description, 500), chosen, "DEMO".equals(template) ? demo()
                : "MEMBER".equals(template) ? member() : "NAVIGATION".equals(template) ? navigation() : blank());
    }

    /** 用现成的定义建工作流（模板库用） */
    public Detail createFrom(CurrentActor actor, String name, String description, String icon,
                             WorkflowDefinition definition) {
        requireEditor(actor);
        resources.checkDraft(definition, actor);
        return insert(actor, name(name), text(description, 500), icon == null ? "flow" : icon(icon), definition);
    }

    public Detail copy(CurrentActor actor, String id) {
        WorkflowRecord source = readable(actor, id);
        String copyName = source.getName().length() > 94 ? source.getName().substring(0, 94) : source.getName();
        return insert(actor, copyName + "（副本）", source.getDescription(), source.getIcon(), parse(source.getDraft()));
    }

    @Transactional(readOnly = true)
    public Detail detail(CurrentActor actor, String id) {
        return detail(readable(actor, id));
    }

    public Detail update(CurrentActor actor, String id, String name, String description, String status) {
        return update(actor, id, name, description, status, null);
    }

    public Detail update(CurrentActor actor, String id, String name, String description, String status, String icon) {
        WorkflowRecord record = locked(actor, id);
        if (icon != null) {
            record.setIcon(icon(icon));
        }
        if (name != null) {
            record.setName(name(name));
        }
        if (description != null) {
            record.setDescription(text(description, 500));
        }
        if (status != null) {
            if (!WorkflowRecord.ACTIVE.equals(status) && !WorkflowRecord.ARCHIVED.equals(status)) {
                throw bad("状态只能是 ACTIVE 或 ARCHIVED");
            }
            if (WorkflowRecord.ARCHIVED.equals(status) && !liveBindings(id).isEmpty()) {
                throw new WorkflowException(HttpStatus.CONFLICT, "还有智能体绑定着这个工作流，不能归档");
            }
            record.setStatus(status);
        }
        record.setUpdatedAt(LocalDateTime.now());
        return detail(workflows.save(record));
    }

    /** 允许保存没连完的图；修订号对不上返回 409 */
    public Detail saveDraft(CurrentActor actor, String id, Long revision, WorkflowDefinition definition) {
        WorkflowRecord record = editable(actor, id);
        if (revision == null || revision != record.getRevision()) {
            throw new WorkflowException(HttpStatus.CONFLICT, "草稿已被别处修改，请重新加载或另存副本");
        }
        resources.checkDraft(definition, actor);
        record.setDraft(write(definition));
        record.setRevision(record.getRevision() + 1);
        record.setUpdatedAt(LocalDateTime.now());
        return detail(workflows.save(record));
    }

    /** 连版本一起删掉；还有智能体在用时不能删。绑定切换记录保留备查 */
    public void delete(CurrentActor actor, String id) {
        WorkflowRecord record = locked(actor, id);
        if (!liveBindings(id).isEmpty()) {
            throw new WorkflowException(HttpStatus.CONFLICT, "还有智能体在用这个工作流，先删掉那些智能体");
        }
        bindings.deleteAll(bindings.findByWorkflowId(id));
        versions.deleteAll(versions.findByWorkflowIdOrderByVersionNoDesc(id));
        workflows.delete(record);
    }

    // ==================== 版本 ====================

    /** 发布指定修订的草稿。同一修订重复发布返回已有版本 */
    public VersionInfo publish(CurrentActor actor, String id, Long revision, String note) {
        WorkflowRecord record = editable(actor, id);
        if (revision == null || revision != record.getRevision()) {
            throw new WorkflowException(HttpStatus.CONFLICT, "草稿已经变了，请重新加载后再发布");
        }
        WorkflowVersion latest = versions.findFirstByWorkflowIdOrderByVersionNoDesc(id).orElse(null);
        if (latest != null && latest.getSourceRevision() == record.getRevision()) {
            return info(latest, names.username(latest.getPublishedBy()), 0);
        }
        List<WorkflowValidator.Issue> issues = new ArrayList<>(validator.validate(parse(record.getDraft())));
        issues.addAll(resources.issues(parse(record.getDraft()), actor));
        if (!issues.isEmpty()) {
            throw bad("还有 " + issues.size() + " 个问题，不能发布：" + issues.get(0).message());
        }
        WorkflowVersion version = versions.save(new WorkflowVersion(UUID.randomUUID().toString(), id,
                latest == null ? 1 : latest.getVersionNo() + 1, record.getDraft(), record.getRevision(),
                text(note, 200), actor.getUserId()));
        return info(version, actor.getUsername(), 0);
    }

    @Transactional(readOnly = true)
    public List<VersionInfo> versions(CurrentActor actor, String id) {
        readable(actor, id);
        List<WorkflowVersion> list = versions.findByWorkflowIdOrderByVersionNoDesc(id);
        Map<String, String> publishers = names.usernames(list.stream().map(WorkflowVersion::getPublishedBy)
                .filter(Objects::nonNull).collect(Collectors.toSet()));
        Map<String, Long> bound = liveBindings(id).stream()
                .collect(Collectors.groupingBy(WorkflowBinding::getOnlineVersionId, Collectors.counting()));
        return list.stream().map(v -> info(v, OwnerNameResolver.lookup(publishers, v.getPublishedBy()),
                bound.getOrDefault(v.getId(), 0L).intValue())).toList();
    }

    // ==================== 智能体绑定 ====================

    @Transactional(readOnly = true)
    public List<BindingInfo> bindings(CurrentActor actor, String workflowId) {
        WorkflowRecord record = readable(actor, workflowId);
        return liveBindings(workflowId).stream()
                .map(b -> info(b, record, agents.findById(b.getAgentId()).orElseThrow()))
                .filter(i -> authorization.canViewAgent(actor, agents.findById(i.agentId()).orElseThrow()))
                .toList();
    }

    /**
     * 复制一个智能体作为工作流智能体并绑定版本。不改动原智能体。
     */
    public BindingInfo createWorkflowAgent(CurrentActor actor, String workflowId, String sourceAgentId,
                                           String versionId, String agentName) {
        if (!newAgentsEnabled) {
            throw new WorkflowException(HttpStatus.FORBIDDEN, "已暂停新建工作流智能体");
        }
        WorkflowRecord record = editable(actor, workflowId);
        WorkflowVersion version = version(workflowId, versionId);
        if (sourceAgentId == null || sourceAgentId.isBlank()) {
            throw bad("请选择一个要复制的智能体");
        }
        Agent copy = agentService.copyAgent(sourceAgentId, actor);
        if (agentName != null && !agentName.isBlank()) {
            copy.setName(text(agentName, 200));
            copy = agents.save(copy);
        }
        WorkflowBinding binding = bindings.save(new WorkflowBinding(copy.getId(), workflowId, version.getId(), actor.getUserId()));
        logs.save(new WorkflowBindingLog(copy.getId(), workflowId, null, version.getVersionNo(), "新建工作流智能体",
                actor.getUserId(), actor.getUsername()));
        return info(binding, record, copy);
    }

    @Transactional(readOnly = true)
    public BindingInfo agentBinding(CurrentActor actor, String agentId) {
        Agent agent = agents.findById(agentId).orElse(null);
        if (agent == null || !authorization.canViewAgent(actor, agent)) {
            throw notFound("智能体不存在");
        }
        WorkflowBinding binding = bindings.findById(agentId).orElse(null);
        if (binding == null) {
            return null;
        }
        return info(binding, readable(actor, binding.getWorkflowId()), agent);
    }

    /** 换线上版本，升级和回滚都走这里 */
    public BindingInfo switchVersion(CurrentActor actor, String agentId, String versionId, Long revision, String reason) {
        Agent agent = agents.findById(agentId).orElse(null);
        if (agent == null || !authorization.canViewAgent(actor, agent)) {
            throw notFound("智能体不存在");
        }
        if (!authorization.canManageAgent(actor, agent)) {
            throw new WorkflowException(HttpStatus.FORBIDDEN, "权限不足：无法修改该智能体");
        }
        WorkflowBinding binding = bindings.lock(agentId).orElseThrow(() -> notFound("这个智能体没有绑定工作流"));
        WorkflowRecord record = editable(actor, binding.getWorkflowId());
        if (revision == null || revision != binding.getRevision()) {
            throw new WorkflowException(HttpStatus.CONFLICT, "绑定已经被别人改过，请刷新后再试");
        }
        WorkflowVersion target = version(record.getId(), versionId);
        if (!target.getId().equals(binding.getOnlineVersionId())) {
            Integer from = versions.findById(binding.getOnlineVersionId()).map(WorkflowVersion::getVersionNo).orElse(null);
            binding.switchTo(target.getId(), actor.getUserId());
            bindings.save(binding);
            logs.save(new WorkflowBindingLog(agentId, record.getId(), from, target.getVersionNo(), text(reason, 200),
                    actor.getUserId(), actor.getUsername()));
        }
        return info(binding, record, agent);
    }

    // ==================== 内部 ====================

    static void requireEditor(CurrentActor actor) {
        if (actor == null || actor.isViewer()) {
            throw new WorkflowException(HttpStatus.FORBIDDEN, "权限不足：只读账号不能使用工作流");
        }
    }

    /** 没权限的账号看到的是「不存在」，不暴露别人的工作流 */
    private WorkflowRecord readable(CurrentActor actor, String id) {
        requireEditor(actor);
        return check(actor, workflows.findById(id).orElse(null));
    }

    private WorkflowRecord locked(CurrentActor actor, String id) {
        requireEditor(actor);
        return check(actor, workflows.lock(id).orElse(null));
    }

    private WorkflowRecord editable(CurrentActor actor, String id) {
        WorkflowRecord record = locked(actor, id);
        if (WorkflowRecord.ARCHIVED.equals(record.getStatus())) {
            throw new WorkflowException(HttpStatus.CONFLICT, "工作流已归档，请先恢复");
        }
        return record;
    }

    private static WorkflowRecord check(CurrentActor actor, WorkflowRecord record) {
        if (record == null || !actor.isSuperAdmin() && !record.getOwnerId().equals(actor.getUserId())) {
            throw notFound("工作流不存在");
        }
        return record;
    }

    private WorkflowVersion version(String workflowId, String versionId) {
        WorkflowVersion version = versionId == null ? null : versions.findById(versionId).orElse(null);
        if (version == null || !version.getWorkflowId().equals(workflowId)) {
            throw bad("请选择这个工作流已发布的版本");
        }
        return version;
    }

    /** 智能体删掉后绑定记录会留下，这里过滤掉 */
    private List<WorkflowBinding> liveBindings(String workflowId) {
        return bindings.findByWorkflowId(workflowId).stream().filter(b -> agents.existsById(b.getAgentId())).toList();
    }

    private Detail insert(CurrentActor actor, String name, String description, String icon,
                          WorkflowDefinition definition) {
        WorkflowRecord record = new WorkflowRecord();
        record.setId(UUID.randomUUID().toString());
        record.setOwnerId(actor.getUserId());
        record.setName(name);
        record.setDescription(description);
        record.setIcon(icon);
        record.setDraft(write(definition));
        record.setCreatedAt(LocalDateTime.now());
        record.setUpdatedAt(record.getCreatedAt());
        return detail(workflows.save(record));
    }

    private Detail detail(WorkflowRecord record) {
        WorkflowVersion latest = versions.findFirstByWorkflowIdOrderByVersionNoDesc(record.getId()).orElse(null);
        return new Detail(record.getId(), record.getName(), record.getDescription(), record.getIcon(), record.getStatus(),
                record.getRevision(), parse(record.getDraft()), latest == null ? null : latest.getVersionNo(),
                unpublished(record, latest), record.getUpdatedAt());
    }

    /** 只挪了节点位置也算有改动：修订号不同就提示未发布 */
    private static boolean unpublished(WorkflowRecord record, WorkflowVersion latest) {
        return latest == null || latest.getSourceRevision() != record.getRevision();
    }

    private static VersionInfo info(WorkflowVersion v, String publisher, int bound) {
        return new VersionInfo(v.getId(), v.getVersionNo(), v.getNote(), publisher, v.getPublishedAt(), bound);
    }

    private BindingInfo info(WorkflowBinding binding, WorkflowRecord record, Agent agent) {
        int no = versions.findById(binding.getOnlineVersionId()).map(WorkflowVersion::getVersionNo).orElse(0);
        List<LogInfo> history = logs.findTop20ByAgentIdOrderByCreatedAtDesc(binding.getAgentId()).stream()
                .map(l -> new LogInfo(l.getFromVersionNo(), l.getToVersionNo(), l.getReason(), l.getActorName(), l.getCreatedAt()))
                .toList();
        return new BindingInfo(agent.getId(), agent.getName(), record.getId(), record.getName(),
                binding.getOnlineVersionId(), no, binding.getRevision(), history);
    }

    private static String name(String name) {
        String value = name == null ? "" : name.trim();
        if (value.isEmpty() || value.length() > 100) {
            throw bad("名称不能为空，最多 100 字");
        }
        return value;
    }

    private static String icon(String value) {
        if (!ICONS.contains(value)) {
            throw bad("没有这个图标");
        }
        return value;
    }

    private static String text(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        return v.length() > max ? v.substring(0, max) : v;
    }

    private String write(WorkflowDefinition def) {
        if (def == null || def.nodes().size() > WorkflowValidator.MAX_NODES || def.edges().size() > MAX_EDGES) {
            throw bad("流程为空或超出大小限制");
        }
        try {
            String s = json.writeValueAsString(def);
            if (s.length() > MAX_DRAFT_CHARS) {
                throw bad("流程内容太大");
            }
            return s;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw bad("流程格式不对");
        }
    }

    private WorkflowDefinition parse(String draft) {
        try {
            return json.readValue(draft, WorkflowDefinition.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("工作流草稿损坏", e);
        }
    }

    static WorkflowDefinition blank() {
        Map<String, List<Number>> layout = new LinkedHashMap<>();
        layout.put("start", List.of(0, 120));
        layout.put("end", List.of(520, 120));
        return new WorkflowDefinition(1, List.of(
                new WorkflowDefinition.Node("start", WorkflowDefinition.START, Map.of("inputs", new ArrayList<>())),
                new WorkflowDefinition.Node("end", WorkflowDefinition.END, Map.of())), List.of(), layout);
    }

    private WorkflowDefinition demo() {
        return parse("""
                {"schemaVersion":1,"nodes":[
                 {"id":"start","type":"START","config":{"inputs":[{"name":"demo","type":"boolean","required":false}]}},
                 {"id":"route","type":"BRANCH","config":{"cases":[{"port":"demo","left":{"from":"start","field":"inputs.demo"},"op":"eq","right":true}]}},
                 {"id":"preview","type":"REPLY","config":{"text":"演示模式已开启。"}},
                 {"id":"normal","type":"REPLY","config":{"text":"欢迎使用。"}},
                 {"id":"end","type":"END","config":{}}],
                "edges":[
                 {"from":"start","port":"next","to":"route"},
                 {"from":"route","port":"demo","to":"preview"},
                 {"from":"route","port":"default","to":"normal"},
                 {"from":"preview","port":"next","to":"end"},
                 {"from":"normal","port":"next","to":"end"}],
                "layout":{"start":[0,140],"route":[260,140],"preview":[540,20],"normal":[540,260],"end":[820,140]}}
                """);
    }

    /** 会员问答：FAQ 命中直接回标准答案；没命中查知识库让模型只按资料答；查不到和出错给固定提示 */
    WorkflowDefinition member() {
        return parse("""
                {"schemaVersion":1,"nodes":[
                 {"id":"start","type":"START","config":{"inputs":[]}},
                 {"id":"faq","type":"FAQ","config":{"knowledgeBaseIds":[]}},
                 {"id":"faqReply","type":"REPLY","config":{"from":"faq"}},
                 {"id":"search","type":"RETRIEVE","config":{"knowledgeBaseIds":[]}},
                 {"id":"model","type":"LLM","config":{"prompt":"回答要简短、直接。","inheritAgentPrompt":false,"useHistory":true,"evidence":"search"}},
                 {"id":"modelReply","type":"REPLY","config":{"from":"model"}},
                 {"id":"unknown","type":"REPLY","config":{"text":"这个问题我暂时无法确认，请咨询服务台。"}},
                 {"id":"down","type":"REPLY","config":{"text":"服务暂时不可用，请稍后再试。"}},
                 {"id":"end","type":"END","config":{}}],
                "edges":[
                 {"from":"start","port":"next","to":"faq"},
                 {"from":"faq","port":"hit","to":"faqReply"},
                 {"from":"faq","port":"miss","to":"search"},
                 {"from":"faq","port":"error","to":"down"},
                 {"from":"search","port":"found","to":"model"},
                 {"from":"search","port":"empty","to":"unknown"},
                 {"from":"search","port":"error","to":"down"},
                 {"from":"model","port":"next","to":"modelReply"},
                 {"from":"model","port":"error","to":"down"},
                 {"from":"faqReply","port":"next","to":"end"},
                 {"from":"modelReply","port":"next","to":"end"},
                 {"from":"unknown","port":"next","to":"end"},
                 {"from":"down","port":"next","to":"end"}],
                "layout":{"start":[0,220],"faq":[260,220],"faqReply":[540,0],"search":[540,240],"model":[820,160],
                          "modelReply":[1100,160],"unknown":[820,330],"down":[820,470],"end":[1380,220]}}
                """);
    }

    /**
     * 问路与咨询，全部用通用节点搭：有待选的候选就先认序号；否则分意图，问路调导航工具并按返回状态分支，
     * 多个候选记进会话下一轮用；咨询走 FAQ 和知识库。导航工具和知识库要在编辑器里选。
     */
    WorkflowDefinition navigation() {
        return parse("""
                {"schemaVersion":1,"nodes":[
                 {"id":"start","type":"START","config":{"inputs":[{"name":"nav_device","type":"string","required":false,"fromTerminal":true}]}},
                 {"id":"pending","type":"BRANCH","config":{"cases":[{"port":"pending","left":{"from":"session","field":"candidates.size"},"op":"gt","right":0}]}},
                 {"id":"pick","type":"EXTRACT","config":{"fields":[{"name":"choice","kind":"choice"}]}},
                 {"id":"select","type":"TOOL","config":{"tool":"","toolLabel":"导航工具：选候选","args":{"index":"{{pick.data.choice_index}}","device_id":"{{start.inputs.nav_device}}"}}},
                 {"id":"picked","type":"SET","config":{"name":"candidates","action":"clear"}},
                 {"id":"selectReply","type":"REPLY","config":{"from":"select"}},
                 {"id":"intent","type":"CLASSIFY","config":{"intents":[
                    {"port":"nav","description":"想去某个店铺或设施，问路线、在哪里、怎么走"},
                    {"port":"ask","description":"咨询活动、积分、停车、营业时间、商品等信息"}]}},
                 {"id":"go","type":"TOOL","config":{"tool":"","toolLabel":"导航工具：找目的地","args":{"text":"{{start.message}}","device_id":"{{start.inputs.nav_device}}"}}},
                 {"id":"state","type":"BRANCH","config":{"cases":[{"port":"many","left":{"from":"go","field":"data.state"},"op":"eq","right":"disambiguate"}]}},
                 {"id":"keep","type":"SET","config":{"name":"candidates","action":"set","value":"{{go.data.options}}","minutes":10}},
                 {"id":"list","type":"TEMPLATE","config":{"text":"找到几个地点：{{#each go.data.options}}{{index}}. {{item.name}} {{item.floor}} {{item.unit}}；{{/each}}请说要去第几个。"}},
                 {"id":"listReply","type":"REPLY","config":{"from":"list"}},
                 {"id":"clear","type":"SET","config":{"name":"candidates","action":"clear"}},
                 {"id":"goReply","type":"REPLY","config":{"from":"go"}},
                 {"id":"faq","type":"FAQ","config":{"knowledgeBaseIds":[]}},
                 {"id":"faqReply","type":"REPLY","config":{"from":"faq"}},
                 {"id":"search","type":"RETRIEVE","config":{"knowledgeBaseIds":[]}},
                 {"id":"model","type":"LLM","config":{"prompt":"回答要简短、直接。","inheritAgentPrompt":false,"useHistory":true,"evidence":"search"}},
                 {"id":"modelReply","type":"REPLY","config":{"from":"model"}},
                 {"id":"clarify","type":"REPLY","config":{"text":"请说要去的完整店名，或者直接问您想了解的事情。"}},
                 {"id":"unknown","type":"REPLY","config":{"text":"这个问题我暂时无法确认，请咨询服务台。"}},
                 {"id":"down","type":"REPLY","config":{"text":"服务暂时不可用，请稍后再试。"}},
                 {"id":"end","type":"END","config":{}}],
                "edges":[
                 {"from":"start","port":"next","to":"pending"},
                 {"from":"pending","port":"pending","to":"pick"},
                 {"from":"pending","port":"default","to":"intent"},
                 {"from":"pick","port":"found","to":"select"},
                 {"from":"pick","port":"missing","to":"intent"},
                 {"from":"pick","port":"error","to":"down"},
                 {"from":"select","port":"ok","to":"picked"},
                 {"from":"select","port":"error","to":"down"},
                 {"from":"picked","port":"next","to":"selectReply"},
                 {"from":"selectReply","port":"next","to":"end"},
                 {"from":"intent","port":"nav","to":"go"},
                 {"from":"intent","port":"ask","to":"faq"},
                 {"from":"intent","port":"unknown","to":"clarify"},
                 {"from":"intent","port":"error","to":"down"},
                 {"from":"go","port":"ok","to":"state"},
                 {"from":"go","port":"error","to":"down"},
                 {"from":"state","port":"many","to":"keep"},
                 {"from":"state","port":"default","to":"clear"},
                 {"from":"keep","port":"next","to":"list"},
                 {"from":"list","port":"next","to":"listReply"},
                 {"from":"listReply","port":"next","to":"end"},
                 {"from":"clear","port":"next","to":"goReply"},
                 {"from":"goReply","port":"next","to":"end"},
                 {"from":"faq","port":"hit","to":"faqReply"},
                 {"from":"faq","port":"miss","to":"search"},
                 {"from":"faq","port":"error","to":"down"},
                 {"from":"search","port":"found","to":"model"},
                 {"from":"search","port":"empty","to":"unknown"},
                 {"from":"search","port":"error","to":"down"},
                 {"from":"model","port":"next","to":"modelReply"},
                 {"from":"model","port":"error","to":"down"},
                 {"from":"faqReply","port":"next","to":"end"},
                 {"from":"modelReply","port":"next","to":"end"},
                 {"from":"clarify","port":"next","to":"end"},
                 {"from":"unknown","port":"next","to":"end"},
                 {"from":"down","port":"next","to":"end"}],
                "layout":{"start":[0,360],"pending":[240,360],"pick":[500,200],"select":[760,100],"picked":[1020,60],
                          "selectReply":[1280,60],"intent":[500,460],"go":[760,300],"state":[1020,300],"keep":[1280,240],
                          "list":[1540,240],"listReply":[1800,240],"clear":[1280,400],"goReply":[1540,400],
                          "faq":[760,600],"faqReply":[1020,520],"search":[1020,660],"model":[1280,640],
                          "modelReply":[1540,640],"clarify":[760,820],"unknown":[1280,800],"down":[1540,880],"end":[2060,360]}}
                """);
    }

    private static WorkflowException bad(String message) {
        return new WorkflowException(HttpStatus.BAD_REQUEST, message);
    }

    private static WorkflowException notFound(String message) {
        return new WorkflowException(HttpStatus.NOT_FOUND, message);
    }
}
