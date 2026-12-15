package com.macbackpackers.scrapers.cloudbedsws;

import java.time.LocalDate;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;

import com.macbackpackers.beans.cloudbeds.responses.Reservation;

/**
 * Eligibility rules for enqueueing {@code PrepaidChargeJob}s from calendar WebSocket events for
 * Booking.com channel-collect (prepaid VCC) bookings.
 */
public final class BookingComPrepaidChargeCriteria {

    /** Cloudbeds source name for Booking.com channel-collect (prepaid) bookings. */
    public static final String[] ELIGIBLE_SOURCE_NAMES = {
            "Booking.com (Channel Collect Booking)"
    };

    private BookingComPrepaidChargeCriteria() {
        // utility class
    }

    /**
     * Parses the comma-delimited {@code data-source-id} values returned by
     * {@code CloudbedsScraper.lookupBookingSourceIds()} into calendar {@code booking_source}
     * sub-source ids.
     */
    public static Set<String> parseSubSourceIds( String lookupResult ) {
        if ( StringUtils.isBlank( lookupResult ) ) {
            return Collections.emptySet();
        }
        Set<String> ids = new HashSet<>();
        for ( String token : lookupResult.split( "," ) ) {
            String[] parts = token.trim().split( "-" );
            if ( parts.length >= 2 && StringUtils.isNotBlank( parts[1] ) ) {
                ids.add( parts[1] );
            }
        }
        return ids;
    }

    /**
     * Returns true if the calendar event is a Booking.com channel-collect booking that still has a
     * balance due.
     */
    public static boolean matchesCalendarEvent( CloudbedsCalendarEvent event, Set<String> eligibleSubSourceIds ) {
        if ( event == null || false == event.isReservationBooking() ) {
            return false;
        }
        if ( event.isCanceled() ) {
            return false;
        }
        if ( event.isHotelCollectBooking() ) {
            return false;
        }
        if ( event.isPaid() ) {
            return false;
        }
        String bookingSource = event.getBookingSource();
        return StringUtils.isNotBlank( bookingSource ) && eligibleSubSourceIds.contains( bookingSource );
    }

    /**
     * @see Reservation#getVirtualCardChargeAsOfDate()
     */
    public static LocalDate parseVirtualCardChargeAsOfDate( String specialRequests ) {
        Reservation probe = new Reservation();
        probe.setSpecialRequests( specialRequests );
        return probe.getVirtualCardChargeAsOfDate();
    }

    /**
     * @see Reservation#isVirtualCardChargeableOn(LocalDate)
     */
    public static boolean isVirtualCardChargeableOn( Reservation reservation, LocalDate onDate ) {
        return reservation != null && reservation.isVirtualCardChargeableOn( onDate );
    }
}
