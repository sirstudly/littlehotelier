package com.macbackpackers.scrapers.cloudbedsws;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.StringUtils;
import org.htmlunit.WebClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import com.macbackpackers.beans.JobStatus;
import com.macbackpackers.beans.cloudbeds.responses.Reservation;
import com.macbackpackers.dao.WordPressDAO;
import com.macbackpackers.jobs.CreatePrepaidChargeJob;
import com.macbackpackers.jobs.PrepaidChargeJob;
import com.macbackpackers.scrapers.CloudbedsScraper;

/**
 * Enqueues {@link PrepaidChargeJob}s for Booking.com channel-collect prepaid bookings seen on the
 * calendar WebSocket when the VCC is already chargeable (special-requests “charge as of” date).
 * Ignores the initial snapshot.
 * <p>
 * Bookings whose VCC is not yet chargeable are left for the scheduled
 * {@link CreatePrepaidChargeJob}. When Cloudbeds assigns via
 * {@code delete.NonAssignedReservations} without Events:
 * <ul>
 * <li>cache hit on {@code booking_rooms.id} → {@code get_reservation} and enqueue if chargeable
 * now;</li>
 * <li>cache miss (orphan delete) with no assigned Events → debounced
 * {@link CreatePrepaidChargeJob}.</li>
 * </ul>
 */
@Component
public class BookingComPrepaidChargeEventListener implements CloudbedsEventListener {

    private static final Logger LOGGER = LoggerFactory.getLogger( BookingComPrepaidChargeEventListener.class );

    /** Coalesce orphan NonAssigned-delete reconciles per property. */
    static final long ORPHAN_RECONCILE_DEBOUNCE_SECONDS = 180;

    @Autowired
    private WordPressDAO dao;

    @Autowired
    private CloudbedsScraper cloudbedsScraper;

    @Autowired
    private CloudbedsCalendarEventRegistry eventRegistry;

    @Autowired
    private ApplicationContext context;

    private final ScheduledExecutorService orphanReconcileExecutor = Executors.newSingleThreadScheduledExecutor( r -> {
        Thread t = new Thread( r, "bdc-prepaid-orphan-reconcile" );
        t.setDaemon( true );
        return t;
    } );

    private final ConcurrentHashMap<String, ScheduledFuture<?>> pendingOrphanReconcileByProperty =
            new ConcurrentHashMap<>();

    @Override
    public void onSnapshot( String propertyId, List<CloudbedsCalendarEvent> events ) {
        // intentionally ignored: only react to live booking changes
    }

    @Override
    public void onUpdate( String propertyId, CloudbedsCalendarUpdate update ) {
        if ( update == null ) {
            return;
        }
        processReservationEvents( update.getAllReservationEvents() );
        processNonAssignedDeletes( propertyId, update );
    }

    private void processReservationEvents( List<CloudbedsCalendarEvent> events ) {
        if ( events == null || events.isEmpty() ) {
            return;
        }
        Set<String> eligibleSources = getEligibleSubSourceIds();
        if ( eligibleSources.isEmpty() ) {
            LOGGER.warn( "No Booking.com prepaid booking-source ids resolved; skipping prepaid charge checks" );
            return;
        }

        Set<String> reservationIdsSeenInBatch = new HashSet<>();
        for ( CloudbedsCalendarEvent event : events ) {
            if ( false == BookingComPrepaidChargeCriteria.matchesCalendarEvent( event, eligibleSources ) ) {
                continue;
            }
            String reservationId = event.getBookingId();
            if ( false == reservationIdsSeenInBatch.add( reservationId ) ) {
                continue;
            }
            if ( dao.hasPrepaidChargeJobForReservation( reservationId ) ) {
                LOGGER.info( "Skipping PrepaidChargeJob for reservation {} "
                                + "(pending or attempted within last {}h)",
                        reservationId, WordPressDAO.CHANNEL_COLLECT_PREPAID_PAYMENT_COOLDOWN_HOURS );
                continue;
            }
            tryEnqueuePrepaidChargeFromReservation( reservationId );
        }
    }

    private void processNonAssignedDeletes( String propertyId, CloudbedsCalendarUpdate update ) {
        List<String> deletedRoomsIds = update.getDeleteSection().get( "NonAssignedReservations" );
        if ( deletedRoomsIds == null || deletedRoomsIds.isEmpty() ) {
            return;
        }

        boolean orphanUnresolved = false;
        Set<String> reservationIdsSeen = new HashSet<>();
        for ( String bookingRoomsId : deletedRoomsIds ) {
            if ( StringUtils.isBlank( bookingRoomsId ) ) {
                continue;
            }
            CloudbedsCalendarEventRegistry.ResolvedBookingId resolved =
                    eventRegistry.resolveRemovedBookingRoomsBookingId( propertyId, bookingRoomsId );
            if ( false == resolved.isKnown() ) {
                orphanUnresolved = true;
                continue;
            }
            String reservationId = resolved.getBookingId();
            if ( false == reservationIdsSeen.add( reservationId ) ) {
                continue;
            }
            if ( dao.hasPrepaidChargeJobForReservation( reservationId ) ) {
                LOGGER.info( "Skipping PrepaidChargeJob for reservation {} "
                                + "(pending or attempted within last {}h)",
                        reservationId, WordPressDAO.CHANNEL_COLLECT_PREPAID_PAYMENT_COOLDOWN_HOURS );
                continue;
            }
            tryEnqueuePrepaidChargeFromReservation( reservationId );
        }

        if ( orphanUnresolved && update.getEvents().isEmpty() ) {
            scheduleOrphanReconcile( propertyId );
        }
    }

