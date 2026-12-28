package com.ssuai.domain.notice.connector;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ssuai.domain.notice.dto.Notice;
import com.ssuai.global.exception.ConnectorException;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.ErrorCode;

@Component
@ConditionalOnProperty(name = "ssuai.connector.department-notice", havingValue = "real")
public class SsufidDepartmentNoticeConnector implements DepartmentNoticeConnector {

    private static final Logger log = LoggerFactory.getLogger(SsufidDepartmentNoticeConnector.class);

    // Each name must match the site its feed is collected from: compare with the "title" of
    // <base-url>/<slug>/data.json before adding one. A department without a feed is left out.
    private static final Map<String, List<String>> DEPT_SLUGS = Map.ofEntries(
        Map.entry("컴퓨터학부", List.of("cse.ssu.ac.kr/bachelor", "cse.ssu.ac.kr/graduate", "cse.ssu.ac.kr/employment")),
        Map.entry("소프트웨어학부", List.of("sw.ssu.ac.kr/bachelor", "sw.ssu.ac.kr/graduate")),
        Map.entry("경영학부", List.of("biz.ssu.ac.kr")),
        Map.entry("경제학과", List.of("eco.ssu.ac.kr")),
        Map.entry("회계학과", List.of("accounting.ssu.ac.kr")),
        Map.entry("회계세무학과", List.of("actx.ssu.ac.kr")),
        Map.entry("금융학부", List.of("finance.ssu.ac.kr")),
        Map.entry("벤처중소기업학과", List.of("ensb.ssu.ac.kr")),
        Map.entry("국제무역학과", List.of("itrans.ssu.ac.kr")),
        Map.entry("글로벌통상학과", List.of("gtrade.ssu.ac.kr")),
        Map.entry("전기공학부", List.of("ee.ssu.ac.kr")),
        Map.entry("전자정보공학부", List.of("infocom.ssu.ac.kr")),
        Map.entry("화학공학과", List.of("chemeng.ssu.ac.kr")),
        Map.entry("신소재공학과", List.of("materials.ssu.ac.kr")),
        Map.entry("산업정보시스템공학과", List.of("iise.ssu.ac.kr")),
        Map.entry("건축학부", List.of("soar.ssu.ac.kr")),
        Map.entry("정보보호학과", List.of("sec.ssu.ac.kr")),
        Map.entry("법학과", List.of("law.ssu.ac.kr")),
        Map.entry("국제법무학과", List.of("lawyer.ssu.ac.kr")),
        Map.entry("정치외교학과", List.of("politics.ssu.ac.kr")),
        Map.entry("행정학부", List.of("pubad.ssu.ac.kr")),
        Map.entry("정보사회학과", List.of("inso.ssu.ac.kr")),
        Map.entry("언론홍보학과", List.of("masscom.ssu.ac.kr")),
        Map.entry("평생교육학과", List.of("lifelongedu.ssu.ac.kr")),
        Map.entry("사회복지학부", List.of("mysoongsil.ssu.ac.kr")),
        Map.entry("글로벌미디어학부", List.of("media.ssu.ac.kr")),
        Map.entry("디지털미디어학과", List.of("mediamba.ssu.ac.kr")),
        Map.entry("수학과", List.of("math.ssu.ac.kr")),
        Map.entry("물리학과", List.of("physics.ssu.ac.kr")),
        Map.entry("화학과", List.of("chem.ssu.ac.kr")),
        Map.entry("의생명시스템학부", List.of("bioinfo.ssu.ac.kr")),
        Map.entry("국어국문학과", List.of("korlan.ssu.ac.kr")),
        Map.entry("영어영문학과", List.of("englan.ssu.ac.kr")),
        Map.entry("독어독문학과", List.of("gerlan.ssu.ac.kr")),
        Map.entry("불어불문학과", List.of("france.ssu.ac.kr")),
        Map.entry("일어일문학과", List.of("japanstu.ssu.ac.kr")),
        Map.entry("중어중문학과", List.of("chilan.ssu.ac.kr")),
        Map.entry("철학과", List.of("philo.ssu.ac.kr")),
        Map.entry("사학과", List.of("history.ssu.ac.kr")),
        Map.entry("기독교학과", List.of("docs.ssu.ac.kr")),
        Map.entry("스포츠학부", List.of("sports.ssu.ac.kr")),
        Map.entry("영화예술전공", List.of("ssfilm.ssu.ac.kr")),
        Map.entry("자유전공학부", List.of("sls.ssu.ac.kr")),
        Map.entry("창업지원단", List.of("startup.ssu.ac.kr")),
        Map.entry("총학생회", List.of("stu.ssu.ac.kr")),
        Map.entry("국제처", List.of("study.ssu.ac.kr")),
        Map.entry("도서관", List.of("oasis.ssu.ac.kr")),
        Map.entry("SSU-PATH", List.of("path.ssu.ac.kr"))
    );

    /** Other names people use for the same department. */
    private static final Map<String, String> ALIASES = Map.ofEntries(
        Map.entry("회계학부", "회계학과"),
        Map.entry("유기신소재파이버공학과", "신소재공학과"),
        Map.entry("산업정보시스템공학부", "산업정보시스템공학과"),
        Map.entry("프랑스어문학과", "불어불문학과"),
        Map.entry("미디어학부", "글로벌미디어학부"),
        Map.entry("미디어경영학부", "디지털미디어학과"),
        Map.entry("중앙도서관", "도서관"),
        Map.entry("오아시스", "도서관")
    );

