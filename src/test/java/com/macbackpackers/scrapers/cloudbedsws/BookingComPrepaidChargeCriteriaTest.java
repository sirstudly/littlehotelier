package com.macbackpackers.scrapers.cloudbedsws;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.macbackpackers.beans.cloudbeds.responses.Reservation;

public class BookingComPrepaidChargeCriteriaTest {

    private static final String CHARGEABLE_SPECIAL_REQUESTS =
            "You have received a virtual credit card for this reservation."
                    + "You may charge it as of 2026-12-12. The virtual card expires on 2027-12-01. "
                    + "You can charge 42.75 GBP until this expiration date.";

    @Test
    public void parseSubSourceIds_extractsMiddleSegment() {
        Set<String> ids = BookingComPrepaidChargeCriteria.parseSubSourceIds( "7-75120-0" );
        assertTrue( ids.contains( "75120" ) );
    }

    @Test
    public void matchesCalendarEvent_requiresChannelCollectBdcUnpaid() {
        Set<String> eligible = new HashSet<>();
        eligible.add( "75120" );

        CloudbedsCalendarEvent match = event(
                "booked", "confirmed", "190000001", "75120", "0", "100.00" );
        CloudbedsCalendarEvent hotelCollect = event(
                "booked", "confirmed", "190000002", "75120", "1", "100.00" );
        CloudbedsCalendarEvent paid = event(
                "booked", "confirmed", "190000003", "75120", "0", "0.00" );
        CloudbedsCalendarEvent canceled = event(
                "booked", "canceled", "190000004", "75120", "0", "100.00" );
        CloudbedsCalendarEvent wrongSource = event(
                "booked", "confirmed", "190000005", "11111", "0", "100.00" );

        assertTrue( BookingComPrepaidChargeCriteria.matchesCalendarEvent( match, eligible ) );
        assertFalse( BookingComPrepaidChargeCriteria.matchesCalendarEvent( hotelCollect, eligible ) );
        assertFalse( BookingComPrepaidChargeCriteria.matchesCalendarEvent( paid, eligible ) );
        assertFalse( BookingComPrepaidChargeCriteria.matchesCalendarEvent( canceled, eligible ) );
        assertFalse( BookingComPrepaidChargeCriteria.matchesCalendarEvent( wrongSource, eligible ) );
    }

    @Test
    public void parseVirtualCardChargeAsOfDate_extractsIsoDate() {
        assertEquals( LocalDate.of( 2026, 12, 12 ),
                BookingComPrepaidChargeCriteria.parseVirtualCardChargeAsOfDate( CHARGEABLE_SPECIAL_REQUESTS ) );
        assertNull( BookingComPrepaidChargeCriteria.parseVirtualCardChargeAsOfDate(
                "The VCC shown is still not active" ) );
        assertNull( BookingComPrepaidChargeCriteria.parseVirtualCardChargeAsOfDate( null ) );
    }

    @Test
    public void isVirtualCardChargeableOn_respectsChargeAsOfAndStillNotActive() {
        Reservation withDate = prepaidReservation( CHARGEABLE_SPECIAL_REQUESTS );
        assertTrue( BookingComPrepaidChargeCriteria.isVirtualCardChargeableOn(
                withDate, LocalDate.of( 2026, 12, 12 ) ) );
        assertTrue( BookingComPrepaidChargeCriteria.isVirtualCardChargeableOn(
                withDate, LocalDate.of( 2026, 12, 13 ) ) );
        assertFalse( BookingComPrepaidChargeCriteria.isVirtualCardChargeableOn(
                withDate, LocalDate.of( 2026, 12, 11 ) ) );

        Reservation stillInactive = prepaidReservation( "The VCC shown is still not active" );
        assertFalse( BookingComPrepaidChargeCriteria.isVirtualCardChargeableOn(
                stillInactive, LocalDate.of( 2026, 12, 12 ) ) );

        Reservation olderWording = prepaidReservation( "THIS RESERVATION HAS BEEN PRE-PAID" );
        assertTrue( BookingComPrepaidChargeCriteria.isVirtualCardChargeableOn(
                olderWording, LocalDate.of( 2026, 12, 12 ) ) );
    }

    private static Reservation prepaidReservation( String specialRequests ) {
        Reservation r = new Reservation();
        r.setSpecialRequests( specialRequests );
        return r;
    }

    private static CloudbedsCalendarEvent event( String type, String status, String bookingId,
            String bookingSource, String hotelCollect, String balanceDue ) {
        Map<String, String> raw = new LinkedHashMap<>();
        raw.put( "type", type );
        raw.put( "status", status );
        raw.put( "booking_id", bookingId );
        raw.put( "booking_source", bookingSource );
        raw.put( "is_hotel_collect_payment", hotelCollect );
        raw.put( "balance_due", balanceDue );
        return new CloudbedsCalendarEvent( raw );
    }
}
