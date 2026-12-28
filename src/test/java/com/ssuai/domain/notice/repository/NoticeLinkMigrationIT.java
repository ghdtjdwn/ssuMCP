package com.ssuai.domain.notice.repository;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.ssuai.support.AbstractPostgresIT;

@Transactional
class NoticeLinkMigrationIT extends AbstractPostgresIT {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void pagedLinkMigrationKeepsTheNewestRowOfEachNotice() {
        NoticeIndexRepositoryTests.assertPagedLinkMigrationKeepsTheNewestRow(jdbcTemplate, "postgresql");
    }
}
