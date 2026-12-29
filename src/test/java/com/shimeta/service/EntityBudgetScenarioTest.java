package com.shimeta.service;

import com.shimeta.service.entity.EntityQuery;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 小窗口场景：上下文 2048、最大输出 256、绑定 4 个 MCP 工具。
 * 按 AiChatService 和 KnowledgeBaseService 的实际算法分预算，名单不超过分到的 token，正文还有剩余。
 */
class EntityBudgetScenarioTest {

    private static String fakeTool(int i) {
        StringBuilder sb = new StringBuilder("{\"type\":\"function\",\"function\":{\"name\":\"mcp_tool_" + i
                + "\",\"description\":\"查询设备状态、节目排期和门店信息，返回结构化结果\",\"parameters\":{\"type\":\"object\",\"properties\":{");
        for (int p = 0; p < 6; p++) {
            sb.append(p == 0 ? "" : ",").append("\"param").append(p).append("\":{\"type\":\"string\",\"description\":\"参数说明第")
                    .append(p).append("项，填写设备编号或门店编号\"}");
        }
        return sb.append("}}}}").toString();
    }

    @Test
    void smallWindowWithFourToolsKeepsListInsideAllocation() {
        ContextWindowPlanner.Plan plan = ContextWindowPlanner.plan(2048, 256);
        StringBuilder tools = new StringBuilder("[");
        for (int i = 0; i < 4; i++) {
            tools.append(i == 0 ? "" : ",").append(fakeTool(i));
        }
        int toolTokens = AiChatService.estimateTokens(tools.append("]").toString());
        String system = "你是商场的导购助手，回答要简短、口语化，只根据资料回答，资料里没有的说不知道。".repeat(3);
        String user = "商场有哪些火锅店？";
        int knowledge = plan.inputBudget() - toolTokens - ContextWindowPlanner.messageTokens(system)
                - ContextWindowPlanner.messageTokens(user) - AiChatService.KNOWLEDGE_FRAME_TOKENS;
        assertThat(knowledge).isGreaterThanOrEqualTo(ContextWindowPlanner.MIN_KNOWLEDGE_TOKENS);

        List<EntityQuery.Candidate> list = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            Map<String, String> f = new LinkedHashMap<>();
            f.put("位置", "C区L" + (i % 5 + 1));
            f.put("经营品类", i % 3 == 0 ? "火锅" : "火锅/烤肉店");
            String name = (i % 3 == 0 ? "测试火锅" : "测试烤肉") + i + "号";
            list.add(new EntityQuery.Candidate("s" + i, "kb", name, f.get("位置"), "商户", f, Set.of(), Set.of(), Map.of()));
        }
        for (String q : List.of(user, "商场有几家火锅店？")) {
            EntityQuery.Result r = EntityQuery.match(q, list);
            int alloc = Math.max(0, knowledge * 2 / 3);
            int maxChars = EntityQuery.charsForTokens(alloc - KnowledgeBaseService.ENTITY_WRAP_TOKENS);
            EntityQuery.Block b = EntityQuery.block(r, maxChars);
            assertThat(b).as("问「%s」知识预算 %d", q, knowledge).isNotNull();
            int used = EntityQuery.tokensForChars(b.text().length()) + KnowledgeBaseService.ENTITY_WRAP_TOKENS;
            assertThat(used).isLessThanOrEqualTo(alloc);
            assertThat(knowledge - used).isPositive();
            assertThat(b.text()).contains("可以确认的火锅店 20 家");
        }
    }
}
