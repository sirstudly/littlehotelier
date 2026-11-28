package com.macbackpackers.services;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.commons.lang3.StringUtils;
import org.htmlunit.WebClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import com.macbackpackers.beans.cloudbeds.responses.ActivityLogEntry;
import com.macbackpackers.beans.cloudbeds.responses.Customer;
import com.macbackpackers.beans.cloudbeds.responses.Reservation;
import com.macbackpackers.dao.WordPressDAO;
import com.macbackpackers.exceptions.UnrecoverableFault;
import com.macbackpackers.scrapers.CloudbedsScraper;

/**
 * Daily catch-up of {@code wp_lh_booking_assignment} from the Cloudbeds property activity log.
 * Events are only used as triggers: every reservation referenced by a relevant event since the
 * last sync is REST-fetched and re-applied. The only stored state is the watermark option
 * {@value #OPTION_SYNCED_TO} (UTC, on a half-hour boundary).
 */
@Service
public class ActivityLogSyncService {

    private static final Logger LOGGER = LoggerFactory.getLogger( ActivityLogSyncService.class );

    static final String OPTION_SYNCED_TO = "hbo_cloudbeds_activity_log_synced_to";

    /**
     * Comma-separated half-hour slot starts (UTC) that Cloudbeds failed to return (HTTP 500). They are
     * skipped so the rest of the window still syncs, and retried on every later run until they succeed.
     */
    static final String OPTION_FAILED_SLOTS = "hbo_cloudbeds_activity_log_failed_slots";

    private static final Duration HALF_HOUR = Duration.ofMinutes( 30 );

    /** How far back the first sync (no watermark) looks. */
    static final Duration BOOTSTRAP_LOOKBACK = Duration.ofHours( 24 );

    private static final long HALF_HOUR_SECONDS = TimeUnit.MINUTES.toSeconds( 30 );

    /** An email matching more reservations than this is treated as junk (eg. asd@asd.com). */
    static final int MAX_GUEST_EMAIL_MATCHES = 5;

    @Autowired
    private CloudbedsScraper scraper;

    @Autowired
    private WordPressDAO dao;

    @Autowired
    private BookingAssignmentEnrichService enrichService;

    @Autowired
    @Qualifier( "ioThreadPool" )
    private ExecutorService ioThreadPool;

    private Clock clock = Clock.systemUTC();

    void setClock( Clock clock ) {
        this.clock = clock;
    }

