package com.shimeta.workflow;

import com.shimeta.model.Agent;
import com.shimeta.model.UserRole;
import com.shimeta.repository.AgentRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.AgentService;
import com.shimeta.service.OwnerNameResolver;
import com.shimeta.service.ResourceAuthorizationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 权限隔离、草稿冲突、发布、绑定和回滚。仓储用内存 Map 代替 */
class WorkflowServiceTest {

    private final Map<String, WorkflowRecord> records = new LinkedHashMap<>();
    private final Map<String, WorkflowVersion> versionRows = new LinkedHashMap<>();
    private final Map<String, WorkflowBinding> bindingRows = new LinkedHashMap<>();
    private final Map<String, Agent> agentRows = new LinkedHashMap<>();
    private final List<WorkflowBindingLog> logRows = new ArrayList<>();

    private final CurrentActor alice = new CurrentActor("u1", "alice", UserRole.DEVELOPER);
    private final CurrentActor bob = new CurrentActor("u2", "bob", UserRole.DEVELOPER);
    private final CurrentActor viewer = new CurrentActor("u3", "viewer", UserRole.VIEWER);
    private final CurrentActor admin = new CurrentActor("u0", "admin", UserRole.SUPER_ADMIN);

    private WorkflowService service;
    private WorkflowRecordRepository workflowRepo;

    @BeforeEach
    void setUp() {
        WorkflowRecordRepository workflows = mock(WorkflowRecordRepository.class);
        workflowRepo = workflows;
        when(workflows.save(any())).thenAnswer(i -> {
            WorkflowRecord r = i.getArgument(0);
            records.put(r.getId(), r);
            return r;
        });
        when(workflows.findById(anyString())).thenAnswer(i -> Optional.ofNullable(records.get(i.<String>getArgument(0))));
        when(workflows.lock(anyString())).thenAnswer(i -> Optional.ofNullable(records.get(i.<String>getArgument(0))));
        when(workflows.findAll()).thenAnswer(i -> new ArrayList<>(records.values()));
        when(workflows.findByOwnerId(anyString())).thenAnswer(i -> records.values().stream()
                .filter(r -> r.getOwnerId().equals(i.getArgument(0))).toList());

        WorkflowVersionRepository versions = mock(WorkflowVersionRepository.class);
        when(versions.save(any())).thenAnswer(i -> {
            WorkflowVersion v = i.getArgument(0);
            versionRows.put(v.getId(), v);
            return v;
        });
        when(versions.findById(anyString())).thenAnswer(i -> Optional.ofNullable(versionRows.get(i.<String>getArgument(0))));
        when(versions.findByWorkflowIdOrderByVersionNoDesc(anyString())).thenAnswer(i -> versionsOf(i.getArgument(0)));
        when(versions.findFirstByWorkflowIdOrderByVersionNoDesc(anyString()))
                .thenAnswer(i -> versionsOf(i.getArgument(0)).stream().findFirst());

        WorkflowBindingRepository bindings = mock(WorkflowBindingRepository.class);
        when(bindings.save(any())).thenAnswer(i -> {
            WorkflowBinding b = i.getArgument(0);
            bindingRows.put(b.getAgentId(), b);
            return b;
        });
        when(bindings.findById(anyString())).thenAnswer(i -> Optional.ofNullable(bindingRows.get(i.<String>getArgument(0))));
        when(bindings.lock(anyString())).thenAnswer(i -> Optional.ofNullable(bindingRows.get(i.<String>getArgument(0))));
        when(bindings.findByWorkflowId(anyString())).thenAnswer(i -> bindingRows.values().stream()
                .filter(b -> b.getWorkflowId().equals(i.getArgument(0))).toList());

        WorkflowBindingLogRepository logs = mock(WorkflowBindingLogRepository.class);
        when(logs.save(any())).thenAnswer(i -> {
            logRows.add(0, i.getArgument(0));
            return i.getArgument(0);
        });
        when(logs.findTop20ByAgentIdOrderByCreatedAtDesc(anyString())).thenReturn(logRows);

        AgentRepository agents = mock(AgentRepository.class);
        when(agents.findById(anyString())).thenAnswer(i -> Optional.ofNullable(agentRows.get(i.<String>getArgument(0))));
        when(agents.existsById(anyString())).thenAnswer(i -> agentRows.containsKey(i.<String>getArgument(0)));
        when(agents.save(any())).thenAnswer(i -> i.getArgument(0));

        AgentService agentService = mock(AgentService.class);
        when(agentService.copyAgent(anyString(), any())).thenAnswer(i -> {
            Agent copy = new Agent();
            copy.setId("copy-" + agentRows.size());
            copy.setName("副本");
            copy.setOwnerId(i.<CurrentActor>getArgument(1).getUserId());
            agentRows.put(copy.getId(), copy);
            return copy;
        });
        ResourceAuthorizationService authorization = mock(ResourceAuthorizationService.class);
        when(authorization.canViewAgent(any(), any())).thenAnswer(i -> owns(i.getArgument(0), i.getArgument(1)));
        when(authorization.canManageAgent(any(), any())).thenAnswer(i -> owns(i.getArgument(0), i.getArgument(1)));
        OwnerNameResolver names = mock(OwnerNameResolver.class);
        when(names.usernames(any())).thenReturn(Map.of());

        service = new WorkflowService(workflows, versions, bindings, logs, new WorkflowValidator(), agents,
                agentService, authorization, names, new WorkflowResources(
                        mock(com.shimeta.repository.KnowledgeBaseRepository.class), authorization,
                        mock(com.shimeta.service.LlmGatewayService.class)));
    }

