package com.ssuai.domain.academic.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.academic.dto.AcademicPolicyCorpusSnapshot;
import com.ssuai.domain.academic.dto.AcademicPolicyDocument;
import com.ssuai.domain.academic.dto.AcademicPolicySource;
import com.ssuai.domain.academic.dto.ScholarshipPolicyCheckResponse.Decision;
import com.ssuai.domain.academic.dto.ScholarshipPolicyCheckResponse.MatchedRequirement;
import com.ssuai.domain.academic.dto.ScholarshipPolicyCheckResponse.RequirementResult;
import com.ssuai.domain.academic.embedding.AcademicEmbeddingClient;
import com.ssuai.domain.academic.embedding.EmbeddedChunk;
import com.ssuai.domain.academic.embedding.EmbeddedCorpus;

class AcademicPolicyServiceTests {

    private final AcademicPolicyCorpusCache corpusCache = mock(AcademicPolicyCorpusCache.class);
    private final AcademicEmbeddingClient embeddingClient = mock(AcademicEmbeddingClient.class);
    private final AcademicQuestionClassifier classifier = new AcademicQuestionClassifier();
    private final AcademicPolicyService service =
            new AcademicPolicyService(corpusCache, embeddingClient, classifier, new ScholarshipPolicyEvaluator());

    @Test
    void evidenceHeadingIsTheArticleTheMatchedTextSitsUnder() {
        AcademicPolicySource source = source("academic", "학칙");
        // The matched clause is the tail of 제27조 and lands in a chunk that no longer contains
        // that heading but does contain the next article's.
        String text = "제27조(휴학) " + "신청과 허가 절차를 정한다. ".repeat(50)
                + "⑥ 통산하여 6학기를 초과할 수 없다. 제28조(복학) 복학 절차는 따로 정한다.";
        when(corpusCache.embeddedCorpus(false)).thenReturn(EmbeddedCorpus.lexicalOnly(snapshot(source, text)));

        var response = service.search("통산", "academic", 3, false);

        assertThat(response.evidence()).isNotEmpty();
        assertThat(response.evidence().getFirst().heading()).isEqualTo("제27조(휴학)");
    }

    @Test
    void evidenceHeadingIsNotTheNextArticleThatOnlySharesAQueryWord() {
        AcademicPolicySource source = source("academic", "학칙시행세칙");
        String text = "제5조(휴학) " + "신청과 허가 절차를 정한다. ".repeat(50)
                + "④ 미등록 휴학 기간은 1년으로 한다. ⑤ 창업 휴학 기간은 학칙 제46조에 따라 2년으로 한다. "
                + "제6조(등록휴학자 복학 등록) <삭제 2017.07.17.> 제7조(복학) 복학 절차는 따로 정한다.";
        when(corpusCache.embeddedCorpus(false)).thenReturn(EmbeddedCorpus.lexicalOnly(snapshot(source, text)));

        var byTopic = service.search("휴학 기간", "academic", 1, false);
        var byNumber = service.search("제7조", "academic", 1, false);

        assertThat(byTopic.evidence().getFirst().snippet()).contains("창업 휴학 기간");
        assertThat(byTopic.evidence().getFirst().heading()).isEqualTo("제5조(휴학)");
        assertThat(byNumber.evidence().getFirst().heading()).isEqualTo("제7조(복학)");
    }

    @Test
    void searchReturnsScoredEvidenceFromOfficialSnapshot() {
        AcademicPolicySource source = source("graduation", "졸업사정 안내");
        AcademicPolicyCorpusSnapshot snapshot = snapshot(source, "졸업요건은 전공 학점, 교양 학점, 채플을 함께 확인한다.");
        when(corpusCache.embeddedCorpus(false)).thenReturn(EmbeddedCorpus.lexicalOnly(snapshot));

        var response = service.search("졸업 전공 학점", "graduation", 3, false);

        assertThat(response.evidence()).hasSize(1);
        assertThat(response.evidence().getFirst().title()).isEqualTo("졸업사정 안내");
        assertThat(response.evidence().getFirst().matchedTerms()).contains("졸업", "전공", "학점");
        assertThat(response.embeddingUsed()).isFalse();
        assertThat(response.fusionMethod()).isEqualTo("lexical");
        assertThat(response.empty()).isFalse();
        assertThat(response.note()).isNull();
    }