    /**
     * Fetches the activity log from the watermark (or {@link #BOOTSTRAP_LOOKBACK} ago) up to the
     * last half-hour boundary, one half-hour slot at a time. Slots Cloudbeds fails to return are
     * skipped and kept in {@link #OPTION_FAILED_SLOTS} for retry; the websocket listener covers their
     * bookings in the meantime. Refreshes every referenced reservation and closes removed ones.
     * The watermark only advances when every reservation was refreshed.
     *
     * @param webClient web client instance to use
     * @throws IOException if the activity log could not be read (eg. every slot in this run failed)
     */
    public void sync( WebClient webClient ) throws IOException {
        Instant now = clock.instant();
        Instant end = floorToHalfHour( now );
        Instant start = readWatermark();
        if ( start == null ) {
            start = floorToHalfHour( now.minus( BOOTSTRAP_LOOKBACK ) );
            LOGGER.info( "Activity log sync: no watermark, starting from {}", start );
        }
        List<Instant> retrySlots = readFailedSlots();
        if ( false == start.isBefore( end ) && retrySlots.isEmpty() ) {
            LOGGER.info( "Activity log sync: already synced to {}", start );
            return;
        }

        List<ActivityLogEntry> entries = new ArrayList<>();
        List<Instant> failedSlots = new ArrayList<>();
        for ( Instant slot : retrySlots ) {
            if ( false == fetchSlot( webClient, slot, entries ) ) {
                failedSlots.add( slot );
            }
        }
        int freshSlots = 0;
        int freshFailures = 0;
        for ( Instant slot = start; slot.isBefore( end ); slot = slot.plus( HALF_HOUR ) ) {
            freshSlots++;
            if ( false == fetchSlot( webClient, slot, entries ) ) {
                freshFailures++;
                failedSlots.add( slot );
            }
        }
        if ( freshSlots > 0 && freshFailures == freshSlots ) {
            // a systemic outage rather than a bad slot: don't move the watermark past it
            throw new IOException( "Activity log unavailable for all " + freshSlots + " slot(s) from " + start );
        }

        SyncPlan plan = plan( entries );
        LOGGER.info( "Activity log sync: events by title {}", plan.titleCounts );
        for ( String email : plan.unresolvedGuestEmails ) {
            plan.identifiers.addAll( findIdentifiersByGuestEmail( webClient, email ) );
        }
        if ( plan.unresolvedGuestEvents > 0 ) {
            LOGGER.info( "Activity log sync: {} guest event(s) without a reservation or usable email",
                    plan.unresolvedGuestEvents );
        }

        for ( String identifier : plan.removed ) {
            int closed = dao.closeBookingAssignmentsForReservationIdentifier( identifier );
            LOGGER.info( "Activity log sync: reservation {} removed, closed {} assignment(s)", identifier, closed );
        }
        plan.identifiers.removeAll( plan.removed );

        LOGGER.info( "Activity log sync: refreshing {} reservation(s) by identifier, {} by id",
                plan.identifiers.size(), plan.reservationIds.size() );
        List<String> failed = refreshAll( webClient, plan );
        if ( failed.isEmpty() ) {
            dao.setOption( OPTION_FAILED_SLOTS, String.join( ",", slotStrings( failedSlots ) ) );
            dao.setOption( OPTION_SYNCED_TO, end.toString() );
            LOGGER.info( "Activity log sync: synced to {}; {} slot(s) pending retry {}", end, failedSlots.size(),
                    failedSlots );
        }
        else {
            LOGGER.error( "Activity log sync: {} reservation(s) failed to refresh, watermark left at {}: {}",
                    failed.size(), start, failed );
        }
    }

    /**
     * Fetches one half-hour slot. A 500 from Cloudbeds (surfaced as {@link UnrecoverableFault}) is
     * logged and reported as {@code false}; any other failure (eg. expired session) still aborts the run.
     */
    private boolean fetchSlot( WebClient webClient, Instant slot, List<ActivityLogEntry> into ) throws IOException {
        Instant to = slot.plus( HALF_HOUR );
        try {
            List<ActivityLogEntry> rows = scraper.getActivityLog( webClient, slot, to );
            LOGGER.info( "Activity log sync: {} event(s) between {} and {}", rows.size(), slot, to );
            into.addAll( rows );
            return true;
        }
        catch ( UnrecoverableFault ex ) {
            LOGGER.warn( "Activity log sync: skipping slot {} - {} ({}), will retry on a later run", slot, to,
                    ex.getMessage() );
            return false;
        }
    }

    private List<Instant> readFailedSlots() {
        List<Instant> slots = new ArrayList<>();
        String value = dao.getOption( OPTION_FAILED_SLOTS );
        if ( StringUtils.isBlank( value ) ) {
            return slots;
        }
        for ( String s : value.split( "," ) ) {
            if ( StringUtils.isBlank( s ) ) {
                continue;
            }
            try {
                slots.add( floorToHalfHour( Instant.parse( s.trim() ) ) );
            }
            catch ( DateTimeParseException e ) {
                LOGGER.warn( "Activity log sync: ignoring unparseable failed slot {}", s );
            }
        }
        return slots;
    }

    private static List<String> slotStrings( List<Instant> slots ) {
        List<String> out = new ArrayList<>();
        for ( Instant slot : slots ) {
            out.add( slot.toString() );
        }
        return out;
    }

    private Instant readWatermark() {
        String value = dao.getOption( OPTION_SYNCED_TO );
        if ( StringUtils.isBlank( value ) ) {
            return null;
        }
        try {
            return floorToHalfHour( Instant.parse( value.trim() ) );
        }
        catch ( DateTimeParseException e ) {
            LOGGER.warn( "Activity log sync: ignoring unparseable watermark {}", value );
            return null;
        }
    }

