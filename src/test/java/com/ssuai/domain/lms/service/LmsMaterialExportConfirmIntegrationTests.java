package com.ssuai.domain.lms.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.ssuai.domain.action.ActionAudit;
import com.ssuai.domain.action.ActionAuditRepository;
import com.ssuai.domain.action.ActionService;
import com.ssuai.domain.action.ActionStatus;
import com.ssuai.domain.lms.dto.LmsExportConfirmResponse;
import com.ssuai.domain.lms.dto.LmsExportSelectionItem;
import com.ssuai.domain.lms.dto.SelectionPayload;
import com.ssuai.domain.lms.export.LmsExportJobRepository;

/**
 * Runs confirm against real JPA transactions. The unit tests mock ActionService, so they cannot see
 * how the claim (REQUIRES_NEW) and the surrounding confirm transaction share one ActionAudit row.
 */
@SpringBootTest
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LmsMaterialExportConfirmIntegrationTests {

    private static final String OWNER = "mcp-session-export-confirm";
    private static final String CREDENTIAL_KEY = "lms-generation-a";

    @Autowired private LmsMaterialExportService exportService;
    @Autowired private ActionService actionService;
    @Autowired private ActionAuditRepository actionRepository;
    @Autowired private LmsExportJobRepository exportJobs;

    @BeforeEach
    void clean() {
        // The export build worker may claim a queued job from an earlier test at any moment; a batch
        // delete has no per-row version check to lose that race.
        exportJobs.deleteAllInBatch();
        actionRepository.deleteAllInBatch();
    }

    @Test
    void confirmQueuesJobAndCompletesTheClaimedAction() {
        ActionAudit pending = pendingExport();

        LmsExportConfirmResponse response = exportService.confirmForMcp(OWNER, CREDENTIAL_KEY, pending.getId());

        assertThat(response.downloadUrl()).contains("/api/lms/exports/" + response.jobId() + "/download?token=");
        assertThat(exportJobs.findByOwnerMcpSessionIdAndSourceActionId(OWNER, pending.getId())).isPresent();
        assertThat(actionRepository.findById(pending.getId()).orElseThrow().getStatus())
                .isEqualTo(ActionStatus.SUCCESS);
    }

    @Test
    void confirmWithoutActionIdUsesTheSinglePendingExport() {
        ActionAudit pending = pendingExport();

        LmsExportConfirmResponse response = exportService.confirmForMcp(OWNER, CREDENTIAL_KEY, null);

        assertThat(exportJobs.findById(response.jobId())).isPresent();
        assertThat(actionRepository.findById(pending.getId()).orElseThrow().getStatus())
                .isEqualTo(ActionStatus.SUCCESS);
    }

    private ActionAudit pendingExport() {
        return actionService.createPendingMcpAction(
                OWNER, CREDENTIAL_KEY, "LMS_MATERIAL_EXPORT", "LMS_MATERIAL_EXPORT",
                new SelectionPayload(
                        List.of(new LmsExportSelectionItem("content-1", 49506L, "웹프로그래밍", "week1.pdf")), 1024L));
    }
}
