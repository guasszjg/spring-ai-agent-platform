package com.shimeta.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.mcp.NavigationTurn;
import com.shimeta.model.AgentConversationMessage;
import com.shimeta.repository.AgentConversationMessageRepository;
import com.shimeta.repository.AgentConversationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 回答附带的图片、视频、导航地图写进会话，重新打开会话时可以还原 */
class ConversationAttachmentsTest {

    private final AgentConversationMessageRepository messageRepository = mock(AgentConversationMessageRepository.class);
    private final AgentConversationService service =
            new AgentConversationService(mock(AgentConversationRepository.class), messageRepository);

    private AgentConversationMessage reply() {
        AgentConversationMessage m = new AgentConversationMessage();
        m.setRole("assistant");
        when(messageRepository.findByConversationIdOrderByCreatedAtDesc(eq("c1"), any())).thenReturn(List.of(m));
        return m;
    }

    @Test
    @DisplayName("有附件时写到最近一条回答上")
    void savesOnLatestReply() throws Exception {
        AgentConversationMessage m = reply();
        service.saveReplyAttachments("c1", List.of("/uploads/knowledge/a.png"), List.of(),
                new NavigationTurn.MapCard("D1", "P1", "书店", "步行", "http://nav/map"));
        var json = new ObjectMapper().readTree(m.getAttachmentsJson());
        assertThat(json.path("images").get(0).asText()).isEqualTo("/uploads/knowledge/a.png");
        assertThat(json.has("videos")).isFalse();
        assertThat(json.path("navigation").path("mapUrl").asText()).isEqualTo("http://nav/map");
        verify(messageRepository).save(m);
    }

    @Test
    @DisplayName("没有附件、或最近一条不是回答时不写")
    void skipsWhenNothingToSave() {
        reply();
        service.saveReplyAttachments("c1", List.of(), null, null);
        verify(messageRepository, never()).findByConversationIdOrderByCreatedAtDesc(any(), any());

        AgentConversationMessage user = new AgentConversationMessage();
        user.setRole("user");
        when(messageRepository.findByConversationIdOrderByCreatedAtDesc(eq("c1"), any())).thenReturn(List.of(user));
        service.saveReplyAttachments("c1", List.of("/a.png"), null, null);
        verify(messageRepository, never()).save(any());
    }
}
