package com.ssuai.domain.notice.connector;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ssuai.domain.notice.dto.Notice;

class SsufidDepartmentNoticeConnectorTest {

    private WireMockServer wireMockServer;
    private SsufidDepartmentNoticeConnector connector;

    @BeforeEach
    void setUp() {
        wireMockServer = new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());
        wireMockServer.start();
        configureFor("localhost", wireMockServer.port());

        String baseUrl = "http://localhost:" + wireMockServer.port();
        connector = new SsufidDepartmentNoticeConnector(baseUrl, new ObjectMapper(), false);
    }

    @AfterEach
    void tearDown() {
        wireMockServer.stop();
    }

    @Test
    void fetchAllByDepartmentSuccessfullyFetchesAndMaps() throws IOException {
        String json = loadFixture("fixtures/notice/ssufid_cse_bachelor.json");

        // stubbing for three slugs of 컴퓨터학부
        stubFor(get(urlEqualTo("/cse.ssu.ac.kr/bachelor/data.json"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody(json)));

        stubFor(get(urlEqualTo("/cse.ssu.ac.kr/graduate/data.json"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"title\": \"대학원\", \"items\": []}")));

        stubFor(get(urlEqualTo("/cse.ssu.ac.kr/employment/data.json"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"title\": \"취업\", \"items\": []}")));

        List<Notice> items = connector.fetchAllByDepartment("컴퓨터학부");

        // We added 3 items in the fixture
        assertThat(items).hasSize(3);
        // Sorted by created_at DESC, so ID: 124 is first, then 123, then 122
        assertThat(items.get(0).title()).contains("장학금 신청 안내");
        assertThat(items.get(0).date()).isEqualTo("2026-05-12");
        assertThat(items.get(0).category()).isEqualTo("장학");
        assertThat(items.get(0).author()).isEqualTo("컴퓨터학부");
        assertThat(items.get(0).sourceDepartment()).isEqualTo("컴퓨터학부");
        assertThat(items.get(0).publishedAt()).isEqualTo("2026-05-12T10:00:00+09:00");
        assertThat(items.get(0).timezone()).isEqualTo("+09:00");

        assertThat(items.get(1).title()).contains("수강신청 안내");
        assertThat(items.get(1).date()).isEqualTo("2026-05-10");

        assertThat(items.get(2).title()).contains("예비군 훈련 안내");
        assertThat(items.get(2).date()).isEqualTo("2026-05-08");
    }

    @Test
    void listDepartmentsReturnsSortedList() {
        assertThat(connector.listDepartments()).contains("컴퓨터학부", "소프트웨어학부");
    }

    @Test
    void readsEachDepartmentFromItsOwnSite() {
        // These names used to return another department's notices.
        java.util.Map.of(
                "벤처중소기업학과", "ensb", "회계세무학과", "actx", "정보보호학과", "sec",
                "사회복지학부", "mysoongsil", "기독교학과", "docs", "국제처", "study",
                "글로벌미디어학부", "media", "건축학부", "soar").forEach((name, host) -> {
            stubFor(get(urlEqualTo("/" + host + ".ssu.ac.kr/data.json")).willReturn(aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody("{\"title\": \"t\", \"items\": [{\"title\": \"" + host + "\"}]}")));

            assertThat(connector.fetchAllByDepartment(name)).extracting(Notice::title).containsExactly(host);
        });
    }

    @Test
    void resolvesAliasesAndRejectsDepartmentsWithoutAFeed() {
        assertThat(connector.resolveDepartment("컴퓨터 학부")).contains("컴퓨터학부");
        assertThat(connector.resolveDepartment("유기신소재파이버공학과")).contains("신소재공학과");
        assertThat(connector.resolveDepartment("미디어학부")).contains("글로벌미디어학부");
        assertThat(connector.resolveDepartment("기계공학부")).isEmpty();
        assertThat(connector.resolveDepartment("AI융합학부")).isEmpty();
        assertThat(connector.listDepartments()).doesNotContain("기계공학부", "AI융합학부", "기숙사", "교무학사지원팀");
    }

    @Test
    void fetchAllByDepartmentWithUnsupportedNameReturnsEmpty() {
        assertThat(connector.fetchAllByDepartment("미지원학과")).isEmpty();
    }

    @Test
    void unsupportedDepartmentLogContainsOnlyBoundedMetadata() {
        Logger logger = (Logger) LoggerFactory.getLogger(SsufidDepartmentNoticeConnector.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            String attackerInput = "미지원\r\nforged=department\u0000";

            assertThat(connector.fetchAllByDepartment(attackerInput)).isEmpty();
            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.getFirst().getFormattedMessage())
                    .startsWith("event=ssufid_department_unmapped departmentLength=")
                    .doesNotContain("\r", "\n", "\u0000", "forged", "미지원");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private String loadFixture(String resourcePath) throws IOException {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IOException("fixture not found: " + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
