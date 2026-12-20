package com.example.bms.services;

import com.example.bms.models.*;
import com.example.bms.repositories.ShowRepository;
import com.example.bms.repositories.ShowSeatRepository;
import com.example.bms.repositories.TicketRepository;
import com.example.bms.repositories.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InMemoryBookingServiceTest {

    private static final class MutableClock extends Clock {
        private long millis = 5_000_000L;

        void advanceMillis(long delta) {
            this.millis += delta;
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
        @Override public long millis() { return millis; }
    }

    @Mock private ShowSeatRepository showSeatRepository;
    @Mock private TicketRepository ticketRepository;
    @Mock private ShowRepository showRepository;
    @Mock private UserRepository userRepository;

    private static ShowSeat showSeat(long id, ShowSeatStatus status) {
        ShowSeat s = new ShowSeat();
        s.setId(id);
        s.setStatus(status);
        return s;
    }

    @Test
    void blockSeatsPreventsDoubleLockingAndRollsBackPartialLocks() {
        MutableClock clock = new MutableClock();
        try (InMemoryCacheService cache = new InMemoryCacheService(clock, 120_000, 0)) {
            InMemoryBookingService service = new InMemoryBookingService(
                    cache, showSeatRepository, ticketRepository, showRepository, userRepository);

            ShowSeat s1 = showSeat(1L, ShowSeatStatus.AVAILABLE);
            ShowSeat s2 = showSeat(2L, ShowSeatStatus.AVAILABLE);

            when(showSeatRepository.findAllByShowIdAndSeatIdIn(10L, List.of(1L)))
                    .thenReturn(List.of(s1));
            when(showSeatRepository.findAllByShowIdAndSeatIdIn(10L, List.of(2L, 1L)))
                    .thenReturn(List.of(s2, s1));
            when(showSeatRepository.findAllByShowIdAndSeatIdIn(10L, List.of(2L)))
                    .thenReturn(List.of(s2));

            // User 100 locks seat 1
            assertTrue(service.blockSeats(10L, List.of(1L), 100L));

            // User 200 tries to lock [2, 1] -> seat 1 is locked by 100, so must fail AND roll back lock on seat 2
            assertFalse(service.blockSeats(10L, List.of(2L, 1L), 200L));

            // Seat 2 must remain free for User 200 to lock individually
            assertTrue(service.blockSeats(10L, List.of(2L), 200L));
        }
    }

    @Test
    void bookTicketSucceedsOnlyForLockOwnerAndReleasesLockAfterBooking() {
        MutableClock clock = new MutableClock();
        try (InMemoryCacheService cache = new InMemoryCacheService(clock, 120_000, 0)) {
            InMemoryBookingService service = new InMemoryBookingService(
                    cache, showSeatRepository, ticketRepository, showRepository, userRepository);

            ShowSeat s1 = showSeat(1L, ShowSeatStatus.AVAILABLE);
            when(showSeatRepository.findAllByShowIdAndSeatIdIn(10L, List.of(1L)))
                    .thenReturn(List.of(s1));

            assertTrue(service.blockSeats(10L, List.of(1L), 100L));

            // Different user cannot confirm
            assertTrue(service.bookTicket(10L, List.of(1L), 200L).isEmpty());

            User user = new User();
            user.setId(100L);
            Show show = new Show();
            show.setId(10L);
            when(userRepository.findById(100L)).thenReturn(Optional.of(user));
            when(showRepository.findById(10L)).thenReturn(Optional.of(show));
            when(ticketRepository.save(any(Ticket.class))).thenAnswer(inv -> inv.getArgument(0));

            Optional<Ticket> ticket = service.bookTicket(10L, List.of(1L), 100L);
            assertTrue(ticket.isPresent());
            assertEquals(TicketStatus.BOOKED, ticket.get().getStatus());
            assertEquals(0, cache.size(), "Temporary seat lock should be cleared after booking");
        }
    }

    @Test
    void expiredLockCannotBeBooked() {
        MutableClock clock = new MutableClock();
        try (InMemoryCacheService cache = new InMemoryCacheService(clock, 120_000, 0)) {
            InMemoryBookingService service = new InMemoryBookingService(
                    cache, showSeatRepository, ticketRepository, showRepository, userRepository);

            ShowSeat s1 = showSeat(1L, ShowSeatStatus.AVAILABLE);
            when(showSeatRepository.findAllByShowIdAndSeatIdIn(10L, List.of(1L)))
                    .thenReturn(List.of(s1));

            assertTrue(service.blockSeats(10L, List.of(1L), 100L));
            clock.advanceMillis(TimeUnit.MINUTES.toMillis(2));

            assertTrue(service.bookTicket(10L, List.of(1L), 100L).isEmpty());
        }
    }
}
