package com.memento3d.scans.application.service;

import com.memento3d.identity.domain.model.Role;
import com.memento3d.identity.domain.model.User;
import com.memento3d.scans.api.response.ScanImageListResponse;
import com.memento3d.scans.application.service.impl.ScanServiceImpl;
import com.memento3d.scans.domain.model.Scan;
import com.memento3d.scans.infrastructure.persistence.repository.ScanImageRepository;
import com.memento3d.scans.infrastructure.persistence.repository.ScanRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScanImageListingTest {

    @Mock private ScanRepository scanRepository;
    @Mock private ScanImageRepository scanImageRepository;
    @Mock private ScanAccessGuard scanAccessGuard;

    @InjectMocks private ScanServiceImpl scanService;

    @Test
    @DisplayName("getScanImages: read-only listing must not take a row lock on the scan")
    void listingDoesNotLockScanRow() {
        UUID userId = UUID.randomUUID();
        Scan scan = Scan.builder().id(UUID.randomUUID()).user(User.builder().id(userId).build()).build();
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(scanImageRepository.findByScanIdAndDeletedAtIsNull(any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        ScanImageListResponse response = scanService.getScanImages(scan.getId(), userId, Role.ROLE_USER, 1, 20);

        assertEquals(0, response.getTotalCount());
        verify(scanRepository, never()).findByIdForUpdate(any());
    }
}