    private static boolean owns(CurrentActor actor, Agent agent) {
        return actor.isSuperAdmin() || actor.getUserId().equals(agent.getOwnerId());
    }

    private List<WorkflowVersion> versionsOf(String workflowId) {
        return versionRows.values().stream().filter(v -> v.getWorkflowId().equals(workflowId))
                .sorted((a, b) -> b.getVersionNo() - a.getVersionNo()).toList();
    }

    private static HttpStatus status(Runnable action) {
        try {
            action.run();
            return HttpStatus.OK;
        } catch (WorkflowException e) {
            return (HttpStatus) e.status();
        }
    }

    @Test
    void ownersAreIsolated() {
        WorkflowService.Detail mine = service.create(alice, "会员问答", null, "DEMO");
        assertThat(service.list(alice, null, null, 1, 10).getTotal()).isEqualTo(1);
        assertThat(service.list(bob, null, null, 1, 10).getTotal()).isZero();
        assertThat(service.list(admin, null, null, 1, 10).getTotal()).isEqualTo(1);
        assertThat(status(() -> service.detail(bob, mine.id()))).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(status(() -> service.saveDraft(bob, mine.id(), 1L, mine.definition()))).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(status(() -> service.publish(bob, mine.id(), 1L, null))).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(status(() -> service.list(viewer, null, null, 1, 10))).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void staleSaveConflictsAndBrokenGraphCannotPublish() {
        WorkflowService.Detail blank = service.create(alice, "空白", null, "BLANK");
        assertThatThrownBy(() -> service.publish(alice, blank.id(), 1L, null)).hasMessageContaining("不能发布");
        assertThat(versionRows).isEmpty();

        WorkflowService.Detail saved = service.saveDraft(alice, blank.id(), 1L, blank.definition());
        assertThat(saved.revision()).isEqualTo(2);
        assertThat(status(() -> service.saveDraft(alice, blank.id(), 1L, blank.definition()))).isEqualTo(HttpStatus.CONFLICT);
        assertThat(status(() -> service.publish(alice, blank.id(), 1L, null))).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void publishBindRollbackAndArchive() {
        WorkflowService.Detail flow = service.create(alice, "问答", null, "DEMO");
        WorkflowService.VersionInfo v1 = service.publish(alice, flow.id(), 1L, "首版");
        assertThat(service.publish(alice, flow.id(), 1L, null).id()).isEqualTo(v1.id());

        WorkflowService.BindingInfo bound = service.createWorkflowAgent(alice, flow.id(), "source", v1.id(), "问答助手");
        assertThat(bound.version()).isEqualTo(1);
        assertThat(bound.agentName()).isEqualTo("问答助手");

        // 改草稿、发新版本都不动线上绑定
        service.saveDraft(alice, flow.id(), 1L, flow.definition());
        assertThat(service.detail(alice, flow.id()).unpublished()).isTrue();
        WorkflowService.VersionInfo v2 = service.publish(alice, flow.id(), 2L, null);
        assertThat(v2.version()).isEqualTo(2);
        assertThat(service.agentBinding(alice, bound.agentId()).version()).isEqualTo(1);

        assertThat(service.switchVersion(alice, bound.agentId(), v2.id(), 1L, "升级").version()).isEqualTo(2);
        assertThat(status(() -> service.switchVersion(alice, bound.agentId(), v1.id(), 1L, null))).isEqualTo(HttpStatus.CONFLICT);
        WorkflowService.BindingInfo back = service.switchVersion(alice, bound.agentId(), v1.id(), 2L, "回滚");
        assertThat(back.version()).isEqualTo(1);
        assertThat(back.history()).extracting(WorkflowService.LogInfo::toVersion).containsExactly(1, 2, 1);
        assertThat(status(() -> service.switchVersion(bob, bound.agentId(), v2.id(), 3L, null))).isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(status(() -> service.update(alice, flow.id(), null, null, "ARCHIVED"))).isEqualTo(HttpStatus.CONFLICT);
        agentRows.clear();
        assertThat(service.update(alice, flow.id(), null, null, "ARCHIVED").status()).isEqualTo("ARCHIVED");
        assertThat(status(() -> service.publish(alice, flow.id(), 2L, null))).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void newAgentsCanBeSwitchedOffForRollback() {
        WorkflowService.Detail flow = service.create(alice, "问答", null, "DEMO");
        WorkflowService.VersionInfo v1 = service.publish(alice, flow.id(), 1L, null);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "newAgentsEnabled", false);
        assertThat(status(() -> service.createWorkflowAgent(alice, flow.id(), "source", v1.id(), "新的")))
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(bindingRows).isEmpty();
    }

    @Test
    void iconsAndDelete() {
        org.mockito.Mockito.doAnswer(i -> records.remove(i.<WorkflowRecord>getArgument(0).getId()))
                .when(workflowRepo).delete(any());
        WorkflowService.Detail flow = service.create(alice, "问答", null, "MEMBER");
        assertThat(flow.icon()).isEqualTo("chat");
        assertThat(service.update(alice, flow.id(), null, null, null, "gift").icon()).isEqualTo("gift");
        assertThat(service.copy(alice, flow.id()).icon()).isEqualTo("gift");
        assertThat(status(() -> service.update(alice, flow.id(), null, null, null, "x"))).isEqualTo(HttpStatus.BAD_REQUEST);

        service.saveDraft(alice, flow.id(), 1L, service.create(alice, "示例", null, "DEMO").definition());
        WorkflowService.VersionInfo v1 = service.publish(alice, flow.id(), 2L, null);
        service.createWorkflowAgent(alice, flow.id(), "source", v1.id(), "在用");
        assertThat(status(() -> service.delete(alice, flow.id()))).isEqualTo(HttpStatus.CONFLICT);
        assertThat(status(() -> service.delete(bob, flow.id()))).isEqualTo(HttpStatus.NOT_FOUND);
        agentRows.clear();
        service.delete(alice, flow.id());
        assertThat(records).doesNotContainKey(flow.id());
    }

    @Test
    void memberTemplatePublishesAndBadReferencesDoNot() {
        WorkflowService.Detail member = service.create(alice, "会员问答", null, "MEMBER");
        // 没选知识库不能发布
        assertThatThrownBy(() -> service.publish(alice, member.id(), 1L, null)).hasMessageContaining("请选择知识库");

        WorkflowValidator validator = new WorkflowValidator();
        WorkflowDefinition def = member.definition();
        // 没命中的路上没有 FAQ 答案；查不到的路上没有资料
        for (String text : List.of("{{faq.answer}}", "{{search.text}}", "{{model.text}}")) {
            List<WorkflowDefinition.Node> nodes = def.nodes().stream().map(n -> n.id().equals("unknown")
                    ? new WorkflowDefinition.Node(n.id(), n.type(), Map.of("text", text)) : n).toList();
            assertThat(validator.validate(new WorkflowDefinition(1, nodes, def.edges(), def.layout())))
                    .extracting(WorkflowValidator.Issue::code).containsExactly("BAD_REFERENCE");
        }
    }
}