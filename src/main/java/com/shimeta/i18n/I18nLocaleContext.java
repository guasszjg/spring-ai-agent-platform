package com.shimeta.i18n;

import org.springframework.context.i18n.LocaleContextHolder;

import java.util.Locale;

/**
 * 当前请求的语言上下文辅助类（基于 Spring {@link LocaleContextHolder}）。
 * 默认简体中文；仅当请求携带英文 Accept-Language（如 en / en-US）时视为英文。
 */
public final class I18nLocaleContext {

    private I18nLocaleContext() {
    }

    public static boolean isEnglish() {
        Locale locale = LocaleContextHolder.getLocale();
        return locale != null && "en".equalsIgnoreCase(locale.getLanguage());
    }

    public static Locale currentLocale() {
        return isEnglish() ? Locale.US : Locale.SIMPLIFIED_CHINESE;
    }

    /**
     * 解析 HTTP Accept-Language 请求头。
     * 只看主语言标签（第一个逗号/分号之前），避免浏览器的次选英文权重意外把中文用户切到英文。
     */
    public static Locale parseAcceptLanguage(String header) {
        if (header == null || header.isBlank()) {
            return Locale.SIMPLIFIED_CHINESE;
        }
        String first = header.split(",")[0].split(";")[0].trim().toLowerCase(Locale.ROOT);
        if (first.equals("en") || first.startsWith("en-") || first.startsWith("en_")) {
            return Locale.US;
        }
        return Locale.SIMPLIFIED_CHINESE;
    }
}
