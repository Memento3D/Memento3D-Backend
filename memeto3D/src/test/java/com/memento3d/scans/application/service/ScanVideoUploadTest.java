package com.memento3d.scans.application.service;

import com.memento3d.identity.domain.model.Role;
import com.memento3d.identity.domain.model.User;
import com.memento3d.identity.infrastructure.persistence.repository.UserRepository;
import com.memento3d.scans.application.service.impl.ScanServiceImpl;
import com.memento3d.scans.domain.model.InputMode;
import com.memento3d.scans.domain.model.Scan;
import com.memento3d.scans.domain.model.ScanStatus;
import com.memento3d.scans.infrastructure.persistence.repository.ScanRepository;
import com.memento3d.scans.infrastructure.persistence.repository.ScanVideoRepository;
import com.memento3d.shared.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ScanVideoUploadTest {

    @Mock private ScanRepository scanRepository;
    @Mock private UserRepository userRepository;
    @Mock private ScanVideoRepository scanVideoRepository;
    @Mock private ScanAccessGuard scanAccessGuard;

    @InjectMocks private ScanServiceImpl scanService;

    private UUID userId;
    private User owner;
    private Scan scan;

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        owner = User.builder().id(userId).role(Role.ROLE_USER).storageUsedBytes(100L).storageQuotaBytes(1_000_000L).build();
        scan = Scan.builder().id(UUID.randomUUID()).user(owner).inputMode(InputMode.video)
                .status(ScanStatus.draft).fileCount(0).totalSizeBytes(0L).build();
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
    }

    @Test
    @DisplayName("addVideoToScan: valid video -> 501, nothing persisted, quota and counters untouched")
    void validVideoIsRejectedWithoutSideEffects() {
        MockMultipartFile video = new MockMultipartFile("file", "clip.mp4", "video/mp4", new byte[1024]);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> scanService.addVideoToScan(scan.getId(), video, userId, Role.ROLE_USER));

        assertEquals(HttpStatus.NOT_IMPLEMENTED, ex.getStatus());
        assertEquals("VIDEO_STORAGE_NOT_AVAILABLE", ex.getErrorCode());
        verifyNoInteractions(scanVideoRepository, userRepository);
        assertEquals(100L, owner.getStorageUsedBytes());
        assertEquals(0, scan.getFileCount());
        assertEquals(0L, scan.getTotalSizeBytes());
        assertEquals(ScanStatus.draft, scan.getStatus());
    }

    @Test
    @DisplayName("addVideoToScan: unsupported extension is still rejected as invalid format before the 501")
    void unsupportedFormatStillRejected() {
        MockMultipartFile bad = new MockMultipartFile("file", "clip.exe", "application/octet-stream", new byte[10]);

        assertThrows(com.memento3d.assets.domain.exception.InvalidFileFormatException.class,
                () -> scanService.addVideoToScan(scan.getId(), bad, userId, Role.ROLE_USER));
    }
}
