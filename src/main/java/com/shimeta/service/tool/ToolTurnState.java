package com.shimeta.service.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.shimeta.service.AiChatService;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一次请求里工具多轮调用的状态（请求级，ThreadLocal）：
 * <ul>
 *   <li>上下文预算保护：第一轮之后每加进一条工具调用和工具结果都从剩余预算里扣，结果放不下时按结构缩短
 *       （JSON 只删数组后部、截长字符串，保证仍是合法 JSON；不截断函数参数和 ID），实在放不下就换成一句说明；</li>
 *   <li>二次补充加载：模型请求了本轮没下发、但智能体已启用且可用的工具时，不执行这次调用，
 *       下一轮把它（连同依赖）的说明补发给模型，让模型按正确参数重新调用；每次请求最多补充 {@link #MAX_SUPPLEMENT} 个。</li>
 * </ul>
 * 没有调用 {@link #begin} 时（非对话调用、旧路径）什么都不做。
 */
public final class ToolTurnState {

    public static final int MAX_SUPPLEMENT = 2;
    /** 每条工具消息的包装开销（角色、ID 等） */
    static final int MESSAGE_OVERHEAD = 12;
    /** 结果最少保留多少 Token 才值得放；再少就换成说明 */
    static final int MIN_RESULT_TOKENS = 60;
    static final int MAX_STRING_CHARS = 300;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ThreadLocal<ToolTurnState> CURRENT = new ThreadLocal<>();

    private final int initialBudget;
    private int remaining;
    private final Map<String, List<Map<String, Object>>> reserve;
    private final Set<String> supplied = new LinkedHashSet<>();
    private final List<Map<String, Object>> pending = new ArrayList<>();
    private final List<String> trims = new ArrayList<>();

    private ToolTurnState(int budget, Map<String, List<Map<String, Object>>> reserve) {
        this.initialBudget = budget;
        this.remaining = budget;
        this.reserve = reserve;
    }

    /**
     * @param budget  工具调用和结果最多能占多少 Token；小于 0 表示不限（没配置上下文窗口）
     * @param reserve 可以补充的工具：函数名 → 要补发的定义（含依赖）
     */
    public static void begin(int budget, Map<String, List<Map<String, Object>>> reserve) {
        CURRENT.set(new ToolTurnState(budget, reserve == null ? Map.of() : new LinkedHashMap<>(reserve)));
    }

    /** 切到备用通道时重新开始（同一份消息重新发） */
    public static void restart() {
        ToolTurnState s = CURRENT.get();
        if (s != null) {
            CURRENT.set(new ToolTurnState(s.initialBudget, s.reserve));
        }
    }

    public static void clear() {
        CURRENT.remove();
    }

    public static boolean isSupplied(String name) {
        ToolTurnState s = CURRENT.get();
        return s != null && name != null && s.supplied.contains(name);
    }

    /**
     * 模型请求了没下发的工具：能补充时登记，下一轮补发；返回 true 表示已登记。
     */
    public static boolean requestSupplement(String name) {
        ToolTurnState s = CURRENT.get();
        if (s == null || name == null || s.supplied.contains(name) || !s.reserve.containsKey(name)
                || s.supplied.size() >= MAX_SUPPLEMENT) {
            return false;
        }
        List<Map<String, Object>> defs = s.reserve.get(name);
        int cost = AiChatService.estimateTokens(String.valueOf(defs));
        if (s.remaining >= 0 && cost > s.remaining) {
            return false;
        }
        if (s.remaining >= 0) {
            s.remaining -= cost;
        }
        for (Map<String, Object> d : defs) {
            String n = ToolLoadPlan.nameOf(d);
            if (n != null && s.supplied.add(n)) {
                s.pending.add(d);
            }
        }
        return true;
    }

    /** 下一轮要发的工具：原有的加上登记的补充 */
    public static List<Map<String, Object>> applySupplement(List<Map<String, Object>> tools) {
        ToolTurnState s = CURRENT.get();
        if (s == null || s.pending.isEmpty()) {
            return tools;
        }
        List<Map<String, Object>> out = new ArrayList<>(tools == null ? List.of() : tools);
        Set<String> have = new LinkedHashSet<>();
        out.forEach(t -> have.add(ToolLoadPlan.nameOf(t)));
        for (Map<String, Object> d : s.pending) {
            if (have.add(ToolLoadPlan.nameOf(d))) {
                out.add(d);
            }
        }
        s.pending.clear();
        return out;
    }

    /** 本轮补充过的工具 */
    public static Set<String> supplied() {
        ToolTurnState s = CURRENT.get();
        return s == null ? Set.of() : Set.copyOf(s.supplied);
    }

    /** 本轮因预算缩短过的工具结果说明 */
    public static List<String> trims() {
        ToolTurnState s = CURRENT.get();
        return s == null ? List.of() : List.copyOf(s.trims);
    }

    /** 记下模型这一轮的工具调用（函数名 + 参数）占用的预算 */
    public static void chargeCall(String name, String args) {
        ToolTurnState s = CURRENT.get();
        if (s != null && s.remaining >= 0) {
            s.remaining = Math.max(0, s.remaining - AiChatService.estimateTokens(name) - AiChatService.estimateTokens(args)
                    - MESSAGE_OVERHEAD);
        }
    }

    /** 工具结果按剩余预算放进消息；超出时缩短（见类说明） */
    public static String fitResult(String name, String result) {
        ToolTurnState s = CURRENT.get();
        // 自主检索、技能正文有自己的预算（拼提示词时已经留出），这里不再扣
        if (s == null || s.remaining < 0 || result == null || "search_knowledge".equals(name) || "load_skill".equals(name)) {
            return result;
        }
        int allow = s.remaining - MESSAGE_OVERHEAD;
        int cost = AiChatService.estimateTokens(result);
        if (cost <= allow) {
            s.remaining -= cost + MESSAGE_OVERHEAD;
            return result;
        }
        String out = allow >= MIN_RESULT_TOKENS ? shrink(result, allow) : null;
        if (out == null) {
            out = "工具「" + name + "」返回了约 " + result.length() + " 字，当前上下文放不下。请根据已有信息简短回答，"
                    + "或请用户缩小范围；不要假装看到了结果。";
            s.trims.add(name + "：结果放不下，换成说明");
        } else {
            s.trims.add(name + "：结果约 " + cost + " Token，缩短到 " + AiChatService.estimateTokens(out));
        }
        s.remaining = Math.max(0, s.remaining - AiChatService.estimateTokens(out) - MESSAGE_OVERHEAD);
        return out;
    }

    /** 缩短到 maxTokens 以内；JSON 保持合法，普通文字在句子边界截断；做不到返回 null */
    static String shrink(String text, int maxTokens) {
        String t = text.strip();
        if (t.startsWith("{") || t.startsWith("[")) {
            try {
                JsonNode root = JSON.readTree(t);
                for (int i = 0; i < 40; i++) {
                    String s = JSON.writeValueAsString(root);
                    if (AiChatService.estimateTokens(s) <= maxTokens) {
                        return s;
                    }
                    if (!shrinkOnce(root)) {
                        return null;
                    }
                }
                return null;
            } catch (Exception e) {
                // 不是合法 JSON：按文字处理
            }
        }
        int lo = 0;
        int hi = t.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (AiChatService.estimateTokens(t.substring(0, mid)) + 20 <= maxTokens) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        if (lo < 20) {
            return null;
        }
        String cut = t.substring(0, lo);
        int end = Math.max(cut.lastIndexOf('。'), Math.max(cut.lastIndexOf('\n'), cut.lastIndexOf('；')));
        if (end > lo / 2) {
            cut = cut.substring(0, end + 1);
        }
        return cut + "\n[内容过长，已截取前 " + cut.length() + " 字]";
    }

    /** 把最长的数组砍掉后一半（至少留 1 个），或把最长的字符串截短；没有可缩的返回 false */
    private static boolean shrinkOnce(JsonNode root) {
        JsonNode[] bestArray = {null};
        JsonNode[] bestParent = {null};
        String[] bestField = {null};
        int[] bestLen = {0};
        walk(root, null, null, bestArray, bestParent, bestField, bestLen);
        if (bestArray[0] instanceof ArrayNode arr && arr.size() > 1) {
            int keep = Math.max(1, arr.size() / 2);
            while (arr.size() > keep) {
                arr.remove(arr.size() - 1);
            }
            if (root instanceof ObjectNode o) {
                o.put("_omitted", "结果太长，部分条目已省略");
            }
            return true;
        }
        // 没有能砍的数组：截最长的字符串
        String[] key = {null};
        ObjectNode[] owner = {null};
        int[] len = {MAX_STRING_CHARS};
        longestString(root, owner, key, len);
        if (owner[0] != null) {
            String v = owner[0].get(key[0]).asText();
            owner[0].set(key[0], TextNode.valueOf(v.substring(0, Math.max(MAX_STRING_CHARS / 2, v.length() / 2)) + "…"));
            return true;
        }
        return false;
    }

    private static void walk(JsonNode n, JsonNode parent, String field, JsonNode[] bestArray, JsonNode[] bestParent,
                             String[] bestField, int[] bestLen) {
        if (n instanceof ArrayNode a) {
            int len = a.toString().length();
            if (a.size() > 1 && len > bestLen[0]) {
                bestLen[0] = len;
                bestArray[0] = a;
                bestParent[0] = parent;
                bestField[0] = field;
            }
            for (JsonNode c : a) {
                walk(c, a, null, bestArray, bestParent, bestField, bestLen);
            }
        } else if (n instanceof ObjectNode o) {
            for (Iterator<Map.Entry<String, JsonNode>> it = o.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                walk(e.getValue(), o, e.getKey(), bestArray, bestParent, bestField, bestLen);
            }
        }
    }

    private static void longestString(JsonNode n, ObjectNode[] owner, String[] key, int[] len) {
        if (n instanceof ObjectNode o) {
            for (Iterator<Map.Entry<String, JsonNode>> it = o.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                JsonNode v = e.getValue();
                // ID、地址类短字段不动；只截长文字
                if (v.isTextual() && v.asText().length() > len[0]) {
                    len[0] = v.asText().length();
                    owner[0] = o;
                    key[0] = e.getKey();
                } else {
                    longestString(v, owner, key, len);
                }
            }
        } else if (n instanceof ArrayNode a) {
            for (JsonNode c : a) {
                longestString(c, owner, key, len);
            }
        }
    }
}