    private void tryEnqueuePrepaidChargeFromReservation( String reservationId ) {
        try ( WebClient webClient = context.getBean( "webClientForCloudbeds", WebClient.class ) ) {
            Reservation res = cloudbedsScraper.getReservation( webClient, reservationId );
            if ( res == null || StringUtils.isBlank( res.getReservationId() ) ) {
                return;
            }
            if ( "canceled".equalsIgnoreCase( res.getStatus() ) ) {
                return;
            }
            if ( false == "Booking.com".equals( res.getSourceName() ) ) {
                LOGGER.info( "Skipping PrepaidChargeJob for reservation {} (source={})",
                        reservationId, res.getSourceName() );
                return;
            }
            if ( false == res.isChannelCollectBooking() ) {
                return;
            }
            if ( false == res.isPrepaid() ) {
                LOGGER.info( "Skipping PrepaidChargeJob for reservation {} (not prepaid)",
                        reservationId );
                return;
            }
            if ( res.getBalanceDue() == null || res.getBalanceDue().compareTo( BigDecimal.ZERO ) <= 0 ) {
                LOGGER.info( "Skipping PrepaidChargeJob for reservation {} (no balance due)",
                        reservationId );
                return;
            }
            LocalDate today = LocalDate.now();
            if ( false == res.isVirtualCardChargeableOn( today ) ) {
                LOGGER.info( "Skipping PrepaidChargeJob for reservation {} "
                                + "(VCC not chargeable yet; chargeAsOf={})",
                        reservationId, res.getVirtualCardChargeAsOfDate() );
                return;
            }
            enqueuePrepaidChargeJob( res.getThirdPartyIdentifier(), res.getStatus(),
                    res.getFirstName(), res.getLastName(), reservationId );
        }
        catch ( Exception e ) {
            LOGGER.warn( "Unable to evaluate Booking.com prepaid charge enqueue for reservation {}: {}",
                    reservationId, e.toString() );
        }
    }

    private void enqueuePrepaidChargeJob( String thirdPartyId, String status, String firstName, String lastName,
            String reservationId ) {
        LOGGER.info( "Creating a PrepaidChargeJob for booking {} ({}): {} {}",
                thirdPartyId, status, firstName, lastName );
        PrepaidChargeJob chargeJob = new PrepaidChargeJob();
        chargeJob.setStatus( JobStatus.submitted );
        chargeJob.setReservationId( reservationId );
        dao.insertJob( chargeJob );
    }

    void scheduleOrphanReconcile( String propertyId ) {
        String key = StringUtils.defaultIfBlank( propertyId, "_" );
        ScheduledFuture<?> prev = pendingOrphanReconcileByProperty.get( key );
        if ( prev != null ) {
            prev.cancel( false );
        }
        ScheduledFuture<?> next = orphanReconcileExecutor.schedule(
                () -> runOrphanReconcile( key ),
                ORPHAN_RECONCILE_DEBOUNCE_SECONDS,
                TimeUnit.SECONDS );
        pendingOrphanReconcileByProperty.put( key, next );
        LOGGER.info( "Scheduled debounced CreatePrepaidChargeJob for property {} in {}s "
                        + "(orphan NonAssigned delete)",
                key, ORPHAN_RECONCILE_DEBOUNCE_SECONDS );
    }

    private void runOrphanReconcile( String propertyKey ) {
        pendingOrphanReconcileByProperty.remove( propertyKey );
        try {
            if ( dao.hasPendingCreatePrepaidChargeJob() ) {
                LOGGER.info( "Skipping CreatePrepaidChargeJob reconcile (already pending)" );
                return;
            }
            CreatePrepaidChargeJob createJob = new CreatePrepaidChargeJob();
            createJob.setStatus( JobStatus.submitted );
            dao.insertJob( createJob );
            LOGGER.info( "Enqueued CreatePrepaidChargeJob after orphan NonAssigned delete (property {})",
                    propertyKey );
        }
        catch ( Exception e ) {
            LOGGER.warn( "Failed to enqueue CreatePrepaidChargeJob after orphan delete: {}",
                    e.toString() );
        }
    }

    private Set<String> getEligibleSubSourceIds() {
        try ( WebClient webClient = context.getBean( "webClientForCloudbeds", WebClient.class ) ) {
            return cloudbedsScraper.lookupBookingComPrepaidSubSourceIds( webClient );
        }
        catch ( IOException e ) {
            LOGGER.warn( "Unable to resolve Booking.com prepaid booking-source ids: {}", e.getMessage() );
            return Collections.emptySet();
        }
    }

    /** Visible for tests. */
    Map<String, ScheduledFuture<?>> getPendingOrphanReconcileByProperty() {
        return pendingOrphanReconcileByProperty;
    }
}
