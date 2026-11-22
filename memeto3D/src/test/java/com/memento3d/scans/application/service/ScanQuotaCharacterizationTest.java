package com.memento3d.scans.application.service;

import com.memento3d.assets.application.validator.FileSecurityValidator;
import com.memento3d.assets.infrastructure.storage.CloudinaryStorageService;
import com.memento3d.identity.domain.model.Role;
import com.memento3d.identity.domain.model.User;
import com.memento3d.identity.infrastructure.persistence.repository.UserRepository;
import com.memento3d.quality.infrastructure.persistence.repository.QualityCheckRunRepository;
import com.memento3d.scans.application.service.impl.ScanServiceImpl;
import com.memento3d.scans.domain.model.Scan;
import com.memento3d.scans.domain.model.ScanImage;
import com.memento3d.scans.domain.model.ScanStatus;
import com.memento3d.scans.domain.model.ScanVideo;
import com.memento3d.scans.infrastructure.persistence.repository.ScanImageRepository;
import com.memento3d.scans.infrastructure.persistence.repository.ScanRepository;
import com.memento3d.scans.infrastructure.persistence.repository.ScanVideoRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Characterization tests for the quota / counter bookkeeping of {@link ScanServiceImpl}.
 * They pin the behaviour that the code-smell refactor must preserve, and make the
 * intentionally-fixed behaviour explicit.
 */
@ExtendWith(MockitoExtension.class)
class ScanQuotaCharacterizationTest {

    @Mock private ScanRepository scanRepository;
    @Mock private UserRepository userRepository;
    @Mock private ScanImageRepository scanImageRepository;
    @Mock private ScanVideoRepository scanVideoRepository;
    @Mock private QualityCheckRunRepository qualityCheckRunRepository;
    @Mock private CloudinaryStorageService cloudinaryStorageService;
    @Mock private ScanStatusCacheService scanStatusCacheService;
    @Mock private ScanAccessGuard scanAccessGuard;
    @Mock private FileSecurityValidator fileSecurityValidator;
    @Mock private JdbcTemplate jdbcTemplate;
    @Mock private EntityManager entityManager;

    @InjectMocks private ScanServiceImpl scanService;

