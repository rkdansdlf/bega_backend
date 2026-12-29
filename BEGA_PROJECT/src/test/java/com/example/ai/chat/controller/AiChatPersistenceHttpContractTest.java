package com.example.ai.chat.controller;

import com.example.ai.chat.entity.AiChatMessage;
import com.example.ai.chat.entity.AiChatMessageRole;
import com.example.ai.chat.entity.AiChatMessageStatus;
import com.example.ai.chat.entity.AiChatSession;
import com.example.ai.chat.repository.AiChatFavoriteRepository;
import com.example.ai.chat.repository.AiChatMessageRepository;
import com.example.ai.chat.repository.AiChatSessionRepository;
import com.example.ai.chat.service.AiChatPersistenceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AiChatPersistenceHttpContractTest {

    @Test
    void storedMessagesExposeJsonValuesOverHttp() throws Exception {
        mvc().perform(get("/api/ai/chat/sessions/10/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].metadata.verified").value(true))
                .andExpect(jsonPath("$.data[0].citations").isArray())
                .andExpect(jsonPath("$.data[0].citations[0].title").value("source"))
                .andExpect(jsonPath("$.data[0].toolCalls").isArray())
                .andExpect(jsonPath("$.data[0].toolCalls[0].tool_name").value("search"));
    }

    @Test
    void savedAssistantMessageExposesJsonValuesOverHttp() throws Exception {
        mvc().perform(post("/api/ai/chat/sessions/10/messages/assistant")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"answer\",\"status\":\"COMPLETED\","
                                + "\"metadata\":{\"verified\":true},\"citations\":[{\"title\":\"source\"}],"
                                + "\"toolCalls\":[{\"tool_name\":\"search\"}]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.metadata.verified").value(true))
                .andExpect(jsonPath("$.data.citations").isArray())
                .andExpect(jsonPath("$.data.citations[0].title").value("source"))
                .andExpect(jsonPath("$.data.toolCalls").isArray())
                .andExpect(jsonPath("$.data.toolCalls[0].tool_name").value("search"));
    }

    @Test
    void malformedStoredFieldsDoNotBreakMessageHistory() throws Exception {
        mvc("{invalid", "{\"title\":\"wrong shape\"}", "[]")
                .perform(get("/api/ai/chat/sessions/10/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].metadata").doesNotExist())
                .andExpect(jsonPath("$.data[0].citations").doesNotExist())
                .andExpect(jsonPath("$.data[0].toolCalls").isArray())
                .andExpect(jsonPath("$.data[0].toolCalls").isEmpty())
                .andExpect(jsonPath("$.data[0].content").value("answer"));
    }

    private MockMvc mvc() {
        return mvc("{\"verified\":true}", "[{\"title\":\"source\"}]", "[{\"tool_name\":\"search\"}]");
    }

    private MockMvc mvc(String metadata, String citations, String toolCalls) {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(1L, null, List.of()));
        AiChatSession session = AiChatSession.builder().id(10L).userId(1L).build();
        AiChatMessage message = AiChatMessage.builder()
                .id(1L).session(session).role(AiChatMessageRole.ASSISTANT)
                .status(AiChatMessageStatus.COMPLETED).content("answer")
                .metadataJson(metadata).citationsJson(citations).toolCallsJson(toolCalls).build();
        AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
        AiChatMessageRepository messages = mock(AiChatMessageRepository.class);
        AiChatFavoriteRepository favorites = mock(AiChatFavoriteRepository.class);
        when(sessions.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(session));
        when(sessions.findByIdAndUserIdForUpdate(10L, 1L)).thenReturn(Optional.of(session));
        when(messages.findBySession_IdOrderByCreatedAtAsc(10L)).thenReturn(List.of(message));
        when(messages.save(any(AiChatMessage.class))).thenAnswer(invocation -> {
            AiChatMessage saved = invocation.getArgument(0);
            saved.setId(1L);
            return saved;
        });
        var service = new AiChatPersistenceService(sessions, messages, favorites, new ObjectMapper());
        return MockMvcBuilders.standaloneSetup(new AiChatPersistenceController(service))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }
}
