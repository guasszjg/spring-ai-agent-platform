package com.shimeta.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.PageResult;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.OwnerNameResolver;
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
    public record Summary(String id, String name, String description, String icon, String status, String ownerId,
                          String ownerName, long revision, Integer latestVersion, boolean unpublished,
                          String releaseState, Integer onlineVersion, LocalDateTime updatedAt, String access) {
    }

    /** 列表页顶部的数字 */
    public record Stats(long total, long online, long changed, long archived) {
    }

    public record Detail(String id, String name, String description, String icon, String status, long revision,
                         WorkflowDefinition definition, Integer latestVersion, boolean unpublished,
                         String releaseState, Integer onlineVersion, long releaseRevision, LocalDateTime updatedAt,
                         String access) {
    }

    public record VersionInfo(String id, int version, String note, String publishedByName, LocalDateTime publishedAt,
                              boolean online) {
    }

    public record LogInfo(String action, Integer fromVersion, Integer toVersion, String reason, String actorName,
                          LocalDateTime at) {
    }

    private final WorkflowRecordRepository workflows;
    private final WorkflowVersionRepository versions;
    private final WorkflowReleaseLogRepository logs;
    private final WorkflowValidator validator;
    private final OwnerNameResolver names;
    private final ObjectMapper json = new ObjectMapper();
    private final WorkflowResources resources;

    public WorkflowService(WorkflowRecordRepository workflows, WorkflowVersionRepository versions,
                           WorkflowReleaseLogRepository logs, WorkflowValidator validator, OwnerNameResolver names,
                           WorkflowResources resources) {
        this.resources = resources;
        this.workflows = workflows;
        this.versions = versions;
        this.logs = logs;
        this.validator = validator;
        this.names = names;
    }

    // ==================== 资产 ====================

    @Transactional(readOnly = true)
    public PageResult<Summary> list(CurrentActor actor, String keyword, String status, int page, int size) {
        requireEditor(actor);
        String word = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        String wanted = WorkflowRecord.ARCHIVED.equals(status) ? WorkflowRecord.ARCHIVED : WorkflowRecord.ACTIVE;
        List<WorkflowRecord> found = visible(actor).stream()
                .filter(w -> wanted.equals(w.getStatus()))
                .filter(w -> word.isEmpty() || w.getName().toLowerCase(Locale.ROOT).contains(word))
                .sorted(Comparator.comparing(WorkflowRecord::getUpdatedAt).reversed())
                .collect(Collectors.toList());
        int safeSize = Math.max(1, Math.min(50, size));
        int safePage = Math.max(1, page);
        List<WorkflowRecord> slice = found.stream().skip((long) (safePage - 1) * safeSize).limit(safeSize).toList();
        Map<String, String> owners = names.usernames(slice.stream().map(WorkflowRecord::getOwnerId).collect(Collectors.toSet()));
        List<Summary> rows = slice.stream().map(w -> {
            WorkflowVersion latest = versions.findFirstByWorkflowIdAndDeletedFalseOrderByVersionNoDesc(w.getId()).orElse(null);
            return new Summary(w.getId(), w.getName(), w.getDescription(), w.getIcon(), w.getStatus(), w.getOwnerId(),
                    OwnerNameResolver.lookup(owners, w.getOwnerId()), w.getRevision(),
                    latest == null ? null : latest.getVersionNo(), unpublished(w, latest),
                    w.getReleaseState(), onlineNo(w), w.getUpdatedAt(), level(actor, w).name());
        }).toList();
        return new PageResult<>(rows, found.size(), safePage, safeSize);
    }

    @Transactional(readOnly = true)
    public Stats stats(CurrentActor actor) {
        requireEditor(actor);
        List<WorkflowRecord> all = visible(actor);
        List<WorkflowRecord> active = all.stream().filter(w -> WorkflowRecord.ACTIVE.equals(w.getStatus())).toList();
        long changed = active.stream().filter(w -> unpublished(w,
                versions.findFirstByWorkflowIdAndDeletedFalseOrderByVersionNoDesc(w.getId()).orElse(null))).count();
        return new Stats(active.size(),
                active.stream().filter(w -> WorkflowRecord.ONLINE.equals(w.getReleaseState())).count(),
                changed, all.size() - active.size());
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
        WorkflowRecord record = readable(actor, id);
        return detail(record, actor);
    }

    public Detail update(CurrentActor actor, String id, String name, String description, String status) {
        return update(actor, id, name, description, status, null);
    }

    public Detail update(CurrentActor actor, String id, String name, String description, String status, String icon) {
        WorkflowRecord record = locked(actor, id, status == null ? WorkflowAccess.Level.EDIT : WorkflowAccess.Level.OWNER);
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
            if (WorkflowRecord.ARCHIVED.equals(status) && WorkflowRecord.ONLINE.equals(record.getReleaseState())) {
                throw new WorkflowException(HttpStatus.CONFLICT, "工作流还在线上，先下线再归档");
            }
            record.setStatus(status);
        }
        record.setUpdatedAt(LocalDateTime.now());
        return detail(workflows.save(record), actor);
    }

    /** 允许保存没连完的图；修订号对不上返回 409 */
    public Detail saveDraft(CurrentActor actor, String id, Long revision, WorkflowDefinition definition) {
        WorkflowRecord record = editable(actor, id);
        if (revision == null || revision != record.getRevision()) {
            throw new WorkflowException(HttpStatus.CONFLICT, "草稿已被别处修改，请重新加载或另存副本");
        }
        resources.checkDraft(definition, resourceActor(actor, record));
        record.setDraft(write(definition));
        record.setRevision(record.getRevision() + 1);
        record.setUpdatedAt(LocalDateTime.now());
        return detail(workflows.save(record), actor);
    }

    /** 连版本一起删掉；还有智能体在用时不能删。绑定切换记录保留备查 */
    public void delete(CurrentActor actor, String id) {
        WorkflowRecord record = locked(actor, id, WorkflowAccess.Level.OWNER);
        if (WorkflowRecord.ONLINE.equals(record.getReleaseState())) {
            throw new WorkflowException(HttpStatus.CONFLICT, "工作流还在线上，先下线再删除");
        }
        versions.deleteAll(versions.findByWorkflowIdOrderByVersionNoDesc(id));
        workflows.delete(record);
        if (access != null) {
            access.removeAll(id);
        }
    }

    // ==================== 权限和协作 ====================

    private WorkflowAccess access;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAccess(WorkflowAccess access) {
        this.access = access;
    }

    private WorkflowAccess.Level level(CurrentActor actor, WorkflowRecord record) {
        if (actor.isSuperAdmin() || record.getOwnerId().equals(actor.getUserId())) {
            return WorkflowAccess.Level.OWNER;
        }
        return access == null ? null : access.level(actor, record);
    }

    private void require(CurrentActor actor, WorkflowRecord record, WorkflowAccess.Level need) {
        WorkflowAccess.Level has = level(actor, record);
        if (has == null) {
            throw notFound("工作流不存在");
        }
        if (has.compareTo(need) < 0) {
            throw new WorkflowException(HttpStatus.FORBIDDEN,
                    need == WorkflowAccess.Level.OWNER ? "权限不足：只有负责人能做这个操作" : "权限不足：你只能查看这个工作流");
        }
    }

    /** 控制器用：没达到要求就抛错 */
    @Transactional(readOnly = true)
    public void require(CurrentActor actor, String id, WorkflowAccess.Level need) {
        require(actor, readable(actor, id), need);
    }

    @Transactional(readOnly = true)
    public CurrentActor resourceActor(CurrentActor actor, String id) {
        return resourceActor(actor, readable(actor, id));
    }

    private CurrentActor resourceActor(CurrentActor actor, WorkflowRecord record) {
        return access == null ? actor : access.resourceActor(actor, record);
    }

    @Transactional(readOnly = true)
    public List<WorkflowAccess.Collaborator> collaborators(CurrentActor actor, String id) {
        require(actor, readable(actor, id), WorkflowAccess.Level.OWNER);
        return access.list(id);
    }

    public List<WorkflowAccess.Collaborator> share(CurrentActor actor, String id, String userId, String level) {
        WorkflowRecord record = locked(actor, id, WorkflowAccess.Level.OWNER);
        access.put(actor, record, userId, level);
        return access.list(id);
    }

    public List<WorkflowAccess.Collaborator> unshare(CurrentActor actor, String id, String userId) {
        locked(actor, id, WorkflowAccess.Level.OWNER);
        access.remove(id, userId);
        return access.list(id);
    }

    private List<WorkflowRecord> visible(CurrentActor actor) {
        if (actor.isSuperAdmin()) {
            return workflows.findAll();
        }
        List<WorkflowRecord> mine = new ArrayList<>(workflows.findByOwnerId(actor.getUserId()));
        if (access != null) {
            mine.addAll(workflows.findAllById(access.sharedWith(actor)));
        }
        return mine;
    }

    /** 版本对比；from / to 为空表示草稿 */
    @Transactional(readOnly = true)
    public WorkflowDiff.Result diff(CurrentActor actor, String id, String from, String to) {
        WorkflowRecord record = readable(actor, id);
        return WorkflowDiff.compare(definitionOf(record, from), definitionOf(record, to));
    }

    private WorkflowDefinition definitionOf(WorkflowRecord record, String versionId) {
        return parse(versionId == null || versionId.isBlank() ? record.getDraft()
                : version(record.getId(), versionId).getDefinition());
    }

    // ==================== 版本 ====================

    /** 发布指定修订的草稿。同一修订重复发布返回已有版本 */
    public VersionInfo publish(CurrentActor actor, String id, Long revision, String note) {
        WorkflowRecord record = editable(actor, id);
        if (revision == null || revision != record.getRevision()) {
            throw new WorkflowException(HttpStatus.CONFLICT, "草稿已经变了，请重新加载后再发布");
        }
        WorkflowVersion latest = versions.findFirstByWorkflowIdOrderByVersionNoDesc(id).orElse(null);
        if (latest != null && !latest.isDeleted() && latest.getSourceRevision() == record.getRevision()) {
            return info(latest, names.username(latest.getPublishedBy()), latest.getId().equals(record.getOnlineVersionId()));
        }
        List<WorkflowValidator.Issue> issues = new ArrayList<>(validator.validate(parse(record.getDraft())));
        issues.addAll(resources.issues(parse(record.getDraft()), resourceActor(actor, record)));
        if (!issues.isEmpty()) {
            throw bad("还有 " + issues.size() + " 个问题，不能发布：" + issues.get(0).message());
        }
        WorkflowVersion version = versions.save(new WorkflowVersion(UUID.randomUUID().toString(), id,
                latest == null ? 1 : latest.getVersionNo() + 1, record.getDraft(), record.getRevision(),
                text(note, 200), actor.getUserId()));
        return info(version, actor.getUsername(), false);
    }

    @Transactional(readOnly = true)
    public List<VersionInfo> versions(CurrentActor actor, String id) {
        WorkflowRecord record = readable(actor, id);
        List<WorkflowVersion> list = versions.findByWorkflowIdOrderByVersionNoDesc(id).stream()
                .filter(v -> !v.isDeleted()).toList();
        Map<String, String> publishers = names.usernames(list.stream().map(WorkflowVersion::getPublishedBy)
                .filter(Objects::nonNull).collect(Collectors.toSet()));
        boolean live = WorkflowRecord.ONLINE.equals(record.getReleaseState());
        return list.stream().map(v -> info(v, OwnerNameResolver.lookup(publishers, v.getPublishedBy()),
                live && v.getId().equals(record.getOnlineVersionId()))).toList();
    }

    /** 删除一个版本。正在线上的不能删；版本号不回收 */
    public void deleteVersion(CurrentActor actor, String id, String versionId) {
        WorkflowRecord record = editable(actor, id);
        require(actor, record, WorkflowAccess.Level.OWNER);
        WorkflowVersion target = version(id, versionId);
        if (WorkflowRecord.ONLINE.equals(record.getReleaseState()) && target.getId().equals(record.getOnlineVersionId())) {
            throw new WorkflowException(HttpStatus.CONFLICT, "这个版本正在线上，先切换或下线再删除");
        }
        if (rules != null && rules.isCanary(id, versionId)) {
            throw new WorkflowException(HttpStatus.CONFLICT, "这个版本正在灰度，先停止灰度再删除");
        }
        target.markDeleted();
        versions.save(target);
    }

    // ==================== 上线 ====================

    private WorkflowRuleService rules;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRules(WorkflowRuleService rules) {
        this.rules = rules;
    }

    /** 上线某个版本；已经在线时就是切换版本（回滚也走这里） */
    public Detail online(CurrentActor actor, String id, String versionId, Long releaseRevision, String reason) {
        WorkflowRecord record = editable(actor, id);
        require(actor, record, WorkflowAccess.Level.OWNER);
        checkRelease(record, releaseRevision);
        WorkflowVersion target = version(id, versionId);
        boolean live = WorkflowRecord.ONLINE.equals(record.getReleaseState());
        if (live && target.getId().equals(record.getOnlineVersionId())) {
            return detail(record, actor);
        }
        Integer from = live ? onlineNo(record) : null;
        if (rules != null) {
            rules.checkGate(id, target);
            rules.clearCanary(id);
        }
        record.release(target.getId(), WorkflowRecord.ONLINE);
        logs.save(new WorkflowReleaseLog(id, live ? "SWITCH" : "ONLINE", from, target.getVersionNo(), text(reason, 200),
                actor.getUserId(), actor.getUsername()));
        return detail(workflows.save(record), actor);
    }

    /** 下线后对外接口立即拒绝调用 */
    public Detail offline(CurrentActor actor, String id, Long releaseRevision, String reason) {
        WorkflowRecord record = locked(actor, id, WorkflowAccess.Level.OWNER);
        checkRelease(record, releaseRevision);
        if (!WorkflowRecord.ONLINE.equals(record.getReleaseState())) {
            throw new WorkflowException(HttpStatus.CONFLICT, "这个工作流没有在线上");
        }
        Integer from = onlineNo(record);
        record.release(record.getOnlineVersionId(), WorkflowRecord.OFFLINE);
        if (rules != null) {
            rules.clearCanary(id);
        }
        logs.save(new WorkflowReleaseLog(id, "OFFLINE", from, null, text(reason, 200), actor.getUserId(),
                actor.getUsername()));
        return detail(workflows.save(record), actor);
    }

    @Transactional(readOnly = true)
    public List<LogInfo> releases(CurrentActor actor, String id) {
        readable(actor, id);
        return logs.findTop200ByWorkflowIdOrderByCreatedAtDesc(id).stream().map(l -> new LogInfo(l.getAction(),
                l.getFromVersionNo(), l.getToVersionNo(), l.getReason(), l.getActorName(), l.getCreatedAt())).toList();
    }

    private static void checkRelease(WorkflowRecord record, Long revision) {
        if (revision == null || revision != record.getReleaseRevision()) {
            throw new WorkflowException(HttpStatus.CONFLICT, "别人刚刚改过上线状态，请刷新后再试");
        }
    }

    private Integer onlineNo(WorkflowRecord record) {
        if (!WorkflowRecord.ONLINE.equals(record.getReleaseState())) {
            return null;
        }
        return versions.findById(record.getOnlineVersionId()).map(WorkflowVersion::getVersionNo).orElse(null);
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

    private WorkflowRecord locked(CurrentActor actor, String id, WorkflowAccess.Level need) {
        requireEditor(actor);
        WorkflowRecord record = check(actor, workflows.lock(id).orElse(null));
        require(actor, record, need);
        return record;
    }

    private WorkflowRecord editable(CurrentActor actor, String id) {
        WorkflowRecord record = locked(actor, id, WorkflowAccess.Level.EDIT);
        if (WorkflowRecord.ARCHIVED.equals(record.getStatus())) {
            throw new WorkflowException(HttpStatus.CONFLICT, "工作流已归档，请先恢复");
        }
        return record;
    }

    private WorkflowRecord check(CurrentActor actor, WorkflowRecord record) {
        if (record == null || level(actor, record) == null) {
            throw notFound("工作流不存在");
        }
        return record;
    }

    private WorkflowVersion version(String workflowId, String versionId) {
        WorkflowVersion version = versionId == null ? null : versions.findById(versionId).orElse(null);
        if (version == null || version.isDeleted() || !version.getWorkflowId().equals(workflowId)) {
            throw bad("请选择这个工作流已发布的版本");
        }
        return version;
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
        return detail(workflows.save(record), actor);
    }

    private Detail detail(WorkflowRecord record, CurrentActor actor) {
        WorkflowVersion latest = versions.findFirstByWorkflowIdAndDeletedFalseOrderByVersionNoDesc(record.getId()).orElse(null);
        return new Detail(record.getId(), record.getName(), record.getDescription(), record.getIcon(), record.getStatus(),
                record.getRevision(), parse(record.getDraft()), latest == null ? null : latest.getVersionNo(),
                unpublished(record, latest), record.getReleaseState(), onlineNo(record), record.getReleaseRevision(),
                record.getUpdatedAt(), level(actor, record).name());
    }

    /** 只挪了节点位置也算有改动：修订号不同就提示未发布 */
    private static boolean unpublished(WorkflowRecord record, WorkflowVersion latest) {
        return latest == null || latest.getSourceRevision() != record.getRevision();
    }

    private static VersionInfo info(WorkflowVersion v, String publisher, boolean online) {
        return new VersionInfo(v.getId(), v.getVersionNo(), v.getNote(), publisher, v.getPublishedAt(), online);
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
