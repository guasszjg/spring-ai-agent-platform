package com.shimeta.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowDeepNodeTest {

    private static WorkflowDefinition parse(String replyPartial, String edges) {
        try {
            return new ObjectMapper().readValue("""
                    {"schemaVersion":1,"nodes":[
                     {"id":"start","type":"START","config":{}},
                     {"id":"deep","type":"DEEP_RETRIEVE","config":{"knowledgeBaseIds":["k"],"profile":"AUTO"}},
                     {"id":"ok","type":"REPLY","config":{"from":"deep"}},
                     {"id":"some","type":"REPLY","config":{"text":"%s"}},
                     {"id":"none","type":"REPLY","config":{"text":"没查到 {{deep.coverage}}"}},
                     {"id":"bad","type":"REPLY","config":{"text":"出错了"}},
                     {"id":"end","type":"END","config":{}}
                    ],"edges":[%s
                     {"from":"ok","port":"next","to":"end"},{"from":"some","port":"next","to":"end"},
                     {"from":"none","port":"next","to":"end"},{"from":"bad","port":"next","to":"end"}]}
                    """.formatted(replyPartial, edges), WorkflowDefinition.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static final String ALL = """
            {"from":"start","port":"next","to":"deep"},
            {"from":"deep","port":"complete","to":"ok"},{"from":"deep","port":"partial","to":"some"},
            {"from":"deep","port":"empty","to":"none"},{"from":"deep","port":"error","to":"bad"},""";

    private final WorkflowValidator validator = new WorkflowValidator();

    @Test
    void allFourPortsMustBeWiredAndOutputsReferenceable() {
        assertEquals(List.of(), validator.validate(parse("部分：{{deep.text}} {{deep.stopReason}}", ALL)));
        assertFalse(validator.validate(parse("x", ALL.replace("""
                ,{"from":"deep","port":"partial","to":"some"}""", ""))).isEmpty());
        // 不存在的字段发布时拦下
        assertFalse(validator.validate(parse("{{deep.secret}}", ALL)).isEmpty());
    }

    @Test
    void errorBranchCannotReadEvidence() {
        String swapped = ALL.replace("\"to\":\"bad\"", "\"to\":\"tmp\"").replace("\"to\":\"some\"", "\"to\":\"bad\"")
                .replace("\"to\":\"tmp\"", "\"to\":\"some\"");
        assertTrue(validator.validate(parse("{{deep.text}}", swapped)).stream()
                .anyMatch(i -> "BAD_REFERENCE".equals(i.code())));
    }
}