    /**
     * Rounds down to the previous :00 or :30 (the only times the Cloudbeds activity log filter accepts).
     */
    static Instant floorToHalfHour( Instant instant ) {
        long seconds = instant.getEpochSecond();
        return Instant.ofEpochSecond( seconds - Math.floorMod( seconds, HALF_HOUR_SECONDS ) );
    }

    /**
     * Classifies the events: reservations to refresh, reservations removed and guest-only events
     * that need resolving to a reservation.
     */
    static SyncPlan plan( List<ActivityLogEntry> entries ) {
        SyncPlan plan = new SyncPlan();

        // guest id -> reservations, from events naming both (eg. "Guest assigned to room")
        Map<String, Set<String>> identifiersByGuest = new HashMap<>();
        for ( ActivityLogEntry e : entries ) {
            if ( false == e.getReservationIdentifiers().isEmpty() ) {
                for ( String guestId : e.getGuestIds() ) {
                    identifiersByGuest.computeIfAbsent( guestId, k -> new LinkedHashSet<>() )
                            .addAll( e.getReservationIdentifiers() );
                }
            }
        }

        for ( ActivityLogEntry e : entries ) {
            String title = StringUtils.defaultIfBlank( e.getTitle(), "(no title)" );
            plan.titleCounts.merge( title, 1, Integer::sum );
            if ( ActivityLogClassifier.isIgnored( e ) ) {
                continue;
            }
            if ( ActivityLogClassifier.isReservationRemoved( e ) ) {
                plan.removed.addAll( e.getReservationIdentifiers() );
                continue;
            }
            if ( false == e.getReservationIdentifiers().isEmpty() ) {
                plan.identifiers.addAll( e.getReservationIdentifiers() );
            }
            else if ( false == e.getReservationIds().isEmpty() ) {
                plan.reservationIds.addAll( e.getReservationIds() );
            }
            else if ( false == e.getGuestIds().isEmpty() ) {
                Set<String> resolved = new LinkedHashSet<>();
                for ( String guestId : e.getGuestIds() ) {
                    resolved.addAll( identifiersByGuest.getOrDefault( guestId, Set.of() ) );
                }
                if ( false == resolved.isEmpty() ) {
                    plan.identifiers.addAll( resolved );
                }
                else if ( isUsableEmail( e.getGuestEmail() ) ) {
                    plan.unresolvedGuestEmails.add( e.getGuestEmail().trim().toLowerCase() );
                }
                else {
                    plan.unresolvedGuestEvents++;
                }
            }
        }
        return plan;
    }

    static boolean isUsableEmail( String email ) {
        if ( StringUtils.isBlank( email ) ) {
            return false;
        }
        String e = email.trim();
        int at = e.indexOf( '@' );
        return at > 0 && e.indexOf( '.', at ) > at + 1 && false == e.endsWith( "." );
    }

    /**
     * Reservations for the guest email whose stay ends today or later; none if the email looks like
     * junk (matches too many reservations).
     */
    private List<String> findIdentifiersByGuestEmail( WebClient webClient, String email ) {
        List<Customer> matches;
        try {
            matches = scraper.getReservations( webClient, email );
        }
        catch ( IOException | RuntimeException ex ) {
            LOGGER.warn( "Activity log sync: guest email search failed for {}", email, ex );
            return List.of();
        }
        if ( matches.size() > MAX_GUEST_EMAIL_MATCHES ) {
            LOGGER.info( "Activity log sync: skipping guest email {} matching {} reservations", email, matches.size() );
            return List.of();
        }
        List<String> identifiers = selectCurrentIdentifiers( matches, LocalDate.now( clock.withZone( ZoneOffset.UTC ) ) );
        if ( identifiers.isEmpty() ) {
            LOGGER.info( "Activity log sync: no current reservation for guest email {}", email );
        }
        return identifiers;
    }

