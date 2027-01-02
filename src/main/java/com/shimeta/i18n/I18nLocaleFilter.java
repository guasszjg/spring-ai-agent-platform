package com.shimeta.i18n;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Locale;

/**
 * 尽早解析每个请求的 Accept-Language 头并写入 {@link LocaleContextHolder}，
 * 让拦截器（如 SessionAuthInterceptor）、Controller、ResponseBodyAdvice 与 AI 助手都能感知当前语言。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class I18nLocaleFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        Locale locale = I18nLocaleContext.parseAcceptLanguage(request.getHeader("Accept-Language"));
        LocaleContextHolder.setLocale(locale);
        try {
            filterChain.doFilter(request, response);
        } finally {
            LocaleContextHolder.resetLocaleContext();
        }
    }
}
