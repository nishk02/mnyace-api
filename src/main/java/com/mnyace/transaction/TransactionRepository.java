package com.mnyace.transaction;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Repository
public interface TransactionRepository extends JpaRepository<Transaction, String>,
        JpaSpecificationExecutor<Transaction> {
    Page<Transaction> findByUserIdOrderByDateDescCreatedAtDesc(String userId, Pageable pageable);

    Page<Transaction> findByUserIdAndCalendarYearAndCalendarMonthOrderByDateDescCreatedAtDesc(
            String userId, int calendarYear, int calendarMonth, Pageable pageable);

    Page<Transaction> findByUserIdAndFinancialYearAndMonthOrderByDateDescCreatedAtDesc(
            String userId, String financialYear, int month, Pageable pageable);

    Optional<Transaction> findByIdAndUserId(String id, String userId);

    /**
     * True when the user has entered a transaction on the account, as source or transfer destination. The
     * system's own SETTLEMENT rows (opening balance, balance edits) are not the user's history.
     */
    @Query("SELECT COUNT(t) > 0 FROM Transaction t WHERE t.type <> com.mnyace.transaction.TransactionType.SETTLEMENT "
            + "AND (t.account.id = :accountId OR t.toAccount.id = :accountId)")
    boolean hasUserEntriesOn(@Param("accountId") String accountId);

    /** The user's accounts that have user-entered transactions (same rule as {@link #hasUserEntriesOn}). */
    @Query("SELECT DISTINCT t.account.id FROM Transaction t WHERE t.user.id = :userId "
            + "AND t.type <> com.mnyace.transaction.TransactionType.SETTLEMENT "
            + "UNION SELECT DISTINCT t.toAccount.id FROM Transaction t WHERE t.user.id = :userId "
            + "AND t.toAccount IS NOT NULL AND t.type <> com.mnyace.transaction.TransactionType.SETTLEMENT")
    java.util.Set<String> accountIdsWithUserEntries(@Param("userId") String userId);

    Optional<Transaction> findByUserIdAndImportRef(String userId, String importRef);
    /** Account deletion: one statement, not one per row. Native, so it needs no entity loading. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "DELETE FROM transactions WHERE user_id = :userId", nativeQuery = true)
    int deleteAllByUser(@Param("userId") String userId);

    List<Transaction> findByUserIdAndAccountIdOrderByDateDescCreatedAtDesc(
            String userId, String accountId);

    List<Transaction> findTop5ByUserIdOrderByDateDescCreatedAtDesc(String userId);

    boolean existsByUserIdAndCalendarYearAndCalendarMonth(
            String userId, int calendarYear, int calendarMonth);

    boolean existsByUserIdAndFinancialYearAndMonth(
            String userId, String financialYear, int month);

    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM Transaction t " +
            "WHERE t.user.id = :userId " +
            "AND t.type IN :types " +
            "AND t.calendarYear = :year " +
            "AND t.calendarMonth = :month")
    BigDecimal sumByUserIdAndTypesAndMonth(
            @Param("userId") String userId,
            @Param("types") List<TransactionType> types,
            @Param("year") int year,
            @Param("month") int month);

    // TransactionRepository.java
    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM Transaction t " +
            "WHERE t.user.id = :userId " +
            "AND t.type IN :types " +
            "AND t.category.id = :categoryId " +
            "AND t.calendarYear = :year " +
            "AND t.calendarMonth = :month")
    BigDecimal sumByUserIdAndTypesAndCategoryAndMonth(
            @Param("userId") String userId,
            @Param("types") List<TransactionType> types,
            @Param("categoryId") String categoryId,
            @Param("year") int year,
            @Param("month") int month);

    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM Transaction t " +
            "WHERE t.user.id = :userId " +
            "AND t.type IN :types " +
            "AND t.date >= :from " +
            "AND t.date <= :to")
    BigDecimal sumByUserIdAndTypesAndDateRange(
            @Param("userId") String userId,
            @Param("types") List<TransactionType> types,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to);

    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM Transaction t " +
            "WHERE t.user.id = :userId " +
            "AND t.type = 'TRANSFER' " +
            "AND t.toGoalId IS NOT NULL " +
            "AND t.date >= :from " +
            "AND t.date <= :to")
    BigDecimal sumTransferToGoalByDateRange(
            @Param("userId") String userId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to);

    @Query("SELECT COALESCE(SUM(t.amount), 0) FROM Transaction t " +
            "WHERE t.user.id = :userId " +
            "AND t.type = 'TRANSFER' " +
            "AND t.toGoalId IS NOT NULL " +
            "AND t.calendarYear = :year " +
            "AND t.calendarMonth = :month " +
            "AND NOT EXISTS (SELECT 1 FROM Goal g WHERE g.id = t.toGoalId " +
            "AND (g.status = 'COMPLETED' OR g.startDate > :today))")
    BigDecimal sumTransferToGoalByCalendarMonth(
            @Param("userId") String userId,
            @Param("year") int year,
            @Param("month") int month,
            @Param("today") LocalDate today);

    @Query("SELECT DISTINCT t.calendarYear, t.calendarMonth FROM Transaction t " +
            "WHERE t.user.id = :userId ORDER BY t.calendarYear DESC, t.calendarMonth DESC")
    List<Object[]> findDistinctCalendarPeriods(@Param("userId") String userId);

    @Query("SELECT MIN(t.date) FROM Transaction t WHERE t.user.id = :userId")
    LocalDate findEarliestDate(@Param("userId") String userId);

    @Query("SELECT COALESCE(SUM(t.goalCreditApplied), 0) FROM Transaction t " +
            "WHERE t.toGoalId = :goalId " +
            "AND t.type = 'TRANSFER' " +
            "AND t.calendarYear = :year " +
            "AND t.calendarMonth = :month")
    BigDecimal sumGoalCreditByGoalIdAndCalendarMonth(
            @Param("goalId") String goalId,
            @Param("year") int year,
            @Param("month") int month);
}
