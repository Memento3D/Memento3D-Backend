package com.memento3d.payment.infrastructure.persistence.repository;

import com.memento3d.payment.domain.model.PaymentStatus;
import com.memento3d.payment.domain.model.PaymentTransaction;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, UUID>, JpaSpecificationExecutor<PaymentTransaction> {
    Optional<PaymentTransaction> findByMerchantTransactionId(String merchantTransactionId);

    /**
     * Loads the transaction with a row lock (SELECT ... FOR UPDATE) held until the caller's transaction ends. Gateway
     * callbacks use this so identical notifications arriving together are processed one after another: the later ones
     * see the status written by the first and are acknowledged as duplicates.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM PaymentTransaction t WHERE t.merchantTransactionId = :txnRef")
    Optional<PaymentTransaction> findByMerchantTransactionIdForUpdate(@Param("txnRef") String txnRef);

    Optional<PaymentTransaction> findByRequestId(String requestId);
    Optional<PaymentTransaction> findByIdAndUserId(UUID id, UUID userId);
    List<PaymentTransaction> findByOrderIdOrderByCreatedAtDesc(UUID orderId);
    List<PaymentTransaction> findByUserIdOrderByCreatedAtDesc(UUID userId);
    boolean existsByOrderIdAndStatusIn(UUID orderId, Collection<PaymentStatus> statuses);
    List<PaymentTransaction> findByOrderIdAndStatus(UUID orderId, PaymentStatus status);

    long countByStatus(PaymentStatus status);
    long countByUserId(UUID userId);

    @org.springframework.data.jpa.repository.Query(
        value = """
            SELECT pt FROM PaymentTransaction pt WHERE
            (:status IS NULL OR pt.status = :status) AND
            (:paymentMethod IS NULL OR pt.paymentMethod = :paymentMethod)
            """,
        countQuery = """
            SELECT COUNT(pt) FROM PaymentTransaction pt WHERE
            (:status IS NULL OR pt.status = :status) AND
            (:paymentMethod IS NULL OR pt.paymentMethod = :paymentMethod)
            """
    )
    org.springframework.data.domain.Page<PaymentTransaction> findAllWithFilters(
            @org.springframework.data.repository.query.Param("status") PaymentStatus status,
            @org.springframework.data.repository.query.Param("paymentMethod") com.memento3d.payment.domain.model.PaymentMethod paymentMethod,
            org.springframework.data.domain.Pageable pageable
    );
}
