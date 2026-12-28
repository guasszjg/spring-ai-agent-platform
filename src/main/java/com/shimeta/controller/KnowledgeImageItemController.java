package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.figure.KnowledgeImageItemService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** 图文知识库 M2b：图片数据集（知识库里直接上传的图片）。图片本身的读取仍走 /figures/{id}。 */
@RestController
public class KnowledgeImageItemController {

    private final KnowledgeImageItemService service;

    public KnowledgeImageItemController(KnowledgeImageItemService service) {
        this.service = service;
    }

    @GetMapping("/api/knowledge-bases/{id}/image-items")
    public ResponseEntity<ApiResponse<Map<String, Object>>> list(@PathVariable String id,
                                                                 @RequestParam(required = false) String keyword,
                                                                 @RequestParam(required = false) String status,
                                                                 @RequestParam(defaultValue = "1") int page,
                                                                 @RequestParam(defaultValue = "24") int size) {
        return wrap(() -> service.list(id, keyword, status, page, size, CurrentActor.get()), null);
    }

    /** files 可以有多张；captions 和 files 按顺序对应，可以不传 */
    @PostMapping(value = "/api/knowledge-bases/{id}/image-items", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ApiResponse<Map<String, Object>>> upload(@PathVariable String id,
                                                                   @RequestParam("files") List<MultipartFile> files,
                                                                   jakarta.servlet.http.HttpServletRequest request) {
        // 不用 List<String> 参数：单个值里有逗号时 Spring 会把它拆开
        String[] values = request.getParameterValues("captions");
        List<String> captions = values == null ? null : java.util.Arrays.asList(values);
        return wrap(() -> service.upload(id, files, captions, CurrentActor.get()), "图片已上传");
    }

    @PatchMapping("/api/knowledge-bases/{id}/image-items/{figureId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> patch(@PathVariable String id, @PathVariable String figureId,
                                                                  @RequestBody KnowledgeImageItemService.ItemPatch body) {
        return wrap(() -> service.patch(id, figureId, body, CurrentActor.get()), "已保存");
    }

    public record DeleteRequest(List<String> ids) {
    }

    /** 批量启停、批量改说明 */
    @PostMapping("/api/knowledge-bases/{id}/image-items/batch")
    public ResponseEntity<ApiResponse<Map<String, Object>>> batch(@PathVariable String id,
                                                                  @RequestBody KnowledgeImageItemService.BatchPatch body) {
        return wrap(() -> service.batch(id, body, CurrentActor.get()), "已修改");
    }

    @PostMapping("/api/knowledge-bases/{id}/image-items/delete")
    public ResponseEntity<ApiResponse<Map<String, Object>>> delete(@PathVariable String id, @RequestBody DeleteRequest body) {
        return wrap(() -> service.delete(id, body == null ? null : body.ids(), CurrentActor.get()), "已删除");
    }

    @DeleteMapping("/api/knowledge-bases/{id}/image-items/{figureId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> deleteOne(@PathVariable String id, @PathVariable String figureId) {
        return wrap(() -> service.delete(id, List.of(figureId), CurrentActor.get()), "已删除");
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