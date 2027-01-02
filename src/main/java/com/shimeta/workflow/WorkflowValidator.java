package com.shimeta.workflow;

import com.shimeta.workflow.WorkflowDefinition.Edge;
import com.shimeta.workflow.WorkflowDefinition.Node;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 图校验：只允许有向无环图，恰好一个开始，所有节点可达，所有分支都能走到结束。 */
@Component
public class WorkflowValidator {

    public static final int MAX_NODES = 40;
    static final int MAX_TEXT = 4000;
    static final Set<String> OPS = Set.of("eq", "ne", "contains", "gt", "lt", "empty", "notEmpty");
    static final Set<String> INPUT_TYPES = Set.of("string", "number", "boolean");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,40}");

    /** 一条校验问题：nodeId 为空表示整张图的问题 */
    public record Issue(String nodeId, String field, String code, String message) {
    }

    public List<Issue> validate(WorkflowDefinition def) {
        List<Issue> issues = new ArrayList<>();
        if (def == null) {
            issues.add(new Issue(null, null, "EMPTY", "流程为空"));
            return issues;
        }
        if (def.schemaVersion() == null || def.schemaVersion() != 1) {
            issues.add(new Issue(null, "schemaVersion", "SCHEMA", "不支持的流程格式版本"));
            return issues;
        }
        if (def.nodes().size() > MAX_NODES) {
            issues.add(new Issue(null, "nodes", "TOO_MANY", "节点最多 " + MAX_NODES + " 个"));
            return issues;
        }
        Map<String, Node> nodes = new LinkedHashMap<>();
        for (Node n : def.nodes()) {
            if (n == null || n.id() == null || !ID.matcher(n.id()).matches()
                    || WorkflowDefinition.SESSION.equals(n.id()) || "item".equals(n.id())
                    || WorkflowDefinition.ENV.equals(n.id())) {
                issues.add(new Issue(n == null ? null : n.id(), "id", "BAD_ID", "节点 ID 只能用字母、数字、下划线和横线"));
                continue;
            }
            if (nodes.putIfAbsent(n.id(), n) != null) {
                issues.add(new Issue(n.id(), "id", "DUPLICATE", "节点 ID 重复"));
            }
        }
        long starts = nodes.values().stream().filter(n -> WorkflowDefinition.START.equals(n.type())).count();
        if (starts != 1) {
            issues.add(new Issue(null, "nodes", "START_COUNT", "必须恰好有一个开始节点"));
        }
        if (nodes.values().stream().noneMatch(n -> WorkflowDefinition.END.equals(n.type()))) {
            issues.add(new Issue(null, "nodes", "NO_END", "至少要有一个结束节点"));
        }
        for (Node n : nodes.values()) {
            checkConfig(n, issues);
        }

        Map<String, Map<String, String>> out = new HashMap<>();
        Map<String, List<String>> in = new HashMap<>();
        for (Edge e : def.edges()) {
            if (e == null || !nodes.containsKey(e.from()) || !nodes.containsKey(e.to())) {
                issues.add(new Issue(e == null ? null : e.from(), "edges", "DANGLING", "连线指向了不存在的节点"));
                continue;
            }
            Node from = nodes.get(e.from());
            if (!ports(from).contains(e.port())) {
                issues.add(new Issue(e.from(), "edges", "BAD_PORT", "没有这个出口：" + e.port()));
                continue;
            }
            if (WorkflowDefinition.START.equals(nodes.get(e.to()).type())) {
                issues.add(new Issue(e.to(), "edges", "INTO_START", "开始节点不能有进来的连线"));
                continue;
            }
            if (out.computeIfAbsent(e.from(), k -> new LinkedHashMap<>()).putIfAbsent(e.port(), e.to()) != null) {
                issues.add(new Issue(e.from(), "edges", "PORT_TWICE", "每个出口只能连一条线：" + e.port()));
                continue;
            }
            in.computeIfAbsent(e.to(), k -> new ArrayList<>()).add(e.from());
        }
        for (Node n : nodes.values()) {
            for (String port : ports(n)) {
                if (!out.getOrDefault(n.id(), Map.of()).containsKey(port)) {
                    issues.add(new Issue(n.id(), "edges", "OPEN_PORT", "出口「" + port + "」还没有连线"));
                }
            }
        }
        if (!issues.isEmpty()) {
            return issues;
        }

        List<String> order = topologicalOrder(nodes, out, in);
        if (order.size() != nodes.size()) {
            issues.add(new Issue(null, "edges", "CYCLE", "流程里有环"));
            return issues;
        }
        String start = nodes.values().stream().filter(n -> WorkflowDefinition.START.equals(n.type())).findFirst()
                .orElseThrow().id();
        Set<String> reachable = new HashSet<>();
        Deque<String> todo = new ArrayDeque<>(List.of(start));
        while (!todo.isEmpty()) {
            String id = todo.pop();
            if (reachable.add(id)) {
                todo.addAll(out.getOrDefault(id, Map.of()).values());
            }
        }
        for (String id : nodes.keySet()) {
            if (!reachable.contains(id)) {
                issues.add(new Issue(id, null, "UNREACHABLE", "从开始节点走不到这里"));
            }
        }
        if (!issues.isEmpty()) {
            return issues;
        }
        // 必经节点（支配节点）：每条路径都经过的节点，变量只能引用它们
        Map<String, Set<String>> dom = new HashMap<>();
        // defined：到达某节点的每条路径上一定走过的「节点:出口」，变量只有走了成功出口才存在
        Map<String, Set<String>> defined = new HashMap<>();
        Set<String> replied = new HashSet<>();
        for (String id : order) {
            Set<String> common = null;
            boolean allReplied = true;
            for (String p : in.getOrDefault(id, List.of())) {
                if (common == null) {
                    common = new LinkedHashSet<>(dom.get(p));
                } else {
                    common.retainAll(dom.get(p));
                }
                allReplied &= replied.contains(p);
            }
            Set<String> d = common == null ? new LinkedHashSet<>() : common;
            Node n = nodes.get(id);
            boolean hasReply = WorkflowDefinition.REPLY.equals(n.type()) || WorkflowDefinition.HANDOFF.equals(n.type()) || !in.getOrDefault(id, List.of()).isEmpty() && allReplied;
            if (hasReply) {
                replied.add(id);
            }
            if (WorkflowDefinition.END.equals(n.type()) && !hasReply) {
                issues.add(new Issue(id, null, "END_WITHOUT_REPLY", "有的路径到结束时还没有回复内容"));
            }
            Set<String> ready = null;
            for (String p : in.getOrDefault(id, List.of())) {
                Set<String> via = null;
                for (Map.Entry<String, String> e : out.get(p).entrySet()) {
                    if (e.getValue().equals(id)) {
                        Set<String> one = new HashSet<>(defined.get(p));
                        one.add(p + ":" + e.getKey());
                        if (WorkflowDefinition.OPTIONS.equals(nodes.get(p).type())
                                || WorkflowDefinition.DEEP_RETRIEVE.equals(nodes.get(p).type()) && !"error".equals(e.getKey())) {
                            // 不管选了哪项，选的内容都有
                            one.add(p + ":*");
                        }
                        if (via == null) {
                            via = one;
                        } else {
                            via.retainAll(one);
                        }
                    }
                }
                if (ready == null) {
                    ready = via;
                } else {
                    ready.retainAll(via);
                }
            }
            Set<String> available = ready == null ? new HashSet<>() : ready;
            defined.put(id, available);
            checkReferences(n, available, nodes, issues);
            d.add(id);
            dom.put(id, d);
        }
        return issues;
    }

    /** 单节点调试：只看这一个节点的配置和开始节点的输入声明，不看连线 */
    public List<Issue> validateNode(WorkflowDefinition def, String nodeId) {
        List<Issue> issues = new ArrayList<>();
        if (def == null || def.schemaVersion() == null || def.schemaVersion() != 1 || def.nodes().size() > MAX_NODES) {
            issues.add(new Issue(null, null, "SCHEMA", "流程格式不对"));
            return issues;
        }
        List<Node> starts = def.nodes().stream()
                .filter(n -> n != null && WorkflowDefinition.START.equals(n.type())).toList();
        Node node = def.nodes().stream().filter(n -> n != null && n.id() != null && n.id().equals(nodeId))
                .findFirst().orElse(null);
        if (starts.size() != 1) {
            issues.add(new Issue(null, "nodes", "START_COUNT", "必须恰好有一个开始节点"));
        } else if (node == null) {
            issues.add(new Issue(nodeId, null, "NO_NODE", "没有这个节点"));
        } else {
            checkConfig(starts.get(0), issues);
            if (node != starts.get(0)) {
                checkConfig(node, issues);
            }
        }
        return issues;
    }

    /** 节点的出口。分支节点是各条件的出口加 default */
    static List<String> ports(Node n) {
        if (WorkflowDefinition.END.equals(n.type())) {
            return List.of();
        }
        if (WorkflowDefinition.FAQ.equals(n.type()) || WorkflowDefinition.ENTITY.equals(n.type())) {
            return List.of("hit", "miss", "error");
        }
        if (WorkflowDefinition.RETRIEVE.equals(n.type())) {
            return List.of("found", "empty", "error");
        }
        if (WorkflowDefinition.DEEP_RETRIEVE.equals(n.type())) {
            return List.of("complete", "partial", "empty", "error");
        }
        if (WorkflowDefinition.LLM.equals(n.type()) || WorkflowDefinition.TRANSFORM.equals(n.type())) {
            return List.of("next", "error");
        }
        if (WorkflowDefinition.TOOL.equals(n.type()) || WorkflowDefinition.HTTP.equals(n.type())
                || WorkflowDefinition.LOOP.equals(n.type()) || WorkflowDefinition.SUBFLOW.equals(n.type())
                || WorkflowDefinition.AGENT.equals(n.type())) {
            return List.of("ok", "error");
        }
        if (WorkflowDefinition.EXTRACT.equals(n.type())) {
            return List.of("found", "missing", "error");
        }
        if (WorkflowDefinition.CLASSIFY.equals(n.type())) {
            List<String> ports = new ArrayList<>();
            for (Map<?, ?> c : items(n, "intents")) {
                if (c.get("port") instanceof String s && !s.isBlank() && !ports.contains(s)) {
                    ports.add(s);
                }
            }
            ports.add("unknown");
            ports.add("error");
            return ports;
        }
        if (WorkflowDefinition.FORM.equals(n.type())) {
            return List.of("done", "cancel");
        }
        if (WorkflowDefinition.OPTIONS.equals(n.type())) {
            return items(n, "options").stream().map(o -> String.valueOf(o.get("port"))).distinct().toList();
        }
        if (WorkflowDefinition.BRANCH.equals(n.type())) {
            List<String> ports = new ArrayList<>();
            for (Map<?, ?> c : cases(n)) {
                Object port = c.get("port");
                if (port instanceof String s && !s.isBlank() && !ports.contains(s)) {
                    ports.add(s);
                }
            }
            ports.add("default");
            return ports;
        }
        return List.of("next");
    }

    static List<Map<?, ?>> cases(Node n) {
        return items(n, "cases");
    }

    static List<Map<?, ?>> items(Node n, String key) {
        List<Map<?, ?>> list = new ArrayList<>();
        if (n.config().get(key) instanceof List<?> raw) {
            for (Object c : raw) {
                if (c instanceof Map<?, ?> m) {
                    list.add(m);
                }
            }
        }
        return list;
    }

    static Map<String, String> declaredInputs(Node start) {
        Map<String, String> inputs = new LinkedHashMap<>();
        if (start.config().get("inputs") instanceof List<?> raw) {
            for (Object o : raw) {
                if (o instanceof Map<?, ?> m && m.get("name") instanceof String name && !name.isBlank()) {
                    inputs.put(name, m.get("type") instanceof String t ? t : "string");
                }
            }
        }
        return inputs;
    }

    private void checkConfig(Node n, List<Issue> issues) {
        String type = n.type() == null ? "" : n.type();
        switch (type) {
            case WorkflowDefinition.START -> {
                Set<String> names = new HashSet<>();
                if (n.config().get("inputs") instanceof List<?> raw) {
                    for (Object o : raw) {
                        if (!(o instanceof Map<?, ?> m) || !(m.get("name") instanceof String name)
                                || !ID.matcher(name).matches()) {
                            issues.add(new Issue(n.id(), "inputs", "BAD_INPUT", "输入变量名只能用字母、数字、下划线和横线"));
                            continue;
                        }
                        if (!names.add(name)) {
                            issues.add(new Issue(n.id(), "inputs", "BAD_INPUT", "输入变量重名：" + name));
                        }
                        if (m.get("type") != null && !INPUT_TYPES.contains(String.valueOf(m.get("type")))) {
                            issues.add(new Issue(n.id(), "inputs", "BAD_INPUT", "不支持的变量类型：" + m.get("type")));
                        }
                    }
                }
            }
            case WorkflowDefinition.BRANCH -> {
                List<Map<?, ?>> cases = cases(n);
                if (cases.isEmpty()) {
                    issues.add(new Issue(n.id(), "cases", "NO_CASE", "条件节点至少要有一个条件"));
                }
                Set<String> ports = new HashSet<>();
                for (Map<?, ?> c : cases) {
                    if (!(c.get("port") instanceof String port) || !ID.matcher(port).matches()
                            || "default".equals(port) || !ports.add(port)) {
                        issues.add(new Issue(n.id(), "cases", "BAD_CASE", "每个条件要有不重复的出口名，且不能叫 default"));
                    }
                    if (!OPS.contains(String.valueOf(c.get("op")))) {
                        issues.add(new Issue(n.id(), "cases", "BAD_CASE", "不支持的比较方式：" + c.get("op")));
                    }
                    if (!(c.get("left") instanceof Map<?, ?>)) {
                        issues.add(new Issue(n.id(), "cases", "BAD_CASE", "请选择要比较的变量"));
                    }
                }
            }
            case WorkflowDefinition.REPLY -> {
                if (from(n) == null) {
                    checkText(n, "text", "回复内容", issues);
                }
            }
            case WorkflowDefinition.TEMPLATE -> checkText(n, "text", "模板内容", issues);
            case WorkflowDefinition.LLM -> {
                if (n.config().get("prompt") instanceof String s && s.length() > MAX_TEXT) {
                    issues.add(new Issue(n.id(), "prompt", "TOO_LONG", "提示词最多 " + MAX_TEXT + " 字"));
                }
            }
            case WorkflowDefinition.CLASSIFY -> {
                List<Map<?, ?>> intents = items(n, "intents");
                if (intents.isEmpty() || intents.size() > 10) {
                    issues.add(new Issue(n.id(), "intents", "NO_INTENT", "意图要有 1 到 10 个"));
                }
                Set<String> ports = new HashSet<>();
                for (Map<?, ?> c : intents) {
                    if (!(c.get("port") instanceof String port) || !ID.matcher(port).matches()
                            || "unknown".equals(port) || "error".equals(port) || !ports.add(port)) {
                        issues.add(new Issue(n.id(), "intents", "BAD_INTENT", "意图的出口名要是不重复的英文或数字，不能叫 unknown、error"));
                    }
                    if (!(c.get("description") instanceof String d) || d.isBlank() || d.length() > 200) {
                        issues.add(new Issue(n.id(), "intents", "BAD_INTENT", "每个意图要写一句说明（200 字以内）"));
                    }
                }
            }
            case WorkflowDefinition.EXTRACT -> {
                List<Map<?, ?>> fields = items(n, "fields");
                if (fields.isEmpty() || fields.size() > 8) {
                    issues.add(new Issue(n.id(), "fields", "NO_FIELD", "要取的内容需要 1 到 8 项"));
                }
                Set<String> names = new HashSet<>();
                for (Map<?, ?> f : fields) {
                    if (!(f.get("name") instanceof String name) || !ID.matcher(name).matches() || !names.add(name)) {
                        issues.add(new Issue(n.id(), "fields", "BAD_FIELD", "每项要有不重复的英文或数字名称"));
                    }
                    if (!Extractors.KINDS.contains(String.valueOf(f.get("kind")))) {
                        issues.add(new Issue(n.id(), "fields", "BAD_FIELD", "请选择要取什么类型"));
                    } else if ("custom".equals(f.get("kind"))
                            && (!(f.get("description") instanceof String d) || d.isBlank() || d.length() > 200)) {
                        issues.add(new Issue(n.id(), "fields", "BAD_FIELD", "自定义内容要写一句说明（200 字以内）"));
                    }
                }
            }
            case WorkflowDefinition.SET -> {
                if (!(n.config().get("name") instanceof String name) || !ID.matcher(name).matches()) {
                    issues.add(new Issue(n.id(), "name", "BAD_NAME", "变量名只能用字母、数字、下划线和横线"));
                }
                if (!"clear".equals(n.config().get("action"))) {
                    checkText(n, "value", "要记的值", issues);
                }
                if (n.config().get("minutes") != null
                        && !(n.config().get("minutes") instanceof Number m && m.intValue() >= 1 && m.intValue() <= 60)) {
                    issues.add(new Issue(n.id(), "minutes", "BAD_MINUTES", "保留时间要在 1 到 60 分钟"));
                }
            }
            case WorkflowDefinition.TOOL -> {
                if (!(n.config().get("tool") instanceof String t) || t.isBlank()) {
                    issues.add(new Issue(n.id(), "tool", "NO_TOOL", "请选择要调用的工具"));
                }
            }
            case WorkflowDefinition.HTTP -> checkHttp(n, issues);
            case WorkflowDefinition.SUBFLOW -> {
                if (!(n.config().get("workflowId") instanceof String id) || id.isBlank()) {
                    issues.add(new Issue(n.id(), "workflowId", "NO_WORKFLOW", "请选择要调用的工作流"));
                }
            }
            case WorkflowDefinition.AGENT -> {
                if (!(n.config().get("agentId") instanceof String id) || id.isBlank()) {
                    issues.add(new Issue(n.id(), "agentId", "NO_AGENT", "请选择要调用的智能体"));
                }
            }
            case WorkflowDefinition.LOOP -> {
                if (!(n.config().get("list") instanceof Map<?, ?> ref) || !(ref.get("from") instanceof String)
                        || !(ref.get("field") instanceof String)) {
                    issues.add(new Issue(n.id(), "list", "NO_LIST", "请选择要处理的列表"));
                }
                if ("tool".equals(n.config().get("action"))) {
                    if (!(n.config().get("tool") instanceof String t) || t.isBlank()) {
                        issues.add(new Issue(n.id(), "tool", "NO_TOOL", "请选择要调用的工具"));
                    }
                } else {
                    checkHttp(n, issues);
                }
                if (n.config().get("max") != null
                        && !(n.config().get("max") instanceof Number m && m.intValue() >= 1 && m.intValue() <= WorkflowExecutor.MAX_LOOP)) {
                    issues.add(new Issue(n.id(), "max", "BAD_MAX", "一次最多处理 1 到 " + WorkflowExecutor.MAX_LOOP + " 项"));
                }
            }
            case WorkflowDefinition.TRANSFORM -> {
                List<Map<?, ?>> outputs = items(n, "outputs");
                if (outputs.isEmpty() || outputs.size() > 8) {
                    issues.add(new Issue(n.id(), "outputs", "NO_OUTPUT", "要算的内容需要 1 到 8 项"));
                }
                Set<String> names = new HashSet<>();
                for (Map<?, ?> o : outputs) {
                    if (!(o.get("name") instanceof String name) || !ID.matcher(name).matches() || !names.add(name)) {
                        issues.add(new Issue(n.id(), "outputs", "BAD_OUTPUT", "每项要有不重复的英文或数字名称"));
                    }
                    String problem = SafeExpressions.check(o.get("expression") instanceof String e ? e : null);
                    if (problem != null) {
                        issues.add(new Issue(n.id(), "outputs", "BAD_EXPRESSION", problem));
                    }
                }
            }
            case WorkflowDefinition.DEEP_RETRIEVE -> {
                Object profile = n.config().get("profile");
                if (profile != null && !"".equals(profile)
                        && !Set.of("AUTO", "STANDARD", "DEEP").contains(String.valueOf(profile))) {
                    issues.add(new Issue(n.id(), "profile", "BAD_PROFILE", "档位只能是自动、标准或深度"));
                }
                if (n.config().get("query") instanceof String q && q.length() > 1000) {
                    issues.add(new Issue(n.id(), "query", "TOO_LONG", "问题最多 1000 字"));
                }
            }
            case WorkflowDefinition.FAQ, WorkflowDefinition.RETRIEVE, WorkflowDefinition.ENTITY,
                 WorkflowDefinition.REWRITE, WorkflowDefinition.END -> {
            }
            case WorkflowDefinition.OPTIONS -> {
                checkText(n, "text", "提问内容", issues);
                List<Map<?, ?>> options = items(n, "options");
                if (options.isEmpty() || options.size() > 8) {
                    issues.add(new Issue(n.id(), "options", "NO_OPTION", "选项要有 1 到 8 个"));
                }
                Set<String> ports = new HashSet<>();
                for (Map<?, ?> o : options) {
                    if (!(o.get("port") instanceof String port) || !ID.matcher(port).matches() || !ports.add(port)) {
                        issues.add(new Issue(n.id(), "options", "BAD_OPTION", "选项的出口名要是不重复的英文或数字"));
                    }
                    if (!(o.get("label") instanceof String label) || label.isBlank() || label.length() > 40) {
                        issues.add(new Issue(n.id(), "options", "BAD_OPTION", "每个选项要写文字（40 字以内）"));
                    }
                }
            }
            case WorkflowDefinition.FORM -> {
                checkText(n, "text", "给用户的话", issues);
                List<Map<?, ?>> fields = items(n, "fields");
                if (fields.isEmpty() || fields.size() > 8) {
                    issues.add(new Issue(n.id(), "fields", "NO_FIELD", "表单要有 1 到 8 个字段"));
                }
                Set<String> names = new HashSet<>();
                for (Map<?, ?> f : fields) {
                    if (!(f.get("name") instanceof String name) || !ID.matcher(name).matches() || !names.add(name)) {
                        issues.add(new Issue(n.id(), "fields", "BAD_FIELD", "字段代号要是不重复的英文或数字"));
                    } else if (!(f.get("label") instanceof String label) || label.isBlank() || label.length() > 20) {
                        issues.add(new Issue(n.id(), "fields", "BAD_FIELD", "每个字段要写名称（20 字以内）"));
                    } else if (f.get("kind") != null && !FormParser.KINDS.contains(String.valueOf(f.get("kind")))) {
                        issues.add(new Issue(n.id(), "fields", "BAD_FIELD", "不支持的字段类型"));
                    } else if ("choice".equals(f.get("kind")) && FormParser.choices(f).size() < 2) {
                        issues.add(new Issue(n.id(), "fields", "BAD_FIELD", "「" + label + "」至少写两个可选项"));
                    }
                }
            }
            case WorkflowDefinition.HANDOFF -> {
                checkText(n, "text", "给用户的话", issues);
                if (n.config().get("webhook") instanceof String url && !url.isBlank() && !HandoffNotifier.allowed(url)) {
                    issues.add(new Issue(n.id(), "webhook", "BAD_WEBHOOK", "只支持飞书、钉钉、企业微信的群机器人地址（https）"));
                }
            }
            default -> issues.add(new Issue(n.id(), "type", "UNKNOWN_TYPE", "不支持的节点类型：" + n.type()));
        }
    }

    private void checkHttp(Node n, List<Issue> issues) {
        if (!(n.config().get("url") instanceof String url) || url.isBlank() || url.length() > 2000
                || !(url.strip().startsWith("http://") || url.strip().startsWith("https://") || url.strip().startsWith("{{env."))) {
            issues.add(new Issue(n.id(), "url", "BAD_URL", "请填写 http(s) 开头的请求地址"));
        }
        if (!WorkflowHttp.METHODS.contains(String.valueOf(n.config().getOrDefault("method", "GET")))) {
            issues.add(new Issue(n.id(), "method", "BAD_METHOD", "不支持的请求方法"));
        }
        if (items(n, "headers").size() > 20) {
            issues.add(new Issue(n.id(), "headers", "TOO_MANY", "请求头最多 20 个"));
        }
        if (n.config().get("body") instanceof String b && b.length() > MAX_TEXT) {
            issues.add(new Issue(n.id(), "body", "TOO_LONG", "请求体最多 " + MAX_TEXT + " 字"));
        }
    }

    /** REPLY 引用上游回答时的节点 ID；固定文字时为 null */
    static String from(Node n) {
        return n.config().get("from") instanceof String s && !s.isBlank() ? s : null;
    }

    private void checkText(Node n, String key, String label, List<Issue> issues) {
        if (!(n.config().get(key) instanceof String s) || s.isBlank()) {
            issues.add(new Issue(n.id(), key, "NO_TEXT", "请填写" + label));
        } else if (s.length() > MAX_TEXT) {
            issues.add(new Issue(n.id(), key, "TOO_LONG", label + "最多 " + MAX_TEXT + " 字"));
        }
    }

    /** 节点成功后能给出哪个字段、走哪个出口才有 */
    private static String[] output(String type) {
        return switch (type) {
            case WorkflowDefinition.FAQ -> new String[]{"answer", "hit"};
            case WorkflowDefinition.RETRIEVE -> new String[]{"text", "found"};
            // 除了错误出口，其余出口都有结果
            case WorkflowDefinition.DEEP_RETRIEVE -> new String[]{"text", "*"};
            case WorkflowDefinition.LLM, WorkflowDefinition.TEMPLATE, WorkflowDefinition.REWRITE -> new String[]{"text", "next"};
            case WorkflowDefinition.ENTITY -> new String[]{"answer", "hit"};
            case WorkflowDefinition.OPTIONS -> new String[]{"choice", "*"};
            case WorkflowDefinition.TOOL, WorkflowDefinition.HTTP, WorkflowDefinition.LOOP, WorkflowDefinition.SUBFLOW,
                    WorkflowDefinition.AGENT -> new String[]{"text", "ok"};
            case WorkflowDefinition.TRANSFORM -> new String[]{"data", "next"};
            case WorkflowDefinition.EXTRACT -> new String[]{"data", "found"};
            case WorkflowDefinition.FORM -> new String[]{"data", "done"};
            default -> null;
        };
    }

    private void checkReferences(Node n, Set<String> available, Map<String, Node> nodes, List<Issue> issues) {
        if (WorkflowDefinition.BRANCH.equals(n.type())) {
            for (Map<?, ?> c : cases(n)) {
                if (c.get("left") instanceof Map<?, ?> ref) {
                    checkReference(n, "cases", String.valueOf(ref.get("from")), String.valueOf(ref.get("field")),
                            available, nodes, issues);
                }
            }
        }
        List<String[]> templates = new ArrayList<>();
        for (Map<?, ?> h : items(n, "headers")) {
            if (h.get("value") instanceof String v) {
                templates.add(new String[]{"headers", v});
            }
        }
        for (Map<?, ?> o : items(n, "outputs")) {
            if (o.get("expression") instanceof String v) {
                templates.add(new String[]{"outputs", v});
            }
        }
        if (n.config().get("list") instanceof Map<?, ?> ref) {
            checkReference(n, "list", String.valueOf(ref.get("from")), String.valueOf(ref.get("field")),
                    available, nodes, issues);
        }
        for (String key : List.of("text", "prompt", "value", "images", "url", "body", "fallback", "message", "query")) {
            if (n.config().get(key) instanceof String s && !(WorkflowDefinition.REPLY.equals(n.type()) && from(n) != null)) {
                templates.add(new String[]{key, s});
            }
        }
        if (n.config().get("args") instanceof Map<?, ?> args) {
            args.values().forEach(v -> templates.add(new String[]{"args", String.valueOf(v)}));
        }
        for (String[] template : templates) {
                String key = template[0];
                // 列表展开块：检查它指向的列表，块里的 item、index 不用查
                java.util.regex.Matcher each = WorkflowDefinition.EACH.matcher(template[1]);
                while (each.find()) {
                    checkReference(n, key, each.group(1), each.group(2), available, nodes, issues);
                }
                java.util.regex.Matcher m = WorkflowDefinition.REFERENCE.matcher(
                        WorkflowDefinition.EACH.matcher(template[1]).replaceAll(""));
                while (m.find()) {
                    checkReference(n, key, m.group(1), m.group(2), available, nodes, issues);
                }
        }
        if (WorkflowDefinition.REPLY.equals(n.type()) && from(n) != null) {
            Node source = nodes.get(from(n));
            String[] out = source == null ? null : output(source.type());
            if (out == null || WorkflowDefinition.RETRIEVE.equals(source.type()) || !available.contains(source.id() + ":" + out[1])) {
                issues.add(new Issue(n.id(), "from", "BAD_REFERENCE", "只能回复上游一定生成过的答案（FAQ 命中、实体查询、大模型、模板、工具、子流程、智能体）"));
            }
        }
        if (WorkflowDefinition.LLM.equals(n.type()) && n.config().get("evidence") instanceof String id && !id.isBlank()) {
            Node source = nodes.get(id);
            boolean retrieve = source != null && WorkflowDefinition.RETRIEVE.equals(source.type()) && available.contains(id + ":found");
            boolean deep = source != null && WorkflowDefinition.DEEP_RETRIEVE.equals(source.type()) && available.contains(id + ":*");
            if (!retrieve && !deep) {
                issues.add(new Issue(n.id(), "evidence", "BAD_REFERENCE", "资料要来自上游检索节点的「查到了」出口"));
            }
        }
    }

    private void checkReference(Node n, String key, String from, String field, Set<String> available,
                                Map<String, Node> nodes, List<Issue> issues) {
        // 会话变量、环境变量随时可以引用，没设过就是空的
        if (WorkflowDefinition.SESSION.equals(from) || WorkflowDefinition.ENV.equals(from)) {
            return;
        }
        if ("item".equals(from) && WorkflowDefinition.LOOP.equals(n.type())) {
            return;
        }
        Node source = nodes.get(from);
        if (source != null && WorkflowDefinition.START.equals(source.type())) {
            if (!"message".equals(field) && !(field.startsWith("inputs.")
                    && declaredInputs(source).containsKey(field.substring("inputs.".length())))) {
                issues.add(new Issue(n.id(), key, "BAD_REFERENCE", "开始节点没有这个变量：" + field));
            }
            return;
        }
        String[] out = source == null ? null : output(source.type());
        boolean structured = source != null && Set.of(WorkflowDefinition.TOOL, WorkflowDefinition.EXTRACT,
                WorkflowDefinition.HTTP, WorkflowDefinition.LOOP, WorkflowDefinition.TRANSFORM,
                WorkflowDefinition.FORM).contains(source.type())
                && field.startsWith("data.");
        boolean deep = source != null && WorkflowDefinition.DEEP_RETRIEVE.equals(source.type())
                && (Set.of("coverage", "stopReason", "listComplete", "facts", "missing").contains(field)
                || field.startsWith("facts.") || field.startsWith("missing."));
        if (out == null || !(out[0].equals(field) || structured || deep) || !available.contains(from + ":" + out[1])) {
            issues.add(new Issue(n.id(), key, "BAD_REFERENCE", "引用的变量在这条路上不一定有：" + from + "." + field));
        }
    }

    private static List<String> topologicalOrder(Map<String, Node> nodes, Map<String, Map<String, String>> out,
                                                 Map<String, List<String>> in) {
        Map<String, Integer> pending = new HashMap<>();
        Deque<String> ready = new ArrayDeque<>();
        for (String id : nodes.keySet()) {
            int count = in.getOrDefault(id, List.of()).size();
            pending.put(id, count);
            if (count == 0) {
                ready.add(id);
            }
        }
        List<String> order = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.poll();
            order.add(id);
            for (String next : out.getOrDefault(id, Map.of()).values()) {
                if (pending.merge(next, -1, Integer::sum) == 0) {
                    ready.add(next);
                }
            }
        }
        return order;
    }
}
