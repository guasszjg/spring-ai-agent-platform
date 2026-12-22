package com.shimeta.service;

import com.shimeta.model.AppUser;
import com.shimeta.model.ClientCredential;
import com.shimeta.model.PageResult;
import com.shimeta.model.UserRole;
import com.shimeta.repository.AuditEventRepository;
import com.shimeta.repository.ClientCredentialRepository;
import com.shimeta.repository.ExternalIdentityRepository;
import com.shimeta.repository.GuardrailPolicyRepository;
import com.shimeta.repository.OpenApiKeyRepository;
import com.shimeta.security.CurrentActor;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyChar;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SecurityPlatformClientPaginationTest {

    @Mock
    private OpenApiKeyRepository keyRepository;
    @Mock
    private ClientCredentialRepository clientRepository;
    @Mock
    private GuardrailPolicyRepository policyRepository;
    @Mock
    private AuditEventRepository auditEventRepository;
    @Mock
    private ExternalIdentityRepository identityRepository;
    @Mock
    private AuditRecorder auditRecorder;
    @Mock
    private OwnerNameResolver ownerNameResolver;
    @Mock
    private GuardrailPolicyService guardrailPolicyService;

    private SecurityPlatformService service;

    @BeforeEach
    void setUp() {
        service = new SecurityPlatformService(
                keyRepository,
                clientRepository,
                policyRepository,
                auditEventRepository,
                identityRepository,
                auditRecorder,
                ownerNameResolver,
                guardrailPolicyService
        );
    }

    @Test
    void pageClients_shouldReturnEmptyWhenActorIsNull() {
        PageResult<ClientCredential> res = service.pageClients(null, 0, 500, null, null);
        assertNotNull(res);
        assertTrue(res.getRecords().isEmpty());
        assertEquals(0, res.getTotal());
        assertEquals(1, res.getPage());
        assertEquals(100, res.getSize());
        verifyNoInteractions(clientRepository, ownerNameResolver);
    }

    @Test
    void pageClients_shouldClampBoundsSortDescAndPopulateOwnerUsernames() {
        CurrentActor admin = new CurrentActor("admin-1", "admin", UserRole.SUPER_ADMIN);
        ClientCredential c1 = new ClientCredential();
        c1.setId("cli-1");
        c1.setOwnerId("dev-1");
        c1.setClientId("SN-001");
        c1.setStatus("ACTIVE");

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        when(clientRepository.findAll(any(Specification.class), pageableCaptor.capture()))
                .thenReturn(new PageImpl<>(List.of(c1), org.springframework.data.domain.PageRequest.of(1, 20), 45));
        when(ownerNameResolver.usernames(List.of("dev-1"))).thenReturn(Map.of("dev-1", "alice"));

        PageResult<ClientCredential> res = service.pageClients(admin, 2, 20, "ACTIVE", null);

        Pageable captured = pageableCaptor.getValue();
        assertEquals(1, captured.getPageNumber());
        assertEquals(20, captured.getPageSize());
        Sort.Order order = captured.getSort().getOrderFor("updatedAt");
        assertNotNull(order);
        assertEquals(Sort.Direction.DESC, order.getDirection());

        assertEquals(45, res.getTotal());
        assertEquals(2, res.getPage());
        assertEquals(20, res.getSize());
        assertEquals(3, res.getTotalPages());
        assertEquals(1, res.getRecords().size());
        assertEquals("alice", res.getRecords().get(0).getOwnerUsername());
    }

    @Test
    void pageClients_shouldClampOversizedAndNegativePageParams() {
        CurrentActor dev = new CurrentActor("dev-1", "alice", UserRole.DEVELOPER);
        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        when(clientRepository.findAll(any(Specification.class), pageableCaptor.capture()))
                .thenReturn(new PageImpl<>(List.of()));

        PageResult<ClientCredential> res = service.pageClients(dev, -3, 999, null, null);

        assertEquals(0, pageableCaptor.getValue().getPageNumber());
        assertEquals(100, pageableCaptor.getValue().getPageSize());
        assertEquals(1, res.getPage());
        assertEquals(100, res.getSize());
        verifyNoInteractions(ownerNameResolver);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void pageClients_specShouldIsolateDeveloperFilterStatusAndSearchWithAtUsernameAndEscapeLike() {
        CurrentActor dev = new CurrentActor("dev-42", "alice_01", UserRole.DEVELOPER);
        ArgumentCaptor<Specification<ClientCredential>> specCaptor = ArgumentCaptor.forClass(Specification.class);
        when(clientRepository.findAll(specCaptor.capture(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        service.pageClients(dev, 1, 10, " pending ", " @Alice_01% ");

        Specification<ClientCredential> spec = specCaptor.getValue();
        assertNotNull(spec);

        Root<ClientCredential> root = mock(Root.class);
        CriteriaQuery<?> query = mock(CriteriaQuery.class);
        CriteriaBuilder cb = mock(CriteriaBuilder.class);
        Subquery<String> subquery = mock(Subquery.class);
        Root<AppUser> userRoot = mock(Root.class);
        Path ownerIdPath = mock(Path.class);
        Path statusPath = mock(Path.class);
        Path stringPath = mock(Path.class);
        Path userIdPath = mock(Path.class);
        Path usernamePath = mock(Path.class);
        Expression<String> expr = mock(Expression.class);
        Predicate pred = mock(Predicate.class);

        when(root.get("ownerId")).thenReturn(ownerIdPath);
        when(root.get("status")).thenReturn(statusPath);
        when(root.<String>get("clientId")).thenReturn(stringPath);
        when(root.<String>get("label")).thenReturn(stringPath);
        when(root.<String>get("clientType")).thenReturn(stringPath);
        when(query.subquery(String.class)).thenReturn(subquery);
        when(subquery.from(AppUser.class)).thenReturn(userRoot);
        when(userRoot.<String>get("id")).thenReturn(userIdPath);
        when(userRoot.<String>get("username")).thenReturn(usernamePath);
        when(subquery.select(any())).thenReturn(subquery);
        when(subquery.where(any(Predicate.class))).thenReturn(subquery);

        when(cb.upper(any())).thenReturn(expr);
        when(cb.coalesce(any(Expression.class), anyString())).thenReturn(expr);
        when(cb.lower(any())).thenReturn(expr);
        when(cb.equal(any(Expression.class), any(Object.class))).thenReturn(pred);
        when(cb.equal(any(Expression.class), any(Expression.class))).thenReturn(pred);
        when(cb.like(any(Expression.class), anyString(), anyChar())).thenReturn(pred);
        when(cb.exists(any())).thenReturn(pred);
        when(cb.and(any(Predicate[].class))).thenReturn(pred);
        when(cb.and(any(Predicate.class), any(Predicate.class))).thenReturn(pred);
        when(cb.or(any(Predicate[].class))).thenReturn(pred);

        spec.toPredicate(root, query, cb);

        verify(cb).equal(ownerIdPath, "dev-42");
        verify(cb).equal(expr, "PENDING");
        verify(cb, times(4)).like(eq(expr), eq("%@alice\\_01\\%%"), eq('\\'));
        verify(cb, times(1)).like(eq(expr), eq("%alice\\_01\\%%"), eq('\\'));
        verify(cb).exists(subquery);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void pageClients_specShouldNotAddOwnerFilterForSuperAdmin() {
        CurrentActor admin = new CurrentActor("admin-1", "admin", UserRole.SUPER_ADMIN);
        ArgumentCaptor<Specification<ClientCredential>> specCaptor = ArgumentCaptor.forClass(Specification.class);
        when(clientRepository.findAll(specCaptor.capture(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        service.pageClients(admin, 1, 10, "", "");

        Root<ClientCredential> root = mock(Root.class);
        CriteriaQuery<?> query = mock(CriteriaQuery.class);
        CriteriaBuilder cb = mock(CriteriaBuilder.class);
        when(cb.and(any(Predicate[].class))).thenReturn(mock(Predicate.class));

        specCaptor.getValue().toPredicate(root, query, cb);

        verify(root, never()).get("ownerId");
        verify(cb, never()).equal(any(), any());
    }
}
