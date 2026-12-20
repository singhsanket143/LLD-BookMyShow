package com.example.bms.services;

import com.example.bms.models.*;
import com.example.bms.repositories.ShowRepository;
import com.example.bms.repositories.ShowSeatRepository;
import com.example.bms.repositories.TicketRepository;
import com.example.bms.repositories.UserRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Service
@Primary
@ConditionalOnProperty(name = "bms.cache.type", havingValue = "in-memory", matchIfMissing = true)
public class InMemoryBookingService implements BookingService {

    private static final long LOCK_TTL_MINUTES = 2;

    private final CacheService cacheService;
    private final ShowSeatRepository showSeatRepository;
    private final TicketRepository ticketRepository;
    private final ShowRepository showRepository;
    private final UserRepository userRepository;

    public InMemoryBookingService(
            InMemoryCacheService cacheService,
            ShowSeatRepository showSeatRepository,
            TicketRepository ticketRepository,
            ShowRepository showRepository,
            UserRepository userRepository
    ) {
        this.cacheService = cacheService;
        this.showSeatRepository = showSeatRepository;
        this.ticketRepository = ticketRepository;
        this.showRepository = showRepository;
        this.userRepository = userRepository;
    }

    @Override
    public boolean blockSeats(long showId, List<Long> seatIds, long userId) {
        if (seatIds == null || seatIds.isEmpty()) {
            return false;
        }

        // 1. Fetch show seats and ensure all requested seats exist and are not permanently BOOKED
        List<ShowSeat> showSeats = showSeatRepository.findAllByShowIdAndSeatIdIn(showId, seatIds);
        long uniqueSeatCount = seatIds.stream().distinct().count();
        if (showSeats.size() < uniqueSeatCount) {
            return false;
        }

        for (ShowSeat seat : showSeats) {
            if (seat.getStatus() == ShowSeatStatus.BOOKED) {
                return false;
            }
        }

        // 2. Sort by seat ID to avoid circular-wait deadlocks across concurrent requests
        List<ShowSeat> sortedSeats = showSeats.stream()
                .sorted(Comparator.comparingLong(ShowSeat::getId))
                .toList();

        // 3. Atomically acquire locks; roll back newly acquired locks if any seat is held by another user
        String ownerValue = String.valueOf(userId);
        List<String> newlyAcquiredKeys = new ArrayList<>();

        for (ShowSeat seat : sortedSeats) {
            String lockKey = seatLockKey(showId, seat.getId());
            boolean acquired = cacheService.setIfAbsent(lockKey, ownerValue, LOCK_TTL_MINUTES, TimeUnit.MINUTES);

            if (acquired) {
                newlyAcquiredKeys.add(lockKey);
                continue;
            }

            Object currentOwner = cacheService.get(lockKey);
            if (Objects.equals(ownerValue, currentOwner != null ? currentOwner.toString() : null)) {
                // Idempotent retry by the same user: refresh TTL
                cacheService.set(lockKey, ownerValue, LOCK_TTL_MINUTES, TimeUnit.MINUTES);
            } else {
                // Held by another user: release any locks acquired in this attempt
                newlyAcquiredKeys.forEach(cacheService::delete);
                return false;
            }
        }

        return true;
    }

    @Override
    @Transactional
    public Optional<Ticket> bookTicket(long showId, List<Long> showSeatIds, long userId) {
        if (showSeatIds == null || showSeatIds.isEmpty()) {
            return Optional.empty();
        }

        // 1. Verify this user holds an active lock for every requested seat
        String expectedOwner = String.valueOf(userId);
        for (Long seatId : showSeatIds) {
            Object currentOwner = cacheService.get(seatLockKey(showId, seatId));
            if (!Objects.equals(expectedOwner, currentOwner != null ? currentOwner.toString() : null)) {
                return Optional.empty();
            }
        }

        // 2. Persist ticket and mark seats BOOKED in DB
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + userId));
        Show show = showRepository.findById(showId)
                .orElseThrow(() -> new IllegalArgumentException("Show not found: " + showId));

        Ticket ticket = createTicketAndBookSeat(show, user, showSeatIds);

        // 3. Release temporary seat locks now that seats are permanently BOOKED in DB
        for (Long seatId : showSeatIds) {
            cacheService.delete(seatLockKey(showId, seatId));
        }

        return Optional.of(ticket);
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Ticket createTicketAndBookSeat(Show show, User user, List<Long> seatIds) {
        Ticket ticket = new Ticket();
        ticket.setUser(user);
        ticket.setShow(show);
        ticket.setStatus(TicketStatus.BOOKED);

        ticket = ticketRepository.save(ticket);
        showSeatRepository.bookShowSeatsBulk(seatIds, ticket);

        return ticket;
    }

    @Override
    public void clearAllSeatLocks() {
        cacheService.deleteAll();
    }

    private static String seatLockKey(long showId, long showSeatId) {
        return "seatLock:show:" + showId + ":seat:" + showSeatId;
    }
}
