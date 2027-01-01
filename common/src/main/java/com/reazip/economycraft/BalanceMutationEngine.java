package com.reazip.economycraft;

import com.reazip.economycraft.api.v1.BalanceChangeEvent;
import com.reazip.economycraft.api.v1.BalanceMutationResult;
import com.reazip.economycraft.api.v1.BalanceMutationStatus;
import com.reazip.economycraft.api.v1.BalanceMutationType;
import com.reazip.economycraft.api.v1.MutationSource;
import com.reazip.economycraft.api.v1.PaymentResult;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

final class BalanceMutationEngine {
    record Credit(long amount, MutationSource source, String detail) {}

    private final Map<UUID, Long> balances;
    private final LongSupplier startingBalance;
    private final Runnable onInitialized;
    private final Runnable onMutationCommitted;
    private final BalanceEventDispatcher events;
    private final BiConsumer<PaymentResult, Long> onTransfer;
    private final Consumer<Runnable> afterCommit;

    BalanceMutationEngine(
            Map<UUID, Long> balances,
            LongSupplier startingBalance,
            Runnable onInitialized,
            Runnable onMutationCommitted,
            BalanceEventDispatcher events,
            BiConsumer<PaymentResult, Long> onTransfer,
            Consumer<Runnable> afterCommit
    ) {
        this.balances = balances;
        this.startingBalance = startingBalance;
        this.onInitialized = onInitialized;
        this.onMutationCommitted = onMutationCommitted;
        this.events = events;
        this.onTransfer = onTransfer;
        this.afterCommit = afterCommit;
    }

    long getBalance(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        Long existing = balances.get(playerId);
        if (existing != null) return existing;

        long initialized = configuredStartingBalance();
        balances.put(playerId, initialized);
        onInitialized.run();
        return initialized;
    }

    long peekBalance(UUID playerId) {
        return state(Objects.requireNonNull(playerId, "playerId")).balance();
    }

    BalanceMutationResult add(UUID playerId, long amount, MutationSource source, String detail, String item) {
        return add(playerId, amount, source, detail, null, item, 0, null);
    }

    BalanceMutationResult add(UUID playerId, long amount, MutationSource source, String detail,
                              @Nullable UUID counterparty, @Nullable String item, int quantity, @Nullable String marketKey) {
        Objects.requireNonNull(playerId, "playerId");
        BalanceState state = state(playerId);
        if (amount <= 0) return result(BalanceMutationStatus.INVALID_AMOUNT, BalanceMutationType.ADD,
                playerId, amount, state.balance(), state.balance(), source);
        if (amount > EconomyManager.maxBalance() - state.balance()) {
            return result(BalanceMutationStatus.MAX_BALANCE_EXCEEDED, BalanceMutationType.ADD,
                    playerId, amount, state.balance(), state.balance(), source);
        }
        return commitSingle(state, amount, state.balance() + amount, BalanceMutationType.ADD,
                source, detail, counterparty, item, quantity, marketKey);
    }

    BalanceMutationResult remove(UUID playerId, long amount, MutationSource source, String detail, String item) {
        Objects.requireNonNull(playerId, "playerId");
        BalanceState state = state(playerId);
        if (amount <= 0) return result(BalanceMutationStatus.INVALID_AMOUNT, BalanceMutationType.REMOVE,
                playerId, amount, state.balance(), state.balance(), source);
        if (state.balance() < amount) {
            return result(BalanceMutationStatus.INSUFFICIENT_FUNDS, BalanceMutationType.REMOVE,
                    playerId, amount, state.balance(), state.balance(), source);
        }
        return commitSingle(state, amount, state.balance() - amount, BalanceMutationType.REMOVE, source, detail, item);
    }

