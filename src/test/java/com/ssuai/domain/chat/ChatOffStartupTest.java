package com.ssuai.domain.chat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import com.ssuai.domain.chat.controller.ChatController;
import com.ssuai.domain.chat.service.ChatService;

/** The production setting: the application starts with no /api/chat and nothing that could call an LLM. */
@ActiveProfiles("test")
@SpringBootTest
@TestPropertySource(properties = "ssuai.connector.chat=off")
class ChatOffStartupTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void startsWithoutTheChatEndpointOrAnyChatService() {
        assertThat(context.getBeanNamesForType(ChatController.class)).isEmpty();
        assertThat(context.getBeanNamesForType(ChatService.class)).isEmpty();
    }
}
