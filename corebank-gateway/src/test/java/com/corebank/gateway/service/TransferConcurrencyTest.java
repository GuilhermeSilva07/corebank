package com.corebank.gateway.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.corebank.domain.command.TransferCommand;
import com.corebank.domain.entity.Account;
import com.corebank.domain.entity.Address;
import com.corebank.domain.entity.Transaction;
import com.corebank.domain.entity.TransactionChannel;
import com.corebank.domain.entity.TransactionStatus;
import com.corebank.domain.entity.TransactionType;
import com.corebank.domain.entity.User;
import com.corebank.domain.exception.InsufficientBalanceException;
import com.corebank.domain.repository.AccountRepository;
import com.corebank.domain.repository.TransactionRepository;
import com.corebank.domain.repository.UserRepository;
import com.corebank.domain.result.TransferResult;
import com.corebank.domain.service.TransferService;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;


@SpringBootTest
class TransferConcurrencyTest {

  private static final int CONCURRENT_REQUESTS = 10;

  @Autowired private TransferService transferService;
  @Autowired private UserRepository userRepository;
  @Autowired private AccountRepository accountRepository;
  @Autowired private TransactionRepository transactionRepository;

  @Test
  void concurrentTransfersExceedingBalance_toDistinctDestinations_neverOverdraws()
      throws Exception {
    Account origin = createAccount("100.00");
    List<Account> destinations = new ArrayList<>();
    for (int i = 0; i < CONCURRENT_REQUESTS; i++) {
      destinations.add(createAccount("0.00"));
    }

    AtomicInteger succeeded = new AtomicInteger();
    AtomicInteger insufficient = new AtomicInteger();
    List<UUID> completedTransferIds = new CopyOnWriteArrayList<>();
    List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

    List<Runnable> tasks = new ArrayList<>();
    for (Account destination : destinations) {
      tasks.add(
          () ->
              executeTransfer(
                  origin,
                  destination,
                  "30.00",
                  succeeded,
                  insufficient,
                  completedTransferIds,
                  unexpectedErrors));
    }

    runConcurrently(tasks);

    assertThat(unexpectedErrors).isEmpty();
    assertThat(succeeded.get()).isEqualTo(3);
    assertThat(insufficient.get()).isEqualTo(CONCURRENT_REQUESTS - 3);

    BigDecimal originBalance = balanceOf(origin);
    assertThat(originBalance).isGreaterThanOrEqualTo(BigDecimal.ZERO).isEqualByComparingTo("10.00");

    List<BigDecimal> destinationBalances = destinations.stream().map(this::balanceOf).toList();
    BigDecimal totalCredited =
        destinationBalances.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    assertThat(totalCredited).isEqualByComparingTo("90.00");
    assertThat(
            destinationBalances.stream()
                .filter(b -> b.compareTo(new BigDecimal("30.00")) == 0)
                .count())
        .isEqualTo(3);
    assertThat(destinationBalances.stream().filter(b -> b.compareTo(BigDecimal.ZERO) == 0).count())
        .isEqualTo(CONCURRENT_REQUESTS - 3);

    List<Transaction> originLegs = ledgerFor(origin);
    assertThat(originLegs).hasSize(3);
    assertThat(originLegs)
        .allSatisfy(
            leg -> {
              assertThat(leg.getType()).isEqualTo(TransactionType.DEBIT);
              assertThat(leg.getChannel()).isEqualTo(TransactionChannel.TRANSFER);
              assertThat(leg.getStatus()).isEqualTo(TransactionStatus.COMPLETED);
              assertThat(leg.getAmount()).isEqualByComparingTo("30.00");
            });
    assertThat(originLegs.stream().map(Transaction::getBalanceAfter).toList())
        .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
        .containsExactlyInAnyOrder(
            new BigDecimal("70.00"), new BigDecimal("40.00"), new BigDecimal("10.00"));

    Set<UUID> transferIds = Set.copyOf(completedTransferIds);
    List<Transaction> allTransferLegs =
        transactionRepository.findAll().stream()
            .filter(t -> transferIds.contains(t.getTransferId()))
            .toList();
    assertThat(allTransferLegs).hasSize(6);
  }