    BalanceMutationResult set(UUID playerId, long requestedBalance, MutationSource source, String detail) {
        Objects.requireNonNull(playerId, "playerId");
        BalanceState state = state(playerId);
        if (requestedBalance < 0) {
            return result(BalanceMutationStatus.INVALID_AMOUNT, BalanceMutationType.SET,
                    playerId, requestedBalance, state.balance(), state.balance(), source);
        }
        if (requestedBalance > EconomyManager.maxBalance()) {
            return result(BalanceMutationStatus.MAX_BALANCE_EXCEEDED, BalanceMutationType.SET,
                    playerId, requestedBalance, state.balance(), state.balance(), source);
        }
        if (requestedBalance == state.balance()) {
            if (!state.existed()) {
                balances.put(playerId, state.balance());
                onInitialized.run();
            }
            return result(BalanceMutationStatus.NO_CHANGE, BalanceMutationType.SET,
                    playerId, requestedBalance, state.balance(), state.balance(), source);
        }
        return commitSingle(state, requestedBalance, requestedBalance, BalanceMutationType.SET, source, detail, null);
    }

    PaymentResult pay(UUID senderId, UUID receiverId, long amount, MutationSource source, String detail) {
        return transfer(senderId, receiverId, amount, amount, source, detail, null, 0, null);
    }

    PaymentResult transfer(UUID senderId, UUID receiverId, long debitAmount, long creditAmount,
                           MutationSource source, String detail, String item, int quantity, String marketKey) {
        Objects.requireNonNull(senderId, "senderId");
        Objects.requireNonNull(receiverId, "receiverId");
        BalanceState sender = state(senderId);
        BalanceState receiver = state(receiverId);

        if (senderId.equals(receiverId)) {
            return paymentResult(BalanceMutationStatus.SAME_PLAYER, senderId, receiverId, debitAmount,
                    sender.balance(), sender.balance(), receiver.balance(), receiver.balance(), source);
        }
        if (debitAmount <= 0 || creditAmount < 0) {
            return paymentResult(BalanceMutationStatus.INVALID_AMOUNT, senderId, receiverId, debitAmount,
                    sender.balance(), sender.balance(), receiver.balance(), receiver.balance(), source);
        }
        if (sender.balance() < debitAmount) {
            return paymentResult(BalanceMutationStatus.INSUFFICIENT_FUNDS, senderId, receiverId, debitAmount,
                    sender.balance(), sender.balance(), receiver.balance(), receiver.balance(), source);
        }
        if (creditAmount > EconomyManager.maxBalance() - receiver.balance()) {
            return paymentResult(BalanceMutationStatus.MAX_BALANCE_EXCEEDED, senderId, receiverId, debitAmount,
                    sender.balance(), sender.balance(), receiver.balance(), receiver.balance(), source);
        }

        long senderNew = sender.balance() - debitAmount;
        long receiverNew = receiver.balance() + creditAmount;
        balances.put(senderId, senderNew);
        if (creditAmount > 0) balances.put(receiverId, receiverNew);
        try {
            onMutationCommitted.run();
        } catch (RuntimeException e) {
            restore(sender);
            if (creditAmount > 0) restore(receiver);
            throw e;
        }

        Optional<MutationSource> optionalSource = Optional.ofNullable(source);
        Optional<String> optionalDetail = Optional.ofNullable(detail);
        PaymentResult result = new PaymentResult(BalanceMutationStatus.SUCCESS, senderId, receiverId, debitAmount,
                sender.balance(), senderNew, receiver.balance(), receiverNew, optionalSource);
        afterCommit.accept(() -> {
            events.emit(new BalanceChangeEvent(senderId, sender.balance(), senderNew,
                    BalanceMutationType.PAYMENT_SENT, Optional.of(receiverId), optionalSource, optionalDetail),
                    item, quantity, marketKey);
            if (creditAmount > 0) {
                events.emit(new BalanceChangeEvent(receiverId, receiver.balance(), receiverNew,
                        BalanceMutationType.PAYMENT_RECEIVED, Optional.of(senderId), optionalSource, optionalDetail),
                        item, quantity, marketKey);
            }
            onTransfer.accept(result, debitAmount);
        });
        return result;
    }