    @Test
    void searchOverManyMatchingChunksDoesNotCompareEveryPair() {
        AcademicPolicySource source = source("graduation", "졸업 규정");
        java.util.Random random = new java.util.Random(7);
        StringBuilder text = new StringBuilder();
        for (int chunk = 0; chunk < 400; chunk++) {
            text.append("졸업 요건 학점 ");
            for (int index = 0; index < 680; index++) {
                text.append((char) ('가' + random.nextInt(2000)));
            }
            text.append(". ");
        }
        when(corpusCache.embeddedCorpus(false))
                .thenReturn(EmbeddedCorpus.lexicalOnly(snapshot(source, text.toString())));

        long started = System.nanoTime();
        var response = service.search("졸업 요건 학점", "graduation", 5, false);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(response.evidence()).hasSize(5);
        // Near-duplicate removal used to compare every pair of matching chunks (tens of seconds here).
        assertThat(elapsedMs).isLessThan(5_000);
    }

    @Test
    void searchSignalsEmptyWhenNoEvidenceMatches() {
        AcademicPolicySource source = source("graduation", "졸업 규정 안내");
        AcademicPolicyCorpusSnapshot snapshot = snapshot(source, "졸업요건은 전공 학점과 교양 학점을 확인한다.");
        when(corpusCache.embeddedCorpus(false)).thenReturn(EmbeddedCorpus.lexicalOnly(snapshot));

        var response = service.search("기숙사 식단", "graduation", 3, false);

        assertThat(response.evidence()).isEmpty();
        assertThat(response.sources()).containsExactly(source);
        assertThat(response.empty()).isTrue();
        assertThat(response.note()).isEqualTo("관련 공식 출처를 찾지 못했어요.");
    }

    @Test
    void scholarshipCheckReturnsEligibleWhenAllRequirementsPass() {
        AcademicPolicySource source = source("scholarship", "외국인 유학생 장학금 안내");
        AcademicPolicyCorpusSnapshot snapshot = snapshot(source, """
                외국인 유학생 장학금은 외국인 유학생이어야 하며,
                2025학년도 이후 입학자, TOPIK 4급 이상, GPA 3.0 이상,
                취득학점 12학점 이상 기준을 충족해야 한다.
                """);
        when(corpusCache.embeddedCorpus(true)).thenReturn(EmbeddedCorpus.lexicalOnly(snapshot));

        var response = service.checkScholarshipPolicy(
                "외국인 유학생 장학금 TOPIK GPA 취득학점",
                3.4d,
                15,
                2025,
                4,
                true,
                true,
                5);

        assertThat(response.decision()).isEqualTo(Decision.ELIGIBLE);
        assertThat(response.inputFacts()).contains(
                "gpa=3.4", "earnedCredits=15", "admissionYear=2025", "topikLevel=4",
                "internationalStudent=true");
        assertThat(response.evidence()).isNotEmpty();
        assertThat(response.matchedRequirements())
                .extracting(MatchedRequirement::result)
                .containsOnly(RequirementResult.OK);
        assertThat(requirement(response, "GPA/평점 기준").required()).isEqualTo("GPA >= 3");
        assertThat(requirement(response, "GPA/평점 기준").userValue()).isEqualTo(3.4d);
        assertThat(requirement(response, "취득학점 기준").required()).isEqualTo("earnedCredits >= 12");
        assertThat(requirement(response, "취득학점 기준").userValue()).isEqualTo(15);
        assertThat(requirement(response, "입학연도 기준").required()).isEqualTo("admissionYear >= 2025");
        assertThat(requirement(response, "TOPIK 급수 기준").required()).isEqualTo("topikLevel >= 4");
        assertThat(requirement(response, "대상 학생 유형").required()).isEqualTo("외국인 유학생");
    }

