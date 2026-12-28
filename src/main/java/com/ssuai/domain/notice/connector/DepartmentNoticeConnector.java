package com.ssuai.domain.notice.connector;

import com.ssuai.domain.notice.dto.Notice;
import java.util.List;
import java.util.Optional;

public interface DepartmentNoticeConnector {
    /** 한국어 학과명 → 해당 학과 공지 전체(최신순). 없는 학과면 빈 목록 반환. */
    List<Notice> fetchAllByDepartment(String departmentName);
    /** 지원하는 학과 이름 목록 반환 */
    List<String> listDepartments();

    /** The listed name for what the caller typed, or empty when there is no such department. */
    default Optional<String> resolveDepartment(String name) {
        return listDepartments().contains(name) ? Optional.of(name) : Optional.empty();
    }
}
