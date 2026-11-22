package com.memento3d.scans.application.service;

import com.memento3d.identity.domain.model.Role;
import com.memento3d.identity.domain.model.User;
import com.memento3d.quality.infrastructure.persistence.repository.QualityCheckRunRepository;
import com.memento3d.scans.application.service.impl.ScanServiceImpl;
import com.memento3d.scans.domain.model.Scan;
import com.memento3d.scans.domain.model.ScanStatus;
import com.memento3d.scans.infrastructure.persistence.repository.ScanRepository;
import com.memento3d.shared.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScanTriggerQualityRunTest {

    @Mock private ScanRepository scanRepository;
    @Mock private QualityCheckRunRepository qualityCheckRunRepository;
    @Mock private ScanAccessGuard scanAccessGuard;

    @InjectMocks private ScanServiceImpl scanService;

    @Test
    @DisplayName("triggerQualityRun: returns 501 and never fabricates or persists a QC run")
    void triggerQualityRunIsNotImplementedAndPersistsNothing() {
        UUID userId = UUID.randomUUID();
        Scan scan = Scan.builder().id(UUID.randomUUID())
                .user(User.builder().id(userId).role(Role.ROLE_USER).build())
                .status(ScanStatus.uploaded).fileCount(3).build();
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> scanService.triggerQualityRun(scan.getId(), userId, Role.ROLE_USER));

        assertEquals(HttpStatus.NOT_IMPLEMENTED, ex.getStatus());
        assertEquals("QUALITY_ENGINE_NOT_AVAILABLE", ex.getErrorCode());
        verifyNoInteractions(qualityCheckRunRepository);
        verify(scanAccessGuard).requireAccess(scan, userId, Role.ROLE_USER);
        assertEquals(ScanStatus.uploaded, scan.getStatus());
    }
}
