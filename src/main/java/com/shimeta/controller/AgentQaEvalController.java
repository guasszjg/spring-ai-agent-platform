package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.AgentQaEvalService;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** 智能体端到端问答评测（v2.2 F）：题目、运行、报告、导出；日志纠错可一键加入评测 */
@RestController
public class AgentQaEvalController {

    private final AgentQaEvalService service;

    public AgentQaEvalController(AgentQaEvalService service) {
        this.service = service;
    }

    public record IdsRequest(List<String> ids) {
    }

    public record ModeRequest(String mode) {
    }

    private static final String BASE = "/api/agents/{id}/qa-eval";

    @GetMapping(BASE + "/cases")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> cases(@PathVariable String id) {
        return wrap(() -> service.listCases(id, CurrentActor.get()), null);
    }

    @PostMapping(BASE + "/cases")
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(@PathVariable String id,
                                                                   @RequestBody AgentQaEvalService.CaseRequest body) {
        return wrap(() -> service.createCase(id, body, CurrentActor.get()), "已添加");
    }

    @PutMapping(BASE + "/cases/{caseId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> update(@PathVariable String id, @PathVariable String caseId,
                                                                   @RequestBody AgentQaEvalService.CaseRequest body) {
        return wrap(() -> service.updateCase(id, caseId, body, CurrentActor.get()), "已保存");
    }

    @PostMapping(BASE + "/cases/delete")
    public ResponseEntity<ApiResponse<Integer>> delete(@PathVariable String id, @RequestBody IdsRequest body) {
        return wrap(() -> service.deleteCases(id, body == null ? null : body.ids(), CurrentActor.get()), "已删除");
    }

    @PostMapping(BASE + "/cases/from-faq")
    public ResponseEntity<ApiResponse<Map<String, Object>>> fromFaq(@PathVariable String id,
                                                                    @RequestBody AgentQaEvalService.FromFaqRequest body) {
        return wrap(() -> service.fromFaq(id, body, CurrentActor.get()), null);
    }

    @PostMapping(value = BASE + "/cases/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<Map<String, Object>>> importCases(@PathVariable String id,
                                                                        @RequestPart("file") MultipartFile file) {
        return wrap(() -> {
            try {
                return service.importCases(id, file.getInputStream(), CurrentActor.get());
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("读取文件失败: " + e.getMessage());
            }
        }, null);
    }

    @GetMapping(BASE + "/cases/template")
    public ResponseEntity<byte[]> template(@PathVariable String id) {
        return file(service.template(), "问答评测题目模板.xlsx",
                MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
    }

    @PostMapping("/api/corrections/{cid}/add-to-eval")
    public ResponseEntity<ApiResponse<Map<String, Object>>> fromCorrection(@PathVariable String cid) {
        return wrap(() -> service.fromCorrection(cid, CurrentActor.get()), "已加入问答评测");
    }

    @PostMapping(BASE + "/estimate")
    public ResponseEntity<ApiResponse<Map<String, Object>>> estimate(@PathVariable String id,
                                                                     @RequestBody(required = false) ModeRequest body) {
        return wrap(() -> service.estimate(id, body == null ? null : body.mode(), CurrentActor.get()), null);
    }

    @PostMapping(BASE + "/runs")
    public ResponseEntity<ApiResponse<Map<String, Object>>> start(@PathVariable String id,
                                                                  @RequestBody(required = false) AgentQaEvalService.StartRequest body) {
        return wrap(() -> service.start(id, body, CurrentActor.get()), "已开始评测");
    }

    @GetMapping(BASE + "/runs")
    public ResponseEntity<ApiResponse<com.shimeta.model.PageResult<Map<String, Object>>>> runs(@PathVariable String id,
                                                                                             @RequestParam(defaultValue = "1") int page,
                                                                                             @RequestParam(defaultValue = "10") int size) {
        return wrap(() -> service.listRuns(id, page, size, CurrentActor.get()), null);
    }

    @GetMapping(BASE + "/runs/{runId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> report(@PathVariable String id, @PathVariable String runId,
                                                                   @RequestParam(required = false) String baseline) {
        return wrap(() -> service.report(id, runId, baseline, CurrentActor.get()), null);
    }

    @PostMapping(BASE + "/baselines")
    public ResponseEntity<ApiResponse<Map<String, Object>>> startBaseline(@PathVariable String id,
                                                                          @RequestBody AgentQaEvalService.BaselineRequest body) {
        return wrap(() -> service.startBaseline(id, body, CurrentActor.get()), "已开始基线对比");
    }

    @GetMapping(BASE + "/baselines/{batchId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> baselineReport(@PathVariable String id,
                                                                           @PathVariable String batchId) {
        return wrap(() -> service.baselineReport(id, batchId, CurrentActor.get()), null);
    }

    @GetMapping(BASE + "/baselines/{batchId}/export")
    public ResponseEntity<byte[]> exportBaseline(@PathVariable String id, @PathVariable String batchId) {
        try {
            return file(service.baselineCsv(id, batchId, CurrentActor.get()), "基线报告-" + batchId + ".csv",
                    new MediaType("text", "csv", StandardCharsets.UTF_8));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    @PostMapping(BASE + "/runs/{runId}/cancel")
    public ResponseEntity<ApiResponse<Map<String, Object>>> cancel(@PathVariable String id, @PathVariable String runId) {
        return wrap(() -> service.cancel(id, runId, CurrentActor.get()), "已停止");
    }

    @PostMapping(BASE + "/runs/{runId}/resume")
    public ResponseEntity<ApiResponse<Map<String, Object>>> resume(@PathVariable String id, @PathVariable String runId) {
        return wrap(() -> service.resume(id, runId, CurrentActor.get()), "已开始续跑");
    }

    @DeleteMapping(BASE + "/runs/{runId}")
    public ResponseEntity<ApiResponse<Boolean>> deleteRun(@PathVariable String id, @PathVariable String runId) {
        return wrap(() -> {
            service.deleteRun(id, runId, CurrentActor.get());
            return true;
        }, "已删除");
    }

    @GetMapping(BASE + "/runs/{runId}/results/{resultId}/trace")
    public ResponseEntity<ApiResponse<String>> trace(@PathVariable String id, @PathVariable String runId,
                                                     @PathVariable String resultId) {
        return wrap(() -> service.traceOf(id, runId, resultId, CurrentActor.get()), null);
    }

    @GetMapping(BASE + "/runs/{runId}/export")
    public ResponseEntity<byte[]> export(@PathVariable String id, @PathVariable String runId) {
        try {
            return file(service.exportCsv(id, runId, CurrentActor.get()), "问答评测结果-" + runId + ".csv",
                    new MediaType("text", "csv", StandardCharsets.UTF_8));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    private static ResponseEntity<byte[]> file(byte[] body, String name, MediaType type) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(type);
        h.setContentDisposition(ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build());
        return new ResponseEntity<>(body, h, HttpStatus.OK);
    }

    private static <T> ResponseEntity<ApiResponse<T>> wrap(Supplier<T> action, String message) {
        try {
            T data = action.get();
            return ResponseEntity.ok(message == null ? ApiResponse.ok(data) : ApiResponse.ok(message, data));
        } catch (IllegalStateException e) {
            boolean denied = e.getMessage() != null && e.getMessage().startsWith("权限不足");
            return ResponseEntity.status(denied ? HttpStatus.FORBIDDEN : HttpStatus.BAD_REQUEST).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }
}
