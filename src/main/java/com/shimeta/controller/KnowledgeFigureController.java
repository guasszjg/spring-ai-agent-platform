package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.ChatAttachment;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.figure.KnowledgeFigureService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 图文知识库：知识库图文设置、文档图片列表与管理、补处理 / 重新识别、历史会话重新签名；
 * 图片读取走 /figures/{id}（不在 /api 下，只认签名，不需要登录态）。
 */
@RestController
public class KnowledgeFigureController {

    private final KnowledgeFigureService service;

    public KnowledgeFigureController(KnowledgeFigureService service) {
        this.service = service;
    }

    @GetMapping("/api/knowledge-bases/{id}/figure-settings")
    public ResponseEntity<ApiResponse<Map<String, Object>>> settings(@PathVariable String id) {
        return wrap(() -> service.settings(id, CurrentActor.get()), null);
    }

    @PutMapping("/api/knowledge-bases/{id}/figure-settings")
    public ResponseEntity<ApiResponse<Map<String, Object>>> saveSettings(@PathVariable String id,
                                                                         @RequestBody KnowledgeFigureService.FigureSettings body) {
        return wrap(() -> service.saveSettings(id, body, CurrentActor.get()), "图文设置已保存");
    }

    @GetMapping("/api/knowledge-bases/{id}/figures/summary")
    public ResponseEntity<ApiResponse<Map<String, Map<String, Long>>>> summary(@PathVariable String id) {
        return wrap(() -> service.summary(id, CurrentActor.get()), null);
    }

    @GetMapping("/api/knowledge-bases/{id}/documents/{docId}/figures")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> list(@PathVariable String id, @PathVariable String docId) {
        return wrap(() -> service.listDocumentFigures(id, docId, CurrentActor.get()), null);
    }

    public record ConfirmRequest(List<String> figureIds) {
    }

    public record CancelRequest(String documentId) {
    }

    /** 视觉模型复核待确认的图：confirm=false 估算，true 开始 */
    @PostMapping("/api/knowledge-bases/{id}/figures/vlm-review")
    public ResponseEntity<ApiResponse<Map<String, Object>>> vlmReview(@PathVariable String id,
                                                                      @RequestBody(required = false) KnowledgeFigureService.VisionReviewRequest body) {
        return wrap(() -> service.visionReview(id, body, CurrentActor.get()), null);
    }

