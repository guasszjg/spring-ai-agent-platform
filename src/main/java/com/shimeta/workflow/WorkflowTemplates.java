package com.shimeta.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.security.CurrentActor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 工作流模板库。模板里不存具体的知识库、工具和模型通道，只留空位：
 * 节点配置里的 kbLabel、toolLabel 决定哪些节点共用一个空位。用模板时把空位填上。
 */
@Service
@Transactional
public class WorkflowTemplates {

    public static final Set<String> CATEGORIES = Set.of("客服问答", "导购问路", "会员营销", "信息收集", "售后服务",
            "自动任务", "智能体协作", "通用");
    static final String KNOWLEDGE = "knowledge";
    static final String TOOL = "tool";
    static final String AGENT = "agent";
    static final String WORKFLOW = "workflow";
    private static final java.util.regex.Pattern ENV_REF =
            java.util.regex.Pattern.compile("\\{\\{\\s*env\\.([A-Za-z0-9_]{1,40})\\s*}}");

    /** 用模板时要填的空位 */
    public record Slot(String key, String kind, String label, List<String> params) {
    }

    /**
     * @param envs  流程里用到的环境变量，建好后要在编辑器「环境变量」里填
     * @param guide 上线前要做的事，一行一条
     */
    public record View(String id, String name, String description, String category, String icon, boolean builtin,
                       WorkflowDefinition definition, List<Slot> slots, List<String> envs, List<String> guide) {
    }

    record Builtin(String id, String name, String description, String category, String icon, String definition,
                           List<String> guide) {
        Builtin(String id, String name, String description, String category, String icon, String definition) {
            this(id, name, description, category, icon, definition, List.of());
        }
    }

    private final WorkflowTemplateRepository repository;
    private final WorkflowService workflows;
    private final ObjectMapper json = new ObjectMapper();

    public WorkflowTemplates(WorkflowTemplateRepository repository, WorkflowService workflows) {
        this.repository = repository;
        this.workflows = workflows;
    }

    @Transactional(readOnly = true)
    public List<View> list(CurrentActor actor) {
        WorkflowService.requireEditor(actor);
        List<View> views = new ArrayList<>(builtins().stream().map(b -> view(b.id(), b.name(), b.description(),
                b.category(), b.icon(), true, parse(b.definition()), b.guide())).toList());
        repository.findByOwnerIdOrderByCreatedAtDesc(actor.getUserId()).forEach(t -> views.add(view(t.getId(),
                t.getName(), t.getDescription(), t.getCategory(), t.getIcon(), false, parse(t.getDefinition()), List.of())));
        return views;
    }

    /** 填好空位，建成一个新工作流 */
    public WorkflowService.Detail use(CurrentActor actor, String templateId, String name, String icon,
                                      Map<String, Object> values) {
        View template = list(actor).stream().filter(v -> v.id().equals(templateId)).findFirst()
                .orElseThrow(() -> new WorkflowException(HttpStatus.NOT_FOUND, "模板不存在"));
        Map<String, Object> given = values == null ? Map.of() : values;
        for (Slot slot : template.slots()) {
            Object value = given.get(slot.key());
            boolean filled = KNOWLEDGE.equals(slot.kind())
                    ? value instanceof List<?> l && !l.isEmpty()
                    : value instanceof String s && !s.isBlank();
            if (!filled) {
                throw new WorkflowException(HttpStatus.BAD_REQUEST, "请选好「" + slot.label() + "」");
            }
        }
        return workflows.createFrom(actor, name, template.description(),
                icon != null ? icon : template.icon(), fill(template.definition(), given));
    }

    /** 把填好的空位放回节点；没填的保持空白 */
    private static WorkflowDefinition fill(WorkflowDefinition def, Map<String, Object> values) {
        List<WorkflowDefinition.Node> nodes = def.nodes().stream().map(n -> {
            String key = slotKey(n);
            Object value = key == null ? null : values.get(key);
            if (value == null) {
                return n;
            }
            Map<String, Object> config = new LinkedHashMap<>(n.config());
            config.put(key.startsWith(KNOWLEDGE) ? "knowledgeBaseIds" : key.startsWith(AGENT) ? "agentId"
                    : key.startsWith(WORKFLOW) ? "workflowId" : "tool", value);
            return new WorkflowDefinition.Node(n.id(), n.type(), config);
        }).toList();
        return new WorkflowDefinition(1, nodes, def.edges(), def.layout());
    }

    public static final String FILE_TYPE = "agentmatrix.workflow";

