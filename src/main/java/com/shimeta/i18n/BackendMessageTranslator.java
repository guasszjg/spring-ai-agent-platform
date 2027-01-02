package com.shimeta.i18n;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 后端中文提示 / 报错消息到英文的翻译引擎。
 * 从 classpath:i18n/messages_en.json 加载精确映射与参数化正则模板（支持 {0}、{1} 等占位符）。
 * 当请求语言为中文时直接原样返回，不影响任何现有行为和单元测试。
 */
@Component
public class BackendMessageTranslator {

    private static final Logger log = LoggerFactory.getLogger(BackendMessageTranslator.class);
    private static final Pattern HAS_CJK = Pattern.compile("[\\u4e00-\\u9fff]");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\d+)}");

    private static volatile BackendMessageTranslator instance;

    private final Map<String, String> exactMap = new HashMap<>();
    private final List<CompiledPattern> patterns = new ArrayList<>();

    private record CompiledPattern(Pattern regex, String enTemplate, int literalLen) {
    }

    public BackendMessageTranslator() {
        loadDictionary();
        instance = this;
    }

    /** 供测试或非 Spring 注入点按当前请求语言翻译 */
    public static String translateIfEnglish(String text) {
        if (!I18nLocaleContext.isEnglish() || text == null || text.isEmpty()) {
            return text;
        }
        BackendMessageTranslator current = instance;
        if (current == null) {
            current = new BackendMessageTranslator();
        }
        return current.translateToEnglish(text);
    }

    public String translate(String text) {
        if (!I18nLocaleContext.isEnglish() || text == null || text.isEmpty()) {
            return text;
        }
        return translateToEnglish(text);
    }

    public String translateToEnglish(String text) {
        return translateToEnglish(text, 0);
    }

    private String translateToEnglish(String text, int depth) {
        if (text == null || text.isEmpty() || depth > 3 || !HAS_CJK.matcher(text).find()) {
            return text;
        }
        String exact = exactMap.get(text);
        if (exact != null) {
            return exact;
        }
        String trimmed = text.trim();
        exact = exactMap.get(trimmed);
        if (exact != null) {
            return exact;
        }

        for (CompiledPattern cp : patterns) {
            Matcher m = cp.regex().matcher(trimmed);
            if (m.matches()) {
                String result = cp.enTemplate();
                for (int g = 1; g <= m.groupCount(); g++) {
                    String val = m.group(g);
                    if (val != null && HAS_CJK.matcher(val).find()) {
                        val = translateToEnglish(val, depth + 1);
                    }
                    result = result.replace("{" + (g - 1) + "}", val == null ? "" : val);
                }
                return result;
            }
        }

        // 常见「前缀：详情」组合句拆分翻译
        int sepIdx = trimmed.indexOf('：');
        String sepOut = ": ";
        int sepLen = 1;
        if (sepIdx < 0) {
            sepIdx = trimmed.indexOf(": ");
            sepLen = 2;
        }
        if (sepIdx > 0 && sepIdx < trimmed.length() - sepLen) {
            String left = trimmed.substring(0, sepIdx).trim();
            String right = trimmed.substring(sepIdx + sepLen).trim();
            String leftEn = exactMap.get(left);
            if (leftEn != null) {
                String rightEn = translateToEnglish(right, depth + 1);
                return leftEn + sepOut + rightEn;
            }
        }

        return text;
    }

    private void loadDictionary() {
        ClassPathResource res = new ClassPathResource("i18n/messages_en.json");
        if (!res.exists()) {
            log.debug("未找到 classpath:i18n/messages_en.json，跳过后端英文词典加载");
            return;
        }
        try (InputStream in = res.getInputStream()) {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(in);
            JsonNode exactNode = root.get("exact");
            if (exactNode != null && exactNode.isObject()) {
                exactNode.fields().forEachRemaining(e -> {
                    if (e.getValue() != null && e.getValue().isTextual()) {
                        exactMap.put(e.getKey(), e.getValue().asText());
                    }
                });
            }
            JsonNode patNode = root.get("patterns");
            if (patNode != null && patNode.isObject()) {
                patNode.fields().forEachRemaining(e -> {
                    if (e.getValue() != null && e.getValue().isTextual()) {
                        CompiledPattern cp = compilePattern(e.getKey(), e.getValue().asText());
                        if (cp != null) {
                            patterns.add(cp);
                        }
                    }
                });
            }
            // 字面量越长的模板越优先匹配，避免宽泛模板抢先匹配
            patterns.sort(Comparator.comparingInt(CompiledPattern::literalLen).reversed());
            log.info("后端英文消息词典已加载: exact={}, patterns={}", exactMap.size(), patterns.size());
        } catch (Exception e) {
            log.warn("加载 classpath:i18n/messages_en.json 失败: {}", e.getMessage());
        }
    }

    private static CompiledPattern compilePattern(String zhPattern, String enTemplate) {
        if (zhPattern == null || zhPattern.isBlank() || enTemplate == null || enTemplate.isBlank()) {
            return null;
        }
        Matcher m = PLACEHOLDER.matcher(zhPattern);
        StringBuilder sb = new StringBuilder("^");
        int last = 0;
        int literalLen = 0;
        int count = 0;
        while (m.find()) {
            String lit = zhPattern.substring(last, m.start());
            literalLen += lit.length();
            sb.append(Pattern.quote(lit));
            boolean atEnd = m.end() == zhPattern.length();
            sb.append(atEnd ? "(.+)" : "(.+?)");
            last = m.end();
            count++;
        }
        if (count == 0) {
            return null;
        }
        String tail = zhPattern.substring(last);
        literalLen += tail.length();
        sb.append(Pattern.quote(tail)).append("$");
        try {
            return new CompiledPattern(Pattern.compile(sb.toString(), Pattern.DOTALL), enTemplate, literalLen);
        } catch (Exception e) {
            return null;
        }
    }

    int exactSize() {
        return exactMap.size();
    }

    int patternSize() {
        return patterns.size();
    }
}