  @Test
  void concurrentTransfersDrainingExactBalance_toSharedDestination_leavesZeroWithNoLostUpdates()
      throws Exception {
    Account origin = createAccount("100.00");
    Account destination = createAccount("0.00");

    AtomicInteger succeeded = new AtomicInteger();
    AtomicInteger insufficient = new AtomicInteger();
    List<UUID> completedTransferIds = new CopyOnWriteArrayList<>();
    List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

    List<Runnable> tasks = new ArrayList<>();
    for (int i = 0; i < CONCURRENT_REQUESTS; i++) {
      tasks.add(
          () ->
              executeTransfer(
                  origin,
                  destination,
                  "20.00",
                  succeeded,
                  insufficient,
                  completedTransferIds,
                  unexpectedErrors));
    }

    runConcurrently(tasks);

    assertThat(unexpectedErrors).isEmpty();
    assertThat(succeeded.get()).isEqualTo(5);
    assertThat(insufficient.get()).isEqualTo(CONCURRENT_REQUESTS - 5);

    assertThat(balanceOf(origin)).isEqualByComparingTo("0.00");
    assertThat(balanceOf(destination)).isEqualByComparingTo("100.00");

    List<Transaction> originLegs = ledgerFor(origin);
    assertThat(originLegs).hasSize(5);
    assertThat(originLegs.stream().map(Transaction::getBalanceAfter).toList())
        .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
        .containsExactlyInAnyOrder(
            new BigDecimal("80.00"),
            new BigDecimal("60.00"),
            new BigDecimal("40.00"),
            new BigDecimal("20.00"),
            new BigDecimal("0.00"));

    List<Transaction> destinationLegs = ledgerFor(destination);
    assertThat(destinationLegs).hasSize(5);
    assertThat(destinationLegs.stream().map(Transaction::getBalanceAfter).toList())
        .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class)
        .containsExactlyInAnyOrder(
            new BigDecimal("20.00"),
            new BigDecimal("40.00"),
            new BigDecimal("60.00"),
            new BigDecimal("80.00"),
            new BigDecimal("100.00"));
  }

  @Test
  void concurrentBidirectionalTransfers_completeWithoutDeadlockAndConserveMoney() throws Exception {
    Account accountA = createAccount("100.00");
    Account accountB = createAccount("100.00");

    int transfersPerDirection = CONCURRENT_REQUESTS / 2;
    AtomicInteger succeeded = new AtomicInteger();
    AtomicInteger insufficient = new AtomicInteger();
    List<UUID> completedTransferIds = new CopyOnWriteArrayList<>();
    List<Throwable> unexpectedErrors = new CopyOnWriteArrayList<>();

    List<Runnable> tasks = new ArrayList<>();
    for (int i = 0; i < transfersPerDirection; i++) {
      tasks.add(
          () ->
              executeTransfer(
                  accountA,
                  accountB,
                  "10.00",
                  succeeded,
                  insufficient,
                  completedTransferIds,
                  unexpectedErrors));
      tasks.add(
          () ->
              executeTransfer(
                  accountB,
                  accountA,
                  "15.00",
                  succeeded,
                  insufficient,
                  completedTransferIds,
                  unexpectedErrors));
    }

    runConcurrently(tasks);

    assertThat(unexpectedErrors).isEmpty();
    assertThat(succeeded.get()).isEqualTo(CONCURRENT_REQUESTS);
    assertThat(insufficient.get()).isZero();

    BigDecimal finalA = balanceOf(accountA);
    BigDecimal finalB = balanceOf(accountB);
    assertThat(finalA).isEqualByComparingTo("125.00");
    assertThat(finalB).isEqualByComparingTo("75.00");
    assertThat(finalA.add(finalB)).isEqualByComparingTo("200.00");

    assertThat(ledgerFor(accountA)).hasSize(CONCURRENT_REQUESTS);
    assertThat(ledgerFor(accountB)).hasSize(CONCURRENT_REQUESTS);
  }

  private void executeTransfer(
      Account origin,
      Account destination,
      String amount,
      AtomicInteger succeeded,
      AtomicInteger insufficient,
      List<UUID> completedTransferIds,
      List<Throwable> unexpectedErrors) {
    try {
      TransferResult result =
          transferService.transfer(
              new TransferCommand(
                  origin.getUser().getId(),
                  origin.getId(),
                  destination.getId(),
                  new BigDecimal(amount)));
      completedTransferIds.add(result.transferId());
      succeeded.incrementAndGet();
    } catch (InsufficientBalanceException e) {
      insufficient.incrementAndGet();
    } catch (Throwable t) {
      unexpectedErrors.add(t);
    }
  }

  private void runConcurrently(List<Runnable> tasks) throws InterruptedException {
    ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
    CountDownLatch ready = new CountDownLatch(tasks.size());
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(tasks.size());

    try {
      for (Runnable task : tasks) {
        executor.submit(
            () -> {
              ready.countDown();
              try {
                start.await();
                task.run();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                done.countDown();
              }
            });
      }

      assertThat(ready.await(10, TimeUnit.SECONDS))
          .as("all worker threads reached the start barrier")
          .isTrue();
      start.countDown();
      assertThat(done.await(30, TimeUnit.SECONDS))
          .as("all concurrent transfers completed without deadlock or timeout")
          .isTrue();
    } finally {
      executor.shutdownNow();
    }
  }

  private BigDecimal balanceOf(Account account) {
    return accountRepository.findById(account.getId()).orElseThrow().getBalance();
  }

  private List<Transaction> ledgerFor(Account account) {
    return transactionRepository.findAll().stream()
        .filter(t -> t.getAccount().getId().equals(account.getId()))
        .collect(Collectors.toList());
  }

  private Account createAccount(String balance) {
    User user = new User();
    user.setFullName("Concurrency Test User");
    user.setCpf(UUID.randomUUID().toString().substring(0, 11));
    user.setEmail(UUID.randomUUID() + "@corebank.com");
    user.setPasswordHash("irrelevant-for-this-test");
    user.setBirthDate(LocalDate.of(1995, 5, 20));
    user.setAddress(new Address("Rua Teste", "100", null, "Centro", "Sao Paulo", "SP", "01000000"));
    user.setCreatedAt(Instant.now());
    user = userRepository.save(user);

    Account account = new Account();
    account.setAccountNumber(UUID.randomUUID().toString().substring(0, 12));
    account.setAgencyNumber("0001");
    account.setBalance(new BigDecimal(balance));
    account.setUser(user);
    account.setCreatedAt(Instant.now());
    return accountRepository.save(account);
  }
}
