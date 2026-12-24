package com.quotaflow.billing.service;

import com.quotaflow.billing.entity.TenantWalletEntity;
import com.quotaflow.billing.entity.WalletTopupEntity;
import com.quotaflow.billing.repository.TenantWalletRepository;
import com.quotaflow.billing.repository.WalletTopupRepository;
import com.quotaflow.common.constant.QuotaFlowConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WalletServiceTest {

    @Mock
    private TenantWalletRepository walletRepository;
    @Mock
    private WalletTopupRepository topupRepository;
    @Mock
    private RedisQuotaEngine quotaEngine;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private RLock rLock;

    private WalletService walletService;

    @BeforeEach
    void setUp() {
        TransactionTemplate immediateTx = new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(mock(TransactionStatus.class));
            }
        };
        walletService = new WalletService(walletRepository, topupRepository, quotaEngine, redissonClient, immediateTx);
    }

    @Test
    void hydratesColdRedisBalanceFromMysqlUnderRedissonLock() throws Exception {
        TenantWalletEntity wallet = new TenantWalletEntity();
        wallet.setTenantId(1L);
        wallet.setBalanceMicroUsd(10_000_000L);

        when(quotaEngine.getBalanceOrNull(1L)).thenReturn(null, null);
        when(redissonClient.getLock(QuotaFlowConstants.REDIS_LOCK_BALANCE_PREFIX + "1")).thenReturn(rLock);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(walletRepository.findById(1L)).thenReturn(Optional.of(wallet));

        long hydrated = walletService.ensureBalanceHydrated(1L);

        assertEquals(10_000_000L, hydrated);
        verify(quotaEngine).setBalanceIfAbsent(1L, 10_000_000L);
        verify(rLock).unlock();
    }

    @Test
    void idempotentTopUpSkipsDuplicateTopupRefUnderLock() throws Exception {
        TenantWalletEntity wallet = new TenantWalletEntity();
        wallet.setTenantId(1L);
        wallet.setBalanceMicroUsd(15_000_000L);
        wallet.setTotalTopupMicroUsd(15_000_000L);

        WalletTopupEntity existing = new WalletTopupEntity();
        existing.setTenantId(1L);
        existing.setTopupRef("dup-ref-1");

        when(redissonClient.getLock(QuotaFlowConstants.REDIS_LOCK_BALANCE_PREFIX + "1")).thenReturn(rLock);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(topupRepository.findByTopupRef("dup-ref-1")).thenReturn(Optional.of(existing));
        when(walletRepository.findById(1L)).thenReturn(Optional.of(wallet));
        when(quotaEngine.getBalanceOrNull(1L)).thenReturn(15_000_000L);

        WalletService.WalletSnapshot snap = walletService.topUp(1L, 5_000_000L, "dup-ref-1", "duplicate");

        assertEquals(15_000_000L, snap.redisBalanceMicroUsd());
        verify(quotaEngine, never()).incrementBalance(any(), any(Long.class));
        verify(topupRepository, never()).save(any());
        verify(rLock).unlock();
    }

    @Test
    void topUpRejectsCrossTenantTopupRefCollisionWith409() throws Exception {
        WalletTopupEntity otherTenantTopup = new WalletTopupEntity();
        otherTenantTopup.setTenantId(99L);
        otherTenantTopup.setTopupRef("shared-ref-1");

        when(redissonClient.getLock(QuotaFlowConstants.REDIS_LOCK_BALANCE_PREFIX + "1")).thenReturn(rLock);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(topupRepository.findByTopupRef("shared-ref-1")).thenReturn(Optional.of(otherTenantTopup));

        com.quotaflow.common.api.QuotaFlowException ex = org.junit.jupiter.api.Assertions.assertThrows(
                com.quotaflow.common.api.QuotaFlowException.class,
                () -> walletService.topUp(1L, 5_000_000L, "shared-ref-1", "collision")
        );
        assertEquals(com.quotaflow.common.api.ErrorCode.DUPLICATE_REQUEST, ex.errorCode());
        verify(rLock).unlock();
    }

    @Test
    void topUpIncrementsRedisAndPersistsWalletAndTopupRecord() throws Exception {
        TenantWalletEntity wallet = new TenantWalletEntity();
        wallet.setTenantId(1L);
        wallet.setBalanceMicroUsd(10_000_000L);
        wallet.setTotalTopupMicroUsd(10_000_000L);

        when(redissonClient.getLock(QuotaFlowConstants.REDIS_LOCK_BALANCE_PREFIX + "1")).thenReturn(rLock);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(topupRepository.findByTopupRef("topup-ref-new")).thenReturn(Optional.empty());
        when(walletRepository.findById(1L)).thenReturn(Optional.of(wallet));
        when(quotaEngine.getBalanceOrNull(1L)).thenReturn(10_000_000L);
        when(quotaEngine.incrementBalance(1L, 5_000_000L)).thenReturn(15_000_000L);

        WalletService.WalletSnapshot snap = walletService.topUp(1L, 5_000_000L, "topup-ref-new", "add $5");

        assertEquals(15_000_000L, snap.redisBalanceMicroUsd());
        assertEquals(15_000_000L, snap.totalTopupMicroUsd());
        verify(walletRepository).save(wallet);
        verify(topupRepository).save(any(WalletTopupEntity.class));
        verify(rLock).unlock();
    }

    @Test
    void coldHydrationSubtractsInFlightReservedHoldsToPreventDoubleCredit() throws Exception {
        TenantWalletEntity wallet = new TenantWalletEntity();
        wallet.setTenantId(1L);
        wallet.setBalanceMicroUsd(10_000_000L);
        wallet.setTotalTopupMicroUsd(10_000_000L);

        when(quotaEngine.getBalanceOrNull(1L)).thenReturn(null, (Long) null);
        when(redissonClient.getLock(QuotaFlowConstants.REDIS_LOCK_BALANCE_PREFIX + "1")).thenReturn(rLock);
        when(rLock.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
        when(walletRepository.findById(1L)).thenReturn(Optional.of(wallet));
        when(quotaEngine.sumActiveReservedMicroUsd(1L)).thenReturn(1_000_000L);

        long hydrated = walletService.ensureBalanceHydrated(1L);

        assertEquals(9_000_000L, hydrated);
        verify(quotaEngine).setBalanceIfAbsent(1L, 9_000_000L);
        verify(rLock).unlock();
    }

    @Test
    void syncAllDriftedWalletsSyncsIdleTenantAndSkipsActiveReservations() throws Exception {
        TenantWalletEntity idleWallet = new TenantWalletEntity();
        idleWallet.setTenantId(1L);
        idleWallet.setBalanceMicroUsd(850_000L);
        idleWallet.setTotalTopupMicroUsd(1_000_000L);

        TenantWalletEntity activeWallet = new TenantWalletEntity();
        activeWallet.setTenantId(2L);
        activeWallet.setBalanceMicroUsd(500_000L);
        activeWallet.setTotalTopupMicroUsd(1_000_000L);

        when(walletRepository.findAll()).thenReturn(List.of(idleWallet, activeWallet));
        when(quotaEngine.getBalancesBatch(List.of(1L, 2L))).thenReturn(List.of(810_000L, 420_000L));

        RLock lock1 = mock(RLock.class);
        RLock lock2 = mock(RLock.class);
        when(redissonClient.getLock(QuotaFlowConstants.REDIS_LOCK_BALANCE_PREFIX + "1")).thenReturn(lock1);
        when(lock1.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(lock1.isHeldByCurrentThread()).thenReturn(true);
        when(redissonClient.getLock(QuotaFlowConstants.REDIS_LOCK_BALANCE_PREFIX + "2")).thenReturn(lock2);
        when(lock2.tryLock(5, TimeUnit.SECONDS)).thenReturn(true);
        when(lock2.isHeldByCurrentThread()).thenReturn(true);

        when(walletRepository.findById(1L)).thenReturn(Optional.of(idleWallet));
        when(quotaEngine.getBalanceOrNull(1L)).thenReturn(810_000L);
        when(quotaEngine.countActiveReservations(1L)).thenReturn(0L);

        when(walletRepository.findById(2L)).thenReturn(Optional.of(activeWallet));
        when(quotaEngine.getBalanceOrNull(2L)).thenReturn(420_000L);
        when(quotaEngine.countActiveReservations(2L)).thenReturn(1L);

        int synced = walletService.syncAllDriftedWallets();

        assertEquals(1, synced);
        assertEquals(810_000L, idleWallet.getBalanceMicroUsd());
        assertEquals(500_000L, activeWallet.getBalanceMicroUsd());
        verify(walletRepository).save(idleWallet);
        verify(walletRepository, never()).save(activeWallet);
        verify(lock1).unlock();
        verify(lock2).unlock();
    }
}
