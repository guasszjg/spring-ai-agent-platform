package com.shimeta.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowOptionsTest {

    private final WorkflowValidator validator = new WorkflowValidator();
    private final WorkflowExecutor executor = new WorkflowExecutor(validator);

    private WorkflowDefinition flow() throws Exception {
        return new ObjectMapper().readValue("""
                {"schemaVersion":1,"nodes":[
                {"id":"start","type":"START","config":{}},
                {"id":"ask","type":"OPTIONS","config":{"text":"您要问哪类？","options":[{"port":"park","label":"停车缴费"},{"port":"vip","label":"会员积分"}]}},
                {"id":"parkReply","type":"REPLY","config":{"text":"选了{{ask.choice}}，问题：{{start.message}}"}},
                {"id":"human","type":"HANDOFF","config":{"text":"已为您转人工"}},
                {"id":"end","type":"END","config":{}}],
                "edges":[{"from":"start","port":"next","to":"ask"},{"from":"ask","port":"park","to":"parkReply"},
                {"from":"ask","port":"vip","to":"human"},{"from":"parkReply","port":"next","to":"end"},
                {"from":"human","port":"next","to":"end"}],"layout":{}}""", WorkflowDefinition.class);
    }

    @Test
    void pausesWithNumberedOptionsAndResumesOnTheChosenPort() throws Exception {
        assertThat(validator.validate(flow())).isEmpty();
        WorkflowExecutor.Result first = executor.execute(flow(), "怎么弄", null);
        assertThat(first.reply()).isEqualTo("您要问哪类？\n\n1. 停车缴费\n2. 会员积分");
        assertThat(first.options()).containsExactly("停车缴费", "会员积分");
        var pause = first.pause();
        WorkflowExecutor.Result next = executor.resume(flow(), pause.message(), null, null, null,
                new WorkflowExecutor.Resume(pause.nodeId(), "park", pause.variables()));
        assertThat(next.reply()).isEqualTo("选了停车缴费，问题：怎么弄");
        assertThat(next.pause()).isNull();
    }

    @Test
    void recognisesNumberExactTextOrTheOnlyCloseOption() throws Exception {
        var ask = flow().nodes().get(1);
        assertThat(WorkflowExecutor.chosenPort(ask, "2")).isEqualTo("vip");
        assertThat(WorkflowExecutor.chosenPort(ask, "停车缴费。")).isEqualTo("park");
        assertThat(WorkflowExecutor.chosenPort(ask, "会员")).isEqualTo("vip");
        assertThat(WorkflowExecutor.chosenPort(ask, "9")).isNull();
        assertThat(WorkflowExecutor.chosenPort(ask, "洗手间在哪")).isNull();
    }

    @Test
    void handoffWebhookOnlyAllowsOfficialRobotHosts() {
        assertThat(HandoffNotifier.allowed("https://open.feishu.cn/open-apis/bot/v2/hook/x")).isTrue();
        assertThat(HandoffNotifier.allowed("https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=x")).isTrue();
        assertThat(HandoffNotifier.allowed("http://open.feishu.cn/x")).isFalse();
        assertThat(HandoffNotifier.allowed("https://127.0.0.1/x")).isFalse();
        assertThat(HandoffNotifier.allowed("https://open.feishu.cn.evil.com/x")).isFalse();
        assertThat(HandoffNotifier.payload("https://oapi.dingtalk.com/robot/send", "a"))
                .isEqualTo(Map.of("msgtype", "text", "text", Map.of("content", "a")));
        assertThat(List.of()).isEmpty();
    }
}