    @Test
    void scholarshipCheckReturnsNotEligibleWhenAnyRequirementFails() {
        AcademicPolicySource source = source("scholarship", "교내장학금 안내");
        AcademicPolicyCorpusSnapshot snapshot = snapshot(
                source, "백마성적우수장학금은 GPA 3.5 이상, 취득학점 15학점 이상을 충족해야 한다.");
        when(corpusCache.embeddedCorpus(false)).thenReturn(EmbeddedCorpus.lexicalOnly(snapshot));

        var response = service.checkScholarshipPolicy(
                "백마성적우수장학금 GPA 취득학점",
                3.2d,
                15,
                null,
                null,
                false,
                false,
                5);

        assertThat(response.decision()).isEqualTo(Decision.NOT_ELIGIBLE);
        assertThat(requirement(response, "GPA/평점 기준").result()).isEqualTo(RequirementResult.FAIL);
        assertThat(requirement(response, "GPA/평점 기준").userValue()).isEqualTo(3.2d);
        assertThat(requirement(response, "GPA/평점 기준").required()).isEqualTo("GPA >= 3.5");
        assertThat(requirement(response, "취득학점 기준").result()).isEqualTo(RequirementResult.OK);
    }

    @Test
    void scholarshipCheckDoesNotFailAnEarlierInternationalCohortOnAnotherCohortsTable() {
        AcademicPolicySource source = source("scholarship", "외국인 유학생 장학금 안내");
        when(corpusCache.embeddedCorpus(false)).thenReturn(EmbeddedCorpus.lexicalOnly(snapshot(source,
                "외국인 유학생 장학금 2025학년도 이후 입학자 기준: TOPIK 4급 이상. "
                        + "2018~2024학년도 입학자: GPA 3.5 이상, TOPIK 4급 이상 수업료 60%.")));

        var response = service.checkScholarshipPolicy(
                "외국인 유학생 장학금", 3.6d, 15, 2023, 4, true, false, 5);

        assertThat(response.decision()).isEqualTo(Decision.INSUFFICIENT_EVIDENCE);
        assertThat(requirement(response, "입학연도 기준").required()).isEqualTo("admissionYear >= 2025");
        assertThat(requirement(response, "입학연도 기준").result()).isEqualTo(RequirementResult.UNKNOWN);
        assertThat(requirement(response, "TOPIK 급수 기준").result()).isEqualTo(RequirementResult.OK);
    }

    @Test
    void scholarshipCheckDoesNotJudgeADomesticStudentByInternationalEvidence() {
        AcademicPolicySource source = source("scholarship", "외국인 유학생 장학금 안내");
        when(corpusCache.embeddedCorpus(false)).thenReturn(EmbeddedCorpus.lexicalOnly(snapshot(source,
                "외국인 유학생 성적 장학금 2025학년도 이후 입학자 기준: GPA 3.0 이상, TOPIK 4급 이상.")));

        // topikLevel is appended to the search query, which must not read as a TOPIK question.
        var response = service.checkScholarshipPolicy(
                "성적 장학금 받을 수 있어?", 4.3d, 18, 2023, 0, false, false, 5);

        assertThat(response.decision()).isEqualTo(Decision.INSUFFICIENT_EVIDENCE);
        assertThat(response.matchedRequirements())
                .extracting(MatchedRequirement::result)
                .doesNotContain(RequirementResult.FAIL);
        assertThat(response.matchedRequirements())
                .extracting(MatchedRequirement::requirement)
                .doesNotContain("TOPIK 급수 기준");
    }

