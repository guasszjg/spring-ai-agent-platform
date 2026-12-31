package com.shimeta.service;

import com.shimeta.controller.OpenMcpController;
import com.shimeta.workflow.WorkflowRecord;
import com.shimeta.workflow.WorkflowRecordRepository;
import com.shimeta.workflow.WorkflowVersion;
import com.shimeta.workflow.WorkflowVersionRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 工作流当工具 */
class WorkflowToolServiceTest {

    private final WorkflowRecordRepository workflows = mock(WorkflowRecordRepository.class);
    private final WorkflowVersionRepository versions = mock(WorkflowVersionRepository.class);
    private final WorkflowToolService service =
            new WorkflowToolService(workflows, versions, mock(WorkflowTaskService.class));

    private void workflow(String owner) {
        WorkflowRecord record = mock(WorkflowRecord.class);
        when(record.getId()).thenReturn("11111111-2222-3333-4444-555555555555");
        when(record.getName()).thenReturn("查积分");
        when(record.getOwnerId()).thenReturn(owner);
        when(record.getReleaseState()).thenReturn(WorkflowRecord.ONLINE);
        when(record.getOnlineVersionId()).thenReturn("v1");
        WorkflowVersion version = mock(WorkflowVersion.class);
        when(version.getDefinition()).thenReturn("""
                {"schemaVersion":1,"nodes":[{"id":"start","type":"START","config":{"inputs":[
                {"name":"level","type":"string","required":true},{"name":"device","fromTerminal":true}]}}],"edges":[]}
                """);
        when(workflows.findAll()).thenReturn(List.of(record));
        when(versions.findById("v1")).thenReturn(Optional.of(version));
    }

    @Test
    void onlyTheOwnersOnlineWorkflowsBecomeTools() {
        workflow("u1");
        var specs = service.specs("u1");
        assertEquals("mcp_workflow_11111111222233334444555555555555", specs.get(0).functionName());
        assertTrue(specs.get(0).functionName().length() <= 64);
        assertEquals(List.of("message", "level"), specs.get(0).inputSchema().get("required"));
        assertTrue(!((Map<?, ?>) specs.get(0).inputSchema().get("properties")).containsKey("device"));
        assertTrue(service.specs("u2").isEmpty());
        assertTrue(service.specs((String) null).isEmpty());
    }

    @Test
    void mcpListsNothingWithoutAKey() {
        workflow("u1");
        var response = new OpenMcpController(service).handle(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list"));
        assertEquals(Map.of("tools", List.of()), response.getBody().get("result"));
    }
}
