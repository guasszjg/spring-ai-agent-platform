package com.shimeta.rag.deep;

import com.shimeta.service.entity.EntityQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 只用核对过的证据生成回答。名单和资格用模板，其余调一次模型再核一遍名称 */
public final class AnswerComposer {

    private static final Logger log = LoggerFactory.getLogger(AnswerComposer.class);
    public static final String ANSWER_PROMPT = "prompts/deep-retrieval/answer-v3.txt";

    public interface Model {
        String ask(String system, String user);
    }

    /** @param used 回答用到的证据，附件只从这里取 */
    public record Answer(String text, List<Evidence> used, boolean modelUsed, String note) {
    }

    private AnswerComposer() {
    }

    /**
     * @param knownNames 知识库里全部条目名称，用来发现回答里多出来的名称
     * @return null 表示这里答不了（来源故障又什么都没查到、或已取消），走原有流程
     */
    public static Answer compose(String question, DeepRetrievalService.Result route, RetrievalLoop.Outcome outcome,
                                 EvidenceVerifier.Review review, VerifiedPolicy policy, List<String> knownNames,
                                 Model model) {
        if (outcome.stop() == StopReason.CANCELLED || outcome.stop() == StopReason.ACCESS_DENIED
                || outcome.evidence().isEmpty() && outcome.stop() == StopReason.SOURCE_FAILURE) {
            return null;
        }
        if (outcome.evidence().isEmpty()) {
            return new Answer(policy.missingReply(), List.of(), false, "没有可用证据");
        }
        Set<String> conflicted = review.conflicts().stream().flatMap(c -> c.evidenceIds().stream())
                .collect(Collectors.toSet());
        List<Evidence> usable = outcome.evidence().stream().filter(e -> !conflicted.contains(e.id())).toList();
        String template = template(route, outcome, review);
        boolean planned = route.plan() != null && route.plan().subQuestions().stream().anyMatch(s -> !s.mustAnswer().isEmpty());
        boolean useTemplate = !template.isEmpty() && (route.route() == DeepRetrievalService.Route.CATALOG
                || planned && review.facts().stream().allMatch(f -> f.entity() != null) && allAsked(route, review));
        String body;
        boolean modelUsed = false;
        String note = "按模板回答";
        List<Evidence> used;
        if (useTemplate || usable.isEmpty()) {
            body = template;
            used = adopted(route, outcome, review);
        } else {
            used = usable;
            try {
                String reply = model.ask(prompt(), input(question, review, usable));
                modelUsed = true;
                note = "模型按证据复述";
                body = onlyKnown(reply, usable, knownNames);
                if (body.isEmpty()) {
                    body = template;
                    note = "模型回答里有证据外的名称，改用模板";
                }
            } catch (RuntimeException e) {
                if (template.isEmpty()) {
                    throw e;
                }
                log.warn("深度检索生成回答失败，用模板回答: {}", e.getMessage());
                body = template;
                note = "模型调用失败，按已确认部分回答";
            }
        }
        StringBuilder text = new StringBuilder(body);
        for (var c : review.conflicts()) {
            line(text, c.entity() + "的" + c.field() + "有不一致的说法，暂时无法确认。");
        }
        // 模型回答时自己说明哪些没有；按字面判断的缺项只跟在模板后面，否则多是误报
        if (policy.showGaps() && !modelUsed) {
            Set<String> gaps = new LinkedHashSet<>();
            List<RetrievalLoop.Gap> all = new ArrayList<>(outcome.missing());
            all.addAll(review.missing());
            all.forEach(g -> gaps.add(g.entity() == null ? g.field() : g.entity() + "的" + g.field()));
            if (!gaps.isEmpty()) {
                line(text, "以下暂时无法确认：" + String.join("；", gaps) + "。");
            }
        }
        if (text.isEmpty()) {
            return new Answer(policy.missingReply(), List.of(), modelUsed, "没有能确认的内容");
        }
        return new Answer(text.toString(), used, modelUsed, note);
    }

