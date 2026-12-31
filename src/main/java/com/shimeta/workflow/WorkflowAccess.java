package com.shimeta.workflow;

import com.shimeta.model.AppUser;
import com.shimeta.model.ResourceGrant;
import com.shimeta.model.UserRole;
import com.shimeta.model.UserStatus;
import com.shimeta.repository.ResourceGrantRepository;
import com.shimeta.repository.UserRepository;
import com.shimeta.security.CurrentActor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 工作流的权限。负责人和超级管理员什么都能做；协作者分「可编辑」「可查看」。
 * 知识库权限一律按负责人算（线上运行本来就按负责人），协作者不会因此多拿到别的东西。
 */
@Component
public class WorkflowAccess {

    public static final String TYPE = "WORKFLOW";

    public enum Level {
        VIEW, EDIT, OWNER
    }

    public record Collaborator(String userId, String username, String level) {
    }

    private final ResourceGrantRepository grants;
    private final UserRepository users;

    public WorkflowAccess(ResourceGrantRepository grants, UserRepository users) {
        this.grants = grants;
        this.users = users;
    }

    /** 返回 null 表示没有任何权限 */
    public Level level(CurrentActor actor, WorkflowRecord record) {
        if (actor.isSuperAdmin() || record.getOwnerId().equals(actor.getUserId())) {
            return Level.OWNER;
        }
        return grants.findByResourceTypeAndResourceIdAndGranteeUserId(TYPE, record.getId(), actor.getUserId())
                .map(g -> "EDIT".equals(g.getLevel()) ? Level.EDIT : Level.VIEW).orElse(null);
    }

    /** 别人分给我的工作流 */
    public Set<String> sharedWith(CurrentActor actor) {
        return grants.findByResourceTypeAndGranteeUserId(TYPE, actor.getUserId()).stream()
                .map(ResourceGrant::getResourceId).collect(Collectors.toSet());
    }

    /** 检查知识库权限用的账号：协作者按负责人算 */
    public CurrentActor resourceActor(CurrentActor actor, WorkflowRecord record) {
        if (record == null || level(actor, record) == null || level(actor, record) == Level.OWNER) {
            return actor;
        }
        AppUser owner = users.findById(record.getOwnerId()).orElse(null);
        return owner == null ? actor
                : new CurrentActor(owner.getId(), owner.getUsername(), UserRole.fromRaw(owner.getRole()));
    }

    public List<Collaborator> list(String workflowId) {
        return grants.findByResourceTypeAndResourceId(TYPE, workflowId).stream()
                .map(g -> new Collaborator(g.getGranteeUserId(), g.getGranteeUsername(), g.getLevel())).toList();
    }

    public void put(CurrentActor actor, WorkflowRecord record, String userId, String level) {
        if (!"VIEW".equals(level) && !"EDIT".equals(level)) {
            throw new WorkflowException(HttpStatus.BAD_REQUEST, "权限只能是可查看或可编辑");
        }
        AppUser user = users.findById(userId)
                .filter(u -> UserStatus.ACTIVE.equals(u.getStatus()) && UserRole.fromRaw(u.getRole()) == UserRole.DEVELOPER)
                .orElseThrow(() -> new WorkflowException(HttpStatus.BAD_REQUEST, "只能添加启用中的开发者账号"));
        if (user.getId().equals(record.getOwnerId())) {
            throw new WorkflowException(HttpStatus.BAD_REQUEST, "负责人不用添加");
        }
        ResourceGrant grant = grants.findByResourceTypeAndResourceIdAndGranteeUserId(TYPE, record.getId(), userId)
                .orElseGet(() -> new ResourceGrant(TYPE, record.getId(), user.getId(), user.getUsername(), level,
                        actor.getUsername()));
        grant.setLevel(level);
        grant.setGrantedBy(actor.getUsername());
        grants.save(grant);
    }

    public void remove(String workflowId, String userId) {
        grants.deleteByResourceTypeAndResourceIdAndGranteeUserId(TYPE, workflowId, userId);
    }

    public void removeAll(String workflowId) {
        grants.deleteByResourceTypeAndResourceId(TYPE, workflowId);
    }
}