    /** 导出 / 导入的文件内容。不带知识库、工具、模型、请求头和机器人地址，环境变量也不带 */
    public record FlowFile(String type, Integer format, String name, String description, String icon,
                           WorkflowDefinition definition) {
    }

    public FlowFile export(CurrentActor actor, String workflowId) {
        WorkflowService.Detail source = workflows.detail(actor, workflowId);
        return new FlowFile(FILE_TYPE, 1, source.name(), source.description(), source.icon(), strip(source.definition()));
    }

    /** 读文件，返回要填的空位 */
    public View preview(CurrentActor actor, FlowFile file) {
        WorkflowService.requireEditor(actor);
        WorkflowDefinition def = imported(file);
        return view("", file.name(), file.description(), "通用", file.icon(), false, def, List.of());
    }

    public WorkflowService.Detail importFile(CurrentActor actor, FlowFile file, String name,
                                             Map<String, Object> values) {
        WorkflowService.requireEditor(actor);
        String icon = file != null && file.icon() != null && WorkflowService.ICONS.contains(file.icon()) ? file.icon() : null;
        WorkflowDefinition def = fill(imported(file), values == null ? Map.of() : values);
        return workflows.createFrom(actor, name == null || name.isBlank() ? file.name() : name, file.description(),
                icon, def);
    }

    /** 文件是外来内容：类型、节点都要查，并再清一遍资源和密钥字段 */
    private WorkflowDefinition imported(FlowFile file) {
        if (file == null || !FILE_TYPE.equals(file.type()) || file.format() == null || file.format() != 1) {
            throw new WorkflowException(HttpStatus.BAD_REQUEST, "这不是工作流导出文件");
        }
        WorkflowDefinition def = file.definition();
        if (def == null || def.nodes() == null || def.edges() == null || def.nodes().isEmpty()
                || def.nodes().size() > WorkflowValidator.MAX_NODES || def.edges().size() > WorkflowService.MAX_EDGES
                || def.nodes().stream().anyMatch(n -> n == null || n.id() == null || n.type() == null || n.config() == null)
                || def.edges().stream().anyMatch(e -> e == null || e.from() == null || e.to() == null)) {
            throw new WorkflowException(HttpStatus.BAD_REQUEST, "文件里的流程不完整或超出大小限制");
        }
        return strip(def);
    }

    /** 把一个工作流的草稿存成自己的模板 */
    public View save(CurrentActor actor, String workflowId, String name, String description, String category) {
        WorkflowService.Detail source = workflows.detail(actor, workflowId);
        String title = name == null ? "" : name.strip();
        if (title.isEmpty() || title.length() > 100) {
            throw new WorkflowException(HttpStatus.BAD_REQUEST, "模板名称不能为空，最多 100 字");
        }
        String kind = category != null && CATEGORIES.contains(category) ? category : "通用";
        WorkflowDefinition blank = strip(source.definition());
        String text = description == null || description.isBlank() ? source.description()
                : description.strip().substring(0, Math.min(500, description.strip().length()));
        WorkflowTemplate saved = repository.save(new WorkflowTemplate(UUID.randomUUID().toString(), actor.getUserId(),
                title, text, kind, source.icon(), write(blank)));
        return view(saved.getId(), saved.getName(), saved.getDescription(), kind, saved.getIcon(), false, blank, List.of());
    }

    public void delete(CurrentActor actor, String templateId) {
        WorkflowService.requireEditor(actor);
        WorkflowTemplate template = repository.findById(templateId).orElse(null);
        if (template == null || !template.getOwnerId().equals(actor.getUserId()) && !actor.isSuperAdmin()) {
            throw new WorkflowException(HttpStatus.NOT_FOUND, "模板不存在或是平台自带的");
        }
        repository.delete(template);
    }

