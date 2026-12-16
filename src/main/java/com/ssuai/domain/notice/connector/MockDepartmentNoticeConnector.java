package com.ssuai.domain.notice.connector;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.ssuai.domain.notice.dto.Notice;

@Component
@ConditionalOnProperty(name = "ssuai.connector.department-notice", havingValue = "mock", matchIfMissing = true)
public class MockDepartmentNoticeConnector implements DepartmentNoticeConnector {

    @Override
    public List<Notice> fetchAllByDepartment(String departmentName) {
        if ("장학팀".equals(departmentName)) {
            return List.of(new Notice("장학금 신청 안내", "http://link", "2026-05-23", "", "장학팀", "장학"));
        }
        return List.of();
    }

    @Override
    public List<String> listDepartments() {
        return List.of("컴퓨터학부", "소프트웨어학부", "장학팀");
    }
}