    private UUID ownerId;
    private UUID adminId;
    private User owner;
    private User admin;
    private Scan scan;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(scanService, "entityManager", entityManager);
        ownerId = UUID.randomUUID();
        adminId = UUID.randomUUID();
        owner = User.builder().id(ownerId).email("owner@example.com").role(Role.ROLE_USER)
                .storageUsedBytes(5_000L).storageQuotaBytes(1_000_000L).build();
        admin = User.builder().id(adminId).email("admin@example.com").role(Role.ROLE_ADMIN)
                .storageUsedBytes(7_000L).storageQuotaBytes(1_000_000L).build();
        scan = Scan.builder().id(UUID.randomUUID()).user(owner).name("scan")
                .status(ScanStatus.draft).fileCount(0).totalSizeBytes(0L).build();
    }

    // ---------------------------------------------------------------- addImageToScan

    @Test
    @DisplayName("addImageToScan: owner upload increases owner's storageUsed by the file size")
    void addImageByOwnerIncreasesOwnerQuota() throws Exception {
        stubSuccessfulUpload();
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(userRepository.findById(ownerId)).thenReturn(Optional.of(owner));
        MockMultipartFile file = new MockMultipartFile("file", "a.jpg", "image/jpeg", new byte[2_000]);

        scanService.addImageToScan(scan.getId(), file, null, ownerId, Role.ROLE_USER);

        assertEquals(7_000L, owner.getStorageUsedBytes());
        assertEquals(1, scan.getFileCount());
        assertEquals(2_000L, scan.getTotalSizeBytes());
        assertEquals(ScanStatus.uploaded, scan.getStatus());
    }

    @Test
    @DisplayName("addImageToScan: quota exceeded -> StorageQuotaExceededException, nothing uploaded")
    void addImageQuotaExceededDoesNotUpload() throws Exception {
        owner.setStorageUsedBytes(999_500L);
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(userRepository.findById(ownerId)).thenReturn(Optional.of(owner));
        MockMultipartFile file = new MockMultipartFile("file", "a.jpg", "image/jpeg", new byte[2_000]);

        org.junit.jupiter.api.Assertions.assertThrows(
                com.memento3d.assets.domain.exception.StorageQuotaExceededException.class,
                () -> scanService.addImageToScan(scan.getId(), file, null, ownerId, Role.ROLE_USER));

        verify(cloudinaryStorageService, never()).uploadImage(any(), any(), any(), any());
        assertEquals(999_500L, owner.getStorageUsedBytes());
    }

    // ------------------------------------------------------------ deleteImageFromScan

    @Test
    @DisplayName("deleteImageFromScan: owner delete releases owner's quota and counters")
    void deleteImageByOwnerReleasesOwnerQuota() {
        ScanImage image = imageOfSize(1_500L);
        scan.setFileCount(1);
        scan.setTotalSizeBytes(1_500L);
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(scanImageRepository.findById(image.getId())).thenReturn(Optional.of(image));
        when(userRepository.findById(ownerId)).thenReturn(Optional.of(owner));

        scanService.deleteImageFromScan(scan.getId(), image.getId(), ownerId, Role.ROLE_USER);

        assertEquals(3_500L, owner.getStorageUsedBytes());
        assertEquals(0, scan.getFileCount());
        assertEquals(0L, scan.getTotalSizeBytes());
    }

    @Test
    @Disabled("Known bug (smell #5): quota is released from the caller, not the owner. Enabled by the fix commit.")
    @DisplayName("deleteImageFromScan: admin deleting an owner's image releases the OWNER's quota, not the admin's")
    void deleteImageByAdminReleasesOwnerQuota() {
        ScanImage image = imageOfSize(1_500L);
        scan.setFileCount(1);
        scan.setTotalSizeBytes(1_500L);
        lenient().when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        lenient().when(scanImageRepository.findById(image.getId())).thenReturn(Optional.of(image));
        lenient().when(userRepository.findById(ownerId)).thenReturn(Optional.of(owner));
        lenient().when(userRepository.findById(adminId)).thenReturn(Optional.of(admin));

        scanService.deleteImageFromScan(scan.getId(), image.getId(), adminId, Role.ROLE_ADMIN);

        assertEquals(3_500L, owner.getStorageUsedBytes(), "owner's quota must be released");
        assertEquals(7_000L, admin.getStorageUsedBytes(), "admin's own quota must be untouched");
    }

    // -------------------------------------------------------------- deleteScanVideo

    @Test
    @Disabled("Known bug (smell #4): NPE on null storageUsedBytes. Enabled by the fix commit.")
    @DisplayName("deleteScanVideo: tolerates a user whose storageUsedBytes is null")
    void deleteVideoToleratesNullStorageUsed() {
        owner.setStorageUsedBytes(null);
        scan.setFileCount(1);
        scan.setTotalSizeBytes(4_000L);
        ScanVideo video = ScanVideo.builder().id(UUID.randomUUID()).scan(scan).fileSizeBytes(4_000L).build();
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(scanVideoRepository.findFirstByScanIdAndDeletedAtIsNullOrderByCreatedAtDesc(scan.getId()))
                .thenReturn(Optional.of(video));

        scanService.deleteScanVideo(scan.getId(), ownerId, Role.ROLE_USER);

        assertEquals(0L, owner.getStorageUsedBytes());
        assertNotNull(video.getDeletedAt());
    }

    // ------------------------------------------------------------------- helpers

    private ScanImage imageOfSize(long size) {
        return ScanImage.builder().id(UUID.randomUUID()).scan(scan).fileSizeBytes(size).build();
    }

    private void stubSuccessfulUpload() throws Exception {
        when(fileSecurityValidator.sanitizeFilename(anyString())).thenAnswer(i -> i.getArgument(0));
        when(scanImageRepository.findMaxSortOrderByScanId(eq(scan.getId()))).thenReturn(-1);
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), any(Object[].class))).thenReturn(false);
        when(cloudinaryStorageService.uploadImage(any(), any(), any(), any()))
                .thenReturn(Map.of("asset_id", "asset-1", "public_id", "public-1", "width", 100, "height", 100));
    }
}
