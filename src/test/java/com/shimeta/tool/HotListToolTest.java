package com.shimeta.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

class HotListToolTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final AgentToolRegistry registry = new AgentToolRegistry("", null);

    @Test void optInAndDisabled() {
        assertThat(registry.getToolDefinitions(null).toString()).doesNotContain("hot_list");
        assertThat(registry.getToolDefinitions(List.of())).isEmpty();
        assertThat(registry.getToolDefinitions(List.of("热榜工具")).toString()).contains("hot_list", "platform", "weibo");
        assertThat(registry.execute("hot_list", "{\"platform\":\"http://localhost\"}")).startsWith("工具执行失败");
        registry.setDisabledPlatformTools(Set.of("hot_list"));
        assertThat(registry.getToolDefinitions(List.of("hot_list"))).isEmpty();
        assertThat(registry.execute("hot_list", "{\"platform\":\"weibo\"}")).contains("停用");
    }

    @Test void sourceFieldsAndTimes() throws Exception {
        assertThat(parse(HotListTool.Source.KR, """
                {"id":42,"title":"文章","data":{"publishTime":1704067200000}}
                """)).contains("发布时间", "2024-01-01 08:00:00","36kr.com/p/42");
        assertThat(parse(HotListTool.Source.ZHIHU, """
                {"target":{"id":"42","title":"问题","created":1704067200}}
                """)).contains("提问时间","zhihu.com/question/42").doesNotContain("发布时间");
        assertThat(parse(HotListTool.Source.JUEJIN, """
                {"content":{"content_id":"42","title":"文章","ctime":0}}
                """)).contains("juejin.cn/post/42").doesNotContain("发布时间","1970");
        assertThat(parse(HotListTool.Source.WEIBO, """
                {"word":"#A&B#"}
                """)).contains("%23A%26B%23");
        assertThat(parse(HotListTool.Source.TOUTIAO, """
                {"Title":"事件","ClusterIdStr":"42","Url":"https://example.org/"}
                """)).contains("toutiao.com/trending/42").doesNotContain("example.org");
        assertThatThrownBy(() -> HotListTool.parse(HotListTool.Source.KR, mapper.readTree("{}")))
                .isInstanceOf(java.io.IOException.class);
    }

    private String parse(HotListTool.Source source, String row) throws Exception {
        return HotListTool.parse(source, mapper.readTree("{\"data\":[" + row + "]}")).toString();
    }

    @Test @EnabledIfSystemProperty(named = "hot.live", matches = "true")
    void liveFeeds() throws Exception {
        var test = registry.testHotList();
        System.out.println(test);
        for (var source : HotListTool.Source.values()) {
            String answer = registry.execute("hot_list", "{\"platform\":\"" + source.id + "\",\"limit\":2}");
            assertThat(answer).as(source.id).doesNotStartWith("工具执行失败");
            assertThat(mapper.readTree(answer).path("榜单").size()).isEqualTo(2);
        }
    }
}
