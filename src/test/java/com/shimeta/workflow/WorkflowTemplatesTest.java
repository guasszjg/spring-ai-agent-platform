package com.shimeta.workflow;

import com.shimeta.model.UserRole;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 模板库：每个平台模板填好空位后都能通过校验；存模板时资源会去掉 */
class WorkflowTemplatesTest {

    private final CurrentActor alice = new CurrentActor("u1", "alice", UserRole.DEVELOPER);

    private WorkflowTemplates templates(WorkflowService service, WorkflowTemplateRepository repository) {
        when(repository.findByOwnerIdOrderByCreatedAtDesc("u1")).thenReturn(List.of());
        return new WorkflowTemplates(repository, service);
    }

    @Test
    void everyBuiltinTemplatePassesValidationOnceFilled() {
        WorkflowService real = new WorkflowService(null, null, null, null, null, null);
        WorkflowService service = mock(WorkflowService.class);
        when(service.member()).thenReturn(real.member());
        when(service.navigation()).thenReturn(real.navigation());
        WorkflowTemplates templates = templates(service, mock(WorkflowTemplateRepository.class));
        WorkflowValidator validator = new WorkflowValidator();

        List<WorkflowTemplates.View> views = templates.list(alice);
        assertThat(views).extracting(WorkflowTemplates.View::id)
                .containsExactly("member", "triage", "navigation", "activity", "parking", "booking", "followup", "shops",
                        "repair", "order", "logistics", "feedback", "experts", "hub", "daily", "blank");
        for (WorkflowTemplates.View view : views) {
            Map<String, Object> values = new LinkedHashMap<>();
            view.slots().forEach(s -> values.put(s.key(), "knowledge".equals(s.kind()) ? List.of("kb1") : "t_" + s.key().hashCode()));
            if (!view.slots().isEmpty()) {
                assertThatThrownBy(() -> templates.use(alice, view.id(), "x", null, Map.of())).hasMessageContaining("请选好");
            }
            org.mockito.Mockito.clearInvocations(service);
            templates.use(alice, view.id(), "x", null, values);
            var captured = org.mockito.ArgumentCaptor.forClass(WorkflowDefinition.class);
            verify(service).createFrom(eq(alice), eq("x"), any(), any(), captured.capture());
            var issues = validator.validate(captured.getValue());
            // 空白流程本来就要自己补
            if (!"blank".equals(view.id())) {
                assertThat(issues).as(view.id()).isEmpty();
            }
        }
        var byId = new java.util.HashMap<String, WorkflowTemplates.View>();
        views.forEach(v -> byId.put(v.id(), v));
        assertThat(byId.get("repair").envs()).containsExactly("TICKET_API");
        assertThat(byId.get("logistics").envs()).containsExactly("ORDER_API", "LOGISTICS_API");
        assertThat(byId.get("experts").slots()).extracting(WorkflowTemplates.Slot::kind)
                .containsExactlyInAnyOrder("agent", "agent", "knowledge");
        assertThat(byId.get("hub").slots()).extracting(WorkflowTemplates.Slot::kind).containsOnly("workflow");
        assertThat(views).allSatisfy(v -> assertThat(v.id().equals("blank") || !v.guide().isEmpty()).as(v.id()).isTrue());
        assertThat(views.get(2).slots()).extracting(WorkflowTemplates.Slot::label)
                .containsExactlyInAnyOrder("导航工具：选候选", "导航工具：找目的地", "知识库");
    }

    @Test
    void savingStripsResources() {
        WorkflowDefinition def = WorkflowExecutorTest.parse("""
                {"schemaVersion":1,"nodes":[
                 {"id":"f","type":"FAQ","config":{"knowledgeBaseIds":["secret-kb"]}},
                 {"id":"r","type":"RETRIEVE","config":{"knowledgeBaseIds":["other-kb"]}},
                 {"id":"m","type":"LLM","config":{"providerId":"p1","model":"x","prompt":"hi"}},
                 {"id":"t","type":"TOOL","config":{"tool":"mcp_d01__mall_navigate","args":{}}}]}
                """);
        WorkflowDefinition blank = WorkflowTemplates.strip(def);
        String text = blank.nodes().toString();
        assertThat(text).doesNotContain("secret-kb", "other-kb", "p1", "mcp_d01");
        assertThat(blank.nodes().get(1).config()).containsEntry("kbLabel", "知识库 2");
        assertThat(blank.nodes().get(3).config()).containsEntry("toolLabel", "工具：mall_navigate");
    }
}
