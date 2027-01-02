package com.shimeta.service;

import com.shimeta.model.RagSourcePolicy;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.repository.RagSourcePolicyRepository;
import com.shimeta.security.CurrentActor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/** 来源设置的读写。能看知识库的人能读，能管理的人能改 */
@Service
public class SourcePolicyService {

    public static class ConflictException extends RuntimeException {
        public ConflictException() {
            super("来源设置已被其他人修改，请重新加载后再保存");
        }
    }

    public record Update(Integer authority, Boolean usable, LocalDateTime validFrom, LocalDateTime validUntil,
                         Long revision) {
    }

    private final RagSourcePolicyRepository repository;
    private final KnowledgeBaseService knowledgeBaseService;
    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeFaqRepository faqRepository;
    private final AuditRecorder auditRecorder;

    public SourcePolicyService(RagSourcePolicyRepository repository, KnowledgeBaseService knowledgeBaseService,
                               KnowledgeDocumentRepository documentRepository, KnowledgeFaqRepository faqRepository,
                               AuditRecorder auditRecorder) {
        this.repository = repository;
        this.knowledgeBaseService = knowledgeBaseService;
        this.documentRepository = documentRepository;
        this.faqRepository = faqRepository;
        this.auditRecorder = auditRecorder;
    }

    public RagSourcePolicy get(String kbId, String kind, String sourceId, CurrentActor actor) {
        knowledgeBaseService.requireViewable(knowledgeBaseService.getKnowledgeBaseById(kbId), actor);
        requireSource(kbId, kind, sourceId);
        return repository.findById(RagSourcePolicy.key(kbId, kind, sourceId))
                .orElseGet(() -> blank(kbId, kind, sourceId));
    }

    @Transactional
    public RagSourcePolicy save(String kbId, String kind, String sourceId, Update update, CurrentActor actor) {
        knowledgeBaseService.requireManageable(kbId, actor);
        requireSource(kbId, kind, sourceId);
        int authority = update.authority() == null ? RagSourcePolicy.DEFAULT_AUTHORITY : update.authority();
        if (authority < 0 || authority > 100) {
            throw new IllegalArgumentException("权威等级是 0 到 100");
        }
        if (update.validFrom() != null && update.validUntil() != null && update.validUntil().isBefore(update.validFrom())) {
            throw new IllegalArgumentException("结束时间不能早于开始时间");
        }
        RagSourcePolicy policy = repository.findById(RagSourcePolicy.key(kbId, kind, sourceId))
                .orElseGet(() -> blank(kbId, kind, sourceId));
        if ((update.revision() == null ? 0 : update.revision()) != policy.getRevision()) {
            throw new ConflictException();
        }
        policy.setAuthority(authority);
        policy.setUsable(update.usable() == null || update.usable());
        policy.setValidFrom(update.validFrom());
        policy.setValidUntil(update.validUntil());
        policy.setRevision(policy.getRevision() + 1);
        policy.setUpdatedAt(LocalDateTime.now());
        policy.setUpdatedBy(actor == null ? null : actor.getUserId());
        RagSourcePolicy saved = repository.save(policy);
        auditRecorder.record("RAG_SOURCE_POLICY_UPDATE", "KNOWLEDGE_BASE", kbId, "SUCCESS", null, "LOW",
                kind + " " + sourceId + " authority=" + authority + " usable=" + saved.isUsable()
                        + " validFrom=" + saved.getValidFrom() + " validUntil=" + saved.getValidUntil());
        knowledgeBaseService.clearCache(kbId);
        return saved;
    }

    private void requireSource(String kbId, String kind, String sourceId) {
        boolean found = switch (kind) {
            case RagSourcePolicy.DOCUMENT -> documentRepository.findById(sourceId)
                    .filter(d -> kbId.equals(d.getKnowledgeBaseId())).isPresent();
            case RagSourcePolicy.FAQ -> faqRepository.findById(sourceId)
                    .filter(f -> kbId.equals(f.getKnowledgeBaseId())).isPresent();
            default -> false;
        };
        if (!found) {
            throw new IllegalArgumentException("来源不存在");
        }
    }

    private static RagSourcePolicy blank(String kbId, String kind, String sourceId) {
        RagSourcePolicy p = new RagSourcePolicy();
        p.setId(RagSourcePolicy.key(kbId, kind, sourceId));
        p.setKbId(kbId);
        p.setSourceKind(kind);
        p.setSourceId(sourceId);
        return p;
    }
}
