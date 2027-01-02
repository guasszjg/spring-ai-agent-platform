package com.shimeta.i18n;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.LoginResponse;
import com.shimeta.model.PageResult;
import com.shimeta.service.DocumentIndexingService;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 在响应写出前按当前请求语言（Accept-Language）自动翻译 {@link ApiResponse} 消息及少量动态状态文案。
 * 中文请求下零开销直通，不影响已有接口行为。
 */
@RestControllerAdvice
public class I18nApiResponseAdvice implements ResponseBodyAdvice<Object> {

    private final BackendMessageTranslator translator;

    public I18nApiResponseAdvice(BackendMessageTranslator translator) {
        this.translator = translator;
    }

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (body == null || !I18nLocaleContext.isEnglish()) {
            return body;
        }
        if (body instanceof ApiResponse<?> api) {
            if (api.getMessage() != null && !api.getMessage().isBlank()) {
                api.setMessage(translator.translateToEnglish(api.getMessage()));
            }
            Object data = api.getData();
            Object localizedData = localizeData(data);
            if (localizedData != data) {
                @SuppressWarnings("unchecked")
                ApiResponse<Object> typed = (ApiResponse<Object>) api;
                typed.setData(localizedData);
            }
            return api;
        }
        if (body instanceof Map<?, ?> rawMap) {
            try {
                @SuppressWarnings("unchecked")
                Map<Object, Object> m = (Map<Object, Object>) rawMap;
                for (String key : List.of("message", "error")) {
                    Object v = m.get(key);
                    if (v instanceof String s && !s.isBlank()) {
                        m.put(key, translator.translateToEnglish(s));
                    }
                }
            } catch (UnsupportedOperationException ignored) {
                // 不可变 Map（如 Map.of）不强行修改
            }
        }
        return body;
    }

    private Object localizeData(Object data) {
        if (data == null) {
            return null;
        }
        if (data instanceof LoginResponse lr) {
            if (lr.getRoleName() != null) {
                lr.setRoleName(translator.translateToEnglish(lr.getRoleName()));
            }
            return lr;
        }
        if (data instanceof KnowledgeDocument doc) {
            localizeDocument(doc);
            return doc;
        }
        if (data instanceof PageResult<?> page && page.getRecords() != null) {
            for (Object item : page.getRecords()) {
                if (item instanceof KnowledgeDocument doc) {
                    localizeDocument(doc);
                }
            }
            return page;
        }
        if (data instanceof List<?> list && !list.isEmpty()) {
            if (list.get(0) instanceof DocumentIndexingService.ProgressSnapshot) {
                List<DocumentIndexingService.ProgressSnapshot> translated = new ArrayList<>(list.size());
                for (Object item : list) {
                    DocumentIndexingService.ProgressSnapshot s = (DocumentIndexingService.ProgressSnapshot) item;
                    translated.add(new DocumentIndexingService.ProgressSnapshot(
                            s.documentId(),
                            s.knowledgeBaseId(),
                            s.documentName(),
                            s.stage(),
                            translator.translateToEnglish(s.stageLabel()),
                            s.percent(),
                            s.done(),
                            s.total(),
                            s.pdfOcr(),
                            s.error() != null ? translator.translateToEnglish(s.error()) : null,
                            s.updatedAt()
                    ));
                }
                return translated;
            }
            if (list.get(0) instanceof KnowledgeDocument) {
                for (Object item : list) {
                    localizeDocument((KnowledgeDocument) item);
                }
            }
        }
        return data;
    }

    private void localizeDocument(KnowledgeDocument doc) {
        if (doc.getIndexingStageLabel() != null) {
            doc.setIndexingStageLabel(translator.translateToEnglish(doc.getIndexingStageLabel()));
        }
        if (doc.getErrorMessage() != null && !doc.getErrorMessage().isBlank()) {
            doc.setErrorMessage(translator.translateToEnglish(doc.getErrorMessage()));
        }
    }
}
