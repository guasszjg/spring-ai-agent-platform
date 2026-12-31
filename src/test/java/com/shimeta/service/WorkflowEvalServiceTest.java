package com.shimeta.service;

import com.shimeta.workflow.WorkflowEvalCase;
import com.shimeta.workflow.WorkflowExecutor;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 评测的规则判断 */
class WorkflowEvalServiceTest {

    private static WorkflowEvalCase kase(String contain, String exclude, String node) {
        WorkflowEvalCase c = new WorkflowEvalCase("c", "w");
        c.set("停车怎么收费", contain, exclude, node, null);
        return c;
    }

    private final List<WorkflowExecutor.Step> path = List.of(new WorkflowExecutor.Step("faq", "FAQ", "hit", null));

    @Test
    void judgesKeywordsNodeAndErrors() {
        assertThat(WorkflowEvalService.judge(kase("首小时 免费;地下", "不知道", "faq"), "首小时免费，地下车库", path)).isNull();
        assertThat(WorkflowEvalService.judge(kase("5 元", null, null), "首小时免费", path)).contains("缺少");
        assertThat(WorkflowEvalService.judge(kase(null, "免费", null), "首小时免费", path)).contains("不该出现");
        assertThat(WorkflowEvalService.judge(kase(null, null, "llm"), "首小时免费", path)).contains("没走到");
        assertThat(WorkflowEvalService.judge(kase(null, null, null), " ", path)).isEqualTo("没有回答");
        assertThat(WorkflowEvalService.judge(kase(null, null, null), "抱歉",
                List.of(new WorkflowExecutor.Step("faq", "FAQ", "error", null)))).contains("出错");
    }
}
