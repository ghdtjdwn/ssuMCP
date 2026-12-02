package com.ssuai.domain.mcp.tool;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.auth.mcp.dto.McpPrivateToolResponse;
import com.ssuai.domain.lms.read.LmsMaterialReadException;
import com.ssuai.domain.lms.read.LmsMaterialReadService;
import com.ssuai.global.exception.ConnectorException;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsSessionExpiredException;

@Component
public class LmsMaterialReadMcpTool {

    private final LmsMaterialReadService readService;
    private final McpAuthHelper authHelper;

    public LmsMaterialReadMcpTool(LmsMaterialReadService readService, McpAuthHelper authHelper) {
        this.readService = readService;
        this.authHelper = authHelper;
    }

    @Tool(
            name = "read_lms_material",
            description = "사용자 본인의 LMS 강의자료 하나의 본문을 텍스트로 읽어 옵니다(학습 정리·요약·문제 만들기·과제 이해용). "
                    + "content_id는 get_my_lms_courses 응답의 자료 항목에서 가져오고, 같은 항목의 courseId를 course_id로 함께 주면 더 빠릅니다. "
                    + "읽는 형식: PDF(텍스트 레이어), DOCX, PPTX, HWPX, TXT·MD·CSV·HTML·JSON·XML·소스코드. "
                    + "강의 영상·음성은 가져오지도 처리하지도 않으며, HWP·DOC·PPT·XLS·ZIP·이미지는 UNSUPPORTED_FORMAT으로 거절되니 prepare_lms_material_export를 안내하세요. "
                    + "스캔 PDF는 textAvailable=false(reason NO_TEXT_LAYER)입니다. "
                    + "본문은 max_chars 단위로 나눠 반환되며 '[페이지 n/N]'·'[슬라이드 n/N]' 표시와 pages 범위가 들어 있어 인용할 수 있습니다. "
                    + "nextCursor가 있으면 남은 분량(remainingChars)이 있다는 뜻이니, 사용자가 원할 때 cursor에 그대로 넣어 이어 읽으세요. "
                    + "mcp_session_id 필요(LMS 로그인)."
    )
    public McpPrivateToolResponse<Object> readLmsMaterial(
            @ToolParam(required = false, description = "선택 MCP session ID. 생략하면 현재 MCP transport에 안전하게 바인딩된 세션을 사용합니다.")
            String mcp_session_id,
            @ToolParam(description = "읽을 자료의 content_id (get_my_lms_courses 또는 get_my_lms_materials 응답).")
            String content_id,
            @ToolParam(required = false, description = "자료가 속한 과목 ID(자료 항목의 courseId). 주면 그 과목 목록만 확인합니다.")
            Long course_id,
            @ToolParam(required = false, description = "자료가 속한 학기 ID. 생략 시 현재 활성 학기입니다.")
            Long term_id,
            @ToolParam(required = false, description = "이어 읽기 위치. 직전 응답의 nextCursor를 그대로 전달합니다. 생략하면 처음부터 읽습니다.")
            String cursor,
            @ToolParam(required = false, description = "한 번에 받을 최대 글자 수(1000~20000, 기본 12000).")
            Integer max_chars
    ) {
        if (content_id == null || content_id.isBlank()) {
            throw new IllegalArgumentException("content_id: 필수 값입니다. get_my_lms_courses 응답의 content_id를 전달해 주세요.");
        }
        return authHelper.resolvePrincipal(mcp_session_id, McpProviderType.LMS)
                .map(principal -> {
                    try {
                        return McpPrivateToolResponse.<Object>ok(
                                principal.sessionId(), McpProviderType.LMS.name(),
                                readService.read(principal.providerSessionKey(), content_id.strip(),
                                        course_id, term_id, cursor, max_chars));
                    } catch (LmsSessionExpiredException e) {
                        return authHelper.<Object>buildAuthRequired(mcp_session_id, McpProviderType.LMS);
                    } catch (LmsApiException e) {
                        return LmsMcpToolResponse.<Object>upstreamFailure(principal.sessionId(), e);
                    } catch (ConnectorRateLimitedException e) {
                        return LmsMcpToolResponse.<Object>rateLimited(principal.sessionId(), e);
                    } catch (LmsMaterialReadException e) {
                        LmsMaterialReadException.Outcome outcome = e.outcome();
                        return McpPrivateToolResponse.<Object>outcome(
                                outcome.name(), principal.sessionId(), McpProviderType.LMS.name(), null,
                                outcome.userMessage(), outcome.developerMessage(), outcome.retryable());
                    } catch (ConnectorException e) {
                        return McpPrivateToolResponse.<Object>outcome(
                                "UPSTREAM_UNAVAILABLE", principal.sessionId(), McpProviderType.LMS.name(), null,
                                "LMS 서버에서 요청한 정보를 가져오지 못했어요. 잠시 후 다시 시도해 주세요.",
                                "UPSTREAM_UNAVAILABLE. LMS request failed.", true);
                    }
                })
                .orElseGet(() -> authHelper.<Object>buildAuthRequired(mcp_session_id, McpProviderType.LMS));
    }
}