    /** PDF 原页预览，图片所在位置画框（登录后看，不对外签名） */
    @GetMapping("/api/knowledge-bases/{id}/figures/{figureId}/page-preview")
    public ResponseEntity<byte[]> pagePreview(@PathVariable String id, @PathVariable String figureId) {
        try {
            byte[] png = service.pagePreview(id, figureId, CurrentActor.get());
            if (png == null) {
                return ResponseEntity.notFound().build();
            }
            return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                    .cacheControl(CacheControl.maxAge(10, TimeUnit.MINUTES).cachePrivate()).body(png);
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    /** 取消排队中的取图和识别 */
    @PostMapping("/api/knowledge-bases/{id}/figures/cancel")
    public ResponseEntity<ApiResponse<Map<String, Object>>> cancel(@PathVariable String id,
                                                                   @RequestBody(required = false) CancelRequest body) {
        return wrap(() -> service.cancelTasks(id, body == null ? null : body.documentId(), CurrentActor.get()), null);
    }

    /** 召回测试：整次回答最终会带哪几张图，其余为什么没带 */
    @PostMapping("/api/knowledge-bases/{id}/figures/final-selection")
    public ResponseEntity<ApiResponse<KnowledgeFigureService.FigureSelection>> finalSelection(@PathVariable String id,
                                                                                            @RequestBody ChunkFiguresRequest body) {
        return wrap(() -> service.finalSelection(id, body == null ? null : body.chunks(), body == null ? null : body.query(),
                CurrentActor.get()), null);
    }

    public record VectorBuildRequest(Boolean confirm) {
    }

    public record VectorSearchRequest(String query) {
    }

    /** M4 补算图片向量：confirm=false 估算张数，true 开始后台补算 */
    @PostMapping("/api/knowledge-bases/{id}/figures/vectors/build")
    public ResponseEntity<ApiResponse<Map<String, Object>>> buildVectors(@PathVariable String id,
                                                                         @RequestBody(required = false) VectorBuildRequest body) {
        return wrap(() -> service.buildVectors(id, body != null && Boolean.TRUE.equals(body.confirm()), CurrentActor.get()), null);
    }

    /** M4 以图检索试一试：一句话找图 */
    @PostMapping(value = "/api/knowledge-bases/{id}/figures/vector-search", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> vectorSearch(@PathVariable String id,
                                                                              @RequestBody VectorSearchRequest body) {
        return wrap(() -> service.vectorSearch(id, body == null ? null : body.query(), null, CurrentActor.get()), null);
    }

    /** M4 以图检索试一试：一张图找相似的图 */
    @PostMapping(value = "/api/knowledge-bases/{id}/figures/vector-search", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> vectorSearchImage(@PathVariable String id,
                                                                                   @RequestParam("file") org.springframework.web.multipart.MultipartFile file) {
        return wrap(() -> {
            if (file == null || file.isEmpty() || file.getSize() > 10L * 1024 * 1024) {
                throw new IllegalArgumentException("请上传 10 MB 以内的图片");
            }
            try {
                return service.vectorSearch(id, null, file.getBytes(), CurrentActor.get());
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("读取图片失败");
            }
        }, null);
    }

    /** 待确认的图批量确认当前关联 */
    @PostMapping("/api/knowledge-bases/{id}/figures/confirm-current")
    public ResponseEntity<ApiResponse<Map<String, Object>>> confirmCurrent(@PathVariable String id, @RequestBody ConfirmRequest body) {
        return wrap(() -> service.confirmCurrent(id, body == null ? null : body.figureIds(), CurrentActor.get()), null);
    }

    /** 逐页对照表 CSV：每张图的位置、前后文字、当前关联、依据和候选 */
    @GetMapping("/api/knowledge-bases/{id}/documents/{docId}/figures/export")
    public ResponseEntity<byte[]> export(@PathVariable String id, @PathVariable String docId) {
        try {
            byte[] body = service.exportDocumentFigures(id, docId, CurrentActor.get());
            org.springframework.http.HttpHeaders h = new org.springframework.http.HttpHeaders();
            h.setContentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8));
            h.setContentDisposition(org.springframework.http.ContentDisposition.attachment()
                    .filename("图片对照表-" + docId + ".csv", java.nio.charset.StandardCharsets.UTF_8).build());
            return new ResponseEntity<>(body, h, HttpStatus.OK);
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    @PatchMapping("/api/knowledge-bases/{id}/figures/{figureId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> patch(@PathVariable String id, @PathVariable String figureId,
                                                                  @RequestBody KnowledgeFigureService.FigurePatch body) {
        return wrap(() -> service.patch(id, figureId, body, CurrentActor.get()), "已保存");
    }

    @PostMapping("/api/knowledge-bases/{id}/figures/recognize")
    public ResponseEntity<ApiResponse<Map<String, Object>>> recognize(@PathVariable String id,
                                                                      @RequestBody KnowledgeFigureService.RecognizeRequest body) {
        return wrap(() -> service.recognize(id, body, CurrentActor.get()), null);
    }

    /** replace 为 true 时只保留这一段（待确认里「就是这一段」），其余关联删掉 */
    public record LinkRequest(String chunkId, Boolean replace, String version) {
    }

    public record UndoRequest(String version) {
    }

    /** 撤销这张图上一步人工修改（再点一次是重做） */
    @PostMapping("/api/knowledge-bases/{id}/figures/{figureId}/undo")
    public ResponseEntity<ApiResponse<Map<String, Object>>> undo(@PathVariable String id, @PathVariable String figureId,
                                                                 @RequestBody(required = false) UndoRequest body) {
        return wrap(() -> service.undo(id, figureId, body == null ? null : body.version(), CurrentActor.get()), "已撤销");
    }

    /** 分块和图片双向管理：手动关联 */
    @PostMapping("/api/knowledge-bases/{id}/figures/{figureId}/links")
    public ResponseEntity<ApiResponse<Map<String, Object>>> link(@PathVariable String id, @PathVariable String figureId,
                                                                 @RequestBody LinkRequest body) {
        return wrap(() -> service.link(id, figureId, body == null ? null : body.chunkId(),
                body != null && Boolean.TRUE.equals(body.replace()), body == null ? null : body.version(), CurrentActor.get()), "已关联");
    }

    /** 取消关联（图注、识别、手动关联都可以取消，取消后不再自动关联回来） */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/knowledge-bases/{id}/figures/{figureId}/links/{chunkId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> unlink(@PathVariable String id, @PathVariable String figureId,
                                                                   @PathVariable String chunkId,
                                                                   @RequestParam(required = false) String version) {
        return wrap(() -> service.unlink(id, figureId, chunkId, version, CurrentActor.get()), "已取消关联");
    }

    public record ChunkFiguresRequest(List<KnowledgeFigureService.ChunkRef> chunks, String query) {
    }

    /** 召回测试：每条命中分块会带出的图 */
    @PostMapping("/api/knowledge-bases/{id}/figures/for-chunks")
    public ResponseEntity<ApiResponse<Map<String, List<ChatAttachment>>>> forChunks(@PathVariable String id,
                                                                                @RequestBody ChunkFiguresRequest body) {
        return wrap(() -> service.figuresForChunks(id, body == null ? null : body.chunks(), body == null ? null : body.query(), CurrentActor.get()), null);
    }

    public record SignRequest(List<String> ids) {
    }

    @PostMapping("/api/knowledge-figures/sign")
    public ResponseEntity<ApiResponse<List<ChatAttachment>>> sign(@RequestBody SignRequest body) {
        return wrap(() -> service.sign(body == null ? null : body.ids(), CurrentActor.get()), null);
    }

    @GetMapping("/figures/{figureId}")
    public ResponseEntity<byte[]> content(@PathVariable String figureId, @RequestParam(required = false) Long exp,
                                          @RequestParam(required = false) String k,
                                          @RequestParam(required = false) String sig) {
        return image(figureId, false, exp, k, sig);
    }

    @GetMapping("/figures/{figureId}/thumb")
    public ResponseEntity<byte[]> thumbnail(@PathVariable String figureId, @RequestParam(required = false) Long exp,
                                            @RequestParam(required = false) String k,
                                            @RequestParam(required = false) String sig) {
        return image(figureId, true, exp, k, sig);
    }

    private ResponseEntity<byte[]> image(String figureId, boolean thumb, Long exp, String k, String sig) {
        return service.content(figureId, thumb, exp, k, sig)
                .map(c -> ResponseEntity.ok()
                        .contentType(MediaType.parseMediaType(c.mimeType()))
                        .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePrivate())
                        .header("X-Content-Type-Options", "nosniff")
                        .body(c.bytes()))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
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
