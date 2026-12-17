package com.ssuai.domain.chat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

import com.ssuai.domain.chat.controller.ChatController;
import com.ssuai.domain.chat.service.ChatService;

/** The production setting: the application starts with no /api/chat and nothing that could call an LLM. */
@ActiveProfiles("test")
@SpringBootTest
@TestPropertySource(properties = {
        "ssuai.connector.chat=off",
        // Production runs real connectors. These build their HTTP clients at startup and call
        // nothing until used (scheduling is off in tests); the shared builder they need used to
        // exist only with chat=llm, which is how chat=off first failed in production.
        "ssuai.connector.library-book=real",
        "ssuai.connector.library-seat=real",
        "ssuai.connector.library-reservation=real",
        "ssuai.connector.library-loans=real"
})
class ChatOffStartupTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void startsWithoutTheChatEndpointOrAnyChatService() {
        assertThat(context.getBeanNamesForType(ChatController.class)).isEmpty();
        assertThat(context.getBeanNamesForType(ChatService.class)).isEmpty();
        assertThat(context.getBeanNamesForType(RestClient.Builder.class)).hasSize(1);
    }
}