    /** 去掉知识库、工具和模型通道。原来选得一样的节点归到同一个空位 */
    static WorkflowDefinition strip(WorkflowDefinition def) {
        Map<List<String>, String> knowledge = new LinkedHashMap<>();
        List<WorkflowDefinition.Node> nodes = def.nodes().stream().map(n -> {
            Map<String, Object> config = new LinkedHashMap<>(n.config());
            config.remove("providerId");
            // 机器人地址带密钥，不进模板
            config.remove("webhook");
            // 请求头里常带密钥
            config.remove("headers");
            config.remove("model");
            if (WorkflowDefinition.FAQ.equals(n.type()) || WorkflowDefinition.RETRIEVE.equals(n.type())
                    || WorkflowDefinition.ENTITY.equals(n.type())) {
                List<String> ids = WorkflowResources.knowledgeBaseIds(n);
                if (!ids.isEmpty()) {
                    config.put("kbLabel", knowledge.computeIfAbsent(ids.stream().sorted().toList(),
                            k -> knowledge.isEmpty() ? "知识库" : "知识库 " + (knowledge.size() + 1)));
                }
                config.put("knowledgeBaseIds", List.of());
            } else if (WorkflowDefinition.TOOL.equals(n.type())) {
                if (config.get("tool") instanceof String tool && !tool.isBlank() && !config.containsKey("toolLabel")) {
                    config.put("toolLabel", "工具：" + tool.substring(tool.lastIndexOf("__") < 0 ? 0 : tool.lastIndexOf("__") + 2));
                }
                config.put("tool", "");
            } else if (WorkflowDefinition.AGENT.equals(n.type())) {
                // 智能体和子流程是自己账号下的，换个账号用不了
                config.putIfAbsent("agentLabel", "智能体：" + n.id());
                config.put("agentId", "");
            } else if (WorkflowDefinition.SUBFLOW.equals(n.type())) {
                config.putIfAbsent("workflowLabel", "工作流：" + n.id());
                config.put("workflowId", "");
            }
            return new WorkflowDefinition.Node(n.id(), n.type(), config);
        }).toList();
        return new WorkflowDefinition(1, nodes, def.edges(), def.layout());
    }

    /** 流程里引用的环境变量名，按出现顺序 */
    static List<String> envs(WorkflowDefinition def) {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher m = ENV_REF.matcher(String.valueOf(def.nodes()));
        while (m.find()) {
            names.add(m.group(1));
        }
        return List.copyOf(names);
    }

    /** 这个节点要不要填空位：知识库节点和没选工具的工具节点 */
    private static String slotKey(WorkflowDefinition.Node n) {
        if (WorkflowDefinition.FAQ.equals(n.type()) || WorkflowDefinition.RETRIEVE.equals(n.type())
                    || WorkflowDefinition.ENTITY.equals(n.type())) {
            return KNOWLEDGE + ":" + label(n, "kbLabel", "知识库");
        }
        if (WorkflowDefinition.TOOL.equals(n.type())) {
            return TOOL + ":" + label(n, "toolLabel", "工具：" + n.id());
        }
        if (WorkflowDefinition.AGENT.equals(n.type()) && !(n.config().get("agentId") instanceof String a && !a.isBlank())) {
            return AGENT + ":" + label(n, "agentLabel", "智能体：" + n.id());
        }
        if (WorkflowDefinition.SUBFLOW.equals(n.type())
                && !(n.config().get("workflowId") instanceof String w && !w.isBlank())) {
            return WORKFLOW + ":" + label(n, "workflowLabel", "工作流：" + n.id());
        }
        return null;
    }

    private static String label(WorkflowDefinition.Node n, String key, String fallback) {
        return n.config().get(key) instanceof String s && !s.isBlank() ? s : fallback;
    }

    private static View view(String id, String name, String description, String category, String icon,
                             boolean builtin, WorkflowDefinition def, List<String> guide) {
        Map<String, Slot> slots = new LinkedHashMap<>();
        for (WorkflowDefinition.Node n : def.nodes()) {
            String key = slotKey(n);
            if (key != null) {
                List<String> params = n.config().get("args") instanceof Map<?, ?> args
                        ? args.keySet().stream().map(String::valueOf).toList() : List.of();
                slots.putIfAbsent(key, new Slot(key, key.substring(0, key.indexOf(':')),
                        key.substring(key.indexOf(':') + 1), params));
            }
        }
        return new View(id, name, description, category, icon, builtin, def, List.copyOf(slots.values()), envs(def),
                guide == null ? List.of() : guide);
    }

