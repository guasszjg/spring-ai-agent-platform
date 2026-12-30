package com.shimeta.service.share;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentStatus;
import com.shimeta.workflow.WorkflowRecord;
import com.shimeta.workflow.WorkflowRecordRepository;
import com.shimeta.workflow.WorkflowVersion;
import com.shimeta.workflow.WorkflowVersionRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkflowShareTargetsTest {

    private final WorkflowRecordRepository workflows = mock(WorkflowRecordRepository.class);
    private final WorkflowVersionRepository versions = mock(WorkflowVersionRepository.class);
    private final WorkflowShareTargets targets = new WorkflowShareTargets(workflows, versions);

    private void online(boolean online) {
        WorkflowRecord record = mock(WorkflowRecord.class);
        when(record.getId()).thenReturn("w1");
        when(record.getName()).thenReturn("问答");
        when(record.getOwnerId()).thenReturn("u1");
        when(record.getReleaseState()).thenReturn(online ? WorkflowRecord.ONLINE : "OFFLINE");
        when(record.getOnlineVersionId()).thenReturn("v1");
        when(workflows.findById("w1")).thenReturn(Optional.of(record));
        String definition = """
                {"schemaVersion":1,"nodes":[{"id":"start","type":"START","config":{"inputs":[
                {"name":"vip","type":"boolean"},{"name":"floor","type":"number","required":true},
                {"name":"device","type":"string","fromTerminal":true}]}}],"edges":[],"layout":{}}""";
        when(versions.findById("v1")).thenReturn(Optional.of(new WorkflowVersion("v1", "w1", 1, definition, 1, null, "u1")));
    }

    @Test
    void onlineWorkflowLooksLikeARunningAgentWithItsVisitorInputs() {
        online(true);
        Agent agent = targets.find("wf:w1").orElseThrow();
        assertThat(agent.getId()).isEqualTo("wf:w1");
        assertThat(agent.getOwnerId()).isEqualTo("u1");
        assertThat(agent.getStatus()).isEqualTo(AgentStatus.RUNNING);
        assertThat(agent.getPromptVariables()).extracting("key").containsExactly("vip", "floor");
    }

    @Test
    void offlineWorkflowIsNotRunning() {
        online(false);
        assertThat(targets.find("wf:w1").orElseThrow().getStatus()).isEqualTo(AgentStatus.DISABLED);
    }

    @Test
    void visitorTextIsConvertedToDeclaredTypes() {
        online(true);
        Map<String, Object> typed = targets.typedInputs("wf:w1", Map.of("vip", "true", "floor", "3", "note", "x"));
        assertThat(typed).containsEntry("vip", true).containsEntry("floor", new BigDecimal("3")).containsEntry("note", "x");
    }
}
