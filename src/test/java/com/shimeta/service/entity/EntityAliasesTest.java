package com.shimeta.service.entity;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** v4.0 步骤 00：别名、整词匹配、标准名回显、错别字候选 */
class EntityAliasesTest {

    private static final List<String> KEYS = EntityAliases.keys(null);

    private static EntityQuery.Candidate candidate(String name, Map<String, String> fields) {
        return new EntityQuery.Candidate(name, "kb", name, "L3", null, fields, Set.of(), Set.of(), Map.of(),
                EntityAliases.extract(name, fields, KEYS));
    }

    @Test
    void takesAliasesFromFieldsWhoseNameContainsAKeyword() {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("品牌英文名", "Hi Home、HH");
        fields.put("别名", "嗨家/嗨家生活，甲店");
        fields.put("特色", "别名很多。");
        assertThat(EntityAliases.extract("甲店", fields, KEYS)).containsExactly("Hi Home", "HH", "嗨家", "嗨家生活");
        assertThat(EntityAliases.extract("甲店", fields, EntityAliases.keys("简称"))).isEmpty();
    }

    @Test
    void ignoresCaseWidthSpacesAndDots() {
        assertThat(EntityAliases.mentions("ｈｉ-ｈｏｍｅ在几楼", "Hi Home")).isTrue();
        assertThat(EntityAliases.mentions("M.U.J.I 在哪", "muji")).isTrue();
        assertThat(EntityAliases.mentions("嗨 家在哪", "嗨家")).isTrue();
    }

    @Test
    void latinAliasesMatchWholeWordsOnly() {
        assertThat(EntityAliases.mentions("HH在哪", "HH")).isTrue();
        assertThat(EntityAliases.mentions("HHK键盘在哪", "HH")).isFalse();
        assertThat(EntityAliases.mentions("ahh", "HH")).isFalse();
    }

    @Test
    void listHitByAliasKeepsTheStandardName() {
        List<EntityQuery.Candidate> all = List.of(
                candidate("甲店", Map.of("英文名", "HH", "分类", "家居")),
                candidate("乙店", Map.of("英文名", "HHK", "分类", "数码")));
        EntityQuery.Result r = EntityQuery.match("有哪些HH", all);
        assertThat(r.confirmed()).extracting(EntityQuery.Hit::name).containsExactly("甲店");
        assertThat(r.confirmed().get(0).field()).isEqualTo("别名");
        assertThat(r.possible()).isEmpty();
    }

    @Test
    void suggestsOnlyWhenTheNameIsOneCharacterOff() {
        Map<String, String> names = Map.of("海底捞火锅", "海底捞火锅");
        assertThat(EntityAliases.typos("海底劳火锅在几楼", names, 2))
                .containsExactly(new EntityAliases.Typo("海底劳火锅", "海底捞火锅"));
        assertThat(EntityAliases.typos("海底捞火锅在几楼", names, 2)).isEmpty();
        assertThat(EntityAliases.typos("停车场在几楼", names, 2)).isEmpty();
        assertThat(EntityAliases.typos("茶在哪", Map.of("茶颜", "茶颜"), 2)).isEmpty();
    }
}