package com.shimeta.service.entity;

import com.shimeta.model.KnowledgeEntity;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2.3.3 补充修复的回归测试：
 * P0-1 同一条件几种写法 OR 匹配（新增「丁火锅店」不让其他条目消失）、数据增量不丢已有结果；
 * P0-2 只包含条件词不能确认（「火锅底料零售」）、各业态通用；
 * P1-3 有限预算下名单全文不超字数。
 */
class EntityRegressionTest {

    private static int seq = 0;

    private static EntityQuery.Candidate c(String name, String category, String desc) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("位置", "C区L" + (seq % 5 + 1));
        f.put("经营品类", category);
        if (desc != null) {
            f.put("主营范围", desc);
        }
        KnowledgeEntity e = new KnowledgeEntity();
        e.setId("r" + seq++);
        e.setKnowledgeBaseId("kb");
        e.setName(name);
        return KnowledgeEntityService.candidate(e, f, Set.of(), Set.of(), Map.of());
    }

    /** 10 家「火锅/烤肉店」：名称里带火锅的 2 家 + 只能靠分类的 8 家 */
    private static List<EntityQuery.Candidate> hotpotMall() {
        List<EntityQuery.Candidate> list = new ArrayList<>();
        list.add(c("新京熹·北京涮肉火锅", "火锅/烤肉店", null));
        list.add(c("三出山·跷脚牛肉火锅", "火锅/烤肉店", null));
        for (String n : List.of("鼎+", "大無烧肉", "挽肉七米", "炙烧轩", "牛气冲天", "原烧", "烤肉研究所", "炭吉")) {
            list.add(c(n, "火锅/烤肉店", null));
        }
        list.add(c("星巴克", "咖啡店", null));
        list.add(c("优衣库", "服饰", null));
        return list;
    }

    private static Set<String> names(List<EntityQuery.Hit> hits) {
        return hits.stream().map(EntityQuery.Hit::name).collect(Collectors.toSet());
    }

    // ==================== P0-1 ====================

    @Test
    void fullTermInCorpusDoesNotBlockShortFormMatches() {
        List<EntityQuery.Candidate> base = hotpotMall();
        EntityQuery.Result before = EntityQuery.match("商场有哪些火锅店？", base);
        assertThat(before.confirmed()).hasSize(2);
        assertThat(before.possible()).hasSize(8);

        List<EntityQuery.Candidate> more = new ArrayList<>(base);
        more.add(c("丁火锅店", "火锅/烤肉店", null));
        EntityQuery.Result after = EntityQuery.match("商场有哪些火锅店？", more);
        assertThat(after.confirmed()).extracting(EntityQuery.Hit::name)
                .containsExactlyInAnyOrder("新京熹·北京涮肉火锅", "三出山·跷脚牛肉火锅", "丁火锅店");
        assertThat(after.possible()).hasSize(8);
    }

    @Test
    void addingRecordsNeverDropsExistingHits() {
        List<String> queries = List.of("商场有哪些火锅店？", "有几家火锅店", "有哪些咖啡店", "有哪些烤肉店", "C区有哪些服饰店");
        List<EntityQuery.Candidate> data = new ArrayList<>(hotpotMall());
        List<EntityQuery.Candidate> additions = List.of(
                c("丁火锅店", "火锅/烤肉店", null), c("火锅底料零售部", "调味品零售", null), c("咖啡馆一号", "咖啡馆", null),
                c("服饰集合店", "服饰店", null), c("烤肉店铺", "烤肉店", null), c("无关的书店", "图书", "火锅食谱、咖啡读物"),
                c("火锅设备行", "火锅设备销售", null), c("小火锅", "火锅", null));
        for (EntityQuery.Candidate add : additions) {
            Map<String, Set<String>> before = new LinkedHashMap<>();
            for (String q : queries) {
                EntityQuery.Result r = EntityQuery.match(q, data);
                before.put(q, r == null ? Set.of() : names(r.all()));
            }
            data.add(add);
            for (String q : queries) {
                EntityQuery.Result r = EntityQuery.match(q, data);
                Set<String> now = r == null ? Set.of() : names(r.all());
                assertThat(now).as("加入「%s」后问「%s」", add.name(), q).containsAll(before.get(q));
            }
        }
    }

    @Test
    void brandNamesAreNotShortened() {
        assertThat(EntityQuery.variants("蜀大侠", "火锅/烤肉店 蜀地")).isEmpty();
        assertThat(EntityQuery.variants("火锅店", "丁火锅店 火锅/烤肉店")).containsExactly("火锅店", "火锅");
        assertThat(EntityQuery.variants("餐厅", "某某餐厅 中式餐饮")).containsExactly("餐饮", "餐厅");
    }

    // ==================== P0-2 ====================

    @Test
    void substringInCategoryOrNameIsNotConfirmation() {
        List<EntityQuery.Candidate> list = List.of(
                c("北京涮肉火锅", "中餐", null),
                c("牛肉火锅", "中餐", null),
                c("甲", "火锅/烤肉店", null),
                c("乙", "火锅底料零售", null),
                c("丙", "火锅设备销售", null),
                c("丁", "中餐", "家常菜、火锅配菜"),
                c("火锅底料专卖", "调味品", null),
                c("戊", "川味火锅", null));
        EntityQuery.Result r = EntityQuery.match("有哪些火锅店", list);
        assertThat(names(r.confirmed())).containsExactlyInAnyOrder("北京涮肉火锅", "牛肉火锅", "戊");
        assertThat(names(r.confirmed())).doesNotContain("乙", "丙", "丁", "火锅底料专卖");
        assertThat(r.possible()).filteredOn(h -> h.name().equals("甲"))
                .singleElement().extracting(EntityQuery.Hit::level).isEqualTo(EntityQuery.Level.POSSIBLE_MERGED);
        assertThat(r.possible()).filteredOn(h -> h.name().equals("乙"))
                .singleElement().extracting(EntityQuery.Hit::level).isEqualTo(EntityQuery.Level.POSSIBLE_PARTIAL);
        // 只在介绍里提到的不进名单（名称、分类里已有更好的证据）
        assertThat(names(r.all())).doesNotContain("丁");
        // 数量只报确认的
        EntityQuery.Result count = EntityQuery.match("有几家火锅店", list);
        assertThat(EntityQuery.direct(count).text()).contains("可以确认的火锅店有 3 家").doesNotContain("一共有 " + count.all().size());
    }

    @Test
    void sameRulesWorkForOtherCategories() {
        List<EntityQuery.Candidate> list = List.of(
                c("星巴克咖啡", "饮品", null),
                c("Manner", "咖啡厅", null),
                c("咖啡机专卖", "家电", null),
                c("某某", "咖啡豆零售", null),
                c("优衣库", "服饰", null),
                c("ZARA", "女装服饰", null),
                c("配饰坊", "服饰配件", null),
                c("周大福", "珠宝", null),
                c("珠宝清洗服务", "生活服务", null),
                c("宝光", "珠宝/钟表", null));
        EntityQuery.Result coffee = EntityQuery.match("有哪些咖啡店", list);
        assertThat(names(coffee.confirmed())).containsExactlyInAnyOrder("星巴克咖啡", "Manner");
        assertThat(names(coffee.confirmed())).doesNotContain("咖啡机专卖", "某某");

        EntityQuery.Result clothes = EntityQuery.match("有哪些服装店", list);
        assertThat(names(clothes.confirmed())).containsExactlyInAnyOrder("优衣库", "ZARA");
        assertThat(names(clothes.confirmed())).doesNotContain("配饰坊");

        EntityQuery.Result jewel = EntityQuery.match("有哪些珠宝店", list);
        assertThat(names(jewel.confirmed())).containsExactly("周大福");
        assertThat(names(jewel.possible())).contains("宝光", "珠宝清洗服务");
    }

    @Test
    void headMatchRule() {
        assertThat(EntityQuery.headMatches("新京熹·北京涮肉火锅", "火锅")).isTrue();
        assertThat(EntityQuery.headMatches("丁火锅店", "火锅")).isTrue();
        assertThat(EntityQuery.headMatches("海底捞火锅（万象城店）", "火锅")).isTrue();
        assertThat(EntityQuery.headMatches("咖啡厅", "咖啡")).isTrue();
        assertThat(EntityQuery.headMatches("火锅底料零售", "火锅")).isFalse();
        assertThat(EntityQuery.headMatches("火锅设备销售", "火锅")).isFalse();
    }

    @Test
    void manualDecisionStillWins() {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("位置", "C区L1");
        f.put("经营品类", "火锅底料零售");
        KnowledgeEntity e = new KnowledgeEntity();
        e.setId("m1");
        e.setKnowledgeBaseId("kb");
        e.setName("乙");
        EntityQuery.Candidate confirmed = KnowledgeEntityService.candidate(e, f, Set.of("火锅"), Set.of(), Map.of());
        KnowledgeEntity e2 = new KnowledgeEntity();
        e2.setId("m2");
        e2.setKnowledgeBaseId("kb");
        e2.setName("北京涮肉火锅");
        EntityQuery.Candidate excluded = KnowledgeEntityService.candidate(e2, f, Set.of(), Set.of("火锅"), Map.of());
        EntityQuery.Result r = EntityQuery.match("有哪些火锅店", List.of(confirmed, excluded));
        assertThat(names(r.confirmed())).containsExactly("乙");
        assertThat(names(r.excluded())).containsExactly("北京涮肉火锅");
    }

    // ==================== P1-3 ====================

    private static List<EntityQuery.Result> budgetCases() {
        List<EntityQuery.Candidate> many = new ArrayList<>(hotpotMall());
        for (int i = 0; i < 30; i++) {
            many.add(c("测试火锅第" + i + "号分店", "火锅", null));
        }
        List<EntityQuery.Candidate> mergedOnly = hotpotMall().subList(2, 10);
        return List.of(
                EntityQuery.match("商场有哪些火锅店？", hotpotMall()),
                EntityQuery.match("商场有几家火锅店？", hotpotMall()),
                EntityQuery.match("有哪些火锅店", many),
                EntityQuery.match("有几家火锅店", many),
                EntityQuery.match("有哪些烤肉店", mergedOnly),
                EntityQuery.match("有哪些咖啡店", hotpotMall()));
    }

    @Test
    void finiteBudgetsAreNeverExceeded() {
        int[] budgets = {0, 1, 50, 100, 119, 120, 121, 149, 150, 151, 180, 256, 512, 1024};
        for (EntityQuery.Result r : budgetCases()) {
            assertThat(r).isNotNull();
            for (int b : budgets) {
                EntityQuery.Block block = EntityQuery.block(r, b);
                assertThat(block == null || block.text().length() <= b)
                        .as("问「%s」预算 %d 实际 %s", r.query(), b, block == null ? "null" : block.text().length())
                        .isTrue();
                if (block != null) {
                    // 不截断半个名称：列出的名称都完整出现在正文里
                    for (String n : block.shownNames()) {
                        assertThat(block.text()).contains(n);
                    }
                    if (r.intent() == EntityQuery.Intent.LIST) {
                        assertThat(block.shownNames()).isNotEmpty();
                    }
                }
            }
            assertThat(EntityQuery.block(r, 0)).isNull();
            assertThat(EntityQuery.block(r, 1)).isNull();
            // 不限字数时完整给出
            EntityQuery.Block full = EntityQuery.block(r, EntityQuery.UNLIMITED);
            assertThat(full.trimmed()).isNull();
            assertThat(full.style()).isEqualTo("完整");
        }
    }

    @Test
    void smallBudgetKeepsCountsAndExplainsTrim() {
        List<EntityQuery.Candidate> many = new ArrayList<>(hotpotMall());
        for (int i = 0; i < 30; i++) {
            many.add(c("测试火锅第" + i + "号分店", "火锅", null));
        }
        EntityQuery.Result r = EntityQuery.match("有哪些火锅店", many);
        EntityQuery.Block b = EntityQuery.block(r, 180);
        assertThat(b).isNotNull();
        assertThat(b.text()).contains("可以确认的火锅店 " + r.confirmed().size() + " 家", "还不能确认的 " + r.possible().size() + " 家");
        assertThat(b.trimmed()).contains("名单放不下");
        assertThat(b.maxChars()).isEqualTo(180);
    }

    @Test
    void recommendOnlyFromConfirmed() {
        EntityQuery.Result r = EntityQuery.match("推荐一家火锅店", hotpotMall());
        assertThat(r.intent()).isEqualTo(EntityQuery.Intent.RECOMMEND);
        EntityQuery.Block b = EntityQuery.block(r, EntityQuery.UNLIMITED);
        assertThat(b.text()).contains("新京熹·北京涮肉火锅", "只从可以确认的里面推荐", "另有 8 家没法确认");
        assertThat(b.text()).doesNotContain("大無烧肉", "挽肉七米");
        assertThat(b.shownNames()).containsExactlyInAnyOrder("新京熹·北京涮肉火锅", "三出山·跷脚牛肉火锅");
        // 列举问法里带「推荐」也按推荐处理
        assertThat(EntityQuery.match("我想吃火锅，有哪些店可以推荐？", hotpotMall()))
                .as(EntityQuery.terms("我想吃火锅，有哪些店可以推荐？").toString()).isNotNull()
                .extracting(EntityQuery.Result::intent).isEqualTo(EntityQuery.Intent.RECOMMEND);
        // 一家都确认不了：平台直接说明（自动模式也不交给模型），不把待确认的说成推荐
        EntityQuery.Result none = EntityQuery.match("推荐一家烤肉店", hotpotMall().subList(2, 10));
        assertThat(none.confirmed()).isEmpty();
        assertThat(com.shimeta.service.AiChatServiceEntityAccess.direct("AUTO", none, "推荐一家烤肉店")).isTrue();
        assertThat(EntityQuery.direct(none).text()).startsWith("暂时没法确认有哪些烤肉店").doesNotContain("大無烧肉");
        assertThat(com.shimeta.service.AiChatServiceEntityAccess.direct("AUTO", r, "推荐一家火锅店")).isFalse();
        // 小预算下推荐名单也不超字数
        for (int n : new int[]{30, 60, 90, 120, 200}) {
            EntityQuery.Block s = EntityQuery.block(r, n);
            assertThat(s == null || s.text().length() <= n).isTrue();
        }
    }

    @Test
    void tokenAndCharConversionMatchChunkPruner() {
        assertThat(EntityQuery.tokensForChars(100)).isEqualTo(130);
        assertThat(EntityQuery.charsForTokens(130)).isEqualTo(100);
        assertThat(EntityQuery.charsForTokens(-5)).isZero();
        for (int t = 0; t < 2000; t += 7) {
            assertThat(EntityQuery.tokensForChars(EntityQuery.charsForTokens(t))).isLessThanOrEqualTo(Math.max(0, t));
        }
    }
}
