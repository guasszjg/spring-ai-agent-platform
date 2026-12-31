package com.shimeta.workflow;

import com.shimeta.model.ResourceGrant;
import com.shimeta.model.UserRole;
import com.shimeta.repository.ResourceGrantRepository;
import com.shimeta.repository.UserRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 协作权限、版本对比、导出去掉密钥 */
class WorkflowShareDiffTest {

    private static WorkflowDefinition.Node node(String id, String type, Map<String, Object> config) {
        return new WorkflowDefinition.Node(id, type, config);
    }

    private static WorkflowDefinition def(List<WorkflowDefinition.Node> nodes, WorkflowDefinition.Edge... edges) {
        return new WorkflowDefinition(1, nodes, List.of(edges), Map.of());
    }

    @Test
    void grantsDecideTheLevel() {
        ResourceGrantRepository grants = mock(ResourceGrantRepository.class);
        WorkflowAccess access = new WorkflowAccess(grants, mock(UserRepository.class));
        WorkflowRecord record = new WorkflowRecord();
        record.setId("w1");
        record.setOwnerId("u1");
        CurrentActor bob = new CurrentActor("u2", "bob", UserRole.DEVELOPER);

        assertThat(access.level(new CurrentActor("u1", "a", UserRole.DEVELOPER), record)).isEqualTo(WorkflowAccess.Level.OWNER);
        assertThat(access.level(bob, record)).isNull();
        when(grants.findByResourceTypeAndResourceIdAndGranteeUserId("WORKFLOW", "w1", "u2"))
                .thenReturn(Optional.of(new ResourceGrant("WORKFLOW", "w1", "u2", "bob", "EDIT", "a")));
        assertThat(access.level(bob, record)).isEqualTo(WorkflowAccess.Level.EDIT);
    }

    @Test
    void diffIgnoresSecretsContentAndFindsChanges() {
        WorkflowDefinition before = def(List.of(node("start", "START", Map.of()), node("r", "REPLY", Map.of("text", "旧")),
                node("h", "HANDOFF", Map.of("webhook", "https://a"))), new WorkflowDefinition.Edge("start", "next", "r"));
        WorkflowDefinition after = def(List.of(node("start", "START", Map.of()), node("r", "REPLY", Map.of("text", "新")),
                node("h", "HANDOFF", Map.of("webhook", "https://b")), node("e", "END", Map.of())),
                new WorkflowDefinition.Edge("start", "next", "e"));

        WorkflowDiff.Result diff = WorkflowDiff.compare(before, after);

        assertThat(diff.added()).extracting(WorkflowDiff.NodeRef::id).containsExactly("e");
        assertThat(diff.removed()).isEmpty();
        assertThat(diff.changed()).extracting(WorkflowDiff.NodeChange::id).containsExactly("r", "h");
        assertThat(diff.changed().get(1).fields().get(0).after()).isEqualTo("（已改）");
        assertThat(diff.edgesAdded()).hasSize(1);
        assertThat(diff.edgesRemoved()).hasSize(1);
    }

    @Test
    void exportedDefinitionsCarryNoResourcesOrSecrets() {
        WorkflowDefinition out = WorkflowTemplates.strip(def(List.of(
                node("f", "FAQ", Map.of("knowledgeBaseIds", List.of("kb-1"))),
                node("m", "LLM", Map.of("providerId", "p", "model", "x", "prompt", "你好")),
                node("h", "HTTP", Map.of("headers", List.of("Authorization: k"), "url", "https://x")))));
        assertThat(out.nodes().get(0).config()).containsEntry("knowledgeBaseIds", List.of());
        assertThat(out.nodes().get(1).config()).containsOnlyKeys("prompt");
        assertThat(out.nodes().get(2).config()).containsOnlyKeys("url");
    }
}
