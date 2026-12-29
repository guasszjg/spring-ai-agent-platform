package com.shimeta.workflow;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 编排本身的耗时：模型、知识库换成立即返回的假实现，预热 10 次后 4 并发各场景 100 次，P95 不超过 50 ms。
 * 真实模型和检索的耗时要在 208 上另测。
 */
class WorkflowCapacityTest {

    private final WorkflowExecutor executor = new WorkflowExecutor(new WorkflowValidator());

    private static WorkflowExecutor.Services fake(boolean faqHit) {
        return new WorkflowExecutor.Services() {
            @Override
            public WorkflowExecutor.FaqResult faq(String query) {
                return faqHit ? new WorkflowExecutor.FaqResult(new WorkflowExecutor.FaqAnswer("标准答案",
                        List.of(), List.of(), "f1", "命中"), null) : new WorkflowExecutor.FaqResult(null, "没命中");
            }

            @Override
            public WorkflowExecutor.Retrieved retrieve(String query) {
                return new WorkflowExecutor.Retrieved("资料".repeat(1000), List.of(), List.of());
            }

            @Override
            public WorkflowExecutor.Generation generate(WorkflowExecutor.LlmCall call) {
                return new WorkflowExecutor.Generation("回答", 100, 10, "fake");
            }
        };
    }

    @Test
    void orchestrationStaysUnder50ms() throws Exception {
        WorkflowDefinition member = WorkflowExecutorTest.parse("""
                {"schemaVersion":1,"nodes":[
                 {"id":"start","type":"START","config":{"inputs":[]}},
                 {"id":"faq","type":"FAQ","config":{}},
                 {"id":"faqReply","type":"REPLY","config":{"from":"faq"}},
                 {"id":"search","type":"RETRIEVE","config":{}},
                 {"id":"model","type":"LLM","config":{"prompt":"简短回答","evidence":"search"}},
                 {"id":"modelReply","type":"REPLY","config":{"from":"model"}},
                 {"id":"down","type":"REPLY","config":{"text":"稍后再试"}},
                 {"id":"end","type":"END","config":{}}],
                "edges":[
                 {"from":"start","port":"next","to":"faq"},
                 {"from":"faq","port":"hit","to":"faqReply"},
                 {"from":"faq","port":"miss","to":"search"},
                 {"from":"faq","port":"error","to":"down"},
                 {"from":"search","port":"found","to":"model"},
                 {"from":"search","port":"empty","to":"down"},
                 {"from":"search","port":"error","to":"down"},
                 {"from":"model","port":"next","to":"modelReply"},
                 {"from":"model","port":"error","to":"down"},
                 {"from":"faqReply","port":"next","to":"end"},
                 {"from":"modelReply","port":"next","to":"end"},
                 {"from":"down","port":"next","to":"end"}]}
                """);
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (boolean hit : new boolean[]{true, false}) {
                for (int i = 0; i < 10; i++) {
                    executor.execute(member, "几点开门", Map.of(), fake(hit), null);
                }
                List<Callable<Long>> runs = Collections.nCopies(100, () -> {
                    long began = System.nanoTime();
                    executor.execute(member, "几点开门", Map.of(), fake(hit), null);
                    return (System.nanoTime() - began) / 1_000_000;
                });
                List<Long> ms = new ArrayList<>();
                for (var future : pool.invokeAll(runs)) {
                    ms.add(future.get());
                }
                Collections.sort(ms);
                System.out.println("workflow " + (hit ? "faq-hit" : "llm") + " P50=" + ms.get(49) + "ms P95=" + ms.get(94) + "ms");
                assertThat(ms.get(94)).isLessThanOrEqualTo(50);
            }
        }
    }
}
