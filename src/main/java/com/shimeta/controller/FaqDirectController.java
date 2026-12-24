package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.FaqDirectAnswerService;
import com.shimeta.service.ResourceAuthorizationService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FAQ 直答诊断（v2.1.0 A）：「仅测试直答」和直答问题向量进度。
 * 测试只调用直答匹配服务，不调用聊天模型，不写正式会话和命中统计。
 */
@RestController
@RequestMapping("/api/knowledge-bases")
public class FaqDirectController {

    static final double DEFAULT_THRESHOLD = 0.92;

    private final FaqDirectAnswerService faqDirectAnswerService;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final ResourceAuthorizationService resourceAuthorizationService;

    public FaqDirectController(FaqDirectAnswerService faqDirectAnswerService,
                               KnowledgeBaseRepository knowledgeBaseRepository,
                               ResourceAuthorizationService resourceAuthorizationService) {
        this.faqDirectAnswerService = faqDirectAnswerService;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.resourceAuthorizationService = resourceAuthorizationService;
    }

    public record TestRequest(List<String> knowledgeBaseIds, String message, Double threshold) {
    }

    @PostMapping("/faq-direct/test")
    public ResponseEntity<ApiResponse<Map<String, Object>>> test(@RequestBody TestRequest body) {
        if (body == null || body.message() == null || body.message().isBlank()) {
            throw new IllegalArgumentException("请输入要测试的问题");
        }
        if (body.knowledgeBaseIds() == null || body.knowledgeBaseIds().isEmpty()) {
            throw new IllegalArgumentException("请选择知识库");
        }
        if (body.message().length() > 500) {
            throw new IllegalArgumentException("问题不能超过 500 字");
        }
        CurrentActor actor = CurrentActor.get();
        List<String> ids = body.knowledgeBaseIds().stream().distinct().limit(20).toList();
        for (String id : ids) {
            checkView(actor, id);
        }
        double threshold = body.threshold() == null ? DEFAULT_THRESHOLD : body.threshold();
        if (threshold < 0.5 || threshold > 0.99) {
            throw new IllegalArgumentException("门槛要在 0.5～0.99 之间");
        }
        FaqDirectAnswerService.Outcome o = faqDirectAnswerService.match(ids, body.message(), threshold);
        return ResponseEntity.ok(ApiResponse.ok(toMap(o, threshold)));
    }

    @GetMapping("/{id}/faqs/direct-status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(@PathVariable String id) {
        checkView(CurrentActor.get(), id);
        return ResponseEntity.ok(ApiResponse.ok(faqDirectAnswerService.vectorStatus(id)));
    }

    static Map<String, Object> toMap(FaqDirectAnswerService.Outcome o, double threshold) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hit", o.hit());
        out.put("reason", o.reason());
        out.put("technical", o.technical());
        out.put("threshold", threshold);
        out.put("faqCount", o.faqCount());
        out.put("topSimilarity", o.topSimilarity());
        out.put("topQuestion", o.topQuestion());
        if (o.hit()) {
            FaqDirectAnswerService.Match m = o.match();
            out.put("faqId", m.faq().getId());
            out.put("standardQuestion", m.faq().getQuestion());
            out.put("matchedQuestion", m.matchedQuestion());
            out.put("viaAlias", m.viaAlias());
            out.put("method", m.method());
            out.put("similarity", m.similarity());
            out.put("runnerUp", m.runnerUp());
            out.put("answer", m.faq().getAnswer());
            out.put("images", m.images());
            out.put("videos", m.videos());
        }
        out.put("diagnostics", o.diagnostics());
        return out;
    }

    private void checkView(CurrentActor actor, String kbId) {
        KnowledgeBase kb = knowledgeBaseRepository.findById(kbId)
                .orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        if (actor == null || !resourceAuthorizationService.canViewKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权查看该知识库");
        }
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiResponse<Void>> forbidden(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
        boolean notFound = e.getMessage() != null && e.getMessage().startsWith("知识库不存在");
        return ResponseEntity.status(notFound ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST).body(ApiResponse.error(e.getMessage()));
    }
}