    /** 要问的每一项都整理出了事实，模板才答得全 */
    private static boolean allAsked(DeepRetrievalService.Result route, EvidenceVerifier.Review review) {
        return route.plan().subQuestions().stream().flatMap(s -> s.mustAnswer().stream())
                .filter(term -> !"名称".equals(term))
                .allMatch(term -> review.facts().stream()
                        .anyMatch(f -> f.field().contains(term) || term.contains(f.field())));
    }

    /** 名单：查到的名称；资格：每个对象一行。没有可以这样列的内容时为空串 */
    static String template(DeepRetrievalService.Result route, RetrievalLoop.Outcome outcome, EvidenceVerifier.Review review) {
        if (route.route() == DeepRetrievalService.Route.CATALOG) {
            List<String> names = outcome.evidence().stream().map(Evidence::entityName).filter(n -> n != null).distinct().toList();
            if (names.isEmpty()) {
                return "";
            }
            return (outcome.listComplete() ? "共 " + names.size() + " 个：" : "目前查到这些（没有查全）：")
                    + String.join("、", names) + "。";
        }
        Map<String, List<String>> lines = new LinkedHashMap<>();
        for (var f : review.facts()) {
            lines.computeIfAbsent(f.entity() == null ? "" : f.entity(), k -> new ArrayList<>())
                    .add(f.entity() == null ? f.value() : f.field() + "：" + f.value());
        }
        return lines.entrySet().stream()
                .map(e -> (e.getKey().isEmpty() ? "" : e.getKey() + "，") + String.join("；", e.getValue()) + "。")
                .collect(Collectors.joining("\n"));
    }

    private static List<Evidence> adopted(DeepRetrievalService.Result route, RetrievalLoop.Outcome outcome,
                                          EvidenceVerifier.Review review) {
        if (route.route() == DeepRetrievalService.Route.CATALOG) {
            return outcome.evidence();
        }
        Set<String> ids = review.facts().stream().flatMap(f -> f.evidenceIds().stream()).collect(Collectors.toSet());
        return outcome.evidence().stream().filter(e -> ids.contains(e.id())).toList();
    }

    private static String input(String question, EvidenceVerifier.Review review, List<Evidence> usable) {
        StringBuilder sb = new StringBuilder("问题：").append(question).append('\n');
        if (!review.facts().isEmpty()) {
            sb.append("\n事实：\n");
            review.facts().forEach(f -> sb.append("- ").append(f.entity() == null ? "" : f.entity() + " ")
                    .append(f.field()).append("：").append(f.value()).append('\n'));
        }
        sb.append("\n摘录：\n");
        usable.forEach(e -> sb.append('[').append(e.id()).append("] ").append(e.text()).append('\n'));
        return sb.toString();
    }

    /** 去掉带证据外名称的句子 */
    static String onlyKnown(String reply, List<Evidence> used, List<String> knownNames) {
        if (reply == null) {
            return "";
        }
        String evidence = used.stream().map(e -> (e.entityName() == null ? "" : e.entityName()) + e.text())
                .collect(Collectors.joining("\n"));
        List<String> listed = knownNames.stream().filter(evidence::contains).toList();
        var check = EntityQuery.check(reply, listed, knownNames);
        List<String> bad = new ArrayList<>(check.extra());
        check.unknown().stream().filter(n -> !evidence.contains(n)).forEach(bad::add);
        if (bad.isEmpty()) {
            return reply.strip();
        }
        StringBuilder kept = new StringBuilder();
        for (String sentence : reply.split("(?<=[。！？!?\\n])")) {
            if (bad.stream().noneMatch(sentence::contains)) {
                kept.append(sentence);
            }
        }
        return kept.toString().strip();
    }

    private static void line(StringBuilder sb, String text) {
        if (!sb.isEmpty()) {
            sb.append('\n');
        }
        sb.append(text);
    }

    static String prompt() {
        try (var in = new ClassPathResource(ANSWER_PROMPT).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