    @Test
    void scholarshipCheckReturnsInsufficientEvidenceWhenRequiredInputIsMissing() {
        AcademicPolicySource source = source("scholarship", "교내장학금 안내");
        AcademicPolicyCorpusSnapshot snapshot = snapshot(
                source, "백마성적우수장학금은 GPA 3.5 이상, 취득학점 15학점 이상을 충족해야 한다.");
        when(corpusCache.embeddedCorpus(false)).thenReturn(EmbeddedCorpus.lexicalOnly(snapshot));

        var response = service.checkScholarshipPolicy(
                "백마성적우수장학금 GPA 취득학점",
                null,
                15,
                null,
                null,
                false,
                false,
                5);

        assertThat(response.decision()).isEqualTo(Decision.INSUFFICIENT_EVIDENCE);
        assertThat(requirement(response, "GPA/평점 기준").result()).isEqualTo(RequirementResult.UNKNOWN);
        assertThat(requirement(response, "GPA/평점 기준").userValue()).isNull();
        assertThat(requirement(response, "취득학점 기준").result()).isEqualTo(RequirementResult.OK);
    }

    @Test
    void scholarshipCheckReturnsInsufficientEvidenceWhenPolicyThresholdIsMissing() {
        AcademicPolicySource source = source("scholarship", "교내장학금 안내");
        AcademicPolicyCorpusSnapshot snapshot = snapshot(source, "백마성적우수장학금은 성적과 취득학점 기준을 확인한다.");
        when(corpusCache.embeddedCorpus(true)).thenReturn(EmbeddedCorpus.lexicalOnly(snapshot));

        var response = service.checkScholarshipPolicy(
                "백마성적우수장학금",
                4.1d,
                15,
                null,
                null,
                false,
                true,
                5);

        assertThat(response.inputFacts()).contains("gpa=4.1", "earnedCredits=15", "internationalStudent=false");
        assertThat(response.decision()).isEqualTo(Decision.INSUFFICIENT_EVIDENCE);
        assertThat(response.matchedRequirements())
                .extracting(MatchedRequirement::result)
                .contains(RequirementResult.UNKNOWN);
        assertThat(response.evidence()).isNotEmpty();
    }

    @Test
    void hybridSearchSurfacesSemanticOnlyChunkViaRrf() {
        // Query shares NO literal token with the doc ("필요한 학점" vs "이수 단위"),
        // so lexical scores 0. Only the embedding (stubbed high cosine) can surface it.
        AcademicPolicySource source = source("graduation", "졸업 안내");
        AcademicPolicyCorpusSnapshot snapshot = snapshot(source, "본교 학사과정 이수 단위는 총 130을 충족해야 한다.");
        EmbeddedChunk chunk = new EmbeddedChunk(
                source, 0, "본교 학사과정 이수 단위는 총 130을 충족해야 한다.", new float[] {1.0f, 0.0f});
        when(corpusCache.embeddedCorpus(false))
                .thenReturn(new EmbeddedCorpus(snapshot, List.of(chunk), true));
        when(embeddingClient.embedQuery("졸업에 필요한 점수"))
                .thenReturn(new float[] {1.0f, 0.0f}); // cosine 1.0 with the chunk

        var response = service.search("졸업에 필요한 점수", "graduation", 3, false);

        assertThat(response.embeddingUsed()).isTrue();
        assertThat(response.fusionMethod()).isEqualTo("rrf");
        assertThat(response.evidence()).hasSize(1);
        assertThat(response.evidence().getFirst().snippet()).contains("이수 단위");
    }