    /** Adds several escrow-backed credits with one persistence transaction. */
    boolean addMany(Map<UUID, Credit> credits) {
        Objects.requireNonNull(credits, "credits");
        if (credits.isEmpty()) return false;

        Map<UUID, BalanceState> states = new LinkedHashMap<>();
        Map<UUID, Long> staged = new LinkedHashMap<>();
        for (Map.Entry<UUID, Credit> entry : credits.entrySet()) {
            UUID playerId = Objects.requireNonNull(entry.getKey(), "player id");
            Credit credit = Objects.requireNonNull(entry.getValue(), "credit");
            if (credit.amount() <= 0) return false;
            BalanceState state = state(playerId);
            if (credit.amount() > EconomyManager.maxBalance() - state.balance()) return false;
            states.put(playerId, state);
            staged.put(playerId, state.balance() + credit.amount());
        }

        balances.putAll(staged);
        try {
            onMutationCommitted.run();
        } catch (RuntimeException e) {
            states.values().forEach(this::restore);
            throw e;
        }

        afterCommit.accept(() -> credits.forEach((playerId, credit) -> {
            BalanceState state = states.get(playerId);
            events.emit(new BalanceChangeEvent(playerId, state.balance(), staged.get(playerId),
                    BalanceMutationType.ADD, Optional.empty(), Optional.ofNullable(credit.source()),
                    Optional.ofNullable(credit.detail())), null);
        }));
        return true;
    }

    /** Settles one debit against several recipients in one balance/database commit. */
    PaymentResult transferMany(UUID senderId, Map<UUID, Long> credits, long debitAmount,
                               MutationSource source, String detail) {
        Objects.requireNonNull(senderId, "senderId");
        Objects.requireNonNull(credits, "credits");
        BalanceState sender = state(senderId);
        UUID firstReceiver = credits.keySet().stream().findFirst().orElse(senderId);
        if (senderId.equals(firstReceiver)) {
            return paymentResult(BalanceMutationStatus.SAME_PLAYER, senderId, firstReceiver, debitAmount,
                    sender.balance(), sender.balance(), sender.balance(), sender.balance(), source);
        }
        if (debitAmount <= 0 || credits.isEmpty() || credits.values().stream().anyMatch(amount -> amount == null || amount < 0)) {
            return paymentResult(BalanceMutationStatus.INVALID_AMOUNT, senderId, firstReceiver, debitAmount,
                    sender.balance(), sender.balance(), state(firstReceiver).balance(), state(firstReceiver).balance(), source);
        }
        if (sender.balance() < debitAmount) {
            return paymentResult(BalanceMutationStatus.INSUFFICIENT_FUNDS, senderId, firstReceiver, debitAmount,
                    sender.balance(), sender.balance(), state(firstReceiver).balance(), state(firstReceiver).balance(), source);
        }

        Map<UUID, BalanceState> states = new LinkedHashMap<>();
        for (Map.Entry<UUID, Long> entry : credits.entrySet()) {
            UUID receiverId = Objects.requireNonNull(entry.getKey(), "receiver id");
            if (senderId.equals(receiverId)) {
                return paymentResult(BalanceMutationStatus.SAME_PLAYER, senderId, receiverId, debitAmount,
                        sender.balance(), sender.balance(), sender.balance(), sender.balance(), source);
            }
            BalanceState receiver = state(receiverId);
            if (entry.getValue() > EconomyManager.maxBalance() - receiver.balance()) {
                return paymentResult(BalanceMutationStatus.MAX_BALANCE_EXCEEDED, senderId, receiverId, debitAmount,
                        sender.balance(), sender.balance(), receiver.balance(), receiver.balance(), source);
            }
            states.put(receiverId, receiver);
        }

        Map<UUID, Long> staged = new LinkedHashMap<>();
        staged.put(senderId, sender.balance() - debitAmount);
        for (Map.Entry<UUID, Long> entry : credits.entrySet()) {
            BalanceState receiver = states.get(entry.getKey());
            staged.put(entry.getKey(), receiver.balance() + entry.getValue());
        }
        balances.putAll(staged);
        try {
            onMutationCommitted.run();
        } catch (RuntimeException e) {
            restore(sender);
            states.values().forEach(this::restore);
            throw e;
        }

        Optional<MutationSource> optionalSource = Optional.ofNullable(source);
        Optional<String> optionalDetail = Optional.ofNullable(detail);
        afterCommit.accept(() -> {
            events.emit(new BalanceChangeEvent(senderId, sender.balance(), staged.get(senderId),
                    BalanceMutationType.PAYMENT_SENT, Optional.of(firstReceiver), optionalSource, optionalDetail), null);
            for (Map.Entry<UUID, Long> entry : credits.entrySet()) {
                BalanceState receiver = states.get(entry.getKey());
                long newBalance = staged.get(entry.getKey());
                events.emit(new BalanceChangeEvent(entry.getKey(), receiver.balance(), newBalance,
                        BalanceMutationType.PAYMENT_RECEIVED, Optional.of(senderId), optionalSource, optionalDetail), null);
                onTransfer.accept(new PaymentResult(BalanceMutationStatus.SUCCESS, senderId, entry.getKey(), entry.getValue(),
                        sender.balance(), staged.get(senderId), receiver.balance(), newBalance, optionalSource), debitAmount);
            }
        });
        return new PaymentResult(BalanceMutationStatus.SUCCESS, senderId, firstReceiver, debitAmount,
                sender.balance(), staged.get(senderId), states.get(firstReceiver).balance(), staged.get(firstReceiver), optionalSource);
    }

