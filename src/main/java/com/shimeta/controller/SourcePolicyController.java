package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.RagSourcePolicy;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.SourcePolicyService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.function.Supplier;

@RestController
@RequestMapping("/api/knowledge-bases/{kbId}/source-policies/{kind}/{sourceId}")
public class SourcePolicyController {

    private final SourcePolicyService service;

    public SourcePolicyController(SourcePolicyService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<RagSourcePolicy>> get(@PathVariable String kbId, @PathVariable String kind,
                                                            @PathVariable String sourceId) {
        return handle(() -> service.get(kbId, kind, sourceId, CurrentActor.get()));
    }

    @PutMapping
    public ResponseEntity<ApiResponse<RagSourcePolicy>> save(@PathVariable String kbId, @PathVariable String kind,
                                                             @PathVariable String sourceId,
                                                             @RequestBody SourcePolicyService.Update update) {
        return handle(() -> service.save(kbId, kind, sourceId, update, CurrentActor.get()));
    }

    private static ResponseEntity<ApiResponse<RagSourcePolicy>> handle(Supplier<RagSourcePolicy> action) {
        try {
            return ResponseEntity.ok(ApiResponse.ok("ok", action.get()));
        } catch (SourcePolicyService.ConflictException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }
}