    private WorkflowDefinition parse(String text) {
        try {
            return json.readValue(text, WorkflowDefinition.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("模板已损坏", e);
        }
    }

    private String write(WorkflowDefinition def) {
        try {
            return json.writeValueAsString(def);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("模板存不下来", e);
        }
    }

    private List<Builtin> builtins() {
        List<String> kbGuide = List.of("知识库里准备好常见问题（FAQ）和资料文档", "试运行问几句常见问题，确认回答对了再上线");
        return List.of(
                new Builtin("member", "会员问答", "先查 FAQ 直接回标准答案，没有再查知识库让模型回答", "客服问答", "chat",
                        write(workflows.member()), kbGuide),
                new Builtin("triage", "智能客服分流", "按意图分流：投诉转人工提示，咨询走 FAQ 和知识库", "客服问答", "headset", TRIAGE,
                        kbGuide),
                new Builtin("navigation", "商场问路与咨询", "问路调导航工具，多个结果能接着说「第二个」；咨询走知识库", "导购问路", "route",
                        write(workflows.navigation()), List.of("先在「工具」里接好导航服务", "终端凭证绑定设备号，起点才准")),
                new Builtin("activity", "活动咨询", "回答会员活动和优惠问题，查不到不编", "会员营销", "gift", ACTIVITY, kbGuide),
                new Builtin("parking", "停车缴费查询", "从话里认出车牌号，调接口查停车费用", "信息收集", "car", PARKING,
                        List.of("先在「工具」里接好停车查询服务，参数 query 收车牌号")),
                new Builtin("booking", "预约登记", "分几轮问手机号和日期，问齐了再提交", "信息收集", "ticket", BOOKING,
                        List.of("先在「工具」里接好预约提交服务，参数 query 收手机号和日期")),
                ProWorkflowTemplates.FOLLOWUP, ProWorkflowTemplates.SHOPS, ProWorkflowTemplates.REPAIR,
                ProWorkflowTemplates.ORDER, ProWorkflowTemplates.LOGISTICS, ProWorkflowTemplates.FEEDBACK,
                ProWorkflowTemplates.EXPERTS, ProWorkflowTemplates.HUB, ProWorkflowTemplates.DAILY,
                new Builtin("blank", "空白流程", "只有开始和结束，自己搭", "通用", "flow", write(WorkflowService.blank())));

    }

    private static final String TRIAGE = """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"intent","type":"CLASSIFY","config":{"intents":[
                {"port":"human","description":"投诉、不满意、要找人工客服"},
                {"port":"ask","description":"咨询产品、服务、规则、营业时间等问题"}]}},
             {"id":"human","type":"REPLY","config":{"text":"已记录您的问题，人工客服会尽快联系您。也可以直接到服务台。"}},
             {"id":"faq","type":"FAQ","config":{"knowledgeBaseIds":[]}},
             {"id":"faqReply","type":"REPLY","config":{"from":"faq"}},
             {"id":"search","type":"RETRIEVE","config":{"knowledgeBaseIds":[]}},
             {"id":"model","type":"LLM","config":{"prompt":"你是客服。回答要简短、礼貌。","inheritAgentPrompt":false,"useHistory":true,"evidence":"search"}},
             {"id":"modelReply","type":"REPLY","config":{"from":"model"}},
             {"id":"unknown","type":"REPLY","config":{"text":"这个问题我暂时答不上来，回复“人工”可以转人工客服。"}},
             {"id":"down","type":"REPLY","config":{"text":"服务暂时不可用，请稍后再试。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"intent"},
             {"from":"intent","port":"human","to":"human"},
             {"from":"intent","port":"ask","to":"faq"},
             {"from":"intent","port":"unknown","to":"faq"},
             {"from":"intent","port":"error","to":"down"},
             {"from":"faq","port":"hit","to":"faqReply"},
             {"from":"faq","port":"miss","to":"search"},
             {"from":"faq","port":"error","to":"down"},
             {"from":"search","port":"found","to":"model"},
             {"from":"search","port":"empty","to":"unknown"},
             {"from":"search","port":"error","to":"down"},
             {"from":"model","port":"next","to":"modelReply"},
             {"from":"model","port":"error","to":"down"},
             {"from":"human","port":"next","to":"end"},
             {"from":"faqReply","port":"next","to":"end"},
             {"from":"modelReply","port":"next","to":"end"},
             {"from":"unknown","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,260],"intent":[240,260],"human":[520,0],"faq":[520,260],"faqReply":[780,120],
                      "search":[780,320],"model":[1040,240],"modelReply":[1300,240],"unknown":[1040,420],
                      "down":[1040,560],"end":[1560,260]}}
            """;

    private static final String ACTIVITY = """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"faq","type":"FAQ","config":{"knowledgeBaseIds":[]}},
             {"id":"faqReply","type":"REPLY","config":{"from":"faq"}},
             {"id":"search","type":"RETRIEVE","config":{"knowledgeBaseIds":[]}},
             {"id":"model","type":"LLM","config":{"prompt":"你在回答会员活动问题。只说资料里有的活动、时间和条件，分点写，简短。","inheritAgentPrompt":false,"useHistory":true,"evidence":"search"}},
             {"id":"modelReply","type":"REPLY","config":{"from":"model"}},
             {"id":"none","type":"REPLY","config":{"text":"暂时没有查到相关活动，请留意商场公告或咨询服务台。"}},
             {"id":"down","type":"REPLY","config":{"text":"服务暂时不可用，请稍后再试。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"faq"},
             {"from":"faq","port":"hit","to":"faqReply"},
             {"from":"faq","port":"miss","to":"search"},
             {"from":"faq","port":"error","to":"down"},
             {"from":"search","port":"found","to":"model"},
             {"from":"search","port":"empty","to":"none"},
             {"from":"search","port":"error","to":"down"},
             {"from":"model","port":"next","to":"modelReply"},
             {"from":"model","port":"error","to":"down"},
             {"from":"faqReply","port":"next","to":"end"},
             {"from":"modelReply","port":"next","to":"end"},
             {"from":"none","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,220],"faq":[260,220],"faqReply":[540,40],"search":[540,260],"model":[820,180],
                      "modelReply":[1100,180],"none":[820,360],"down":[820,500],"end":[1380,220]}}
            """;

    private static final String PARKING = """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"plate","type":"EXTRACT","config":{"fields":[{"name":"plate","kind":"plate"}]}},
             {"id":"query","type":"TOOL","config":{"tool":"","toolLabel":"停车费查询工具","args":{"query":"{{plate.data.plate}}"}}},
             {"id":"result","type":"REPLY","config":{"from":"query"}},
             {"id":"ask","type":"REPLY","config":{"text":"请告诉我车牌号，例如 京A12345。"}},
             {"id":"down","type":"REPLY","config":{"text":"查询服务暂时不可用，请到服务台处理。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"plate"},
             {"from":"plate","port":"found","to":"query"},
             {"from":"plate","port":"missing","to":"ask"},
             {"from":"plate","port":"error","to":"down"},
             {"from":"query","port":"ok","to":"result"},
             {"from":"query","port":"error","to":"down"},
             {"from":"result","port":"next","to":"end"},
             {"from":"ask","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,160],"plate":[240,160],"query":[500,80],"result":[760,60],"ask":[500,260],
                      "down":[760,220],"end":[1020,160]}}
            """;

    private static final String BOOKING = """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"known","type":"BRANCH","config":{"cases":[{"port":"havePhone","left":{"from":"session","field":"phone"},"op":"notEmpty"}]}},
             {"id":"phone","type":"EXTRACT","config":{"fields":[{"name":"phone","kind":"phone"}]}},
             {"id":"keep","type":"SET","config":{"name":"phone","action":"set","value":"{{phone.data.phone}}","minutes":30}},
             {"id":"askDate","type":"REPLY","config":{"text":"好的。请问预约哪一天？例如 明天 或 2026-01-05。"}},
             {"id":"askPhone","type":"REPLY","config":{"text":"要预约的话，请先留下您的手机号。"}},
             {"id":"date","type":"EXTRACT","config":{"fields":[{"name":"date","kind":"date"}]}},
             {"id":"submit","type":"TOOL","config":{"tool":"","toolLabel":"预约提交工具","args":{"query":"预约 手机 {{session.phone}} 日期 {{date.data.date}}"}}},
             {"id":"clear","type":"SET","config":{"name":"phone","action":"clear"}},
             {"id":"done","type":"REPLY","config":{"text":"预约已提交，日期 {{date.data.date}}。到时见。"}},
             {"id":"askDateAgain","type":"REPLY","config":{"text":"请告诉我预约日期，例如 明天 或 2026-01-05。"}},
             {"id":"down","type":"REPLY","config":{"text":"预约服务暂时不可用，请到服务台登记。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"known"},
             {"from":"known","port":"havePhone","to":"date"},
             {"from":"known","port":"default","to":"phone"},
             {"from":"phone","port":"found","to":"keep"},
             {"from":"phone","port":"missing","to":"askPhone"},
             {"from":"phone","port":"error","to":"down"},
             {"from":"keep","port":"next","to":"askDate"},
             {"from":"date","port":"found","to":"submit"},
             {"from":"date","port":"missing","to":"askDateAgain"},
             {"from":"date","port":"error","to":"down"},
             {"from":"submit","port":"ok","to":"clear"},
             {"from":"submit","port":"error","to":"down"},
             {"from":"clear","port":"next","to":"done"},
             {"from":"askDate","port":"next","to":"end"},
             {"from":"askPhone","port":"next","to":"end"},
             {"from":"done","port":"next","to":"end"},
             {"from":"askDateAgain","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,300],"known":[240,300],"phone":[500,460],"keep":[760,420],"askDate":[1020,420],
                      "askPhone":[760,580],"date":[500,140],"submit":[760,80],"clear":[1020,60],"done":[1280,60],
                      "askDateAgain":[760,240],"down":[1020,240],"end":[1540,300]}}
            """;
}
