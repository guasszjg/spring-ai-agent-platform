package com.shimeta.i18n;

import com.shimeta.assistant.AssistantPrompts;
import com.shimeta.model.ApiResponse;
import com.shimeta.model.LoginResponse;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class I18nSupportTest {

    @AfterEach
    void tearDown() {
        LocaleContextHolder.resetLocaleContext();
    }

    @Test
    void parseAcceptLanguageHandlesPrimaryLanguageTag() {
        assertEquals(Locale.US, I18nLocaleContext.parseAcceptLanguage("en-US,en;q=0.9,zh-CN;q=0.8"));
        assertEquals(Locale.US, I18nLocaleContext.parseAcceptLanguage("en"));
        assertEquals(Locale.SIMPLIFIED_CHINESE, I18nLocaleContext.parseAcceptLanguage("zh-CN,zh;q=0.9,en;q=0.8"));
        assertEquals(Locale.SIMPLIFIED_CHINESE, I18nLocaleContext.parseAcceptLanguage(null));
        assertEquals(Locale.SIMPLIFIED_CHINESE, I18nLocaleContext.parseAcceptLanguage(""));
    }

    @Test
    void adviceTranslatesApiResponseOnlyWhenEnglish() {
        BackendMessageTranslator translator = new BackendMessageTranslator();
        I18nApiResponseAdvice advice = new I18nApiResponseAdvice(translator);

        // 中文请求保持原样
        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
        ApiResponse<String> zhResp = ApiResponse.ok("操作成功", "ok");
        advice.beforeBodyWrite(zhResp, null, null, null, null, null);
        assertEquals("操作成功", zhResp.getMessage());

        // 英文请求翻译消息及角色名
        LocaleContextHolder.setLocale(Locale.US);
        LoginResponse lr = new LoginResponse();
        lr.setRoleName("超级管理员");
        ApiResponse<LoginResponse> enResp = ApiResponse.ok("登录成功，欢迎回来！", lr);
        advice.beforeBodyWrite(enResp, null, null, null, null, null);
        if (translator.exactSize() > 0) {
            assertNotEquals("登录成功，欢迎回来！", enResp.getMessage());
            assertNotEquals("超级管理员", lr.getRoleName());
        }
    }

    @Test
    void assistantPromptsSwitchToEnglishDirectiveForEnglishLocale() {
        CurrentActor actor = mock(CurrentActor.class);
        when(actor.getUsername()).thenReturn("alice");
        when(actor.getNickname()).thenReturn("Alice");

        String zhChat = AssistantPrompts.chatMode(actor, Locale.SIMPLIFIED_CHINESE);
        String enChat = AssistantPrompts.chatMode(actor, Locale.US);
        assertFalse(zhChat.contains("[Language Requirement]"));
        assertTrue(enChat.contains("[Language Requirement]"));

        String zhAgent = AssistantPrompts.agentMode(actor, true, Locale.SIMPLIFIED_CHINESE);
        String enAgent = AssistantPrompts.agentMode(actor, true, Locale.US);
        assertFalse(zhAgent.contains("[Language Requirement]"));
        assertTrue(enAgent.contains("[Language Requirement]"));
    }
}
