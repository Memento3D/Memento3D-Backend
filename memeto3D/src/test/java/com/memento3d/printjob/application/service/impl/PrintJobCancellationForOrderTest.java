package com.memento3d.printjob.application.service.impl;

import com.memento3d.inventory.domain.model.InventoryBalance;
import com.memento3d.inventory.domain.model.StockReservation;
import com.memento3d.inventory.infrastructure.persistence.repository.InventoryBalanceRepository;
import com.memento3d.inventory.infrastructure.persistence.repository.InventoryTransactionRepository;
import com.memento3d.inventory.infrastructure.persistence.repository.StockReservationRepository;
import com.memento3d.printjob.domain.model.PrintJob;
import com.memento3d.printjob.domain.model.PrintJobStatus;
import com.memento3d.printjob.infrastructure.persistence.repository.PrintJobRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PrintJobCancellationForOrderTest {

    @Mock private PrintJobRepository printJobRepository;
    @Mock private StockReservationRepository reservationRepository;
    @Mock private InventoryBalanceRepository balanceRepository;
    @Mock private InventoryTransactionRepository transactionRepository;

    @InjectMocks private PrintJobServiceImpl service;

    private PrintJob job(PrintJobStatus status) {
        return PrintJob.builder().id(UUID.randomUUID()).jobNumber("PJ-" + status).status(status).build();
    }

    @Test
    @DisplayName("unstarted jobs are cancelled; jobs already printing or finished are left alone")
    void cancelsOnlyUnstartedJobs() {
        UUID orderId = UUID.randomUUID();
        PrintJob created = job(PrintJobStatus.CREATED);
        PrintJob ready = job(PrintJobStatus.READY_FOR_PRINTING);
        PrintJob printing = job(PrintJobStatus.PRINTING);
        PrintJob completed = job(PrintJobStatus.COMPLETED);
        when(printJobRepository.findByOrderId(orderId)).thenReturn(List.of(created, ready, printing, completed));

        int cancelled = service.cancelUnstartedJobsForOrder(orderId, UUID.randomUUID());

        assertEquals(2, cancelled);
        assertEquals(PrintJobStatus.CANCELLED, created.getStatus());
        assertEquals(PrintJobStatus.CANCELLED, ready.getStatus());
        assertEquals(PrintJobStatus.PRINTING, printing.getStatus());
        assertEquals(PrintJobStatus.COMPLETED, completed.getStatus());
        verify(printJobRepository, never()).save(printing);
    }

    @Test
    @DisplayName("a RESERVED job gets its active stock reservation released before it is cancelled")
    void reservedJobReleasesStock() {
        UUID orderId = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        PrintJob reserved = job(PrintJobStatus.RESERVED);
        when(printJobRepository.findByOrderId(orderId)).thenReturn(List.of(reserved));
        when(printJobRepository.findById(reserved.getId())).thenReturn(Optional.of(reserved));
        when(reservationRepository.existsByPrintJobIdAndStatus(reserved.getId(), "ACTIVE")).thenReturn(true);
        StockReservation reservation = mock(StockReservation.class, RETURNS_DEEP_STUBS);
        when(reservation.getReservedGram()).thenReturn(new BigDecimal("50"));
        when(reservationRepository.findByPrintJobIdAndStatus(reserved.getId(), "ACTIVE")).thenReturn(Optional.of(reservation));
        InventoryBalance balance = InventoryBalance.builder().onHandGram(new BigDecimal("500")).reservedGram(new BigDecimal("50")).build();
        when(balanceRepository.findByWarehouseIdAndMaterialIdForUpdate(any(), any())).thenReturn(Optional.of(balance));

        int cancelled = service.cancelUnstartedJobsForOrder(orderId, actor);

        assertEquals(1, cancelled);
        assertEquals(PrintJobStatus.CANCELLED, reserved.getStatus());
        assertEquals(0, BigDecimal.ZERO.compareTo(balance.getReservedGram()), "reserved material is returned");
        verify(reservation).setStatus("RELEASED");
        verify(transactionRepository).save(any());
    }

    @Test
    @DisplayName("no jobs for the order -> nothing to cancel")
    void noJobs() {
        UUID orderId = UUID.randomUUID();
        when(printJobRepository.findByOrderId(orderId)).thenReturn(List.of());

        assertEquals(0, service.cancelUnstartedJobsForOrder(orderId, UUID.randomUUID()));
        verify(printJobRepository, never()).save(any());
        verify(reservationRepository, never()).existsByPrintJobIdAndStatus(any(), eq("ACTIVE"));
    }
}
