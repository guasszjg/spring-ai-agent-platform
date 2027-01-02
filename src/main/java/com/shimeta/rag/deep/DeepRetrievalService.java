package com.shimeta.rag.deep;

import com.shimeta.service.FaqDirectAnswerService;
import com.shimeta.service.entity.EntityQuery;
import com.shimeta.service.entity.KnowledgeEntityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 深度检索入口：分析问题、分流。只给出候选，不写会话、不计量，由调用方提交。
 * 回答生成在后面的步骤接入。
 */
@Service
public class DeepRetrievalService {

    private static final Logger log = LoggerFactory.getLogger(DeepRetrievalService.class);
    public static final String PLANNER_PROMPT = "prompts/deep-retrieval/planner-v1.txt";

    public enum Route {
        CHITCHAT, FAQ_DIRECT, ENTITY_DIRECT, SINGLE, PLAN, CATALOG
    }

    /** 规划模型的一次调用，返回原始文字 */
    public interface Planner {
        String ask(String system, String user, long timeoutMs);
    }

    /**
     * @param faq    route 为 FAQ_DIRECT 时的命中
     * @param entity route 为 ENTITY_DIRECT 时的名单
     * @param plan   route 为 PLAN 且规划合法时的子问题
     * @param notes  写进调用链路的说明
     */
    public record Result(Route route, QueryAnalyzer.Analysis analysis, FaqDirectAnswerService.Match faq,
                         EntityQuery.Result entity, QueryPlan plan, List<String> notes) {
    }

    private final FaqDirectAnswerService faqService;
    private final KnowledgeEntityService entityService;

    public DeepRetrievalService(FaqDirectAnswerService faqService, KnowledgeEntityService entityService) {
        this.faqService = faqService;
        this.entityService = entityService;
    }

    public Result route(RunContext ctx, String question, double faqThreshold, Planner planner) {
        QueryAnalyzer.Analysis a = QueryAnalyzer.analyze(question);
        List<String> notes = new ArrayList<>();
        if (a.chitchat()) {
            return new Result(Route.CHITCHAT, a, null, null, null, notes);
        }
        if (a.shape() == QueryShape.SIMPLE) {
            FaqDirectAnswerService.Match m = faqHit(ctx, question, faqThreshold, a, notes);
            if (m != null) {
                return new Result(Route.FAQ_DIRECT, a, m, null, null, notes);
            }
        }
        boolean plainEnum = a.shape() == QueryShape.ENUM && a.conditions().isEmpty();
        if (a.shape() == QueryShape.SIMPLE || plainEnum) {
            EntityQuery.Result r = entityHit(ctx, question, a, notes);
            if (r != null) {
                return new Result(Route.ENTITY_DIRECT, a, null, r, null, notes);
            }
            return new Result(plainEnum ? Route.CATALOG : Route.SINGLE, a, null, null, null, notes);
        }
        return new Result(Route.PLAN, a, null, null, plan(ctx, question, planner, notes), notes);
    }

    private FaqDirectAnswerService.Match faqHit(RunContext ctx, String question, double threshold,
                                                QueryAnalyzer.Analysis a, List<String> notes) {
        try {
            var outcome = faqService.match(ctx.knowledgeBaseIds(), question, threshold);
            if (!outcome.hit()) {
                return null;
            }
            var m = outcome.match();
            List<String> missing = QueryAnalyzer.uncovered(a.conditions(),
                    java.util.Arrays.asList(m.faq().getQuestion(), m.matchedQuestion(), m.faq().getAnswer()));
            if (!missing.isEmpty()) {
                notes.add("FAQ 没覆盖这些条件，不直答：" + String.join("、", missing));
                return null;
            }
            return m;
        } catch (RuntimeException e) {
            log.warn("深度检索 FAQ 匹配出错: {}", e.getMessage());
            return null;
        }
    }

    /** 名单完整才直答：有确认的、没有拿不准的，问题里的条件名单都覆盖到 */
    private EntityQuery.Result entityHit(RunContext ctx, String question, QueryAnalyzer.Analysis a, List<String> notes) {
        try {
            var answer = entityService.answer(ctx.knowledgeBaseIds(), question);
            EntityQuery.Result r = answer == null ? null : answer.result();
            if (r == null || r.confirmed().isEmpty() || !r.possible().isEmpty() || !a.conditions().isEmpty()) {
                return null;
            }
            return r;
        } catch (RuntimeException e) {
            log.warn("深度检索名单匹配出错: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 不能直答的问题：按分流结果取证据。规划不合法时按原问题查一次。
     */
    public RetrievalLoop.Outcome collect(RunContext ctx, String question, Result route, BudgetedSource.Source source,
                                         java.util.function.Consumer<RetrievalLoop.Round> rounds,
                                         java.util.function.Predicate<Evidence> accept) {
        RetrievalLoop loop = new RetrievalLoop(ctx, source, rounds).only(accept);
        if (route.route() == Route.CATALOG) {
            return loop.catalog(question);
        }
        return loop.run(question, subQuestions(question, route), route.analysis().conditions());
    }

    public static List<QueryPlan.SubQuestion> subQuestions(String question, Result route) {
        return route.plan() != null ? route.plan().subQuestions()
                : List.of(new QueryPlan.SubQuestion("q1", question, List.of(), List.of()));
    }

    private QueryPlan plan(RunContext ctx, String question, Planner planner, List<String> notes) {
        // 最后一次模型请求留给回答
        if (ctx.halted() != null || ctx.budget().remaining(Budget.Kind.MODEL) < 2
                || !ctx.budget().tryAcquire(Budget.Kind.MODEL, 1)) {
            notes.add("没有调用规划模型（已取消、超时或次数用完），按原问题查一次");
            return null;
        }
        try {
            QueryPlan plan = QueryPlan.parse(planner.ask(prompt(), question, ctx.limits().timeoutMs()), question);
            if (plan == null) {
                notes.add("规划结果不合法，按原问题查一次");
            }
            return plan;
        } catch (RuntimeException e) {
            log.warn("规划模型调用失败: {}", e.getMessage());
            notes.add("规划模型调用失败，按原问题查一次");
            return null;
        }
    }

    static String prompt() {
        try (var in = new ClassPathResource(PLANNER_PROMPT).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}