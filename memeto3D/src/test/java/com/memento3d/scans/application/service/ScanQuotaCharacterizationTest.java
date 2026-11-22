package com.memento3d.scans.application.service;

import com.memento3d.assets.application.validator.FileSecurityValidator;
import com.memento3d.assets.domain.exception.StorageQuotaExceededException;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for the quota / storage bookkeeping of {@link ScanServiceImpl}: quota is accounted against the scan owner,
 * reserved atomically, and Cloudinary assets are neither orphaned on failure nor destroyed before commit.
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
    private UUID actorId;
    private User owner;
    private Scan scan;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(scanService, "entityManager", entityManager);
        ownerId = UUID.randomUUID();
        actorId = UUID.randomUUID();
        owner = User.builder().id(ownerId).email("owner@example.com").role(Role.ROLE_USER)
                .storageUsedBytes(5_000L).storageQuotaBytes(1_000_000L).build();
        scan = Scan.builder().id(UUID.randomUUID()).user(owner).name("scan")
                .status(ScanStatus.draft).fileCount(0).totalSizeBytes(0L).build();
    }

    @AfterEach
    void clearTransactionSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    // ---------------------------------------------------------------- addImageToScan

    @Test
    @DisplayName("addImageToScan: reserves the file size on the scan OWNER's quota atomically and updates counters")
    void addImageReservesOwnerQuota() throws Exception {
        stubSuccessfulUpload();
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(userRepository.tryReserveStorage(ownerId, 2_000L)).thenReturn(1);

        scanService.addImageToScan(scan.getId(), jpeg(2_000), null, ownerId, Role.ROLE_USER);

        verify(userRepository).tryReserveStorage(ownerId, 2_000L);
        verify(entityManager).persist(any(ScanImage.class));
        assertEquals(1, scan.getFileCount());
        assertEquals(2_000L, scan.getTotalSizeBytes());
        assertEquals(ScanStatus.uploaded, scan.getStatus());
        verify(cloudinaryStorageService, never()).deleteAsset(anyString(), anyString());
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"ROLE_ADMIN", "ROLE_OPERATOR"})
    @DisplayName("addImageToScan: staff uploading to someone else's scan charges the owner, not the caller")
    void addImageByStaffChargesOwner(Role staffRole) throws Exception {
        stubSuccessfulUpload();
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(userRepository.tryReserveStorage(ownerId, 2_000L)).thenReturn(1);

        scanService.addImageToScan(scan.getId(), jpeg(2_000), null, actorId, staffRole);

        verify(userRepository).tryReserveStorage(ownerId, 2_000L);
        verify(userRepository, never()).tryReserveStorage(eq(actorId), anyLong());
    }

    @Test
    @DisplayName("addImageToScan: quota already exceeded -> rejected before anything is uploaded")
    void addImageQuotaExceededDoesNotUpload() throws Exception {
        owner.setStorageUsedBytes(999_500L);
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));

        assertThrows(StorageQuotaExceededException.class,
                () -> scanService.addImageToScan(scan.getId(), jpeg(2_000), null, ownerId, Role.ROLE_USER));

        verify(cloudinaryStorageService, never()).uploadImage(any(), any(), any(), any());
        verify(userRepository, never()).tryReserveStorage(any(), anyLong());
    }

    @Test
    @DisplayName("addImageToScan: lost the atomic reservation race -> quota error and the uploaded asset is removed")
    void addImageLosingReservationRaceRemovesUploadedAsset() throws Exception {
        stubSuccessfulUpload();
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(userRepository.tryReserveStorage(ownerId, 2_000L)).thenReturn(0);

        assertThrows(StorageQuotaExceededException.class,
                () -> scanService.addImageToScan(scan.getId(), jpeg(2_000), null, ownerId, Role.ROLE_USER));

        verify(cloudinaryStorageService).deleteAsset("public-1", "image");
        verify(entityManager, never()).persist(any());
        assertEquals(0, scan.getFileCount());
    }

    @Test
    @DisplayName("addImageToScan: failure after the upload (DB flush error) removes the orphaned Cloudinary asset")
    void addImageDatabaseFailureRemovesUploadedAsset() throws Exception {
        stubSuccessfulUpload();
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(userRepository.tryReserveStorage(ownerId, 2_000L)).thenReturn(1);
        doThrow(new IllegalStateException("flush failed")).when(entityManager).flush();

        assertThrows(IllegalStateException.class,
                () -> scanService.addImageToScan(scan.getId(), jpeg(2_000), null, ownerId, Role.ROLE_USER));

        verify(cloudinaryStorageService).deleteAsset("public-1", "image");
    }

    // ------------------------------------------------------------ deleteImageFromScan

    @Test
    @DisplayName("deleteImageFromScan: releases the owner's quota and counters")
    void deleteImageByOwnerReleasesOwnerQuota() {
        ScanImage image = imageOfSize(1_500L);
        scan.setFileCount(1);
        scan.setTotalSizeBytes(1_500L);
        stubImageLookup(image);

        scanService.deleteImageFromScan(scan.getId(), image.getId(), ownerId, Role.ROLE_USER);

        verify(userRepository).releaseStorage(ownerId, 1_500L);
        assertEquals(0, scan.getFileCount());
        assertEquals(0L, scan.getTotalSizeBytes());
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"ROLE_ADMIN", "ROLE_OPERATOR"})
    @DisplayName("deleteImageFromScan: staff deleting an owner's image releases the OWNER's quota, not their own")
    void deleteImageByStaffReleasesOwnerQuota(Role staffRole) {
        ScanImage image = imageOfSize(1_500L);
        scan.setFileCount(1);
        scan.setTotalSizeBytes(1_500L);
        stubImageLookup(image);

        scanService.deleteImageFromScan(scan.getId(), image.getId(), actorId, staffRole);

        verify(userRepository).releaseStorage(ownerId, 1_500L);
        verify(userRepository, never()).releaseStorage(eq(actorId), anyLong());
    }

    @Test
    @DisplayName("deleteImageFromScan: Cloudinary asset is destroyed only after the transaction commits")
    void deleteImageDestroysAssetAfterCommit() throws Exception {
        ScanImage image = imageOfSize(1_500L);
        scan.setFileCount(1);
        scan.setTotalSizeBytes(1_500L);
        stubImageLookup(image);
        TransactionSynchronizationManager.initSynchronization();

        scanService.deleteImageFromScan(scan.getId(), image.getId(), ownerId, Role.ROLE_USER);

        verify(cloudinaryStorageService, never()).deleteAsset(anyString(), anyString());
        List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
        assertEquals(1, synchronizations.size());
        synchronizations.get(0).afterCommit();
        verify(cloudinaryStorageService).deleteAsset("public-" + image.getId(), "image");
    }

    @Test
    @DisplayName("deleteImageFromScan: a rolled-back transaction never destroys the Cloudinary asset")
    void deleteImageRollbackKeepsAsset() throws Exception {
        ScanImage image = imageOfSize(1_500L);
        scan.setFileCount(1);
        scan.setTotalSizeBytes(1_500L);
        stubImageLookup(image);
        TransactionSynchronizationManager.initSynchronization();

        scanService.deleteImageFromScan(scan.getId(), image.getId(), ownerId, Role.ROLE_USER);
        // transaction rolls back: afterCommit is never invoked

        verify(cloudinaryStorageService, never()).deleteAsset(anyString(), anyString());
    }

    // -------------------------------------------------------------- deleteScanVideo

    @Test
    @DisplayName("deleteScanVideo: tolerates a user whose storageUsedBytes is null and releases the owner's quota")
    void deleteVideoToleratesNullStorageUsed() {
        owner.setStorageUsedBytes(null);
        scan.setFileCount(1);
        scan.setTotalSizeBytes(4_000L);
        ScanVideo video = ScanVideo.builder().id(UUID.randomUUID()).scan(scan).fileSizeBytes(4_000L).build();
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(scanVideoRepository.findFirstByScanIdAndDeletedAtIsNullOrderByCreatedAtDesc(scan.getId()))
                .thenReturn(Optional.of(video));

        scanService.deleteScanVideo(scan.getId(), ownerId, Role.ROLE_USER);

        verify(userRepository).releaseStorage(ownerId, 4_000L);
        assertNotNull(video.getDeletedAt());
    }

    // ------------------------------------------------------------------- helpers

    private MockMultipartFile jpeg(int size) {
        return new MockMultipartFile("file", "a.jpg", "image/jpeg", new byte[size]);
    }

    private ScanImage imageOfSize(long size) {
        UUID id = UUID.randomUUID();
        return ScanImage.builder().id(id).scan(scan).fileSizeBytes(size).cloudinaryPublicId("public-" + id).build();
    }

    private void stubImageLookup(ScanImage image) {
        when(scanRepository.findByIdAndDeletedAtIsNull(scan.getId())).thenReturn(Optional.of(scan));
        when(scanImageRepository.findById(image.getId())).thenReturn(Optional.of(image));
    }

    private void stubSuccessfulUpload() throws Exception {
        when(fileSecurityValidator.sanitizeFilename(anyString())).thenAnswer(i -> i.getArgument(0));
        when(scanImageRepository.findMaxSortOrderByScanId(eq(scan.getId()))).thenReturn(-1);
        when(jdbcTemplate.queryForObject(anyString(), eq(Boolean.class), any(Object[].class))).thenReturn(false);
        when(cloudinaryStorageService.uploadImage(any(), any(), any(), any()))
                .thenReturn(Map.of("asset_id", "asset-1", "public_id", "public-1", "width", 100, "height", 100));
    }
}
