package com.playtomic.tests.wallet.core;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.UUID;

interface WalletRepository extends JpaRepository<Wallet, UUID> {

    /**
     * Adds to the balance in a single statement. The database serialises concurrent
     * updates of the same row, so no update is lost and no retry is needed.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Wallet w set w.balance = w.balance + :amount where w.id = :id")
    int credit(@Param("id") UUID id, @Param("amount") BigDecimal amount);

    /**
     * Takes from the balance only if there is enough. The check and the update are one statement,
     * so two purchases can never both spend the same money. Returns 0 when the funds are not enough.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Wallet w set w.balance = w.balance - :amount where w.id = :id and w.balance >= :amount")
    int debit(@Param("id") UUID id, @Param("amount") BigDecimal amount);
}
