package com.ssuai.domain.mcp.tool;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import com.ssuai.domain.dorm.service.DormMealService;
import com.ssuai.domain.meal.dto.WeeklyMealResponse;
import com.ssuai.global.exception.ConnectorAccessBlockedException;
import com.ssuai.global.exception.ConnectorException;

@Component
public class DormMcpTools {

    // Shown as-is to the user: the dorm site refuses data-centre networks, so retrying cannot help.
    static final String BLOCKED_NOTICE = "기숙사 홈페이지가 외부 서버의 접속을 차단하고 있어 기숙사 식단을 제공하지 못하고 있습니다. "
            + "일시적인 장애가 아니므로 다시 시도하지 말고, 기숙사 홈페이지에서 직접 확인하도록 안내해 주세요: "
            + "https://ssudorm.ssu.ac.kr:444/SShostel/mall_main.php?viewform=B0001_foodboard_list&board_no=1";

    private final DormMealService dormMealService;

    public DormMcpTools(DormMealService dormMealService) {
        this.dormMealService = dormMealService;
    }

    @Tool(
            name = "get_dorm_weekly_meal",
            description = "숭실대학교 레지던스홀(기숙사) 식당의 이번 주 주간 메뉴를 조회합니다. 7일치 조식/중식/석식과 휴무 정보를 함께 반환합니다."
    )
    public WeeklyMealResponse getDormWeeklyMeal() {
        try {
            return dormMealService.getThisWeekMeal();
        } catch (ConnectorAccessBlockedException exception) {
            throw new IllegalStateException(BLOCKED_NOTICE, exception);
        } catch (ConnectorException exception) {
            throw new IllegalStateException(ConnectorErrorMessages.forResource("기숙사 식단", exception), exception);
        }
    }
}
