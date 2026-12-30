package com.memento3d.orders.infrastructure.persistence.repository;

import com.memento3d.orders.domain.model.Order;
import com.memento3d.orders.domain.model.OrderStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface OrderRepository extends JpaRepository<Order, UUID> {

    List<Order> findByUserIdOrderByCreatedAtDesc(UUID userId);

    Optional<Order> findByIdAndUserId(UUID id, UUID userId);

    Optional<Order> findByOrderCode(String orderCode);

    /**
     * Ids of the oldest orders in the given statuses that were created before {@code cutoff} and are not paid
     * (payment status null or not in {@code paidStatuses}). Orders paid with {@code cash} (cash on delivery) are left
     * out: they stay unpaid until the courier collects the money. The caller re-checks every order under a row lock.
     */
    @Query("SELECT o.id FROM Order o WHERE o.status IN :statuses AND o.createdAt < :cutoff "
            + "AND (o.paymentStatus IS NULL OR o.paymentStatus NOT IN :paidStatuses) "
            + "AND (o.paymentMethod IS NULL OR o.paymentMethod <> :cash) ORDER BY o.createdAt ASC")
    List<UUID> findUnpaidOrderIdsCreatedBefore(@Param("statuses") java.util.Collection<OrderStatus> statuses,
                                               @Param("paidStatuses") java.util.Collection<com.memento3d.payment.domain.model.PaymentStatus> paidStatuses,
                                               @Param("cash") com.memento3d.payment.domain.model.PaymentMethod cash,
                                               @Param("cutoff") java.time.Instant cutoff,
                                               Pageable pageable);

    /** Loads the order with a row lock (SELECT ... FOR UPDATE) so concurrent payment attempts are serialized. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") UUID id);

    /** Next value of the order-code sequence (see V31 migration); guarantees a unique order-code suffix. */
    @Query(value = "SELECT nextval('public.order_code_seq')", nativeQuery = true)
    long nextOrderCodeSequence();

    Optional<Order> findByIdempotencyKey(String idempotencyKey);
    Optional<Order> findByUserIdAndIdempotencyKey(UUID userId,String idempotencyKey);

    @EntityGraph(attributePaths = {"items", "items.product"})
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findWithItemsById(@Param("id") UUID id);

    @EntityGraph(attributePaths = {"items", "items.product"})
    @Query("SELECT o FROM Order o WHERE o.id = :id AND o.userId = :userId")
    Optional<Order> findWithItemsByIdAndUserId(@Param("id") UUID id, @Param("userId") UUID userId);

    @EntityGraph(attributePaths = {"items", "items.product"})
    @Query("SELECT o FROM Order o WHERE o.orderCode = :orderCode")
    Optional<Order> findWithItemsByOrderCode(@Param("orderCode") String orderCode);

    Page<Order> findByUserId(UUID userId, Pageable pageable);

    Page<Order> findByUserIdAndStatus(UUID userId, OrderStatus status, Pageable pageable);

    @Query(
        value = """
            SELECT o FROM Order o WHERE
            (:userId IS NULL OR o.userId = :userId) AND
            (:status IS NULL OR o.status = :status) AND
            (CAST(:query AS string) IS NULL OR
             LOWER(o.orderCode) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%')) OR
             LOWER(o.recipientName) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%')) OR
             (o.phone IS NOT NULL AND LOWER(o.phone) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%'))))
            """,
        countQuery = """
            SELECT COUNT(o) FROM Order o WHERE
            (:userId IS NULL OR o.userId = :userId) AND
            (:status IS NULL OR o.status = :status) AND
            (CAST(:query AS string) IS NULL OR
             LOWER(o.orderCode) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%')) OR
             LOWER(o.recipientName) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%')) OR
             (o.phone IS NOT NULL AND LOWER(o.phone) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%'))))
            """
    )
    Page<Order> searchUserOrders(
            @Param("userId") UUID userId,
            @Param("query") String query,
            @Param("status") OrderStatus status,
            Pageable pageable
    );

    long countByStatus(OrderStatus status);
    long countByCreatedAtAfter(java.time.Instant after);
    long countByUserId(UUID userId);
    long countByUserIdAndStatus(UUID userId, OrderStatus status);

    @Query("SELECT COALESCE(SUM(o.totalPrice), 0) FROM Order o WHERE o.userId = :userId AND o.status != 'CANCELLED'")
    java.math.BigDecimal calculateTotalSpendingByUserId(@Param("userId") UUID userId);

    /**
     * The one definition of revenue, shared by every revenue figure: money that was collected and is not to be given back.
     * The manager page applies the same rule in dashboardApi.ts. A period is always measured on {@code paidAt}.
     */
    String IS_REVENUE = "o.paymentStatus IN ('PAID', 'SUCCESS') AND o.status NOT IN ('CANCELLED', 'REFUNDED')";

    @Query("SELECT COALESCE(SUM(o.totalPrice), 0) FROM Order o WHERE " + IS_REVENUE)
    java.math.BigDecimal calculateTotalRevenue();

    @Query("SELECT COALESCE(SUM(o.totalPrice), 0) FROM Order o WHERE " + IS_REVENUE + " AND o.paidAt >= :after")
    java.math.BigDecimal calculateRevenueAfter(@Param("after") java.time.Instant after);

    @Query("SELECT COALESCE(SUM(o.totalPrice), 0) FROM Order o WHERE " + IS_REVENUE + " AND o.paidAt BETWEEN :start AND :end")
    java.math.BigDecimal calculateRevenueBetween(@Param("start") java.time.Instant start, @Param("end") java.time.Instant end);

    @Query("SELECT o.status, COUNT(o) FROM Order o GROUP BY o.status")
    List<Object[]> countOrdersGroupedByStatus();

    @Query("SELECT o.status, COUNT(o) FROM Order o WHERE o.userId = :userId GROUP BY o.status")
    List<Object[]> countOrdersGroupedByStatusForUser(@Param("userId") UUID userId);

    @Query("SELECT o.paymentMethod, COUNT(o) FROM Order o WHERE o.paymentMethod IS NOT NULL GROUP BY o.paymentMethod")
    List<Object[]> countOrdersGroupedByPaymentMethod();

    /**
     * Rows of [paidAt, totalPrice], one per order paid since {@code since}. The caller groups them by day, because a day
     * must be a Vietnamese day whatever the time zone of the server or the database.
     */
    @Query("SELECT o.paidAt, o.totalPrice FROM Order o WHERE " + IS_REVENUE + " AND o.paidAt >= :since")
    List<Object[]> findRevenueSince(@Param("since") java.time.Instant since);

    /** One row of [total revenue, revenue since {@code today}, revenue since {@code monthStart}, number of orders in the total]. */
    @Query("SELECT COALESCE(SUM(o.totalPrice), 0), " +
           "COALESCE(SUM(CASE WHEN o.paidAt >= :today THEN o.totalPrice ELSE 0 END), 0), " +
           "COALESCE(SUM(CASE WHEN o.paidAt >= :monthStart THEN o.totalPrice ELSE 0 END), 0), " +
           "COUNT(o) FROM Order o WHERE " + IS_REVENUE)
    List<Object[]> calculateRevenueSummary(@Param("today") java.time.Instant today, @Param("monthStart") java.time.Instant monthStart);

    @Query("SELECT DISTINCT o.userId FROM Order o WHERE o.status IN :statuses")
    java.util.Set<UUID> findDistinctUserIdsByStatusIn(@Param("statuses") java.util.Collection<OrderStatus> statuses);

    @Query("SELECT o.fulfillmentType, COUNT(o) FROM Order o WHERE o.status IN :statuses GROUP BY o.fulfillmentType")
    List<Object[]> countFulfillmentTypesGroupedByStatusIn(@Param("statuses") java.util.Collection<OrderStatus> statuses);

    @Query("SELECT COUNT(o), COALESCE(SUM(o.totalPrice), 0) FROM Order o WHERE " + IS_REVENUE)
    List<Object[]> calculatePaidOrderCountAndRevenue();

    @Query(
        value = """
            SELECT o FROM Order o WHERE
            (:status IS NULL OR o.status = :status) AND
            (CAST(:query AS string) IS NULL OR LOWER(o.orderCode) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%'))
              OR LOWER(o.recipientName) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%'))
              OR LOWER(o.phone) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%')))
            """,
        countQuery = """
            SELECT COUNT(o) FROM Order o WHERE
            (:status IS NULL OR o.status = :status) AND
            (CAST(:query AS string) IS NULL OR LOWER(o.orderCode) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%'))
              OR LOWER(o.recipientName) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%'))
              OR LOWER(o.phone) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%')))
            """
    )
    Page<Order> searchManagerOrders(
            @Param("query") String query,
            @Param("status") OrderStatus status,
            Pageable pageable
    );

    @Query(
        value = """
            SELECT o FROM Order o WHERE
            (:status IS NULL OR o.status = :status) AND
            (:paymentStatus IS NULL OR o.paymentStatus = :paymentStatus) AND
            (:userId IS NULL OR o.userId = :userId) AND
            (CAST(:query AS string) IS NULL OR
             LOWER(o.orderCode) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%')) OR
             LOWER(o.recipientName) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%')) OR
             (o.phone IS NOT NULL AND LOWER(o.phone) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%'))))
            """,
        countQuery = """
            SELECT COUNT(o) FROM Order o WHERE
            (:status IS NULL OR o.status = :status) AND
            (:paymentStatus IS NULL OR o.paymentStatus = :paymentStatus) AND
            (:userId IS NULL OR o.userId = :userId) AND
            (CAST(:query AS string) IS NULL OR
             LOWER(o.orderCode) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%')) OR
             LOWER(o.recipientName) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%')) OR
             (o.phone IS NOT NULL AND LOWER(o.phone) LIKE LOWER(CONCAT('%', CAST(:query AS string), '%'))))
            """
    )
    Page<Order> searchAdminOrders(
            @Param("query") String query,
            @Param("status") OrderStatus status,
            @Param("paymentStatus") com.memento3d.payment.domain.model.PaymentStatus paymentStatus,
            @Param("userId") UUID userId,
            Pageable pageable
    );
}
