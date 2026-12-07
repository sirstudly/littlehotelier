package com.macbackpackers.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.macbackpackers.exceptions.MissingUserDataException;
import com.macbackpackers.services.StayContactDigestService.CancelledRow;
import com.macbackpackers.services.StayContactDigestService.StayRow;

public class StayContactDigestServiceTest {

    private static final LocalDate STAY = LocalDate.of( 2026, 12, 25 );

    private static StayRow row( String id, String name, String email ) {
        return new StayRow( id, name, email, LocalDate.of( 2026, 12, 20 ), LocalDate.of( 2026, 12, 27 ), 7, 2,
                "Booking.com", "REF1", LocalDateTime.of( 2026, 12, 6, 14, 5 ), "Dorm", "Dorm 4",
                new BigDecimal( "1234.5" ), new BigDecimal( "0" ), null );
    }

    @Test
    public void defaultColumnsAreReservationIdAndEmail() {
        assertEquals( List.of( "reservation_id", "email" ), StayContactDigestService.parseColumns( null ) );
        assertEquals( List.of( "reservation_id", "email" ), StayContactDigestService.parseColumns( "  " ) );
    }

    @Test
    public void columnsAreTrimmedLowercasedAndKeepOrder() {
        assertEquals( List.of( "guest_name", "payment_outstanding" ),
                StayContactDigestService.parseColumns( " Guest_Name , payment_outstanding " ) );
    }

    @Test
    public void unknownColumnIsRejectedAndListsValidNames() {
        MissingUserDataException e = assertThrows( MissingUserDataException.class,
                () -> StayContactDigestService.parseColumns( "reservation_id,balance" ) );
        assertTrue( e.getMessage().contains( "balance" ) );
        assertTrue( e.getMessage().contains( "payment_outstanding" ) );
    }

    @Test
    public void internalAddressesOnlyAtExactDomains() {
        assertTrue( StayContactDigestService.isInternalAddress( "hshmgr@macbackpackerstours.com" ) );
        assertTrue( StayContactDigestService.isInternalAddress( "Ron@MacBackpackers.com" ) );
        assertFalse( StayContactDigestService.isInternalAddress( "someone@gmail.com" ) );
        assertFalse( StayContactDigestService.isInternalAddress( "x@sub.macbackpackers.com" ) );
        assertFalse( StayContactDigestService.isInternalAddress( "x@macbackpackers.com.evil.io" ) );
        assertFalse( StayContactDigestService.isInternalAddress( "macbackpackers.com" ) );
        assertFalse( StayContactDigestService.isInternalAddress( "" ) );
    }

    @Test
    public void blankOrNaEmailBecomesCheckCloudbedsNote() {
        List<String> cols = List.of( "reservation_id", "email" );
        assertEquals( "186588769 | " + StayContactDigestService.NO_CONTACT,
                StayContactDigestService.line( row( "186588769", "A", "" ), cols ) );
        assertEquals( "186588769 | " + StayContactDigestService.NO_CONTACT,
                StayContactDigestService.line( row( "186588769", "A", "N/A" ), cols ) );
    }

    @Test
    public void formatsMoneyDatesAndNamesWithOptionalColumns() {
        List<String> cols = List.of( "reservation_id", "guest_name", "checkin_date", "nights", "booked_date",
                "payment_total", "payment_outstanding", "visitor_levy_total" );
        String line = StayContactDigestService.line( row( "1", "Ann", "a@x.com" ), cols );
        assertEquals( "1 | Ann | 2026-12-20 | 7 | 2026-12-06 14:05 | \u00a31,234.50 | \u00a30.00 | ", line );
    }

    @Test
    public void newBookingsEmptyDayStillHasSummaryLine() {
        String body = StayContactDigestService.buildBody( STAY, 24, List.of( "reservation_id", "email" ), List.of(),
                List.of() );
        assertTrue( body.contains( "No new bookings in the last 24h." ) );
        assertFalse( body.contains( "Cancelled in the last" ) );
    }

    @Test
    public void cancelledBlockOnlyAppearsWhenThereAreRows() {
        List<String> cols = List.of( "reservation_id", "email" );
        CancelledRow c = new CancelledRow( "190000001", "Bob & Co", "bob@example.com", LocalDate.of( 2026, 12, 22 ),
                LocalDate.of( 2026, 12, 28 ), LocalDateTime.of( 2026, 12, 7, 9, 30 ) );
        String body = StayContactDigestService.buildBody( STAY, 24, cols, List.of( row( "1", "A", "a@x.com" ) ),
                List.of( c ) );
        assertTrue( body.contains( "Cancelled in the last 24h (in-house 2026-12-25):" ) );
        assertTrue( body.contains( "190000001 | Bob &amp; Co | bob@example.com | 2026-12-22 | 2026-12-28 | 2026-12-07 09:30" ) );
        assertTrue( body.startsWith( "<pre>" ) && body.endsWith( "</pre>" ) );
    }

    @Test
    public void dedupeKeepsOneRowPerReservation() {
        CancelledRow first = new CancelledRow( "190000001", "Bob", "b@x.com", STAY, STAY.plusDays( 2 ), null );
        CancelledRow secondBed = new CancelledRow( "190000001", "Bob", "b@x.com", STAY, STAY.plusDays( 2 ), null );
        CancelledRow other = new CancelledRow( "190000002", "Cat", "c@x.com", STAY, STAY.plusDays( 1 ), null );
        List<CancelledRow> out = StayContactDigestService.dedupeByReservation( List.of( first, secondBed, other ) );
        assertEquals( 2, out.size() );
        assertEquals( "190000001", out.get( 0 ).reservationId() );
        assertEquals( "190000002", out.get( 1 ).reservationId() );
    }

    @Test
    public void allBookingsModeHasNoBookedWindowLabel() {
        String body = StayContactDigestService.buildBody( STAY, null, List.of( "reservation_id" ), List.of(),
                List.of() );
        assertTrue( body.contains( "All bookings in-house on this night:" ) );
        assertTrue( body.contains( "No bookings found." ) );
    }
}