    static List<String> selectCurrentIdentifiers( List<Customer> matches, LocalDate today ) {
        List<String> identifiers = new ArrayList<>();
        for ( Customer c : matches ) {
            String checkout = c.getCheckoutDate();
            if ( StringUtils.isBlank( c.getIdentifier() ) || StringUtils.length( checkout ) < 10 ) {
                continue;
            }
            try {
                if ( false == LocalDate.parse( checkout.substring( 0, 10 ) ).isBefore( today ) ) {
                    identifiers.add( c.getIdentifier() );
                }
            }
            catch ( DateTimeParseException ignored ) {
                // skip
            }
        }
        return identifiers;
    }

    /**
     * REST-fetches and applies every reservation in the plan in parallel, continuing past failures.
     *
     * @return identifiers / ids that failed to refresh
     */
    private List<String> refreshAll( WebClient webClient, SyncPlan plan ) {
        var mdcContext = MDC.getCopyOfContextMap();
        Map<String, Future<?>> futures = new LinkedHashMap<>();
        for ( String identifier : plan.identifiers ) {
            futures.put( identifier, ioThreadPool.submit( withMdc( mdcContext,
                    () -> refreshByIdentifier( webClient, identifier ) ) ) );
        }
        for ( String reservationId : plan.reservationIds ) {
            futures.put( "id:" + reservationId, ioThreadPool.submit( withMdc( mdcContext,
                    () -> enrichService.applyReservationEnrich( scraper.getReservation( webClient, reservationId ) ) ) ) );
        }

        int requestTimeout = Integer.parseInt( dao.getDefaultOption( "hbo_cloudbeds_request_timeout", "900" ) );
        List<String> failed = new ArrayList<>();
        for ( Map.Entry<String, Future<?>> f : futures.entrySet() ) {
            try {
                f.getValue().get( requestTimeout, TimeUnit.SECONDS );
            }
            catch ( TimeoutException | ExecutionException e ) {
                LOGGER.error( "Activity log sync: failed to refresh {}", f.getKey(), e );
                f.getValue().cancel( true );
                failed.add( f.getKey() );
            }
            catch ( InterruptedException e ) {
                Thread.currentThread().interrupt();
                failed.add( f.getKey() );
                break;
            }
        }
        return failed;
    }

    /**
     * Loads by identifier, falling back to the reservation search when Cloudbeds can't resolve it.
     */
    private void refreshByIdentifier( WebClient webClient, String identifier ) throws IOException {
        Reservation r;
        try {
            r = scraper.getReservationByIdentifier( webClient, identifier );
        }
        catch ( IOException | RuntimeException ex ) {
            LOGGER.info( "Activity log sync: lookup by identifier {} failed ({}), trying search", identifier, ex.getMessage() );
            String reservationId = findReservationIdByIdentifier( webClient, identifier );
            if ( reservationId == null ) {
                LOGGER.warn( "Activity log sync: reservation {} not found, skipping", identifier );
                return;
            }
            r = scraper.getReservation( webClient, reservationId );
        }
        enrichService.applyReservationEnrich( r );
    }

    private String findReservationIdByIdentifier( WebClient webClient, String identifier ) throws IOException {
        for ( Customer c : scraper.getReservations( webClient, identifier ) ) {
            if ( identifier.equals( c.getIdentifier() ) ) {
                return c.getId();
            }
        }
        return null;
    }

    private static java.util.concurrent.Callable<Void> withMdc( Map<String, String> mdcContext, IORunnable task ) {
        return () -> {
            if ( mdcContext != null ) {
                MDC.setContextMap( mdcContext );
            }
            try {
                task.run();
                return null;
            }
            finally {
                MDC.clear();
            }
        };
    }

    @FunctionalInterface
    private interface IORunnable {
        void run() throws IOException;
    }

    /** Outcome of {@link #plan}. */
    static class SyncPlan {
        final Set<String> identifiers = new LinkedHashSet<>();
        final Set<String> reservationIds = new LinkedHashSet<>();
        final Set<String> removed = new LinkedHashSet<>();
        final Set<String> unresolvedGuestEmails = new LinkedHashSet<>();
        final Map<String, Integer> titleCounts = new TreeMap<>( String.CASE_INSENSITIVE_ORDER );
        int unresolvedGuestEvents;
    }
}
