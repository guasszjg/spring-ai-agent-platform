package com.shimeta.service.entity;

import com.shimeta.model.KnowledgeEntity;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class EntityQueryTest {

    /** 208 万象城资料的原样格式（PDF 换行把「涮肉」「10:00」拆开） */
    static final String MALL = """
            【挽肉七米】分类：商户-餐饮；位置：C区L2；铺位号：CL212；经营品类：火锅/烤肉店；主营范围：火锅、涮
            肉、烤肉、牛肉料理及火锅配菜蘸料；店铺特色：环境温馨；营业时间：10:30
            –22:00。
            【旬舍】分类：商户-餐饮；位置：C区L3；铺位号：CL300；品牌英文名：by
            Nagamoto；经营品类：日料店；主营范围：寿司、刺身；营业时间：10:00–22:00。
            【新京熹·北京涮肉火锅】分类：商户-餐饮；位置：C区L3；铺位号：CL303；经营
            品类：火锅/烤肉店；主营范围：火锅、涮肉；营业时间：10:30–22:00。
            【三出山·跷脚牛肉火锅】分类：商户-餐饮；位置：C区L3；铺位号：CL306；经营品类：火锅/烤肉店；营业时间：10:00–22:00。
            【皮爷咖啡】分类：商户-餐饮；位置：A区B1；铺位号：B152；经营品类：咖啡店；营业时间：08:00–22:00。
            【至正潮菜】分类：商户-餐饮；位置：A区L4；铺位号：L410；经营品类：中餐/地方菜；主营范围：潮汕菜、咖啡甜点。
            【业务问题】三出山·跷脚牛肉火锅在哪儿？ 【标准解答】您好，三出山·跷脚牛肉火锅位于C区L3CL306。
            【商户-餐饮汇总·C区L3】商户-餐饮·C区L3共 2 家：新京熹（C区L3 CL303）、三出山（C区L3 CL306）。
            【停车/停车券】分类：Agent-广告联动。提到「停车」时，联动停车缴费小程序。
            """;

    static List<EntityQuery.Candidate> candidates() {
        List<EntityQuery.Candidate> out = new ArrayList<>();
        int i = 0;
        for (EntityParser.Record r : EntityParser.parse(MALL)) {
            KnowledgeEntity e = new KnowledgeEntity();
            e.setId("e" + i++);
            e.setKnowledgeBaseId("kb");
            e.setName(r.name());
            e.setCategory(r.category());
            out.add(KnowledgeEntityService.candidate(e, r.fields()));
        }
        return out;
    }

    @Test
    void parsesFixedFormatRecordsOnly() {
        List<EntityParser.Record> records = EntityParser.parse(MALL);
        assertThat(records).extracting(EntityParser.Record::name).containsExactly(
                "挽肉七米", "旬舍", "新京熹·北京涮肉火锅", "三出山·跷脚牛肉火锅", "皮爷咖啡", "至正潮菜");
        Map<String, String> f = records.get(0).fields();
        assertThat(f.get("主营范围")).isEqualTo("火锅、涮肉、烤肉、牛肉料理及火锅配菜蘸料");
        assertThat(f.get("营业时间")).isEqualTo("10:30–22:00");
        assertThat(records.get(1).fields().get("品牌英文名")).isEqualTo("by Nagamoto");
        assertThat(records.get(2).fields().get("经营品类")).isEqualTo("火锅/烤肉店");
        assertThat(records.get(0).category()).isEqualTo("商户-餐饮");
    }

    @Test
    void manualStyleOneOffRecordsAreNotEntities() {
        // 操作手册里偶尔出现的「【菜单名】注意：…；备注：…」：字段不成批出现，不算条目
        String manual = """
                【应用设置】应用守护：开启时自动跳回播放界面；单机素材模式：断网使用。
                【新增分组】组内：勾选后可见；同级：勾选后可见；备注：若分组权限变化需重新登录。
                【服务器授权管理】注意：务必改成静态 IP 地址；备注：请总是选择允许。
                """;
        assertThat(EntityParser.parse(manual)).isEmpty();
        assertThat(EntityParser.parse(MALL + manual)).hasSize(6);
    }

    @Test
    void hotpotQuestionListsAllHotpotStores() {
        EntityQuery.Result r = EntityQuery.match("商场有哪些火锅店？", candidates());
        assertThat(r).isNotNull();
        assertThat(r.intent()).isEqualTo(EntityQuery.Intent.LIST);
        assertThat(r.terms()).containsExactly("火锅");
        assertThat(r.matches()).extracting(EntityQuery.Candidate::name)
                .containsExactlyInAnyOrder("挽肉七米", "新京熹·北京涮肉火锅", "三出山·跷脚牛肉火锅");
        // 资料把火锅和烤肉合在「火锅/烤肉店」一个分类里：名称带「火锅」的可以确认，只有合并分类的不能确认
        assertThat(r.confirmed()).extracting(EntityQuery.Hit::name)
                .containsExactlyInAnyOrder("新京熹·北京涮肉火锅", "三出山·跷脚牛肉火锅");
        assertThat(r.possible()).extracting(EntityQuery.Hit::name).containsExactly("挽肉七米");
        assertThat(r.possible().get(0).level()).isEqualTo(EntityQuery.Level.POSSIBLE_MERGED);
        String block = EntityQuery.block(r);
        assertThat(block).contains("可以确认的火锅店 2 家", "三出山·跷脚牛肉火锅（C区L3 CL306）",
                "还不能确认的 1 家（资料里只写了「火锅/烤肉店」，没有细分）", "不要说成一共有 3 家火锅店", "也不要说只有 2 家");
        assertThat(block).doesNotContain("名称里明确带", "资料里分类为");
        // 平台直答：确认的先说，不能确认的单独说
        String direct = EntityQuery.direct(r).text();
        assertThat(direct).startsWith("可以确认的火锅店有：").contains("另外还有 1 家", "不确定是不是火锅店");
        // 问数量：不把可能相关的算进确定数
        EntityQuery.Result count = EntityQuery.match("商场有多少家火锅店", candidates());
        assertThat(EntityQuery.direct(count).text()).contains("可以确认的火锅店有 2 家", "暂时无法确认火锅店一共有几家")
                .doesNotContain("一共有 3 家");
    }

    @Test
    void primaryFieldsFirstSoSideMentionsDoNotCount() {
        // 至正潮菜的主营范围里有「咖啡甜点」，但名称、品类不是咖啡：主要字段已经筛出皮爷咖啡，就不带它
        EntityQuery.Result r = EntityQuery.match("有哪些咖啡店", candidates());
        assertThat(r.matches()).extracting(EntityQuery.Candidate::name).containsExactly("皮爷咖啡");
        assertThat(r.secondary()).isFalse();
    }

    @Test
    void floorAndZoneAndCount() {
        assertThat(EntityQuery.terms("C区3楼有几家火锅")).contains("l3", "c区", "火锅");
        EntityQuery.Result r = EntityQuery.match("C区3楼有几家火锅", candidates());
        assertThat(r.intent()).isEqualTo(EntityQuery.Intent.COUNT);
        assertThat(r.matches()).hasSize(2);
        assertThat(EntityQuery.block(r)).contains("共 2 家", "先说一共 2 家");
        assertThat(EntityQuery.terms("负一楼有哪些店")).contains("b1");
        // 「餐厅」按分类「餐饮」筛，不只是名字带「餐厅」的
        assertThat(EntityQuery.match("C区3楼有哪些餐厅", candidates()).matches()).extracting(EntityQuery.Candidate::name)
                .containsExactlyInAnyOrder("旬舍", "新京熹·北京涮肉火锅", "三出山·跷脚牛肉火锅");
    }

    @Test
    void notAnEnumerationOrNothingMatches() {
        assertThat(EntityQuery.match("三出山几点开门", candidates())).isNull();
        // 没有条件词
        assertThat(EntityQuery.match("商场有哪些店", candidates())).isNull();
        // 资料里没有的条件：不按枚举答
        assertThat(EntityQuery.match("有哪些海底捞", candidates())).isNull();
    }

    @Test
    void checkFindsUnknownExtraAndMissingNames() {
        List<String> known = candidates().stream().map(EntityQuery.Candidate::name).toList();
        List<String> listed = List.of("挽肉七米", "新京熹·北京涮肉火锅", "三出山·跷脚牛肉火锅");
        String reply = """
                商场有以下火锅店：
                - 海底捞火锅（A区L5层）
                - 三出山·跷脚牛肉火锅（C区L3）
                - 皮爷咖啡
                """;
        EntityQuery.Check c = EntityQuery.check(reply, listed, known);
        assertThat(c.unknown()).containsExactly("海底捞火锅");
        assertThat(c.extra()).containsExactly("皮爷咖啡");
        assertThat(c.missing()).containsExactlyInAnyOrder("挽肉七米", "新京熹·北京涮肉火锅");
        assertThat(EntityQuery.check("商场有挽肉七米、新京熹·北京涮肉火锅、三出山·跷脚牛肉火锅。", listed, known).clean()).isTrue();
    }
}
