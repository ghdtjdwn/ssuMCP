package com.ssuai.domain.mcp.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.auth.mcp.dto.McpPrivateToolResponse;
import java.util.List;
import com.ssuai.domain.lms.dto.AssignmentsCompactResponse;
import com.ssuai.domain.lms.dto.AssignmentsResponse;
import com.ssuai.domain.lms.dto.LmsTermItem;
import com.ssuai.domain.lms.dto.LmsTermSelection;
import com.ssuai.domain.lms.dto.LmsTermsResponse;
import com.ssuai.domain.lms.service.LmsAssignmentsService;
import com.ssuai.domain.lms.service.LmsTermResolver;
import com.ssuai.global.exception.ConnectorRateLimitedException;

/**
 * MCP tool for the authenticated student's pending LMS assignments (Task 18 Slice C).
 *
 * <p>Requires mcp_session_id with the LMS provider linked. Returns AUTH_REQUIRED with
 * a loginUrl otherwise. The SAINT auth callback also links LMS as a best-effort, so a
 * single login usually covers both.
 *
 * <p>The chatbot path (LlmChatService) calls LmsAssignmentsService directly and does
 * not invoke this method.
 */
@Component
public class LmsAssignmentsMcpTool {

    private static final Logger log = LoggerFactory.getLogger(LmsAssignmentsMcpTool.class);

    private final LmsAssignmentsService assignmentsService;
    private final McpAuthHelper authHelper;

    public LmsAssignmentsMcpTool(LmsAssignmentsService assignmentsService, McpAuthHelper authHelper) {
        this.assignmentsService = assignmentsService;
        this.authHelper = authHelper;
    }

    @Tool(
            name = "get_my_assignments",
            description = "SSU Campus(숭실대학교 캠퍼스)에서 인증된 학생의 미제출 LMS 과제와 퀴즈를 조회합니다. "
                    + "mcp_session_id 필요(LMS 로그인). "
                    + "compact=true 지원. "
                    + "term_id를 지정하지 않으면 LMS 기본 학기를 사용합니다. "
                    + "다른 학기 과제를 조회하려면 get_my_lms_terms로 학기 목록을 먼저 확인하세요. "
                    + "미인증 시 loginUrl이 포함된 AUTH_REQUIRED를 반환하므로, loginUrl을 사용자에게 보여주고 "
                    + "브라우저에서 로그인하도록 안내한 뒤 발급된 mcp_session_id로 다시 호출하세요."
    )
    public McpPrivateToolResponse<Object> getMyAssignments(
            @ToolParam(required = false, description = "선택 MCP session ID. 생략하면 현재 MCP transport에 안전하게 바인딩된 세션을 사용합니다.")
            String mcp_session_id,
            @ToolParam(description = "compact=true: 과제명·마감일만 반환. compact=false(기본): 상세 정보 포함.", required = false)
            Boolean compact,
            @ToolParam(required = false,
                    description = "조회할 학기 ID (get_my_lms_terms에서 반환된 id). null이면 LMS 기본 학기 사용.")
            Long term_id) {
        boolean isCompact = Boolean.TRUE.equals(compact);
        return authHelper.resolvePrincipal(mcp_session_id, McpProviderType.LMS)
                .map(principal -> {
                    log.debug("get_my_assignments: termId={}", term_id);
                    AssignmentsResponse data;
                    try {
                        data = assignmentsService.fetchAssignments(principal.providerSessionKey(), term_id);
                    } catch (ConnectorRateLimitedException e) {
                        return LmsMcpToolResponse.<Object>rateLimited(principal.sessionId(), e);
                    }
                    Object payload = isCompact
                            ? AssignmentsCompactResponse.from(data)
                            : data;
                    return McpPrivateToolResponse.ok(
                            principal.sessionId(), McpProviderType.LMS.name(), payload);
                })
                .orElseGet(() -> {
                    log.debug("get_my_assignments: LMS not linked, returning AUTH_REQUIRED");
                    return authHelper.<Object>buildAuthRequired(mcp_session_id, McpProviderType.LMS);
                });
    }

    @Tool(
            name = "get_my_lms_terms",
            description = "사용자의 LMS 등록 학기 목록을 반환합니다. "
                    + "각 학기의 id, name, 시작/종료 날짜, 현재 기본 학기 여부(defaultTerm)를 포함합니다. "
                    + "defaultTerm=true는 현재 활성 학기 하나에만 표시됩니다(term_id 생략 시 이 학기가 사용됨). "
                    + "반환된 id를 get_my_lecture_list 또는 get_my_assignments의 term_id 파라미터에 사용하세요. "
                    + "mcp_session_id 필요(LMS 로그인)."
    )
    public McpPrivateToolResponse<Object> getMyLmsTerms(
            @ToolParam(required = false, description = "선택 MCP session ID. 생략하면 현재 MCP transport에 안전하게 바인딩된 세션을 사용합니다.")
            String mcp_session_id) {
        return authHelper.resolvePrincipal(mcp_session_id, McpProviderType.LMS)
                .map(principal -> {
                    List<LmsTermItem> rawTerms;
                    try {
                        rawTerms = assignmentsService.fetchTerms(principal.providerSessionKey());
                    } catch (ConnectorRateLimitedException e) {
                        return LmsMcpToolResponse.<Object>rateLimited(principal.sessionId(), e);
                    }
                    LmsTermSelection selection = LmsTermResolver.select(rawTerms, null);
                    List<LmsTermItem> terms = LmsTermResolver.withResolvedDefault(rawTerms);
                    return McpPrivateToolResponse.ok(
                            principal.sessionId(), McpProviderType.LMS.name(),
                            (Object) LmsTermsResponse.from(terms, selection));
                })
                .orElseGet(() -> authHelper.<Object>buildAuthRequired(mcp_session_id, McpProviderType.LMS));
    }
}
