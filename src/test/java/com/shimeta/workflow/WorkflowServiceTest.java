package com.shimeta.workflow;

import com.shimeta.model.UserRole;
import com.shimeta.security.CurrentActor;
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
    private final List<WorkflowReleaseLog> logRows = new ArrayList<>();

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
        when(versions.findFirstByWorkflowIdAndDeletedFalseOrderByVersionNoDesc(anyString()))
                .thenAnswer(i -> versionsOf(i.getArgument(0)).stream().filter(v -> !v.isDeleted()).findFirst());

        WorkflowReleaseLogRepository logs = mock(WorkflowReleaseLogRepository.class);
        when(logs.save(any())).thenAnswer(i -> {
            logRows.add(0, i.getArgument(0));
            return i.getArgument(0);
        });
        when(logs.findTop200ByWorkflowIdOrderByCreatedAtDesc(anyString())).thenReturn(logRows);

        ResourceAuthorizationService authorization = mock(ResourceAuthorizationService.class);
        OwnerNameResolver names = mock(OwnerNameResolver.class);
        when(names.usernames(any())).thenReturn(Map.of());

        service = new WorkflowService(workflows, versions, logs, new WorkflowValidator(), names,
                new WorkflowResources(mock(com.shimeta.repository.KnowledgeBaseRepository.class), authorization,
                        mock(com.shimeta.service.LlmGatewayService.class)));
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
    void deletingVersionsHidesThemAndKeepsNumbering() {
        WorkflowService.Detail w = service.create(alice, "会员问答", null, "DEMO");
        WorkflowService.VersionInfo v1 = service.publish(alice, w.id(), w.revision(), "一");
        service.online(alice, w.id(), v1.id(), w.releaseRevision(), null);
        assertThat(status(() -> service.deleteVersion(alice, w.id(), v1.id()))).isEqualTo(HttpStatus.CONFLICT);
        assertThat(status(() -> service.deleteVersion(bob, w.id(), v1.id()))).isEqualTo(HttpStatus.NOT_FOUND);

        records.get(w.id()).setRevision(w.revision() + 1);
        WorkflowService.VersionInfo v2 = service.publish(alice, w.id(), w.revision() + 1, "二");
        service.deleteVersion(alice, w.id(), v2.id());

        assertThat(service.versions(alice, w.id())).extracting(WorkflowService.VersionInfo::version).containsExactly(1);
        assertThat(status(() -> service.online(alice, w.id(), v2.id(), 2L, null))).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(service.publish(alice, w.id(), w.revision() + 1, "三").version()).isEqualTo(3);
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
    void publishGoOnlineSwitchRollbackAndOffline() {
        WorkflowService.Detail flow = service.create(alice, "问答", null, "DEMO");
        WorkflowService.VersionInfo v1 = service.publish(alice, flow.id(), 1L, "首版");
        assertThat(service.publish(alice, flow.id(), 1L, null).id()).isEqualTo(v1.id());
        assertThat(flow.releaseState()).isEqualTo("DRAFT");

        WorkflowService.Detail live = service.online(alice, flow.id(), v1.id(), 1L, null);
        assertThat(live.releaseState()).isEqualTo("ONLINE");
        assertThat(live.onlineVersion()).isEqualTo(1);

        service.saveDraft(alice, flow.id(), 1L, flow.definition());
        WorkflowService.VersionInfo v2 = service.publish(alice, flow.id(), 2L, null);
        assertThat(service.detail(alice, flow.id()).onlineVersion()).isEqualTo(1);
        assertThat(service.online(alice, flow.id(), v2.id(), 2L, "升级").onlineVersion()).isEqualTo(2);
        assertThat(status(() -> service.online(alice, flow.id(), v1.id(), 2L, null))).isEqualTo(HttpStatus.CONFLICT);
        assertThat(service.online(alice, flow.id(), v1.id(), 3L, "回滚").onlineVersion()).isEqualTo(1);
        assertThat(status(() -> service.online(bob, flow.id(), v2.id(), 4L, null))).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(service.versions(alice, flow.id())).filteredOn(WorkflowService.VersionInfo::online)
                .extracting(WorkflowService.VersionInfo::version).containsExactly(1);

        assertThat(status(() -> service.update(alice, flow.id(), null, null, "ARCHIVED"))).isEqualTo(HttpStatus.CONFLICT);
        assertThat(status(() -> service.delete(alice, flow.id()))).isEqualTo(HttpStatus.CONFLICT);
        WorkflowService.Detail off = service.offline(alice, flow.id(), 4L, "停一下");
        assertThat(off.releaseState()).isEqualTo("OFFLINE");
        assertThat(off.onlineVersion()).isNull();
        assertThat(service.releases(alice, flow.id())).extracting(WorkflowService.LogInfo::action)
                .containsExactly("OFFLINE", "SWITCH", "SWITCH", "ONLINE");
        assertThat(service.update(alice, flow.id(), null, null, "ARCHIVED").status()).isEqualTo("ARCHIVED");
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

        assertThat(status(() -> service.delete(bob, flow.id()))).isEqualTo(HttpStatus.NOT_FOUND);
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