package com.ssuai.domain.mcp.tool;

import java.util.List;
import java.util.function.Function;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.auth.mcp.dto.McpPrivateToolResponse;
import com.ssuai.domain.lms.read.LmsCourseworkException;
import com.ssuai.domain.lms.read.LmsCourseworkService;
import com.ssuai.global.exception.ConnectorException;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsSessionExpiredException;

/**
 * The student's own LMS course work for their own LLM client (ADR 0105): assignments with their own
 * submission, announcements and syllabus, as text. Read-only; no submission, no other students.
 */
@Component
public class LmsCourseworkMcpTools {

    private static final String SESSION_DESCRIPTION =
            "선택 MCP session ID. 생략하면 현재 MCP transport에 안전하게 바인딩된 세션을 사용합니다.";

    private final LmsCourseworkService coursework;
    private final McpAuthHelper authHelper;

    public LmsCourseworkMcpTools(LmsCourseworkService coursework, McpAuthHelper authHelper) {
        this.coursework = coursework;
        this.authHelper = authHelper;
    }

    @Tool(
            name = "get_lms_course_assignments",
            description = "사용자 본인의 LMS 과제 목록을 과목·마감 순으로 조회합니다(마감·열림·잠금 시각, 배점, 제출 방식, "
                    + "본인 제출 상태·점수, 설명·첨부 유무). scope=upcoming(기본)은 아직 내지 않았고 받는 중인 과제, scope=all은 전체입니다. "
                    + "course_id를 생략하면 학기의 모든 과목입니다. 과제 설명 전문은 read_lms_assignment로 읽습니다. "
                    + "다른 학생의 제출·성적·명단은 제공하지 않습니다. 결과가 많으면 nextCursor로 이어 봅니다. "
                    + "mcp_session_id 필요(LMS 로그인)."
    )
    public McpPrivateToolResponse<Object> getLmsCourseAssignments(
            @ToolParam(required = false, description = SESSION_DESCRIPTION) String mcp_session_id,
            @ToolParam(required = false, description = "과목 ID(get_my_lms_courses의 과목 id). 생략하면 학기의 모든 과목.")
            Long course_id,
            @ToolParam(required = false, description = "학기 ID. 생략 시 현재 활성 학기.") Long term_id,
            @ToolParam(required = false, description = "upcoming(기본) 또는 all.") String scope,
            @ToolParam(required = false, description = "이어 보기 위치. 직전 응답의 nextCursor.") String cursor) {
        return call(mcp_session_id, owner -> coursework.listAssignments(owner, course_id, term_id, scope, cursor));
    }

    @Tool(
            name = "read_lms_assignment",
            description = "사용자 본인 과목의 과제 하나를 읽습니다: 과제 설명 전문(텍스트, 목록·표·링크 주소 유지), 마감·잠금 시각, 배점, "
                    + "제출 방식, 본인 제출 상태·점수, 첨부 파일 이름·크기. 첨부 파일 내용과 본문 속 링크는 가져오지 않습니다. "
                    + "본문이 길면 nextCursor로 이어 읽습니다. 과제 답안을 대신 제출하지 않는 읽기 전용 도구입니다. "
                    + "mcp_session_id 필요(LMS 로그인)."
    )
    public McpPrivateToolResponse<Object> readLmsAssignment(
            @ToolParam(required = false, description = SESSION_DESCRIPTION) String mcp_session_id,
            @ToolParam(description = "과목 ID") Long course_id,
            @ToolParam(description = "과제 ID(get_lms_course_assignments의 assignmentId)") Long assignment_id,
            @ToolParam(required = false, description = "학기 ID. 생략 시 현재 활성 학기.") Long term_id,
            @ToolParam(required = false, description = "이어 읽기 위치. 직전 응답의 nextCursor.") String cursor,
            @ToolParam(required = false, description = "한 번에 받을 최대 글자 수(1000~20000, 기본 12000).") Integer max_chars) {
        require(course_id, "course_id");
        require(assignment_id, "assignment_id");
        return call(mcp_session_id, owner -> coursework.readAssignment(
                owner, course_id, assignment_id, term_id, cursor, max_chars));
    }

    @Tool(
            name = "get_lms_announcements",
            description = "사용자 본인 과목의 LMS 공지 목록을 최신순으로 조회합니다(제목, 게시 시각, 본문 앞부분, 첨부 개수). "
                    + "course_ids를 생략하면 학기의 모든 과목(최대 20개)입니다. since_days(1~120, 기본 30), limit(1~20, 기본 10). "
                    + "전문은 read_lms_announcement로 읽습니다. 학교 전체 공지는 공지사항 도구를 쓰세요. "
                    + "mcp_session_id 필요(LMS 로그인)."
    )
    public McpPrivateToolResponse<Object> getLmsAnnouncements(
            @ToolParam(required = false, description = SESSION_DESCRIPTION) String mcp_session_id,
            @ToolParam(required = false, description = "과목 ID 목록(최대 20개). 생략하면 학기의 모든 과목.")
            List<Long> course_ids,
            @ToolParam(required = false, description = "학기 ID. 생략 시 현재 활성 학기.") Long term_id,
            @ToolParam(required = false, description = "며칠 전 공지까지(1~120, 기본 30).") Integer since_days,
            @ToolParam(required = false, description = "최대 개수(1~20, 기본 10).") Integer limit) {
        return call(mcp_session_id, owner -> coursework.listAnnouncements(owner, course_ids, term_id, since_days, limit));
    }