    @Test
    void hybridFallsBackToLexicalWhenQueryEmbeddingFails() {
        AcademicPolicySource source = source("graduation", "졸업사정 안내");
        AcademicPolicyCorpusSnapshot snapshot = snapshot(source, "졸업요건은 전공 학점, 교양 학점, 채플을 함께 확인한다.");
        EmbeddedChunk chunk = new EmbeddedChunk(
                source, 0, "졸업요건은 전공 학점, 교양 학점, 채플을 함께 확인한다.", new float[] {1.0f, 0.0f});
        when(corpusCache.embeddedCorpus(false))
                .thenReturn(new EmbeddedCorpus(snapshot, List.of(chunk), true));
        when(embeddingClient.embedQuery("졸업 전공 학점")).thenReturn(new float[0]); // embed failed

        var response = service.search("졸업 전공 학점", "graduation", 3, false);

        assertThat(response.embeddingUsed()).isFalse();
        assertThat(response.fusionMethod()).isEqualTo("lexical");
        assertThat(response.evidence()).hasSize(1);
    }

    private static AcademicPolicyCorpusSnapshot snapshot(AcademicPolicySource source, String text) {
        AcademicPolicyDocument document = new AcademicPolicyDocument(
                source,
                text,
                true,
                false,
                Instant.parse("2026-06-06T00:00:00Z"),
                "hash");
        return new AcademicPolicyCorpusSnapshot(
                List.of(source),
                List.of(document),
                true,
                false,
                Instant.parse("2026-06-06T00:00:00Z"));
    }

    @Test
    void rejectsUnknownCategoryWithValidValues() {
        assertThatThrownBy(() -> service.brief("재수강", "없는분류", 3, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("category: 지원하지 않는 학사 정책 분류입니다. 가능한 값: graduation, scholarship, academic, calendar. 받은 값: '없는분류'.");
        assertThatThrownBy(() -> service.search("재수강", "xyz", 3, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.listSources("xyz", false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsGeneralCategoryAliasesAsAcademic() {
        AcademicPolicySource source = source("graduation", "졸업 규정 안내");
        when(corpusCache.snapshot(false)).thenReturn(snapshot(source, "졸업요건 안내"));

        for (String alias : List.of("학사", "전체", "일반", "all", "General", "calendar")) {
            assertThatCode(() -> service.listSources(alias, false)).doesNotThrowAnyException();
        }
        assertThat(service.listSources("all", false)).containsExactly(source);
    }

    @Test
    void topikLevelZeroMeansNoTopikAndIsAccepted() {
        AcademicPolicySource source = source("scholarship", "외국인 유학생 장학금");
        when(corpusCache.embeddedCorpus(false)).thenReturn(
                EmbeddedCorpus.lexicalOnly(snapshot(source, "외국인 유학생 장학금은 TOPIK 4급 이상이어야 한다.")));

        assertThatCode(() -> service.checkScholarshipPolicy("외국인 장학", null, null, null, 0, true, false, 3))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsImpossibleScholarshipInputs() {
        assertThatThrownBy(() -> service.checkScholarshipPolicy("장학", 9.9d, -5, null, null, null, false, 3))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("gpa: 0 이상 4.5 이하여야 합니다. 받은 값: 9.9.");
        assertThatThrownBy(() -> service.checkScholarshipPolicy("장학", 3.0d, -5, null, null, null, false, 3))
                .hasMessageContaining("earnedCredits");
        assertThatThrownBy(() -> service.checkScholarshipPolicy("장학", null, null, 1800, null, null, false, 3))
                .hasMessageContaining("admissionYear");
        assertThatThrownBy(() -> service.checkScholarshipPolicy("장학", null, null, null, 7, null, false, 3))
                .hasMessageContaining("topikLevel");
    }

    private static AcademicPolicySource source(String category, String title) {
        return new AcademicPolicySource(
                "source-1",
                title,
                category,
                "official-page",
                "https://ssu.ac.kr",
                "https://ssu.ac.kr",
                "official-page",
                null,
                LocalDate.of(2026, 6, 6),
                true,
                "LIVE_SOURCE",
                title);
    }

    private static MatchedRequirement requirement(
            com.ssuai.domain.academic.dto.ScholarshipPolicyCheckResponse response,
            String name) {
        return response.matchedRequirements().stream()
                .filter(requirement -> requirement.requirement().equals(name))
                .findFirst()
                .orElseThrow();
    }
}