    private final String baseUrl;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final boolean delayBeforeRequest;

    @Autowired
    public SsufidDepartmentNoticeConnector(
            @Value("${ssuai.ssufid.base-url:https://ssufid.yourssu.com}") String baseUrl,
            ObjectMapper objectMapper
    ) {
        this(baseUrl, objectMapper, true);
    }

    SsufidDepartmentNoticeConnector(String baseUrl, ObjectMapper objectMapper, boolean delayBeforeRequest) {
        this.baseUrl = baseUrl;
        this.objectMapper = objectMapper;
        this.delayBeforeRequest = delayBeforeRequest;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public List<Notice> fetchAllByDepartment(String departmentName) {
        List<String> slugs = DEPT_SLUGS.get(departmentName);
        if (slugs == null || slugs.isEmpty()) {
            log.info("event=ssufid_department_unmapped departmentLength={}",
                    departmentName == null ? 0 : departmentName.length());
            return List.of();
        }

        List<SsufidItem> allItems = new ArrayList<>();
        String normalizedBase = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";

        for (String slug : slugs) {
            String url = normalizedBase + slug + "/data.json";
            try {
                String json = fetchJson(url);
                SsufidResponse response = objectMapper.readValue(json, SsufidResponse.class);
                if (response != null && response.items() != null) {
                    allItems.addAll(response.items());
                }
            } catch (ConnectorTimeoutException | ConnectorUnavailableException e) {
                log.error("Failed to fetch notices from slug: {}, error: {}", slug, e.getMessage());
                throw e;
            } catch (Exception e) {
                log.error("Failed to parse notices from slug: {}, error: {}", slug, e.getMessage());
                ConnectorUnavailableException mapped = new ConnectorUnavailableException(e);
                throw mapped;
            }
        }

        // Sort by created_at DESC
        allItems.sort((a, b) -> {
            try {
                ZonedDateTime adt = ZonedDateTime.parse(a.createdAt());
                ZonedDateTime bdt = ZonedDateTime.parse(b.createdAt());
                return bdt.compareTo(adt);
            } catch (Exception e) {
                String ac = a.createdAt() == null ? "" : a.createdAt();
                String bc = b.createdAt() == null ? "" : b.createdAt();
                return bc.compareTo(ac);
            }
        });

        // Map to Notice DTOs
        return allItems.stream()
                .map(item -> {
                    String dateStr = "";
                    if (item.createdAt() != null) {
                        try {
                            ZonedDateTime zdt = ZonedDateTime.parse(item.createdAt());
                            dateStr = zdt.format(DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneId.of("Asia/Seoul")));
                        } catch (Exception e) {
                            dateStr = item.createdAt();
                        }
                    }
                    String dept = item.author() != null ? item.author() : departmentName;
                    String cat = (item.category() != null && !item.category().isEmpty()) ? item.category().getFirst() : "";
                    return new Notice(
                            item.title(),
                            item.url(),
                            dateStr,
                            "", // status
                            dept,
                            cat,
                            item.author(),
                            departmentName,
                            toIsoTimestamp(item.createdAt()),
                            null,
                            sourceTimezone(item.createdAt()),
                            null,
                            null
                    );
                })
                .toList();
    }

    @Override
    public List<String> listDepartments() {
        List<String> list = new ArrayList<>(DEPT_SLUGS.keySet());
        Collections.sort(list);
        return list;
    }

    @Override
    public Optional<String> resolveDepartment(String name) {
        String compact = name.replaceAll("\\s+", "");
        String canonical = ALIASES.getOrDefault(compact, compact);
        return DEPT_SLUGS.containsKey(canonical) ? Optional.of(canonical) : Optional.empty();
    }

    private String fetchJson(String url) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        try {
            delayBeforeRequest();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.error("API returned non-200 status code: {} for URL: {}", response.statusCode(), url);
                throw new ConnectorUnavailableException();
            }
            return response.body();
        } catch (HttpTimeoutException e) {
            throw new ConnectorTimeoutException(e);
        } catch (IOException e) {
            if (e.getCause() instanceof java.net.SocketTimeoutException) {
                throw new ConnectorTimeoutException(e);
            }
            throw new ConnectorUnavailableException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConnectorUnavailableException(e);
        }
    }


    private void delayBeforeRequest() {
        if (!delayBeforeRequest) {
            return;
        }
        try {
            long delayMs = ThreadLocalRandom.current().nextLong(300, 1200);
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String toIsoTimestamp(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            ZonedDateTime.parse(value);
            return value.trim();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String sourceTimezone(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return ZonedDateTime.parse(value).getZone().getId();
        } catch (Exception ignored) {
            return null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SsufidResponse(
            String title,
            List<SsufidItem> items
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record SsufidItem(
            String id,
            String url,
            String author,
            String title,
            String description,
            List<String> category,
            @JsonProperty("created_at") String createdAt,
            @JsonProperty("updated_at") String updatedAt
    ) {}
}
