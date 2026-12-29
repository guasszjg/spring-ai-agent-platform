package com.shimeta.service.entity;

import com.shimeta.model.KnowledgeEntity;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 结构化知识优化：精确位置、等价同义词、分层证据、模板描述、人工决定、预算、分页、平台直答 */
class EntityTierTest {

    private static int seq = 0;

    private static EntityQuery.Candidate c(String name, String loc, String category, String pin, Map<String, Integer> tpl,
                                           Set<String> tags, Set<String> excluded) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("分类", "商户-餐饮");
        f.put("位置", loc);
        f.put("经营品类", category);
        if (pin != null) {
            f.put("主营范围", pin);
        }
        KnowledgeEntity e = new KnowledgeEntity();
        e.setId("e" + seq++);
        e.setKnowledgeBaseId("kb");
        e.setName(name);
        e.setCategory("商户-餐饮");
        return KnowledgeEntityService.candidate(e, f, tags, excluded, tpl);
    }

    private static EntityQuery.Candidate c(String name, String loc, String category) {
        return c(name, loc, category, null, Map.of(), Set.of(), Set.of());
    }

    @Test
    void floorMatchesExactly() {
        List<EntityQuery.Candidate> list = List.of(c("一楼店", "A区L1", "咖啡店"), c("十楼店", "A区L10", "咖啡店"),
                c("负一店", "C区B1", "咖啡店"), c("夹层店", "C区B1M", "咖啡店"));
        assertThat(EntityQuery.match("1楼有哪些咖啡店", list).all()).extracting(EntityQuery.Hit::name).containsExactly("一楼店");
        assertThat(EntityQuery.match("B1有哪些咖啡店", list).all()).extracting(EntityQuery.Hit::name).containsExactly("负一店");
        assertThat(EntityQuery.locationMatches("C区L3 CL303", "l3")).isTrue();
        assertThat(EntityQuery.locationMatches("CL303", "l3")).isFalse();
    }

    @Test
    void synonymsAreEquivalentOnlyAndSuffixFallbackKeepsBrands() {
        List<EntityQuery.Candidate> list = List.of(c("甲", "A区L1", "火锅/烤肉店"), c("乙", "A区L1", "中餐/地方菜"));
        // 「小吃」不再扩成整个餐饮；资料里没有小吃时不按名单答
        assertThat(EntityQuery.match("有哪些小吃", list)).isNull();
        // 「餐厅」等价于「餐饮」
        assertThat(EntityQuery.match("有哪些餐厅", list).all()).hasSize(2);
        assertThat(EntityQuery.effectiveTerm("火锅店", "火锅/烤肉店")).isEqualTo("火锅");
        // 品牌不拆成一般词
        assertThat(EntityQuery.effectiveTerm("蜀大侠", "火锅/烤肉店 蜀地")).isNull();
    }

    @Test
    void splitSingleCharIsJoinedBack() {
        // 分词把「烧肉店」切成「烧 / 肉店」时拼回去，不会让「肉店」命中所有「烤肉店」
        List<EntityQuery.Candidate> list = List.of(c("大無烧肉", "C区L3", "火锅/烤肉店"), c("挽肉七米", "C区L2", "火锅/烤肉店"));
        EntityQuery.Result r = EntityQuery.match("有哪些烧肉店", list);
        assertThat(r.confirmed()).extracting(EntityQuery.Hit::name).containsExactly("大無烧肉");
        assertThat(r.possible()).isEmpty();
        EntityQuery.Result l1 = EntityQuery.match("1楼有哪些店", List.of(c("甲", "A区L1", "咖啡店")));
        assertThat(EntityQuery.direct(l1).text()).startsWith("L1的店共有 1 家");
    }

    @Test
    void sameNameDifferentBranchesAreKeptAndBrandsCountedSeparately() {
        List<EntityQuery.Candidate> list = List.of(c("喜茶", "A区B1", "茶饮店"), c("喜茶", "D区B1", "茶饮店"), c("奈雪", "A区L2", "茶饮店"));
        EntityQuery.Result r = EntityQuery.match("有几家茶饮店", list);
        assertThat(r.all()).hasSize(3);
        assertThat(r.brandCount()).isEqualTo(2);
        assertThat(EntityQuery.direct(r).text()).contains("一共有 3 家", "2 个品牌");
    }

    @Test
    void templateDescriptionIsWeakEvidence() {
        Map<String, Integer> tpl = Map.of("主营范围", 10);
        List<EntityQuery.Candidate> list = List.of(
                c("老街小馆", "A区L1", "中餐", "家常菜、火锅、烧烤", tpl, Set.of(), Set.of()),
                c("巷口小馆", "A区L2", "中餐", "家常菜、火锅、烧烤", tpl, Set.of(), Set.of()));
        EntityQuery.Result r = EntityQuery.match("有哪些火锅店", list);
        assertThat(r.confirmed()).isEmpty();
        assertThat(r.possible()).allMatch(h -> h.level() == EntityQuery.Level.POSSIBLE_TEMPLATE);
        assertThat(r.secondary()).isTrue();
        assertThat(EntityQuery.direct(r).text()).startsWith("暂时没法确认有哪些火锅店");
    }

    @Test
    void manualConfirmAndExcludeOverrideAutomaticEvidence() {
        List<EntityQuery.Candidate> list = new ArrayList<>(List.of(
                c("新京熹·北京涮肉火锅", "C区L3", "火锅/烤肉店"),
                c("鼎+", "C区B1M", "火锅/烤肉店", null, Map.of(), Set.of("火锅"), Set.of()),
                c("大無烧肉", "C区L3", "火锅/烤肉店", null, Map.of(), Set.of(), Set.of("火锅")),
                c("挽肉七米", "C区L2", "火锅/烤肉店")));
        EntityQuery.Result r = EntityQuery.match("商场有多少家火锅店", list);
        assertThat(r.confirmed()).extracting(EntityQuery.Hit::name).containsExactlyInAnyOrder("新京熹·北京涮肉火锅", "鼎+");
        assertThat(r.confirmed()).anyMatch(h -> h.level() == EntityQuery.Level.CONFIRMED_MANUAL);
        assertThat(r.possible()).extracting(EntityQuery.Hit::name).containsExactly("挽肉七米");
        assertThat(r.excluded()).extracting(EntityQuery.Hit::name).containsExactly("大無烧肉");
    }

    @Test
    void blockFitsBudgetWithWholeNamesAndCheckOnlyCountsShown() {
        List<EntityQuery.Candidate> list = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            list.add(c("咖啡店铺第" + i + "号", "A区L1", "咖啡店"));
        }
        EntityQuery.Result r = EntityQuery.match("有哪些咖啡店", list);
        EntityQuery.Block small = EntityQuery.block(r, 400);
        assertThat(small.text().length()).isLessThanOrEqualTo(400);
        assertThat(small.shownNames()).hasSizeLessThan(30).isNotEmpty();
        assertThat(small.text()).contains(" 等");
        // 预算太小时要么不放，要么不超字数，不回退到大预算
        EntityQuery.Block tiny = EntityQuery.block(r, 50);
        assertThat(tiny == null || tiny.text().length() <= 50).isTrue();
        assertThat(EntityQuery.block(r, 10)).isNull();
        // 没展示给模型的名称不算漏答
        String reply = String.join("、", small.shownNames());
        assertThat(EntityQuery.check(reply, small.shownNames(), list.stream().map(EntityQuery.Candidate::name).toList()).missing()).isEmpty();
    }

    @Test
    void pagingWithoutMemory() {
        List<EntityQuery.Candidate> list = new ArrayList<>();
        for (int i = 0; i < 23; i++) {
            list.add(c(String.format("餐厅%02d", i), "C区L1", "中餐"));
        }
        EntityQuery.Result p1 = EntityQuery.match("C区有哪些餐厅", list);
        EntityQuery.Direct d1 = EntityQuery.direct(p1);
        assertThat(d1.pages()).isEqualTo(3);
        assertThat(d1.shownNames()).hasSize(EntityQuery.PAGE_SIZE);
        assertThat(d1.text()).contains("共有 23 家", "第2页");
        EntityQuery.Direct d2 = EntityQuery.direct(EntityQuery.match("列出C区餐厅第2页", list));
        assertThat(d2.page()).isEqualTo(2);
        assertThat(d2.shownNames()).doesNotContainAnyElementsOf(d1.shownNames());
        EntityQuery.Direct d3 = EntityQuery.direct(EntityQuery.match("C区餐厅第3页", list));
        assertThat(d3.shownNames()).hasSize(3);
        assertThat(d3.text()).doesNotContain("第4页");
    }

    @Test
    void templateFieldsDetection() {
        List<KnowledgeEntity> es = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            KnowledgeEntity e = new KnowledgeEntity();
            e.setId("t" + i);
            e.setName("店" + i);
            e.setAttributes("{\"位置\":\"A区L1\",\"主营范围\":\"火锅、涮肉、烤肉、牛肉料理及火锅配菜蘸料\",\"特色\":\"特色" + i + "号招牌菜品\"}");
            es.add(e);
        }
        Map<String, Map<String, Integer>> t = KnowledgeEntityService.templateFields(es);
        assertThat(t.get("t0")).containsOnlyKeys("主营范围");
        assertThat(t.get("t0").get("主营范围")).isEqualTo(6);
    }

    @Test
    void autoModeRules() {
        List<EntityQuery.Candidate> list = List.of(c("甲火锅", "A区L1", "火锅店"));
        EntityQuery.Result list1 = EntityQuery.match("有哪些火锅店", list);
        EntityQuery.Result rec = EntityQuery.match("推荐几家火锅店", list);
        assertThat(com.shimeta.service.AiChatServiceEntityAccess.direct("AUTO", list1, "有哪些火锅店")).isTrue();
        assertThat(com.shimeta.service.AiChatServiceEntityAccess.direct("AUTO", rec, "推荐几家火锅店")).isFalse();
        assertThat(com.shimeta.service.AiChatServiceEntityAccess.direct("MODEL", list1, "有哪些火锅店")).isFalse();
        assertThat(com.shimeta.service.AiChatServiceEntityAccess.direct("DIRECT", rec, "推荐几家火锅店")).isTrue();
    }
}