    @Tool(
            name = "read_lms_announcement",
            description = "사용자 본인 과목의 LMS 공지 하나를 전문 텍스트로 읽습니다(목록·표·링크 주소 유지, 첨부 파일은 이름·크기만). "
                    + "본문이 길면 nextCursor로 이어 읽습니다. mcp_session_id 필요(LMS 로그인)."
    )
    public McpPrivateToolResponse<Object> readLmsAnnouncement(
            @ToolParam(required = false, description = SESSION_DESCRIPTION) String mcp_session_id,
            @ToolParam(description = "과목 ID") Long course_id,
            @ToolParam(description = "공지 ID(get_lms_announcements의 announcementId)") Long announcement_id,
            @ToolParam(required = false, description = "학기 ID. 생략 시 현재 활성 학기.") Long term_id,
            @ToolParam(required = false, description = "이어 읽기 위치. 직전 응답의 nextCursor.") String cursor,
            @ToolParam(required = false, description = "한 번에 받을 최대 글자 수(1000~20000, 기본 12000).") Integer max_chars) {
        require(course_id, "course_id");
        require(announcement_id, "announcement_id");
        return call(mcp_session_id, owner -> coursework.readAnnouncement(
                owner, course_id, announcement_id, term_id, cursor, max_chars));
    }

    @Tool(
            name = "read_lms_syllabus",
            description = "사용자 본인 과목의 LMS 강의계획서를 텍스트로 읽습니다(평가 비율 표·주차 계획·링크 주소 유지). "
                    + "비어 있으면 textAvailable=false입니다. 길면 nextCursor로 이어 읽습니다. mcp_session_id 필요(LMS 로그인)."
    )
    public McpPrivateToolResponse<Object> readLmsSyllabus(
            @ToolParam(required = false, description = SESSION_DESCRIPTION) String mcp_session_id,
            @ToolParam(description = "과목 ID") Long course_id,
            @ToolParam(required = false, description = "학기 ID. 생략 시 현재 활성 학기.") Long term_id,
            @ToolParam(required = false, description = "이어 읽기 위치. 직전 응답의 nextCursor.") String cursor,
            @ToolParam(required = false, description = "한 번에 받을 최대 글자 수(1000~20000, 기본 12000).") Integer max_chars) {
        require(course_id, "course_id");
        return call(mcp_session_id, owner -> coursework.readSyllabus(owner, course_id, term_id, cursor, max_chars));
    }

    private McpPrivateToolResponse<Object> call(String mcpSessionId, Function<String, Object> read) {
        return authHelper.resolvePrincipal(mcpSessionId, McpProviderType.LMS)
                .map(principal -> {
                    try {
                        return McpPrivateToolResponse.<Object>ok(principal.sessionId(), McpProviderType.LMS.name(),
                                read.apply(principal.providerSessionKey()));
                    } catch (LmsSessionExpiredException e) {
                        return authHelper.<Object>buildAuthRequired(mcpSessionId, McpProviderType.LMS);
                    } catch (LmsApiException e) {
                        return LmsMcpToolResponse.<Object>upstreamFailure(principal.sessionId(), e);
                    } catch (LmsCourseworkException e) {
                        LmsCourseworkException.Outcome outcome = e.outcome();
                        return McpPrivateToolResponse.<Object>outcome(
                                outcome.name(), principal.sessionId(), McpProviderType.LMS.name(), null,
                                outcome.userMessage(), outcome.developerMessage(), outcome.retryable());
                    } catch (ConnectorRateLimitedException e) {
                        return LmsMcpToolResponse.<Object>rateLimited(principal.sessionId(), e);
                    } catch (ConnectorException e) {
                        return McpPrivateToolResponse.<Object>outcome(
                                "UPSTREAM_UNAVAILABLE", principal.sessionId(), McpProviderType.LMS.name(), null,
                                "LMS 서버에서 요청한 정보를 가져오지 못했어요. 잠시 후 다시 시도해 주세요.",
                                "UPSTREAM_UNAVAILABLE. LMS request failed.", true);
                    }
                })
                .orElseGet(() -> authHelper.<Object>buildAuthRequired(mcpSessionId, McpProviderType.LMS));
    }

    private static void require(Long value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + ": 필수 값입니다.");
        }
    }
}