    void delete(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        Long previous = balances.remove(playerId);
        if (previous == null) return;
        try {
            onMutationCommitted.run();
        } catch (RuntimeException e) {
            balances.put(playerId, previous);
            throw e;
        }
    }

    private BalanceMutationResult commitSingle(
            BalanceState state,
            long requestedAmount,
            long newBalance,
            BalanceMutationType type,
            MutationSource source,
            String detail,
            String item
    ) {
        return commitSingle(state, requestedAmount, newBalance, type, source, detail, null, item, 0, null);
    }

    private BalanceMutationResult commitSingle(
            BalanceState state,
            long requestedAmount,
            long newBalance,
            BalanceMutationType type,
            MutationSource source,
            String detail,
            @Nullable UUID counterparty,
            @Nullable String item,
            int quantity,
            @Nullable String marketKey
    ) {
        balances.put(state.playerId(), newBalance);
        try {
            onMutationCommitted.run();
        } catch (RuntimeException e) {
            // The persistence step is what commits: its save runs this store's document inside one
            // SQLite transaction with everything the caller staged around it, so a throw here means
            // that transaction rolled back and nothing was saved. The in-memory ledger must go back
            // to the state the caller found, or a later successful save would persist a charge or a
            // refund the caller — and every handler that restored its own state around this call —
            // believes never happened.
            restore(state);
            throw e;
        }
        Optional<MutationSource> optionalSource = Optional.ofNullable(source);
        BalanceMutationResult result = new BalanceMutationResult(BalanceMutationStatus.SUCCESS, type,
                state.playerId(), requestedAmount, state.balance(), newBalance, optionalSource);
        afterCommit.accept(() -> events.emit(new BalanceChangeEvent(state.playerId(), state.balance(), newBalance, type,
                Optional.ofNullable(counterparty), optionalSource, Optional.ofNullable(detail)),
                item, quantity, marketKey));
        return result;
    }

    private BalanceState state(UUID playerId) {
        Long existing = balances.get(playerId);
        return existing == null
                ? new BalanceState(playerId, configuredStartingBalance(), false)
                : new BalanceState(playerId, existing, true);
    }

    /** Undoes one entry this engine added: back to its previous value, or out of the ledger. */
    private void restore(BalanceState state) {
        if (state.existed()) {
            balances.put(state.playerId(), state.balance());
        } else {
            balances.remove(state.playerId());
        }
    }

    private long configuredStartingBalance() {
        return Math.clamp(startingBalance.getAsLong(), 0, EconomyManager.maxBalance());
    }

    private static BalanceMutationResult result(
            BalanceMutationStatus status,
            BalanceMutationType type,
            UUID playerId,
            long requestedAmount,
            long previousBalance,
            long newBalance,
            MutationSource source
    ) {
        return new BalanceMutationResult(status, type, playerId, requestedAmount,
                previousBalance, newBalance, Optional.ofNullable(source));
    }

    private static PaymentResult paymentResult(
            BalanceMutationStatus status,
            UUID senderId,
            UUID receiverId,
            long amount,
            long senderPrevious,
            long senderNew,
            long receiverPrevious,
            long receiverNew,
            MutationSource source
    ) {
        return new PaymentResult(status, senderId, receiverId, amount, senderPrevious, senderNew,
                receiverPrevious, receiverNew, Optional.ofNullable(source));
    }

    private record BalanceState(UUID playerId, long balance, boolean existed) {}
}
